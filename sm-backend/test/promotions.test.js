import test from 'node:test';
import assert from 'node:assert/strict';
import { world, NOW0, DAY } from './helpers.js';
import { quote, effectiveStatus, runPromotionCron } from '../promotions.js';

const HOUR = 3_600_000;
const P = 'smartmanager.installments';
const post = (w, ev) => w.req('POST', '/v1/webhooks/dodo', { raw: ev.raw, headers: ev.headers });

/** welcome offer: 20 % for 72 h, triggered by the first real business trial activation */
const welcome = (extra = {}) => ({ name: 'Welcome Offer', description: 'internal', type: 'percentage', percent: 20, durationHours: 72, trigger: 'trial_activation', eligibility: 'new', products: [{ productId: P }], ...extra });
async function createPromo(w, body = welcome(), activate = true) {
  const r = await w.req('POST', '/admin/api/promotions', { admin: true, body });
  assert.equal(r.status, 200, JSON.stringify(await r.clone().json()));
  const { id } = await r.json();
  if (activate) assert.equal((await w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: 'activate' } })).status, 200);
  return id;
}
const activate = (w, s) => w.req('POST', '/v1/promotions/activate', { token: s.token, body: { productId: P, installationId: s.installationId } });
const status = async (w, s) => w.json(await w.req('GET', '/v1/promotions/status?productId=' + P, { token: s.token }));
async function checkout(w, s, planId = 'lifetime', extra = {}) {
  const r = await w.req('POST', '/v1/checkout', { token: s.token, body: { planId, ...extra } });
  return { status: r.status, body: await r.json() };
}
async function succeed(w, co, amount, { id = 'pay_dodo_' + Math.random().toString(36).slice(2, 8), currency = 'USD' } = {}) {
  w.dodo.payments[id] = { status: 'succeeded', metadata: { payment_ref: co.paymentRef }, subscription_id: null, total_amount: amount, currency };
  const ev = await w.signWebhook({ type: 'payment.succeeded', data: { payment_id: id, metadata: { payment_ref: co.paymentRef } } });
  return { ev, res: await w.json(await post(w, ev)), id };
}
const row = (w, sql, ...a) => w.db.raw.prepare(sql).get(...a);

test('quote: percentage, fixed and promotional-price offers become exact percentage discounts computed server-side', () => {
  const plan = { id: 'lifetime', price_minor: 9900, currency: 'USD' };
  assert.deepEqual(quote(plan, { type: 'percentage', value: 2000 }), { listMinor: 9900, discountMinor: 1980, finalMinor: 7920, currency: 'USD', bps: 2000 });
  const fixed = quote(plan, { type: 'fixed', value: 1000, currency: 'USD' });
  assert.equal(fixed.discountMinor, 1000); assert.equal(fixed.finalMinor, 8900);
  const price = quote(plan, { type: 'price', value: 5000, currency: 'USD' });
  assert.ok(Math.abs(price.finalMinor - 5000) <= 1);
  assert.equal(quote(plan, { type: 'fixed', value: 1000, currency: 'EUR' }), null, 'currency must match the plan');
  assert.equal(quote(plan, { type: 'price', value: 9900, currency: 'USD' }), null, 'a "promotion" that is not cheaper does not apply');
  assert.equal(quote(plan, { type: 'percentage', value: 10_000 }).finalMinor, 0);
});

test('effective status follows the dates; paused / draft never become active by themselves', () => {
  assert.equal(effectiveStatus({ status: 'active', start_at: 100, end_at: null }, 50), 'scheduled');
  assert.equal(effectiveStatus({ status: 'scheduled', start_at: 100, end_at: 200 }, 150), 'active');
  assert.equal(effectiveStatus({ status: 'active', start_at: null, end_at: 200 }, 300), 'expired');
  assert.equal(effectiveStatus({ status: 'paused', start_at: null, end_at: null }, 300), 'paused');
  assert.equal(effectiveStatus({ status: 'draft', start_at: null, end_at: null }, 300), 'draft');
});

