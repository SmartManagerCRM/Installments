#!/usr/bin/env node
// Writes a fresh test key pair and sample signed entitlements (made by the REAL worker code) so the Kotlin verifier can be tested against them.
//   node tools/make-sample.js <outDir>
import { webcrypto as crypto } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { signEntitlement, sha256Hex } from '../worker.js';

const out = process.argv[2];
if (!out) { console.error('usage: make-sample.js <outDir>'); process.exit(1); }
fs.mkdirSync(out, { recursive: true });
const pair = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
const pkcs8 = Buffer.from(await crypto.subtle.exportKey('pkcs8', pair.privateKey)).toString('base64');
const spki = Buffer.from(await crypto.subtle.exportKey('spki', pair.publicKey)).toString('base64');
fs.writeFileSync(path.join(out, 'public.pem'), `-----BEGIN PUBLIC KEY-----\n${spki.match(/.{1,64}/g).join('\n')}\n-----END PUBLIC KEY-----\n`);
const env = { ENTITLEMENT_SIGNING_KEY: pkcs8 };
const base = { v: 1, pkg: 'com.test.app', productId: 'pro', graceEndMs: 0, trial: false, autoRenew: true, acknowledged: true, test: false, acct: '', issuedMs: 1_800_000_000_000, tokenHash: await sha256Hex('purchase-token-1234567890') };
const samples = {
  'active.json': { ...base, state: 'ACTIVE', expiryMs: 1_800_000_000_000 + 30 * 86_400_000 },
  'trial.json': { ...base, state: 'ACTIVE', trial: true, expiryMs: 1_800_000_000_000 + 7 * 86_400_000 },
  'canceled.json': { ...base, state: 'CANCELED', autoRenew: false, expiryMs: 1_800_000_000_000 + 5 * 86_400_000 },
  'grace.json': { ...base, state: 'IN_GRACE_PERIOD', expiryMs: 1_800_000_000_000 - 86_400_000, graceEndMs: 1_800_000_000_000 + 3 * 86_400_000 },
  'hold.json': { ...base, state: 'ON_HOLD', expiryMs: 1_800_000_000_000 - 9 * 86_400_000 },
  'pending.json': { ...base, state: 'PENDING', expiryMs: 0 },
  'expired.json': { ...base, state: 'EXPIRED', expiryMs: 1_800_000_000_000 - 40 * 86_400_000 },
};
for (const [name, payload] of Object.entries(samples)) fs.writeFileSync(path.join(out, name), await signEntitlement(payload, env));
console.log('wrote', Object.keys(samples).length, 'samples to', out);
