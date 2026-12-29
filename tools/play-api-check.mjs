#!/usr/bin/env node
// Read-only Google Play Developer API connection check. Needs Node 18+, no packages.
//
//   node tools/play-api-check.mjs "<path to service-account.json>" [packageName]
//
// What it does (nothing is uploaded, changed or published):
//   1. reads the service-account JSON from the path you give (it is never printed, copied or sent anywhere except Google's OAuth endpoint)
//   2. exchanges it for an access token (scope androidpublisher)            -> proves AUTHENTICATION
//   3. opens a temporary, empty edit for the package and reads the app's details and tracks
//      -> proves API ACTIVATION, PACKAGE NAME and PLAY CONSOLE PERMISSIONS
//   4. deletes that temporary edit (an edit that is never committed changes nothing)
// Keep the JSON outside the project folder. It is git-ignored by pattern, but outside is safer.
import { readFileSync } from 'node:fs';
import { createSign } from 'node:crypto';

const [, , keyPath, pkg = 'com.smartmanager.installments.app'] = process.argv;
if (!keyPath) { console.error('Usage: node tools/play-api-check.mjs "<service-account.json>" [packageName]'); process.exit(2); }

const b64u = (b) => Buffer.from(b).toString('base64url');
const say = (ok, what, more = '') => console.log(`${ok === true ? '[ OK ]' : ok === false ? '[FAIL]' : '[INFO]'} ${what}${more ? ' - ' + more : ''}`);

let sa;
try { sa = JSON.parse(readFileSync(keyPath, 'utf8')); } catch (e) { say(false, 'cannot read the JSON file', e.code || e.message); process.exit(1); }
if (sa.type !== 'service_account' || !sa.private_key || !sa.client_email) { say(false, 'the file is not a service-account key (type/private_key/client_email missing)'); process.exit(1); }
say(true, 'credentials file read', `service account ${sa.client_email}, GCP project ${sa.project_id}`);   // the e-mail and project id are not secret; the key is never printed

async function token() {
  const now = Math.floor(Date.now() / 1000);
  const head = b64u(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const body = b64u(JSON.stringify({ iss: sa.client_email, scope: 'https://www.googleapis.com/auth/androidpublisher', aud: 'https://oauth2.googleapis.com/token', iat: now, exp: now + 3000 }));
  const sig = createSign('RSA-SHA256').update(`${head}.${body}`).sign(sa.private_key).toString('base64url');
  const r = await fetch('https://oauth2.googleapis.com/token', { method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer', assertion: `${head}.${body}.${sig}` }) });
  const j = await r.json().catch(() => ({}));
  return { ok: r.ok && !!j.access_token, status: r.status, token: j.access_token, error: j.error, desc: j.error_description };
}

const api = (t) => async (method, path) => {
  const r = await fetch(`https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encodeURIComponent(pkg)}${path}`, { method, headers: { authorization: `Bearer ${t}` } });
  const j = await r.json().catch(() => ({}));
  return { status: r.status, body: j, reason: j?.error?.errors?.[0]?.reason || j?.error?.status, message: j?.error?.message || '' };
};

function diagnose(r) {
  const m = `${r.message}`.toLowerCase();
  if (r.status === 403 && (m.includes('has not been used') || m.includes('is disabled') || r.reason === 'accessNotConfigured' || m.includes('service_disabled')))
    return 'API ACTIVATION: enable "Google Play Android Developer API" in the Google Cloud project of this service account (APIs & Services > Library), wait a few minutes, retry.';
  if (r.status === 404) return 'PACKAGE NAME / APP ACCESS: the app was not found for this package name, or the service account has no access to it. Check the exact package in Play Console (App > Dashboard) and that the account has been invited under Users and permissions with this app selected.';
  if (r.status === 401) return 'AUTHENTICATION: Google rejected the access token.';
  if (r.status === 403) return 'PLAY CONSOLE PERMISSIONS: the service account is authenticated but not allowed for this app. In Play Console > Users and permissions, give it access to this app (at least View app information, and Release to testing tracks / Manage production releases when you want it to publish). New grants can take up to ~24h, usually minutes.';
  return `unexpected response (${r.status}): ${r.message}`;
}

const t = await token();
if (!t.ok) {
  say(false, 'authentication failed', `${t.error || t.status}: ${t.desc || ''}`);
  console.log('Diagnosis -> AUTHENTICATION: the key is invalid, disabled or deleted, the file is damaged, or the system clock is wrong. Create a new key for the service account and try again.');
  process.exit(1);
}
say(true, 'authentication works', 'access token obtained for scope androidpublisher');

const call = api(t.token);
const edit = await call('POST', '/edits');
if (edit.status !== 200) { say(false, `cannot open an edit for ${pkg}`, `HTTP ${edit.status} ${edit.reason || ''}`); console.log('Diagnosis -> ' + diagnose(edit)); process.exit(1); }
say(true, 'Google Play Android Developer API is enabled and the app is reachable', `package ${pkg}`);
const id = edit.body.id;
try {
  const det = await call('GET', `/edits/${id}/details`);
  say(det.status === 200, 'app details', det.status === 200 ? `default language ${det.body.defaultLanguage}, contact ${det.body.contactEmail || 'n/a'}` : diagnose(det));
  const tracks = await call('GET', `/edits/${id}/tracks`);
  if (tracks.status === 200) {
    say(true, 'release tracks readable');
    for (const tr of tracks.body.tracks || []) {
      const rel = (tr.releases || []).map((r) => `${r.name || '-'} [${r.status}] versionCodes ${(r.versionCodes || []).join(',') || 'none'}`).join(' | ');
      console.log(`        ${tr.track}: ${rel || 'no releases yet'}`);
    }
    if (!(tracks.body.tracks || []).length) console.log('        no tracks with releases yet (a new app: expected)');
  } else say(false, 'tracks', diagnose(tracks));
} finally {
  const del = await call('DELETE', `/edits/${id}`);
  say(del.status === 204 || del.status === 200, 'temporary edit deleted (nothing was changed)');
}
console.log('\nRESULT: connection to Google Play Developer API is SUCCESSFUL for ' + pkg + '. Nothing was uploaded or published.');