test('admin: create with validation, products/plans dynamic from the catalog, edit rules, pause / resume / end / duplicate / archive', async () => {
  const w = await world(); await w.seedPlans();
  const cat = await w.json(await w.req('GET', '/admin/api/promotions/catalog', { admin: true }));
  assert.ok(cat.products.find((p) => p.id === P).plans.length >= 3);
  const bad = async (patch, code) => { const r = await w.req('POST', '/admin/api/promotions', { admin: true, body: welcome(patch) }); assert.equal(r.status, 400); assert.equal((await r.json()).error, code); };
  await bad({ name: 'x' }, 'bad_name'); await bad({ percent: 0 }, 'bad_value'); await bad({ percent: 101 }, 'bad_value'); await bad({ durationHours: 0 }, 'bad_duration');
  await bad({ trigger: 'nope' }, 'bad_trigger'); await bad({ products: [] }, 'bad_products'); await bad({ products: [{ productId: 'ghost.product' }] }, 'unknown_product');
  await bad({ products: [{ productId: P, planIds: ['not-a-plan'] }] }, 'bad_plans'); await bad({ startAt: 2000, endAt: 1000 }, 'bad_dates'); await bad({ countries: ['TUN'] }, 'bad_countries');
  await bad({ type: 'fixed', value: 500 }, 'bad_currency');
  const id = await createPromo(w, welcome({ products: [{ productId: P, planIds: ['lifetime'] }], countries: ['tn', 'dz'], maxRedemptions: 50 }), false);
  let d = await w.json(await w.req('GET', '/admin/api/promotions/' + id, { admin: true }));
  assert.equal(d.promotion.status, 'draft'); assert.deepEqual(d.promotion.countries, ['TN', 'DZ']); assert.deepEqual(d.promotion.products[0].planIds, ['lifetime']);
  // draft: everything editable
  assert.equal((await w.req('POST', `/admin/api/promotions/${id}/update`, { admin: true, body: { percent: 25, durationHours: 48 } })).status, 200);
  d = await w.json(await w.req('GET', '/admin/api/promotions/' + id, { admin: true })); assert.equal(d.promotion.value, 2500); assert.equal(d.promotion.durationHours, 48);
  const act = (a) => w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: a } });
  assert.equal((await act('pause')).status, 409, 'a draft cannot be paused');
  assert.equal((await act('activate')).status, 200);
  assert.equal((await act('activate')).status, 409);
  // active: the discount itself is protected, text and limits are not
  assert.equal((await w.req('POST', `/admin/api/promotions/${id}/update`, { admin: true, body: { percent: 90 } })).status, 400);
  assert.equal((await w.req('POST', `/admin/api/promotions/${id}/update`, { admin: true, body: { name: 'Welcome Offer 2', maxRedemptions: 10 } })).status, 200);
  assert.equal((await act('pause')).status, 200); assert.equal((await act('resume')).status, 200); assert.equal((await act('end')).status, 200);
  assert.equal((await act('resume')).status, 409);
  const dup = await w.json(await w.req('POST', `/admin/api/promotions/${id}/duplicate`, { admin: true }));
  const dd = await w.json(await w.req('GET', '/admin/api/promotions/' + dup.id, { admin: true }));
  assert.equal(dd.promotion.status, 'draft'); assert.match(dd.promotion.name, /\(copy\)/); assert.equal(dd.promotion.products.length, 1);
  assert.equal((await act('archive')).status, 200);
  const list = await w.json(await w.req('GET', '/admin/api/promotions', { admin: true }));
  assert.equal(list.promotions.length, 2);
  const overview = await w.json(await w.req('GET', '/admin/api/promotions/overview', { admin: true }));
  assert.equal(overview.total, 2); assert.equal(overview.byStatus.archived, 1); assert.equal(overview.byStatus.draft, 1);
  // the audit log records every change
  assert.ok(w.db.raw.prepare("SELECT COUNT(*) AS n FROM admin_actions WHERE action LIKE 'promotion_%'").get().n >= 6);
});

test('website promotions token: manages promotions only (no other admin data), unknown tokens rejected', async () => {
  const token = 'website-promo-token-for-tests-1234567890';
  const { sha256Hex } = await import('./helpers.js');
  const w = await world({ WEBSITE_PROMO_TOKEN_HASH: await sha256Hex(token) }); await w.seedPlans();
  assert.equal((await w.req('GET', '/admin/api/promotions', { admin: token })).status, 200);
  assert.equal((await w.req('POST', '/admin/api/promotions', { admin: token, body: welcome() })).status, 200);
  for (const path of ['/users', '/stats', '/customers', '/payments', '/config']) assert.equal((await w.req('GET', '/admin/api' + path, { admin: token })).status, 403, path);
  assert.equal((await w.req('POST', '/admin/api/grant', { admin: token, body: { email: 'a@b.co' } })).status, 403);
  assert.equal((await w.req('GET', '/admin/api/promotions', { admin: 'wrong-token-wrong-token-1' })).status, 401);
  assert.equal((await w.req('GET', '/admin/api/promotions')).status, 401);
});

