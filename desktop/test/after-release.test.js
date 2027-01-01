'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { plan, remove } = require('../../scripts/after-release.js');

const digest = (text) => 'sha256:' + crypto.createHash('sha256').update(text).digest('hex');
function made(t, files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-after-release-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  for (const [name, text] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(root, name)), { recursive: true });
    fs.writeFileSync(path.join(root, name), text);
  }
  return root;
}
const release = (tag_name, files) => ({ tag_name, draft: false, assets: Object.entries(files).map(([name, text]) => ({ name, state: 'uploaded', digest: digest(text) })) });
const ZIP = 'Dictate-and-Delegate-2.0.0-mac-arm64.zip';

test('What GitHub has too goes, in dist and in PACKAGES; other versions stay', (t) => {
  const root = made(t, { ['dist/desktop-2.0.0/' + ZIP]: 'a', 'dist/desktop-2.0.0/SHA256SUMS': 's', ['tried/' + ZIP]: 'a', 'tried/BUILT_FROM': 'x', 'tried/Dictate-and-Delegate-2.0.01-mac-arm64.zip': 'b', 'dist/desktop-1.9.0/x': 'x' });
  remove(plan(release('mac-v2.0.0', { [ZIP]: 'a', SHA256SUMS: 's' }), '2.0.0', root, [path.join(root, 'tried')]));
  assert.ok(!fs.existsSync(path.join(root, 'dist/desktop-2.0.0')));
  assert.deepStrictEqual(fs.readdirSync(path.join(root, 'tried')).sort(), ['BUILT_FROM', 'Dictate-and-Delegate-2.0.01-mac-arm64.zip']);
  assert.ok(fs.existsSync(path.join(root, 'dist/desktop-1.9.0/x')));
});

test('One file that differs, is missing there, or cannot be compared: nothing may go', (t) => {
  const root = made(t, { ['dist/desktop-2.0.0/' + ZIP]: 'a', 'dist/desktop-2.0.0/SHA256SUMS': 's' });
  const of = (r) => () => plan(r, '2.0.0', root, []);
  assert.throws(of(release('mac-v2.0.0', { [ZIP]: 'other', SHA256SUMS: 's' })), /differs/);
  assert.throws(of(release('mac-v2.0.0', { SHA256SUMS: 's' })), /not in the release/);
  const bare = release('mac-v2.0.0', { [ZIP]: 'a', SHA256SUMS: 's' });
  bare.assets[0].digest = null;
  const got = (text) => () => plan(structuredClone(bare), '2.0.0', root, [], () => digest(text).slice(7));
  assert.throws(got('cut off'), /differs/);
  assert.throws(() => plan(release('mac-v2.0.0', { [ZIP]: 'a', SHA256SUMS: 's' }), '2.0.0', root, [path.join(root, 'gone')]), /gone doesn't exist/);
  assert.throws(() => plan(structuredClone(bare), '2.0.0', root, [], () => { throw Error('no network'); }), /no network/);
  assert.strictEqual(got('a')().go.length, 2);
  assert.throws(of({ ...release('mac-v2.0.0', { [ZIP]: 'a', SHA256SUMS: 's' }), draft: true }), /draft/);
  assert.ok(fs.existsSync(path.join(root, 'dist/desktop-2.0.0', ZIP)));
});

test('Android: the APK goes, the .aab stays and is named, the desktop files are left alone', (t) => {
  const root = made(t, { 'dist/Dictate-and-Delegate-5.0.0.apk': 'a', 'dist/Dictate-and-Delegate-5.0.0.aab': 'b', 'dist/SHA256SUMS': 's', ['dist/desktop-2.0.0/' + ZIP]: 'z' });
  const p = plan(release('v5.0.0', { 'Dictate-and-Delegate-5.0.0.apk': 'a', SHA256SUMS: 's' }), '5.0.0', root, []);
  assert.deepStrictEqual(p.stay.map((f) => path.basename(f)), ['Dictate-and-Delegate-5.0.0.aab']);
  remove(p);
  assert.deepStrictEqual(fs.readdirSync(path.join(root, 'dist')).sort(), ['Dictate-and-Delegate-5.0.0.aab', 'SHA256SUMS', 'desktop-2.0.0']);
});
