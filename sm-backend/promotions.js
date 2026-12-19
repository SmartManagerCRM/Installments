/**
 * SmartManager centralized promotions engine (runs inside the activation Worker, on its D1 database).
 *
 * Generic on purpose: nothing here knows about a particular app. A promotion lists the products (and optionally plans) it applies to;
 * each product only has to (1) tell the engine when a trigger happens (`grantForTrigger`), (2) create checkouts through the Worker's
 * normal `/v1/checkout` (the engine decides server-side whether a promotional price applies) and (3) let the Worker's payment webhook
 * confirm the payment. Everything that matters (identity, eligibility, countdown, price, redemption) is decided and stored server-side.
 *
 * Money rules:
 *  - The discount is ALWAYS applied by Dodo (a single-use percentage discount code created server-side and attached to the checkout
 *    session); the client never supplies or sees a price or a code.
 *  - A promotion is marked REDEEMED only by a verified `payment.succeeded` whose actual paid amount matches the server-computed amount.
 *    Creating a checkout, abandoning it or failing a payment never consumes the offer.
 */
import { HttpError, json, newId, clip } from './worker.js';

const HOUR = 3_600_000;
export const TRIGGERS = ['trial_activation', 'registration', 'email_verified', 'admin', 'campaign'];
export const ELIGIBILITIES = ['new', 'existing', 'all', 'segment'];
export const TYPES = ['percentage', 'fixed', 'price'];
export const REMINDER_HOURS = [48, 24, 6];

const parseJson = (s, fallback = null) => { try { return s == null ? fallback : JSON.parse(s); } catch { return fallback; } };

/** Status as of [now]: dates move scheduled -> active -> expired by themselves. */
export function effectiveStatus(p, now) {
  if (['draft', 'paused', 'archived', 'expired'].includes(p.status)) return p.status;
  if (p.end_at != null && now > p.end_at) return 'expired';
  if (p.start_at != null && now < p.start_at) return 'scheduled';
  return 'active';
}

// ------------------------------------------------------------------ pricing (server side only)
/** Returns {listMinor, discountMinor, finalMinor, currency, bps} for a plan, or null when the offer does not apply to it. */
export function quote(plan, offer) {
  const list = plan.price_minor;
  if (!(list > 0)) return null;
  let discount;
  if (offer.type === 'percentage') discount = Math.round((list * offer.value) / 10_000);
  else {
    if ((offer.currency || '').toUpperCase() !== String(plan.currency).toUpperCase()) return null;
    discount = offer.type === 'fixed' ? Math.min(offer.value, list) : list - offer.value; // 'price' = promotional price
  }
  if (!(discount > 0) || discount > list) return null;
  // Dodo applies percentage discounts (basis points): every promotion type is sent as the exact percentage, and the expected amount is recomputed from it.
  const bps = Math.min(10_000, Math.max(1, Math.round((discount * 10_000) / list)));
  const applied = Math.round((list * bps) / 10_000);
  return { listMinor: list, discountMinor: applied, finalMinor: list - applied, currency: plan.currency, bps };
}
const planAllowed = (offer, plan) => { const ids = parseJson(offer.plan_ids, null); return !ids || !ids.length || ids.includes(plan.id); };

// ------------------------------------------------------------------ allocation
async function hasPurchase(store, customerId) {
  const r = await store.first("SELECT (SELECT COUNT(*) FROM entitlements WHERE customer_id = ? AND source = 'payment') + (SELECT COUNT(*) FROM payments WHERE customer_id = ? AND status = 'succeeded') AS n", customerId, customerId);
  return (r && r.n) > 0;
}
async function eligible(store, p, customer, now) {
  const countries = parseJson(p.countries, null);
  if (countries && countries.length && !(customer.country && countries.includes(String(customer.country).toUpperCase()))) return false;
  const bought = await hasPurchase(store, customer.id);
  const since = p.start_at ?? p.created_at;
  switch (p.eligibility) {
    case 'new': return customer.created_at >= since && !bought;       // accounts created before the promotion existed are not "new"
    case 'existing': return customer.created_at < since || bought;
    case 'segment': return p.segment === 'paid' ? bought : !bought;
    default: return true;
  }
}

/**
 * Allocates offers to [customer] for [trigger]. Idempotent: one offer per customer + promotion + product (UNIQUE), so replays,
 * reinstalls and a second device can never create a second countdown. `force` (admin assignment) skips trigger/eligibility checks.
 */
