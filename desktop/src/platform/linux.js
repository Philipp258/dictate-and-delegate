'use strict';
// Linux, on X11 and on Wayland desktops.

const { app, shell, clipboard, globalShortcut, Tray, Menu, nativeImage } = require('electron');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');
const { X11 } = require('./x11');
const { SealedVault } = require('./sealed-vault');
const updating = require('./updating');
const { keepEntry } = require('./desktop-entry');
const { problemOf, wordsOf } = require('./accelerator');
const { Shortcuts } = require('./shortcuts');
const { Portal, KEY } = require('./portal');
const { Lent } = require('./lent');
const { SerialQueue, sleep } = require('../core/util');

const HELD_MS = 1500;
const YES = (how, why = '') => ({ ok: true, how, why, fix: null });

/** The desktop: 'gnome' | 'kde' | 'hyprland' | 'sway' | 'xfce' | 'cinnamon' | … or ''. */
function desktopOf(env = process.env) {
  const d = String(env.XDG_CURRENT_DESKTOP || env.XDG_SESSION_DESKTOP || env.DESKTOP_SESSION || '').toLowerCase();
  for (const [k, names] of Object.entries({ gnome: ['gnome', 'unity', 'ubuntu'], kde: ['kde', 'plasma'], hyprland: ['hyprland'], sway: ['sway'], xfce: ['xfce'], cinnamon: ['cinnamon'], mate: ['mate'], cosmic: ['cosmic'], budgie: ['budgie'], lxqt: ['lxqt'] }))
    if (names.some((n) => d.includes(n))) return k;
  return d.split(':')[0];
}

const waylandSession = (env = process.env) => !!env.WAYLAND_DISPLAY || env.XDG_SESSION_TYPE === 'wayland';

/** How this copy came: 'appimage' | 'deb' | 'rpm' | 'folder'. The packages leave a file saying so. */
function packageOf(env = process.env, dir = path.dirname(process.execPath)) {
  if (env.APPIMAGE) return 'appimage';
  try {
    return fs.readFileSync(path.join(dir, 'resources', 'package-type'), 'utf8').trim() || 'folder';
  } catch {
    return 'folder';
  }
}

/** Where a desktop's own keyboard settings are, as a way to click. */
const KEYBOARD_SETTINGS = {
  gnome: 'Settings → Keyboard → View and Customize Shortcuts → Custom Shortcuts → +',
  kde: 'System Settings → Keyboard → Shortcuts → Add New → Command or Script',
  cinnamon: 'System Settings → Keyboard → Shortcuts → Custom Shortcuts → Add custom shortcut',
  xfce: 'Settings → Keyboard → Application Shortcuts → Add',
  mate: 'Control Center → Keyboard Shortcuts → Add',
  cosmic: 'Settings → Input Devices → Keyboard → Keyboard shortcuts → Custom → Add',
  budgie: 'Budgie Control Center → Keyboard → Custom Shortcuts → +',
  lxqt: 'LXQt Configuration → Shortcut Keys → Add',
};

/** Shortcuts through the desktop's portal, which wants all of them at once and answers later. */
class PortalShortcuts {
  constructor({ portal, log }) {
    Object.assign(this, { portal, log, set: new Map(), error: '', timer: null, has: '' });
  }

  register(accelerator, press, name) {
    this.set.set(accelerator, { press, name });
    return this.soon();
  }

  unregister(accelerator) {
    this.set.delete(accelerator);
    this.soon();
  }

  /** Once all of them are there. */
  soon() {
    clearTimeout(this.timer);
    this.timer = setTimeout(() => this.bind(), 300);
    return true;
  }

  async bind() {
    clearTimeout(this.timer);
    const all = [...this.set].map(([accelerator, { name }]) => ({ id: name, accelerator, description: { dictate: 'Start or stop a recording', call: 'Talk with your assistant', insert: 'Insert the text' }[name] || name }));
    const now = JSON.stringify(all);
    // None: off while another one is typed. Presses are passed over then, and nothing is asked anew.
    if (!all.length || (now === this.has && !this.error)) return { ok: true };
    this.has = now;
    try {
      // The same names each time: under them the desktop keeps what you set there.
      const says = await this.portal.shortcuts(all, (id) => {
        for (const s of this.set.values()) if (s.name === id) s.press();
      });
      this.error = '';
      this.log(`shortcut: set through the desktop: ${JSON.stringify(says)}`);
      return { ok: true };
    } catch (e) {
      this.error = e.message;
      this.log(`shortcut: the desktop didn't set it: ${e.message}`);
      return { ok: false, error: `The desktop didn't set it: ${e.message}.` };
    }
  }
}