test('welcome offer: nothing starts it before the real business trial is activated (demo, e-mail verification alone)', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w);
  // verified e-mail, installation NOT registered (= demo only): the offer must not start and activation is refused
  await w.req('POST', '/v1/auth/otp/request', { body: { email: 'demo@example.com' } });
  w.now += 61_000;
  const v = await w.json(await w.req('POST', '/v1/auth/otp/verify', { body: { email: 'demo@example.com', code: w.mails.at(-1).code } }));
  assert.equal((await status(w, { token: v.sessionToken })).promotion, null);
  const refused = await w.req('POST', '/v1/promotions/activate', { token: v.sessionToken, body: { productId: P, installationId: 'inst-never-registered' } });
  assert.equal(refused.status, 409);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM promotion_entitlements').n, 0);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM business_activations').n, 0);
});

test('welcome offer: starts at trial activation with SERVER time, once per account; reinstall / new device / replay never restart it', async () => {
  const w = await world(); await w.seedPlans();
  const id = await createPromo(w);
  w.now = NOW0 + 10 * 60_000; // promotion created before the customer registered
  const s = await w.signup('new@example.com', 'inst-aaaa1111');
  const a1 = await w.json(await activate(w, s));
  assert.equal(a1.firstActivation, true);
  const t0 = w.now;
  assert.equal(a1.promotion.activatedAt, t0); assert.equal(a1.promotion.expiresAt, t0 + 72 * HOUR); assert.equal(a1.promotion.percent, 20);
  const life = a1.promotion.plans.find((p) => p.planId === 'lifetime');
  assert.deepEqual([life.listPriceMinor, life.discountMinor, life.finalPriceMinor], [9900, 1980, 7920]);
  // 1 day later, repeated activation (same device, reinstall, another phone with the same account): same countdown
  w.now = t0 + DAY;
  const a2 = await w.json(await activate(w, s));
  assert.equal(a2.firstActivation, false); assert.equal(a2.promotion.expiresAt, t0 + 72 * HOUR); assert.equal(a2.promotion.remainingMs, 48 * HOUR);
  const other = await w.signup('new@example.com', 'inst-bbbb2222');
  const a3 = await w.json(await activate(w, other));
  assert.equal(a3.promotion.expiresAt, t0 + 72 * HOUR);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM promotion_entitlements').n, 1);
  // the client cannot influence the clock: only the server's `now` counts
  w.now = t0 + 71 * HOUR; assert.ok((await status(w, s)).promotion);
  w.now = t0 + 73 * HOUR;
  const gone = await status(w, s); assert.equal(gone.promotion, null); assert.equal(gone.last.status, 'expired');
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'expired');
  // the seven-day trial is untouched by the offer
  const refreshed = await w.json(await w.req('POST', '/v1/entitlement/refresh', { body: { installationId: s.installationId, deviceKey: s.deviceKey } }));
  assert.equal((await w.verifyEnvelope(refreshed.entitlement)).payload.type, 'trial');
  void id;
});

test('eligibility: existing customers (registered before the promotion), purchasers, wrong country and the redemption limit', async () => {
  const w = await world(); await w.seedPlans();
  const oldS = await w.signup('old@example.com', 'inst-old00001'); // account exists before the promotion
  w.now += 5 * DAY;
  await createPromo(w, welcome({ countries: ['TN'], maxRedemptions: 1 }));
  assert.equal((await w.json(await activate(w, oldS))).promotion, null, 'existing customers do not get the new-customer offer');
  const fr = await w.signup('fr@example.com', 'inst-fr000001');
  assert.equal((await w.json(await activate(w, fr))).promotion, null, 'country not eligible');
  w.db.raw.prepare("UPDATE customers SET country = 'FR'").run();
  const tn1 = await w.signup('tn1@example.com', 'inst-tn000001'); w.db.raw.prepare("UPDATE customers SET country = 'TN' WHERE id = ?").run(tn1.account.id);
  assert.ok((await w.json(await activate(w, tn1))).promotion);
  const tn2 = await w.signup('tn2@example.com', 'inst-tn000002'); w.db.raw.prepare("UPDATE customers SET country = 'TN' WHERE id = ?").run(tn2.account.id);
  assert.equal((await w.json(await activate(w, tn2))).promotion, null, 'maximum redemptions reached');
});