export async function grantForTrigger(store, customer, trigger, now, { productId = null, force = false, onlyPromotionId = null } = {}) {
  const promos = await store.all("SELECT * FROM promotions WHERE status IN ('active','scheduled')");
  const created = [];
  for (const p of promos) {
    if (onlyPromotionId && p.id !== onlyPromotionId) continue;
    if (effectiveStatus(p, now) !== 'active') continue;
    if (!force && p.trigger !== trigger) continue;
    if (!force && !(await eligible(store, p, customer, now))) continue;
    const rows = await store.all('SELECT product_id, plan_ids FROM promotion_products WHERE promotion_id = ?', p.id);
    for (const row of rows) {
      if (productId && row.product_id !== productId) continue;
      if (await store.first('SELECT 1 AS x FROM promotion_entitlements WHERE customer_id = ? AND promotion_id = ? AND product_id = ?', customer.id, p.id, row.product_id)) continue;
      if (p.max_redemptions != null) {
        const used = (await store.first("SELECT COUNT(*) AS n FROM promotion_entitlements WHERE promotion_id = ? AND status IN ('active','redeemed')", p.id)).n;
        if (used >= p.max_redemptions) continue; // every active or redeemed offer holds one of the limited places
      }
      const id = newId('pen');
      await store.run('INSERT OR IGNORE INTO promotion_entitlements (id, customer_id, promotion_id, product_id, type, value, currency, plan_ids, activated_at, expires_at, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, \'active\')',
        id, customer.id, p.id, row.product_id, p.type, p.value, p.currency, row.plan_ids, now, now + p.duration_hours * HOUR);
      created.push(id);
    }
  }
  return created;
}

/** First real business trial activation of this customer for this product (recorded once); triggers the welcome offer. */
export async function activateBusiness(store, customer, productId, installationId, now) {
  const inst = installationId ? await store.installation(String(installationId)) : null;
  // Only a real business registration counts: the demo never registers an installation, so it can never start a countdown.
  const linked = await store.first('SELECT id FROM installations WHERE customer_id = ? AND product_id = ? LIMIT 1', customer.id, productId);
  if (!linked && !(inst && inst.customer_id === customer.id && inst.product_id === productId)) throw new HttpError('no_business_installation', 409);
  const had = await store.first('SELECT 1 AS x FROM business_activations WHERE customer_id = ? AND product_id = ?', customer.id, productId);
  if (!had) {
    await store.run('INSERT OR IGNORE INTO business_activations (customer_id, product_id, installation_id, activated_at) VALUES (?, ?, ?, ?)', customer.id, productId, linked ? linked.id : inst.id, now);
    await grantForTrigger(store, customer, 'trial_activation', now, { productId });
  }
  return { firstActivation: !had };
}

// ------------------------------------------------------------------ expiry + status
export async function expireDue(store, now) {
  await store.batch([
    store.q("UPDATE promotion_checkouts SET state = 'expired', updated_at = ? WHERE state IN ('initiated','pending') AND entitlement_id IN (SELECT id FROM promotion_entitlements WHERE status = 'active' AND expires_at + 1800000 <= ?)", now, now),
    store.q("UPDATE promotion_entitlements SET status = 'expired' WHERE status = 'active' AND expires_at <= ?", now),
    store.q("UPDATE promotions SET status = 'expired', updated_at = ? WHERE status IN ('active','scheduled') AND end_at IS NOT NULL AND end_at < ?", now, now),
  ]);
}

/** The customer's usable offer for a product, or null. */
export async function currentOffer(store, customerId, productId, now) {
  return store.first(`SELECT e.*, p.name AS promotion_name FROM promotion_entitlements e JOIN promotions p ON p.id = e.promotion_id
    WHERE e.customer_id = ? AND e.product_id = ? AND e.status = 'active' AND e.expires_at > ? ORDER BY e.expires_at DESC LIMIT 1`, customerId, productId, now);
}

export async function promotionStatus(store, customer, productId, now) {
  const offer = await currentOffer(store, customer.id, productId, now);
  const out = { serverNow: now, promotion: null };
  if (!offer) {
    const past = await store.first("SELECT status, expires_at FROM promotion_entitlements WHERE customer_id = ? AND product_id = ? ORDER BY activated_at DESC LIMIT 1", customer.id, productId);
    if (past) out.last = { status: past.status === 'active' ? 'expired' : past.status, expiredAt: past.expires_at };
    return out;
  }
  const plans = [];
  for (const plan of await store.plans(productId)) {
    if (!planAllowed(offer, plan)) continue;
    const q = quote(plan, offer);
    if (q) plans.push({ planId: plan.id, name: plan.name, type: plan.type, listPriceMinor: q.listMinor, discountMinor: q.discountMinor, finalPriceMinor: q.finalMinor, currency: q.currency });
  }
  out.promotion = {
    entitlementId: offer.id, promotionId: offer.promotion_id, name: offer.promotion_name, discountType: offer.type,
    percent: offer.type === 'percentage' ? offer.value / 100 : null, activatedAt: offer.activated_at, expiresAt: offer.expires_at,
    remainingMs: Math.max(0, offer.expires_at - now), plans,
  };
  return out;
}

// ------------------------------------------------------------------ checkout integration (called by the Worker's createCheckout)
/** {offer, q} when the customer has a valid promotion that applies to [plan]; null for a regular checkout. */
export async function offerForCheckout(store, customerId, plan, now) {
  const offer = await currentOffer(store, customerId, plan.product_id, now);
  if (!offer || !planAllowed(offer, plan)) return null;
  const q = quote(plan, offer);
  return q ? { offer, q } : null;
}

