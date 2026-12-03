import test from 'node:test';
import assert from 'node:assert/strict';
import nodeCrypto, { webcrypto as crypto } from 'node:crypto';
import { handleRequest, mapSubscription, canon, signEntitlement, sha256Hex, _resetForTests } from '../worker.js';

const NOW = Date.parse('2026-12-01T12:00:00Z');
const PKG = 'com.test.app';
const TOKEN = 'purchase-token-1234567890-abcdef';

async function makeEnv(extra = {}) {
  const ec = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
  const rsa = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const sa = { client_email: 'svc@test.iam.gserviceaccount.com', private_key: rsa.privateKey.export({ type: 'pkcs8', format: 'pem' }) };
  return {
    env: {
      GOOGLE_SA_JSON: JSON.stringify(sa), ALLOWED_PACKAGE: PKG, ALLOWED_PRODUCTS: 'pro,other', GRACE_DAYS: '7', TRIAL_OFFER_IDS: 'freetrial7d',
      ENTITLEMENT_SIGNING_KEY: Buffer.from(await crypto.subtle.exportKey('pkcs8', ec.privateKey)).toString('base64'), ...extra,
    },
    publicKey: nodeCrypto.createPublicKey({ key: Buffer.from(await crypto.subtle.exportKey('spki', ec.publicKey)), format: 'der', type: 'spki' }),
  };
}
const sub = (over = {}) => ({
  subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE', acknowledgementState: 'ACKNOWLEDGEMENT_STATE_PENDING', latestOrderId: 'GPA.1111-2222-3333-44444',
  lineItems: [{ productId: 'pro', expiryTime: new Date(NOW + 30 * 86_400_000).toISOString(), autoRenewingPlan: { autoRenewEnabled: true }, offerDetails: { basePlanId: 'monthly', offerId: 'freetrial7d' } }],
  externalAccountIdentifiers: { obfuscatedExternalAccountId: 'acct-1' }, ...over,
});
/** Fake fetch for Google: records calls. */
function fakeGoogle({ subResponse = sub(), subStatus = 200, tokenStatus = 200 } = {}) {
  const calls = [];
  const fetch = async (url, init = {}) => {
    calls.push({ url: String(url), method: init.method || 'GET' });
    if (String(url).includes('oauth2.googleapis.com')) return new Response(JSON.stringify({ access_token: 'at', expires_in: 3600 }), { status: tokenStatus });
    if (String(url).endsWith(':acknowledge')) return new Response('{}', { status: 200 });
    if (String(url).includes('subscriptionsv2')) return new Response(JSON.stringify(subResponse), { status: subStatus });
    return new Response('?', { status: 500 });
  };
  return { fetch, calls, acks: () => calls.filter((c) => c.url.endsWith(':acknowledge')).length };
}
const post = (body) => new Request('https://x.test/v1/entitlement', { method: 'POST', body: typeof body === 'string' ? body : JSON.stringify(body) });
async function verified(res, publicKey) {
  const env = JSON.parse(await res.text());
  assert.equal(env.fmt, 'SMI-ENT'); assert.equal(env.alg, 'ES256');
  const payloadBytes = Buffer.from(env.payload, 'base64url');
  const ok = nodeCrypto.verify('sha256', payloadBytes, { key: publicKey, dsaEncoding: 'der' }, Buffer.from(env.sig, 'base64url'));
  assert.ok(ok, 'envelope signature must verify');
  return JSON.parse(payloadBytes.toString());
}

test('active free trial: signed entitlement, acknowledged once, token only as hash', async () => {
  _resetForTests();
  const { env, publicKey } = await makeEnv(); const g = fakeGoogle();
  const res = await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW });
  assert.equal(res.status, 200);
  const p = await verified(res, publicKey);
  assert.equal(p.state, 'ACTIVE'); assert.equal(p.trial, true); assert.equal(p.autoRenew, true); assert.equal(p.productId, 'pro');
  assert.equal(p.expiryMs, NOW + 30 * 86_400_000); assert.equal(p.issuedMs, NOW); assert.equal(p.acct, 'acct-1');
  assert.equal(p.tokenHash, await sha256Hex(TOKEN)); assert.equal(JSON.stringify(p).includes(TOKEN), false);
  assert.equal(g.acks(), 1); assert.equal(p.acknowledged, true);
});

