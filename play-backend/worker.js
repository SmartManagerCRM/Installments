/*
 * SmartManager Play edition - purchase verification backend (Cloudflare Worker, one file, no dependencies).
 *
 * What it does
 *   The app sends a Google Play purchase token. This service asks the Google Play Developer API (purchases.subscriptionsv2.get) what
 *   the token really is, maps Google's subscription state to an entitlement, acknowledges the purchase (never a PENDING one), and
 *   answers with an entitlement SIGNED (ES256) with a private key that only this service holds. The app contains the matching public
 *   key and trusts nothing else, so a fake server or a patched response cannot unlock it.
 *
 * It stores nothing (no database, no personal data). Google is the source of truth on every call.
 *
 * Configuration (Worker settings -> Variables and Secrets)
 *   GOOGLE_SA_JSON            secret  service-account key JSON (needs Play Console permissions "View financial data" + "Manage orders and subscriptions")
 *   ENTITLEMENT_SIGNING_KEY   secret  base64 PKCS#8 of an ECDSA P-256 private key (make one with play-backend/keygen.html)
 *   ALLOWED_PACKAGE           var     e.g. com.smartmanager.installments.app
 *   ALLOWED_PRODUCTS          var     comma separated subscription ids, e.g. smartmanager_pro
 *   GRACE_DAYS                var     optional, default 7 (the grace period configured in Play Console)
 *   TRIAL_OFFER_IDS           var     optional, ids of free-trial offers, e.g. freetrial7d (label only, never used for access)
 *   ACK_ON_VERIFY             var     optional, "false" to leave acknowledgement to the app (default: acknowledge here)
 *
 * Accounts (optional; Google sign-in + SmartManager email accounts, see docs/PLAY_ACCOUNTS.md)
 *   DB                        D1 binding   database created from play-backend/schema.sql
 *   GOOGLE_WEB_CLIENT_ID      var     OAuth *web* client id(s) of your Google Cloud project, comma separated (audience of Google ID tokens)
 *   RESEND_API_KEY            secret  Resend.com API key (verification / reset e-mails)
 *   MAIL_FROM                 var     e.g. "SmartManager <no-reply@your-domain>"
 *   PBKDF2_ITERATIONS         var     optional, default 210000
 *   MAX_DEVICES               var     optional, signed-in devices per account, default 5
 *   SESSION_DAYS              var     optional, default 90
 */

const enc = new TextEncoder();
const DAY = 86_400_000;
const GOOGLE_API = 'https://androidpublisher.googleapis.com/androidpublisher/v3/applications';

// ------------------------------------------------------------------ encoding helpers
export function canon(v) {
  if (v === null || typeof v !== 'object') return JSON.stringify(v);
  if (Array.isArray(v)) return '[' + v.map(canon).join(',') + ']';
  return '{' + Object.keys(v).sort().map((k) => JSON.stringify(k) + ':' + canon(v[k])).join(',') + '}';
}
export function b64uEncode(bytes) {
  let s = ''; for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function b64Decode(text) {
  const s = atob(String(text).replace(/\s+/g, '').replace(/-/g, '+').replace(/_/g, '/'));
  const out = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i); return out;
}
const pemBody = (pem) => pem.split('\n').filter((l) => !l.startsWith('-----')).join('');
export async function sha256Hex(text) {
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', enc.encode(text))), (b) => b.toString(16).padStart(2, '0')).join('');
}
function rawToDer(raw) {
  const trim = (x) => { let i = 0; while (i < x.length - 1 && x[i] === 0) i++; x = x.slice(i); return x[0] & 0x80 ? Uint8Array.from([0, ...x]) : x; };
  const r = trim(raw.slice(0, 32)), s = trim(raw.slice(32, 64));
  const body = [0x02, r.length, ...r, 0x02, s.length, ...s];
  return Uint8Array.from([0x30, body.length, ...body]);
}

// ------------------------------------------------------------------ Google state -> entitlement
const STATE_MAP = {
  SUBSCRIPTION_STATE_ACTIVE: 'ACTIVE',
  SUBSCRIPTION_STATE_CANCELED: 'CANCELED',
  SUBSCRIPTION_STATE_IN_GRACE_PERIOD: 'IN_GRACE_PERIOD',
  SUBSCRIPTION_STATE_ON_HOLD: 'ON_HOLD',
  SUBSCRIPTION_STATE_PAUSED: 'PAUSED',
  SUBSCRIPTION_STATE_EXPIRED: 'EXPIRED',
  SUBSCRIPTION_STATE_PENDING: 'PENDING',
  SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED: 'EXPIRED',
};
const ENTITLED = new Set(['ACTIVE', 'CANCELED', 'IN_GRACE_PERIOD']);
export const isEntitledState = (s) => ENTITLED.has(s);

