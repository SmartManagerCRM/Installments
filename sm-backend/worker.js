/**
 * SmartManager activation backend (Cloudflare Worker + D1). Single file, no dependencies.
 *
 * What it does: passwordless e-mail accounts (OTP), server-authoritative free trial, signed entitlements, hosted-checkout
 * payments through a provider interface (Dodo Payments adapter included), webhook processing (signature, server-side
 * verification, idempotency), and an admin API + page ("Application Activations") with a full audit log.
 * What it never does: store or receive the shop's business data (customers/contracts/payments of the retailer),
 * grant anything from a redirect URL, or hold card data.
 *
 * Bindings / variables (see README.md):
 *   DB                         D1 database (schema.sql)
 *   ENTITLEMENT_SIGNING_KEY    secret  base64 PKCS#8 ECDSA P-256 private key (public half is bundled in the app)
 *   APP_SECRET                 secret  random string (pepper for OTP / session hashes)
 *   RESEND_API_KEY, MAIL_FROM  secret / var  e-mail delivery of OTP codes
 *   DODO_API_KEY, DODO_WEBHOOK_SECRET, DODO_ENV ("test"|"live")   payment provider
 *   ADMIN_TOKENS               secret  JSON {"adminId":"<sha256 hex of that admin's token>"}
 *   PUBLIC_URL                 var     https origin of this worker (checkout return page)
 *   TRIAL_DAYS (7), GRACE_DAYS (7, subscriptions), SESSION_DAYS (90), DEFAULT_PRODUCT_ID
 *
 * Multi-product: one deployment serves every SmartManager app (smartmanager.installments, smartmanager.loyalty, ...). Products, plans,
 * trial length, entitlements and the AI assistant's tool set are all per product.
 */

import * as promo from './promotions.js';

const enc = new TextEncoder();
const DAY = 86_400_000;
export const FMT = 'SMI-ENT2';

// ------------------------------------------------------------------ helpers
export function canon(v) {
  if (v === null || typeof v !== 'object') return JSON.stringify(v);
  if (Array.isArray(v)) return '[' + v.map(canon).join(',') + ']';
  return '{' + Object.keys(v).sort().map((k) => JSON.stringify(k) + ':' + canon(v[k])).join(',') + '}';
}
export function b64uEncode(bytes) {
  let s = ''; for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
export function b64Decode(text) {
  const s = atob(String(text).replace(/\s+/g, '').replace(/-/g, '+').replace(/_/g, '/'));
  const out = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i); return out;
}
const hexOf = (u8) => Array.from(u8, (b) => b.toString(16).padStart(2, '0')).join('');
const randomBytes = (n) => crypto.getRandomValues(new Uint8Array(n));
export async function sha256Hex(text) { return hexOf(new Uint8Array(await crypto.subtle.digest('SHA-256', enc.encode(text)))); }
export function constantTimeEqual(a, b) {
  a = String(a); b = String(b);
  let d = a.length ^ b.length;
  for (let i = 0; i < Math.max(a.length, b.length); i++) d |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return d === 0;
}
export const newId = (prefix) => prefix + '_' + hexOf(randomBytes(12));
export const EMAIL_RE = /^[^\s@]{1,64}@[^\s@]{1,190}\.[^\s@]{2,}$/;
export const normEmail = (e) => String(e || '').trim().toLowerCase();
const ID_RE = /^[A-Za-z0-9_-]{8,64}$/;
export const json = (obj, status = 200, extra = {}) => new Response(JSON.stringify(obj), { status, headers: { 'content-type': 'application/json', 'cache-control': 'no-store', ...extra } });
export class HttpError extends Error { constructor(code, status = 400) { super(code); this.code = code; this.status = status; } }

function rawToDer(raw) {
  const trim = (x) => { let i = 0; while (i < x.length - 1 && x[i] === 0) i++; x = x.slice(i); return x[0] & 0x80 ? Uint8Array.from([0, ...x]) : x; };
  const r = trim(raw.slice(0, 32)), s = trim(raw.slice(32, 64));
  const body = [0x02, r.length, ...r, 0x02, s.length, ...s];
  return Uint8Array.from([0x30, body.length, ...body]);
}

