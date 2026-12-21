import { webcrypto as crypto } from 'node:crypto';
import fs from 'node:fs';
import { handleRequest, Store, _resetForTests, b64Decode } from '../worker.js';

/** D1-compatible adapter over node:sqlite so the real SQL (constraints, batches) is exercised in tests. */
export async function sqliteD1() {
  const sqlite = process.getBuiltinModule ? process.getBuiltinModule('node:sqlite') : await import('node:sqlite'); // getBuiltinModule: bundlers (vitest) cannot resolve the experimental node:sqlite import
  const db = new sqlite.DatabaseSync(':memory:');
  db.exec('PRAGMA foreign_keys = ON');
  db.exec(fs.readFileSync(new URL('../schema.sql', import.meta.url), 'utf8'));
  const stmt = (sql, args) => ({
    first: async () => db.prepare(sql).get(...args) ?? null,
    all: async () => ({ results: db.prepare(sql).all(...args) }),
    run: async () => { db.prepare(sql).run(...args); return { success: true }; },
    _run: () => db.prepare(sql).run(...args),
  });
  return {
    raw: db,
    prepare: (sql) => ({ bind: (...args) => stmt(sql, args) }),
    batch: async (list) => { db.exec('BEGIN'); try { for (const s of list) s._run(); db.exec('COMMIT'); } catch (e) { db.exec('ROLLBACK'); throw e; } },
  };
}

export const NOW0 = Date.parse('2026-12-01T12:00:00Z');
export const DAY = 86_400_000;
export const sha256Hex = async (t) => Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(t))), (b) => b.toString(16).padStart(2, '0')).join('');