/** Maps a `subscriptionsv2` response. Unknown or missing values never unlock: they map to UNKNOWN / EXPIRED. */
export function mapSubscription(resp, { allowedProducts, nowMs, graceDays = 7, trialOfferIds = [] }) {
  const lines = (resp.lineItems || []).filter((l) => allowedProducts.includes(l.productId));
  if (!lines.length) return { error: 'wrong_product' };
  const line = lines.slice().sort((a, b) => Date.parse(b.expiryTime || 0) - Date.parse(a.expiryTime || 0))[0];
  const state = STATE_MAP[resp.subscriptionState] || 'UNKNOWN';
  const expiryMs = Date.parse(line.expiryTime || '') || 0;
  let graceEndMs = 0;
  if (state === 'IN_GRACE_PERIOD') graceEndMs = Math.max(expiryMs + graceDays * DAY, nowMs + DAY / 24);
  // Free-trial label (informational only): the newer "offerPhase.freeTrial", else a configured trial offer on the first order (renewal order ids contain "..").
  const offerId = line.offerDetails && line.offerDetails.offerId;
  const firstOrder = !String(resp.latestOrderId || '').includes('..');
  const trial = Boolean(line.offerPhase && line.offerPhase.freeTrial) || (Boolean(offerId) && trialOfferIds.includes(offerId) && firstOrder);
  return {
    state,
    productId: line.productId,
    expiryMs,
    graceEndMs,
    trial: trial && ENTITLED.has(state),
    autoRenew: Boolean(line.autoRenewingPlan && line.autoRenewingPlan.autoRenewEnabled),
    acknowledged: resp.acknowledgementState === 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED',
    test: Boolean(resp.testPurchase),
    acct: (resp.externalAccountIdentifiers && resp.externalAccountIdentifiers.obfuscatedExternalAccountId) || '',
  };
}

// ------------------------------------------------------------------ signing
let signerCache = null;
async function signerFor(env) {
  if (signerCache && signerCache.key === env.ENTITLEMENT_SIGNING_KEY) return signerCache;
  const pkcs8 = b64Decode(env.ENTITLEMENT_SIGNING_KEY);
  const priv = await crypto.subtle.importKey('pkcs8', pkcs8, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign']);
  const jwk = await crypto.subtle.exportKey('jwk', priv);
  const pub = await crypto.subtle.importKey('jwk', { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y, ext: true }, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['verify']);
  const spki = new Uint8Array(await crypto.subtle.exportKey('spki', pub));
  signerCache = { key: env.ENTITLEMENT_SIGNING_KEY, priv, spki, kid: await kidOf(spki) };
  return signerCache;
}
async function kidOf(spki) {
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', spki)), (b) => b.toString(16).padStart(2, '0')).join('').slice(0, 8);
}
/** Returns the envelope as the JSON text the app verifies (`{alg, fmt:"SMI-ENT", kid, payload, sig, v}`). */
export async function signEntitlement(payload, env) {
  const s = await signerFor(env);
  const bytes = enc.encode(canon(payload));
  const raw = new Uint8Array(await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, s.priv, bytes));
  return canon({ alg: 'ES256', fmt: 'SMI-ENT', kid: s.kid, payload: b64uEncode(bytes), sig: b64uEncode(rawToDer(raw)), v: 1 });
}

