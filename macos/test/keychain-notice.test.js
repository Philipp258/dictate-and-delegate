'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const notice = require('../src/main/keychain-notice');

const dir = () => fs.mkdtempSync(path.join(os.tmpdir(), 'dd-kc-'));

test('aNewVersionWithSavedKeysMayMakeMacosAskAndSaysSoOnScreenUntilTheVaultIsRead', async () => {
  const d = dir();
  assert.equal(notice.mayAsk(d, '0.5.9'), false, 'nothing saved: nothing to read');
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouter: 'x' }));
  assert.equal(notice.mayAsk(d, '0.5.9'), true, 'never recorded: an older version, so it may ask');
  const shown = [];
  class FakeWindow {
    constructor(o) { this.o = o; this.destroyed = false; shown.push(this); }
    async loadURL(u) { this.url = u; }
    show() { this.visible = true; }
    isDestroyed() { return this.destroyed; }
    destroy() { this.destroyed = true; }
  }
  const screen = { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 1512, height: 944 } }) };
  const n = await notice.showIfNeeded({ BrowserWindow: FakeWindow, screen, dataDir: d, version: '0.5.9' });
  assert.equal(n.shown, true);
  assert.equal(shown.length, 1);
  assert.ok(shown[0].visible, 'on screen before the Keychain is touched');
  assert.ok(decodeURIComponent(shown[0].url).includes('Always Allow'));
  assert.equal(shown[0].o.y, 24, 'at the top, not over macOS\'s dialog');
  n.done(true);
  assert.ok(shown[0].destroyed);
  assert.equal(notice.mayAsk(d, '0.5.9'), false, 'the same version again: no notice');
  assert.equal(notice.mayAsk(d, '0.5.10'), true, 'the next version: again');
});

test('whenTheKeysCouldntBeReadTheNextStartExplainsItAgain', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ openrouter: 'x' }));
  class W { async loadURL() {} show() {} isDestroyed() { return false; } destroy() {} }
  const n = await notice.showIfNeeded({ BrowserWindow: W, dataDir: d, version: '0.5.9' });
  n.done(false);
  assert.equal(notice.mayAsk(d, '0.5.9'), true);
});

test('aFailingWindowDoesntStopTheStart', async () => {
  const d = dir();
  fs.writeFileSync(path.join(d, 'vault.json'), JSON.stringify({ a: 'x' }));
  class Broken { constructor() { throw new Error('no display'); } }
  const n = await notice.showIfNeeded({ BrowserWindow: Broken, dataDir: d, version: '1' });
  assert.equal(n.shown, true);
  n.done(true);
  assert.equal(notice.mayAsk(d, '1'), false);
});
