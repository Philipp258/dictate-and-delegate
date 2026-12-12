'use strict';
// The first start of a version without the Keychain (0.5.9 on) moves the keys that older versions
// kept encrypted with it (see secrets.js). Reading them makes macOS ask one last time (its own
// password dialog), and the app can't do anything until that's answered: the read is synchronous.
// So that wait is never silent, a small window says what's happening before the Keychain is
// touched, and closes once it's answered.
//
// 12 December 2026: 0.5.8 sat 100 s on that dialog after an install; Philipp saw a dead app
// ("nothing works, cant press shortcut").

const fs = require('fs');
const path = require('path');
const { PLAIN, OLD } = require('./secrets');

/** Whether this start moves keys out of the Keychain (so macOS asks). */
function mayAsk(dataDir) {
  if (fs.existsSync(path.join(dataDir, PLAIN))) return false;
  try {
    const sealed = JSON.parse(fs.readFileSync(path.join(dataDir, OLD), 'utf8'));
    return !!sealed && Object.keys(sealed).length > 0;
  } catch {
    return false;
  }
}

function page(version) {
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);
  return `<!doctype html><meta charset="utf-8"><title>Dictate &amp; Delegate</title>
<body style="font:14px -apple-system,system-ui,sans-serif;margin:22px;color:#1d1d1f;background:#fff">
<h2 style="font-size:16px;margin:0 0 10px">Waiting for macOS Keychain access, one last time</h2>
<p style="margin:0 0 8px">Dictate &amp; Delegate ${esc(version)} no longer keeps your keys in the Keychain. To move them out, macOS asks once more for your Mac password (&ldquo;Dictate &amp; Delegate Safe Storage&rdquo;): <b>enter it and click Allow.</b></p>
<p style="margin:0 0 8px">Until then the app can't start: the shortcut, the panel and calls don't work yet, and macOS may call it &ldquo;not responding&rdquo;. Don't open the app a second time meanwhile.</p>
<p style="margin:0;color:#6e6e73;font-size:12px">The dialog may be behind other windows. If you click Deny, the app starts without your keys and says which ones to enter again.</p>
</body>`;
}

/**
 * Shows the notice if this start moves keys, and resolves once it's on screen (painted before the
 * Keychain call blocks the main process). done() closes it.
 */
async function showIfNeeded({ BrowserWindow, screen, dataDir, version, skip = false }) {
  if (skip || !mayAsk(dataDir)) return { shown: false, done: () => {} };
  let win = null;
  try {
    // At the top of the screen, so it doesn't cover macOS's own dialog in the middle.
    const area = screen ? screen.getPrimaryDisplay().workArea : null;
    const at = area ? { x: Math.round(area.x + (area.width - 480) / 2), y: area.y + 24 } : {};
    win = new BrowserWindow({ ...at, width: 480, height: 270, resizable: false, minimizable: false, maximizable: false, fullscreenable: false, alwaysOnTop: true, show: false, title: 'Dictate & Delegate', webPreferences: { javascript: false } });
    const shown = new Promise((r) => win.once('ready-to-show', r));
    await win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(page(version)));
    await Promise.race([shown, new Promise((r) => setTimeout(r, 1000))]);
    win.showInactive ? win.showInactive() : win.show();
    // A moment to paint: the Keychain call that follows blocks this process.
    await new Promise((r) => setTimeout(r, 300));
  } catch {
    /* The notice is a help; the start goes on without it. */
  }
  return {
    shown: true,
    done: () => {
      try {
        if (win && !win.isDestroyed()) win.destroy();
      } catch {}
    },
  };
}

module.exports = { mayAsk, showIfNeeded };