test('already acknowledged purchases are not acknowledged again (idempotent)', async () => {
  _resetForTests();
  const { env } = await makeEnv(); const g = fakeGoogle({ subResponse: sub({ acknowledgementState: 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED' }) });
  for (let i = 0; i < 3; i++) assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 200);
  assert.equal(g.acks(), 0);
});

test('a PENDING purchase is reported as PENDING and is NEVER acknowledged', async () => {
  _resetForTests();
  const { env, publicKey } = await makeEnv(); const g = fakeGoogle({ subResponse: sub({ subscriptionState: 'SUBSCRIPTION_STATE_PENDING' }) });
  const p = await verified(await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW }), publicKey);
  assert.equal(p.state, 'PENDING'); assert.equal(g.acks(), 0); assert.equal(p.acknowledged, false);
});

test('every Google state maps as designed; only ACTIVE / CANCELED / IN_GRACE_PERIOD are entitled', () => {
  const opts = { allowedProducts: ['pro'], nowMs: NOW, graceDays: 7, trialOfferIds: [] };
  const map = (s) => mapSubscription(sub({ subscriptionState: s }), opts).state;
  assert.equal(map('SUBSCRIPTION_STATE_ACTIVE'), 'ACTIVE');
  assert.equal(map('SUBSCRIPTION_STATE_CANCELED'), 'CANCELED');
  assert.equal(map('SUBSCRIPTION_STATE_IN_GRACE_PERIOD'), 'IN_GRACE_PERIOD');
  assert.equal(map('SUBSCRIPTION_STATE_ON_HOLD'), 'ON_HOLD');
  assert.equal(map('SUBSCRIPTION_STATE_PAUSED'), 'PAUSED');
  assert.equal(map('SUBSCRIPTION_STATE_EXPIRED'), 'EXPIRED');
  assert.equal(map('SUBSCRIPTION_STATE_PENDING'), 'PENDING');
  assert.equal(map('SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED'), 'EXPIRED');
  assert.equal(map('SUBSCRIPTION_STATE_UNSPECIFIED'), 'UNKNOWN');
  assert.equal(map('SOMETHING_NEW'), 'UNKNOWN');
});

test('grace period carries a grace end; cancelled keeps its paid period; trial label only on the first order', () => {
  const opts = { allowedProducts: ['pro'], nowMs: NOW, graceDays: 7, trialOfferIds: ['freetrial7d'] };
  const exp = NOW - 86_400_000;
  const g = mapSubscription(sub({ subscriptionState: 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD', lineItems: [{ productId: 'pro', expiryTime: new Date(exp).toISOString(), autoRenewingPlan: { autoRenewEnabled: true } }] }), opts);
  assert.equal(g.graceEndMs, exp + 7 * 86_400_000);
  const c = mapSubscription(sub({ subscriptionState: 'SUBSCRIPTION_STATE_CANCELED' }), opts);
  assert.equal(c.state, 'CANCELED'); assert.ok(c.expiryMs > NOW); assert.equal(c.graceEndMs, 0);
  assert.equal(mapSubscription(sub(), opts).trial, true);
  assert.equal(mapSubscription(sub({ latestOrderId: 'GPA.1111-2222-3333-44444..0' }), opts).trial, false, 'a renewal order is no longer the trial');
  assert.equal(mapSubscription(sub({ subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED' }), opts).trial, false);
  assert.equal(mapSubscription(sub({ lineItems: [{ productId: 'pro', offerPhase: { freeTrial: {} }, expiryTime: new Date(NOW + 1000).toISOString() }] }), { ...opts, trialOfferIds: [] }).trial, true);
});

test('hold, expired and cancelled states are returned faithfully (never upgraded)', async () => {
  for (const [state, expect] of [['SUBSCRIPTION_STATE_ON_HOLD', 'ON_HOLD'], ['SUBSCRIPTION_STATE_EXPIRED', 'EXPIRED'], ['SUBSCRIPTION_STATE_CANCELED', 'CANCELED'], ['SUBSCRIPTION_STATE_IN_GRACE_PERIOD', 'IN_GRACE_PERIOD']]) {
    _resetForTests();
    const { env, publicKey } = await makeEnv(); const g = fakeGoogle({ subResponse: sub({ subscriptionState: state }) });
    const p = await verified(await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW }), publicKey);
    assert.equal(p.state, expect);
    if (expect === 'ON_HOLD' || expect === 'EXPIRED') assert.equal(g.acks(), 0, 'no acknowledgement for a non-entitled state');
  }
});

test('a subscription for another product is refused', async () => {
  _resetForTests();
  const { env } = await makeEnv(); const g = fakeGoogle({ subResponse: sub({ lineItems: [{ productId: 'unrelated', expiryTime: new Date(NOW + 1e9).toISOString() }] }) });
  const res = await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW });
  assert.equal(res.status, 403); assert.equal((await res.json()).error, 'wrong_product');
});

test('input validation: package, token, json, method, path', async () => {
  _resetForTests();
  const { env } = await makeEnv(); const g = fakeGoogle(); const d = { fetch: g.fetch, now: () => NOW };
  assert.equal((await handleRequest(post({ packageName: 'com.evil', purchaseToken: TOKEN }), env, d)).status, 400);
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: '../../etc' }), env, d)).status, 400);
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: 'x'.repeat(5000) }), env, d)).status, 400);
  assert.equal((await handleRequest(post({ packageName: PKG }), env, d)).status, 400);
  assert.equal((await handleRequest(post('{nope'), env, d)).status, 400);
  assert.equal((await handleRequest(new Request('https://x.test/v1/entitlement'), env, d)).status, 405);
  assert.equal((await handleRequest(new Request('https://x.test/other'), env, d)).status, 404);
  assert.equal((await handleRequest(new Request('https://x.test/health'), env, d)).status, 200);
  assert.equal(g.calls.length, 0, 'no Google call for invalid input');
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), { ...env, ALLOWED_PRODUCTS: '' }, d)).status, 500);
});

