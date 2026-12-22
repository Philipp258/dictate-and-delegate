'use strict';
// FLAC for uploads: lossless, about half the bytes of the WAV. A port of Flac.java, bit for bit:
// both apps give the same file for the same samples (test/flac.test.js, FlacTest.java). Fixed
// predictors with Rice-coded residuals, 16 kHz mono 16 bits, 4096 samples per block.

const crypto = require('crypto');
const { RATE } = require('./audio-files');

const BLOCK = 4096;
const MAX_ORDER = 4;
const MAX_PARTITIONS = 5;
const MAX_RICE = 14;

/** Blocks between two turns of the event loop in encodeInBackground (2 s of audio, a few ms). */
const BLOCKS_AT_ONCE = 8;

/** The samples of a WAV this app made (44-byte header). */
const samplesOf = (wav) => Buffer.from(wav.buffer, wav.byteOffset + 44, Math.max(0, wav.length - 44));

function fromWav(wav) {
  return encode(samplesOf(wav));
}

/** Like fromWav, without holding up the app: a long recording is 2 minutes per part. */
function fromWavInBackground(wav) {
  return encodeInBackground(samplesOf(wav));
}

async function encodeInBackground(pcm) {
  const steps = encoding(pcm);
  for (;;) {
    const { done, value } = steps.next();
    if (done) return value;
    await new Promise((r) => setImmediate(r));
  }
}

/** pcm: little-endian 16-bit samples; an odd last byte is left out. */
function encode(pcm) {
  const steps = encoding(pcm);
  for (;;) {
    const { done, value } = steps.next();
    if (done) return value;
  }
}

function* encoding(pcm) {
  const samples = pcm.length >> 1;
  const out = new Bits(samples + 1024);
  for (const c of 'fLaC') out.put(c.charCodeAt(0), 8);
  out.put(0x80, 8); // STREAMINFO, the last metadata block
  out.put(34, 24);
  out.put(BLOCK, 16);
  out.put(BLOCK, 16);
  out.put(0, 24); // Frame sizes: not said.
  out.put(0, 24);
  out.put(RATE, 20);
  out.put(0, 3); // one channel
  out.put(15, 5); // 16 bits
  out.put(0, 4); // The count's top 4 of 36 bits: never needed.
  out.put(samples >>> 16, 16);
  out.put(samples & 0xffff, 16);
  for (const b of crypto.createHash('md5').update(pcm.subarray(0, samples * 2)).digest()) out.put(b, 8);
  const block = new Int32Array(BLOCK);
  for (let at = 0, number = 0; at < samples; at += BLOCK, number++) {
    if (number > 0 && number % BLOCKS_AT_ONCE === 0) yield;
    const n = Math.min(BLOCK, samples - at);
    for (let i = 0, p = at * 2; i < n; i++, p += 2) block[i] = ((pcm[p] | (pcm[p + 1] << 8)) << 16) >> 16;
    frame(out, block, n, number);
  }
  return out.bytes();
}

function frame(out, x, n, number) {
  const start = out.size;
  out.put(0xfff8, 16); // sync, fixed block size
  out.put(n === BLOCK ? 12 : 7, 4); // 4096, or "16 bits at the end of the header"
  out.put(5, 4); // 16 kHz
  out.put(0, 4); // mono
  out.put(4, 3); // 16 bits
  out.put(0, 1);
  utf8(out, number);
  if (n !== BLOCK) out.put(n - 1, 16);
  out.put(crc8(out.data, start, out.size), 8);
  subframe(out, x, n);
  out.align();
  out.put(crc16(out.data, start, out.size), 16);
}

function subframe(out, x, n) {
  let same = true;
  for (let i = 1; same && i < n; i++) same = x[i] === x[0];
  if (same) {
    out.put(0, 8);
    out.put(x[0] & 0xffff, 16);
    return;
  }
  // Every predictor's residual, in full: 5 × 4096 additions, cheaper than guessing.
  let best = null;
  let bestOrder = 0;
  let bestRice = null;
  let r = x;
  for (let order = 0; order <= MAX_ORDER && order < n; order++) {
    if (order > 0) {
      const d = new Int32Array(n);
      for (let i = order; i < n; i++) d[i] = r[i] - r[i - 1];
      r = d;
    }
    const rice = plan(r, order, n);
    if (bestRice === null || rice.bits + 16 * order < bestRice.bits + 16 * bestOrder) {
      best = r;
      bestOrder = order;
      bestRice = rice;
    }
  }
  if (bestRice.bits + 16 * bestOrder >= 16 * n) {
    out.put(1 << 1, 8); // verbatim: nothing to gain
    for (let i = 0; i < n; i++) out.put(x[i] & 0xffff, 16);
    return;
  }
  out.put((8 | bestOrder) << 1, 8);
  for (let i = 0; i < bestOrder; i++) out.put(x[i] & 0xffff, 16);
  out.put(0, 2); // Rice with 4-bit parameters
  out.put(bestRice.partitions, 4);
  const size = n >> bestRice.partitions;
  for (let p = 0, i = bestOrder; p < 1 << bestRice.partitions; p++) {
    const k = bestRice.k[p];
    out.put(k, 4);
    for (const end = (p + 1) * size; i < end; i++) {
      const u = (best[i] << 1) ^ (best[i] >> 31);
      out.unary(u >>> k);
      if (k > 0) out.put(u & ((1 << k) - 1), k);
    }
  }
}

