import test from 'node:test';
import assert from 'node:assert/strict';
import { world } from './helpers.js';

const row = (w, sql, ...a) => w.db.raw.prepare(sql).get(...a);
const rows = (w, sql, ...a) => w.db.raw.prepare(sql).all(...a);
/** a paid customer: lifetime license + an active Dodo subscription (as the webhook would have created them) */
function addLicenses(w, customerId) {
  const ins = w.db.raw.prepare("INSERT INTO entitlements (id, customer_id, product_id, plan_id, type, status, starts_at, expires_at, grace_days, source, provider_subscription_id, created_at, updated_at) VALUES (?, ?, 'smartmanager.installments', ?, ?, 'active', ?, ?, ?, 'manual', ?, ?, ?)");
  ins.run('ent_life', customerId, null, 'lifetime', w.now, null, 0, null, w.now, w.now);
  ins.run('ent_sub', customerId, null, 'annual', w.now, w.now + 365 * 86_400_000, 7, 'sub_123', w.now, w.now);
}

test('delete account: personal data removed, licenses revoked, billing stopped, sessions dead, payments kept', async () => {
  const w = await world({ ADMIN_NOTIFY_EMAILS: 'owner@example.com' }); await w.seedPlans();
  const s = await w.signup('gone@example.com', 'inst-del00001');
  addLicenses(w, s.account.id);
  w.dodo.subs.sub_123 = { status: 'active' };
  w.db.raw.prepare("INSERT INTO payments (id, customer_id, plan_id, provider, status, created_at, updated_at) VALUES ('pay1', ?, 'lifetime', 'dodo', 'succeeded', ?, ?)").run(s.account.id, w.now, w.now);

  const bad = await w.req('POST', '/v1/account/delete', { token: s.token, body: {} });
  assert.equal(bad.status, 400);                                                        // an explicit confirmation is required
  assert.equal((await w.req('POST', '/v1/account/delete', { body: { confirm: true } })).status, 401);

  const r = await w.json(await w.req('POST', '/v1/account/delete', { token: s.token, body: { confirm: true } }));
  assert.deepEqual([r.ok, r.revokedLicenses], [true, 2]);
  const cancel = w.calls.find((c) => c.url.endsWith('/subscriptions/sub_123') && c.init.method === 'PATCH');
  assert.ok(cancel, 'the Dodo subscription is cancelled'); assert.equal(JSON.parse(cancel.init.body).cancel_at_next_billing_date, true);

  const c = row(w, 'SELECT * FROM customers WHERE id = ?', s.account.id);
  assert.equal(c.email, `deleted-${s.account.id}@deleted.invalid`); assert.equal(c.country, null); assert.equal(c.lang, null); assert.equal(c.marketing_optin, 0); assert.equal(c.email_verified, 0);
  assert.equal(rows(w, "SELECT * FROM entitlements WHERE customer_id = ? AND status != 'revoked'", s.account.id).length, 0);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM sessions WHERE customer_id = ?', s.account.id).n, 0);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM installations WHERE customer_id = ?', s.account.id).n, 0);
  assert.equal(row(w, 'SELECT COUNT(*) AS n FROM payments WHERE customer_id = ?', s.account.id).n, 1);   // accounting record kept
  assert.equal((await w.req('GET', '/v1/account', { token: s.token })).status, 401);                     // the old session is dead
  assert.ok(row(w, "SELECT 1 AS x FROM admin_actions WHERE action = 'account_deleted' AND customer_id = ?", s.account.id));
  const alert = w.adminMails.at(-1); assert.ok(alert.subject.includes('account deleted'));
  assert.ok(!alert.text.includes('gone@example.com'), 'the owner alert never repeats the deleted e-mail');
});

test('delete account: if billing cannot be cancelled NOTHING is deleted and the customer can retry', async () => {
  const w = await world(); await w.seedPlans();
  const s = await w.signup('keep@example.com', 'inst-del00002');
  addLicenses(w, s.account.id);                                                          // sub_123 is unknown to Dodo here -> cancel fails
  const r = await w.req('POST', '/v1/account/delete', { token: s.token, body: { confirm: true } });
  assert.equal(r.status, 502); assert.equal((await r.json()).error, 'cancel_failed');
  assert.equal(row(w, 'SELECT email FROM customers WHERE id = ?', s.account.id).email, 'keep@example.com');
  assert.equal(rows(w, "SELECT * FROM entitlements WHERE customer_id = ? AND status = 'active'", s.account.id).length, 2);
  assert.equal((await w.req('GET', '/v1/account', { token: s.token })).status, 200);
  w.dodo.subs.sub_123 = { status: 'active' };                                            // retry succeeds
  assert.equal((await w.req('POST', '/v1/account/delete', { token: s.token, body: { confirm: true } })).status, 200);
});

test('a deleted e-mail starts fresh: signing in again creates a NEW account with no license, the old license cannot be restored', async () => {
  const w = await world(); await w.seedPlans();
  const s = await w.signup('again@example.com', 'inst-del00003');
  w.db.raw.prepare("INSERT INTO entitlements (id, customer_id, product_id, plan_id, type, status, starts_at, expires_at, grace_days, source, created_at, updated_at) VALUES ('ent_l', ?, 'smartmanager.installments', NULL, 'lifetime', 'active', ?, NULL, 0, 'manual', ?, ?)").run(s.account.id, w.now, w.now, w.now);
  assert.equal((await w.req('POST', '/v1/account/delete', { token: s.token, body: { confirm: true } })).status, 200);
  const again = await w.signup('again@example.com', 'inst-del00004');
  assert.notEqual(again.account.id, s.account.id);
  const acct = await w.json(await w.req('GET', '/v1/account', { token: again.token }));
  assert.equal(acct.entitlements.filter((e) => e.type === 'lifetime').length, 0);
});

test('public deletion page is served (e-mail code flow, no app needed)', async () => {
  const w = await world();
  const r = await w.req('GET', '/delete-account');
  assert.equal(r.status, 200); assert.ok(r.headers.get('content-type').startsWith('text/html'));
  const html = await r.text();
  assert.ok(html.includes('/v1/account/delete') && html.includes('/v1/auth/otp/verify'));
});