test('paused / draft / scheduled promotions allocate nothing; pausing keeps offers already given', async () => {
  const w = await world(); await w.seedPlans();
  const id = await createPromo(w, welcome(), false);
  const a = await w.signup('a@example.com', 'inst-a0000001');
  assert.equal((await w.json(await activate(w, a))).promotion, null, 'draft');
  await w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: 'activate' } });
  const b = await w.signup('b@example.com', 'inst-b0000001');
  assert.ok((await w.json(await activate(w, b))).promotion);
  await w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: 'pause' } });
  const c = await w.signup('c@example.com', 'inst-c0000001');
  assert.equal((await w.json(await activate(w, c))).promotion, null, 'paused');
  assert.ok((await status(w, b)).promotion, 'b keeps the offer already granted');
});

test('other triggers: registration, e-mail verification and admin assignment; several products share one engine', async () => {
  const w = await world(); await w.seedPlans();
  w.db.raw.exec("INSERT INTO products (id, name) VALUES ('smartmanager.ai', 'SmartManager AI Agent')");
  w.db.raw.exec("INSERT INTO plans (id, product_id, name, type, price_minor, currency, provider, provider_product_id) VALUES ('ai-year', 'smartmanager.ai', 'AI yearly', 'annual', 12000, 'USD', 'dodo', 'pdt_ai')");
  const reg = await createPromo(w, welcome({ name: 'Registration offer', trigger: 'registration', durationHours: 24, products: [{ productId: P }, { productId: 'smartmanager.ai' }] }));
  const s = await w.signup('reg@example.com', 'inst-reg00001');
  const st = await status(w, s); assert.ok(st.promotion);
  const ai = await w.json(await w.req('GET', '/v1/promotions/status?productId=smartmanager.ai', { token: s.token }));
  assert.ok(ai.promotion); assert.equal(ai.promotion.plans[0].planId, 'ai-year'); assert.equal(ai.promotion.plans[0].finalPriceMinor, 9600);
  // admin assignment to an existing customer
  const manual = await createPromo(w, welcome({ name: 'Manual', trigger: 'admin', eligibility: 'all', percent: 50 }));
  const old = await w.signup('later@example.com', 'inst-late0001');
  assert.equal((await w.json(await w.req('POST', `/admin/api/promotions/${manual}/assign`, { admin: true, body: { email: 'later@example.com', productId: P } }))).created, 1);
  assert.equal((await w.req('POST', `/admin/api/promotions/${manual}/assign`, { admin: true, body: { email: 'ghost@example.com' } })).status, 404);
  assert.ok((await status(w, old)).promotion);
  void reg;
});

test('discounted checkout: the server asks Dodo for the discount, attaches it, and the client cannot change the price', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('buyer@example.com', 'inst-buy00001'); await activate(w, s);
  const co = await checkout(w, s, 'lifetime', { priceMinor: 1, discountPercent: 99, amount: 1, discount_code: 'FREE', promotionPercent: 100 });
  assert.equal(co.status, 200);
  assert.deepEqual(co.body.promotion, { listPriceMinor: 9900, discountMinor: 1980, finalPriceMinor: 7920, currency: 'USD' });
  assert.equal(w.discounts.length, 1);
  const d = w.discounts[0];
  assert.equal(d.type, 'percentage'); assert.equal(d.amount, 2000, 'basis points'); assert.equal(d.usage_limit, 1); assert.deepEqual(d.restricted_to, ['pdt_life']);
  assert.ok(Date.parse(d.expires_at) <= w.now + 3 * HOUR + 1);
  const sent = w.checkouts.at(-1);
  assert.deepEqual(sent.discount_codes, [d.code]); assert.equal(sent.product_cart[0].product_id, 'pdt_life');
  assert.ok(!('amount' in sent) && !('discount_code' in sent), 'no client-controlled price fields reach Dodo');
  const pay = row(w, 'SELECT * FROM payments WHERE id = ?', co.body.paymentRef);
  assert.equal(pay.list_price_minor, 9900); assert.equal(pay.expected_minor, 7920);
  assert.equal(row(w, 'SELECT state FROM promotion_checkouts WHERE payment_id = ?', co.body.paymentRef).state, 'initiated');
  // creating a checkout does NOT consume the offer
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'active');
  // retry: same offer, the same single-use code is reused (no clutter), still no new countdown
  const again = await checkout(w, s); assert.equal(again.status, 200); assert.equal(w.discounts.length, 1);
  assert.deepEqual(w.checkouts.at(-1).discount_codes, [d.code]);
});

