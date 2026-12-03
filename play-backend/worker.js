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
export function _resetForTests() { tokenCache = { value: null, until: 0 }; signerCache = null; }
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

export default { fetch: (request, env) => handleRequest(request, env) };
