'use strict';
// Minimal valid zip (structurally what an unsigned APK / AAB looks like) - shared by unit and e2e tests.
// files: [[name, Buffer], ...]; opts.deflate = compress entries (like a real .aab does).
const zlib = require('node:zlib');
function crc32(buf) { let c, crc = 0xffffffff; for (let n = 0; n < buf.length; n++) { c = (crc ^ buf[n]) & 0xff; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; crc = (crc >>> 8) ^ c; } return (crc ^ 0xffffffff) >>> 0; }
function makeZip(files, opts = {}) {
  const parts = [], cd = []; let off = 0;
  for (const [name, raw] of files) {
    const dir = name.endsWith('/');
    const stored = opts.deflate && !dir && raw.length > 0 ? zlib.deflateRawSync(raw) : raw, method = stored === raw ? 0 : 8;
    const nm = Buffer.from(name), h = Buffer.alloc(30); h.writeUInt32LE(0x04034b50, 0); h.writeUInt16LE(20, 4); h.writeUInt16LE(method, 8); h.writeUInt32LE(crc32(raw), 14); h.writeUInt32LE(stored.length, 18); h.writeUInt32LE(raw.length, 22); h.writeUInt16LE(nm.length, 26);
    const c = Buffer.alloc(46); c.writeUInt32LE(0x02014b50, 0); c.writeUInt16LE(20, 4); c.writeUInt16LE(20, 6); c.writeUInt16LE(method, 10); c.writeUInt32LE(crc32(raw), 16); c.writeUInt32LE(stored.length, 20); c.writeUInt32LE(raw.length, 24); c.writeUInt16LE(nm.length, 28); c.writeUInt32LE(off, 42);
    parts.push(h, nm, stored); cd.push(c, nm); off += 30 + nm.length + stored.length;
  }
  const cdBuf = Buffer.concat(cd), e = Buffer.alloc(22); e.writeUInt32LE(0x06054b50, 0); e.writeUInt16LE(files.length, 8); e.writeUInt16LE(files.length, 10); e.writeUInt32LE(cdBuf.length, 12); e.writeUInt32LE(off, 16);
  return new Uint8Array(Buffer.concat([...parts, cdBuf, e]));
}
module.exports = { makeZip };