test('Google errors: unknown token -> 404, outage -> 502, bad service account -> 502', async () => {
  _resetForTests();
  const { env } = await makeEnv();
  let g = fakeGoogle({ subStatus: 404 });
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 404);
  _resetForTests(); g = fakeGoogle({ subStatus: 503 });
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 502);
  _resetForTests(); g = fakeGoogle({ subStatus: 403 });
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 502);
  _resetForTests(); g = fakeGoogle({ tokenStatus: 401 });
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 502);
});

test('ACK_ON_VERIFY=false leaves acknowledgement to the app', async () => {
  _resetForTests();
  const { env } = await makeEnv({ ACK_ON_VERIFY: 'false' }); const g = fakeGoogle();
  assert.equal((await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).status, 200);
  assert.equal(g.acks(), 0);
});

test('a tampered envelope does not verify; the Google service-account JWT is well formed', async () => {
  _resetForTests();
  const { env, publicKey } = await makeEnv(); const g = fakeGoogle();
  const text = await (await handleRequest(post({ packageName: PKG, purchaseToken: TOKEN }), env, { fetch: g.fetch, now: () => NOW })).text();
  const e = JSON.parse(text); const payload = JSON.parse(Buffer.from(e.payload, 'base64url').toString()); payload.state = 'ACTIVE'; payload.expiryMs = 9e15;
  const forged = Buffer.from(canon(payload));
  assert.equal(nodeCrypto.verify('sha256', forged, { key: publicKey, dsaEncoding: 'der' }, Buffer.from(e.sig, 'base64url')), false);
  const oauth = g.calls.find((c) => c.url.includes('oauth2'));
  assert.ok(oauth); assert.equal(g.calls.filter((c) => c.url.includes('oauth2')).length, 1);
  assert.equal(canon({ b: 1, a: [2, { d: 1, c: 2 }] }), '{"a":[2,{"c":2,"d":1}],"b":1}');
  assert.equal((await signEntitlement({ v: 1 }, env)).includes('"kid"'), true);
});
