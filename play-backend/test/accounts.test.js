import test from 'node:test';
import assert from 'node:assert/strict';
import nodeCrypto, { webcrypto as crypto } from 'node:crypto';
import fs from 'node:fs';
import { handleRequest, MemoryStore, D1Store, _resetForTests, verifyGoogleIdToken, passwordProblem, constantTimeEqual } from '../worker.js';

const NOW0 = Date.parse('2026-12-01T12:00:00Z');
const PKG = 'com.test.app';
const DEV = 'device-aaaa-1111';
const WEB_CLIENT = 'web-client-123.apps.googleusercontent.com';
const TOKEN = 'purchase-token-1234567890-abcdef';
const TOKEN2 = 'purchase-token-OTHER-9876543210-zyx';

async function d1Store() {
  let sqlite; try { sqlite = await import('node:sqlite'); } catch (e) { return null; }
  const db = new sqlite.DatabaseSync(':memory:'); db.exec(fs.readFileSync(new URL('../schema.sql', import.meta.url), 'utf8'));
  const stmt = (sql, args) => ({
    first: async () => db.prepare(sql).get(...args) ?? null,
    all: async () => ({ results: db.prepare(sql).all(...args) }),
    run: async () => { db.prepare(sql).run(...args); return { success: true }; },
    _run: () => db.prepare(sql).run(...args),
  });
  return new D1Store({ prepare: (sql) => ({ bind: (...args) => stmt(sql, args) }), batch: async (list) => { for (const s of list) s._run(); } });
}
const stores = [['memory', async () => new MemoryStore()], ['d1(sqlite)', d1Store]];

async function world(makeStore, { subs = {}, extraEnv = {} } = {}) {
  _resetForTests();
  const store = await makeStore();
  if (!store) return null;
  const ec = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
  const sa = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const googleKey = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const jwk = { ...googleKey.publicKey.export({ format: 'jwk' }), kid: 'g-key-1', alg: 'RS256', use: 'sig' };
  const w = {
    store, now: NOW0, mails: [], subs, googleKey, jwk,
    env: {
      GOOGLE_SA_JSON: JSON.stringify({ client_email: 'svc@x.iam.gserviceaccount.com', private_key: sa.privateKey.export({ type: 'pkcs8', format: 'pem' }) }),
      ALLOWED_PACKAGE: PKG, ALLOWED_PRODUCTS: 'pro', ENTITLEMENT_SIGNING_KEY: Buffer.from(await crypto.subtle.exportKey('pkcs8', ec.privateKey)).toString('base64'),
      GOOGLE_WEB_CLIENT_ID: WEB_CLIENT, RESEND_API_KEY: 're_test', MAIL_FROM: 'SmartManager <no-reply@test.example>', PBKDF2_ITERATIONS: '1000', MAX_DEVICES: '3', ...extraEnv,
    },
    publicKey: nodeCrypto.createPublicKey({ key: Buffer.from(await crypto.subtle.exportKey('spki', ec.publicKey)), format: 'der', type: 'spki' }),
  };
  w.fetch = async (url, init = {}) => {
    url = String(url);
    if (url.includes('oauth2.googleapis.com')) return new Response(JSON.stringify({ access_token: 'at', expires_in: 3600 }));
    if (url.includes('googleapis.com/oauth2/v3/certs')) return new Response(JSON.stringify({ keys: [w.jwk] }));
    if (url.includes('api.resend.com')) { const b = JSON.parse(init.body); w.mails.push({ to: b.to[0], subject: b.subject, text: b.text, code: (/(\d{6})/.exec(b.text) || [])[1] }); return new Response('{}'); }
    if (url.endsWith(':acknowledge')) return new Response('{}');
    const m = /subscriptionsv2\/tokens\/([^/?]+)$/.exec(url);
    if (m) { const s = w.subs[decodeURIComponent(m[1])]; return s ? new Response(JSON.stringify(s)) : new Response('{}', { status: 404 }); }
    return new Response('?', { status: 500 });
  };
  w.call = async (method, path, body, token) => {
    const headers = token ? { authorization: 'Bearer ' + token } : {};
    const res = await handleRequest(new Request('https://x.test' + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) }), w.env, { fetch: w.fetch, now: () => w.now, store: w.store });
    const text = await res.text(); let json = null; try { json = JSON.parse(text); } catch (e) { /* html */ }
    return { status: res.status, json, text };
  };
  w.lastCode = (to) => [...w.mails].reverse().find((m) => m.to === to && m.code)?.code;
  w.signup = async (email = 'ali@example.com', pw = 'correct horse battery', dev = DEV) => {
    assert.equal((await w.call('POST', '/v1/auth/register', { email, password: pw, deviceId: dev })).status, 200);
    const r = await w.call('POST', '/v1/auth/verify-email', { email, code: w.lastCode(email), deviceId: dev });
    assert.equal(r.status, 200); return r.json;
  };
  return w;
}
const activeSub = (over = {}) => ({
  subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE', acknowledgementState: 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED', latestOrderId: 'GPA.1111-2222-3333-44444',
  lineItems: [{ productId: 'pro', expiryTime: new Date(NOW0 + 30 * 86_400_000).toISOString(), autoRenewingPlan: { autoRenewEnabled: true } }], ...over,
});
function idToken(w, claims = {}, { key = w.googleKey.privateKey, kid = 'g-key-1' } = {}) {
  const enc = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
  const head = enc({ alg: 'RS256', kid, typ: 'JWT' });
  const body = enc({ iss: 'https://accounts.google.com', aud: WEB_CLIENT, sub: '1100223344', email: 'Sara@Gmail.com', email_verified: true, iat: Math.floor(NOW0 / 1000), exp: Math.floor(NOW0 / 1000) + 3600, ...claims });
  const sig = nodeCrypto.sign('sha256', Buffer.from(head + '.' + body), key).toString('base64url');
  return `${head}.${body}.${sig}`;
}