test('regular checkout is unchanged: no promotion, or paying the regular price on purpose', async () => {
  const w = await world(); await w.seedPlans();
  const s = await w.signup('plain@example.com', 'inst-pln00001');
  const a = await checkout(w, s); assert.equal(a.status, 200); assert.equal(a.body.promotion, undefined);
  assert.equal(w.discounts.length, 0); assert.ok(!('discount_codes' in w.checkouts.at(-1)));
  assert.equal(row(w, 'SELECT promotion_entitlement_id AS x FROM payments').x, null);
  await createPromo(w); const t = await w.signup('promo@example.com', 'inst-prm00001'); await activate(w, t);
  const reg = await checkout(w, t, 'lifetime', { promotion: false });
  assert.equal(reg.body.promotion, undefined); assert.equal(w.discounts.length, 0);
});

test('offer limited to some plans: other plans use the regular checkout', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w, welcome({ products: [{ productId: P, planIds: ['lifetime'] }] })); w.now += 1000;
  const s = await w.signup('plans@example.com', 'inst-pl000001'); const st = await w.json(await activate(w, s));
  assert.deepEqual(st.promotion.plans.map((p) => p.planId), ['lifetime']);
  const annual = await checkout(w, s, 'annual'); assert.equal(annual.body.promotion, undefined); assert.equal(w.discounts.length, 0);
  assert.ok((await checkout(w, s, 'lifetime')).body.promotion);
});

test('an expired offer cannot be used for checkout (regular price only); a checkout started inside the window can finish', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('late@example.com', 'inst-lt000001'); await activate(w, s);
  const t0 = w.now;
  w.now = t0 + 72 * HOUR - 60_000;
  const open = await checkout(w, s); assert.ok(open.body.promotion);
  w.now = t0 + 72 * HOUR + 10 * 60_000; // the customer pays 11 minutes after the window closed (within the 30 min grace of the code)
  const ok = await succeed(w, open.body, 7920); assert.equal(ok.res.outcome, 'entitlement_created');
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'redeemed');
  const w2 = await world(); await w2.seedPlans(); await createPromo(w2); w2.now += 1000;
  const s2 = await w2.signup('late2@example.com', 'inst-lt000002'); await activate(w2, s2); w2.now += 73 * HOUR;
  const reg = await checkout(w2, s2); assert.equal(reg.body.promotion, undefined); assert.equal(w2.discounts.length, 0);
});

test('payment verified: correct discounted amount -> entitlement + offer REDEEMED with a redemption record; replays change nothing', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('paid@example.com', 'inst-pd000001'); await activate(w, s);
  const co = await checkout(w, s);
  const { ev, res } = await succeed(w, co.body, 7920, { id: 'pay_dodo_ok' });
  assert.equal(res.outcome, 'entitlement_created');
  const ent = row(w, 'SELECT * FROM promotion_entitlements'); assert.equal(ent.status, 'redeemed'); assert.equal(ent.payment_id, co.body.paymentRef); assert.ok(ent.redeemed_at);
  const red = row(w, 'SELECT * FROM promotion_redemptions');
  assert.deepEqual([red.regular_price_minor, red.discount_minor, red.paid_minor, red.currency, red.provider_payment_id, red.plan_id, red.status], [9900, 1980, 7920, 'USD', 'pay_dodo_ok', 'lifetime', 'redeemed']);
  assert.equal(row(w, 'SELECT state FROM promotion_checkouts').state, 'succeeded');
  // license activated by the existing machinery
  const sum = (await w.verifyEnvelope((await w.json(await w.req('POST', '/v1/entitlement/refresh', { body: { installationId: s.installationId, deviceKey: s.deviceKey } }))).entitlement)).payload;
  assert.equal(sum.type, 'lifetime'); assert.equal(sum.source, 'payment');
  // replay (same event, new event id, same provider payment) -> nothing new
  assert.equal((await w.json(await post(w, ev))).duplicate, true);
  assert.equal((await w.json(await post(w, await w.signWebhook(JSON.parse(ev.raw), { id: 'evt_again' })))).outcome, 'duplicate');
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM promotion_redemptions').n, 1); assert.equal(row(w, 'SELECT COUNT(*) AS n FROM entitlements').n, 1);
  // after redemption the offer is gone and cannot be used again
  const st = await status(w, s); assert.equal(st.promotion, null); assert.equal(st.last.status, 'redeemed');
  assert.equal((await checkout(w, s)).body.promotion, undefined);
});