function create({ log, flavor }) {
  const name = flavor.name;
  const desktop = desktopOf();
  const wayland = waylandSession();
  /** The launcher starts it as an X11 program there: only those can keep a window on top. */
  const xwayland = wayland && !!process.env.DISPLAY && app.commandLine.getSwitchValue('ozone-platform') === 'x11';
  const queue = new SerialQueue();
  const packaged = packageOf();
  /** What starts the app: the AppImage (not the folder it is mounted at while it runs), or the launcher beside the program. */
  const program = process.env.APPIMAGE || process.env.DD_LAUNCHER || process.execPath;

  let x = null;
  async function display() {
    if (!x || x.dead) x = await X11.open();
    return x;
  }

  const command = (what) => {
    const cmd = `${/^[\w./-]+$/.test(program) ? program : `"${program}"`} --${{ call: 'call', insert: 'insert' }[what] || 'toggle'}`;
    const lines = { sway: `bindsym Mod4+Shift+d exec ${cmd}  (in ~/.config/sway/config)`, hyprland: `bind = SUPER SHIFT, D, exec, ${cmd}  (in ~/.config/hypr/hyprland.conf)` };
    return { command: cmd, where: KEYBOARD_SETTINGS[desktop] || (lines[desktop] ? `Put this line into its settings: ${lines[desktop]}` : "Your desktop's keyboard settings: a shortcut that runs a command") };
  };

  const appId = 'app.driftdictation' + (flavor.beta ? '.beta' : '');
  const portal = wayland ? new Portal({ appId, log }) : null;
  /** What the desktop's portals can do here, known once ready() has looked. */
  let can = { shortcuts: false, typing: false };
  /** GNOME 48 has the portal for shortcuts, but asks anew at every start of the app: set by hand it's once. */
  const gnome = ['gnome', 'budgie'].includes(desktop);
  const bound = wayland ? new PortalShortcuts({ portal, log }) : null;

  const shortcuts = new Shortcuts({
    globalShortcut: { register: (a, press, what) => (wayland ? bound.register(a, press, what) : globalShortcut.register(a, press)), unregister: (a) => (wayland ? bound.unregister(a) : globalShortcut.unregister(a)) },
    log,
    problem: (a) => problemOf(a, 'linux'),
    taken: (a) => `${wordsOf(a, 'linux')} couldn't be set: the desktop or another program uses it. Choose another one.`,
    unavailable: () => (wayland && !can.shortcuts ? "This desktop doesn't let the app set a shortcut itself (Wayland). Set it in the desktop's keyboard settings: the command is below." : ''),
    // As on Windows: Ctrl+Shift+Space belongs to editors and 1Password, Ctrl+Alt+D and Super+D to desktops.
    defaults: flavor.beta ? { dictate: '', call: '' } : { dictate: 'Super+Shift+D', call: 'Super+Control+Shift+D' },
  });
  shortcuts.command = (what) => (wayland && (!can.shortcuts || bound.error) ? command(what) : null);

  /** Everything on a clipboard, to put it back: ClipboardItems whose contents have been read. */
  async function save(board) {
    const items = [];
    for (const item of await board.read()) {
      const parts = {};
      for (const type of item.types) parts[type] = await item.getType(type);
      if (item.types.length) items.push(new (require('electron').ClipboardItem)(parts));
    }
    return items;
  }

  // On both the clipboard and the selection (what the middle mouse button pastes). Writing the
  // clipboard also writes the selection, so that one always comes last.
  const boards = [clipboard, clipboard.selection];
  const lent = new Lent(
    {
      async take() {
        const saved = [];
        for (const b of boards) saved.push(await save(b));
        return saved;
      },
      async put(text) {
        for (const b of boards) await b.writeText(text);
        return text;
      },
      ours: async (text) => (await clipboard.readText()) === text,
      async back(saved, _say, text) {
        const selected = await clipboard.selection.readText().catch(() => '');
        if (selected !== text) saved[1] = await save(clipboard.selection);
        for (const [i, b] of boards.entries()) {
          if (saved[i].length) await b.write(saved[i]);
          else b.clear();
        }
      },
    },
    { log },
  );

  const copied = async (text, why, say, log) => {
    lent.keep();
    await clipboard.writeText(text);
    log(`insert: copied instead (${why})`);
    return { how: 'copied', why, say };
  };

  // ------------------------------------------------------------- Wayland: typing with your consent
  /** The desktop's yes, kept as a token that is good for one time and answered with the next. */
  const consentFile = path.join(app.getPath('userData'), 'typing-consent.json');
  const consent = () => {
    try {
      return JSON.parse(fs.readFileSync(consentFile, 'utf8')).token || '';
    } catch {
      return '';
    }
  };
  function keepConsent(token) {
    if (token) fs.writeFileSync(consentFile, JSON.stringify({ token }), { mode: 0o600 });
    else fs.rmSync(consentFile, { force: true });
  }

  /** Asks the desktop's question, once; from then on it inserts. */
  async function askTyping() {
    try {
      const t = await portal.typing(consent());
      keepConsent(t.token);
      await t.close();
      return t.token ? { ok: true } : { ok: false, error: "Your desktop allowed it only for this once. Tick “remember” (or “allow restoring”) in its question." };
    } catch (e) {
      if (e.refused) keepConsent('');
      return { ok: false, error: e.refused ? 'Not allowed. Text is copied instead.' : `Your desktop couldn't be asked: ${e.message}.` };
    }
  }

  async function throughPortal(text, say) {
    const plain = (why, more = '') => copied(text, why, `Copied${more}. Paste with Ctrl+V.`, say);
    if (!can.typing) return plain('wayland', ": this desktop (Wayland) doesn't let the app type into other programs");
    if (!consent()) return plain('not-allowed', '. To have it inserted by itself, allow it once in Settings → Permissions');
    let t;
    try {
      t = await portal.typing(consent());
      keepConsent(t.token);
    } catch (e) {
      if (e.refused) keepConsent('');
      return plain('refused', `: the desktop didn't let the app type (${e.message})`);
    }
    try {
      await lent.lend(text, say);
      await sleep(120); // The desktop hands the clipboard on to its own programs.
      await t.press(KEY.shift, KEY.insert);
      lent.pressed();
      say('insert: pressed Shift+Insert through the desktop portal');
      return { how: 'pasted' };
    } catch (e) {
      return plain('blocked', `: the key press failed (${e.message})`);
    } finally {
      setTimeout(() => t.close(), 500);
    }
  }

  function insert(text, { log: say = log } = {}) {
    return queue.run(async () => {
      if (wayland) return throughPortal(text, say);
      let server, keys;
      try {
        server = await display();
        keys = await server.keys();
      } catch (e) {
        return copied(text, 'unavailable', `Copied: the X server couldn't be asked to paste (${e.message}). Paste with Ctrl+V.`, say);
      }
      for (const until = Date.now() + HELD_MS; Date.now() < until && (await server.held(keys)).length; ) await sleep(20);
      const still = await server.held(keys);
      if (still.length) await server.press(still.map((c) => [c, false]));
      const front = await server.front();
      if (!front.window) return copied(text, 'no-window', 'Copied: no window has the keyboard. Paste with Ctrl+V.', say);
      // Shift+Insert pastes everywhere: programs take the clipboard, terminals the selection (or the
      // clipboard). So the text is on both for a while.
      await lent.lend(text, say);
      try {
        await server.chord(['Shift_L', 'Insert'], keys);
      } catch (e) {
        lent.keep();
        return { how: 'copied', why: 'blocked', say: `Copied: the key press failed (${e.message}). Paste with Ctrl+V.` };
      }
      lent.pressed();
      say(`insert: pressed Shift+Insert (${front.cls || 'unknown program'})`);
      return { how: 'pasted' };
    });
  }

  const run = (cmd, args) => new Promise((resolve) => execFile(cmd, args, { timeout: 5000 }, (e) => resolve(!e || e.killed)));
  async function openSettings(kind) {
    const pages = {
      gnome: ['gnome-control-center', { microphone: 'sound', systemSound: 'sound', shortcut: 'keyboard', notifications: 'notifications', autostart: 'applications' }[kind]],
      kde: ['systemsettings', { microphone: 'kcm_pulseaudio', systemSound: 'kcm_pulseaudio', shortcut: 'kcm_keys', notifications: 'kcm_notifications', autostart: 'kcm_autostart' }[kind]],
      cinnamon: ['cinnamon-settings', { microphone: 'sound', systemSound: 'sound', shortcut: 'keyboard', notifications: 'notifications', autostart: 'startup' }[kind]],
      xfce: [{ microphone: 'pavucontrol', systemSound: 'pavucontrol', shortcut: 'xfce4-keyboard-settings' }[kind] || 'xfce4-settings-manager'],
      mate: [{ microphone: 'mate-volume-control', systemSound: 'mate-volume-control', shortcut: 'mate-keybinding-properties' }[kind] || 'mate-control-center'],
    }[desktop];
    if (pages && (await run(pages[0], pages.slice(1).filter(Boolean)))) return { ok: true };
    return { ok: false, error: "The app doesn't know how to open this desktop's settings. Open them yourself." };
  }

  /** The desktop's keyring, as Electron found it: '' when keys would only be hidden, not protected. */
  function keyring() {
    const { safeStorage } = require('electron');
    const by = safeStorage.getSelectedStorageBackend();
    if (/^kwallet/.test(by)) return 'KWallet';
    return by === 'gnome_libsecret' ? 'the desktop’s keyring' : '';
  }

  const startFile = path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'), 'autostart', flavor.scheme + '.desktop');

  return {
    computer: 'this computer',
    system: linuxName(),
    desktop,
    wayland,
    packaged,
    shortcuts,
    insert,
    // Only the program itself knows what is in its text field, and Linux programs mostly don't say.
    replace: () => null,
    copy: (text) => (lent.keep(), clipboard.writeText(text)),

    /** Looks once what this desktop offers; before the shortcuts are set. */
    async ready() {
      if (app.isPackaged && ['appimage', 'folder'].includes(packaged)) {
        const wrote = keepEntry({ id: appId, name, exec: program, icon: path.join(path.dirname(process.execPath), 'icon.png'), scheme: flavor.scheme, log });
        if (wrote && wayland) await sleep(1500); // The desktop has to see it before it is asked.
      }
      if (!wayland) return;
      can = await Promise.race([portal.look().then((c) => ({ ...c, shortcuts: c.shortcuts && !gnome })), sleep(3000).then(() => (log('portal: no answer after 3 s'), can))]);
    },

    caps() {
      const w = "This desktop uses Wayland, which doesn't let the app ";
      const settings = { label: 'Open the keyboard settings', run: () => openSettings('shortcut') };
      const typing = consent()
        ? YES('through the desktop, as you allowed', 'What was on the clipboard is put back.')
        : { ok: false, how: 'copy', why: 'Text is copied; paste it with Ctrl+V. Your desktop can let the app insert it: it asks you once, and calls it remote control' + (gnome ? ': switch on “Allow Remote Interaction”, then “Share”.' : '.'), fix: { label: 'Allow inserting', run: askTyping } };
      return {
        shortcut: !wayland
          ? YES('X11')
          : can.shortcuts && !bound.error
            ? YES('through the desktop', 'Your desktop may ask once, and you can change the keys in its keyboard settings.')
            : { ok: false, how: 'command', why: bound.error ? `The desktop didn't set it: ${bound.error}. Set it yourself, in its keyboard settings.` : w + "set a shortcut itself. Set it once in the desktop's keyboard settings.", fix: bound.error ? { label: 'Ask again', run: () => bound.bind() } : settings },
        insert: !wayland ? YES('Shift+Insert, and what was on the clipboard is put back') : can.typing ? typing : { ok: false, how: 'copy', why: w + 'type into other programs: text is copied, paste it with Ctrl+V.', fix: null },
        replace: { ok: false, how: '', why: "On Linux, programs don't say what is in their text field: refined text goes to the cursor.", fix: null },
        systemSound: YES('PulseAudio or PipeWire'),
        keys: keyring() ? YES('encrypted by ' + keyring()) : { ok: true, how: 'a file only your user can read', why: "This desktop has no keyring the app can use: other programs you run could read the file.", fix: null },
        update: ['deb', 'rpm'].includes(packaged) ? YES('the new package is installed when you click Update; Linux asks for your password') : YES('by itself, when you click Update'),
        autostart: YES('the autostart folder'),
        floatingWindow: wayland && !xwayland ? { ok: true, how: 'a window', why: "Wayland doesn't let the app keep its small window on top or remember where it was.", fix: null } : YES('on top, never takes the keyboard'),
        tray: YES('where the desktop shows such icons', desktop === 'gnome' ? "GNOME shows icons in its top bar only with the extension AppIndicator (Ubuntu has it)." : ''),
      };
    },

    focus: {
      mine: () => !!require('electron').BrowserWindow.getFocusedWindow(),
      async giveBack(hide) {
        const { BrowserWindow } = require('electron');
        const w = BrowserWindow.getFocusedWindow();
        if (!w) return 'not-active';
        if (hide) hide();
        else w.minimize();
        for (let waited = 0; BrowserWindow.getFocusedWindow() && waited < 1000; waited += 25) await sleep(25);
        await sleep(150);
        return BrowserWindow.getFocusedWindow() ? 'still-active' : 'hidden';
      },
    },
    floating: {
      options: { type: 'toolbar', focusable: false, skipTaskbar: true },
      prepare(win) {
        win.setAlwaysOnTop(true, 'floating');
        win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
        return 'not focusable, on top, on every workspace';
      },
    },

    // Linux asks programs outside a sandbox for nothing here.
    permissions: () => ({ microphone: 'granted', accessibility: wayland ? 'denied' : 'granted', systemSound: 'granted' }),
    askMicrophone: async () => true,
    askInsert: () => !wayland,
    openSettings,

    systemSound: () => ({ ok: true, by: 'display', video: 'self', name: "the computer's sound" }),
    vault: (dir, opts = {}) => new SealedVault(dir, { safe: require('electron').safeStorage, protection: keyring, ...opts }),

    updating: () => updating.linux({ packaged, program, folder: path.dirname(process.execPath) }),
    autostart: {
      get: () => fs.existsSync(startFile),
      set(on) {
        if (!on) {
          fs.rmSync(startFile, { force: true });
          return { ok: true };
        }
        fs.mkdirSync(path.dirname(startFile), { recursive: true });
        const exec = program.replace(/(["`$\\])/g, '\\$1').replace(/%/g, '%%');
        fs.writeFileSync(startFile, `[Desktop Entry]\nType=Application\nName=${name}\nExec="${exec}" --at-login\nX-GNOME-Autostart-enabled=true\nTerminal=false\n`);
        return { ok: true };
      },
      started: () => process.argv.includes('--at-login'),
    },
    tray({ icon, tip = name, menu, onClick }) {
      const tray = new Tray(nativeImage.createFromPath(icon));
      tray.setToolTip(tip);
      if (menu) tray.setContextMenu(Menu.buildFromTemplate(menu));
      if (onClick) tray.on('click', onClick);
      return { ok: true, why: '', tray };
    },
    closing: () => `${name} goes on without its window: the shortcut works, and starting it again opens the window. Its icon in the top bar or beside the clock, where the desktop shows one, has Quit in its menu.`,
  };
}

/** "Ubuntu 24.04.3 LTS (x11, gnome)". */
function linuxName() {
  let name = 'Linux';
  try {
    name = /^PRETTY_NAME="?([^"\n]+)/m.exec(fs.readFileSync('/etc/os-release', 'utf8'))[1];
  } catch {}
  return `${name} (${waylandSession() ? 'Wayland' : 'X11'}${desktopOf() ? ', ' + desktopOf() : ''})`;
}

module.exports = { create, desktopOf, waylandSession, packageOf, KEYBOARD_SETTINGS };