/** How a residual is cut into partitions, each one's Rice parameter, and the bits it takes. */
function plan(r, order, n) {
  let best = { partitions: 0, k: null, bits: Infinity };
  // The residual as Rice codes it (0, -1, 1, -2… as 0, 1, 2, 3…), once for all the passes below.
  const u = new Int32Array(n);
  for (let j = order; j < n; j++) u[j] = (r[j] << 1) ^ (r[j] >> 31);
  for (let p = 0; p <= MAX_PARTITIONS; p++) {
    if ((n & ((1 << p) - 1)) !== 0 || n >> p <= order) break;
    const size = n >> p;
    const ks = [];
    let bits = 6;
    for (let q = 0, i = order; q < 1 << p; q++) {
      const end = (q + 1) * size;
      const count = end - i;
      let sum = 0;
      for (let j = i; j < end; j++) sum += u[j];
      let guess = 0;
      while (guess < MAX_RICE && count * 2 ** (guess + 1) < sum) guess++;
      let least = Infinity;
      for (let k = Math.max(0, guess - 1); k <= Math.min(MAX_RICE, guess + 1); k++) {
        let b = count * (k + 1);
        for (let j = i; j < end; j++) b += u[j] >>> k;
        if (b < least) {
          least = b;
          ks[q] = k;
        }
      }
      bits += 4 + least;
      i = end;
    }
    if (bits < best.bits) best = { partitions: p, k: ks, bits };
  }
  return best;
}

/** FLAC's frame number: UTF-8's scheme, up to 31 bits. */
function utf8(out, v) {
  if (v < 0x80) {
    out.put(v, 8);
    return;
  }
  const more = v < 0x800 ? 1 : v < 0x10000 ? 2 : v < 0x200000 ? 3 : v < 0x4000000 ? 4 : 5;
  out.put(((0xff << (7 - more)) & 0xff) | (v >>> (6 * more)), 8);
  for (let i = more - 1; i >= 0; i--) out.put(0x80 | ((v >>> (6 * i)) & 0x3f), 8);
}

function crc8(b, from, to) {
  let c = 0;
  for (let i = from; i < to; i++) {
    c ^= b[i];
    for (let j = 0; j < 8; j++) c = c & 0x80 ? ((c << 1) ^ 0x07) & 0xff : c << 1;
  }
  return c;
}

const CRC16 = new Uint16Array(256);
for (let i = 0; i < 256; i++) {
  let c = i << 8;
  for (let j = 0; j < 8; j++) c = c & 0x8000 ? ((c << 1) ^ 0x8005) & 0xffff : c << 1;
  CRC16[i] = c;
}

function crc16(b, from, to) {
  let c = 0;
  for (let i = from; i < to; i++) c = ((c << 8) ^ CRC16[(c >>> 8) ^ b[i]]) & 0xffff;
  return c;
}

/** Bits, most significant first, into a growing array. */
class Bits {
  constructor(capacity) {
    this.data = new Uint8Array(Math.max(64, capacity));
    this.size = 0; // Whole bytes so far.
    this.free = 8; // Bits left in the byte being filled (data[size]).
  }

  /** The low count bits of v. */
  put(v, count) {
    while (count > 0) {
      if (this.size === this.data.length) {
        const more = new Uint8Array(this.data.length * 2);
        more.set(this.data);
        this.data = more;
      }
      const take = Math.min(this.free, count);
      this.data[this.size] |= ((v >>> (count - take)) & ((1 << take) - 1)) << (this.free - take);
      this.free -= take;
      count -= take;
      if (this.free === 0) {
        this.size++;
        this.free = 8;
      }
    }
  }

  /** zeros zeros, then a one. */
  unary(zeros) {
    for (; zeros > 24; zeros -= 24) this.put(0, 24);
    this.put(1, zeros + 1);
  }

  align() {
    if (this.free < 8) this.put(0, this.free);
  }

  bytes() {
    return Buffer.from(this.data.subarray(0, this.size));
  }
}

module.exports = { encode, fromWav, fromWavInBackground, encodeInBackground, crc8, crc16, BLOCK };