test('wrong amount is rejected: underpaying a promotional checkout never activates the license nor redeems the offer', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('cheat@example.com', 'inst-ch000001'); await activate(w, s);
  const co = await checkout(w, s);
  assert.equal((await succeed(w, co.body, 5000)).res.outcome, 'amount_mismatch');
  assert.equal((await succeed(w, co.body, 7920, { currency: 'EUR' })).res.outcome, 'currency_mismatch');
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM entitlements').n, 0); assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'active');
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM promotion_redemptions').n, 0);
  assert.equal(row(w, 'SELECT state FROM promotion_checkouts').state, 'failed');
  // tax-inclusive total above the expected amount is fine
  const co2 = await checkout(w, s); assert.equal((await succeed(w, co2.body, 8400)).res.outcome, 'entitlement_created');
});

test('failed, cancelled and abandoned payments do not consume the offer or restart the countdown; the customer can try again', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('retry@example.com', 'inst-rt000001'); await activate(w, s);
  const t0 = (await status(w, s)).promotion.activatedAt;
  const c1 = await checkout(w, s);
  const failed = await w.signWebhook({ type: 'payment.failed', data: { payment_id: 'pay_f1', metadata: { payment_ref: c1.body.paymentRef } } });
  assert.equal((await w.json(await post(w, failed))).outcome, 'payment_failed');
  assert.equal(row(w, 'SELECT state FROM promotion_checkouts WHERE payment_id = ?', c1.body.paymentRef).state, 'failed');
  w.now += HOUR;
  const c2 = await checkout(w, s); // abandoned: never completed
  const processing = await w.signWebhook({ type: 'payment.processing', data: { payment_id: 'pay_p2', metadata: { payment_ref: c2.body.paymentRef } } });
  assert.equal((await w.json(await post(w, processing))).outcome, 'processing');
  assert.equal(row(w, 'SELECT state FROM promotion_checkouts WHERE payment_id = ?', c2.body.paymentRef).state, 'pending');
  const st = await status(w, s); assert.equal(st.promotion.activatedAt, t0); assert.equal(st.promotion.expiresAt, t0 + 72 * HOUR);
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'active');
  const c3 = await checkout(w, s); assert.ok(c3.body.promotion);
  assert.equal((await succeed(w, c3.body, 7920)).res.outcome, 'entitlement_created');
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM promotion_redemptions').n, 1);
});

test('one customer cannot use another customer\'s promotion', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const a = await w.signup('a@example.com', 'inst-aa000001'); await activate(w, a);
  const b = await w.signup('b@example.com', 'inst-bb000001');
  const co = await checkout(w, b); assert.equal(co.body.promotion, undefined, "b has no offer: regular checkout");
  assert.equal(w.discounts.length, 0);
  assert.equal((await status(w, b)).promotion, null);
  assert.equal((await w.req('GET', '/v1/promotions/status')).status, 401);
  assert.equal((await w.req('POST', '/v1/promotions/activate', { body: { productId: P } })).status, 401);
});

test('dodo failures never leave a half-priced state: if the discount cannot be created the checkout fails (no silent full price)', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('err@example.com', 'inst-er000001'); await activate(w, s);
  const real = w.fetch; w.fetch = async (url, init) => (String(url).endsWith('/discounts') ? new Response('{}', { status: 500 }) : real(url, init));
  const co = await checkout(w, s); assert.equal(co.status, 502); assert.equal(co.body.error, 'promotion_unavailable');
  assert.equal(row(w, "SELECT COUNT(*) AS n FROM payments WHERE status = 'failed'").n, 1);
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'active');
  w.fetch = real; assert.ok((await checkout(w, s)).body.promotion, 'works again once Dodo does');
});

