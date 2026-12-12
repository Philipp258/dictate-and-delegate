'use strict';
// The first start of a new version: macOS asks once (its own password dialog) whether this build
// may read the app's Keychain item ("Dictate & Delegate Safe Storage"), and the app can't do
// anything until that's answered: the vault is read synchronously at start (see secrets.js). So
// that wait is never silent, a small window says what's happening before the Keychain is touched,
// and closes once it's answered. Later starts of the same version don't ask and show nothing.
//
// 12 December 2026: 0.5.8 sat 100 s on that dialog after an install; Philipp saw a dead app
// ("nothing works, cant press shortcut").

const fs = require('fs');
const path = require('path');

const FILE = 'started-version.txt';

/** Whether this start may make macOS ask: saved keys exist and this version hasn't started before. */
function mayAsk(dataDir, version) {
  let sealed = {};
  try {
    sealed = JSON.parse(fs.readFileSync(path.join(dataDir, 'vault.json'), 'utf8'));
  } catch {
    return false; // Nothing saved yet: nothing to read, macOS doesn't ask.
  }
  if (!sealed || !Object.keys(sealed).length) return false;
  let last = '';
  try {
    last = fs.readFileSync(path.join(dataDir, FILE), 'utf8').trim();
  } catch {
    /* Never recorded: a version from before this check, so it may ask. */
  }
  return last !== version;
}

/** Recorded once the vault was read: the next start of this version shows no notice. */
function started(dataDir, version) {
  try {
    fs.writeFileSync(path.join(dataDir, FILE), version + '\n');
  } catch {
    /* Only means the notice shows once more. */
  }
}

function page(version) {
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);
  return `<!doctype html><meta charset="utf-8"><title>Dictate &amp; Delegate</title>
<body style="font:14px -apple-system,system-ui,sans-serif;margin:22px;color:#1d1d1f;background:#fff">
<h2 style="font-size:16px;margin:0 0 10px">Waiting for macOS Keychain access</h2>
<p style="margin:0 0 8px">Dictate &amp; Delegate ${esc(version)} is starting for the first time. macOS asks once whether this version may use its saved keys (&ldquo;Dictate &amp; Delegate Safe Storage&rdquo;).</p>
<p style="margin:0 0 8px"><b>Enter your Mac password and click Always Allow.</b> Until then the app can't start: the shortcut, the panel and calls don't work yet.</p>
<p style="margin:0;color:#6e6e73;font-size:12px">The dialog may be behind other windows. This window closes by itself once it's answered.</p>
</body>`;
}

/**
 * Shows the notice if this start may ask, and resolves once it's on screen (painted before the
 * Keychain call blocks the main process). Returns done(vault), to call after the vault was read.
 */
async function showIfNeeded({ BrowserWindow, screen, dataDir, version, now = () => Date.now(), skip = false }) {
  if (skip || !mayAsk(dataDir, version)) return { shown: false, done: (ok = true) => ok && started(dataDir, version) };
  const since = now();
  let win = null;
  try {
    // At the top of the screen, so it doesn't cover macOS's own dialog in the middle.
    const area = screen ? screen.getPrimaryDisplay().workArea : null;
    const at = area ? { x: Math.round(area.x + (area.width - 460) / 2), y: area.y + 24 } : {};
    win = new BrowserWindow({ ...at, width: 460, height: 250, resizable: false, minimizable: false, maximizable: false, fullscreenable: false, alwaysOnTop: true, show: false, title: 'Dictate & Delegate', webPreferences: { javascript: false } });
    await win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(page(version)));
    win.show();
    // A moment to paint: the Keychain call that follows blocks this process.
    await new Promise((r) => setTimeout(r, 300));
  } catch {
    /* The notice is a help; the start goes on without it. */
  }
  return {
    shown: true,
    done: (ok = true) => {
      try {
        if (win && !win.isDestroyed()) win.destroy();
      } catch {}
      if (ok) started(dataDir, version); // Not readable: the next start explains it again.
      return Math.round((now() - since) / 1000);
    },
  };
}

module.exports = { mayAsk, started, showIfNeeded, FILE };