/** Records the promotional checkout (state `initiated`); the offer stays active until a verified payment redeems it. */
export function checkoutRecord(store, { offer, q, plan, paymentId, discountCode, discountExpires }, now) {
  return store.q('INSERT INTO promotion_checkouts (id, entitlement_id, customer_id, promotion_id, product_id, plan_id, payment_id, state, regular_minor, discount_minor, expected_minor, currency, discount_code, discount_expires, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, \'initiated\', ?, ?, ?, ?, ?, ?, ?, ?)',
    newId('pck'), offer.id, offer.customer_id, offer.promotion_id, offer.product_id, plan.id, paymentId, q.listMinor, q.discountMinor, q.finalMinor, q.currency, discountCode, discountExpires, now, now);
}
export function reusableDiscount(store, offerId, planId, now) {
  return store.first("SELECT discount_code, discount_expires FROM promotion_checkouts WHERE entitlement_id = ? AND plan_id = ? AND discount_code IS NOT NULL AND state IN ('initiated','pending','failed','expired') AND discount_expires > ? ORDER BY created_at DESC LIMIT 1", offerId, planId, now + 10 * 60_000);
}
export const discountExpiry = (offer, now) => Math.min(offer.expires_at + 30 * 60_000, now + 3 * HOUR);

/** Verified successful payment: amount check (never trusts the client), then the redemption rows (the caller runs them in one batch). */
export function checkPaidAmount(pay, verified, plan) {
  if (!pay.promotion_entitlement_id) return { ok: true };
  const paid = verified.amountMinor;
  if (paid == null || paid + 2 < pay.expected_minor) return { ok: false, reason: 'amount_mismatch' };
  if (verified.currency && String(verified.currency).toUpperCase() !== String(plan.currency).toUpperCase()) return { ok: false, reason: 'currency_mismatch' };
  return { ok: true };
}
export function redemptionStatements(store, pay, plan, verified, providerName, providerPaymentId, now) {
  if (!pay.promotion_entitlement_id) return [];
  return [
    store.q("UPDATE promotion_entitlements SET status = 'redeemed', redeemed_at = ?, payment_id = ? WHERE id = ? AND status IN ('active','expired')", now, pay.id, pay.promotion_entitlement_id),
    store.q('INSERT OR IGNORE INTO promotion_redemptions (id, entitlement_id, customer_id, promotion_id, product_id, plan_id, payment_id, provider, provider_payment_id, regular_price_minor, discount_minor, paid_minor, currency, status, redeemed_at) SELECT ?, e.id, e.customer_id, e.promotion_id, e.product_id, ?, ?, ?, ?, ?, ?, ?, ?, \'redeemed\', ? FROM promotion_entitlements e WHERE e.id = ? AND e.status = \'redeemed\' AND e.payment_id = ?',
      newId('prd'), plan.id, pay.id, providerName, providerPaymentId, pay.list_price_minor, pay.list_price_minor - pay.expected_minor, verified.amountMinor, plan.currency, now, pay.promotion_entitlement_id, pay.id),
    store.q("UPDATE promotion_checkouts SET state = 'succeeded', updated_at = ? WHERE payment_id = ?", now, pay.id),
  ];
}
export const markCheckout = (store, paymentId, state, now) =>
  store.run("UPDATE promotion_checkouts SET state = ?, updated_at = ? WHERE payment_id = ? AND state IN ('initiated','pending')", state, now, paymentId);
export const markRefund = (store, paymentId) => store.run("UPDATE promotion_redemptions SET status = 'refunded' WHERE payment_id = ?", paymentId);

// ------------------------------------------------------------------ reminders (e-mail, only with marketing consent) + expiry sweep
const MAIL = {
  en: { s: (h) => (h <= 6 ? 'Last chance: your SmartManager welcome discount' : h <= 24 ? 'Your SmartManager welcome discount expires tomorrow' : 'Your SmartManager welcome offer is still available'),
    b: (h, off) => (h <= 6 ? `Last chance to claim your special discount: save ${off} on your subscription.` : h <= 24 ? `Your welcome discount (${off}) expires tomorrow.` : `Your special welcome offer is still available. Subscribe now and save ${off}.`) },
  fr: { s: (h) => (h <= 6 ? 'Dernière chance : votre remise de bienvenue SmartManager' : h <= 24 ? 'Votre remise de bienvenue SmartManager expire demain' : 'Votre offre de bienvenue SmartManager est toujours disponible'),
    b: (h, off) => (h <= 6 ? `Dernière chance de profiter de votre remise : économisez ${off} sur votre abonnement.` : h <= 24 ? `Votre remise de bienvenue (${off}) expire demain.` : `Votre offre de bienvenue est toujours disponible. Abonnez-vous maintenant et économisez ${off}.`) },
  ar: { s: (h) => (h <= 6 ? 'الفرصة الأخيرة: خصم الترحيب من SmartManager' : h <= 24 ? 'ينتهي خصم الترحيب من SmartManager غدًا' : 'عرض الترحيب من SmartManager ما زال متاحًا'),
    b: (h, off) => (h <= 6 ? `الفرصة الأخيرة للاستفادة من خصمك الخاص: وفّر ${off} على اشتراكك.` : h <= 24 ? `ينتهي خصم الترحيب (${off}) غدًا.` : `عرض الترحيب الخاص ما زال متاحًا. اشترك الآن ووفّر ${off}.`) },
};
const offText = (o) => (o.type === 'percentage' ? `${o.value / 100}%` : `${(o.type === 'fixed' ? o.value : 0) / 100} ${o.currency || ''}`.trim());