export async function world(extraEnv = {}) {
  _resetForTests();
  const db = await sqliteD1();
  const ec = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
  const spki = new Uint8Array(await crypto.subtle.exportKey('spki', ec.publicKey));
  const whsec = Buffer.from(crypto.getRandomValues(new Uint8Array(24))).toString('base64');
  const adminToken = 'admin-token-for-tests-123456';
  const w = {
    db, now: NOW0, mails: [], adminMails: [], calls: [], discounts: [], checkouts: [], dodo: { payments: {}, subs: {} }, publicKey: await crypto.subtle.importKey('spki', spki, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['verify']),
    whsec, adminToken,
    env: {
      DB: db, APP_SECRET: 'test-secret', RESEND_API_KEY: 're_test', MAIL_FROM: 'SM <no-reply@test.example>', DODO_API_KEY: 'dodo_test', DODO_WEBHOOK_SECRET: 'whsec_' + whsec, DODO_ENV: 'test',
      PUBLIC_URL: 'https://act.test', ENTITLEMENT_SIGNING_KEY: Buffer.from(await crypto.subtle.exportKey('pkcs8', ec.privateKey)).toString('base64'),
      ADMIN_TOKENS: JSON.stringify({ alice: await sha256Hex(adminToken) }), ...extraEnv,
    },
  };
  w.store = new Store(db);
  w.fetch = async (url, init = {}) => {
    url = String(url);
    w.calls.push({ url, init });
    if (url.includes('api.resend.com')) { const b = JSON.parse(init.body); if (String(b.subject).startsWith('SmartManager alert:')) { w.adminMails.push({ to: b.to, subject: b.subject, text: b.text }); return new Response('{}'); } w.mails.push({ to: b.to[0], code: (/(\d{6})/.exec(b.text) || [])[1] }); return new Response('{}'); }
    if (url.endsWith('/discounts')) { const b = JSON.parse(init.body); const code = 'DISCOUNT' + (w.discounts.length + 1) + 'ABCDEF'; w.discounts.push({ ...b, code }); return new Response(JSON.stringify({ code, discount_id: 'dsc_' + w.discounts.length })); }
    if (url.endsWith('/checkouts')) { w.checkouts.push(JSON.parse(init.body)); return new Response(JSON.stringify({ session_id: 'cks_' + w.checkouts.length, checkout_url: 'https://checkout.dodopayments.com/session/cks_' + w.checkouts.length })); }
    let m;
    if ((m = /\/payments\/([^/?]+)$/.exec(url))) { const p = w.dodo.payments[decodeURIComponent(m[1])]; return p ? new Response(JSON.stringify(p)) : new Response('{}', { status: 404 }); }
    if ((m = /\/subscriptions\/([^/?]+)$/.exec(url))) { const s = w.dodo.subs[decodeURIComponent(m[1])]; return s ? new Response(JSON.stringify(s)) : new Response('{}', { status: 404 }); }
    return new Response('?', { status: 500 });
  };
  w.req = (method, path, { body, token, admin, headers = {}, raw } = {}) => handleRequest(new Request('https://act.test' + path, {
    method, headers: { 'content-type': 'application/json', ...(token ? { authorization: 'Bearer ' + token } : {}), ...(admin ? { authorization: 'Bearer ' + (admin === true ? adminToken : admin) } : {}), ...headers },
    body: raw ?? (body ? JSON.stringify(body) : undefined),
  }), w.env, { now: w.now, fetch: w.fetch, store: w.store });
  w.json = async (res) => res.json();
  w.verifyEnvelope = async (text) => {
    const env = JSON.parse(text);
    const der = b64Decode(env.sig);
    const rd = (o) => { const len = der[o + 1]; return [der.slice(o + 2, o + 2 + len), o + 2 + len]; };
    const [r, o2] = rd(2), [s] = rd(o2);
    const fix = (x) => { while (x.length > 32 && x[0] === 0) x = x.slice(1); const out = new Uint8Array(32); out.set(x, 32 - x.length); return out; };
    const sig = new Uint8Array(64); sig.set(fix(r), 0); sig.set(fix(s), 32);
    const ok = await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, w.publicKey, sig, b64Decode(env.payload));
    return { ok, fmt: env.fmt, payload: JSON.parse(Buffer.from(b64Decode(env.payload)).toString()) };
  };
  w.signWebhook = async (event, { ts = Math.floor(w.now / 1000), id = 'evt_' + Math.random().toString(36).slice(2), secret = whsec } = {}) => {
    const raw = JSON.stringify(event);
    const key = await crypto.subtle.importKey('raw', Buffer.from(secret, 'base64'), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
    const sig = Buffer.from(await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(`${id}.${ts}.${raw}`))).toString('base64');
    return { raw, headers: { 'webhook-id': id, 'webhook-timestamp': String(ts), 'webhook-signature': 'v1,' + sig } };
  };
  w.seedPlans = async () => {
    db.raw.exec(`INSERT INTO plans (id, product_id, name, type, duration_days, price_minor, currency, provider, provider_product_id) VALUES
      ('lifetime', 'smartmanager.installments', 'Lifetime', 'lifetime', NULL, 9900, 'USD', 'dodo', 'pdt_life'),
      ('monthly', 'smartmanager.installments', 'Monthly', 'monthly', NULL, 900, 'USD', 'dodo', 'pdt_month'),
      ('annual', 'smartmanager.installments', 'Annual', 'annual', NULL, 7900, 'USD', 'dodo', 'pdt_year'),
      ('d90', 'smartmanager.installments', '90 days', 'fixed', 90, 2900, 'USD', 'dodo', 'pdt_90')`);
  };
  /** register an installation, sign in by OTP, return handles */
  w.signup = async (email, installationId = 'inst-' + Math.random().toString(36).slice(2, 10), deviceKey = 'devkey-' + installationId) => {
    await w.req('POST', '/v1/installations/register', { body: { installationId, deviceKey, appVersion: '1.0', platform: 'android' } });
    await w.req('POST', '/v1/auth/otp/request', { body: { email } });
    const code = w.mails.at(-1).code;
    w.now += 61_000;
    const res = await w.json(await w.req('POST', '/v1/auth/otp/verify', { body: { email, code, installationId, deviceKey } }));
    return { token: res.sessionToken, account: res.account, installationId, deviceKey, res };
  };
  return w;
}
