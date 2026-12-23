'use strict';
// End to end in the real app (headless on Linux): a click on the floating panel activates
// the app on macOS, and that must not open the window.
// A Dock click (an activation with nothing clicked before) still opens the window.
// Run: scripts/e2e.sh focus

const assert = require('assert/strict');
const { app } = require('electron');
const { waitFor, sleep } = require('../../src/core/util');

module.exports = async function (dd) {
  const noWindow = (why) => assert.ok(!dd.mainWindow(), why);
  noWindow('no window at the start');
  dd.ctx.prefs.set('windowLog', true); // The opt-in window log records what follows.

  // The cursor on the panel (and a click on it), then the activation that click causes on macOS.
  const panel = dd.panel();
  await waitFor(() => !panel.webContents.isLoading(), 10000, 'panel loaded');
  await panel.webContents.executeJavaScript("window.dd.send('panel:action', 'touch')");
  await sleep(100);
  app.emit('activate', {}, false);
  await sleep(600);
  noWindow('a click on the panel opens no window');

  // A Dock click, with nothing clicked before: the window opens.
  dd.activation.until = 0;
  app.emit('activate', {}, false);
  await waitFor(() => !!dd.mainWindow(), 5000, 'a Dock click opens the window');

  // The window log says what happened and which code opened the window.
  const log = dd.ctx.windowLog.read();
  for (const line of ['panel: cursor on it', 'macOS: activate (Dock click or reopen)', 'activate: window stays closed', 'main window: open (home) | openMain src/main/main.js:'])
    assert.ok(log.includes(line), line + ' in:\n' + log);
  assert.equal(log.split('activate: window stays closed').length - 1, 1, log);
};
