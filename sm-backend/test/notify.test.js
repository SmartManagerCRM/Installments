import test from 'node:test';
import assert from 'node:assert/strict';
import { world } from './helpers.js';

const TO = 'owner@example.com, support@example.org';
const P = 'smartmanager.installments';
const post = (w, ev) => w.req('POST', '/v1/webhooks/dodo', { raw: ev.raw, headers: ev.headers });

async function pay(w, s, amount = 9900) {
  const co = await w.json(await w.req('POST', '/v1/checkout', { token: s.token, body: { planId: 'lifetime' } }));
  const id = 'pay_n_' + Math.random().toString(36).slice(2, 8);
  w.dodo.payments[id] = { status: 'succeeded', metadata: { payment_ref: co.paymentRef }, subscription_id: null, total_amount: amount, currency: 'USD' };
  const ev = await w.signWebhook({ type: 'payment.succeeded', data: { payment_id: id, metadata: { payment_ref: co.paymentRef } } });
  return { ev, res: await w.json(await post(w, ev)) };
}

test('a new registration e-mails every configured owner address once (not on later sign-ins)', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: TO });
  const s = await w.signup('Customer@Example.com', 'inst-nt000001');
  assert.equal(w.adminMails.length, 1);
  const m = w.adminMails[0];
  assert.deepEqual(m.to, ['owner@example.com', 'support@example.org']);
  assert.match(m.subject, /new registration: customer@example\.com/);
  assert.match(m.text, /Email: customer@example\.com/); assert.match(m.text, /Product: smartmanager\.installments/); assert.match(m.text, /Promotional e-mails allowed: no/);
  assert.doesNotMatch(m.text, /\b\d{6}\b/, 'never contains a sign-in code');
  await w.signup('Customer@Example.com', 'inst-nt000002'); // same person signs in again
  assert.equal(w.adminMails.length, 1);
  void s;
});

test('first-launch verification (no product yet) is also reported, with the language and consent', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: TO });
  await w.req('POST', '/v1/auth/otp/request', { body: { email: 'gate@example.com' } }); w.now += 61_000;
  await w.req('POST', '/v1/auth/otp/verify', { body: { email: 'gate@example.com', code: w.mails.at(-1).code, marketingOptIn: true, language: 'ar' }, headers: { 'cf-ipcountry': 'TN' } });
  assert.equal(w.adminMails.length, 1);
  assert.match(w.adminMails[0].text, /not chosen yet/); assert.match(w.adminMails[0].text, /Country: TN/); assert.match(w.adminMails[0].text, /Language: ar/); assert.match(w.adminMails[0].text, /allowed: yes/);
});

test('a paid upgrade e-mails the owners with plan, amount and promotion; webhook replays send nothing more', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: TO }); await w.seedPlans();
  const s = await w.signup('buyer@example.com', 'inst-nt000003');
  w.adminMails.length = 0;
  const { ev, res } = await pay(w, s);
  assert.equal(res.outcome, 'entitlement_created');
  assert.equal(w.adminMails.length, 1);
  const m = w.adminMails[0];
  assert.deepEqual(m.to, ['owner@example.com', 'support@example.org']);
  assert.match(m.subject, /new paid customer: buyer@example\.com/);
  assert.match(m.text, /Plan: Lifetime \(lifetime\)/); assert.match(m.text, /Amount paid: 99\.00 USD/); assert.match(m.text, /Promotion used: no/);
  await post(w, ev); await post(w, await w.signWebhook(JSON.parse(ev.raw), { id: 'evt_again' }));
  assert.equal(w.adminMails.length, 1);
});

test('a paid upgrade with the welcome offer says so', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: TO }); await w.seedPlans();
  const r = await w.req('POST', '/admin/api/promotions', { admin: true, body: { name: 'Welcome Offer', type: 'percentage', percent: 20, durationHours: 72, trigger: 'trial_activation', eligibility: 'new', products: [{ productId: P }] } });
  const { id } = await r.json(); await w.req('POST', `/admin/api/promotions/${id}/action`, { admin: true, body: { action: 'activate' } }); w.now += 1000;
  const s = await w.signup('deal@example.com', 'inst-nt000004');
  await w.req('POST', '/v1/promotions/activate', { token: s.token, body: { productId: P, installationId: s.installationId } });
  w.adminMails.length = 0;
  const { res } = await pay(w, s, 7920);
  assert.equal(res.outcome, 'entitlement_created');
  assert.match(w.adminMails[0].text, /Promotion used: yes \(regular price 99\.00 USD, discount 19\.80 USD\)/); assert.match(w.adminMails[0].text, /Amount paid: 79\.20 USD/);
});

test('failed or underpaid payments do not announce a new paid customer', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: TO }); await w.seedPlans();
  const s = await w.signup('nope@example.com', 'inst-nt000005'); w.adminMails.length = 0;
  const co = await w.json(await w.req('POST', '/v1/checkout', { token: s.token, body: { planId: 'lifetime' } }));
  await post(w, await w.signWebhook({ type: 'payment.failed', data: { payment_id: 'pf1', metadata: { payment_ref: co.paymentRef } } }));
  assert.equal(w.adminMails.length, 0);
});

test('without ADMIN_NOTIFY_EMAILS nothing is sent, and a mail provider outage never breaks sign-in or the payment webhook', async () => {
  const w = await world(); await w.seedPlans();
  const s = await w.signup('quiet@example.com', 'inst-nt000006');
  assert.equal((await pay(w, s)).res.outcome, 'entitlement_created'); assert.equal(w.adminMails.length, 0);
  const w2 = await world({ ADMIN_NOTIFY_EMAILS: 'owner@example.com' }); await w2.seedPlans();
  const real = w2.fetch;
  w2.fetch = async (url, init) => (String(url).includes('api.resend.com') && String(JSON.parse(init.body).subject).startsWith('SmartManager alert:') ? new Response('{}', { status: 500 }) : real(url, init));
  const s2 = await w2.signup('outage@example.com', 'inst-nt000007');
  assert.ok(s2.token, 'sign-in still works');
  assert.equal((await pay(w2, s2)).res.outcome, 'entitlement_created', 'the paid webhook still succeeds');
});

test('invalid recipients are ignored', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: 'not-an-email, ok@example.com ,OK@example.com' });
  await w.signup('x@example.com', 'inst-nt000008');
  assert.deepEqual(w.adminMails[0].to, ['ok@example.com']);
});