/** Run by the Worker's cron trigger: expires offers and sends at most one reminder (48h / 24h / 6h before expiry) per offer to customers who opted in. */
export async function runPromotionCron(store, env, send, now) {
  await expireDue(store, now);
  const rows = await store.all(`SELECT e.*, c.email, c.lang FROM promotion_entitlements e JOIN customers c ON c.id = e.customer_id
    WHERE e.status = 'active' AND e.expires_at > ? AND e.expires_at <= ? AND c.marketing_optin = 1`, now, now + REMINDER_HOURS[0] * HOUR);
  let sent = 0;
  for (const e of rows) {
    const done = parseJson(e.reminders_sent, []);
    const left = (e.expires_at - now) / HOUR;
    const crossed = REMINDER_HOURS.filter((h) => left <= h);
    const pending = crossed.filter((h) => !done.includes(h));
    if (!pending.length) continue;
    const h = Math.min(...crossed);
    const lang = MAIL[e.lang] ? e.lang : 'en';
    try { await send(e.email, MAIL[lang].s(h), MAIL[lang].b(h, offText(e))); sent++; } catch { continue; } // retry on the next run
    await store.run('UPDATE promotion_entitlements SET reminders_sent = ? WHERE id = ?', JSON.stringify([...new Set([...done, ...crossed])]), e.id);
  }
  return { sent };
}

// ------------------------------------------------------------------ admin API
const ID_OK = /^[\w.-]{1,80}$/;
const pubPromo = (p, now) => ({
  id: p.id, name: p.name, description: p.description, type: p.type, value: p.value, percent: p.type === 'percentage' ? p.value / 100 : null, currency: p.currency,
  durationHours: p.duration_hours, trigger: p.trigger, eligibility: p.eligibility, segment: p.segment, startAt: p.start_at, endAt: p.end_at,
  countries: parseJson(p.countries, null), maxRedemptions: p.max_redemptions, status: p.status, effectiveStatus: effectiveStatus(p, now),
  createdBy: p.created_by, createdAt: p.created_at, updatedAt: p.updated_at,
});

async function validate(store, body, { partial = false, current = null } = {}) {
  const b = body || {};
  const out = {};
  const has = (k) => Object.prototype.hasOwnProperty.call(b, k);
  const need = (k) => { if (!partial && !has(k)) throw new HttpError('missing_' + k); return has(k); };
  if (need('name')) { out.name = clip(b.name, 120).trim(); if (out.name.length < 3) throw new HttpError('bad_name'); }
  if (has('description')) out.description = clip(b.description, 1000);
  if (need('type')) { if (!TYPES.includes(b.type)) throw new HttpError('bad_type'); out.type = b.type; }
  const type = out.type || (current && current.type);
  if (has('percent') || has('value') || !partial) {
    if (type === 'percentage') {
      const bps = has('value') ? Number(b.value) : Math.round(Number(b.percent) * 100);
      if (!Number.isInteger(bps) || bps < 1 || bps > 10_000) throw new HttpError('bad_value');
      out.value = bps; out.currency = null;
    } else if (type) {
      const v = Number(b.value);
      if (!Number.isInteger(v) || v < (type === 'price' ? 0 : 1) || v > 100_000_000) throw new HttpError('bad_value');
      const cur = String(b.currency || (current && current.currency) || '').toUpperCase();
      if (!/^[A-Z]{3}$/.test(cur)) throw new HttpError('bad_currency');
      out.value = v; out.currency = cur;
    }
  }
  if (need('durationHours')) { const h = Number(b.durationHours); if (!Number.isInteger(h) || h < 1 || h > 24 * 365) throw new HttpError('bad_duration'); out.duration_hours = h; }
  if (need('trigger')) { if (!TRIGGERS.includes(b.trigger)) throw new HttpError('bad_trigger'); out.trigger = b.trigger; }
  if (need('eligibility')) { if (!ELIGIBILITIES.includes(b.eligibility)) throw new HttpError('bad_eligibility'); out.eligibility = b.eligibility; }
  if (has('segment')) { if (b.segment != null && !['paid', 'unpaid'].includes(b.segment)) throw new HttpError('bad_segment'); out.segment = b.segment ?? null; }
  for (const [k, col] of [['startAt', 'start_at'], ['endAt', 'end_at']]) {
    if (has(k)) { if (b[k] == null || b[k] === '') out[col] = null; else { const n = Number(b[k]); if (!Number.isFinite(n) || n < 0) throw new HttpError('bad_' + k); out[col] = Math.floor(n); } }
  }
  const s = has('startAt') ? out.start_at : current && current.start_at, e = has('endAt') ? out.end_at : current && current.end_at;
  if (s != null && e != null && e <= s) throw new HttpError('bad_dates');
  if (has('countries')) {
    if (b.countries == null || (Array.isArray(b.countries) && b.countries.length === 0)) out.countries = null;
    else { if (!Array.isArray(b.countries) || b.countries.length > 300 || b.countries.some((c) => !/^[A-Za-z]{2}$/.test(String(c)))) throw new HttpError('bad_countries'); out.countries = JSON.stringify([...new Set(b.countries.map((c) => String(c).toUpperCase()))]); }
  }
  if (has('maxRedemptions')) { if (b.maxRedemptions == null || b.maxRedemptions === '') out.max_redemptions = null; else { const n = Number(b.maxRedemptions); if (!Number.isInteger(n) || n < 1) throw new HttpError('bad_max'); out.max_redemptions = n; } }
  if (need('products')) {
    if (!Array.isArray(b.products) || b.products.length === 0 || b.products.length > 50) throw new HttpError('bad_products');
    out.products = [];
    for (const x of b.products) {
      const pid = String(x && x.productId || '');
      if (!ID_OK.test(pid) || !(await store.product(pid))) throw new HttpError('unknown_product');
      let plans = null;
      if (x.planIds != null) {
        if (!Array.isArray(x.planIds)) throw new HttpError('bad_plans');
        plans = [];
        for (const id of x.planIds) { const pl = await store.plan(String(id)); if (!pl || pl.product_id !== pid) throw new HttpError('bad_plans'); plans.push(pl.id); }
        if (!plans.length) plans = null;
      }
      out.products.push({ productId: pid, planIds: plans });
    }
  }
  return out;
}

