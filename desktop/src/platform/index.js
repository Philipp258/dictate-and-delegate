'use strict';
// Everything that differs between macOS, Windows and Linux, behind one interface; the rest of the
// app asks here and never looks at process.platform. One file per system: mac.js, windows.js,
// linux.js. What a system can't do isn't an exception: the answer says so in a plain sentence.
//
//   caps()        what works here: { shortcut, insert, replace, systemSound, keys, update, autostart,
//                 floatingWindow, tray }, each { ok, how, why, fix: null | { label, run() } }
//   shortcuts     register(name, accelerator, onPress) → { ok, error }, unregisterAll(), suspend(on) → [{ name, error }] that didn't come back,
//                 readable(accelerator), check(accelerator) → '' or why not, defaults { dictate, call },
//                 command(name): what to put into the desktop's own keyboard settings, or null
//   ready()       looks what this desktop offers (Wayland); before caps() and the shortcuts
//   insert(text, { method: 'paste' | 'direct', log }) → { how: 'inserted' | 'pasted' | 'copied', why, say }
//   replace(old, text, opts) → as insert(), or null: it isn't there any more (insert at the cursor instead)
//   focus         mine(), giveBack(hide): the app you were typing in has the keyboard again
//   floating      options for the small window's BrowserWindow, prepare(win) → what was done
//   permissions() → { microphone, accessibility, systemSound, screen (Mac only: for screenshots) }: 'granted' | 'denied' | 'not-determined' | 'unknown'
//   askMicrophone(), askInsert(), openSettings(kind)
//   systemSound() → { ok, why, … } what the audio window has to do (main/audio-bridge.js)
//   vault(dir, opts) → the keys (get, set, …); vault.how() says how they are kept
//   updating()    → main/updater.js's swap: how another version takes this one's place
//   autostart     get(), set(on) → { ok, error }, started(): did the system start the app at login
//   tray({ icon, tip, menu, onClick }) → { ok, why, tray }
//   closing()     what closing the window means here, the sentence that is said once
//   computer      "this Mac" | "this computer"; system: "macOS 15.1"

const { wordsOf } = require('./accelerator');

const FILES = { darwin: './mac', win32: './windows', linux: './linux' };

/** Never throws for something this system can't: the reason comes back instead. */
function honest(value, log, unable) {
  const failed = (e) => {
    log(`platform: ${e && e.stack ? e.stack : e}`);
    return unable(e);
  };
  try {
    const r = value();
    return r && typeof r.then === 'function' ? r.catch(failed) : r;
  } catch (e) {
    return failed(e);
  }
}

function create({ platform = process.platform, log = () => {}, flavor = require('../main/flavor'), ...rest } = {}) {
  const file = FILES[platform];
  if (!file) throw new Error('There is no version of this app for ' + platform + '.');
  return wrap(require(file).create({ log, flavor, ...rest }), { platform, log });
}

/** One system's part, made safe to ask: see honest(). */
function wrap(sys, { platform, log }) {
  const keys = sys.shortcuts;
  const cannot = (what) => (e) => ({ ok: false, error: `${what} (${(e && e.message) || e})` });
  return {
    ...sys,
    platform,
    ready: () => honest(() => (sys.ready ? sys.ready() : undefined), log, () => {}),
    caps: () => sys.caps(),
    shortcuts: {
      defaults: keys.defaults,
      check: (accelerator) => keys.check(accelerator),
      unregisterAll: () => keys.unregisterAll(),
      suspend: (on) => keys.suspend(on),
      command: (name) => keys.command(name),
      readable: (accelerator) => wordsOf(accelerator, platform),
      register: (name, accelerator, onPress) => honest(() => keys.register(name, accelerator, onPress), log, cannot("The shortcut couldn't be set")),
    },
    insert: (text, opts = {}) =>
      honest(() => sys.insert(text, { log, ...opts }), log, async (e) => {
        // What was dictated is never lost over it: it's on the clipboard.
        await sys.copy(text);
        return { how: 'copied', why: 'failed', say: `Copied: inserting failed (${(e && e.message) || e}).` };
      }),
    // Not found, or it can't be told: the caller inserts at the cursor.
    replace: (old, text, opts = {}) => honest(() => sys.replace(old, text, { log, ...opts }), log, () => null),
    openSettings: (kind) => honest(() => sys.openSettings(kind), log, cannot("The settings couldn't be opened")),
    autostart: { ...sys.autostart, set: (on) => honest(() => sys.autostart.set(on), log, cannot("That couldn't be changed")) },
    tray: (opts) => honest(() => sys.tray(opts), log, (e) => ({ ok: false, tray: null, why: `There is no icon beside the clock (${(e && e.message) || e}).` })),
  };
}

module.exports = { create, wrap };