// ------------------------------------------------------------------ Google API access
let tokenCache = { value: null, until: 0 };
/** Test hook: forget cached Google token and signer. */
export function _resetForTests() { tokenCache = { value: null, until: 0 }; signerCache = null; jwksCache = { keys: null, until: 0 }; }
async function googleAccessToken(env, fetchFn) {
  const now = Date.now();
  if (tokenCache.value && tokenCache.until - 60_000 > now) return tokenCache.value;
  const sa = JSON.parse(env.GOOGLE_SA_JSON);
  const iat = Math.floor(now / 1000);
  const header = b64uEncode(enc.encode(JSON.stringify({ alg: 'RS256', typ: 'JWT' })));
  const claims = b64uEncode(enc.encode(JSON.stringify({ iss: sa.client_email, scope: 'https://www.googleapis.com/auth/androidpublisher', aud: 'https://oauth2.googleapis.com/token', iat, exp: iat + 3600 })));
  const key = await crypto.subtle.importKey('pkcs8', b64Decode(pemBody(sa.private_key)), { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const sig = b64uEncode(new Uint8Array(await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, enc.encode(header + '.' + claims))));
  const res = await fetchFn('https://oauth2.googleapis.com/token', {
    method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: 'grant_type=' + encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer') + '&assertion=' + header + '.' + claims + '.' + sig,
  });
  if (!res.ok) throw new UpstreamError('upstream_auth', 502);
  const j = await res.json();
  tokenCache = { value: j.access_token, until: now + (j.expires_in || 3600) * 1000 };
  return tokenCache.value;
}
class UpstreamError extends Error { constructor(code, status) { super(code); this.code = code; this.status = status; } }

async function getSubscription(pkg, token, accessToken, fetchFn) {
  const res = await fetchFn(`${GOOGLE_API}/${encodeURIComponent(pkg)}/purchases/subscriptionsv2/tokens/${encodeURIComponent(token)}`, { headers: { authorization: 'Bearer ' + accessToken } });
  if (res.status === 400 || res.status === 404 || res.status === 410) throw new UpstreamError('purchase_not_found', 404);
  if (res.status === 401 || res.status === 403) throw new UpstreamError('upstream_auth', 502);
  if (!res.ok) throw new UpstreamError('upstream_unavailable', 502);
  return res.json();
}
async function acknowledge(pkg, productId, token, accessToken, fetchFn) {
  const res = await fetchFn(`${GOOGLE_API}/${encodeURIComponent(pkg)}/purchases/subscriptions/${encodeURIComponent(productId)}/tokens/${encodeURIComponent(token)}:acknowledge`, {
    method: 'POST', headers: { authorization: 'Bearer ' + accessToken, 'content-type': 'application/json' }, body: '{}',
  });
  return res.ok;
}

// ------------------------------------------------------------------ HTTP handler
const json = (obj, status = 200) => new Response(JSON.stringify(obj), { status, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' } });
const TOKEN_RE = /^[A-Za-z0-9._\-]{16,2048}$/;

export async function handleRequest(request, env, deps = {}) {
  const fetchFn = deps.fetch || fetch;
  const now = deps.now ? deps.now() : Date.now();
  const url = new URL(request.url);
  if (url.pathname === '/health') return json({ ok: true });
  try {
    const store = deps.store !== undefined ? deps.store : (env.DB ? new D1Store(env.DB) : null);
    const handled = await routeAccounts(request, url, env, { store, fetchFn, now });
    if (handled) return handled;
  } catch (e) {
    if (e instanceof AuthError || e instanceof UpstreamError) return json({ error: e.code }, e.status);
    console.error('account route failed:', e && e.message); // no request data is logged
    return json({ error: 'internal' }, 500);
  }
  if (url.pathname !== '/v1/entitlement') return json({ error: 'not_found' }, 404);
  if (request.method !== 'POST') return json({ error: 'method_not_allowed' }, 405);

  let body;
  try { body = await request.json(); } catch (e) { return json({ error: 'bad_json' }, 400); }
  const pkg = body && body.packageName, token = body && body.purchaseToken;
  if (pkg !== env.ALLOWED_PACKAGE) return json({ error: 'wrong_package' }, 400);
  if (typeof token !== 'string' || !TOKEN_RE.test(token)) return json({ error: 'bad_token' }, 400);
  const allowedProducts = String(env.ALLOWED_PRODUCTS || '').split(',').map((s) => s.trim()).filter(Boolean);
  if (!allowedProducts.length) return json({ error: 'server_not_configured' }, 500);

  try {
    const access = await googleAccessToken(env, fetchFn);
    const sub = await getSubscription(pkg, token, access, fetchFn);
    const m = mapSubscription(sub, {
      allowedProducts, nowMs: now, graceDays: Number(env.GRACE_DAYS || 7),
      trialOfferIds: String(env.TRIAL_OFFER_IDS || '').split(',').map((s) => s.trim()).filter(Boolean),
    });
    if (m.error) return json({ error: m.error }, 403);

    // Acknowledge only a paid, entitled purchase that is not acknowledged yet. A PENDING purchase is never acknowledged.
    let acknowledged = m.acknowledged;
    if (!acknowledged && isEntitledState(m.state) && env.ACK_ON_VERIFY !== 'false') acknowledged = await acknowledge(pkg, m.productId, token, access, fetchFn);

    const payload = {
      v: 1, pkg, productId: m.productId, state: m.state, expiryMs: m.expiryMs, graceEndMs: m.graceEndMs, trial: m.trial, autoRenew: m.autoRenew,
      acknowledged, test: m.test, acct: m.acct, issuedMs: now, tokenHash: await sha256Hex(token),
    };
    return new Response(await signEntitlement(payload, env), { status: 200, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' } });
  } catch (e) {
    if (e instanceof UpstreamError) return json({ error: e.code }, e.status);
    return json({ error: 'internal' }, 500);
  }
}

// ================================================================== ACCOUNTS (Google sign-in + SmartManager e-mail accounts)
// Optional layer: the app works without it. It links a Google Play subscription to a person so access can be restored on another
// phone or Google account, and it is the foundation for future cloud sync. Nothing here can unlock the app by itself: access always
// comes from a subscription that Google Play confirms (see accountEntitlement).

const randomBytes = (n) => crypto.getRandomValues(new Uint8Array(n));
const hexOf = (u8) => Array.from(u8, (b) => b.toString(16).padStart(2, '0')).join('');
export function constantTimeEqual(a, b) {
  a = String(a); b = String(b);
  let d = a.length ^ b.length;
  for (let i = 0; i < Math.max(a.length, b.length); i++) d |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return d === 0;
}
const DEVICE_RE = /^[A-Za-z0-9_-]{8,64}$/;
export const EMAIL_RE = /^[^\s@]{1,64}@[^\s@]{1,190}\.[^\s@]{2,}$/;
export const normEmail = (e) => String(e || '').trim().toLowerCase();
export function passwordProblem(pw) {
  if (typeof pw !== 'string' || pw.length < 10) return 'password_too_short';
  if (pw.length > 128) return 'password_too_long';
  if (/^(.)\1+$/.test(pw)) return 'password_too_weak';
  return null;
}
async function pbkdf2(password, salt, iterations) {
  const key = await crypto.subtle.importKey('raw', enc.encode(password), 'PBKDF2', false, ['deriveBits']);
  return b64uEncode(new Uint8Array(await crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt, iterations }, key, 256)));
}
async function newPasswordRecord(password, env) {
  const salt = randomBytes(16), iter = Number(env.PBKDF2_ITERATIONS || 210_000);
  return { pw_hash: await pbkdf2(password, salt, iter), pw_salt: b64uEncode(salt), pw_iter: iter };
}
async function passwordMatches(account, password, env) {
  // Always do the same work, also for unknown accounts (no timing difference that reveals which e-mails are registered).
  const salt = account && account.pw_salt ? b64Decode(account.pw_salt) : new Uint8Array(16);
  const iter = account && account.pw_iter ? account.pw_iter : Number(env.PBKDF2_ITERATIONS || 210_000);
  const got = await pbkdf2(password, salt, iter);
  return Boolean(account && account.pw_hash) && constantTimeEqual(got, account.pw_hash);
}
const sha256HexOf = (text) => sha256Hex(text);

// ------------------------------------------------------------------ storage (D1 in production, memory in tests)
export class MemoryStore {
  constructor() { this.accounts = new Map(); this.sessions = new Map(); this.codes = new Map(); this.failMap = new Map(); this.purchases = new Map(); }
  async accountById(id) { return this.accounts.get(id) || null; }
  async accountByEmail(email) { return [...this.accounts.values()].find((a) => a.email === email) || null; }
  async accountByGoogleSub(sub) { return [...this.accounts.values()].find((a) => a.google_sub === sub) || null; }
  async createAccount(a) { this.accounts.set(a.id, { pw_hash: null, pw_salt: null, pw_iter: null, google_sub: null, ...a }); }
  async updateAccount(id, fields) { Object.assign(this.accounts.get(id), fields); }
  async deleteAccount(id) {
    this.accounts.delete(id);
    for (const [k, v] of this.sessions) if (v.account_id === id) this.sessions.delete(k);
    for (const [k, v] of this.purchases) if (v.account_id === id) this.purchases.delete(k);
    for (const k of this.codes.keys()) if (k.startsWith(id + '|')) this.codes.delete(k);
  }
  async createSession(x) { this.sessions.set(x.token_hash, { ...x }); }
  async session(hash) { return this.sessions.get(hash) || null; }
  async touchSession(hash, expiresAt, now) { Object.assign(this.sessions.get(hash), { expires_at: expiresAt, last_used: now }); }
  async deleteSession(hash) { this.sessions.delete(hash); }
  async deleteSessionsOf(accountId) { for (const [k, v] of this.sessions) if (v.account_id === accountId) this.sessions.delete(k); }
  async sessionsOf(accountId) { return [...this.sessions.values()].filter((x) => x.account_id === accountId).sort((a, b) => a.created_at - b.created_at); }
  async putCode(c) { this.codes.set(c.account_id + '|' + c.kind, { attempts: 0, ...c }); }
  async code(accountId, kind) { return this.codes.get(accountId + '|' + kind) || null; }
  async bumpCode(accountId, kind) { this.codes.get(accountId + '|' + kind).attempts++; }
  async deleteCode(accountId, kind) { this.codes.delete(accountId + '|' + kind); }
  async failures(email) { return this.failMap.get(email) || null; }
  async setFailures(email, count, lockedUntil, now) { this.failMap.set(email, { email, count, locked_until: lockedUntil, updated_at: now }); }
  async clearFailures(email) { this.failMap.delete(email); }
  async purchaseByHash(h) { return this.purchases.get(h) || null; }
  async putPurchase(p) { this.purchases.set(p.token_hash, { ...p }); }
  async purchasesOf(accountId) { return [...this.purchases.values()].filter((p) => p.account_id === accountId).sort((a, b) => a.linked_at - b.linked_at); }
}

/** Cloudflare D1 implementation (schema: play-backend/schema.sql). Uses only prepare/bind/first/all/run/batch. */
export class D1Store {
  constructor(db) { this.db = db; }
  q(sql, ...args) { return this.db.prepare(sql).bind(...args); }
  first(sql, ...args) { return this.q(sql, ...args).first(); }
  async all(sql, ...args) { return (await this.q(sql, ...args).all()).results || []; }
  run(sql, ...args) { return this.q(sql, ...args).run(); }
  accountById(id) { return this.first('SELECT * FROM accounts WHERE id = ?', id); }
  accountByEmail(email) { return this.first('SELECT * FROM accounts WHERE email = ?', email); }
  accountByGoogleSub(sub) { return this.first('SELECT * FROM accounts WHERE google_sub = ?', sub); }
  createAccount(a) {
    return this.run('INSERT INTO accounts (id, email, email_verified, pw_hash, pw_salt, pw_iter, google_sub, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
      a.id, a.email, a.email_verified ? 1 : 0, a.pw_hash ?? null, a.pw_salt ?? null, a.pw_iter ?? null, a.google_sub ?? null, a.created_at);
  }
  async updateAccount(id, fields) {
    const cols = Object.keys(fields); if (!cols.length) return;
    const allowed = new Set(['email_verified', 'pw_hash', 'pw_salt', 'pw_iter', 'google_sub']);
    for (const c of cols) if (!allowed.has(c)) throw new Error('bad column ' + c);
    await this.run(`UPDATE accounts SET ${cols.map((c) => c + ' = ?').join(', ')} WHERE id = ?`, ...cols.map((c) => (c === 'email_verified' ? (fields[c] ? 1 : 0) : fields[c])), id);
  }
  deleteAccount(id) {
    return this.db.batch([
      this.q('DELETE FROM sessions WHERE account_id = ?', id), this.q('DELETE FROM purchases WHERE account_id = ?', id),
      this.q('DELETE FROM codes WHERE account_id = ?', id), this.q('DELETE FROM accounts WHERE id = ?', id),
    ]);
  }
  createSession(x) { return this.run('INSERT INTO sessions (token_hash, account_id, device_id, created_at, expires_at, last_used) VALUES (?, ?, ?, ?, ?, ?)', x.token_hash, x.account_id, x.device_id, x.created_at, x.expires_at, x.last_used); }
  session(hash) { return this.first('SELECT * FROM sessions WHERE token_hash = ?', hash); }
  touchSession(hash, expiresAt, now) { return this.run('UPDATE sessions SET expires_at = ?, last_used = ? WHERE token_hash = ?', expiresAt, now, hash); }
  deleteSession(hash) { return this.run('DELETE FROM sessions WHERE token_hash = ?', hash); }
  deleteSessionsOf(accountId) { return this.run('DELETE FROM sessions WHERE account_id = ?', accountId); }
  sessionsOf(accountId) { return this.all('SELECT * FROM sessions WHERE account_id = ? ORDER BY created_at ASC', accountId); }
  putCode(c) { return this.run('INSERT OR REPLACE INTO codes (account_id, kind, code_hash, expires_at, attempts) VALUES (?, ?, ?, ?, 0)', c.account_id, c.kind, c.code_hash, c.expires_at); }
  code(accountId, kind) { return this.first('SELECT * FROM codes WHERE account_id = ? AND kind = ?', accountId, kind); }
  bumpCode(accountId, kind) { return this.run('UPDATE codes SET attempts = attempts + 1 WHERE account_id = ? AND kind = ?', accountId, kind); }
  deleteCode(accountId, kind) { return this.run('DELETE FROM codes WHERE account_id = ? AND kind = ?', accountId, kind); }
  failures(email) { return this.first('SELECT * FROM login_failures WHERE email = ?', email); }
  setFailures(email, count, lockedUntil, now) { return this.run('INSERT OR REPLACE INTO login_failures (email, count, locked_until, updated_at) VALUES (?, ?, ?, ?)', email, count, lockedUntil, now); }
  clearFailures(email) { return this.run('DELETE FROM login_failures WHERE email = ?', email); }
  purchaseByHash(h) { return this.first('SELECT * FROM purchases WHERE token_hash = ?', h); }
  putPurchase(p) { return this.run('INSERT OR REPLACE INTO purchases (token_hash, token, account_id, product_id, linked_at) VALUES (?, ?, ?, ?, ?)', p.token_hash, p.token, p.account_id, p.product_id, p.linked_at); }
  purchasesOf(accountId) { return this.all('SELECT * FROM purchases WHERE account_id = ? ORDER BY linked_at ASC', accountId); }
}

// ------------------------------------------------------------------ e-mail (Resend)
async function sendMail(env, fetchFn, to, subject, text) {
  if (!env.RESEND_API_KEY || !env.MAIL_FROM) throw new UpstreamError('email_not_configured', 503);
  const res = await fetchFn('https://api.resend.com/emails', {
    method: 'POST', headers: { authorization: 'Bearer ' + env.RESEND_API_KEY, 'content-type': 'application/json' },
    body: JSON.stringify({ from: env.MAIL_FROM, to: [to], subject, text }),
  });
  if (!res.ok) throw new UpstreamError('email_failed', 502);
}

// ------------------------------------------------------------------ Google ID token (Sign in with Google)
let jwksCache = { keys: null, until: 0 };
const b64uToBytes = (t) => b64Decode(t);
async function googleKeys(fetchFn, now, force = false) {
  if (!force && jwksCache.keys && jwksCache.until > now) return jwksCache.keys;
  const res = await fetchFn('https://www.googleapis.com/oauth2/v3/certs');
  if (!res.ok) throw new UpstreamError('upstream_unavailable', 502);
  const j = await res.json();
  jwksCache = { keys: j.keys || [], until: now + 3600_000 };
  return jwksCache.keys;
}
/** Verifies a Google ID token (RS256 signature, issuer, audience = your web client id, expiry). Returns the identity or throws AuthError. */
export async function verifyGoogleIdToken(idToken, env, fetchFn, nowMs, expectedNonce) {
  const bad = () => new AuthError('invalid_google_token');
  const parts = String(idToken || '').split('.');
  if (parts.length !== 3) throw bad();
  let header, payload;
  try { header = JSON.parse(new TextDecoder().decode(b64uToBytes(parts[0]))); payload = JSON.parse(new TextDecoder().decode(b64uToBytes(parts[1]))); } catch (e) { throw bad(); }
  if (header.alg !== 'RS256' || !header.kid) throw bad();
  let jwk = (await googleKeys(fetchFn, nowMs)).find((k) => k.kid === header.kid);
  if (!jwk) jwk = (await googleKeys(fetchFn, nowMs, true)).find((k) => k.kid === header.kid);
  if (!jwk) throw bad();
  const key = await crypto.subtle.importKey('jwk', { kty: jwk.kty, n: jwk.n, e: jwk.e, alg: 'RS256', ext: true }, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
  const ok = await crypto.subtle.verify('RSASSA-PKCS1-v1_5', key, b64uToBytes(parts[2]), enc.encode(parts[0] + '.' + parts[1]));
  if (!ok) throw bad();
  const audiences = String(env.GOOGLE_WEB_CLIENT_ID || '').split(',').map((x) => x.trim()).filter(Boolean);
  if (!audiences.length || !audiences.includes(payload.aud)) throw bad();
  if (payload.iss !== 'accounts.google.com' && payload.iss !== 'https://accounts.google.com') throw bad();
  const now = Math.floor(nowMs / 1000);
  if (!(payload.exp > now) || (payload.iat && payload.iat > now + 300)) throw bad();
  if (!payload.sub || !payload.email) throw bad();
  if (!(payload.email_verified === true || payload.email_verified === 'true')) throw bad();
  if (expectedNonce && payload.nonce !== expectedNonce) throw bad();
  return { sub: String(payload.sub), email: normEmail(payload.email) };
}

class AuthError extends Error { constructor(code, status = 401) { super(code); this.code = code; this.status = status; } }

// ------------------------------------------------------------------ sessions
const DAY_MS = 86_400_000;
async function startSession(store, env, accountId, deviceId, now) {
  const token = 'sm_' + b64uEncode(randomBytes(32));
  const max = Number(env.MAX_DEVICES || 5);
  const existing = await store.sessionsOf(accountId);
  // Device policy: at most MAX_DEVICES signed-in devices per account; the least recently created sign-in is signed out.
  const sameDevice = existing.filter((x) => x.device_id === deviceId);
  for (const x of sameDevice) await store.deleteSession(x.token_hash);
  const others = existing.filter((x) => x.device_id !== deviceId);
  for (const x of others.slice(0, Math.max(0, others.length - (max - 1)))) await store.deleteSession(x.token_hash);
  await store.createSession({ token_hash: await sha256HexOf(token), account_id: accountId, device_id: deviceId, created_at: now, expires_at: now + Number(env.SESSION_DAYS || 90) * DAY_MS, last_used: now });
  return token;
}
async function authenticate(request, store, env, now) {
  const m = /^Bearer (sm_[A-Za-z0-9_-]{20,100})$/.exec(request.headers.get('authorization') || '');
  if (!m) throw new AuthError('unauthorized');
  const hash = await sha256HexOf(m[1]);
  const s = await store.session(hash);
  if (!s || s.expires_at <= now) throw new AuthError('unauthorized');
  const account = await store.accountById(s.account_id);
  if (!account) throw new AuthError('unauthorized');
  if (now - s.last_used > DAY_MS) await store.touchSession(hash, now + Number(env.SESSION_DAYS || 90) * DAY_MS, now); // sliding expiry
  return { account, session: s, hash };
}
const accountView = (a) => ({ id: a.id, email: a.email, emailVerified: Boolean(a.email_verified), hasPassword: Boolean(a.pw_hash), google: Boolean(a.google_sub) });
const newId = () => 'acc_' + hexOf(randomBytes(12));
const newCode = () => String(new DataView(randomBytes(4).buffer).getUint32(0) % 1_000_000).padStart(6, '0');
const CODE_TTL = 10 * 60_000, CODE_ATTEMPTS = 5, LOCK_AFTER = 5, LOCK_MS = 15 * 60_000;

async function issueCode(store, env, fetchFn, account, kind, now) {
  const prev = await store.code(account.id, kind);
  if (prev && prev.expires_at - CODE_TTL > now - 60_000) return; // at most one e-mail per minute and kind (no mail bombing of a victim)
  const code = newCode();
  await store.putCode({ account_id: account.id, kind, code_hash: await sha256HexOf(`${kind}:${account.id}:${code}`), expires_at: now + CODE_TTL });
  const text = kind === 'verify'
    ? `Your SmartManager verification code is ${code}. It is valid for 10 minutes. If you did not create an account, ignore this e-mail.`
    : `Your SmartManager password reset code is ${code}. It is valid for 10 minutes. If you did not ask for it, ignore this e-mail: your password has not changed.`;
  await sendMail(env, fetchFn, account.email, kind === 'verify' ? 'SmartManager verification code' : 'SmartManager password reset code', text);
}
async function checkCode(store, account, kind, code, now) {
  const c = await store.code(account.id, kind);
  if (!c || c.expires_at <= now || c.attempts >= CODE_ATTEMPTS) throw new AuthError('invalid_code', 400);
  if (!constantTimeEqual(await sha256HexOf(`${kind}:${account.id}:${String(code || '').trim()}`), c.code_hash)) { await store.bumpCode(account.id, kind); throw new AuthError('invalid_code', 400); }
  await store.deleteCode(account.id, kind);
}

// ------------------------------------------------------------------ account routes
async function readJson(request) {
  const text = await request.text();
  if (text.length > 16_384) throw new AuthError('too_large', 413);
  try { return JSON.parse(text || '{}'); } catch (e) { throw new AuthError('bad_json', 400); }
}
function needDevice(body) { if (!DEVICE_RE.test(String(body.deviceId || ''))) throw new AuthError('bad_device', 400); return body.deviceId; }
const sessionResponse = async (store, env, account, deviceId, now) => json({ sessionToken: await startSession(store, env, account.id, deviceId, now), account: accountView(account) });

async function routeAccounts(request, url, env, deps) {
  const { store, fetchFn, now } = deps;
  const path = url.pathname;
  if (request.method === 'GET' && path === '/account-deletion') return new Response(DELETION_PAGE, { status: 200, headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
  if (!path.startsWith('/v1/auth/') && !path.startsWith('/v1/account')) return null;
  if (!store) return json({ error: 'accounts_not_configured' }, 503);
  if (request.method !== 'POST' && !(request.method === 'GET' && path === '/v1/account') && !(request.method === 'DELETE' && path === '/v1/account')) return json({ error: 'method_not_allowed' }, 405);

  if (path === '/v1/auth/google') {
    const b = await readJson(request); const deviceId = needDevice(b);
    const id = await verifyGoogleIdToken(b.idToken, env, fetchFn, now, b.nonce);
    let account = await store.accountByGoogleSub(id.sub);
    if (!account) {
      const byEmail = await store.accountByEmail(id.email);
      if (byEmail) { // Google verified this address: attach Google sign-in to the existing account
        // If that account was never verified, whoever created it may be an attacker who pre-registered the victim's address with a password
        // they know: drop that password so only the verified owner (Google, or a later e-mail reset) controls the account.
        const fields = { google_sub: id.sub, email_verified: true };
        if (!byEmail.email_verified) Object.assign(fields, { pw_hash: null, pw_salt: null, pw_iter: null });
        await store.updateAccount(byEmail.id, fields); account = await store.accountById(byEmail.id);
      } else {
        account = { id: newId(), email: id.email, email_verified: true, google_sub: id.sub, created_at: now }; await store.createAccount(account);
      }
    }
    return sessionResponse(store, env, account, deviceId, now);
  }

  if (path === '/v1/auth/register') {
    const b = await readJson(request); const deviceId = needDevice(b);
    void deviceId;
    const email = normEmail(b.email);
    if (!EMAIL_RE.test(email)) return json({ error: 'bad_email' }, 400);
    const pwProblem = passwordProblem(b.password); if (pwProblem) return json({ error: pwProblem }, 400);
    if (!env.RESEND_API_KEY || !env.MAIL_FROM) return json({ error: 'email_not_configured' }, 503);
    const existing = await store.accountByEmail(email);
    if (!existing) {
      const account = { id: newId(), email, email_verified: false, created_at: now, ...(await newPasswordRecord(b.password, env)) };
      await store.createAccount(account); await issueCode(store, env, fetchFn, account, 'verify', now);
    } else if (!existing.email_verified) {
      await store.updateAccount(existing.id, await newPasswordRecord(b.password, env)); await issueCode(store, env, fetchFn, existing, 'verify', now);
    } else {
      await sendMail(env, fetchFn, email, 'SmartManager account', 'Someone tried to create a SmartManager account with this e-mail address, but you already have one. Sign in, or use "Forgot password" if you do not remember the password.');
    }
    return json({ status: 'verification_sent' }); // identical answer whether or not the address was already registered
  }

  if (path === '/v1/auth/verify-email') {
    const b = await readJson(request); const deviceId = needDevice(b);
    const account = await store.accountByEmail(normEmail(b.email));
    if (!account) return json({ error: 'invalid_code' }, 400);
    await checkCode(store, account, 'verify', b.code, now);
    await store.updateAccount(account.id, { email_verified: true });
    return sessionResponse(store, env, { ...account, email_verified: 1 }, deviceId, now);
  }

  if (path === '/v1/auth/login') {
    const b = await readJson(request); const deviceId = needDevice(b);
    const email = normEmail(b.email), password = String(b.password || '');
    const f = await store.failures(email);
    if (f && f.locked_until > now) return json({ error: 'too_many_attempts', retryAfterSeconds: Math.ceil((f.locked_until - now) / 1000) }, 429);
    const account = await store.accountByEmail(email);
    const ok = await passwordMatches(account, password, env);
    if (!ok) {
      const count = (f && f.updated_at > now - LOCK_MS ? f.count : 0) + 1;
      await store.setFailures(email, count, count >= LOCK_AFTER ? now + LOCK_MS : 0, now);
      return json({ error: 'invalid_credentials' }, 401);
    }
    await store.clearFailures(email);
    if (!account.email_verified) { try { await issueCode(store, env, fetchFn, account, 'verify', now); } catch (e) { /* mail problem: still tell the user to verify */ } return json({ error: 'email_not_verified' }, 403); }
    return sessionResponse(store, env, account, deviceId, now);
  }

  if (path === '/v1/auth/forgot') {
    const b = await readJson(request);
    const account = await store.accountByEmail(normEmail(b.email));
    if (account) { try { await issueCode(store, env, fetchFn, account, 'reset', now); } catch (e) { /* never reveal whether the address exists */ } }
    return json({ status: 'reset_sent_if_registered' });
  }

  if (path === '/v1/auth/reset') {
    const b = await readJson(request);
    const account = await store.accountByEmail(normEmail(b.email));
    const pwProblem = passwordProblem(b.newPassword); if (pwProblem) return json({ error: pwProblem }, 400);
    if (!account) return json({ error: 'invalid_code' }, 400);
    await checkCode(store, account, 'reset', b.code, now);
    await store.updateAccount(account.id, { ...(await newPasswordRecord(b.newPassword, env)), email_verified: true });
    await store.deleteSessionsOf(account.id); // everybody is signed out after a password reset
    await store.clearFailures(account.email);
    return json({ status: 'password_changed' });
  }

  // ----- authenticated routes
  const auth = await authenticate(request, store, env, now);
  const { account } = auth;

  if (path === '/v1/auth/logout') { await store.deleteSession(auth.hash); return json({ status: 'signed_out' }); }
  if (path === '/v1/account' && request.method === 'GET') return json({ account: accountView(account), devices: (await store.sessionsOf(account.id)).length, purchases: (await store.purchasesOf(account.id)).length });
  if (path === '/v1/account' && request.method === 'DELETE') { await store.deleteAccount(account.id); return json({ status: 'deleted' }); }

  if (path === '/v1/account/link-purchase') {
    const b = await readJson(request);
    if (typeof b.purchaseToken !== 'string' || !TOKEN_RE.test(b.purchaseToken)) return json({ error: 'bad_token' }, 400);
    const m = await verifyWithGoogle(env, fetchFn, now, b.purchaseToken);
    if (m.error) return json({ error: m.error }, m.status || 403);
    if (!['ACTIVE', 'CANCELED', 'IN_GRACE_PERIOD', 'ON_HOLD', 'PAUSED'].includes(m.state)) return json({ error: 'not_linkable', state: m.state }, 409);
    const hash = await sha256Hex(b.purchaseToken);
    const existing = await store.purchaseByHash(hash);
    if (existing && existing.account_id !== account.id) return json({ error: 'purchase_linked_to_another_account' }, 409);
    if (!existing && (await store.purchasesOf(account.id)).length >= 10) return json({ error: 'too_many_purchases' }, 409);
    await store.putPurchase({ token_hash: hash, token: b.purchaseToken, account_id: account.id, product_id: m.productId, linked_at: existing ? existing.linked_at : now });
    return json({ linked: true, state: m.state });
  }

  if (path === '/v1/account/entitlement') {
    const rows = await store.purchasesOf(account.id);
    if (!rows.length) return json({ error: 'no_subscription' }, 404);
    let best = null, upstreamFailed = false;
    for (const row of rows.slice(-5)) {
      const m = await verifyWithGoogle(env, fetchFn, now, row.token);
      if (m.error) { if (m.status === 502) upstreamFailed = true; continue; }
      const rank = (x) => [isEntitledState(x.state) ? 1 : 0, x.expiryMs];
      if (!best || rank(m) > rank(best.m) || (rank(m)[0] === rank(best.m)[0] && rank(m)[1] > rank(best.m)[1])) best = { m, row };
    }
    if (!best) return json({ error: upstreamFailed ? 'upstream_unavailable' : 'no_subscription' }, upstreamFailed ? 502 : 404);
    const { m, row } = best;
    return new Response(await signEntitlement({
      v: 1, pkg: env.ALLOWED_PACKAGE, productId: m.productId, state: m.state, expiryMs: m.expiryMs, graceEndMs: m.graceEndMs, trial: m.trial, autoRenew: m.autoRenew,
      acknowledged: m.acknowledged, test: m.test, acct: account.id, issuedMs: now, tokenHash: row.token_hash,
    }, env), { status: 200, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' } });
  }
  return json({ error: 'not_found' }, 404);
}

/** Google Play check shared by /v1/entitlement and the account routes. Returns the mapped subscription or {error,status}. */
async function verifyWithGoogle(env, fetchFn, now, token) {
  const allowedProducts = String(env.ALLOWED_PRODUCTS || '').split(',').map((s) => s.trim()).filter(Boolean);
  try {
    const access = await googleAccessToken(env, fetchFn);
    const sub = await getSubscription(env.ALLOWED_PACKAGE, token, access, fetchFn);
    const m = mapSubscription(sub, { allowedProducts, nowMs: now, graceDays: Number(env.GRACE_DAYS || 7), trialOfferIds: String(env.TRIAL_OFFER_IDS || '').split(',').map((s) => s.trim()).filter(Boolean) });
    return m.error ? { error: m.error, status: 403 } : m;
  } catch (e) {
    if (e instanceof UpstreamError) return { error: e.code, status: e.status };
    return { error: 'internal', status: 500 };
  }
}

const DELETION_PAGE = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Delete your SmartManager account</title>
<style>body{font:16px system-ui,sans-serif;max-width:560px;margin:30px auto;padding:0 16px;color:#0b2a5b}input,button{font:16px inherit;padding:10px;width:100%;box-sizing:border-box;margin:6px 0}button{background:#c0392b;color:#fff;border:0;border-radius:8px}#out{margin-top:12px;font-weight:600}</style></head><body>
<h1>Delete your SmartManager account</h1>
<p>This permanently deletes your SmartManager account (e-mail, sign-in methods, linked subscription references and signed-in devices) from our server. It does <b>not</b> cancel your Google Play subscription (cancel it in Google Play) and it does not delete the data stored on your phone.</p>
<p>Signed up with Google? Use "Forgot password" in the app or ask for a reset code below, then enter it as the password reset to set a password and continue.</p>
<input id="email" type="email" placeholder="E-mail" autocomplete="username"><input id="password" type="password" placeholder="Password" autocomplete="current-password">
<button id="go">Delete my account</button><p id="out"></p>
<script>
const out = (t) => document.getElementById('out').textContent = t;
document.getElementById('go').onclick = async () => {
  try {
    const dev = 'web-' + Math.random().toString(36).slice(2, 12);
    const r = await fetch('/v1/auth/login', { method: 'POST', body: JSON.stringify({ email: email.value, password: password.value, deviceId: dev }) });
    const j = await r.json(); if (!r.ok) return out('Sign-in failed: ' + (j.error || r.status));
    if (!confirm('Delete this account permanently?')) return out('Cancelled.');
    const d = await fetch('/v1/account', { method: 'DELETE', headers: { authorization: 'Bearer ' + j.sessionToken } });
    out(d.ok ? 'Your account was deleted.' : 'Deletion failed, please try again.');
  } catch (e) { out('Network problem, please try again.'); }
};
</script></body></html>`;

export default { fetch: (request, env) => handleRequest(request, env) };