async function counts(store, now) {
  const rows = await store.all(`SELECT promotion_id, COUNT(*) AS allocated,
      SUM(CASE WHEN status = 'active' AND expires_at > ? THEN 1 ELSE 0 END) AS active, SUM(CASE WHEN status = 'redeemed' THEN 1 ELSE 0 END) AS redeemed,
      SUM(CASE WHEN status = 'expired' OR (status = 'active' AND expires_at <= ?) THEN 1 ELSE 0 END) AS expired
    FROM promotion_entitlements GROUP BY promotion_id`, now, now);
  return Object.fromEntries(rows.map((r) => [r.promotion_id, r]));
}

const dayKey = (col) => `strftime('%Y-%m-%d', ${col} / 1000, 'unixepoch')`;
const GROUPS = { promotion: 'e.promotion_id', product: 'e.product_id', country: "COALESCE(c.country, '??')", plan: "COALESCE(r.plan_id, '-')", cohort: "strftime('%Y-%m', c.created_at / 1000, 'unixepoch')", activation_date: dayKey('e.activated_at') };

export async function analytics(store, q, now) {
  const where = ['1 = 1']; const args = [];
  if (q.promotionId) { where.push('e.promotion_id = ?'); args.push(q.promotionId); }
  if (q.productId) { where.push('e.product_id = ?'); args.push(q.productId); }
  if (q.country) { where.push('c.country = ?'); args.push(String(q.country).toUpperCase()); }
  if (q.planId) { where.push('r.plan_id = ?'); args.push(q.planId); }
  if (q.from) { where.push('e.activated_at >= ?'); args.push(Number(q.from)); }
  if (q.to) { where.push('e.activated_at <= ?'); args.push(Number(q.to)); }
  const group = GROUPS[q.groupBy] ? q.groupBy : 'promotion';
  const from = `FROM promotion_entitlements e JOIN customers c ON c.id = e.customer_id LEFT JOIN promotion_redemptions r ON r.entitlement_id = e.id AND r.status = 'redeemed'`;
  const w = where.join(' AND ');
  const rows = await store.all(`SELECT ${GROUPS[group]} AS grp, COUNT(DISTINCT e.id) AS allocated,
      COUNT(DISTINCT CASE WHEN e.status = 'active' AND e.expires_at > ? THEN e.id END) AS active,
      COUNT(DISTINCT CASE WHEN e.status = 'expired' OR (e.status = 'active' AND e.expires_at <= ?) THEN e.id END) AS expired,
      COUNT(r.id) AS redeemed, AVG(r.redeemed_at - e.activated_at) AS avg_ms
    ${from} WHERE ${w} GROUP BY grp ORDER BY grp`, now, now, ...args);
  // Money is kept per currency (never added across currencies).
  const money = await store.all(`SELECT ${GROUPS[group]} AS grp, r.currency AS currency, COUNT(r.id) AS n, SUM(r.regular_price_minor) AS regular, SUM(r.discount_minor) AS discount, SUM(r.paid_minor) AS revenue
    ${from} WHERE ${w} AND r.id IS NOT NULL GROUP BY grp, r.currency ORDER BY grp`, ...args);
  const fw = ['1 = 1']; const fa = [];
  if (q.promotionId) { fw.push('k.promotion_id = ?'); fa.push(q.promotionId); }
  if (q.productId) { fw.push('k.product_id = ?'); fa.push(q.productId); }
  if (q.planId) { fw.push('k.plan_id = ?'); fa.push(q.planId); }
  if (q.from) { fw.push('k.created_at >= ?'); fa.push(Number(q.from)); }
  if (q.to) { fw.push('k.created_at <= ?'); fa.push(Number(q.to)); }
  if (q.country) { fw.push('c.country = ?'); fa.push(String(q.country).toUpperCase()); }
  const funnelRows = await store.all(`SELECT k.state AS state, COUNT(*) AS n FROM promotion_checkouts k JOIN customers c ON c.id = k.customer_id WHERE ${fw.join(' AND ')} GROUP BY k.state`, ...fa);
  const funnel = { initiated: 0, pending: 0, succeeded: 0, failed: 0, expired: 0 };
  for (const f of funnelRows) funnel[f.state] = f.n;
  const expiredNoPurchase = (await store.first(`SELECT COUNT(DISTINCT e.id) AS n ${from} WHERE ${w} AND (e.status = 'expired' OR (e.status = 'active' AND e.expires_at <= ?)) AND r.id IS NULL`, ...args, now)).n;
  const data = rows.map((r) => {
    const cur = money.filter((x) => x.grp === r.grp).map((x) => ({ currency: x.currency, redeemed: x.n, regularValueMinor: x.regular || 0, discountMinor: x.discount || 0, revenueMinor: x.revenue || 0, avgRevenuePerCustomerMinor: x.n ? Math.round((x.revenue || 0) / x.n) : 0 }));
    const main = cur.slice().sort((a, b) => b.revenueMinor - a.revenueMinor)[0] || { currency: null, regularValueMinor: 0, discountMinor: 0, revenueMinor: 0, avgRevenuePerCustomerMinor: 0 };
    return {
      group: r.grp, allocated: r.allocated, active: r.active, expired: r.expired, redeemed: r.redeemed,
      conversionRate: r.allocated ? r.redeemed / r.allocated : 0, avgHoursToPurchase: r.avg_ms == null ? null : Math.round((r.avg_ms / HOUR) * 10) / 10,
      currency: main.currency, regularValueMinor: main.regularValueMinor, discountMinor: main.discountMinor, revenueMinor: main.revenueMinor, avgRevenuePerCustomerMinor: main.avgRevenuePerCustomerMinor, byCurrency: cur,
    };
  });
  return { groupBy: group, rows: data, funnel: { ...funnel, promotionExpiredWithoutPurchase: expiredNoPurchase }, now };
}
export function analyticsCsv(a) {
  const head = ['group', 'currency', 'eligible_allocated', 'active', 'expired', 'redeemed', 'conversion_rate', 'avg_hours_to_purchase', 'regular_value_minor', 'discount_minor', 'revenue_minor', 'avg_revenue_per_customer_minor'];
  const esc = (v) => { const s = v == null ? '' : String(v); return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s; };
  const lines = [];
  for (const r of a.rows) {
    const per = r.byCurrency.length ? r.byCurrency : [{ currency: '', regularValueMinor: 0, discountMinor: 0, revenueMinor: 0, avgRevenuePerCustomerMinor: 0 }];
    for (const c of per) lines.push([r.group, c.currency, r.allocated, r.active, r.expired, r.redeemed, r.conversionRate.toFixed(4), r.avgHoursToPurchase, c.regularValueMinor, c.discountMinor, c.revenueMinor, c.avgRevenuePerCustomerMinor].map(esc).join(','));
  }
  return [head.join(','), ...lines].join('\n') + '\n';
}

