'use strict';
// macOS. Insert, the keys and the native calls are what the Mac app always had (src/main/insert.js,
// secrets.js, macos-native.js): unchanged, so what you allowed the app stays allowed.

const { app, shell, clipboard, globalShortcut, systemPreferences, Tray, Menu, nativeImage } = require('electron');
const insertion = require('./mac-insert');
const nativeMac = require('./mac-native');
const { FileVault } = require('../main/secrets');
const { giveFocusBack } = require('../core/activation');
const { sleep } = require('../core/util');
const { problemOf, wordsOf } = require('./accelerator');
const { Shortcuts } = require('./shortcuts');

const PANES = {
  microphone: 'com.apple.preference.security?Privacy_Microphone',
  accessibility: 'com.apple.preference.security?Privacy_Accessibility',
  systemSound: 'com.apple.preference.security?Privacy_ScreenCapture',
  notifications: 'com.apple.preference.notifications',
  autostart: 'com.apple.LoginItems-Settings.extension',
};
const YES = (how) => ({ ok: true, how, why: '', fix: null });

function create({ log, flavor }) {
  const release = process.getSystemVersion();
  const version = release.split('.').map(Number);
  const name = flavor.name;
  const shortcuts = new Shortcuts({
    globalShortcut,
    log,
    problem: (a) => problemOf(a, 'darwin'),
    taken: (a) => `${wordsOf(a, 'darwin')} couldn't be set: another app uses it, or macOS doesn't allow it.`,
    // Beside the published app, the beta has no shortcuts of its own.
    defaults: { dictate: flavor.hotkey, call: flavor.callHotkey },
  });
  const media = (kind) => {
    try {
      return systemPreferences.getMediaAccessStatus(kind);
    } catch {
      return 'unknown';
    }
  };
  const openSettings = async (kind) => {
    await shell.openExternal('x-apple.systempreferences:' + (PANES[kind] || PANES.notifications));
    return { ok: true };
  };

  async function insert(text, opts) {
    const r = await insertion.insert(text, opts);
    if (r.how !== 'copied') return r;
    return { ...r, say: r.why === 'accessibility' ? `Copied: ${name} needs the Accessibility permission to type into other apps. Paste with ⌘V.` : 'Copied: paste with ⌘V.' };
  }

  return {
    computer: 'this Mac',
    system: 'macOS ' + release,
    shortcuts,
    insert,
    replace: (old, text, opts) => insertion.replace(old, text, opts),
    copy: (text) => clipboard.writeText(text),

    caps() {
      const allowed = insertion.accessibility(false);
      const insertCap = allowed
        ? YES('⌘V, and what was on the clipboard is put back')
        : { ok: false, how: 'copy', why: `macOS doesn't let ${name} type into other apps yet: text is copied instead.`, fix: { label: 'Allow it in System Settings', run: () => (insertion.accessibility(true), openSettings('accessibility')) } };
      return {
        shortcut: YES('macOS'),
        insert: insertCap,
        replace: insertCap,
        // Chromium's way to the Mac's sound needs Core Audio taps, which came with macOS 14.2.
        systemSound:
          version[0] > 14 || (version[0] === 14 && version[1] >= 2)
            ? YES('Core Audio')
            : { ok: false, how: '', why: `macOS ${release} doesn't let apps record what the Mac plays (that came with 14.2).`, fix: null },
        keys: YES('a file only your macOS user can read'),
        update: YES('by itself, when you click Update'),
        autostart: YES('a login item'),
        floatingWindow: YES('on top, never takes the keyboard'),
        tray: YES('the menu bar'),
      };
    },

    focus: {
      mine: () => {
        const mac = nativeMac.load();
        return mac ? mac.appActive() : false;
      },
      giveBack: (hide = () => app.hide()) => giveFocusBack({ mac: nativeMac.load(), hide, sleep }),
    },
    floating: {
      options: { type: 'panel', focusable: false, acceptFirstMouse: true },
      prepare(win) {
        win.setAlwaysOnTop(true, 'floating');
        win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true, skipTransformProcessType: true });
        const mac = nativeMac.load();
        return mac ? mac.preventActivation(win.getNativeWindowHandle()) : 'native calls not available: ' + nativeMac.loadError;
      },
    },

    permissions: () => ({ microphone: media('microphone'), accessibility: insertion.accessibility(false) ? 'granted' : 'denied', systemSound: 'unknown', screen: media('screen') }),
    askMicrophone: () => systemPreferences.askForMediaAccess('microphone'),
    askInsert: () => insertion.accessibility(true),
    openSettings,

    systemSound: () => ({ ok: true, by: 'display', video: 'screen', name: "the Mac's sound" }),
    vault: (dir, opts) => Object.assign(new FileVault(dir, opts), { how: () => ({ protected: false, say: 'Your keys are in a file only your macOS user can read.' }) }),

    updating: () => null, // As it always was: main/updater.js.
    autostart: {
      get: () => app.getLoginItemSettings().openAtLogin,
      set(on) {
        app.setLoginItemSettings({ openAtLogin: !!on });
        const s = app.getLoginItemSettings();
        if (s.status === 'requires-approval') return { ok: false, error: 'macOS asks you to allow it: System Settings → General → Login Items.' };
        return s.openAtLogin === !!on ? { ok: true } : { ok: false, error: `macOS didn't change it${s.status ? ' (' + s.status + ')' : ''}.` };
      },
      started: () => app.getLoginItemSettings().wasOpenedAtLogin,
    },
    tray({ icon, tip = name, menu, onClick }) {
      const image = nativeImage.createFromPath(icon);
      image.setTemplateImage(true);
      const tray = new Tray(image);
      tray.setToolTip(tip);
      if (menu) tray.setContextMenu(Menu.buildFromTemplate(menu));
      if (onClick) tray.on('click', onClick);
      return { ok: true, why: '', tray };
    },
    closing: () => `${name} goes on without its window: the shortcut works, and a click on its icon in the Dock or the menu bar opens it again. ⌘Q quits it.`,
  };
}

module.exports = { create, PANES };