test('refund marks the redemption refunded (the offer stays used)', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const s = await w.signup('refund@example.com', 'inst-rf000001'); await activate(w, s);
  const co = await checkout(w, s); await succeed(w, co.body, 7920, { id: 'pay_rf' });
  const ev = await w.signWebhook({ type: 'refund.succeeded', data: { payment_id: 'pay_rf' } });
  assert.equal((await w.json(await post(w, ev))).outcome, 'refunded');
  assert.equal(row(w, 'SELECT status FROM promotion_redemptions').status, 'refunded');
  assert.equal(row(w, 'SELECT status FROM promotion_entitlements').status, 'redeemed');
});

test('edits and pausing never change an offer a customer already holds; an admin can cancel one explicitly', async () => {
  const w = await world(); await w.seedPlans();
  const id = await createPromo(w); w.now += 1000;
  const s = await w.signup('keep@example.com', 'inst-kp000001'); await activate(w, s);
  await w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: 'end' } });
  const st = await status(w, s); assert.equal(st.promotion.percent, 20); assert.ok(st.promotion.remainingMs > 0);
  const d = await w.json(await w.req('GET', '/admin/api/promotions/' + id, { admin: true }));
  assert.equal((await w.req('POST', `/admin/api/promotion-entitlements/${d.entitlements[0].id}/cancel`, { admin: true, body: { note: 'abuse' } })).status, 200);
  assert.equal((await status(w, s)).promotion, null);
  assert.equal((await w.req('POST', `/admin/api/promotion-entitlements/${d.entitlements[0].id}/cancel`, { admin: true, body: {} })).status, 409);
});

test('reminders: only customers who opted in, one e-mail per threshold (48h / 24h / 6h), in their language; expiry marks the offer expired', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w); w.now += 1000;
  const a = await w.signup('yes@example.com', 'inst-yy000001'); const b = await w.signup('no@example.com', 'inst-nn000001');
  await activate(w, a); await activate(w, b);
  await w.req('POST', '/v1/account/preferences', { token: a.token, body: { marketingOptIn: true, language: 'fr' } });
  const sent = []; const send = async (to, subject, text) => sent.push({ to, subject, text });
  const t0 = (await status(w, a)).promotion.activatedAt;
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 10 * HOUR)).sent, 0, 'more than 48h left');
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 25 * HOUR)).sent, 1); // 47h left
  assert.equal(sent[0].to, 'yes@example.com'); assert.match(sent[0].text, /20%/); assert.match(sent[0].subject, /toujours disponible/);
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 26 * HOUR)).sent, 0, 'not twice');
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 49 * HOUR)).sent, 1); // 23h left -> 24h reminder
  assert.match(sent[1].subject, /expire demain/);
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 67 * HOUR)).sent, 1); // 5h left -> last chance
  assert.match(sent[2].subject, /Dernière chance/);
  assert.equal((await runPromotionCron(w.store, w.env, send, t0 + 71 * HOUR)).sent, 0);
  await runPromotionCron(w.store, w.env, send, t0 + 73 * HOUR);
  assert.equal(row(w, "SELECT COUNT(*) AS n FROM promotion_entitlements WHERE status = 'expired'").n, 2);
  assert.ok(!sent.some((m) => m.to === 'no@example.com'), 'no marketing e-mail without consent');
});