/** Admin routes under /admin/api/promotions* and /admin/api/promotion-entitlements*. [log] is the Worker's audit-log helper. */
export async function routeAdminPromotions(request, url, path, store, adminId, log, now) {
  const method = request.method;
  let m;
  if (method === 'GET' && path === '/promotions') {
    const c = await counts(store, now);
    const status = clip(url.searchParams.get('status'), 20);
    let list = (await store.all('SELECT * FROM promotions ORDER BY created_at DESC')).map((p) => ({ ...pubPromo(p, now), counts: c[p.id] || { allocated: 0, active: 0, redeemed: 0, expired: 0 } }));
    if (status) list = list.filter((p) => p.effectiveStatus === status);
    const prods = await store.all('SELECT promotion_id, product_id, plan_ids FROM promotion_products');
    for (const p of list) p.products = prods.filter((x) => x.promotion_id === p.id).map((x) => ({ productId: x.product_id, planIds: parseJson(x.plan_ids, null) }));
    return json({ promotions: list });
  }
  if (method === 'GET' && path === '/promotions/overview') {
    const all = await store.all('SELECT * FROM promotions');
    const by = { draft: 0, scheduled: 0, active: 0, paused: 0, expired: 0, archived: 0 };
    for (const p of all) by[effectiveStatus(p, now)]++;
    const a = await analytics(store, {}, now);
    const tot = a.rows.reduce((t, r) => ({ allocated: t.allocated + r.allocated, redeemed: t.redeemed + r.redeemed }), { allocated: 0, redeemed: 0 });
    const revenue = {}; for (const r of a.rows) for (const c of r.byCurrency) revenue[c.currency] = (revenue[c.currency] || 0) + c.revenueMinor;
    return json({ total: all.length, byStatus: by, eligibleCustomers: tot.allocated, redeemed: tot.redeemed, conversionRate: tot.allocated ? tot.redeemed / tot.allocated : 0, discountedSalesMinorByCurrency: revenue, funnel: a.funnel });
  }
  if (method === 'GET' && path === '/promotions/catalog') {
    const products = await store.all('SELECT id, name, active FROM products ORDER BY name');
    const plans = await store.all('SELECT id, product_id, name, type, price_minor, currency, active FROM plans ORDER BY price_minor');
    return json({ products: products.map((p) => ({ id: p.id, name: p.name, active: Boolean(p.active), plans: plans.filter((x) => x.product_id === p.id).map((x) => ({ id: x.id, name: x.name, type: x.type, priceMinor: x.price_minor, currency: x.currency, active: Boolean(x.active) })) })), triggers: TRIGGERS, eligibilities: ELIGIBILITIES, types: TYPES });
  }
  if (method === 'GET' && path === '/promotions/analytics') {
    const sp = url.searchParams;
    const a = await analytics(store, { promotionId: clip(sp.get('promotionId'), 80), productId: clip(sp.get('productId'), 80), country: clip(sp.get('country'), 2), planId: clip(sp.get('planId'), 80), from: sp.get('from'), to: sp.get('to'), groupBy: sp.get('groupBy') }, now);
    if (sp.get('format') === 'csv') return new Response(analyticsCsv(a), { headers: { 'content-type': 'text/csv; charset=utf-8', 'content-disposition': 'attachment; filename="promotions-analytics.csv"', 'cache-control': 'no-store' } });
    return json(a);
  }
  if (method === 'GET' && (m = /^\/promotions\/([\w-]+)$/.exec(path))) {
    const p = await store.first('SELECT * FROM promotions WHERE id = ?', m[1]); if (!p) throw new HttpError('not_found', 404);
    const prods = await store.all('SELECT product_id, plan_ids FROM promotion_products WHERE promotion_id = ?', p.id);
    const ents = await store.all(`SELECT e.id, e.status, e.activated_at, e.expires_at, e.redeemed_at, e.product_id, c.email FROM promotion_entitlements e JOIN customers c ON c.id = e.customer_id WHERE e.promotion_id = ? ORDER BY e.activated_at DESC LIMIT 100`, p.id);
    return json({ promotion: { ...pubPromo(p, now), products: prods.map((x) => ({ productId: x.product_id, planIds: parseJson(x.plan_ids, null) })) }, entitlements: ents.map((e) => ({ id: e.id, email: e.email, productId: e.product_id, status: e.status === 'active' && e.expires_at <= now ? 'expired' : e.status, activatedAt: e.activated_at, expiresAt: e.expires_at, redeemedAt: e.redeemed_at })) });
  }

  if (method === 'POST' && path === '/promotions') {
    const body = await readBody(request);
    const v = await validate(store, body);
    const id = newId('prm');
    const statements = [store.q('INSERT INTO promotions (id, name, description, type, value, currency, duration_hours, trigger, eligibility, segment, start_at, end_at, countries, max_redemptions, status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, \'draft\', ?, ?, ?)',
      id, v.name, v.description || '', v.type, v.value, v.currency ?? null, v.duration_hours, v.trigger, v.eligibility, v.segment ?? null, v.start_at ?? null, v.end_at ?? null, v.countries ?? null, v.max_redemptions ?? null, adminId, now, now)];
    for (const x of v.products) statements.push(store.q('INSERT INTO promotion_products (promotion_id, product_id, plan_ids) VALUES (?, ?, ?)', id, x.productId, x.planIds ? JSON.stringify(x.planIds) : null));
    statements.push(log(store, adminId, 'promotion_create', { next: { id, name: v.name } }, now));
    await store.batch(statements);
    return json({ id });
  }
  if (method === 'POST' && (m = /^\/promotions\/([\w-]+)\/update$/.exec(path))) {
    const p = await store.first('SELECT * FROM promotions WHERE id = ?', m[1]); if (!p) throw new HttpError('not_found', 404);
    const body = await readBody(request);
    // Draft: everything. Otherwise only the text, the end of the allocation window and the redemption limit (never the discount itself).
    if (p.status !== 'draft') for (const k of Object.keys(body)) if (!['name', 'description', 'endAt', 'maxRedemptions'].includes(k)) throw new HttpError('only_draft_editable');
    const v = await validate(store, { ...body }, { partial: true, current: p });
    const sets = []; const a = [];
    for (const k of ['name', 'description', 'type', 'value', 'currency', 'duration_hours', 'trigger', 'eligibility', 'segment', 'start_at', 'end_at', 'countries', 'max_redemptions']) if (Object.prototype.hasOwnProperty.call(v, k)) { sets.push(k + ' = ?'); a.push(v[k]); }
    const st = [];
    if (sets.length) st.push(store.q(`UPDATE promotions SET ${sets.join(', ')}, updated_at = ? WHERE id = ?`, ...a, now, p.id));
    if (v.products) { st.push(store.q('DELETE FROM promotion_products WHERE promotion_id = ?', p.id)); for (const x of v.products) st.push(store.q('INSERT INTO promotion_products (promotion_id, product_id, plan_ids) VALUES (?, ?, ?)', p.id, x.productId, x.planIds ? JSON.stringify(x.planIds) : null)); }
    st.push(log(store, adminId, 'promotion_update', { prev: { id: p.id, name: p.name }, next: body }, now));
    await store.batch(st);
    return json({ ok: true });
  }
  if (method === 'POST' && (m = /^\/promotions\/([\w-]+)\/action$/.exec(path))) {
    const p = await store.first('SELECT * FROM promotions WHERE id = ?', m[1]); if (!p) throw new HttpError('not_found', 404);
    const { action } = await readBody(request);
    const eff = effectiveStatus(p, now);
    const next = {
      activate: p.status === 'draft' ? (p.start_at != null && p.start_at > now ? 'scheduled' : 'active') : null,
      pause: ['active', 'scheduled'].includes(p.status) && eff !== 'expired' ? 'paused' : null,
      resume: p.status === 'paused' ? (p.start_at != null && p.start_at > now ? 'scheduled' : 'active') : null,
      end: ['active', 'scheduled', 'paused'].includes(p.status) ? 'expired' : null,
      archive: ['draft', 'expired', 'paused'].includes(p.status) || eff === 'expired' ? 'archived' : null,
    }[action];
    if (!next) throw new HttpError('invalid_transition', 409);
    if (action === 'activate' || action === 'resume') {
      if (!(await store.first('SELECT 1 AS x FROM promotion_products WHERE promotion_id = ?', p.id))) throw new HttpError('bad_products');
      if (p.end_at != null && p.end_at <= now) throw new HttpError('bad_dates');
    }
    await store.batch([store.q('UPDATE promotions SET status = ?, end_at = CASE WHEN ? = \'end\' AND (end_at IS NULL OR end_at > ?) THEN ? ELSE end_at END, updated_at = ? WHERE id = ?', next, action, now, now, now, p.id), log(store, adminId, 'promotion_' + action, { prev: { id: p.id, status: p.status }, next: { status: next } }, now)]);
    return json({ ok: true, status: next });
  }
  if (method === 'POST' && (m = /^\/promotions\/([\w-]+)\/duplicate$/.exec(path))) {
    const p = await store.first('SELECT * FROM promotions WHERE id = ?', m[1]); if (!p) throw new HttpError('not_found', 404);
    const id = newId('prm');
    const prods = await store.all('SELECT product_id, plan_ids FROM promotion_products WHERE promotion_id = ?', p.id);
    await store.batch([
      store.q('INSERT INTO promotions (id, name, description, type, value, currency, duration_hours, trigger, eligibility, segment, start_at, end_at, countries, max_redemptions, status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?, \'draft\', ?, ?, ?)',
        id, clip(p.name + ' (copy)', 120), p.description, p.type, p.value, p.currency, p.duration_hours, p.trigger, p.eligibility, p.segment, p.countries, p.max_redemptions, adminId, now, now),
      ...prods.map((x) => store.q('INSERT INTO promotion_products (promotion_id, product_id, plan_ids) VALUES (?, ?, ?)', id, x.product_id, x.plan_ids)),
      log(store, adminId, 'promotion_duplicate', { prev: { id: p.id }, next: { id } }, now),
    ]);
    return json({ id });
  }
  if (method === 'POST' && (m = /^\/promotions\/([\w-]+)\/assign$/.exec(path))) {
    const p = await store.first('SELECT * FROM promotions WHERE id = ?', m[1]); if (!p) throw new HttpError('not_found', 404);
    if (effectiveStatus(p, now) !== 'active') throw new HttpError('promotion_not_active', 409);
    const b = await readBody(request);
    const customer = await store.customerByEmail(String(b.email || '').trim().toLowerCase());
    if (!customer) throw new HttpError('unknown_customer', 404);
    const made = await grantForTrigger(store, customer, 'admin', now, { force: true, onlyPromotionId: p.id, productId: b.productId || null });
    await log(store, adminId, 'promotion_assign', { customerId: customer.id, next: { promotionId: p.id, created: made.length } }, now).run();
    return json({ created: made.length });
  }
  if (method === 'POST' && (m = /^\/promotion-entitlements\/([\w-]+)\/cancel$/.exec(path))) {
    const e = await store.first('SELECT * FROM promotion_entitlements WHERE id = ?', m[1]); if (!e) throw new HttpError('not_found', 404);
    if (e.status !== 'active') throw new HttpError('invalid_transition', 409);
    await store.batch([store.q("UPDATE promotion_entitlements SET status = 'cancelled' WHERE id = ?", e.id), log(store, adminId, 'promotion_entitlement_cancel', { customerId: e.customer_id, prev: { status: e.status }, next: { status: 'cancelled' }, note: (await readBody(request)).note || '' }, now)]);
    return json({ ok: true });
  }
  throw new HttpError('not_found', 404);
}
async function readBody(request) {
  const text = await request.text();
  if (text.length > 20_000) throw new HttpError('too_large', 413);
  try { const v = JSON.parse(text || '{}'); return v && typeof v === 'object' ? v : {}; } catch { throw new HttpError('bad_json'); }
}
