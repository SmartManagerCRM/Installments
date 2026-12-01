'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const nodeCrypto = require('node:crypto');
const A = require('../apk-signer.js');

const { makeZip } = require('./zip-fixture.js');
const smallApk = () => makeZip([['AndroidManifest.xml', Buffer.from('manifest')], ['classes.dex', Buffer.from('dex bytes')]]);
const bigApk = () => makeZip([['classes.dex', nodeCrypto.randomBytes(2.5 * 1024 * 1024)], ['resources.arsc', Buffer.from('r')]]);

test('certificate is a valid self-signed SHA256withRSA X.509 certificate valid ~30 years', async () => {
  const key = await A.createAppKey();
  const x = new nodeCrypto.X509Certificate(Buffer.from(key.certDer));
  assert.equal(x.verify(x.publicKey), true);
  assert.match(x.subject, /CN=SmartManager Installments/);
  assert.equal(x.publicKey.asymmetricKeyDetails.modulusLength, 2048);
  const years = (new Date(x.validTo) - new Date(x.validFrom)) / (365.25 * 864e5);
  assert.ok(years > 29.9 && years < 30.1, 'validity ' + years);
  assert.equal(nodeCrypto.createHash('sha256').update(key.certDer).digest('hex'), key.fingerprint);
});

test('sign then verify (small and multi-chunk APK); contents are untouched', async () => {
  const key = await A.createAppKey();
  for (const apk of [smallApk(), bigApk()]) {
    const signed = await A.signApk(apk, key);
    assert.ok(signed.length > apk.length);
    const r = await A.verifyApk(signed);
    assert.equal(r.certFingerprint, key.fingerprint);
    assert.deepEqual(Buffer.from(signed.subarray(0, 100)), Buffer.from(apk.subarray(0, 100)));
  }
});

test('any change to the signed APK breaks verification', async () => {
  const key = await A.createAppKey();
  const signed = await A.signApk(bigApk(), key);
  for (const at of [10, 1_000_000, signed.length - 30]) {
    const bad = signed.slice(); bad[at] ^= 1;
    await assert.rejects(() => A.verifyApk(bad));
  }
});

test('refuses already-signed and non-APK input', async () => {
  const key = await A.createAppKey();
  const once = await A.signApk(smallApk(), key);
  await assert.rejects(() => A.signApk(once, key), /already signed/);
  await assert.rejects(() => A.signApk(new Uint8Array(100), key), /not an APK/);
});

test('app key file: round trip, wrong passphrase, short passphrase, tampered file', async () => {
  const key = await A.createAppKey();
  const file = await A.protectAppKey(key, 'correct horse battery');
  assert.ok(!file.includes(Buffer.from(key.pkcs8.subarray(40, 80)).toString('base64')), 'private key must not appear in clear');
  const back = await A.unlockAppKey(file, 'correct horse battery');
  assert.equal(back.fingerprint, key.fingerprint);
  const signed = await A.signApk(smallApk(), back);
  assert.equal((await A.verifyApk(signed)).certFingerprint, key.fingerprint);
  await assert.rejects(() => A.unlockAppKey(file, 'wrong wrong wrong'), /wrong passphrase/);
  await assert.rejects(() => A.protectAppKey(key, 'short'), /at least 10/);
  const o = JSON.parse(file); o.fp = '00'; await assert.rejects(() => A.unlockAppKey(JSON.stringify(o), 'correct horse battery'));
  await assert.rejects(() => A.unlockAppKey('{"fmt":"x"}', 'x'), /not a SmartManager app key/);
});

test('same key signs two releases with the same publisher certificate', async () => {
  const key = await A.createAppKey();
  const a = await A.verifyApk(await A.signApk(smallApk(), key));
  const b = await A.verifyApk(await A.signApk(bigApk(), key));
  assert.equal(a.certFingerprint, b.certFingerprint);
});

// ---- Android App Bundle signing, verified by the JDK's own jarsigner (the tool Google Play's pipeline is compatible with)
const { spawnSync } = require('node:child_process'); const fs = require('node:fs'); const os = require('node:os'); const path = require('node:path');
const haveJarsigner = spawnSync('jarsigner', ['-help'], { encoding: 'utf8' }).status !== null;
const aab = () => makeZip([
  ['base/', Buffer.alloc(0)],
  ['base/manifest/AndroidManifest.xml', Buffer.from('<manifest/>'.repeat(300))],
  ['base/dex/classes.dex', nodeCrypto.randomBytes(300000)],
  ['BUNDLE-METADATA/com.android.tools.build.libraries/dependencies.pb', Buffer.from('deps')],
  ['base/resources/with-a-very-long-name/that-needs-manifest-line-wrapping/because-it-exceeds-seventy-two-bytes.txt', Buffer.from('long')],
  ['BundleConfig.pb', Buffer.from([1, 2, 3])],
], { deflate: true });

test('AAB: signed bundle verifies with jarsigner (deflated entries, long names, directory entry)', { skip: !haveJarsigner }, async () => {
  const key = await A.createAppKey({ commonName: 'SmartManager Upload', years: 30 });
  const signed = await A.signAab(aab(), key);
  const f = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'aab-')), 'app.aab'); fs.writeFileSync(f, signed);
  const r = spawnSync('jarsigner', ['-verify', '-strict', '-certs', '-verbose', f], { encoding: 'utf8' });
  assert.match(r.stdout + r.stderr, /jar verified/, r.stdout + r.stderr);
  assert.doesNotMatch(r.stdout + r.stderr, /signed in JarFile but is not signed in JarInputStream/, 'signature files must be the first zip entries');
  assert.doesNotMatch(r.stdout, /unsigned/i);
  const k = spawnSync('keytool', ['-printcert', '-jarfile', f], { encoding: 'utf8' });
  assert.match(k.stdout, /SmartManager Upload/);
  assert.match(k.stdout, /SHA256withRSA/);
  // the bundle's original entries are untouched
  const names = spawnSync('unzip', ['-Z1', f], { encoding: 'utf8' }).stdout.split('\n');
  for (const n of ['base/dex/classes.dex', 'BundleConfig.pb', 'META-INF/MANIFEST.MF', 'META-INF/CERT.SF', 'META-INF/CERT.RSA']) assert.ok(names.includes(n), n);
});

test('AAB: tampering after signing is detected by jarsigner; re-signing is refused', { skip: !haveJarsigner }, async () => {
  const key = await A.createAppKey();
  const signed = await A.signAab(aab(), key);
  await assert.rejects(() => A.signAab(signed, key), /already has a signature/);
  const f = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'aab-')), 'bad.aab');
  const bad = Buffer.from(signed); const i = Buffer.from(bad).indexOf(Buffer.from('<manifest/>')); if (i >= 0) { /* stored data not compressed here */ }
  // flip a byte inside the (deflated) classes.dex data region
  bad[200] ^= 0xff; fs.writeFileSync(f, bad);
  const r = spawnSync('jarsigner', ['-verify', f], { encoding: 'utf8' });
  assert.doesNotMatch(r.stdout + r.stderr, /^jar verified\./m);
});
