/*
 * SmartManager Installments - APK signer (browser + Node >= 18).
 * Signs an UNSIGNED release APK with "APK Signature Scheme v2" (enough for minSdk 26), using the owner's own app key.
 * The app key never leaves the owner's computer. WebCrypto only - no dependencies, no network.
 *
 * App key = RSA-2048 + self-signed X.509 certificate (SHA256withRSA, 30 years, same shape as the default Android debug
 * certificate, which is known to install everywhere). The certificate is created ONCE and stored with the key: Android
 * identifies the publisher by that certificate, so every future release must be signed with the same file.
 */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory(globalThis.crypto);
  else root.SMIAPK = factory(root.crypto);
})(typeof self !== 'undefined' ? self : this, function (crypto) {
  'use strict';
  const subtle = crypto.subtle;
  const enc = new TextEncoder();

  class ApkError extends Error {}

  // ---------------------------------------------------------------- small helpers
  const concat = (...parts) => {
    const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
    let o = 0;
    for (const p of parts) { out.set(p, o); o += p.length; }
    return out;
  };
  const u32 = (n) => { const b = new Uint8Array(4); new DataView(b.buffer).setUint32(0, n, true); return b; };
  const u64 = (n) => { const b = new Uint8Array(8); new DataView(b.buffer).setBigUint64(0, BigInt(n), true); return b; };
  const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  const b64 = (bytes) => { let s = ''; for (const b of bytes) s += String.fromCharCode(b); return btoa(s); };
  const unb64 = (t) => { const s = atob(t); const o = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) o[i] = s.charCodeAt(i); return o; };
  const sha256 = async (bytes) => new Uint8Array(await subtle.digest('SHA-256', bytes));

  // ---------------------------------------------------------------- minimal DER writer (for the certificate)
  function derLen(n) {
    if (n < 0x80) return Uint8Array.of(n);
    const bytes = [];
    for (let v = n; v > 0; v = Math.floor(v / 256)) bytes.unshift(v & 255);
    return Uint8Array.of(0x80 | bytes.length, ...bytes);
  }
  const tlv = (tag, ...content) => { const c = concat(...content); return concat(Uint8Array.of(tag), derLen(c.length), c); };
  const seq = (...c) => tlv(0x30, ...c);
  const set = (...c) => tlv(0x31, ...c);
  const derInt = (bytes) => {            // positive INTEGER from big-endian bytes
    let i = 0; while (i < bytes.length - 1 && bytes[i] === 0) i++;
    let b = bytes.slice(i);
    if (b[0] & 0x80) b = concat(Uint8Array.of(0), b);
    return tlv(0x02, b);
  };
  const derOid = (dotted) => {
    const p = dotted.split('.').map(Number);
    const out = [p[0] * 40 + p[1]];
    for (const v of p.slice(2)) {
      const chunk = [v & 0x7f];
      for (let x = Math.floor(v / 128); x > 0; x = Math.floor(x / 128)) chunk.unshift((x & 0x7f) | 0x80);
      out.push(...chunk);
    }
    return tlv(0x06, Uint8Array.from(out));
  };
  const OID_SHA256_RSA = '1.2.840.113549.1.1.11', OID_CN = '2.5.4.3', OID_O = '2.5.4.10', OID_C = '2.5.4.6';
  const utf8 = (s) => tlv(0x0c, enc.encode(s));
  const printable = (s) => tlv(0x13, enc.encode(s));
  const name = (cn, org, country) => seq(
    set(seq(derOid(OID_C), printable(country))),
    set(seq(derOid(OID_O), utf8(org))),
    set(seq(derOid(OID_CN), utf8(cn))));
  const time = (d) => {                  // UTCTime before 2050, GeneralizedTime from 2050 (RFC 5280)
    const p = (n, w = 2) => String(n).padStart(w, '0');
    const y = d.getUTCFullYear();
    const rest = p(d.getUTCMonth() + 1) + p(d.getUTCDate()) + p(d.getUTCHours()) + p(d.getUTCMinutes()) + p(d.getUTCSeconds()) + 'Z';
    return y < 2050 ? tlv(0x17, enc.encode(p(y % 100) + rest)) : tlv(0x18, enc.encode(p(y, 4) + rest));
  };

  /** Self-signed v3 certificate (SHA256withRSA) for the given RSA key pair. */
  async function makeCertificate(publicKeySpki, privateKey, { commonName, organization, country, notBefore, years }) {
    const nb = notBefore || new Date();
    nb.setUTCMilliseconds(0);
    const na = new Date(nb.getTime()); na.setUTCFullYear(na.getUTCFullYear() + (years || 30));
    const serial = crypto.getRandomValues(new Uint8Array(12)); serial[0] &= 0x7f; if (serial[0] === 0) serial[0] = 1;
    const sigAlg = seq(derOid(OID_SHA256_RSA), tlv(0x05));
    const subject = name(commonName, organization, country);
    const tbs = seq(tlv(0xa0, derInt(Uint8Array.of(2))), derInt(serial), sigAlg, subject,
      seq(time(nb), time(na)), subject, publicKeySpki);
    const sig = new Uint8Array(await subtle.sign({ name: 'RSASSA-PKCS1-v1_5' }, privateKey, tbs));
    return seq(tbs, sigAlg, tlv(0x03, Uint8Array.of(0), sig));
  }

  // ---------------------------------------------------------------- app key (create / protect / unlock)
  const FMT = 'SMI-APPKEY-1', ITER = 600000;
  const certFingerprint = async (certDer) => hex(await sha256(certDer));

  const colon = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0').toUpperCase()).join(':');
  /** SHA-1 and SHA-256 of the certificate in the colon form Google Play Console shows (e.g. 02:F3:6E:...). */
  async function certFingerprints(certDer) {
    return { sha1: colon(new Uint8Array(await subtle.digest('SHA-1', certDer))), sha256: colon(await sha256(certDer)) };
  }

  async function createAppKey({ commonName = 'SmartManager Installments', organization = 'SmartManager', country = 'TN', years = 30 } = {}) {
    const pair = await subtle.generateKey({ name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: Uint8Array.of(1, 0, 1), hash: 'SHA-256' }, true, ['sign', 'verify']);
    const spki = new Uint8Array(await subtle.exportKey('spki', pair.publicKey));
    const pkcs8 = new Uint8Array(await subtle.exportKey('pkcs8', pair.privateKey));
    const certDer = await makeCertificate(spki, pair.privateKey, { commonName, organization, country, years });
    return { pkcs8, certDer, fingerprint: await certFingerprint(certDer) };
  }
  async function aesKey(pass, salt, iterations) {
    const base = await subtle.importKey('raw', enc.encode(pass), 'PBKDF2', false, ['deriveKey']);
    return subtle.deriveKey({ name: 'PBKDF2', salt, iterations, hash: 'SHA-256' }, base, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
  }
  /** Passphrase-protected backup file (.smiapp, JSON text): certificate in clear, private key AES-256-GCM encrypted. */
  async function protectAppKey(key, passphrase) {
    if (!passphrase || passphrase.length < 10) throw new ApkError('Use a passphrase of at least 10 characters.');
    const salt = crypto.getRandomValues(new Uint8Array(16)), iv = crypto.getRandomValues(new Uint8Array(12));
    const head = { fmt: FMT, fp: key.fingerprint, cert: b64(key.certDer), iterations: ITER, salt: b64(salt), iv: b64(iv) };
    const ct = new Uint8Array(await subtle.encrypt({ name: 'AES-GCM', iv, additionalData: enc.encode(JSON.stringify(head)) }, await aesKey(passphrase, salt, ITER), key.pkcs8));
    return JSON.stringify({ ...head, ct: b64(ct) });
  }
  async function unlockAppKey(fileText, passphrase) {
    let o;
    try { o = JSON.parse(fileText); } catch (e) { throw new ApkError('This is not a SmartManager app key file (.smiapp).'); }
    if (!o || o.fmt !== FMT) throw new ApkError('This is not a SmartManager app key file (.smiapp).');
    const { ct, ...head } = o;
    try {
      const pkcs8 = new Uint8Array(await subtle.decrypt({ name: 'AES-GCM', iv: unb64(o.iv), additionalData: enc.encode(JSON.stringify(head)) },
        await aesKey(passphrase || '', unb64(o.salt), o.iterations), unb64(ct)));
      const certDer = unb64(o.cert);
      return { pkcs8, certDer, fingerprint: await certFingerprint(certDer) };
    } catch (e) { throw new ApkError('Could not unlock the app key (wrong passphrase or damaged file).'); }
  }

  // ---------------------------------------------------------------- APK Signature Scheme v2
  const SIG_RSA_PKCS1_SHA256 = 0x0103, V2_BLOCK_ID = 0x7109871a, MAGIC = enc.encode('APK Sig Block 42'), CHUNK = 1024 * 1024;

  function locate(apk) {
    const dv = new DataView(apk.buffer, apk.byteOffset, apk.byteLength);
    let eocd = -1;
    for (let i = apk.length - 22; i >= Math.max(0, apk.length - 22 - 65535); i--) if (dv.getUint32(i, true) === 0x06054b50) { eocd = i; break; }
    if (eocd < 0) throw new ApkError('This file is not an APK (zip end record not found).');
    if (dv.getUint16(eocd + 20, true) !== 0) throw new ApkError('Unsupported APK (zip comment present).');
    const cdSize = dv.getUint32(eocd + 12, true), cdOffset = dv.getUint32(eocd + 16, true);
    if (cdOffset === 0xffffffff || cdOffset + cdSize !== eocd) throw new ApkError('Unsupported or damaged APK (zip64 or inconsistent central directory).');
    return { eocd, cdSize, cdOffset };
  }
  function hasSigningBlock(apk, cdOffset) {
    if (cdOffset < 24) return false;
    const m = apk.subarray(cdOffset - 16, cdOffset);
    return MAGIC.every((b, i) => m[i] === b);
  }
  async function contentDigest(sections) {
    const chunkDigests = [];
    for (const sec of sections) {
      for (let o = 0; o < sec.length; o += CHUNK) {
        const part = sec.subarray(o, Math.min(o + CHUNK, sec.length));
        chunkDigests.push(await sha256(concat(Uint8Array.of(0xa5), u32(part.length), part)));
      }
    }
    return sha256(concat(Uint8Array.of(0x5a), u32(chunkDigests.length), ...chunkDigests));
  }
  const lp = (bytes) => concat(u32(bytes.length), bytes); // length-prefixed

  /** Signs an unsigned APK. Returns the signed APK bytes. */
  async function signApk(apkBytes, key) {
    const apk = apkBytes instanceof Uint8Array ? apkBytes : new Uint8Array(apkBytes);
    const { eocd, cdOffset } = locate(apk);
    if (hasSigningBlock(apk, cdOffset)) throw new ApkError('This APK is already signed. Use the UNSIGNED release APK.');
    const s1 = apk.subarray(0, cdOffset), s3 = apk.subarray(cdOffset, eocd), s4 = apk.subarray(eocd);
    const digest = await contentDigest([s1, s3, s4]); // unsigned input: EOCD's cd offset already equals the block start

    const priv = await subtle.importKey('pkcs8', key.pkcs8, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
    const jwk = await subtle.exportKey('jwk', await subtle.importKey('pkcs8', key.pkcs8, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, true, ['sign']));
    const pubKey = await subtle.importKey('jwk', { kty: jwk.kty, n: jwk.n, e: jwk.e, ext: true, alg: 'RS256' }, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, true, ['verify']);
    const spki = new Uint8Array(await subtle.exportKey('spki', pubKey));

    const signedData = concat(
      lp(lp(concat(u32(SIG_RSA_PKCS1_SHA256), lp(digest)))),   // digests
      lp(lp(key.certDer)),                                      // certificates
      lp(new Uint8Array(0)));                                   // additional attributes
    const signature = new Uint8Array(await subtle.sign({ name: 'RSASSA-PKCS1-v1_5' }, priv, signedData));
    const signer = concat(lp(signedData), lp(lp(concat(u32(SIG_RSA_PKCS1_SHA256), lp(signature)))), lp(spki));
    const value = lp(lp(signer));
    const pair = concat(u64(4 + value.length), u32(V2_BLOCK_ID), value);
    const blockSize = pair.length + 8 + MAGIC.length;
    const block = concat(u64(blockSize), pair, u64(blockSize), MAGIC);

    const newEocd = s4.slice();
    new DataView(newEocd.buffer).setUint32(16, cdOffset + block.length, true);
    return concat(s1, block, s3, newEocd);
  }

  /** Independent re-check of our own output (digest + signature + cert match). The real arbiter is Android's apksigner. */
  async function verifyApk(apkBytes) {
    const apk = apkBytes instanceof Uint8Array ? apkBytes : new Uint8Array(apkBytes);
    const dv = new DataView(apk.buffer, apk.byteOffset, apk.byteLength);
    const { eocd, cdOffset } = locate(apk);
    if (!hasSigningBlock(apk, cdOffset)) throw new ApkError('The APK is not signed.');
    const blockSize = Number(dv.getBigUint64(cdOffset - 24, true));
    const blockStart = cdOffset - blockSize - 8;
    let p = blockStart + 8, value = null;
    while (p < cdOffset - 24) {
      const len = Number(dv.getBigUint64(p, true));
      if (dv.getUint32(p + 8, true) === V2_BLOCK_ID) value = apk.subarray(p + 12, p + 8 + len);
      p += 8 + len;
    }
    if (!value) throw new ApkError('No v2 signature block.');
    const rd = (buf, off) => { const l = new DataView(buf.buffer, buf.byteOffset).getUint32(off, true); return [buf.subarray(off + 4, off + 4 + l), off + 4 + l]; };
    const [signers] = rd(value, 0); const [signer] = rd(signers, 0);
    const [signedData, o1] = rd(signer, 0); const [sigs, o2] = rd(signer, o1); const [spki] = rd(signer, o2);
    const [sig1] = rd(sigs, 0); const [sigBytes] = rd(sig1.subarray(4), 0);
    const [digests] = rd(signedData, 0); const [d1] = rd(digests, 0); const [digest] = rd(d1.subarray(4), 0);
    const expected = await contentDigest([apk.subarray(0, blockStart), apk.subarray(cdOffset, eocd), (() => { const e = apk.slice(eocd); new DataView(e.buffer).setUint32(16, blockStart, true); return e; })()]);
    if (hex(expected) !== hex(digest)) throw new ApkError('APK contents do not match the signature.');
    const pub = await subtle.importKey('spki', spki, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
    if (!(await subtle.verify({ name: 'RSASSA-PKCS1-v1_5' }, pub, sigBytes, signedData))) throw new ApkError('Signature is invalid.');
    const [certs, _] = rd(signedData, rd(signedData, 0)[1]); const [cert] = rd(certs, 0);
    return { ok: true, certFingerprint: await certFingerprint(cert) };
  }


  // ---------------------------------------------------------------- Android App Bundle (.aab) signing (JAR signature, like jarsigner)
  // Google Play requires the bundle to be signed with the UPLOAD key. An .aab is a zip; the signature is the classic JAR scheme:
  // META-INF/MANIFEST.MF (SHA-256 of every entry) + META-INF/CERT.SF (SHA-256 of the manifest and of each manifest section)
  // + META-INF/CERT.RSA (PKCS#7 SignedData, detached, RSA/SHA-256 signature over the .SF file).
  const crcTable = (() => { const t = new Uint32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; } return t; })();
  const crc32 = (bytes) => { let c = 0xffffffff; for (let i = 0; i < bytes.length; i++) c = crcTable[(c ^ bytes[i]) & 0xff] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; };
  const u16le = (n) => { const b = new Uint8Array(2); new DataView(b.buffer).setUint16(0, n, true); return b; };

  async function inflateRaw(bytes) {
    if (typeof DecompressionStream === 'undefined') throw new ApkError('This browser cannot read compressed bundles. Use a current Chrome, Edge or Firefox.');
    const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('deflate-raw'));
    return new Uint8Array(await new Response(stream).arrayBuffer());
  }
  function readZip(zip) {
    const { eocd, cdSize, cdOffset } = locate(zip);
    const dv = new DataView(zip.buffer, zip.byteOffset, zip.byteLength);
    if (dv.getUint16(eocd + 10, true) === 0xffff) throw new ApkError('Unsupported bundle (zip64).');
    const entries = [];
    for (let p = cdOffset; p < cdOffset + cdSize;) {
      if (dv.getUint32(p, true) !== 0x02014b50) throw new ApkError('Damaged bundle (central directory).');
      const method = dv.getUint16(p + 10, true), csize = dv.getUint32(p + 20, true), nlen = dv.getUint16(p + 28, true), xlen = dv.getUint16(p + 30, true), clen = dv.getUint16(p + 32, true);
      const lho = dv.getUint32(p + 42, true);
      const name = new TextDecoder().decode(zip.subarray(p + 46, p + 46 + nlen));
      const dataStart = lho + 30 + dv.getUint16(lho + 26, true) + dv.getUint16(lho + 28, true);
      entries.push({ name, method, data: zip.subarray(dataStart, dataStart + csize) });
      p += 46 + nlen + xlen + clen;
    }
    return { entries, eocd, cdSize, cdOffset };
  }
  const wrap72 = (line) => {           // manifest lines are limited to 72 bytes; continuation lines start with one space
    const bytes = enc.encode(line); if (bytes.length <= 70) return line + '\r\n';
    let out = '', i = 0, first = true;
    const text = line; // names are ASCII in a bundle
    while (i < text.length) { const n = first ? 70 : 69; out += (first ? '' : ' ') + text.slice(i, i + n) + '\r\n'; i += n; first = false; }
    return out;
  };
  // minimal DER reader: pulls the issuer Name and serial INTEGER (raw TLVs) out of our certificate
  function certIssuerAndSerial(certDer) {
    const tlvAt = (buf, o) => { let l = buf[o + 1], h = 2; if (l & 0x80) { const n = l & 0x7f; l = 0; for (let i = 0; i < n; i++) l = l * 256 + buf[o + 2 + i]; h = 2 + n; } return { start: o, hdr: h, len: l, end: o + h + l }; };
    const cert = tlvAt(certDer, 0), tbs = tlvAt(certDer, cert.start + cert.hdr);
    let o = tbs.start + tbs.hdr; let t = tlvAt(certDer, o);
    if (certDer[o] === 0xa0) { o = t.end; t = tlvAt(certDer, o); }
    const serial = certDer.slice(t.start, t.end); o = t.end; t = tlvAt(certDer, o);   // serial
    o = t.end; t = tlvAt(certDer, o);                                                // signature algorithm
    const issuer = certDer.slice(t.start, t.end);                                    // issuer Name
    return { issuer, serial };
  }
  const OID_SHA256 = '2.16.840.1.101.3.4.2.1', OID_SIGNED_DATA = '1.2.840.113549.1.7.2', OID_DATA = '1.2.840.113549.1.7.1';
  async function pkcs7Detached(sfBytes, key) {
    const priv = await subtle.importKey('pkcs8', key.pkcs8, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
    const signature = new Uint8Array(await subtle.sign({ name: 'RSASSA-PKCS1-v1_5' }, priv, sfBytes));
    const { issuer, serial } = certIssuerAndSerial(key.certDer);
    const digestAlg = seq(derOid(OID_SHA256), tlv(0x05));
    const signerInfo = seq(derInt(Uint8Array.of(1)), seq(issuer, serial), digestAlg, seq(derOid(OID_SHA256_RSA), tlv(0x05)), tlv(0x04, signature));
    const signedData = seq(derInt(Uint8Array.of(1)), set(digestAlg), seq(derOid(OID_DATA)), tlv(0xa0, key.certDer), set(signerInfo));
    return seq(derOid(OID_SIGNED_DATA), tlv(0xa0, signedData));
  }
  const b64d = async (bytes) => b64(await sha256(bytes));

  /** Signs an unsigned .aab with the upload key (JAR signature). Returns the signed bundle bytes. */
  async function signAab(aabBytes, key) {
    const zip = aabBytes instanceof Uint8Array ? aabBytes : new Uint8Array(aabBytes);
    const { entries, eocd, cdSize, cdOffset } = readZip(zip);
    if (entries.some((e) => /^META-INF\/.*\.(SF|RSA|DSA|EC)$/i.test(e.name) || e.name === 'META-INF/MANIFEST.MF')) throw new ApkError('This bundle already has a signature or manifest. Use the UNSIGNED bundle.');
    const createdBy = 'Created-By: 1.0 (SmartManager Installments)';
    const mainSection = 'Manifest-Version: 1.0\r\n' + createdBy + '\r\n\r\n';
    const sections = [];
    for (const e of entries) {
      if (e.name.endsWith('/')) continue;
      const data = e.method === 0 ? e.data : e.method === 8 ? await inflateRaw(e.data) : (() => { throw new ApkError('Unsupported compression in the bundle.'); })();
      sections.push({ name: e.name, text: wrap72('Name: ' + e.name) + 'SHA-256-Digest: ' + (await b64d(data)) + '\r\n\r\n' });
    }
    const manifest = enc.encode(mainSection + sections.map((x) => x.text).join(''));
    let sf = 'Signature-Version: 1.0\r\n' + createdBy + '\r\nSHA-256-Digest-Manifest: ' + (await b64d(manifest)) + '\r\n\r\n';
    for (const x of sections) sf += wrap72('Name: ' + x.name) + 'SHA-256-Digest: ' + (await b64d(enc.encode(x.text))) + '\r\n\r\n';
    const sfBytes = enc.encode(sf);
    const rsa = await pkcs7Detached(sfBytes, key);

    // The three signature files go FIRST in the zip (as jarsigner does): streaming verifiers (JarInputStream) only recognise a
    // signed jar when META-INF/MANIFEST.MF, .SF and .RSA are the first entries. The original entries are shifted by their size.
    const files = [['META-INF/MANIFEST.MF', manifest], ['META-INF/CERT.SF', sfBytes], ['META-INF/CERT.RSA', rsa]];
    const locals = [], central = []; let off = 0;
    for (const [name, data] of files) {
      const nm = enc.encode(name), crc = crc32(data);
      const local = concat(u32(0x04034b50), u16le(20), u16le(0), u16le(0), u16le(0), u16le(0x21), u32(crc), u32(data.length), u32(data.length), u16le(nm.length), u16le(0), nm, data);
      central.push(concat(u32(0x02014b50), u16le(20), u16le(20), u16le(0), u16le(0), u16le(0), u16le(0x21), u32(crc), u32(data.length), u32(data.length), u16le(nm.length), u16le(0), u16le(0), u16le(0), u16le(0), u32(0), u32(off), nm));
      locals.push(local); off += local.length;
    }
    const newLocals = concat(...locals), newCentral = concat(...central);
    const oldCd = zip.slice(cdOffset, cdOffset + cdSize), cdv = new DataView(oldCd.buffer);
    for (let p = 0; p < oldCd.length;) {                       // shift every original local-header offset
      cdv.setUint32(p + 42, cdv.getUint32(p + 42, true) + newLocals.length, true);
      p += 46 + cdv.getUint16(p + 28, true) + cdv.getUint16(p + 30, true) + cdv.getUint16(p + 32, true);
    }
    const newEocd = zip.slice(eocd);
    const dv = new DataView(newEocd.buffer);
    const total = dv.getUint16(10, true) + files.length;
    dv.setUint16(8, total, true); dv.setUint16(10, total, true);
    dv.setUint32(12, oldCd.length + newCentral.length, true); dv.setUint32(16, newLocals.length + cdOffset, true);
    return concat(newLocals, zip.subarray(0, cdOffset), newCentral, oldCd, newEocd);
  }

  return { ApkError, createAppKey, protectAppKey, unlockAppKey, signApk, verifyApk, signAab, certFingerprint, certFingerprints, sha256, hex };
});
