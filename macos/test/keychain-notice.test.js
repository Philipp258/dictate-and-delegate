'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const notice = require('../src/main/keychain-notice');
const { FileVault } = require('../src/main/secrets');

const dir = () => fs.mkdtempSync(path.join(os.tmpdir(), 'dd-kc-'));
const keychain = (ok = true) => () => ({
  isEncryptionAvailable: () => ok,
  decryptString: (b) => {
    const t = b.toString();
    if (t === 'bad') throw new Error('Error while decrypting');
    return 'plain-' + t;
  },
});

test('keysFromTheKeychainAreMovedOnceIntoAFileOnlyYouCanRead', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouterKey: Buffer.from('k1').toString('base64'), bbAuth: Buffer.from('t').toString('base64') }));
  assert.equal(notice.mayAsk(d), true, 'macOS asks this one time');
  let asked = 0;
  const v = new FileVault(d, { keychain: () => { asked++; return keychain()(); } });
  await v.load();
  assert.equal(v.get('openrouterKey'), 'plain-k1');
  assert.equal(v.get('bbAuth'), 'plain-t');
  assert.deepEqual(v.unmoved, []);
  assert.equal(fs.existsSync(path.join(d, 'vault.json')), false, 'the Keychain-era file goes');
  assert.equal(fs.statSync(path.join(d, 'secrets.json')).mode & 0o777, 0o600);
  assert.equal(notice.mayAsk(d), false);
  const again = new FileVault(d, { keychain: () => { asked++; return keychain()(); } });
  await again.load();
  assert.equal(again.get('openrouterKey'), 'plain-k1');
  assert.equal(asked, 1, 'the Keychain is never touched again');
  again.set('ntfyTopic', 'abc');
  await again.flush();
  assert.equal(JSON.parse(fs.readFileSync(path.join(d, 'secrets.json'), 'utf8')).ntfyTopic, 'abc');
});

test('denyingTheLastKeychainDialogSaysWhichKeysToEnterAgainAndNeverAsksAgain', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouterKey: 'x', bbAuth: 'y' }));
  const v = new FileVault(d, { keychain: keychain(false) });
  await v.load();
  assert.deepEqual(v.unmoved.sort(), ['bbAuth', 'openrouterKey']);
  assert.equal(notice.mayAsk(d), false);
  assert.ok(fs.existsSync(path.join(d, 'vault-keychain-unmoved.json')), 'kept aside, not read again');
});

test('oneKeyThatCantBeDecryptedIsNamedTheOthersMove', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouterKey: Buffer.from('bad').toString('base64'), ntfyTopic: Buffer.from('n').toString('base64') }));
  const v = new FileVault(d, { keychain: keychain() });
  await v.load();
  assert.deepEqual(v.unmoved, ['openrouterKey']);
  assert.equal(v.get('ntfyTopic'), 'plain-n');
});

test('aNewInstallNeverTouchesTheKeychain', async () => {
  const d = dir();
  const v = new FileVault(d, { keychain: () => { throw new Error('touched'); } });
  await v.load();
  assert.equal(notice.mayAsk(d), false);
  assert.deepEqual(v.names(), []);
});

test('anUnreadableKeyFileIsSaidAndKeptAsideNotOverwritten', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'secrets.json'), '{broken');
  const v = new FileVault(d, { keychain: () => { throw new Error('touched'); } });
  await v.load();
  assert.ok(v.broken);
  v.set('transcript', 't');
  await v.flush();
  const aside = fs.readdirSync(d).filter((f) => f.startsWith('secrets-unreadable-'));
  assert.equal(aside.length, 1);
  assert.equal(fs.readFileSync(path.join(d, aside[0]), 'utf8'), '{broken');
});

test('aFailedWriteThatALaterWriteFixedIsntReportedAsFailed', async () => {
  const d = dir();
  const v = new FileVault(d);
  await v.load();
  const save = v.save.bind(v);
  v.save = () => { throw new Error('disk full'); };
  v.set('a', '1');
  await v.writes;
  v.save = save;
  v.set('b', '2');
  await v.flush();
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(d, 'secrets.json'), 'utf8')), { a: '1', b: '2' });
});

test('theNoticeIsOnScreenBeforeTheKeychainIsTouchedAndAtTheTop', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouterKey: 'x' }));
  const shown = [];
  class FakeWindow {
    constructor(o) { this.o = o; shown.push(this); }
    once(_e, f) { setTimeout(f, 5); }
    async loadURL(u) { this.url = u; }
    showInactive() { this.visible = true; }
    isDestroyed() { return !!this.gone; }
    destroy() { this.gone = true; }
  }
  const screen = { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 1512, height: 944 } }) };
  const n = await notice.showIfNeeded({ BrowserWindow: FakeWindow, screen, dataDir: d, version: '0.5.9' });
  assert.equal(n.shown, true);
  assert.ok(shown[0].visible);
  assert.equal(shown[0].o.y, 24);
  assert.ok(decodeURIComponent(shown[0].url).includes('one last time'));
  n.done();
  assert.ok(shown[0].gone);
});

test('aFailingNoticeWindowDoesntStopTheStart', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ a: 'x' }));
  class Broken { constructor() { throw new Error('no display'); } }
  const n = await notice.showIfNeeded({ BrowserWindow: Broken, dataDir: d, version: '1' });
  n.done();
});