// ------------------------------------------------------------------ signed entitlements
let signerCache = null;
async function signerFor(env) {
  if (signerCache && signerCache.key === env.ENTITLEMENT_SIGNING_KEY) return signerCache;
  const priv = await crypto.subtle.importKey('pkcs8', b64Decode(env.ENTITLEMENT_SIGNING_KEY), { name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign']);
  const jwk = await crypto.subtle.exportKey('jwk', priv);
  const pub = await crypto.subtle.importKey('jwk', { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y, ext: true }, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['verify']);
  const spki = new Uint8Array(await crypto.subtle.exportKey('spki', pub));
  signerCache = { key: env.ENTITLEMENT_SIGNING_KEY, priv, kid: (await sha256HexBytes(spki)).slice(0, 8) };
  return signerCache;
}
async function sha256HexBytes(u8) { return hexOf(new Uint8Array(await crypto.subtle.digest('SHA-256', u8))); }
export function _resetForTests() { signerCache = null; }

/** Envelope the app verifies offline: {alg:"ES256", fmt:"SMI-ENT2", kid, payload(b64url JSON), sig(b64url DER), v:2}. */
export async function signEntitlement(payload, env) {
  const s = await signerFor(env);
  const bytes = enc.encode(canon(payload));
  const raw = new Uint8Array(await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, s.priv, bytes));
  return canon({ alg: 'ES256', fmt: FMT, kid: s.kid, payload: b64uEncode(bytes), sig: b64uEncode(rawToDer(raw)), v: 2 });
}

// ------------------------------------------------------------------ storage (D1 / SQLite). Multi-step changes use db.batch (atomic).
export class Store {
  constructor(db) { this.db = db; }
  q(sql, ...args) { return this.db.prepare(sql).bind(...args); }
  first(sql, ...args) { return this.q(sql, ...args).first(); }
  async all(sql, ...args) { return (await this.q(sql, ...args).all()).results || []; }
  run(sql, ...args) { return this.q(sql, ...args).run(); }
  batch(list) { return this.db.batch(list); }
  product(id) { return this.first('SELECT * FROM products WHERE id = ?', id); }
  plan(id) { return this.first('SELECT * FROM plans WHERE id = ?', id); }
  plans(productId) { return this.all('SELECT * FROM plans WHERE product_id = ? AND active = 1 ORDER BY price_minor', productId); }
  customerById(id) { return this.first('SELECT * FROM customers WHERE id = ?', id); }
  customerByEmail(email) { return this.first('SELECT * FROM customers WHERE email = ?', email); }
  installation(id) { return this.first('SELECT * FROM installations WHERE id = ?', id); }
  async rateHit(key, windowMs, limit, now) {
    const row = await this.first('SELECT * FROM rate_limits WHERE key = ?', key);
    if (!row || now - row.window_start >= windowMs) { await this.run('INSERT OR REPLACE INTO rate_limits (key, window_start, count) VALUES (?, ?, 1)', key, now); return true; }
    if (row.count >= limit) return false;
    await this.run('UPDATE rate_limits SET count = count + 1 WHERE key = ?', key);
    return true;
  }
}

// ------------------------------------------------------------------ entitlement resolution
const ACTIVE_STATES = new Set(['active']);
/** True when the entitlement currently grants access (server view, incl. grace for subscriptions). */
export function grants(e, now) {
  if (!e || !ACTIVE_STATES.has(e.status)) return false;
  if (e.starts_at > now) return false;
  if (e.expires_at == null) return true;
  return now <= e.expires_at + (e.grace_days || 0) * DAY;
}
const rank = (e) => (e.expires_at == null ? Number.MAX_SAFE_INTEGER : e.expires_at);

export async function trialDays(store, env, productId) {
  const p = await store.product(productId);
  return Number(p && p.trial_days != null ? p.trial_days : env.TRIAL_DAYS || 7);
}

/** What this installation is entitled to right now: best paid/manual entitlement, else the trial, else nothing. */
export async function resolveForInstallation(store, env, installation, now) {
  const trial = await store.first('SELECT * FROM trials WHERE product_id = ? AND device_key_hash = ?', installation.product_id, installation.device_key_hash);
  let paid = [];
  if (installation.customer_id) paid = await store.all('SELECT * FROM entitlements WHERE customer_id = ? AND product_id = ?', installation.customer_id, installation.product_id);
  const live = paid.filter((e) => grants(e, now)).sort((a, b) => rank(b) - rank(a));
  if (live[0]) return { kind: 'entitlement', row: live[0], all: paid, trial };
  // A suspended/revoked paid entitlement must be visible to the app (explains why access is locked) and blocks the trial fallback.
  const blocked = paid.filter((e) => e.status === 'suspended' || e.status === 'revoked').sort((a, b) => b.updated_at - a.updated_at)[0];
  if (blocked) return { kind: 'entitlement', row: blocked, all: paid, trial };
  if (trial) return { kind: 'trial', row: trial, all: paid, trial };
  const lapsed = paid.sort((a, b) => b.updated_at - a.updated_at)[0];
  return lapsed ? { kind: 'entitlement', row: lapsed, all: paid, trial } : { kind: 'none', all: paid, trial };
}

export async function signedEntitlementFor(store, env, installation, now) {
  const r = await resolveForInstallation(store, env, installation, now);
  const base = { v: 2, productId: installation.product_id, installationId: installation.id, customerId: installation.customer_id || null, serverTime: now, issuedAt: now };
  let payload;
  if (r.kind === 'trial') {
    payload = { ...base, entitlementId: 'trial_' + r.row.id, type: 'trial', planId: null, source: 'trial', graceDays: 0, startsAt: r.row.started_at, expiresAt: r.row.expires_at, status: now <= r.row.expires_at ? 'active' : 'expired' };
  } else if (r.kind === 'entitlement') {
    const e = r.row;
    const status = e.status === 'active' ? (grants(e, now) ? 'active' : 'expired') : e.status;
    payload = { ...base, entitlementId: e.id, type: e.type, planId: e.plan_id, source: e.source, graceDays: e.grace_days, startsAt: e.starts_at, expiresAt: e.expires_at, status };
  } else {
    payload = { ...base, entitlementId: null, type: 'none', planId: null, source: 'none', graceDays: 0, startsAt: now, expiresAt: now, status: 'expired' };
  }
  return { payload, envelope: await signEntitlement(payload, env) };
}

// ------------------------------------------------------------------ e-mail OTP (passwordless accounts)
const OTP_ATTEMPTS = 5, OTP_MIN_GAP = 60_000, OTP_PER_HOUR = 5;
const otpTtl = (env) => Math.min(Math.max(Number(env.OTP_TTL_SECONDS) || 300, 60), 1800) * 1000;
export async function sendMail(env, fetchFn, to, subject, text) {
  if (!env.RESEND_API_KEY || !env.MAIL_FROM) throw new HttpError('email_not_configured', 503);
  const res = await fetchFn('https://api.resend.com/emails', {
    method: 'POST', headers: { authorization: 'Bearer ' + env.RESEND_API_KEY, 'content-type': 'application/json' },
    body: JSON.stringify({ from: env.MAIL_FROM, to: Array.isArray(to) ? to : [to], subject, text }),
  });
  if (!res.ok) throw new HttpError('email_send_failed', 502);
}
/**
 * Owner notifications ("someone registered", "someone paid"). Recipients come from ADMIN_NOTIFY_EMAILS (comma separated; nothing is sent when unset).
 * Best effort by design: a mail problem must never fail a sign-in or a payment webhook (the provider would retry a paid event forever).
 */
export async function notifyAdmins(env, fetchFn, subject, lines) {
  try {
    const to = String(env.ADMIN_NOTIFY_EMAILS || '').split(/[\s,;]+/).map((x) => x.trim().toLowerCase()).filter((x) => EMAIL_RE.test(x));
    if (!to.length) return false;
    const text = lines.filter(Boolean).join('\n');
    await sendMail(env, fetchFn, [...new Set(to)], 'SmartManager alert: ' + subject, text);
    return true;
  } catch (e) {
    console.error('admin notification failed', e && e.code ? e.code : 'error');
    return false;
  }
}
const money = (minor, cur) => (minor == null ? 'n/a' : `${(minor / 100).toFixed(2)} ${cur || ''}`.trim());
const stamp = (ms) => new Date(ms).toISOString().replace('T', ' ').slice(0, 16) + ' UTC';

const newCode = () => String(new DataView(randomBytes(4).buffer).getUint32(0) % 1_000_000).padStart(6, '0');
const otpHash = (env, email, code) => sha256Hex(`${env.APP_SECRET}|otp|${email}|${code}`);

async function otpRequest(store, env, fetchFn, body, ip, now) {
  const email = normEmail(body.email);
  if (!EMAIL_RE.test(email)) throw new HttpError('bad_email');
  if (!(await store.rateHit('otp-ip:' + ip, 3_600_000, 30, now))) throw new HttpError('rate_limited', 429);
  const prev = await store.first('SELECT * FROM otp_codes WHERE email = ?', email);
  let hourStart = now, hourCount = 1;
  if (prev) {
    if (now - prev.sent_at < OTP_MIN_GAP) throw new HttpError('too_soon', 429);
    if (now - prev.hour_start < 3_600_000) { hourStart = prev.hour_start; hourCount = prev.hour_count + 1; if (hourCount > OTP_PER_HOUR) throw new HttpError('rate_limited', 429); }
  }
  const code = newCode();
  await store.run('INSERT OR REPLACE INTO otp_codes (email, code_hash, expires_at, attempts, sent_at, hour_start, hour_count) VALUES (?, ?, ?, 0, ?, ?, ?)',
    email, await otpHash(env, email, code), now + otpTtl(env), now, hourStart, hourCount);
  await sendMail(env, fetchFn, email, 'Your SmartManager sign-in code', `Your sign-in code is ${code}\n\nIt expires in ${Math.round(otpTtl(env) / 60_000)} minutes. If you did not request it, ignore this e-mail.`);
  return { sent: true, expiresInSeconds: otpTtl(env) / 1000 };
}

async function otpVerify(store, env, body, now) {
  const email = normEmail(body.email), code = String(body.code || '').trim();
  if (!EMAIL_RE.test(email) || !/^\d{6}$/.test(code)) throw new HttpError('bad_request');
  const row = await store.first('SELECT * FROM otp_codes WHERE email = ?', email);
  if (!row || row.expires_at < now || row.attempts >= OTP_ATTEMPTS) throw new HttpError('invalid_code', 401);
  await store.run('UPDATE otp_codes SET attempts = attempts + 1 WHERE email = ?', email);
  if (!constantTimeEqual(await otpHash(env, email, code), row.code_hash)) throw new HttpError('invalid_code', 401);
  await store.run('DELETE FROM otp_codes WHERE email = ?', email);
  let customer = await store.customerByEmail(email);
  if (!customer) {
    customer = { id: newId('cus'), email, email_verified: 1, created_at: now, last_login_at: now, _new: true };
    await store.run('INSERT INTO customers (id, email, email_verified, created_at, last_login_at) VALUES (?, ?, 1, ?, ?)', customer.id, email, now, now);
  } else {
    customer._wasUnverified = !customer.email_verified;
    await store.run('UPDATE customers SET email_verified = 1, last_login_at = ? WHERE id = ?', now, customer.id);
  }
  return customer;
}

async function startSession(store, env, customerId, installationId, now) {
  const token = b64uEncode(randomBytes(32));
  const exp = now + Number(env.SESSION_DAYS || 90) * DAY;
  await store.run('INSERT INTO sessions (token_hash, customer_id, installation_id, created_at, expires_at, last_used) VALUES (?, ?, ?, ?, ?, ?)',
    await sha256Hex(`${env.APP_SECRET}|sess|${token}`), customerId, installationId || null, now, exp, now);
  return token;
}
async function authenticate(request, store, env, now, required = true) {
  const m = /^Bearer\s+([A-Za-z0-9_-]{20,100})$/.exec(request.headers.get('authorization') || '');
  if (!m) { if (required) throw new HttpError('unauthorized', 401); return null; }
  const s = await store.first('SELECT * FROM sessions WHERE token_hash = ?', await sha256Hex(`${env.APP_SECRET}|sess|${m[1]}`));
  if (!s || s.expires_at < now) { if (required) throw new HttpError('unauthorized', 401); return null; }
  const customer = await store.customerById(s.customer_id);
  if (!customer) throw new HttpError('unauthorized', 401);
  return { customer, session: s };
}

// ------------------------------------------------------------------ account deletion (customer-initiated, also reachable from the public web page)
/**
 * Deletes the customer's personal data and ends their access. The customer row stays as an anonymous tombstone (random id, no e-mail, no country,
 * no language, no consent flag) because payment records must be kept for accounting and refunds. What happens:
 *  - recurring billing is cancelled first (if that fails nothing else changes and the customer can retry);
 *  - all sessions and pending sign-in codes are deleted, installations / trials are unlinked from the person;
 *  - active licenses are revoked (a deleted account cannot restore a license);
 *  - promotion allocations are deleted.
 * Business data never reaches the backend, so there is nothing else to delete.
 */
export async function deleteAccount(store, env, fetchFn, customer, now) {
  const ents = await store.all('SELECT * FROM entitlements WHERE customer_id = ?', customer.id);
  const live = ents.filter((e) => e.status === 'active' || e.status === 'suspended');
  for (const e of live) {
    if (e.provider_subscription_id && (e.type === 'monthly' || e.type === 'annual')) await PROVIDERS.dodo.cancelSubscription(env, fetchFn, e.provider_subscription_id);
  }
  const email = customer.email;
  await store.batch([
    store.q('UPDATE entitlements SET status = \'revoked\', updated_at = ? WHERE customer_id = ? AND status IN (\'active\', \'suspended\')', now, customer.id),
    store.q('DELETE FROM sessions WHERE customer_id = ?', customer.id),
    store.q('DELETE FROM otp_codes WHERE email = ?', email),
    store.q('UPDATE installations SET customer_id = NULL WHERE customer_id = ?', customer.id),
    store.q('UPDATE trials SET customer_id = NULL WHERE customer_id = ?', customer.id),
    store.q('DELETE FROM business_activations WHERE customer_id = ?', customer.id),
    store.q('DELETE FROM promotion_entitlements WHERE customer_id = ?', customer.id),
    store.q('UPDATE customers SET email = ?, email_verified = 0, last_login_at = NULL, country = NULL, lang = NULL, marketing_optin = 0 WHERE id = ?', `deleted-${customer.id}@deleted.invalid`, customer.id),
    store.q('INSERT INTO admin_actions (admin_id, action, customer_id, note, at) VALUES (\'customer\', \'account_deleted\', ?, ?, ?)', customer.id, live.length ? `had ${live.length} active license(s), now revoked` : 'no active license', now),
  ]);
  await notifyAdmins(env, fetchFn, 'account deleted', [
    'A customer deleted their SmartManager account (personal data removed, licenses revoked).', '',
    `Customer id: ${customer.id}`, `Active licenses revoked: ${live.length}`, `When: ${stamp(now)}`,
  ]);
  return { ok: true, revokedLicenses: live.length };
}

// ------------------------------------------------------------------ installations + trial
/**
 * Registers (or re-registers) an installation. The 7-day trial starts at the FIRST successful registration of a device key
 * for a product and is keyed by that key, so a reinstall (new installation id) or a changed phone clock cannot restart it.
 * LIMITS (documented): wiping app data does not change the app-scoped device key, but a factory reset or a different phone
 * can obtain another trial unless the user signs in with an e-mail that already used one (see linkInstallation).
 */
async function registerInstallation(store, env, body, now) {
  const id = String(body.installationId || ''), productId = String(body.productId || env.DEFAULT_PRODUCT_ID || 'smartmanager.installments');
  if (!ID_RE.test(id) || !ID_RE.test(String(body.deviceKey || ''))) throw new HttpError('bad_request');
  const product = await store.product(productId);
  if (!product || !product.active) throw new HttpError('unknown_product', 404);
  const keyHash = await sha256Hex(`${env.APP_SECRET}|dev|${productId}|${body.deviceKey}`);
  let inst = await store.installation(id);
  if (inst && (inst.device_key_hash !== keyHash || inst.product_id !== productId)) throw new HttpError('installation_conflict', 409);
  if (!inst) {
    // Reinstall: inherit the account link of the previous installation of the same device, if any.
    const prev = await store.first('SELECT customer_id FROM installations WHERE product_id = ? AND device_key_hash = ? AND customer_id IS NOT NULL ORDER BY last_seen DESC', productId, keyHash);
    inst = { id, product_id: productId, device_key_hash: keyHash, customer_id: null, platform: String(body.platform || '').slice(0, 20), app_version: String(body.appVersion || '').slice(0, 30), first_seen: now, last_seen: now };
    await store.run('INSERT INTO installations (id, product_id, device_key_hash, customer_id, platform, app_version, first_seen, last_seen) VALUES (?, ?, ?, NULL, ?, ?, ?, ?)',
      id, productId, keyHash, inst.platform, inst.app_version, now, now);
    void prev; // account links are NOT inherited silently: the owner signs in again (verified identity before attaching anything)
  } else {
    await store.run('UPDATE installations SET last_seen = ?, app_version = ? WHERE id = ?', now, String(body.appVersion || inst.app_version || '').slice(0, 30), id);
  }
  const existing = await store.first('SELECT * FROM trials WHERE product_id = ? AND device_key_hash = ?', productId, keyHash);
  if (!existing) {
    const days = await trialDays(store, env, productId);
    await store.run('INSERT OR IGNORE INTO trials (id, product_id, device_key_hash, customer_id, started_at, expires_at) VALUES (?, ?, ?, NULL, ?, ?)', newId('trl'), productId, keyHash, now, now + days * DAY);
  }
  return store.installation(id);
}

/** Attaches an installation to a VERIFIED customer. Never touches local data; merges trial rights (no second free trial). */
async function linkInstallation(store, customer, installationId, now) {
  const inst = installationId ? await store.installation(installationId) : null;
  if (!inst) return null;
  await store.run('UPDATE installations SET customer_id = ?, last_seen = ? WHERE id = ?', customer.id, now, inst.id);
  const trial = await store.first('SELECT * FROM trials WHERE product_id = ? AND device_key_hash = ?', inst.product_id, inst.device_key_hash);
  if (trial) {
    const other = await store.first('SELECT * FROM trials WHERE customer_id = ? AND product_id = ? AND id != ? ORDER BY started_at ASC', customer.id, inst.product_id, trial.id);
    const expires = other ? Math.min(trial.expires_at, other.expires_at) : trial.expires_at;
    await store.run('UPDATE trials SET customer_id = ?, expires_at = ? WHERE id = ?', customer.id, expires, trial.id);
  }
  return store.installation(inst.id);
}

// ------------------------------------------------------------------ payment providers (provider-independent interface)
/**
 * A provider implements:
 *   createCheckout(env, fetchFn, {plan, customer, paymentRef, returnUrl}) -> {sessionId, checkoutUrl}
 *   verifyWebhook(env, rawBody, headers, nowMs) -> {id, type, data}         (throws on a bad signature / stale timestamp)
 *   normalize(event) -> {kind, providerPaymentId?, providerSubscriptionId?, paymentRef?}
 *   getPayment(env, fetchFn, id) -> {status, paymentRef, subscriptionId, amountMinor, currency}   (server-side verification)
 *   getSubscription(env, fetchFn, id) -> {status, nextBillingMs}
 */
export async function verifyStandardWebhook(secret, rawBody, headers, nowMs, toleranceMs = 300_000) {
  const id = headers.get('webhook-id'), ts = headers.get('webhook-timestamp'), sigHeader = headers.get('webhook-signature');
  if (!secret || !id || !ts || !sigHeader) throw new HttpError('bad_signature', 401);
  const tsMs = Number(ts) * 1000;
  if (!Number.isFinite(tsMs) || Math.abs(nowMs - tsMs) > toleranceMs) throw new HttpError('stale_webhook', 401);
  const key = await crypto.subtle.importKey('raw', b64Decode(secret.replace(/^whsec_/, '')), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  const mac = new Uint8Array(await crypto.subtle.sign('HMAC', key, enc.encode(`${id}.${ts}.${rawBody}`)));
  let expected = ''; for (const b of mac) expected += String.fromCharCode(b);
  expected = btoa(expected);
  const ok = sigHeader.split(' ').some((part) => { const [v, sig] = part.split(','); return v === 'v1' && sig && constantTimeEqual(sig, expected); });
  if (!ok) throw new HttpError('bad_signature', 401);
  return id;
}

const dodoBase = (env) => (env.DODO_ENV === 'live' ? 'https://live.dodopayments.com' : 'https://test.dodopayments.com');
const dodoHeaders = (env) => ({ authorization: 'Bearer ' + env.DODO_API_KEY, 'content-type': 'application/json' });
const asMs = (iso) => { const t = Date.parse(iso); return Number.isFinite(t) ? t : null; };

export const dodo = {
  name: 'dodo',
  /** Single-use percentage discount for ONE customer's checkout, restricted to the plan's product. Created server-side; the code is never shown to the app. */
  async createDiscount(env, fetchFn, { name, bps, providerProductId, expiresAtMs, subscriptionCycles }) {
    if (!env.DODO_API_KEY) throw new HttpError('payments_not_configured', 503);
    const res = await fetchFn(dodoBase(env) + '/discounts', {
      method: 'POST', headers: dodoHeaders(env),
      body: JSON.stringify({ type: 'percentage', amount: bps, name: String(name).slice(0, 80), usage_limit: 1, restricted_to: [providerProductId], expires_at: new Date(expiresAtMs).toISOString(), ...(subscriptionCycles ? { subscription_cycles: subscriptionCycles } : {}) }),
    });
    if (!res.ok) throw new HttpError('promotion_unavailable', 502);
    const j = await res.json();
    if (!j.code) throw new HttpError('promotion_unavailable', 502);
    return { code: j.code, id: j.discount_id };
  },
  async createCheckout(env, fetchFn, { plan, customer, paymentRef, returnUrl, discountCode }) {
    if (!env.DODO_API_KEY) throw new HttpError('payments_not_configured', 503);
    const res = await fetchFn(dodoBase(env) + '/checkouts', {
      method: 'POST', headers: dodoHeaders(env),
      body: JSON.stringify({ product_cart: [{ product_id: plan.provider_product_id, quantity: 1 }], customer: { email: customer.email }, return_url: returnUrl, ...(discountCode ? { discount_codes: [discountCode] } : {}), metadata: { payment_ref: paymentRef, customer_id: customer.id, plan_id: plan.id } }),
    });
    if (!res.ok) throw new HttpError('checkout_failed', 502);
    const j = await res.json();
    if (!j.checkout_url || !/^https:\/\//.test(j.checkout_url)) throw new HttpError('checkout_failed', 502);
    return { sessionId: j.session_id, checkoutUrl: j.checkout_url };
  },
  async verifyWebhook(env, rawBody, headers, nowMs) {
    const id = await verifyStandardWebhook(env.DODO_WEBHOOK_SECRET, rawBody, headers, nowMs);
    let ev; try { ev = JSON.parse(rawBody); } catch { throw new HttpError('bad_request'); }
    return { id, type: String(ev.type || ''), data: ev.data || {} };
  },
  normalize(event) {
    const d = event.data, md = d.metadata || {};
    const base = { providerPaymentId: d.payment_id, providerSubscriptionId: d.subscription_id, paymentRef: md.payment_ref };
    switch (event.type) {
      case 'payment.succeeded': return { kind: 'payment_succeeded', ...base };
      case 'payment.processing': return { kind: 'payment_processing', ...base };
      case 'payment.failed': case 'payment.cancelled': return { kind: 'payment_failed', ...base };
      case 'subscription.active': return { kind: 'subscription_active', ...base };
      case 'subscription.renewed': return { kind: 'subscription_renewed', ...base };
      case 'subscription.expired': case 'subscription.failed': return { kind: 'subscription_ended', ...base };
      case 'refund.succeeded': return { kind: 'refund', ...base };
      default: return { kind: 'ignored' };
    }
  },
  async getPayment(env, fetchFn, id) {
    const res = await fetchFn(`${dodoBase(env)}/payments/${encodeURIComponent(id)}`, { headers: dodoHeaders(env) });
    if (!res.ok) throw new HttpError('verification_failed', 502);
    const j = await res.json();
    return { status: j.status, paymentRef: (j.metadata || {}).payment_ref, subscriptionId: j.subscription_id || null, amountMinor: j.total_amount ?? null, currency: j.currency || null };
  },
  async getSubscription(env, fetchFn, id) {
    const res = await fetchFn(`${dodoBase(env)}/subscriptions/${encodeURIComponent(id)}`, { headers: dodoHeaders(env) });
    if (!res.ok) throw new HttpError('verification_failed', 502);
    const j = await res.json();
    return { status: j.status, nextBillingMs: asMs(j.next_billing_date) };
  },
  /** Stops future charges of a subscription (used when the customer deletes their account). The paid period is not refunded here. */
  async cancelSubscription(env, fetchFn, id) {
    if (!env.DODO_API_KEY) throw new HttpError('payments_not_configured', 503);
    const res = await fetchFn(`${dodoBase(env)}/subscriptions/${encodeURIComponent(id)}`, {
      method: 'PATCH', headers: dodoHeaders(env), body: JSON.stringify({ cancel_at_next_billing_date: true, cancel_reason: 'account_deleted_by_customer' }),
    });
    if (!res.ok) throw new HttpError('cancel_failed', 502);
  },
};
const PROVIDERS = { dodo };

async function createCheckout(store, env, fetchFn, auth, body, now) {
  const plan = await store.plan(String(body.planId || ''));
  if (!plan || !plan.active) throw new HttpError('unknown_plan', 404);
  if (!(await store.rateHit('checkout:' + auth.customer.id, 3_600_000, 10, now))) throw new HttpError('rate_limited', 429);
  const provider = PROVIDERS[plan.provider]; if (!provider) throw new HttpError('payments_not_configured', 503);
  const ref = newId('pay');
  // Promotional price: decided ONLY here, from the authenticated customer's own offer and the authoritative plan price. Nothing in [body] can change it
  // (the app may only say `promotion: false` to pay the regular price on purpose).
  const deal = body.promotion === false ? null : await promo.offerForCheckout(store, auth.customer.id, plan, now);
  await store.run('INSERT INTO payments (id, customer_id, plan_id, provider, status, created_at, updated_at, list_price_minor, expected_minor, promotion_entitlement_id) VALUES (?, ?, ?, ?, \'pending\', ?, ?, ?, ?, ?)',
    ref, auth.customer.id, plan.id, provider.name, now, now, deal ? deal.q.listMinor : null, deal ? deal.q.finalMinor : null, deal ? deal.offer.id : null);
  try {
    const attempt = async (code) => provider.createCheckout(env, fetchFn, { plan, customer: auth.customer, paymentRef: ref, returnUrl: `${env.PUBLIC_URL || ''}/return?ref=${ref}`, discountCode: code });
    let code = null, codeExpires = null, res;
    if (deal) {
      const reuse = await promo.reusableDiscount(store, deal.offer.id, plan.id, now);
      const fresh = async () => {
        codeExpires = promo.discountExpiry(deal.offer, now);
        return (await provider.createDiscount(env, fetchFn, { name: `${deal.offer.promotion_name} - ${auth.customer.id}`, bps: deal.q.bps, providerProductId: plan.provider_product_id, expiresAtMs: codeExpires, subscriptionCycles: plan.type === 'monthly' || plan.type === 'annual' ? 1 : undefined })).code; // a welcome offer discounts the first payment only, never the renewals
      };
      if (reuse) { code = reuse.discount_code; codeExpires = reuse.discount_expires; try { res = await attempt(code); } catch { code = null; } }
      if (!res) { code = await fresh(); res = await attempt(code); }
      await store.batch([
        store.q('UPDATE payments SET provider_session_id = ?, updated_at = ? WHERE id = ?', res.sessionId || null, now, ref),
        promo.checkoutRecord(store, { offer: deal.offer, q: deal.q, plan, paymentId: ref, discountCode: code, discountExpires: codeExpires }, now),
      ]);
      return { paymentRef: ref, checkoutUrl: res.checkoutUrl, promotion: { listPriceMinor: deal.q.listMinor, discountMinor: deal.q.discountMinor, finalPriceMinor: deal.q.finalMinor, currency: deal.q.currency } };
    }
    const { sessionId, checkoutUrl } = await attempt(null);
    await store.run('UPDATE payments SET provider_session_id = ?, updated_at = ? WHERE id = ?', sessionId || null, now, ref);
    return { paymentRef: ref, checkoutUrl };
  } catch (e) {
    await store.run('UPDATE payments SET status = \'failed\', updated_at = ? WHERE id = ?', now, ref);
    throw e;
  }
}

const PERIOD_DAYS = { monthly: 31, annual: 366 };
/** Applies one verified provider event. Idempotent: replays and duplicates change nothing. */
async function applyProviderEvent(store, env, fetchFn, provider, event, now) {
  const n = provider.normalize(event);
  const graceDays = Number(env.GRACE_DAYS ?? 7);
  if (n.kind === 'ignored') return 'ignored';

  if (n.kind === 'payment_failed') {
    if (n.paymentRef) {
      await store.run('UPDATE payments SET status = \'failed\', updated_at = ? WHERE id = ? AND status = \'pending\'', now, n.paymentRef);
      await promo.markCheckout(store, n.paymentRef, 'failed', now); // a failed payment never consumes the customer's offer
    }
    return 'payment_failed';
  }
  if (n.kind === 'payment_processing') {
    if (n.paymentRef) await promo.markCheckout(store, n.paymentRef, 'pending', now);
    return 'processing';
  }

  if (n.kind === 'refund') {
    const pay = n.providerPaymentId ? await store.first('SELECT * FROM payments WHERE provider_payment_id = ?', n.providerPaymentId) : null;
    if (!pay) return 'unknown_payment';
    await promo.markRefund(store, pay.id);
    await store.batch([
      store.q('UPDATE payments SET status = \'refunded\', updated_at = ? WHERE id = ?', now, pay.id),
      store.q('UPDATE entitlements SET status = \'revoked\', updated_at = ? WHERE payment_id = ? AND status = \'active\'', now, pay.id),
    ]);
    return 'refunded';
  }

  if (n.kind === 'payment_succeeded') {
    if (!n.providerPaymentId) throw new HttpError('bad_request');
    // Never trust the webhook body alone: ask the provider.
    const verified = await provider.getPayment(env, fetchFn, n.providerPaymentId);
    if (verified.status !== 'succeeded') return 'not_succeeded';
    const ref = verified.paymentRef || n.paymentRef;
    const pay = ref ? await store.first('SELECT * FROM payments WHERE id = ?', ref) : null;
    if (!pay) return 'unknown_reference';
    if (pay.provider_payment_id === n.providerPaymentId) return 'duplicate';
    const subId = verified.subscriptionId || n.providerSubscriptionId || null;
    if (pay.status === 'succeeded' && subId) return applyProviderEvent(store, env, fetchFn, provider, { ...event, type: 'subscription.renewed', data: { ...event.data, subscription_id: subId } }, now);
    if (pay.status === 'succeeded') return 'duplicate';
    const plan = await store.plan(pay.plan_id);
    // Promotional payment: the amount Dodo actually charged must match what the server computed (a tampered or undiscounted-then-edited payment never activates).
    const paid = promo.checkPaidAmount(pay, verified, plan);
    if (!paid.ok) { await promo.markCheckout(store, pay.id, 'failed', now); return paid.reason; }
    let expires = null;
    if (plan.type === 'fixed') expires = now + (plan.duration_days || 30) * DAY;
    else if (plan.type === 'monthly' || plan.type === 'annual') {
      expires = now + PERIOD_DAYS[plan.type] * DAY;
      if (subId) { const s = await provider.getSubscription(env, fetchFn, subId); if (s.nextBillingMs) expires = s.nextBillingMs; }
    }
    const entId = newId('ent');
    await store.batch([
      store.q('UPDATE payments SET status = \'succeeded\', provider_payment_id = ?, provider_subscription_id = ?, amount_minor = ?, currency = ?, updated_at = ? WHERE id = ?', n.providerPaymentId, subId, verified.amountMinor, verified.currency, now, pay.id),
      store.q('INSERT OR IGNORE INTO entitlements (id, customer_id, product_id, plan_id, type, status, starts_at, expires_at, grace_days, source, payment_id, provider_subscription_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, \'active\', ?, ?, ?, \'payment\', ?, ?, ?, ?)',
        entId, pay.customer_id, plan.product_id, plan.id, plan.type === 'lifetime' ? 'lifetime' : plan.type, now, expires, plan.type === 'monthly' || plan.type === 'annual' ? graceDays : 0, pay.id, subId, now, now),
      ...promo.redemptionStatements(store, pay, plan, verified, provider.name, n.providerPaymentId, now), // marks the offer REDEEMED in the same transaction
    ]);
    const buyer = await store.customerById(pay.customer_id);
    const product = await store.product(plan.product_id);
    await notifyAdmins(env, fetchFn, `new paid customer: ${buyer ? buyer.email : pay.customer_id}`, [
      'A customer has paid and the license was activated.', '',
      `Email: ${buyer ? buyer.email : pay.customer_id}`, `Product: ${product ? product.name : plan.product_id}`, `Plan: ${plan.name} (${plan.type})`,
      `Amount paid: ${money(verified.amountMinor, verified.currency)}`,
      pay.promotion_entitlement_id ? `Promotion used: yes (regular price ${money(pay.list_price_minor, plan.currency)}, discount ${money(pay.list_price_minor - pay.expected_minor, plan.currency)})` : 'Promotion used: no',
      `Country: ${(buyer && buyer.country) || 'unknown'}`, `Payment: ${n.providerPaymentId}`, `When: ${stamp(now)}`,
    ]);
    return 'entitlement_created';
  }

  if (n.kind === 'subscription_active' || n.kind === 'subscription_renewed' || n.kind === 'subscription_ended') {
    const subId = n.providerSubscriptionId; if (!subId) throw new HttpError('bad_request');
    const ent = await store.first('SELECT * FROM entitlements WHERE provider_subscription_id = ? ORDER BY created_at DESC', subId);
    if (!ent) return 'deferred'; // payment.succeeded creates the entitlement
    if (ent.status === 'suspended' || ent.status === 'revoked') return 'admin_state_kept';
    if (n.kind === 'subscription_ended') {
      await store.run('UPDATE entitlements SET expires_at = ?, grace_days = 0, status = \'expired\', updated_at = ? WHERE id = ?', Math.min(ent.expires_at ?? now, now), now, ent.id);
      return 'subscription_ended';
    }
    const s = await provider.getSubscription(env, fetchFn, subId);
    if (s.status !== 'active' || !s.nextBillingMs) return 'not_active';
    await store.run('UPDATE entitlements SET expires_at = ?, status = \'active\', updated_at = ? WHERE id = ?', Math.max(s.nextBillingMs, ent.expires_at ?? 0), now, ent.id);
    return 'subscription_extended';
  }
  return 'ignored';
}

async function handleWebhook(request, store, env, fetchFn, providerName, now) {
  const provider = PROVIDERS[providerName]; if (!provider) throw new HttpError('not_found', 404);
  const raw = await request.text();
  const event = await provider.verifyWebhook(env, raw, request.headers, now);
  if (await store.first('SELECT 1 AS x FROM webhook_events WHERE provider = ? AND id = ?', provider.name, event.id)) return json({ ok: true, duplicate: true });
  const outcome = await applyProviderEvent(store, env, fetchFn, provider, event, now); // throws -> 5xx -> provider retries; nothing recorded
  await store.run('INSERT OR IGNORE INTO webhook_events (id, provider, type, received_at, outcome) VALUES (?, ?, ?, ?, ?)', event.id, provider.name, event.type, now, outcome);
  return json({ ok: true, outcome });
}

// ------------------------------------------------------------------ admin ("Application Activations")
async function adminAuth(request, store, env, ip, now) {
  if (!(await store.rateHit('admin-fail-guard:' + ip, 15 * 60_000, 60, now))) throw new HttpError('rate_limited', 429);
  const m = /^Bearer\s+(\S{16,200})$/.exec(request.headers.get('authorization') || '');
  let admins = {}; try { admins = JSON.parse(env.ADMIN_TOKENS || '{}'); } catch { /* none configured */ }
  if (m) {
    const h = await sha256Hex(m[1]);
    for (const [id, expected] of Object.entries(admins)) if (constantTimeEqual(h, String(expected).toLowerCase())) return id;
    // Read-only token for the corporate website's admin dashboard (can only read the user list and statistics).
    if (env.WEBSITE_READ_TOKEN_HASH && constantTimeEqual(h, String(env.WEBSITE_READ_TOKEN_HASH).toLowerCase())) return 'website';
    // Token of the corporate website's Marketing > Promotions & Discounts pages: can manage promotions and nothing else.
    if (env.WEBSITE_PROMO_TOKEN_HASH && constantTimeEqual(h, String(env.WEBSITE_PROMO_TOKEN_HASH).toLowerCase())) return 'website-promotions';
  }
  throw new HttpError('unauthorized', 401);
}
export const clip = (s, n) => String(s ?? '').slice(0, n);
const entView = (e) => ({ id: e.id, productId: e.product_id, planId: e.plan_id, type: e.type, status: e.status, startsAt: e.starts_at, expiresAt: e.expires_at, graceDays: e.grace_days, source: e.source, paymentId: e.payment_id });
const log = (store, adminId, action, { customerId = null, productId = null, entitlementId = null, prev = null, next = null, note = '' }, now) =>
  store.q('INSERT INTO admin_actions (admin_id, action, customer_id, product_id, entitlement_id, previous_json, new_json, note, at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
    adminId, action, customerId, productId, entitlementId, prev ? JSON.stringify(prev) : null, next ? JSON.stringify(next) : null, clip(note, 500), now);

async function customerDetail(store, id, now) {
  const customer = await store.customerById(id); if (!customer) throw new HttpError('not_found', 404);
  const [installations, trials, entitlements, payments, actions] = await Promise.all([
    store.all('SELECT id, product_id, platform, app_version, first_seen, last_seen FROM installations WHERE customer_id = ? ORDER BY last_seen DESC', id),
    store.all('SELECT * FROM trials WHERE customer_id = ?', id),
    store.all('SELECT * FROM entitlements WHERE customer_id = ? ORDER BY created_at DESC', id),
    store.all('SELECT * FROM payments WHERE customer_id = ? ORDER BY created_at DESC', id),
    store.all('SELECT * FROM admin_actions WHERE customer_id = ? ORDER BY at DESC, id DESC LIMIT 100', id),
  ]);
  return { customer: { id: customer.id, email: customer.email, emailVerified: Boolean(customer.email_verified), createdAt: customer.created_at, lastLoginAt: customer.last_login_at },
    installations, trials, entitlements: entitlements.map((e) => ({ ...entView(e), activeNow: grants(e, now) })), payments, actions };
}

async function routeAdmin(request, url, store, env, ip, now) {
  const adminId = await adminAuth(request, store, env, ip, now);
  const path = url.pathname.replace(/^\/admin\/api/, '');
  const method = request.method;
  const promoPath = path === '/promotions' || path.startsWith('/promotions/') || path.startsWith('/promotion-entitlements/');
  if (adminId === 'website-promotions' && !promoPath) throw new HttpError('forbidden', 403);
  if (promoPath) return promo.routeAdminPromotions(request, url, path, store, adminId, log, now);
  if (adminId === 'website' && !(method === 'GET' && ['/users', '/stats', '/products', '/customers', '/payments'].includes(path))) throw new HttpError('forbidden', 403);
  if (method === 'GET' && path === '/search') {
    const q = clip(url.searchParams.get('q'), 100).trim().toLowerCase();
    if (q.length < 2) return json({ customers: [] });
    const like = '%' + q.replace(/[%_\\]/g, '\\$&') + '%';
    const rows = await store.all(`SELECT DISTINCT c.id, c.email, c.email_verified, c.created_at FROM customers c LEFT JOIN installations i ON i.customer_id = c.id
      WHERE c.email LIKE ? ESCAPE '\\' OR c.id = ? OR i.id = ? ORDER BY c.created_at DESC LIMIT 50`, like, q, url.searchParams.get('q').trim());
    return json({ customers: rows.map((r) => ({ id: r.id, email: r.email, emailVerified: Boolean(r.email_verified), createdAt: r.created_at })) });
  }
  let m;
  if (method === 'GET' && (m = /^\/customers\/([\w-]+)$/.exec(path))) return json(await customerDetail(store, m[1], now));
  if (method === 'GET' && path === '/users') {
    // Every installation = every person/device that started using the app (anonymous until they sign in).
    const limit = Math.min(Math.max(Number(url.searchParams.get('limit')) || 50, 1), 200);
    const offset = Math.max(Number(url.searchParams.get('offset')) || 0, 0);
    const since = Number(url.searchParams.get('since')) || 0;
    const filter = String(url.searchParams.get('filter') || 'all');
    const q = clip(url.searchParams.get('q'), 100).trim().toLowerCase();
    const where = ['d.dev_first >= ?']; const args = [since];
    const product = clip(url.searchParams.get('product'), 64).trim();
    if (product) { where.push('i.product_id = ?'); args.push(product); }
    if (q.length >= 2) { where.push("(LOWER(c.email) LIKE ? ESCAPE '\\' OR i.id = ?)"); args.push('%' + q.replace(/[%_\\]/g, '\\$&') + '%', url.searchParams.get('q').trim()); }
    // One row per DEVICE (a reinstall on the same phone is the same person): the latest installation of each device.
    const base = `FROM installations i
      JOIN (SELECT product_id, device_key_hash, MIN(first_seen) AS dev_first, MAX(last_seen) AS dev_last, MAX(rowid) AS last_row FROM installations GROUP BY product_id, device_key_hash) d
        ON d.product_id = i.product_id AND d.device_key_hash = i.device_key_hash AND d.last_row = i.rowid
      LEFT JOIN customers c ON c.id = i.customer_id
      LEFT JOIN products pr ON pr.id = i.product_id
      LEFT JOIN trials t ON t.product_id = i.product_id AND t.device_key_hash = i.device_key_hash
      LEFT JOIN (SELECT customer_id, product_id, MAX(CASE WHEN status = 'active' AND (expires_at IS NULL OR expires_at + grace_days * 86400000 >= ?) THEN 1 ELSE 0 END) AS paid_active,
                        MAX(CASE WHEN status = 'active' AND expires_at IS NULL THEN 1 ELSE 0 END) AS lifetime, MIN(expires_at) AS min_exp
                 FROM entitlements GROUP BY customer_id, product_id) e ON e.customer_id = i.customer_id AND e.product_id = i.product_id`;
    const cond = where.join(' AND ');
    const statusSql = `CASE WHEN e.paid_active = 1 THEN 'paid' WHEN t.expires_at >= ? THEN 'trial' ELSE 'trial_expired' END`;
    let having = '';
    if (filter === 'paid') having = " AND e.paid_active = 1"; else if (filter === 'trial') having = " AND COALESCE(e.paid_active, 0) = 0 AND t.expires_at >= ?";
    else if (filter === 'expired') having = " AND COALESCE(e.paid_active, 0) = 0 AND (t.expires_at IS NULL OR t.expires_at < ?)"; else if (filter === 'signedin') having = ' AND i.customer_id IS NOT NULL';
    const extra = (filter === 'trial' || filter === 'expired') ? [now] : [];
    const total = (await store.first(`SELECT COUNT(*) AS n ${base} WHERE ${cond}${having}`, now, ...args, ...extra)).n;
    const rows = await store.all(`SELECT i.id AS installation_id, i.product_id, pr.name AS product_name, i.platform, i.app_version, d.dev_first AS first_seen, d.dev_last AS last_seen, c.id AS customer_id, c.email, c.email_verified,
        t.started_at AS trial_started, t.expires_at AS trial_expires, e.lifetime, ${statusSql} AS status
      ${base} WHERE ${cond}${having} ORDER BY d.dev_first DESC LIMIT ? OFFSET ?`, now, now, ...args, ...extra, limit, offset);
    return json({ total, limit, offset, now, users: rows.map((r) => ({ installationId: r.installation_id, productId: r.product_id, productName: r.product_name, platform: r.platform, appVersion: r.app_version, firstSeen: r.first_seen, lastSeen: r.last_seen, customerId: r.customer_id, email: r.email, emailVerified: Boolean(r.email_verified), trialStartedAt: r.trial_started, trialExpiresAt: r.trial_expires, lifetime: Boolean(r.lifetime), status: r.status })) });
  }
  if (method === 'GET' && path === '/products') {
    return json({ products: (await store.all('SELECT id, name, active FROM products ORDER BY name')).map((x) => ({ id: x.id, name: x.name, active: Boolean(x.active) })) });
  }
  if (method === 'GET' && path === '/stats') {
    const day = 86_400_000;
    const product = clip(url.searchParams.get('product'), 64).trim();
    const pf = product ? ' AND product_id = ?' : ''; const pa = product ? [product] : [];
    const one = (sql, ...a) => store.first(sql, ...a).then((r) => r.n);
    // "users" = distinct devices (a reinstall on the same phone counts once).
    const dev = `(SELECT product_id, device_key_hash, MIN(first_seen) AS f, MAX(last_seen) AS l, MAX(customer_id) AS c FROM installations WHERE 1 = 1${pf} GROUP BY product_id, device_key_hash)`;
    const paidSql = `SELECT COUNT(DISTINCT customer_id) AS n FROM entitlements WHERE status = 'active' AND (expires_at IS NULL OR expires_at + grace_days * 86400000 >= ?)${pf}`;
    const byProduct = await store.all(`SELECT d.product_id AS id, pr.name AS name, COUNT(*) AS users, SUM(CASE WHEN d.c IS NOT NULL THEN 1 ELSE 0 END) AS signed_in
      FROM (SELECT product_id, device_key_hash, MAX(customer_id) AS c FROM installations GROUP BY product_id, device_key_hash) d LEFT JOIN products pr ON pr.id = d.product_id GROUP BY d.product_id ORDER BY users DESC`);
    return json({
      now, product: product || null,
      installations: await one(`SELECT COUNT(*) AS n FROM ${dev}`, ...pa), rawInstallations: await one(`SELECT COUNT(*) AS n FROM installations WHERE 1 = 1${pf}`, ...pa),
      signedIn: await one(`SELECT COUNT(DISTINCT customer_id) AS n FROM installations WHERE customer_id IS NOT NULL${pf}`, ...pa),
      newToday: await one(`SELECT COUNT(*) AS n FROM ${dev} WHERE f >= ?`, ...pa, now - day), new7d: await one(`SELECT COUNT(*) AS n FROM ${dev} WHERE f >= ?`, ...pa, now - 7 * day),
      active7d: await one(`SELECT COUNT(*) AS n FROM ${dev} WHERE l >= ?`, ...pa, now - 7 * day), trialsRunning: await one(`SELECT COUNT(*) AS n FROM trials WHERE expires_at >= ?${pf}`, now, ...pa),
      paidCustomers: await one(paidSql, now, ...pa),
      paymentsSucceeded: await one(`SELECT COUNT(*) AS n FROM payments p JOIN plans pl ON pl.id = p.plan_id WHERE p.status = 'succeeded'${product ? ' AND pl.product_id = ?' : ''}`, ...pa),
      byProduct: byProduct.map((x) => ({ id: x.id, name: x.name, users: x.users, signedIn: x.signed_in })),
    });
  }
  if (method === 'GET' && path === '/customers') {
    // App customers (people who signed in with an e-mail) and which products each one uses, with paid / trial status per product.
    const limit = Math.min(Math.max(Number(url.searchParams.get('limit')) || 25, 1), 100);
    const offset = Math.max(Number(url.searchParams.get('offset')) || 0, 0);
    const product = clip(url.searchParams.get('product'), 64).trim(); const q = clip(url.searchParams.get('q'), 100).trim().toLowerCase();
    const where = ['1 = 1']; const args = [];
    if (q.length >= 2) { where.push("LOWER(c.email) LIKE ? ESCAPE '\\'"); args.push('%' + q.replace(/[%_\\]/g, '\\$&') + '%'); }
    if (product) { where.push('(EXISTS (SELECT 1 FROM installations x WHERE x.customer_id = c.id AND x.product_id = ?) OR EXISTS (SELECT 1 FROM entitlements y WHERE y.customer_id = c.id AND y.product_id = ?))'); args.push(product, product); }
    const w = where.join(' AND ');
    const total = (await store.first(`SELECT COUNT(*) AS n FROM customers c WHERE ${w}`, ...args)).n;
    const rows = await store.all(`SELECT c.id, c.email, c.email_verified, c.created_at, c.last_login_at FROM customers c WHERE ${w} ORDER BY c.created_at DESC LIMIT ? OFFSET ?`, ...args, limit, offset);
    const ids = rows.map((r) => r.id); const products = {};
    if (ids.length) {
      const ph = ids.map(() => '?').join(',');
      const inst = await store.all(`SELECT i.customer_id, i.product_id, pr.name AS product_name, COUNT(DISTINCT i.device_key_hash) AS devices, MAX(i.last_seen) AS last_seen, MAX(t.expires_at) AS trial_expires
        FROM installations i LEFT JOIN products pr ON pr.id = i.product_id LEFT JOIN trials t ON t.product_id = i.product_id AND t.device_key_hash = i.device_key_hash
        WHERE i.customer_id IN (${ph}) GROUP BY i.customer_id, i.product_id`, ...ids);
      const ents = await store.all(`SELECT e.customer_id, e.product_id, pr.name AS product_name, e.type, e.status, e.expires_at, e.grace_days FROM entitlements e LEFT JOIN products pr ON pr.id = e.product_id WHERE e.customer_id IN (${ph})`, ...ids);
      const slot = (cid, pid, name) => ((products[cid] ||= {})[pid] ||= { productId: pid, productName: name, devices: 0, lastSeen: null, status: 'signed_in', entitlement: null });
      for (const x of inst) { const o = slot(x.customer_id, x.product_id, x.product_name); o.devices = x.devices; o.lastSeen = x.last_seen; o.status = x.trial_expires != null ? (x.trial_expires >= now ? 'trial' : 'trial_expired') : 'signed_in'; }
      for (const e of ents) { const o = slot(e.customer_id, e.product_id, e.product_name); if (grants(e, now)) { o.status = 'paid'; o.entitlement = e.type; } else if (!o.entitlement && e.status !== 'active') { o.entitlement = e.type + ' (' + e.status + ')'; } }
    }
    return json({ total, limit, offset, customers: rows.map((r) => ({ id: r.id, email: r.email, emailVerified: Boolean(r.email_verified), createdAt: r.created_at, lastLoginAt: r.last_login_at, products: Object.values(products[r.id] || {}) })) });
  }
  if (method === 'GET' && path === '/payments') {
    const limit = Math.min(Math.max(Number(url.searchParams.get('limit')) || 25, 1), 100);
    const offset = Math.max(Number(url.searchParams.get('offset')) || 0, 0);
    const product = clip(url.searchParams.get('product'), 64).trim(); const status = clip(url.searchParams.get('status'), 20).trim();
    const where = ['1 = 1']; const args = [];
    if (product) { where.push('pl.product_id = ?'); args.push(product); }
    if (['pending', 'succeeded', 'failed', 'refunded'].includes(status)) { where.push('p.status = ?'); args.push(status); }
    const w = where.join(' AND ');
    const base = `FROM payments p JOIN customers c ON c.id = p.customer_id JOIN plans pl ON pl.id = p.plan_id LEFT JOIN products pr ON pr.id = pl.product_id WHERE ${w}`;
    const total = (await store.first(`SELECT COUNT(*) AS n ${base}`, ...args)).n;
    const rows = await store.all(`SELECT p.id, p.created_at, p.status, p.amount_minor, p.currency, p.provider, p.provider_payment_id, c.email, pl.name AS plan_name, pl.type AS plan_type, pl.product_id, pr.name AS product_name ${base} ORDER BY p.created_at DESC LIMIT ? OFFSET ?`, ...args, limit, offset);
    const sums = await store.all(`SELECT pl.product_id AS product_id, p.currency AS currency, SUM(p.amount_minor) AS total, COUNT(*) AS n FROM payments p JOIN plans pl ON pl.id = p.plan_id WHERE p.status = 'succeeded' GROUP BY pl.product_id, p.currency`);
    return json({ total, limit, offset, payments: rows.map((r) => ({ id: r.id, createdAt: r.created_at, status: r.status, amountMinor: r.amount_minor, currency: r.currency, provider: r.provider, providerPaymentId: r.provider_payment_id, email: r.email, planName: r.plan_name, planType: r.plan_type, productId: r.product_id, productName: r.product_name })), revenue: sums.map((x) => ({ productId: x.product_id, currency: x.currency, totalMinor: x.total, payments: x.n })) });
  }
  if (method === 'GET' && path === '/config') {
    return json({ products: await store.all('SELECT * FROM products'), plans: await store.all('SELECT * FROM plans'), trialDaysDefault: Number(env.TRIAL_DAYS || 7) });
  }
  if (method !== 'POST') throw new HttpError('not_found', 404);
  const body = await readJson(request);
  const note = clip(body.note, 500);

  if ((m = /^\/products\/([\w.-]+)\/trial$/.exec(path))) {
    const p = await store.product(m[1]); if (!p) throw new HttpError('not_found', 404);
    const days = Number(body.trialDays); if (!Number.isInteger(days) || days < 0 || days > 365) throw new HttpError('bad_request');
    await store.batch([store.q('UPDATE products SET trial_days = ? WHERE id = ?', days, p.id), log(store, adminId, 'set_trial_days', { productId: p.id, prev: { trialDays: p.trial_days }, next: { trialDays: days }, note }, now)]);
    return json({ ok: true });
  }

  if ((m = /^\/customers\/([\w-]+)\/note$/.exec(path))) {
    if (!(await store.customerById(m[1]))) throw new HttpError('not_found', 404);
    if (!note) throw new HttpError('bad_request');
    await log(store, adminId, 'note', { customerId: m[1], note }, now).run();
    return json({ ok: true });
  }

  if (path === '/grant') {
    // Manual activation. The customer is identified by e-mail; an account that has not signed in yet gets the entitlement
    // reserved and it applies only after the owner proves the e-mail by OTP.
    const email = normEmail(body.email), productId = String(body.productId || env.DEFAULT_PRODUCT_ID || 'smartmanager.installments');
    if (!EMAIL_RE.test(email)) throw new HttpError('bad_email');
    if (!(await store.product(productId))) throw new HttpError('unknown_product', 404);
    let customer = await store.customerByEmail(email);
    const stmts = [];
    if (!customer) {
      customer = { id: newId('cus'), email, email_verified: 0, created_at: now };
      stmts.push(store.q('INSERT INTO customers (id, email, email_verified, created_at) VALUES (?, ?, 0, ?)', customer.id, email, now));
    }
    const mode = String(body.mode);
    let type = 'manual', expires = null, action = 'grant_' + mode, prevEnt = null, entId = newId('ent');
    if (mode === 'lifetime') { type = 'lifetime'; }
    else if (mode === 'days') { const d = Number(body.days); if (!Number.isInteger(d) || d < 1 || d > 3650) throw new HttpError('bad_request'); expires = now + d * DAY; }
    else if (mode === 'until') { expires = Date.parse(String(body.until)); if (!Number.isFinite(expires) || expires <= now) throw new HttpError('bad_request'); }
    else if (mode === 'extend') {
      const d = Number(body.days); if (!Number.isInteger(d) || d < 1 || d > 3650) throw new HttpError('bad_request');
      const cur = (await store.all('SELECT * FROM entitlements WHERE customer_id = ? AND product_id = ? AND expires_at IS NOT NULL ORDER BY expires_at DESC', customer.id, productId))[0];
      if (cur) {
        prevEnt = entView(cur); entId = cur.id;
        expires = Math.max(cur.expires_at, now) + d * DAY;
        stmts.push(store.q('UPDATE entitlements SET expires_at = ?, status = \'active\', updated_at = ? WHERE id = ?', expires, now, cur.id));
        stmts.push(log(store, adminId, 'extend', { customerId: customer.id, productId, entitlementId: cur.id, prev: prevEnt, next: { ...prevEnt, status: 'active', expiresAt: expires }, note }, now));
        await store.batch(stmts);
        return json({ ok: true, entitlementId: cur.id, expiresAt: expires });
      }
      expires = now + d * DAY; action = 'grant_days';
    } else throw new HttpError('bad_request');
    const row = { id: entId, type, status: 'active', starts_at: now, expires_at: expires, grace_days: 0, source: 'manual' };
    stmts.push(store.q('INSERT INTO entitlements (id, customer_id, product_id, plan_id, type, status, starts_at, expires_at, grace_days, source, created_at, updated_at) VALUES (?, ?, ?, NULL, ?, \'active\', ?, ?, 0, \'manual\', ?, ?)', entId, customer.id, productId, type, now, expires, now, now));
    stmts.push(log(store, adminId, action, { customerId: customer.id, productId, entitlementId: entId, prev: prevEnt, next: entView({ ...row, product_id: productId, plan_id: null, payment_id: null }), note }, now));
    await store.batch(stmts);
    return json({ ok: true, entitlementId: entId, customerId: customer.id, expiresAt: expires });
  }

  if ((m = /^\/entitlements\/([\w-]+)\/(suspend|revoke|reactivate)$/.exec(path))) {
    const e = await store.first('SELECT * FROM entitlements WHERE id = ?', m[1]); if (!e) throw new HttpError('not_found', 404);
    const status = { suspend: 'suspended', revoke: 'revoked', reactivate: 'active' }[m[2]];
    await store.batch([store.q('UPDATE entitlements SET status = ?, updated_at = ? WHERE id = ?', status, now, e.id),
      log(store, adminId, m[2], { customerId: e.customer_id, productId: e.product_id, entitlementId: e.id, prev: entView(e), next: { ...entView(e), status }, note }, now)]);
    return json({ ok: true, status });
  }
  throw new HttpError('not_found', 404);
}

const ADMIN_PAGE = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Application Activations</title>
<style>:root{color-scheme:light dark;--bg:#f6f8fb;--fg:#13213a;--card:#fff;--line:#d6deea;--acc:#1b4fd8;--bad:#b3261e;--ok:#1b7a3d}@media(prefers-color-scheme:dark){:root{--bg:#0e1626;--fg:#e8eefc;--card:#16233b;--line:#2a3a5c;--acc:#7aa2ff;--bad:#ff8a80;--ok:#6fdc8c}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:15px/1.45 system-ui,sans-serif}main{max-width:980px;margin:0 auto;padding:16px}
h1{font-size:20px}h2{font-size:16px;margin:18px 0 8px}.card{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:12px;margin:10px 0}
input,select,button{font:inherit;padding:9px 10px;border-radius:8px;border:1px solid var(--line);background:var(--card);color:var(--fg);min-height:40px}button{background:var(--acc);color:#fff;border:0;cursor:pointer}button.sec{background:transparent;color:var(--fg);border:1px solid var(--line)}button.bad{background:var(--bad)}
.row{display:flex;gap:8px;flex-wrap:wrap;align-items:center}.row>input{flex:1;min-width:160px}table{width:100%;border-collapse:collapse;font-size:13px;display:block;overflow-x:auto}td,th{padding:6px 8px;border-bottom:1px solid var(--line);text-align:start;white-space:nowrap}.pill{padding:2px 8px;border-radius:99px;border:1px solid var(--line)}.ok{color:var(--ok)}.bad{color:var(--bad)}#msg{min-height:1.4em}</style></head><body><main>
<h1>Application Activations</h1><p id="msg"></p>
<div class="card" id="login"><div class="row"><input id="tok" type="password" placeholder="Admin token" autocomplete="off"><button onclick="signin()">Sign in</button></div><small>The token is kept only for this browser tab.</small></div>
<div id="app" hidden>
<div class="card"><h2>All users <small id="live"></small></h2><div id="stats" class="row"></div>
<div class="row" style="margin-top:8px"><select id="ufilter" onchange="users(0)"><option value="all">Everyone</option><option value="trial">In trial</option><option value="expired">Trial ended</option><option value="paid">Paid</option><option value="signedin">Signed in (has e-mail)</option></select><input id="uq" placeholder="Filter by e-mail or installation ID" onkeydown="if(event.key===\'Enter\')users(0)"><button class="sec" onclick="users(0)">Refresh</button></div>
<div id="ulist"></div><div class="row"><button class="sec" id="uprev" onclick="users(-1)">Previous</button><button class="sec" id="unext" onclick="users(1)">Next</button><small id="upage"></small></div></div>
<div class="card"><div class="row"><input id="q" placeholder="Search e-mail, customer ID or installation ID" onkeydown="if(event.key==='Enter')search()"><button onclick="search()">Search</button></div><div id="results"></div></div>
<div class="card"><h2>Manual activation</h2><div class="row"><input id="gmail" placeholder="Customer e-mail" type="email"><select id="gmode"><option value="lifetime">Lifetime</option><option value="30">30 days</option><option value="90">90 days</option><option value="custom">Custom days…</option><option value="until">Until date…</option><option value="extend">Extend by days…</option></select><input id="gval" placeholder="days or YYYY-MM-DD" style="max-width:170px"></div>
<div class="row" style="margin-top:8px"><input id="gnote" placeholder="Note (why?)"><button onclick="grant()">Apply</button></div></div>
<div id="detail"></div>
<div class="card"><h2>Trial length</h2><div class="row"><input id="tdays" type="number" min="0" max="365" placeholder="days" style="max-width:120px"><select id="tprod"></select><button class="sec" onclick="setTrial()">Set trial length</button></div></div>
</div></main>
<script>
let T=sessionStorage.getItem('t')||'';const $=id=>document.getElementById(id),msg=(t,bad)=>{$('msg').textContent=t||'';$('msg').className=bad?'bad':'ok'};
const fmt=ms=>ms==null?'never':new Date(ms).toISOString().slice(0,16).replace('T',' ');
async function api(p,opt={}){const r=await fetch('/admin/api'+p,{...opt,headers:{authorization:'Bearer '+T,'content-type':'application/json'}});const j=await r.json().catch(()=>({}));if(!r.ok)throw new Error(j.error||r.status);return j}
function show(){$('login').hidden=!!T;$('app').hidden=!T}show();
async function loadProducts(){const c=await api('/config');$('tprod').innerHTML=c.products.map(p=>'<option value="'+esc(p.id)+'">'+esc(p.name)+'</option>').join('')}
let UOFF=0;const UL=25;
async function stats(){try{const j=await api('/stats');$('stats').innerHTML=[['Users (devices)',j.installations],['New today',j.newToday],['New 7 days',j.new7d],['Active 7 days',j.active7d],['Signed in',j.signedIn],['In trial',j.trialsRunning],['Paid customers',j.paidCustomers]].map(x=>'<span class="pill"><b>'+x[1]+'</b> '+x[0]+'</span>').join(' ')}catch(e){}}
async function users(dir){if(dir===0)UOFF=0;else UOFF=Math.max(0,UOFF+dir*UL);try{const j=await api('/users?limit='+UL+'&offset='+UOFF+'&filter='+$('ufilter').value+'&q='+encodeURIComponent($('uq').value));
$('ulist').innerHTML='<table><tr><th>First opened</th><th>Last active</th><th>Status</th><th>E-mail</th><th>App</th><th>Platform</th><th>Trial ends</th><th>Installation</th><th></th></tr>'+j.users.map(u=>'<tr><td>'+fmt(u.firstSeen)+'</td><td>'+fmt(u.lastSeen)+'</td><td><span class="pill '+(u.status==='paid'?'ok':u.status==='trial_expired'?'bad':'')+'">'+u.status.replace('_',' ')+'</span></td><td>'+esc(u.email||'anonymous')+'</td><td>'+esc(u.appVersion)+'</td><td>'+esc(u.platform)+'</td><td>'+(u.lifetime?'lifetime':fmt(u.trialExpiresAt))+'</td><td>'+esc(u.installationId)+'</td><td>'+(u.customerId?'<button class="sec" onclick="open_(\\''+esc(u.customerId)+'\\')">Open</button>':'')+'</td></tr>').join('')+'</table>';
$('upage').textContent=(j.total?UOFF+1:0)+'-'+Math.min(UOFF+UL,j.total)+' of '+j.total;$('uprev').disabled=UOFF===0;$('unext').disabled=UOFF+UL>=j.total;$('live').textContent='live - updated '+new Date().toLocaleTimeString()}catch(e){msg(e.message,1)}}
function live(){if(T&&!document.hidden){stats();if(UOFF===0)users(0)}}
setInterval(live,15000);
if(T)setTimeout(live,300);live();

async function signin(){T=$('tok').value.trim();try{await loadProducts();sessionStorage.setItem('t',T);msg('');show();live()}catch(e){T='';msg('Sign-in failed',1)}}
const esc=s=>String(s??'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
async function search(){try{const j=await api('/search?q='+encodeURIComponent($('q').value));$('results').innerHTML='<table><tr><th>E-mail</th><th>Verified</th><th>Created</th><th></th></tr>'+j.customers.map(c=>'<tr><td>'+esc(c.email)+'</td><td>'+(c.emailVerified?'yes':'no')+'</td><td>'+fmt(c.createdAt)+'</td><td><button class="sec" onclick="open_(\\''+esc(c.id)+'\\')">Open</button></td></tr>').join('')+'</table>'}catch(e){msg(e.message,1)}}
async function open_(id){try{const d=await api('/customers/'+id);window._c=d.customer;$('gmail').value=d.customer.email;
$('detail').innerHTML='<div class="card"><h2>'+esc(d.customer.email)+' <span class="pill">'+(d.customer.emailVerified?'verified':'not verified')+'</span></h2><small>'+esc(d.customer.id)+' · created '+fmt(d.customer.createdAt)+' · last sign-in '+fmt(d.customer.lastLoginAt)+'</small>'+
'<h2>Entitlements</h2><table><tr><th>Type</th><th>Status</th><th>Active now</th><th>Expires</th><th>Source</th><th></th></tr>'+d.entitlements.map(e=>'<tr><td>'+e.type+'</td><td>'+e.status+'</td><td>'+(e.activeNow?'<span class=ok>yes</span>':'<span class=bad>no</span>')+'</td><td>'+fmt(e.expiresAt)+'</td><td>'+e.source+'</td><td><button class="sec" onclick="act(\\''+e.id+'\\',\\'suspend\\')">Suspend</button> <button class="sec" onclick="act(\\''+e.id+'\\',\\'reactivate\\')">Reactivate</button> <button class="bad" onclick="act(\\''+e.id+'\\',\\'revoke\\')">Revoke</button></td></tr>').join('')+'</table>'+
'<h2>Devices</h2><table><tr><th>Installation</th><th>Platform</th><th>App</th><th>Last seen</th></tr>'+d.installations.map(i=>'<tr><td>'+esc(i.id)+'</td><td>'+esc(i.platform)+'</td><td>'+esc(i.app_version)+'</td><td>'+fmt(i.last_seen)+'</td></tr>').join('')+'</table>'+
'<h2>Trial</h2><table>'+d.trials.map(t=>'<tr><td>started '+fmt(t.started_at)+'</td><td>expires '+fmt(t.expires_at)+'</td></tr>').join('')+'</table>'+
'<h2>Payments</h2><table><tr><th>When</th><th>Status</th><th>Provider</th><th>Amount</th></tr>'+d.payments.map(p=>'<tr><td>'+fmt(p.created_at)+'</td><td>'+p.status+'</td><td>'+p.provider+'</td><td>'+(p.amount_minor??'')+' '+(p.currency||'')+'</td></tr>').join('')+'</table>'+
'<div class="row" style="margin-top:8px"><input id="nnote" placeholder="Add a note"><button class="sec" onclick="note()">Save note</button></div>'+
'<h2>History</h2><table><tr><th>When</th><th>Admin</th><th>Action</th><th>Note</th></tr>'+d.actions.map(a=>'<tr><td>'+fmt(a.at)+'</td><td>'+esc(a.admin_id)+'</td><td>'+esc(a.action)+'</td><td>'+esc(a.note)+'</td></tr>').join('')+'</table></div>'}catch(e){msg(e.message,1)}}
async function act(id,a){const n=prompt('Note (required for the history):');if(n===null)return;try{await api('/entitlements/'+id+'/'+a,{method:'POST',body:JSON.stringify({note:n})});open_(window._c.id);msg('Done')}catch(e){msg(e.message,1)}}
async function note(){try{await api('/customers/'+window._c.id+'/note',{method:'POST',body:JSON.stringify({note:$('nnote').value})});open_(window._c.id)}catch(e){msg(e.message,1)}}
async function grant(){const m=$('gmode').value,v=$('gval').value.trim();let b={email:$('gmail').value,note:$('gnote').value};
if(m==='lifetime')b.mode='lifetime';else if(m==='30'||m==='90'){b.mode='days';b.days=+m}else if(m==='custom'){b.mode='days';b.days=+v}else if(m==='until'){b.mode='until';b.until=v+'T23:59:59Z'}else{b.mode='extend';b.days=+v}
if(!confirm('Apply "'+$('gmode').selectedOptions[0].text+'" to '+b.email+'?'))return;try{const r=await api('/grant',{method:'POST',body:JSON.stringify(b)});msg('Activated');open_(r.customerId||window._c.id)}catch(e){msg(e.message,1)}}
if(T)loadProducts().catch(()=>{});
async function setTrial(){try{await api('/products/'+$('tprod').value+'/trial',{method:'POST',body:JSON.stringify({trialDays:+$('tdays').value,note:'trial length'})});msg('Trial length updated')}catch(e){msg(e.message,1)}}
</script></body></html>`;

const DELETE_PAGE = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Delete my SmartManager account</title>
<style>body{font:16px/1.5 system-ui,sans-serif;margin:0;background:#f3f7fc;color:#0b2a5b}main{max-width:520px;margin:auto;padding:24px}h1{font-size:24px}.card{background:#fff;border-radius:14px;padding:18px;margin:14px 0;box-shadow:0 1px 4px #0001}input[type=email],input[type=text]{width:100%;box-sizing:border-box;padding:12px;font-size:16px;border:1px solid #9db4d8;border-radius:10px;margin:8px 0}button{width:100%;padding:13px;font-size:16px;font-weight:700;border:0;border-radius:10px;background:#1e6feb;color:#fff;margin-top:8px}button.danger{background:#c62828}button[disabled]{opacity:.5}.msg{padding:10px;border-radius:10px;background:#e8f0fe;margin:10px 0}.err{background:#fde8e8;color:#8a1c1c}.muted{color:#5b6b85;font-size:14px}.langs{text-align:right;font-size:14px}a{color:#1e6feb}</style></head><body><main>
<div class="langs"><a href="#" data-l="en">EN</a> · <a href="#" data-l="fr">FR</a> · <a href="#" data-l="ar">AR</a></div>
<h1 id="t"></h1><div class="card"><p id="what"></p><p class="muted" id="keep"></p></div>
<div class="card" id="s1"><label id="le"></label><input id="email" type="email" autocomplete="email" inputmode="email"><button id="send"></button></div>
<div class="card" id="s2" hidden><label id="lc"></label><input id="code" type="text" inputmode="numeric" maxlength="6" autocomplete="one-time-code"><button id="verify"></button></div>
<div class="card" id="s3" hidden><p id="sum"></p><label><input type="checkbox" id="ok"> <span id="okl"></span></label><button id="del" class="danger" disabled></button></div>
<div id="m"></div><p class="muted" id="foot"></p></main><script>
const T={en:{t:"Delete my SmartManager account",what:"This permanently deletes your SmartManager account: your e-mail address and sign-in data are removed, your devices are unlinked, any paid license or subscription tied to this e-mail is cancelled and can no longer be restored, and no refund is made automatically.",keep:"Your business data (customers, contracts, payments) is only stored on your phone and is not affected: delete it from the app if you want it gone. Payment records kept by our payment provider for tax and accounting reasons are not erased by this page.",le:"E-mail used for your SmartManager account",send:"Send me a code",lc:"6-digit code sent to your e-mail",verify:"Verify",sum:n=>n?"This account has "+n+" active license(s) or subscription(s) that will be cancelled.":"This account has no active paid license.",okl:"I understand that this cannot be undone.",del:"Delete my account permanently",sent:"We sent a code to your e-mail.",bad:"Wrong or expired code.",net:"Something went wrong. Try again.",done:"Your account was deleted. You can close this page.",cancelfail:"We could not cancel your subscription right now. Nothing was deleted: try again later or write to support@smartmanager.me.",foot:"Questions: support@smartmanager.me"},
fr:{t:"Supprimer mon compte SmartManager",what:"Cette action supprime définitivement votre compte SmartManager : votre e-mail et vos données de connexion sont effacés, vos appareils sont dissociés, toute licence payante ou tout abonnement lié à cet e-mail est annulé et ne pourra plus être restauré, sans remboursement automatique.",keep:"Vos données d'activité (clients, contrats, paiements) ne sont que sur votre téléphone et ne sont pas touchées : supprimez-les depuis l'application si vous le souhaitez. Les justificatifs de paiement conservés par notre prestataire de paiement pour des raisons fiscales et comptables ne sont pas effacés par cette page.",le:"E-mail de votre compte SmartManager",send:"Envoyer un code",lc:"Code à 6 chiffres reçu par e-mail",verify:"Vérifier",sum:n=>n?"Ce compte a "+n+" licence(s) ou abonnement(s) actif(s) qui seront annulés.":"Ce compte n'a aucune licence payante active.",okl:"Je comprends que c'est irréversible.",del:"Supprimer mon compte définitivement",sent:"Nous avons envoyé un code à votre e-mail.",bad:"Code incorrect ou expiré.",net:"Une erreur est survenue. Réessayez.",done:"Votre compte a été supprimé. Vous pouvez fermer cette page.",cancelfail:"Impossible d'annuler votre abonnement pour le moment. Rien n'a été supprimé : réessayez plus tard ou écrivez à support@smartmanager.me.",foot:"Questions : support@smartmanager.me"},
ar:{t:"حذف حساب SmartManager",what:"يحذف هذا الإجراء حسابك في SmartManager نهائيًا: تُزال بيانات بريدك الإلكتروني وتسجيل الدخول، وتُفصل أجهزتك، ويُلغى أي ترخيص مدفوع أو اشتراك مرتبط بهذا البريد ولا يمكن استعادته، دون استرداد تلقائي للمبلغ.",keep:"بيانات نشاطك (العملاء والعقود والدفعات) محفوظة على هاتفك فقط ولا تتأثر: احذفها من التطبيق إن أردت. سجلات الدفع التي يحتفظ بها مزود الدفع لأسباب ضريبية ومحاسبية لا تُمسح من هذه الصفحة.",le:"البريد الإلكتروني لحساب SmartManager",send:"أرسل لي رمزًا",lc:"الرمز المكوّن من 6 أرقام المرسل إلى بريدك",verify:"تحقق",sum:n=>n?"لهذا الحساب "+n+" ترخيص/اشتراك نشط سيتم إلغاؤه.":"لا يوجد لهذا الحساب ترخيص مدفوع نشط.",okl:"أفهم أن هذا لا يمكن التراجع عنه.",del:"احذف حسابي نهائيًا",sent:"أرسلنا رمزًا إلى بريدك الإلكتروني.",bad:"الرمز خاطئ أو منتهي.",net:"حدث خطأ. حاول مرة أخرى.",done:"تم حذف حسابك. يمكنك إغلاق هذه الصفحة.",cancelfail:"تعذّر إلغاء اشتراكك الآن. لم يُحذف شيء: حاول لاحقًا أو راسل support@smartmanager.me.",foot:"للأسئلة: support@smartmanager.me"}};
let L=(navigator.language||'en').slice(0,2);if(!T[L])L='en';let tok=null;const $=i=>document.getElementById(i);
function paint(){const x=T[L];document.documentElement.lang=L;document.documentElement.dir=L==='ar'?'rtl':'ltr';$('t').textContent=x.t;$('what').textContent=x.what;$('keep').textContent=x.keep;$('le').textContent=x.le;$('send').textContent=x.send;$('lc').textContent=x.lc;$('verify').textContent=x.verify;$('okl').textContent=x.okl;$('del').textContent=x.del;$('foot').textContent=x.foot}
document.querySelectorAll('[data-l]').forEach(a=>a.onclick=e=>{e.preventDefault();L=a.dataset.l;paint()});paint();
function msg(t,err){const d=$('m');d.textContent='';if(!t)return;const e=document.createElement('div');e.className='msg'+(err?' err':'');e.textContent=t;d.appendChild(e)}
async function api(path,body,auth){const h={'content-type':'application/json'};if(auth)h.authorization='Bearer '+tok;const r=await fetch(path,{method:body?'POST':'GET',headers:h,body:body?JSON.stringify(body):undefined});const j=await r.json().catch(()=>({}));if(!r.ok)throw Object.assign(new Error(j.error||'error'),{status:r.status,code:j.error});return j}
$('send').onclick=async()=>{msg('');try{await api('/v1/auth/otp/request',{email:$('email').value.trim()});$('s2').hidden=false;msg(T[L].sent)}catch(e){msg(T[L].net,1)}};
$('verify').onclick=async()=>{msg('');try{const j=await api('/v1/auth/otp/verify',{email:$('email').value.trim(),code:$('code').value.trim()});tok=j.sessionToken;const a=await api('/v1/account',null,true);const n=(a.entitlements||[]).filter(e=>e.status==='active'&&e.type!=='trial').length;$('sum').textContent=T[L].sum(n);$('s1').hidden=true;$('s2').hidden=true;$('s3').hidden=false}catch(e){msg(e.code==='invalid_code'?T[L].bad:T[L].net,1)}};
$('ok').onchange=()=>{$('del').disabled=!$('ok').checked};
$('del').onclick=async()=>{msg('');$('del').disabled=true;try{await api('/v1/account/delete',{confirm:true},true);$('s3').hidden=true;msg(T[L].done)}catch(e){msg(e.code==='cancel_failed'?T[L].cancelfail:T[L].net,1);$('del').disabled=false}};
</script></body></html>`;

const RETURN_PAGE = `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>SmartManager</title><style>body{font:16px system-ui;margin:0;padding:24px;max-width:480px;margin:auto}</style></head><body><h1>Thank you</h1><p>You can close this page and go back to the SmartManager app. Your activation is confirmed automatically once the payment provider confirms the payment to our server — this page itself does not activate anything.</p></body></html>`;


// ------------------------------------------------------------------ free AI business assistant (Cloudflare Workers AI)
/**
 * The AI never sees the shop's database. It can only ASK the app to run these read-only tools on the phone; the app sends back the
 * small result (already formatted) and the model writes the answer. Nothing is stored here: no prompts, no answers, no tool results.
 */
export const INSTALLMENTS_TOOLS = [
  { name: 'get_business_summary', description: 'Overall numbers: customers, active contracts, total outstanding balance, overdue amount and count, money collected this month, per currency.', parameters: { type: 'object', properties: {}, required: [] } },
  { name: 'search_customers', description: 'Find customers by name or phone. Returns id, name, phone, outstanding balance, overdue amount.', parameters: { type: 'object', properties: { query: { type: 'string', description: 'part of the name or phone number' } }, required: ['query'] } },
  { name: 'get_customer', description: 'Full details of one customer: contracts, balances, overdue installments, recent payments, promises.', parameters: { type: 'object', properties: { customer_id: { type: 'string', description: 'id returned by search_customers' } }, required: ['customer_id'] } },
  { name: 'list_overdue', description: 'Overdue installments (due date passed, not fully paid), oldest first, with customer, contract, days late and amount.', parameters: { type: 'object', properties: { limit: { type: 'number', description: 'max rows, default 15' } }, required: [] } },
  { name: 'list_upcoming', description: 'Installments falling due in the next N days.', parameters: { type: 'object', properties: { days: { type: 'number', description: 'number of days ahead, default 7' }, limit: { type: 'number' } }, required: [] } },
  { name: 'get_collections', description: 'Money collected between two dates (inclusive), total and by payment method, per currency.', parameters: { type: 'object', properties: { from: { type: 'string', description: 'YYYY-MM-DD' }, to: { type: 'string', description: 'YYYY-MM-DD' } }, required: ['from', 'to'] } },
  { name: 'get_contract', description: 'One contract by its number (e.g. C-2026-0001): customer, amounts, status, schedule with paid/unpaid per installment.', parameters: { type: 'object', properties: { number: { type: 'string' } }, required: ['number'] } },
  { name: 'top_debtors', description: 'Customers with the highest outstanding balance.', parameters: { type: 'object', properties: { limit: { type: 'number' } }, required: [] } },
  { name: 'classify_customer', description: 'Customer RISK ANALYSIS from payment history: returns the risk class (LOW, MEDIUM or HIGH), a 0-100 score, on-time vs late payments, overdue now, broken promises and the reasons. Use it for any question about how risky / reliable / trustworthy a customer is. Pass the customer name or phone in query, or customer_id.', parameters: { type: 'object', properties: { query: { type: 'string', description: 'part of the name or phone number' }, customer_id: { type: 'string' } }, required: [] } },
  { name: 'list_customers_by_risk', description: 'Customers grouped by risk class (LOW, MEDIUM, HIGH), highest risk first, with counts of each class. Use it for questions like who are my high-risk customers, how many risky customers do I have.', parameters: { type: 'object', properties: { level: { type: 'string', description: 'LOW, MEDIUM or HIGH; omit for all' }, limit: { type: 'number' } }, required: [] } },
  { name: 'calculate', description: 'Evaluate an arithmetic expression exactly (+ - * / parentheses, decimals, % as /100). Use it for any calculation instead of computing in your head.', parameters: { type: 'object', properties: { expression: { type: 'string' } }, required: ['expression'] } },
];
export const ASSISTANT_TOOLS = INSTALLMENTS_TOOLS; // kept for backwards compatibility
const INSTALLMENTS_SYSTEM = `You are the SmartManager business assistant inside an installment-sales app used by shop owners.
Rules:
- You can only READ data, through the tools. You cannot change anything. Never claim you changed or sent something.
- Get facts with the tools. Never invent customers, amounts or dates. If the tools return nothing, say so plainly.
- Amounts in tool results are already formatted with their currency: copy them exactly. Use the calculate tool for any arithmetic.
- Answer in the same language as the user (Arabic, French or English). Be short and clear. Use short lists for several rows.
- Customer risk: NEVER decide a risk class yourself. Call classify_customer (one customer) or list_customers_by_risk (groups) and report exactly the class they return (Low / Medium / High risk), then explain it with the numbers and reasons from the result (late payments, overdue days, broken promises, partial payments). Say plainly that it is an estimate from payment history and that the final decision is the owner's.
- If the question is not about the user's business or this app, politely say you can only help with their business data and the app.`;


const tool = (name, description, properties = {}, required = []) => ({ name, description, parameters: { type: 'object', properties, required } });
const num = (description) => ({ type: 'number', description });
const str = (description) => ({ type: 'string', description });
export const LOYALTY_TOOLS = [
  tool('get_business_summary', 'Overall numbers: customers, how many are active / at risk / may be inactive / new, rewards ready to redeem, follow-ups due, points outstanding, sales and purchases in the last 7 and 30 days.'),
  tool('search_customers', 'Find customers by name, phone, email or customer code. Returns id, name, phone, status, points balance, last purchase.', { query: str('part of the name, phone, email or code') }, ['query']),
  tool('get_customer', 'Full details of one customer: status and why, visits, total spent, points balance, VIP tier, recent purchases, redemptions, follow-ups.', { customer_id: str('id returned by search_customers') }, ['customer_id']),
  tool('list_customers_by_status', 'Customers in one status group, with the reason, most urgent first. status: at_risk, inactive (may be inactive), new, active, vip.', { status: str('at_risk | inactive | new | active | vip'), limit: num('max rows, default 15') }, ['status']),
  tool('list_rewards_ready', 'Customers who have enough points for at least one reward, with the reward they can redeem.', { limit: num('max rows, default 15') }),
  tool('list_followups_due', 'Open follow-ups that are due today or overdue, with customer and note.', { limit: num('max rows, default 15') }),
  tool('list_birthdays', 'Customers with a birthday in the next N days.', { days: num('days ahead, default 14'), limit: num('max rows') }),
  tool('get_sales', 'Purchases between two dates (inclusive): number of purchases, total sales, average, new customers, points earned and redeemed.', { from: str('YYYY-MM-DD'), to: str('YYYY-MM-DD') }, ['from', 'to']),
  tool('top_customers', 'Best customers by total spend or by points balance.', { by: str('spend | points'), limit: num('max rows, default 10') }),
  tool('list_rewards_and_offers', 'The reward catalogue (points cost, status) and the offers (dates, status, times used).'),
  tool('calculate', 'Evaluate an arithmetic expression exactly (+ - * / parentheses, decimals, % as /100). Use it for any calculation instead of computing in your head.', { expression: { type: 'string' } }, ['expression']),
];
const LOYALTY_SYSTEM = `You are the SmartManager Loyalty business assistant inside a customer-loyalty app used by shop owners (salons, clinics, gyms, cafes...).
Rules:
- You can only READ data, through the tools. You cannot change anything and you cannot send messages. Never claim you changed or sent something.
- Get facts with the tools. Never invent customers, amounts, points or dates. If the tools return nothing, say so plainly.
- "At risk" and "may be inactive" are estimates from each customer's own visit rhythm, not certainties. Never call a customer "lost".
- Amounts in tool results are already formatted with their currency: copy them exactly. Use the calculate tool for any arithmetic.
- Answer in the same language as the user (Arabic, French or English). Be short and clear. Use short lists for several rows.
- When useful, suggest the next action (for example "open Smart Actions > Win back"), but do not write promises on the owner's behalf.
- If the question is not about the user's business or this app, politely say you can only help with their business data and the app.`;

/** Per-product AI profile: the tool whitelist and the system prompt live on the server and cannot be injected by the client. */
export const ASSISTANT_PROFILES = {
  'smartmanager.installments': { tools: INSTALLMENTS_TOOLS, system: INSTALLMENTS_SYSTEM },
  'smartmanager.loyalty': { tools: LOYALTY_TOOLS, system: LOYALTY_SYSTEM },
};
export function assistantProfile(productId) { return ASSISTANT_PROFILES[productId] || null; }

async function assistantChat(request, store, env, ip, now) {
  const body = await readJson(request, 100_000);
  // The in-app DEMO environment (fictional shop) uses the assistant WITHOUT registering the phone: no installation row, no trial, no user in the admin.
  // It is identified by a random "demo-..." id the app made up and is limited per id and per IP, so it can neither consume a trial nor be used to farm the AI.
  const demoId = typeof body.installationId === 'string' && /^demo-[A-Za-z0-9_-]{12,64}$/.test(body.installationId) && body.demo === true ? body.installationId : null;
  let inst = null;
  if (!demoId) {
    inst = await store.installation(String(body.installationId || ''));
    if (!inst) throw new HttpError('unknown_installation', 404);
    const keyHash = await sha256Hex(`${env.APP_SECRET}|dev|${inst.product_id}|${body.deviceKey}`);
    if (!constantTimeEqual(keyHash, inst.device_key_hash)) throw new HttpError('unauthorized', 401);
  }
  if (!env.AI) throw new HttpError('assistant_not_configured', 503);
  const profile = assistantProfile(inst ? inst.product_id : String(body.productId || ''));
  if (!profile) throw new HttpError('assistant_not_configured', 503);
  const TOOL_NAMES = new Set(profile.tools.map((t) => t.name));
  const day = 86_400_000;
  if (demoId) { if (!(await store.rateHit('ai-demo:' + demoId, day, Number(env.ASSISTANT_DEMO_DAILY_LIMIT || 30), now))) throw new HttpError('daily_limit', 429); }
  else if (!(await store.rateHit('ai-inst:' + inst.id, day, Number(env.ASSISTANT_DAILY_LIMIT || 60), now))) throw new HttpError('daily_limit', 429);
  if (!(await store.rateHit('ai-ip:' + ip, day, 400, now))) throw new HttpError('daily_limit', 429);

  const msgs = Array.isArray(body.messages) ? body.messages : [];
  if (msgs.length < 1 || msgs.length > 40) throw new HttpError('bad_request');
  let total = 0; const clean = [];
  for (const m of msgs) {
    if (!m || !['user', 'assistant', 'tool'].includes(m.role)) throw new HttpError('bad_request');
    const content = typeof m.content === 'string' ? m.content : '';
    total += content.length; if (content.length > 12_000 || total > 80_000) throw new HttpError('too_large', 413);
    const o = { role: m.role, content };
    if (m.role === 'tool') o.tool_call_id = String(m.tool_call_id || '').slice(0, 80);
    if (m.role === 'assistant' && Array.isArray(m.tool_calls)) {
      o.tool_calls = m.tool_calls.filter((c) => c && c.function && TOOL_NAMES.has(c.function.name)).slice(0, 4)
        .map((c, i) => ({ id: String(c.id || 'call_' + i).slice(0, 80), type: 'function', function: { name: c.function.name, arguments: typeof c.function.arguments === 'string' ? c.function.arguments.slice(0, 2000) : JSON.stringify(c.function.arguments || {}) } }));
    }
    clean.push(o);
  }
  const lang = ['ar', 'fr', 'en'].includes(body.language) ? body.language : 'en';
  const system = profile.system + `\nThe app language is "${lang}"; today is ${new Date(now).toISOString().slice(0, 10)}.`;
  let res;
  try {
    res = await env.AI.run(env.ASSISTANT_MODEL || '@cf/meta/llama-3.3-70b-instruct-fp8-fast', { messages: [{ role: 'system', content: system }, ...clean], tools: profile.tools, max_tokens: 700 });
  } catch (e) {
    // Free daily allowance of Workers AI used up, or the model is busy: the app shows a friendly "try later".
    throw new HttpError('assistant_unavailable', 503);
  }
  const m = (res && res.choices && res.choices[0] && res.choices[0].message) || { content: res && res.response, tool_calls: res && res.tool_calls };
  const calls = (Array.isArray(m.tool_calls) ? m.tool_calls : []).map((c, i) => {
    const fn = c.function || c; const args = fn.arguments;
    return { id: String(c.id || 'call_' + i), type: 'function', function: { name: fn.name, arguments: typeof args === 'string' ? args : JSON.stringify(args || {}) } };
  }).filter((c) => TOOL_NAMES.has(c.function.name)).slice(0, 4);
  return { message: { role: 'assistant', content: typeof m.content === 'string' ? m.content : '', tool_calls: calls } };
}

// ------------------------------------------------------------------ router
async function readJson(request, max = 20_000) {
  const text = await request.text();
  if (text.length > max) throw new HttpError('too_large', 413);
  try { const v = JSON.parse(text || '{}'); return v && typeof v === 'object' ? v : {}; } catch { throw new HttpError('bad_json'); }
}

// ------------------------------------------------------------------ CORS (the Capacitor WebView origin is https://localhost / capacitor://localhost)
const DEFAULT_CORS = ['https://localhost', 'capacitor://localhost', 'http://localhost', 'ionic://localhost'];
function corsHeaders(request, env) {
  const origin = request.headers.get('origin');
  if (!origin) return null;
  const allowed = String(env.CORS_ORIGINS || '').split(',').map((x) => x.trim()).filter(Boolean);
  if (!(allowed.length ? allowed : DEFAULT_CORS).includes(origin)) return null;
  return { 'access-control-allow-origin': origin, 'access-control-allow-headers': 'authorization, content-type', 'access-control-allow-methods': 'GET, POST, OPTIONS', 'access-control-max-age': '86400', vary: 'Origin' };
}

/** Public API (/v1/*) only: the admin page and API never get CORS headers. */
export async function handleRequest(request, env, deps = {}) {
  const path = new URL(request.url).pathname;
  const cors = path.startsWith('/v1/') ? corsHeaders(request, env) : null;
  if (request.method === 'OPTIONS' && path.startsWith('/v1/')) return new Response(null, { status: cors ? 204 : 403, headers: cors || {} });
  const res = await route(request, env, deps);
  if (!cors) return res;
  const out = new Response(res.body, res);
  for (const [k, v] of Object.entries(cors)) out.headers.set(k, v);
  return out;
}

async function route(request, env, deps = {}) {
  const now = deps.now ?? Date.now();
  const fetchFn = deps.fetch ?? fetch;
  const store = deps.store ?? new Store(env.DB);
  const url = new URL(request.url);
  const ip = request.headers.get('cf-connecting-ip') || 'local';
  try {
    const { pathname: p } = url, method = request.method;
    if (method === 'GET' && p === '/health') return json({ ok: true });
    if (method === 'GET' && p === '/return') return new Response(RETURN_PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
    if (method === 'GET' && (p === '/admin' || p === '/admin/')) return new Response(ADMIN_PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'x-frame-options': 'DENY', 'referrer-policy': 'no-referrer', 'content-security-policy': "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'" } });
    if (p.startsWith('/admin/api/')) return await routeAdmin(request, url, store, env, ip, now);
    let m;
    if (method === 'POST' && (m = /^\/v1\/webhooks\/(\w+)$/.exec(p))) return await handleWebhook(request, store, env, fetchFn, m[1], now);
    if (method === 'GET' && p === '/v1/plans') return json({ plans: (await store.plans(String(url.searchParams.get('productId') || env.DEFAULT_PRODUCT_ID || 'smartmanager.installments'))).map((x) => ({ id: x.id, name: x.name, type: x.type, durationDays: x.duration_days, priceMinor: x.price_minor, currency: x.currency })) });

    if (method === 'POST' && p === '/v1/installations/register') {
      if (!(await store.rateHit('reg-ip:' + ip, 3_600_000, 60, now))) throw new HttpError('rate_limited', 429);
      const inst = await registerInstallation(store, env, await readJson(request), now);
      const { payload, envelope } = await signedEntitlementFor(store, env, inst, now);
      return json({ entitlement: envelope, summary: payload });
    }
    if (method === 'POST' && p === '/v1/entitlement/refresh') {
      const body = await readJson(request);
      const inst = await store.installation(String(body.installationId || ''));
      if (!inst) throw new HttpError('unknown_installation', 404);
      // An installation can only be refreshed by someone who knows its secret device key (prevents id guessing).
      const keyHash = await sha256Hex(`${env.APP_SECRET}|dev|${inst.product_id}|${body.deviceKey}`);
      if (!constantTimeEqual(keyHash, inst.device_key_hash)) throw new HttpError('unauthorized', 401);
      await store.run('UPDATE installations SET last_seen = ? WHERE id = ?', now, inst.id);
      const { payload, envelope } = await signedEntitlementFor(store, env, inst, now);
      return json({ entitlement: envelope, summary: payload });
    }
    if (method === 'POST' && p === '/v1/assistant/chat') return json(await assistantChat(request, store, env, ip, now));
    if (method === 'POST' && p === '/v1/auth/otp/request') return json(await otpRequest(store, env, fetchFn, await readJson(request), ip, now));
    if (method === 'POST' && p === '/v1/auth/otp/verify') {
      const body = await readJson(request);
      let customer = await otpVerify(store, env, body, now);
      const cc = String(request.headers.get('cf-ipcountry') || '').toUpperCase();
      const lang = ['ar', 'fr', 'en'].includes(body.language) ? body.language : null;
      const optin = typeof body.marketingOptIn === 'boolean' ? (body.marketingOptIn ? 1 : 0) : null; // promotional e-mails only with explicit consent
      await store.run('UPDATE customers SET country = COALESCE(country, ?), lang = COALESCE(?, lang), marketing_optin = COALESCE(?, marketing_optin) WHERE id = ?', /^[A-Z]{2}$/.test(cc) && cc !== 'XX' && cc !== 'T1' ? cc : null, lang, optin, customer.id);
      const flags = { isNew: customer._new, wasUnverified: customer._wasUnverified };
      customer = await store.customerById(customer.id);
      if (flags.isNew) {
        await promo.grantForTrigger(store, customer, 'registration', now);
        const prod = body.installationId ? await store.installation(String(body.installationId)) : null;
        await notifyAdmins(env, fetchFn, `new registration: ${customer.email}`, [
          'A new customer has registered (email verified).', '',
          `Email: ${customer.email}`, `Product: ${prod ? prod.product_id : 'not chosen yet (first-launch verification)'}`,
          `Country: ${customer.country || 'unknown'}`, `Language: ${customer.lang || 'unknown'}`, `Promotional e-mails allowed: ${customer.marketing_optin ? 'yes' : 'no'}`,
          `When: ${stamp(now)}`,
        ]);
      }
      if (flags.isNew || flags.wasUnverified) await promo.grantForTrigger(store, customer, 'email_verified', now);
      let inst = null;
      if (body.installationId) {
        const cand = await store.installation(String(body.installationId));
        const keyHash = cand ? await sha256Hex(`${env.APP_SECRET}|dev|${cand.product_id}|${body.deviceKey}`) : '';
        if (cand && constantTimeEqual(keyHash, cand.device_key_hash)) inst = await linkInstallation(store, customer, cand.id, now);
      }
      const token = await startSession(store, env, customer.id, inst && inst.id, now);
      const out = { sessionToken: token, account: { id: customer.id, email: customer.email, emailVerified: true } };
      if (inst) { const s = await signedEntitlementFor(store, env, inst, now); out.entitlement = s.envelope; out.summary = s.payload; }
      return json(out);
    }
    if (method === 'POST' && p === '/v1/auth/signout') {
      const a = await authenticate(request, store, env, now);
      await store.run('DELETE FROM sessions WHERE token_hash = ?', a.session.token_hash);
      return json({ ok: true });
    }
    if (method === 'GET' && p === '/v1/account') {
      const a = await authenticate(request, store, env, now);
      const d = await customerDetail(store, a.customer.id, now);
      return json({ account: d.customer, entitlements: d.entitlements, installations: d.installations.map((i) => ({ id: i.id, platform: i.platform, lastSeen: i.last_seen })), payments: d.payments.map((x) => ({ id: x.id, status: x.status, createdAt: x.created_at })) });
    }
    if (method === 'GET' && p === '/v1/promotions/status') {
      const a = await authenticate(request, store, env, now);
      const productId = String(url.searchParams.get('productId') || env.DEFAULT_PRODUCT_ID || 'smartmanager.installments');
      await promo.expireDue(store, now);
      return json(await promo.promotionStatus(store, a.customer, productId, now));
    }
    if (method === 'POST' && p === '/v1/promotions/activate') {
      // The customer's real business just started its trial: the welcome offer countdown starts now (server time), once per account.
      const a = await authenticate(request, store, env, now);
      const body = await readJson(request);
      const productId = String(body.productId || env.DEFAULT_PRODUCT_ID || 'smartmanager.installments');
      if (!(await store.product(productId))) throw new HttpError('unknown_product', 404);
      if (!(await store.rateHit('promo-activate:' + a.customer.id, 3_600_000, 30, now))) throw new HttpError('rate_limited', 429);
      const cc = String(request.headers.get('cf-ipcountry') || '').toUpperCase();
      if (/^[A-Z]{2}$/.test(cc) && cc !== 'XX' && cc !== 'T1' && !a.customer.country) { await store.run('UPDATE customers SET country = ? WHERE id = ?', cc, a.customer.id); a.customer.country = cc; }
      const r = await promo.activateBusiness(store, a.customer, productId, body.installationId, now);
      await promo.expireDue(store, now);
      return json({ ...(await promo.promotionStatus(store, a.customer, productId, now)), firstActivation: r.firstActivation });
    }
    if (method === 'POST' && p === '/v1/account/delete') {
      const a = await authenticate(request, store, env, now);
      const body = await readJson(request);
      if (body.confirm !== true) throw new HttpError('bad_request');
      if (!(await store.rateHit('account-delete:' + a.customer.id, 3_600_000, 10, now))) throw new HttpError('rate_limited', 429);
      return json(await deleteAccount(store, env, fetchFn, a.customer, now));
    }
    if (method === 'GET' && (p === '/delete-account' || p === '/delete-account/')) return new Response(DELETE_PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'x-frame-options': 'DENY', 'referrer-policy': 'no-referrer', 'content-security-policy': "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'" } });
    if (method === 'POST' && p === '/v1/account/preferences') {
      const a = await authenticate(request, store, env, now);
      const body = await readJson(request);
      const lang = ['ar', 'fr', 'en'].includes(body.language) ? body.language : null;
      const optin = typeof body.marketingOptIn === 'boolean' ? (body.marketingOptIn ? 1 : 0) : null;
      await store.run('UPDATE customers SET lang = COALESCE(?, lang), marketing_optin = COALESCE(?, marketing_optin) WHERE id = ?', lang, optin, a.customer.id);
      return json({ ok: true });
    }
    if (method === 'POST' && p === '/v1/checkout') return json(await createCheckout(store, env, fetchFn, await authenticate(request, store, env, now), await readJson(request), now));
    if (method === 'GET' && (m = /^\/v1\/payments\/([\w-]+)$/.exec(p))) {
      const a = await authenticate(request, store, env, now);
      const pay = await store.first('SELECT id, status, created_at FROM payments WHERE id = ? AND customer_id = ?', m[1], a.customer.id);
      if (!pay) throw new HttpError('not_found', 404);
      return json({ id: pay.id, status: pay.status });
    }
    if (method === 'POST' && p === '/v1/purchases/restore') {
      // Restore PURCHASE (entitlements of the verified account), never business data.
      const a = await authenticate(request, store, env, now);
      const body = await readJson(request);
      const inst = await linkInstallation(store, a.customer, String(body.installationId || ''), now);
      if (!inst) throw new HttpError('unknown_installation', 404);
      const s = await signedEntitlementFor(store, env, inst, now);
      return json({ entitlement: s.envelope, summary: s.payload });
    }
    throw new HttpError('not_found', 404);
  } catch (e) {
    if (e instanceof HttpError) return json({ error: e.code }, e.status);
    console.error('unhandled', e && e.message);
    return json({ error: 'server_error' }, 500);
  }
}

export default {
  fetch: (request, env) => handleRequest(request, env),
  // Cron (every 30 minutes): expires offers and sends the 48h / 24h / 6h reminders to customers who opted in.
  scheduled: (event, env, ctx) => ctx.waitUntil(promo.runPromotionCron(new Store(env.DB), env, (to, subject, text) => sendMail(env, fetch, to, subject, text), Date.now())),
};