test('analytics: funnel (initiated / pending / succeeded / failed / expired), conversion, revenue, breakdowns, filters and CSV', async () => {
  const w = await world(); await w.seedPlans();
  const id = await createPromo(w); w.now += 1000;
  const mk = async (email, i, country) => { const s = await w.signup(email, 'inst-an00000' + i); w.db.raw.prepare('UPDATE customers SET country = ? WHERE id = ?').run(country, s.account.id); await activate(w, s); return s; };
  const s1 = await mk('a1@example.com', 1, 'TN'); const s2 = await mk('a2@example.com', 2, 'TN'); const s3 = await mk('a3@example.com', 3, 'DZ'); await mk('a4@example.com', 4, 'DZ');
  const c1 = await checkout(w, s1); w.now += 2 * HOUR; await succeed(w, c1.body, 7920);  // converts after 2h
  const c2 = await checkout(w, s2);                                                          // abandoned
  const c3 = await checkout(w, s3);
  await post(w, await w.signWebhook({ type: 'payment.failed', data: { payment_id: 'pf', metadata: { payment_ref: c3.body.paymentRef } } }));
  const a = await w.json(await w.req('GET', '/admin/api/promotions/analytics?groupBy=promotion', { admin: true }));
  const r = a.rows[0];
  assert.equal(r.group, id); assert.equal(r.currency, 'USD'); assert.equal(r.allocated, 4); assert.equal(r.redeemed, 1); assert.equal(r.conversionRate, 0.25);
  assert.equal(r.revenueMinor, 7920); assert.equal(r.regularValueMinor, 9900); assert.equal(r.discountMinor, 1980); assert.equal(r.avgRevenuePerCustomerMinor, 7920);
  assert.ok(Math.abs(r.avgHoursToPurchase - 2) < 0.3);
  assert.deepEqual([a.funnel.initiated, a.funnel.succeeded, a.funnel.failed], [1, 1, 1], 'abandoned checkouts are not conversions');
  const byCountry = await w.json(await w.req('GET', '/admin/api/promotions/analytics?groupBy=country', { admin: true }));
  assert.deepEqual(byCountry.rows.map((x) => [x.group, x.allocated, x.redeemed]), [['DZ', 2, 0], ['TN', 2, 1]]);
  const only = await w.json(await w.req('GET', '/admin/api/promotions/analytics?groupBy=plan&country=TN', { admin: true }));
  assert.equal(only.rows.reduce((t, x) => t + x.redeemed, 0), 1);
  const cohort = await w.json(await w.req('GET', '/admin/api/promotions/analytics?groupBy=cohort', { admin: true })); assert.match(cohort.rows[0].group, /^2026-12$/);
  const csv = await w.req('GET', '/admin/api/promotions/analytics?format=csv', { admin: true });
  assert.match(csv.headers.get('content-type'), /text\/csv/); assert.match(await csv.text(), /^group,currency,eligible_allocated/);
  const ov = await w.json(await w.req('GET', '/admin/api/promotions/overview', { admin: true }));
  assert.equal(ov.eligibleCustomers, 4); assert.equal(ov.redeemed, 1); assert.equal(ov.byStatus.active, 1); assert.equal(ov.discountedSalesMinorByCurrency.USD, 7920);
  void s2; void c2;
});

test('OTP: 5-minute default expiry (configurable), attempt limit, resend cooldown, single use, e-mail is the only account key', async () => {
  const w = await world();
  const r = await w.json(await w.req('POST', '/v1/auth/otp/request', { body: { email: 'otp@example.com' } }));
  assert.equal(r.expiresInSeconds, 300);
  assert.equal((await w.req('POST', '/v1/auth/otp/request', { body: { email: 'otp@example.com' } })).status, 429);
  w.now += 301_000;
  assert.equal((await w.req('POST', '/v1/auth/otp/verify', { body: { email: 'otp@example.com', code: w.mails[0].code } })).status, 401, 'expired');
  const w2 = await world({ OTP_TTL_SECONDS: '120' });
  assert.equal((await w2.json(await w2.req('POST', '/v1/auth/otp/request', { body: { email: 'o2@example.com' } }))).expiresInSeconds, 120);
  for (let i = 0; i < 5; i++) assert.equal((await w2.req('POST', '/v1/auth/otp/verify', { body: { email: 'o2@example.com', code: '000000' } })).status, 401);
  assert.equal((await w2.req('POST', '/v1/auth/otp/verify', { body: { email: 'o2@example.com', code: w2.mails[0].code } })).status, 401, 'locked after too many attempts');
  const w3 = await world();
  const a = await w3.signup('Same@Example.com', 'inst-s0000001'); const b = await w3.signup('same@example.com', 'inst-s0000002');
  assert.equal(a.account.id, b.account.id); assert.equal(w3.db.raw.prepare('SELECT COUNT(*) AS n FROM customers').get().n, 1);
  // the stored code is a hash
  assert.equal(w3.db.raw.prepare('SELECT COUNT(*) AS n FROM otp_codes').get().n, 0, 'used codes are removed');
});

test('subscription plans: the welcome offer discounts the FIRST payment only (subscription_cycles = 1); one-time plans send no cycles', async () => {
  const w = await world(); await w.seedPlans();
  await createPromo(w);
  const s = await w.signup('sub@example.com', 'inst-sub00001');
  await activate(w, s);
  const m = await checkout(w, s, 'monthly');
  assert.equal(m.status, 200, JSON.stringify(m.body));
  assert.equal(w.discounts.at(-1).subscription_cycles, 1);
  const l = await checkout(w, s, 'lifetime');
  assert.equal(l.status, 200);
  assert.equal(w.discounts.at(-1).subscription_cycles, undefined);
});
