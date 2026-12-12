#!/usr/bin/env node
// Local test server for the Kotlin <-> backend contract tests (core/.../AccessInteropTests). NOT for production.
// Real worker code + SQLite (node:sqlite) + fake mailer + fake Dodo. Prints one JSON line {"port", "publicKeyPem", "adminToken", "productId"}.
// Test controls: GET /__test/mails, POST /__test/pay {paymentRef, plan} (simulates Dodo: signed webhook delivered to the worker)
import http from 'node:http';
import { webcrypto as crypto } from 'node:crypto';
import { handleRequest, Store } from '../worker.js';
import { sqliteD1, sha256Hex } from '../test/helpers.js';

const db = await sqliteD1();
db.raw.exec(`INSERT INTO plans (id, product_id, name, type, duration_days, price_minor, currency, provider, provider_product_id) VALUES
 ('lifetime','smartmanager.installments','Lifetime','lifetime',NULL,9900,'USD','dodo','pdt_life'),
 ('monthly','smartmanager.installments','Monthly','monthly',NULL,900,'USD','dodo','pdt_month')`);
const ec = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
const spki = Buffer.from(await crypto.subtle.exportKey('spki', ec.publicKey)).toString('base64');
const whsec = Buffer.from(crypto.getRandomValues(new Uint8Array(24))).toString('base64');
const adminToken = 'dev-admin-token-1234567890';
const env = {
  DB: db, APP_SECRET: 'dev-secret', RESEND_API_KEY: 're_dev', MAIL_FROM: 'Dev <dev@example.test>', DODO_API_KEY: 'dodo_dev', DODO_WEBHOOK_SECRET: 'whsec_' + whsec, DODO_ENV: 'test',
  PUBLIC_URL: 'https://act.dev', ENTITLEMENT_SIGNING_KEY: Buffer.from(await crypto.subtle.exportKey('pkcs8', ec.privateKey)).toString('base64'),
  ADMIN_TOKENS: JSON.stringify({ dev: await sha256Hex(adminToken) }),
};
const store = new Store(db), mails = [], payments = {};
const fakeFetch = async (url, init = {}) => {
  url = String(url); let m;
  if (url.includes('api.resend.com')) { const b = JSON.parse(init.body); mails.push({ to: b.to[0], code: (/(\d{6})/.exec(b.text) || [])[1] }); return new Response('{}'); }
  if (url.endsWith('/checkouts')) return new Response(JSON.stringify({ session_id: 'cks_dev', checkout_url: 'https://checkout.dodopayments.com/session/cks_dev' }));
  if ((m = /\/payments\/([^/?]+)$/.exec(url))) return payments[m[1]] ? new Response(JSON.stringify(payments[m[1]])) : new Response('{}', { status: 404 });
  return new Response('?', { status: 500 });
};
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const chunks = []; for await (const c of req) chunks.push(c); const body = Buffer.concat(chunks).toString();
  const send = (status, text, type = 'application/json') => { res.writeHead(status, { 'content-type': type }); res.end(text); };
  if (url.pathname === '/__test/mails') return send(200, JSON.stringify(mails));
  if (url.pathname === '/__test/pay') {
    const { paymentRef } = JSON.parse(body); const pid = 'pay_dev_' + Math.random().toString(36).slice(2);
    payments[pid] = { status: 'succeeded', metadata: { payment_ref: paymentRef }, total_amount: 9900, currency: 'USD' };
    const raw = JSON.stringify({ type: 'payment.succeeded', data: { payment_id: pid, metadata: { payment_ref: paymentRef } } });
    const id = 'evt_' + pid, ts = Math.floor(Date.now() / 1000);
    const key = await crypto.subtle.importKey('raw', Buffer.from(whsec, 'base64'), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
    const sig = Buffer.from(await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(`${id}.${ts}.${raw}`))).toString('base64');
    const r = await handleRequest(new Request('http://localhost/v1/webhooks/dodo', { method: 'POST', body: raw, headers: { 'webhook-id': id, 'webhook-timestamp': String(ts), 'webhook-signature': 'v1,' + sig } }), env, { fetch: fakeFetch, store });
    return send(r.status, await r.text());
  }
  const headers = {}; for (const [k, v] of Object.entries(req.headers)) headers[k] = String(v);
  const r = await handleRequest(new Request('http://localhost' + req.url, { method: req.method, headers, body: ['GET', 'HEAD'].includes(req.method) ? undefined : body }), env, { fetch: fakeFetch, store });
  send(r.status, await r.text(), r.headers.get('content-type') || 'application/json');
});
server.listen(0, '127.0.0.1', () => console.log(JSON.stringify({ port: server.address().port, publicKeyPem: `-----BEGIN PUBLIC KEY-----\n${spki.match(/.{1,64}/g).join('\n')}\n-----END PUBLIC KEY-----\n`, adminToken, productId: 'smartmanager.installments' })));