for (const [storeName, makeStore] of stores) {
  const T = (name, fn) => test(`[${storeName}] ${name}`, async (t) => { const w = await world(makeStore); if (!w) return t.skip('node:sqlite not available'); await fn(w); });

  T('register -> e-mail code -> verified session -> account info -> sign out', async (w) => {
    const s = await w.signup();
    assert.match(s.sessionToken, /^sm_/); assert.equal(s.account.email, 'ali@example.com'); assert.equal(s.account.emailVerified, true);
    assert.equal(w.mails.length, 1); assert.match(w.mails[0].code, /^\d{6}$/);
    const me = await w.call('GET', '/v1/account', undefined, s.sessionToken);
    assert.equal(me.status, 200); assert.equal(me.json.account.id, s.account.id); assert.equal(me.json.devices, 1);
    assert.equal(JSON.stringify(me.json).includes('pw_hash'), false);
    assert.equal((await w.call('POST', '/v1/auth/logout', {}, s.sessionToken)).status, 200);
    assert.equal((await w.call('GET', '/v1/account', undefined, s.sessionToken)).status, 401);
  });

  T('registering an existing address gives the same answer (no account enumeration) and the owner is warned', async (w) => {
    await w.signup();
    const again = await w.call('POST', '/v1/auth/register', { email: 'ALI@example.com', password: 'another long password', deviceId: DEV });
    const fresh = await w.call('POST', '/v1/auth/register', { email: 'new@example.com', password: 'another long password', deviceId: DEV });
    assert.deepEqual(again.json, fresh.json); assert.equal(again.status, 200);
    assert.match(w.mails.at(-2).text, /already have one/);
    // the old password still works: an attacker cannot take over a verified account by registering again
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: 'device-bbbb-2222' })).status, 200);
  });

  T('input validation: e-mail, password, device id, mail not configured', async (w) => {
    const bad = (b) => w.call('POST', '/v1/auth/register', { deviceId: DEV, ...b });
    assert.equal((await bad({ email: 'nope', password: 'correct horse battery' })).json.error, 'bad_email');
    assert.equal((await bad({ email: 'a@b.co', password: 'short' })).json.error, 'password_too_short');
    assert.equal((await bad({ email: 'a@b.co', password: 'aaaaaaaaaaaa' })).json.error, 'password_too_weak');
    assert.equal((await w.call('POST', '/v1/auth/register', { email: 'a@b.co', password: 'correct horse battery', deviceId: 'x' })).json.error, 'bad_device');
    assert.equal((await w.call('POST', '/v1/auth/login', {})).status, 400);
    assert.equal(passwordProblem('x'.repeat(200)), 'password_too_long'); assert.equal(constantTimeEqual('abc', 'abc'), true); assert.equal(constantTimeEqual('abc', 'abd'), false);
    delete w.env.RESEND_API_KEY;
    assert.equal((await bad({ email: 'a@b.co', password: 'correct horse battery' })).status, 503);
  });

  T('wrong code, expired code and too many attempts are refused; the code works once', async (w) => {
    await w.call('POST', '/v1/auth/register', { email: 'z@z.co', password: 'correct horse battery', deviceId: DEV });
    const code = w.lastCode('z@z.co'); const wrong = code === '000000' ? '111111' : '000000';
    for (let i = 0; i < 5; i++) assert.equal((await w.call('POST', '/v1/auth/verify-email', { email: 'z@z.co', code: wrong, deviceId: DEV })).status, 400);
    assert.equal((await w.call('POST', '/v1/auth/verify-email', { email: 'z@z.co', code, deviceId: DEV })).status, 400, 'locked after 5 wrong attempts');
    w.now += 61_000; await w.call('POST', '/v1/auth/register', { email: 'z@z.co', password: 'correct horse battery', deviceId: DEV }); // new code
    const code2 = w.lastCode('z@z.co'); w.now += 11 * 60_000;
    assert.equal((await w.call('POST', '/v1/auth/verify-email', { email: 'z@z.co', code: code2, deviceId: DEV })).status, 400, 'expired');
    w.now += 61_000; await w.call('POST', '/v1/auth/register', { email: 'z@z.co', password: 'correct horse battery', deviceId: DEV });
    const code3 = w.lastCode('z@z.co');
    assert.equal((await w.call('POST', '/v1/auth/verify-email', { email: 'z@z.co', code: code3, deviceId: DEV })).status, 200);
    assert.equal((await w.call('POST', '/v1/auth/verify-email', { email: 'z@z.co', code: code3, deviceId: DEV })).status, 400, 'a code works only once');
  });

  T('login: generic errors, unverified account, lockout after 5 failures and unlock after 15 minutes', async (w) => {
    await w.call('POST', '/v1/auth/register', { email: 'u@u.co', password: 'correct horse battery', deviceId: DEV });
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'u@u.co', password: 'correct horse battery', deviceId: DEV })).json.error, 'email_not_verified');
    await w.signup('ali@example.com');
    const unknown = await w.call('POST', '/v1/auth/login', { email: 'ghost@example.com', password: 'whatever long', deviceId: DEV });
    const wrong = await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'wrong password!!', deviceId: DEV });
    assert.deepEqual([unknown.status, unknown.json], [wrong.status, wrong.json]); assert.equal(wrong.json.error, 'invalid_credentials');
    for (let i = 0; i < 4; i++) await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'wrong password!!', deviceId: DEV });
    const locked = await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: DEV });
    assert.equal(locked.status, 429); assert.ok(locked.json.retryAfterSeconds > 0);
    w.now += 16 * 60_000;
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: DEV })).status, 200);
  });

  T('mail bombing is throttled: one e-mail per minute and kind', async (w) => {
    await w.signup();
    const before = w.mails.length;
    for (let i = 0; i < 5; i++) await w.call('POST', '/v1/auth/forgot', { email: 'ali@example.com' });
    assert.equal(w.mails.length - before, 1);
    w.now += 61_000; await w.call('POST', '/v1/auth/forgot', { email: 'ali@example.com' });
    assert.equal(w.mails.length - before, 2);
  });

  T('pre-registration attack: a password set on an UNVERIFIED address is dropped when the real owner signs in with Google', async (w) => {
    await w.call('POST', '/v1/auth/register', { email: 'sara@gmail.com', password: 'attacker knows this', deviceId: 'device-evil-0001' }); // never verified
    const g = await w.call('POST', '/v1/auth/google', { idToken: idToken(w), deviceId: DEV });
    assert.equal(g.status, 200); assert.equal(g.json.account.hasPassword, false);
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'sara@gmail.com', password: 'attacker knows this', deviceId: 'device-evil-0001' })).status, 401);
  });

  T('forgot / reset password: works once, signs every device out, never reveals unknown addresses', async (w) => {
    const s = await w.signup();
    const unknown = await w.call('POST', '/v1/auth/forgot', { email: 'ghost@example.com' });
    const known = await w.call('POST', '/v1/auth/forgot', { email: 'ali@example.com' });
    assert.deepEqual(unknown.json, known.json); assert.equal(w.mails.filter((m) => /reset/.test(m.subject)).length, 1);
    const code = w.lastCode('ali@example.com');
    assert.equal((await w.call('POST', '/v1/auth/reset', { email: 'ali@example.com', code: '999999'.replace(code, '111111'), newPassword: 'a brand new password' })).status, 400);
    assert.equal((await w.call('POST', '/v1/auth/reset', { email: 'ali@example.com', code, newPassword: 'short' })).status, 400);
    assert.equal((await w.call('POST', '/v1/auth/reset', { email: 'ali@example.com', code, newPassword: 'a brand new password' })).status, 200);
    assert.equal((await w.call('POST', '/v1/auth/reset', { email: 'ali@example.com', code, newPassword: 'yet another password' })).status, 400, 'code is single use');
    assert.equal((await w.call('GET', '/v1/account', undefined, s.sessionToken)).status, 401, 'old sessions are revoked');
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: DEV })).status, 401);
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'a brand new password', deviceId: DEV })).status, 200);
  });

  T('device policy: at most MAX_DEVICES sign-ins, the oldest is signed out; same device replaces itself', async (w) => {
    const first = await w.signup('ali@example.com', 'correct horse battery', 'device-0000-0001');
    const tokens = [first.sessionToken];
    for (let i = 2; i <= 4; i++) { w.now += 1000; tokens.push((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: 'device-0000-000' + i })).json.sessionToken); }
    assert.equal((await w.call('GET', '/v1/account', undefined, tokens[0])).status, 401, 'device 1 was signed out');
    for (const t of tokens.slice(1)) assert.equal((await w.call('GET', '/v1/account', undefined, t)).status, 200);
    w.now += 1000; const again = (await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: 'device-0000-0004' })).json.sessionToken;
    assert.equal((await w.call('GET', '/v1/account', undefined, tokens[3])).status, 401); assert.equal((await w.call('GET', '/v1/account', undefined, again)).status, 200);
    assert.equal((await w.call('GET', '/v1/account', undefined, again)).json.devices, 3);
  });

  T('sessions expire after SESSION_DAYS and need a valid bearer token', async (w) => {
    const s = await w.signup();
    assert.equal((await w.call('GET', '/v1/account')).status, 401);
    assert.equal((await w.call('GET', '/v1/account', undefined, 'sm_' + 'A'.repeat(43))).status, 401);
    w.now += 91 * 86_400_000;
    assert.equal((await w.call('GET', '/v1/account', undefined, s.sessionToken)).status, 401);
  });

  T('Google sign-in: creates the account, is stable, attaches to an existing e-mail account', async (w) => {
    const a = await w.call('POST', '/v1/auth/google', { idToken: idToken(w), deviceId: DEV });
    assert.equal(a.status, 200); assert.equal(a.json.account.email, 'sara@gmail.com'); assert.equal(a.json.account.google, true); assert.equal(a.json.account.hasPassword, false);
    const b = await w.call('POST', '/v1/auth/google', { idToken: idToken(w), deviceId: 'device-bbbb-2222' });
    assert.equal(b.json.account.id, a.json.account.id, 'same Google user = same account');
    await w.signup('lina@example.com');
    const link = await w.call('POST', '/v1/auth/google', { idToken: idToken(w, { sub: '777', email: 'lina@example.com' }), deviceId: 'device-cccc-3333' });
    assert.equal(link.json.account.hasPassword, true); assert.equal(link.json.account.google, true);
    assert.equal((await w.store.accountByEmail('lina@example.com')).google_sub, '777');
  });

  T('Google sign-in rejects forged, expired, wrong-audience, unverified and wrong-nonce tokens', async (w) => {
    const other = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
    const bad = async (tok, extra = {}) => (await w.call('POST', '/v1/auth/google', { idToken: tok, deviceId: DEV, ...extra })).status;
    assert.equal(await bad(idToken(w, {}, { key: other.privateKey })), 401, 'signed with another key');
    assert.equal(await bad(idToken(w, { aud: 'someone-else' })), 401);
    assert.equal(await bad(idToken(w, { iss: 'https://evil.example' })), 401);
    assert.equal(await bad(idToken(w, { exp: Math.floor(NOW0 / 1000) - 10 })), 401);
    assert.equal(await bad(idToken(w, { email_verified: false })), 401);
    assert.equal(await bad(idToken(w, {}, { kid: 'unknown-kid' })), 401);
    assert.equal(await bad(idToken(w, { nonce: 'n1' }), { nonce: 'n2' }), 401);
    assert.equal(await bad('not.a.jwt'), 401); assert.equal(await bad(undefined), 401);
    assert.equal(await bad(idToken(w, { nonce: 'n1' }), { nonce: 'n1' }), 200);
    assert.equal(await bad(idToken(w).replace(/^[^.]+/, Buffer.from(JSON.stringify({ alg: 'none', kid: 'g-key-1' })).toString('base64url'))), 401, 'alg none');
    assert.equal(w.store instanceof Object, true); void verifyGoogleIdToken;
  });

  T('linking a subscription: only subscriptions of this product, one account per subscription, and PENDING is refused', async (w) => {
    w.subs[TOKEN] = activeSub(); w.subs[TOKEN2] = activeSub({ subscriptionState: 'SUBSCRIPTION_STATE_PENDING' });
    w.subs['purchase-token-WRONGPROD-123456'] = activeSub({ lineItems: [{ productId: 'unrelated', expiryTime: new Date(NOW0 + 1e9).toISOString() }] });
    const ali = await w.signup('ali@example.com'); const bob = await w.signup('bob@example.com', 'correct horse battery', 'device-bob-0001');
    assert.deepEqual((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, ali.sessionToken)).json, { linked: true, state: 'ACTIVE' });
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, ali.sessionToken)).status, 200, 'idempotent');
    const stolen = await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, bob.sessionToken);
    assert.equal(stolen.status, 409); assert.equal(stolen.json.error, 'purchase_linked_to_another_account');
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN2 }, bob.sessionToken)).status, 409);
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: 'purchase-token-WRONGPROD-123456' }, bob.sessionToken)).status, 403);
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: 'nope' }, bob.sessionToken)).status, 400);
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN })).status, 401);
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: 'purchase-token-UNKNOWN-1234567' }, bob.sessionToken)).status, 404);
  });

  T('account entitlement is signed by the backend, carries the account id and follows Google live (refund/expiry)', async (w) => {
    const verify = (res) => { const e = JSON.parse(res.text); const bytes = Buffer.from(e.payload, 'base64url'); assert.ok(nodeCrypto.verify('sha256', bytes, { key: w.publicKey, dsaEncoding: 'der' }, Buffer.from(e.sig, 'base64url'))); return JSON.parse(bytes); };
    const ali = await w.signup();
    assert.equal((await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken)).status, 404, 'nothing linked yet');
    w.subs[TOKEN] = activeSub(); await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, ali.sessionToken);
    const p = verify(await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken));
    assert.equal(p.state, 'ACTIVE'); assert.equal(p.acct, ali.account.id); assert.equal(p.pkg, PKG); assert.equal(p.productId, 'pro'); assert.equal(JSON.stringify(p).includes(TOKEN), false);
    // new phone, same SmartManager account (even another Google account on the phone): the same subscription is found
    const phone2 = (await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: 'device-new-phone' })).json;
    assert.equal(verify(await w.call('POST', '/v1/account/entitlement', {}, phone2.sessionToken)).state, 'ACTIVE');
    // refunded / expired at Google: the backend reports it, the app locks
    w.subs[TOKEN] = activeSub({ subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED' });
    assert.equal(verify(await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken)).state, 'EXPIRED');
    w.subs[TOKEN] = activeSub({ subscriptionState: 'SUBSCRIPTION_STATE_ON_HOLD' });
    assert.equal(verify(await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken)).state, 'ON_HOLD');
    delete w.subs[TOKEN];
    assert.equal((await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken)).status, 404);
  });

  T('best subscription wins when an account has several linked purchases', async (w) => {
    const ali = await w.signup();
    w.subs[TOKEN] = activeSub({ subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED' }); w.subs[TOKEN2] = activeSub();
    await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, ali.sessionToken); w.subs[TOKEN] = activeSub();
    await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN2 }, ali.sessionToken);
    w.subs[TOKEN] = activeSub({ subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED' });
    const e = JSON.parse((await w.call('POST', '/v1/account/entitlement', {}, ali.sessionToken)).text); const p = JSON.parse(Buffer.from(e.payload, 'base64url'));
    assert.equal(p.state, 'ACTIVE');
  });

  T('deleting the account removes everything and frees the subscription; the web deletion page exists', async (w) => {
    w.subs[TOKEN] = activeSub();
    const ali = await w.signup(); await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, ali.sessionToken);
    assert.equal((await w.call('DELETE', '/v1/account', undefined, ali.sessionToken)).status, 200);
    assert.equal((await w.call('GET', '/v1/account', undefined, ali.sessionToken)).status, 401);
    assert.equal(await w.store.accountByEmail('ali@example.com'), null); assert.equal(await w.store.purchaseByHash(await (async () => { const { sha256Hex } = await import('../worker.js'); return sha256Hex(TOKEN); })()), null);
    assert.equal((await w.call('POST', '/v1/auth/login', { email: 'ali@example.com', password: 'correct horse battery', deviceId: DEV })).status, 401);
    const bob = await w.signup('bob@example.com', 'correct horse battery', 'device-bob-0001');
    assert.equal((await w.call('POST', '/v1/account/link-purchase', { purchaseToken: TOKEN }, bob.sessionToken)).status, 200, 'the subscription can be linked to a new account');
    const page = await w.call('GET', '/account-deletion'); assert.equal(page.status, 200); assert.match(page.text, /Delete your SmartManager account/);
  });

  T('accounts are optional: without a database the routes answer 503 and /v1/entitlement still works', async (w) => {
    const res = await handleRequest(new Request('https://x.test/v1/auth/login', { method: 'POST', body: '{}' }), w.env, { fetch: w.fetch, now: () => w.now, store: null });
    assert.equal(res.status, 503); assert.equal((await res.json()).error, 'accounts_not_configured');
    w.subs[TOKEN] = activeSub();
    const ok = await handleRequest(new Request('https://x.test/v1/entitlement', { method: 'POST', body: JSON.stringify({ packageName: PKG, purchaseToken: TOKEN }) }), w.env, { fetch: w.fetch, now: () => w.now, store: null });
    assert.equal(ok.status, 200);
  });
}
