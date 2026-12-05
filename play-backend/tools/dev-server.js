#!/usr/bin/env node
// Local test server for the Kotlin <-> backend contract tests (core/.../AccountInteropTests). NOT for production.
// Runs the real worker code with an in-memory store, a fake Google (subscriptions, JWKS, ID tokens) and a fake mailer.
//   node tools/dev-server.js        -> prints one JSON line {"port":..., "publicKeyPem":..., "package":..., "product":...}
// Test control endpoints: GET /__test/mails, POST /__test/subscription {token,state}, GET /__test/id-token?sub=&email=
import http from 'node:http';
import nodeCrypto, { webcrypto as crypto } from 'node:crypto';
import { handleRequest, MemoryStore } from '../worker.js';

const PKG = 'com.test.app', PRODUCT = 'pro', WEB_CLIENT = 'web-client-test.apps.googleusercontent.com';
const ec = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
const sa = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
const gkey = nodeCrypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
const jwk = { ...gkey.publicKey.export({ format: 'jwk' }), kid: 'dev-key', alg: 'RS256', use: 'sig' };
const spki = Buffer.from(await crypto.subtle.exportKey('spki', ec.publicKey)).toString('base64');
const env = {
  GOOGLE_SA_JSON: JSON.stringify({ client_email: 'svc@dev.iam.gserviceaccount.com', private_key: sa.privateKey.export({ type: 'pkcs8', format: 'pem' }) }),
  ALLOWED_PACKAGE: PKG, ALLOWED_PRODUCTS: PRODUCT, GOOGLE_WEB_CLIENT_ID: WEB_CLIENT, RESEND_API_KEY: 're_dev', MAIL_FROM: 'Dev <dev@example.test>', PBKDF2_ITERATIONS: '1000', MAX_DEVICES: '3',
  ENTITLEMENT_SIGNING_KEY: Buffer.from(await crypto.subtle.exportKey('pkcs8', ec.privateKey)).toString('base64'),
};
const store = new MemoryStore(), mails = [], subs = {};
const fakeFetch = async (url, init = {}) => {
  url = String(url);
  if (url.includes('oauth2.googleapis.com')) return new Response(JSON.stringify({ access_token: 'at', expires_in: 3600 }));
  if (url.includes('googleapis.com/oauth2/v3/certs')) return new Response(JSON.stringify({ keys: [jwk] }));
  if (url.includes('api.resend.com')) { const b = JSON.parse(init.body); mails.push({ to: b.to[0], subject: b.subject, code: (/(\d{6})/.exec(b.text) || [])[1] }); return new Response('{}'); }
  if (url.endsWith(':acknowledge')) return new Response('{}');
  const m = /subscriptionsv2\/tokens\/([^/?]+)$/.exec(url);
  if (m) { const s = subs[decodeURIComponent(m[1])]; return s ? new Response(JSON.stringify(s)) : new Response('{}', { status: 404 }); }
  return new Response('?', { status: 500 });
};
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const chunks = []; for await (const c of req) chunks.push(c); const body = Buffer.concat(chunks).toString();
  const send = (status, text, type = 'application/json') => { res.writeHead(status, { 'content-type': type }); res.end(text); };
  if (url.pathname === '/__test/mails') return send(200, JSON.stringify(mails));
  if (url.pathname === '/__test/subscription') {
    const { token, state } = JSON.parse(body);
    subs[token] = { subscriptionState: 'SUBSCRIPTION_STATE_' + state, acknowledgementState: 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED', latestOrderId: 'GPA.1', lineItems: [{ productId: PRODUCT, expiryTime: new Date(Date.now() + 30 * 86_400_000).toISOString(), autoRenewingPlan: { autoRenewEnabled: true } }] };
    return send(200, '{}');
  }
  if (url.pathname === '/__test/id-token') {
    const enc = (o) => Buffer.from(JSON.stringify(o)).toString('base64url'); const now = Math.floor(Date.now() / 1000);
    const head = enc({ alg: 'RS256', kid: 'dev-key', typ: 'JWT' });
    const claims = enc({ iss: 'https://accounts.google.com', aud: WEB_CLIENT, sub: url.searchParams.get('sub') || '42', email: url.searchParams.get('email') || 'g@example.com', email_verified: true, iat: now, exp: now + 3600, nonce: url.searchParams.get('nonce') || undefined });
    return send(200, `${head}.${claims}.${nodeCrypto.sign('sha256', Buffer.from(head + '.' + claims), gkey.privateKey).toString('base64url')}`, 'text/plain');
  }
  const headers = {}; for (const [k, v] of Object.entries(req.headers)) headers[k] = String(v);
  const r = await handleRequest(new Request('http://localhost' + req.url, { method: req.method, headers, body: ['GET', 'HEAD'].includes(req.method) ? undefined : body }), env, { fetch: fakeFetch, store });
  send(r.status, await r.text(), r.headers.get('content-type') || 'application/json');
});
server.listen(0, '127.0.0.1', () => console.log(JSON.stringify({ port: server.address().port, publicKeyPem: `-----BEGIN PUBLIC KEY-----\n${spki.match(/.{1,64}/g).join('\n')}\n-----END PUBLIC KEY-----\n`, package: PKG, product: PRODUCT })));
