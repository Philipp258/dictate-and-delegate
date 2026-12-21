'use strict';
// Mirrors FlacTest.java, against the same files: the Java encoder made the .flac ones, and ffmpeg
// decoded them back to the .pcm ones.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const Flac = require('../src/core/flac');
const AudioFiles = require('../src/core/audio-files');

const DIR = path.join(__dirname, '../../app/src/test/resources/flac');
const VECTORS = ['silence', 'noise', 'extremes', 'one', 'three', 'speechlike', 'quiet-then-loud'];
const file = (name) => fs.readFileSync(path.join(DIR, name));

test('givesTheAgreedBytes', () => {
  for (const v of VECTORS) assert.ok(Flac.encode(file(v + '.pcm')).equals(file(v + '.flac')), v);
});

test('everySampleComesBack', () => {
  // A small seeded generator: a failure can be repeated.
  let seed = 5;
  const random = () => ((seed = (Math.imul(seed, 1103515245) + 12345) >>> 0) >>> 8) / 0x1000000;
  const noise = () => random() + random() + random() + random() - 2;
  for (const samples of [1, 2, 3, 4, 5, 15, 16, 17, 4095, 4096, 4097, 8192, 20_000, 4096 * 130 + 7]) {
    const pcm = Buffer.alloc(samples * 2);
    const kind = samples % 3;
    for (let i = 0; i < samples; i++) {
      // The long one is for its frame numbers (two bytes from 128 on): mostly constant blocks.
      const s = samples > 100_000 && (i >> 12) % 16 ? 7 : kind === 0 ? Math.floor(random() * 65536) - 32768 : kind === 1 ? Math.sin(i / 20) * 9000 + noise() * 60 : noise() * 5;
      pcm.writeInt16LE(Math.trunc(s), i * 2);
    }
    assert.ok(decode(Flac.encode(pcm)).equals(pcm), samples + ' samples');
  }
});

test('takesAWavsSamplesAndLeavesAnOddByteOut', async () => {
  const pcm = file('speechlike.pcm');
  assert.ok(Flac.fromWav(AudioFiles.wav(pcm)).equals(Flac.encode(pcm)));
  assert.ok(Flac.encode(pcm.subarray(0, 101)).equals(Flac.encode(pcm.subarray(0, 100))));
  assert.ok(Flac.fromWav(AudioFiles.wav(pcm)).length < pcm.length * 0.7);
});

test('inTheBackgroundItGivesTheSameBytesAndLetsTheAppGoOn', async () => {
  const pcm = Buffer.concat(Array.from({ length: 12 }, () => file('speechlike.pcm'))); // 10 s
  const wav = AudioFiles.wav(pcm);
  let turns = 0;
  let done = false;
  const tick = () => {
    turns++;
    if (!done) setImmediate(tick);
  };
  setImmediate(tick);
  const flac = await Flac.fromWavInBackground(wav);
  done = true;
  assert.ok(flac.equals(Flac.fromWav(wav)));
  assert.ok(turns >= 4, 'turns ' + turns);
});

/** A FLAC decoder for what the encoder uses; checks both CRCs and the MD5. */
function decode(f) {
  let at = 0;
  const get = (n) => {
    let v = 0;
    for (let i = 0; i < n; i++, at++) v = v * 2 + ((f[at >> 3] >> (7 - (at & 7))) & 1);
    return v;
  };
  const short = () => (get(16) << 16) >> 16;
  assert.equal(get(32), 0x664c6143);
  assert.equal(get(8), 0x80);
  assert.equal(get(24), 34);
  get(32);
  get(48);
  assert.equal(get(20), 16000);
  assert.equal(get(3), 0);
  assert.equal(get(5), 15);
  const total = get(36);
  const md5 = f.subarray(at / 8, at / 8 + 16);
  at += 128;
  const out = Buffer.alloc(total * 2);
  let done = 0;
  for (let number = 0; done < total; number++) {
    const start = at / 8;
    assert.equal(get(16), 0xfff8);
    const size = get(4);
    assert.equal(get(4), 5);
    assert.equal(get(8), 8);
    const first = get(8);
    let said = first;
    if (first >= 0x80) {
      let more = 0;
      while (first & (0x80 >> (more + 1))) more++;
      said = first & (0x3f >> more);
      for (let i = 0; i < more; i++) said = (said << 6) | (get(8) & 0x3f);
    }
    assert.equal(said, number);
    const n = size === 12 ? 4096 : get(16) + 1;
    let end = at / 8;
    assert.equal(get(8), Flac.crc8(f, start, end));
    const type = get(8) >> 1;
    const x = new Int32Array(n);
    if (type === 0) x.fill(short());
    else if (type === 1) for (let i = 0; i < n; i++) x[i] = short();
    else {
      const order = type & 7;
      for (let i = 0; i < order; i++) x[i] = short();
      assert.equal(get(2), 0);
      const parts = get(4);
      for (let p = 0, i = order; p < 1 << parts; p++) {
        const k = get(4);
        for (const to = (p + 1) * (n >> parts); i < to; i++) {
          let q = 0;
          while (get(1) === 0) q++;
          const u = (q << k) | get(k);
          const r = (u >>> 1) ^ -(u & 1);
          x[i] =
            r +
            (order === 0
              ? 0
              : order === 1
                ? x[i - 1]
                : order === 2
                  ? 2 * x[i - 1] - x[i - 2]
                  : order === 3
                    ? 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
                    : 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]);
        }
      }
    }
    at = (at + 7) & ~7;
    end = at / 8;
    assert.equal(get(16), Flac.crc16(f, start, end));
    for (const v of x) out.writeInt16LE(v, 2 * done++);
  }
  assert.equal(at / 8, f.length);
  assert.ok(crypto.createHash('md5').update(out).digest().equals(md5));
  return out;
}
