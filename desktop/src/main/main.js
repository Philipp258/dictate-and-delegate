'use strict';
// Dictate & Delegate on a computer: Mac, Windows, Linux. A shortcut starts and stops a recording from
// any app; a small window shows what is written down and takes your clicks without taking the
// keyboard; the app's own window holds your recordings, assistants and settings. What a recording
// does is core/hub.js's, what differs between the systems src/platform's; this file joins them.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { app, BrowserWindow, Menu, clipboard, dialog, screen, shell, powerMonitor, Notification } = require('electron');

const { createContext } = require('./context');
const keychainNotice = require('./keychain-notice');
const { AudioBridge } = require('./audio-bridge');
const { hubParts } = require('./hub-parts');
const { Recorder } = require('./recorder');
const { SmallWindow } = require('./small-window');
const screenshot = require('./screenshot');
const { ScreenRecorder } = require('./screen-recorder');
const { MainWindow } = require('./main-window');
const { Problems } = require('./problems');
const { createTray } = require('./tray');
const { Updater, appPathOf } = require('./updater');
const flavor = require('./flavor');
const { linkTo } = require('./link-to');
const { Hub } = require('../core/hub');
const { Board } = require('../core/board');
const { clock } = require('../core/chat-row');
const { NOBODY } = require('../core/chat');
const { Everything, steps, concerns } = require('../core/everything');
const { FilePrefs } = require('../core/store');
const { ActivationGate } = require('../core/activation');
const assistants = require('../core/assistants');
const talkAccess = require('../core/talk-access');
const cloudLib = require('../core/cloud');
const netLog = require('../core/net-log');
const telemetry = require('../core/telemetry');
const { sleep, tr } = require('../core/util');

const RENDERER = path.join(__dirname, '..', 'renderer');
/** The shortcuts' settings; the first two as in every version before. */
const SHORTCUTS = { dictate: 'hotkey', call: 'callHotkey', insert: 'insertHotkey' };
const MAC = process.platform === 'darwin';

// End-to-end tests: their own data folder, a WAV file as the microphone.
if (process.env.DD_E2E) {
  if (process.env.DD_USER_DATA) app.setPath('userData', process.env.DD_USER_DATA);
  // Both make up the screen as well.
  if (!process.env.DD_REAL_SCREEN) for (const s of ['use-fake-ui-for-media-stream', 'use-fake-device-for-media-stream']) app.commandLine.appendSwitch(s);
  if (process.env.DD_FAKE_MIC) app.commandLine.appendSwitch('use-file-for-fake-audio-capture', process.env.DD_FAKE_MIC);
  app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
}
const trace = (line) => process.env.DD_TRACE && fs.appendFileSync(process.env.DD_TRACE, line + '\n');

if (!app.requestSingleInstanceLock()) {
  app.quit(); // What this one was started with goes to the one that runs (second-instance).
} else {
  if (process.platform === 'win32') app.setAppUserModelId(flavor.bundleId);
  app.setAsDefaultProtocolClient(flavor.scheme);
  start();
}

function start() {
  let ctx, audio, hub, recorder, screenRecorder, small, main, tray, updater, problems;
  /** What came before everything stood: links, and how it was started. */
  const early = [];
  const activation = new ActivationGate({ quietMs: 1500 });

  app.on('open-url', (event, url) => {
    event.preventDefault();
    if (hub) handleUrl(url);
    else early.push(['', url]);
  });
  app.on('second-instance', (_e, argv) => (hub ? asked(argv) : early.push(argv)));
  // On a Mac a click on the Dock's icon opens the window. A click on the small window or a
  // notification activates the app too; then it stays closed (decided when that click has arrived).
  app.on('activate', () => {
    if (!main) return;
    setTimeout(() => activation.opensWindow() && main.open(), 250);
  });
  app.on('did-become-active', () => {
    if (!ctx) return;
    ctx.telemetry.kick();
    setTimeout(() => {
      if (!activation.opensWindow() && !BrowserWindow.getFocusedWindow()) ctx.platform.focus.giveBack(() => {});
    }, 150);
  });
  app.on('window-all-closed', () => {
    /* It goes on without windows: the shortcut and the small window work on their own. */
  });
  app.on('will-quit', () => ctx && ctx.platform.shortcuts.unregisterAll());
  quitting();

  app.whenReady().then(ready).catch((e) => {
    trace('could not start: ' + ((e && e.stack) || e));
    if (process.env.DD_E2E) console.error('E2E could not start: ' + ((e && e.stack) || e));
    else dialog.showErrorBox(flavor.name + ' could not start', String((e && e.stack) || e));
    app.exit(1);
  });

  // ---------------------------------------------------------------- starting

  async function ready() {
    // Versions up to 0.5.8 kept the keys in the Mac's Keychain, which asks before anything works.
    const notice = await keychainNotice.showIfNeeded({ BrowserWindow, screen, dataDir: app.getPath('userData'), version: app.getVersion(), skip: !!process.env.DD_E2E || !MAC });
    ctx = await createContext({ log: trace });
    notice.done();
    ctx.log(`app: ${flavor.name} ${app.getVersion()} started (Electron ${process.versions.electron}, ${ctx.platform.system})`);
    problems = new Problems({ log: ctx.log, open: (page) => main.open(page), quiet: () => activation.quiet(), toast: (t) => main && main.visible() && main.event('toast', t) });
    failures();
    keysProblems();
    Menu.setApplicationMenu(menu());

    audio = new AudioBridge({ log: ctx.log, platform: ctx.platform });
    recorder = new Recorder({ ctx, audio, tell: (p) => problems.tell(p) });
    const theHub = new Hub(hubParts(ctx, { audio, microphone: recorder.part(), problem: (p) => problems.tell(p), resolved: (id) => problems.settled(id), stopScreen: () => screenRecorder && screenRecorder.stop() }));
    recorder.hub = ctx.hub = theHub;
    // note: what a click on it opens.
    ctx.problem = ({ id, note, title, text }) => problems.tell({ id, title, text, page: note ? 'chat:' + note : '' });
    ctx.resolved = (id) => problems.settled(id);
    damagedFiles();

    const mainBoard = new Board({ hub: theHub, shell: boardShell(false) }), smallBoard = new Board({ hub: theHub, shell: boardShell(true), over: true });
    main = new MainWindow({
      ctx, hub: theHub, board: mainBoard, openExternal,
      onChange: () => small && small.soon(),
      onClosed: (why) => {
        registerShortcuts(); // In case a new one was just being typed.
        if (why === 'closed') sayItGoesOn();
      },
    });
    small = new SmallWindow({ ctx, hub: theHub, board: smallBoard, openExternal, covered: (id) => main.shows(id), onTouch: () => activation.quiet() });
    screenRecorder = new ScreenRecorder({ ctx, hub: theHub, small, say: sayOfScreen });
    makeUpdater();
    ctx.everything = makeEverything();
    const outbox = require('../core/outbox');
    ctx.telemetry.desk = { has: () => outbox.delivered(ctx, Date.now()), lost: () => outbox.dataLost(ctx), stuck: () => outbox.schedule(ctx, 15_000) };
    ctx.telemetry.busy = () => theHub.working();
    ctx.telemetry.counts = async () => ({ waiting: theHub.files().length, queued: 0 });
    require('./api').registerApi(ctx, windowShell());
    tray = createTray({ ctx, icons: RENDERER, live: () => !!recorder.live(), toggle: () => recorder.press(), open: () => main.open(), quit: () => app.quit() });
    follow(theHub);
    registerShortcuts();
    ctx.on('settings', (key) => Object.values(SHORTCUTS).includes(key) && registerShortcuts());
    hub = theHub;

    // What the version before kept becomes recordings; then what the app was closed in the middle of.
    await require('../core/old-data').bring(ctx);
    require('../core/writer').start(ctx);
    require('../core/link').started(ctx);
    hub.recover();
    if (app.isPackaged && !process.env.DD_E2E && (!flavor.beta || flavor.cloudHost)) updater.start();
    wake();
    for (const argv of early.splice(0)) asked(argv);
    if (process.env.DD_E2E) return test();
    if (!ctx.prefs.get('onboarded', false)) main.open('welcome');
    else if (!process.argv.some((a) => ['--toggle', '--call', '--at-login'].includes(a)) && !ctx.platform.autostart.started()) main.open();
    asked(process.argv, true);
    return undefined;
  }

  /** What it was started with, or a second start, which comes here: a shortcut of the desktop, a link. */
  function asked(argv, first = false) {
    const url = argv.find((a) => /^dictate-delegate(-beta)?:/i.test(a) || /^https:\/\//i.test(a));
    if (url) return handleUrl(url);
    if (argv.includes('--toggle')) return recorder.press();
    if (argv.includes('--call')) return recorder.talk();
    if (argv.includes('--insert')) return insertNow();
    if (!first && !argv.includes('--at-login')) main.open();
    return undefined;
  }

  function test() {
    global.__dd = { ctx, audio, hub, recorder, screenRecorder, small, main, tray, updater, problems, asked, handleUrl, activation, registerShortcuts, shortcutProblems };
    const done = (code, message) => {
      trace(message);
      try {
        fs.writeSync(1, message + '\n');
      } catch {}
      process.reallyExit(code); // A normal quit can wait for a page that holds the microphone.
    };
    require(process.env.DD_E2E)(global.__dd).then(
      () => done(0, `E2E ${path.basename(process.env.DD_E2E)}: OK`),
      (e) => done(1, 'E2E FAILED: ' + ((e && e.stack) || e)),
    );
  }

  /** Loudly, never by quitting: an error is logged with its stack and told; your recordings stay. */
  function failures() {
    process.on('uncaughtException', (e) => {
      telemetry.crash(e);
      ctx.log('app: error: ' + ((e && e.stack) || e));
      problems.tell({ title: tr('Something went wrong in %1$s', flavor.name), text: String((e && e.message) || e) + ' ' + tr('(details in Settings → Debugging)'), page: 'debug' });
    });
    process.on('unhandledRejection', (e) => {
      if (netLog.classify(e) !== 'cancelled') telemetry.crash(e);
      ctx.log('app: unhandled: ' + ((e && e.stack) || e));
    });
  }

  /** Files that are there and can't be read: said, and kept. */
  function damagedFiles() {
    const b = ctx.prefs.broken;
    if (b) {
      const text = (b.from ? tr("The file with your settings couldn't be read. The ones from %1$s are used; what you changed since is missing.", new Date(b.from).toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' })) : tr("The file with your settings couldn't be read: they are as after the first start. Your recordings and keys are still there.")) + (b.aside ? ' ' + tr('It is kept: %1$s', b.aside) : '');
      ctx.log('settings: ' + b.why + '; ' + text);
      ctx.problem({ id: 'settings-broken', title: tr("Your settings couldn't be read"), text });
    }
    const notes = (files) => ctx.problem({ id: 'notes-broken', title: files.length === 1 ? tr("A recording's text can't be read") : tr("The text of %1$d recordings can't be read", files.length), text: tr("The file is damaged and isn't in the list. It is kept: %1$s", files.join(', ')) });
    ctx.history.onDamaged = (files) => setImmediate(() => notes(files));
    if (ctx.history.damaged.size) notes([...ctx.history.damaged]);
  }

  function keysProblems() {
    const { vault } = ctx, how = vault.how ? vault.how() : {}, said = [];
    const names = { openrouterKey: tr('your OpenRouter key'), anthropicKey: tr('your Anthropic key'), sonioxKey: tr('your Soniox key'), vercelKey: tr('your Vercel key'), linkKey: tr("your assistant's link"), 'a2.linkKey': tr("your second assistant's link"), cloudToken: tr('your sign-in to the cloud') };
    const lost = [...new Set((vault.unmoved || []).map((n) => names[n]).filter(Boolean))];
    if (vault.broken) said.push(tr("The file with your keys couldn't be read (%1$s); it's kept aside in the app's data folder. Enter them again in Settings → Models and keys.", vault.broken));
    if (vault.moveFailed) said.push(tr("The keys moved out of the Keychain couldn't be saved (%1$s). They work until you quit; the next start tries again.", vault.moveFailed));
    if (lost.length) said.push(tr("macOS didn't let the app read these from the Keychain: %1$s. Enter them again in Settings.", lost.join(', ')));
    if (how.locked && how.locked.length) said.push(tr("These can't be opened right now: %1$s (%2$s).", how.locked.map((l) => names[l.name] || l.name).join(', '), how.locked[0].why));
    if (!said.length) return;
    ctx.log('vault: ' + said.join(' '));
    dialog.showMessageBox({ type: 'warning', message: tr("%1$s's saved keys", flavor.name), detail: said.join('\n\n') }).catch(() => {});
  }

  function wake() {
    const again = (why) => {
      require('../core/link').networkChanged(ctx);
      require('../core/outbox').kick(ctx);
      hub.networkChanged();
      ctx.telemetry.kick();
      ctx.everything.kick();
      ctx.log('app: ' + why);
    };
    powerMonitor.on('resume', () => again('the computer woke up'));
    if (ctx.netState) ctx.netState.watch((online) => online && again('the network changed'));
    else {
      // Another network, or back in one: the addresses this computer has are others then.
      const mine = () => Object.values(os.networkInterfaces()).flat().filter((a) => a && !a.internal && !a.address.startsWith('fe80')).map((a) => a.address).sort().join(' ');
      let was = mine();
      setInterval(() => {
        const is = mine();
        if (is === was) return;
        was = is;
        if (is) again('the network changed');
      }, 5000).unref();
    }
    ctx.on('looked', () => require('../core/link').look(ctx));
    ctx.telemetry.kick();
    ctx.everything.kick();
    if (ctx.telemetry.state.get('version', '') !== app.getVersion()) {
      telemetry.settled('update', 'update'); // One that didn't install is over once another version runs.
      ctx.telemetry.state.set('version', app.getVersion());
    }
    const prune = () => {
      try {
        ctx.archive.prune();
        ctx.attachments.prune(new Set());
        if (hub) hub.settleScreens();
      } catch (e) {
        ctx.log('old sound and attachments: ' + e.message);
      }
    };
    prune();
    setInterval(prune, 6 * 3600_000).unref();
  }

  // ---------------------------------------------------------------- what the windows show of it

  /** Whether something is recorded, and the list: told to the app's window and the icon. */
  function follow(h) {
    let was = null, buttons = false;
    const now = () => {
      const r = h.now;
      return r ? { id: r.id, clock: clock(r.before + r.ms()), kind: h.kind(h.of(r.id)), stopped: r.stopped } : null;
    };
    const tell = () => {
      const n = now(), as = JSON.stringify(n);
      tray.update();
      // The headset's play/pause button sends while answers are read aloud.
      const media = !!n && !n.stopped && h.now.session.view().aloud;
      if (media !== buttons) audio.mediaButtons((buttons = media) ? () => h.send() : null);
      if (as === was) return;
      const other = !n !== !was || (was && n && JSON.parse(was).id !== n.id);
      was = n ? as : null;
      main.event('now', n);
      if (other) main.event('history');
    };
    h.on('change', tell);
    setInterval(() => h.now && tell(), 500);
    // The one going on is saved every two seconds; the list changes when it ends.
    let queued = null;
    ctx.on('notes', (id) => {
      if (queued || (h.now && h.now.id === id)) return;
      queued = setTimeout(() => {
        queued = null;
        main.event('history');
      }, 300);
    });
    h.on('ended', () => ctx.emit('notes', ''));
    ctx.now = now;
  }

  /** Once: that closing the window doesn't end the app. */
  function sayItGoesOn() {
    if (ctx.prefs.get('closingSaid', false) || !ctx.prefs.get('onboarded', false) || !Notification.isSupported() || process.env.DD_E2E) return;
    ctx.prefs.set('closingSaid', true);
    const n = new Notification({ title: tr('%1$s is still there', flavor.name), body: ctx.platform.closing() });
    n.on('click', () => main.open());
    n.show();
  }

  function menu() {
    const edit = { label: tr('Edit'), submenu: [{ role: 'undo' }, { role: 'redo' }, { type: 'separator' }, { role: 'cut' }, { role: 'copy' }, { role: 'paste' }, { role: 'selectAll' }] };
    const view = { label: tr('View'), submenu: [{ role: 'resetZoom' }, { role: 'zoomIn' }, { role: 'zoomOut' }, { type: 'separator' }, { role: 'togglefullscreen' }] };
    const first = MAC
      ? [{ label: flavor.name, submenu: [{ role: 'about' }, { type: 'separator' }, { label: tr('Settings…'), accelerator: 'Command+,', click: () => main.open('settings') }, { type: 'separator' }, { role: 'hide' }, { role: 'hideOthers' }, { role: 'unhide' }, { type: 'separator' }, { role: 'quit' }] }]
      : [{ label: tr('File'), submenu: [{ label: tr('Settings…'), click: () => main.open('settings') }, { role: 'close' }, { type: 'separator' }, { role: 'quit' }] }];
    return Menu.buildFromTemplate([...first, edit, view, ...(MAC ? [{ role: 'windowMenu' }] : [])]);
  }

  // ---------------------------------------------------------------- shortcuts

  const shortcutProblems = {};
  const shortcutOf = (kind) => ctx.prefs.get(SHORTCUTS[kind], ctx.platform.shortcuts.defaults[kind] || '');

  function registerShortcuts() {
    const { shortcuts } = ctx.platform;
    shortcuts.unregisterAll();
    shortcuts.suspend(false);
    const does = { dictate: () => recorder.press(), call: () => recorder.talk(), insert: () => insertNow() };
    for (const kind of Object.keys(SHORTCUTS)) {
      const r = shortcuts.register(kind, shortcutOf(kind), does[kind]);
      shortcutProblems[kind] = r.ok ? '' : r.error;
      if (!r.ok) ctx.log(`shortcut (${kind}): ${r.error}`);
    }
  }

  /** The one from before stays when the new one can't be set. */
  function setShortcut(kind, accelerator) {
    const key = SHORTCUTS[kind];
    if (!key) throw new Error('not allowed');
    const had = ctx.prefs.has ? ctx.prefs.has(key) : key in ctx.prefs.all(), before = shortcutOf(kind);
    ctx.prefs.set(key, accelerator || '');
    registerShortcuts();
    const error = shortcutProblems[kind];
    if (!error) return { ok: true, error: '' };
    if (had) ctx.prefs.set(key, before);
    else ctx.prefs.remove(key);
    registerShortcuts();
    return { ok: false, error };
  }

  /** As a click on Insert in the small window; while it records, Stop first. */
  function insertNow() {
    const b = small.board;
    if (!b.id) return;
    if (recorder.live()) {
      b.insertWhenStopped = true;
      hub.stop();
    } else b.act('insert');
  }

  // ---------------------------------------------------------------- what a click in a chat may ask for

  function boardShell(over) {
    const label = (kind) => (shortcutProblems[kind] === '' ? ctx.platform.shortcuts.readable(shortcutOf(kind)) : '');
    return {
      copy: (text) => clipboard.writeText(text),
      insert: (text, earlier) => insert(text, earlier),
      start: (how) => recorder.begin(how).then((r) => r && !over && main.open('chat:' + r.id)),
      computerSound: (on) => recorder.computerSound(on),
      open: (id) => main.open('chat:' + id),
      attached: () => ctx.attachments.pending().map((f) => ({ id: f.file, name: f.name })),
      detach: (file) => ctx.attachments.remove({ file: String(file) }),
      pasteCopied: () => pasteCopied(over),
      chooseFiles: () => chooseFiles(over),
      addFiles: (files) => addFiles(over, files),
      screenshot: () => takeScreenshot(),
      screen: (on) => (on ? screenRecorder.start() : screenRecorder.stop()),
      screenStarts: () => !!screenRecorder && !!screenRecorder.starting,
      allowScreen: () => ctx.platform.openSettings('systemSound'),
      asBar: (want) => {
        if (want !== undefined) ctx.prefs.set('chatBar', want);
        return ctx.prefs.get('chatBar', false) === true;
      },
      autoInsert: () => ctx.prefs.get('autoInsert', false) === true,
      keys: () => {
        const r = recorder.live(), aloud = !!r && r.session.view().aloud;
        return aloud ? { stop: label('call'), send: label('dictate'), insert: label('insert') } : { stop: label('dictate'), send: '', insert: label('insert') };
      },
      serviceName: (service) => talkAccess.name(ctx, service),
    };
  }

  /** Puts it where the cursor is; earlier: what this chat put there before, to replace it. */
  async function insert(text, earlier = null) {
    const { platform } = ctx, method = ctx.prefs.get('insertMethod', 'paste');
    const how = await platform.focus.giveBack(MAC ? () => app.hide() : undefined);
    if (!['not-active', 'unavailable'].includes(how)) ctx.log(`insert: gave the keyboard back to your app first (${how})`);
    if (earlier && earlier !== text) {
      const r = await platform.replace(earlier, text, { method });
      if (r && r.how !== 'copied') return { ...r, replaced: true };
    }
    return platform.insert(text, { method });
  }

  const wrong = (over, text) => {
    const b = over ? small.board : main.board;
    b.say(text, true);
  };

  async function pasteCopied(over) {
    try {
      const image = await copiedImage();
      if (image) await ctx.attachments.addImage(tr('picture you copied'), image);
      else ctx.attachments.addText(await clipboard.readText());
    } catch (e) {
      wrong(over, e.message);
    }
    hub.changed();
  }

  /** What was copied as a picture and not as text too, as PNG; null without one. */
  async function copiedImage() {
    if ((await clipboard.readText()).trim() || !ctx.attachments.addImage) return null;
    const image = await clipboard.readImage();
    return image.isEmpty() ? null : image.toPNG();
  }

  /** In the small window; when that isn't there, as a notification. */
  function sayOfScreen(text, bad, act = '') {
    const b = [small.board, main.board].find((x) => x.id && hub.seenNow.has(x.id));
    if (b) b.say(text, bad, act);
    else problems.tell({ title: tr('Screen recording'), text, page: small.board.id ? 'chat:' + small.board.id : '' });
  }

  let shooting = false;

  /** What is on the screen, without the small window, for what is sent next. */
  async function takeScreenshot() {
    if (shooting) return;
    shooting = true;
    const b = small.board, { attachments } = ctx, t = attachments.taking(b.id), now = new Date();
    const name = 'Screenshot ' + [now.getHours(), now.getMinutes(), now.getSeconds()].map((n) => String(n).padStart(2, '0')).join('-');
    try {
      if (!(await screenshot.allowed())) throw new screenshot.NotTaken(tr('No screenshot: allow it in macOS, then restart the app. Click to allow'), true);
      const what = await attachments.taken(t, name, await small.away(() => screenshot.take()));
      if (what === 'along') b.say(tr('The screenshot goes along with your message'), false);
      else if (what === 'apart') b.say(tr('The screenshot stays with the recording it was taken in.'), true);
      else if (what === 'waits') b.say(tr('Screenshot added. Click to see or remove it'), false, 'attach');
      else b.say(tr('The screenshot came too late for your message. It goes along with the next one.'), true, 'attach');
    } catch (e) {
      ctx.log('screenshot: not taken: ' + (e && e.stack ? e.stack : e));
      b.say(e instanceof screenshot.NotTaken ? e.message : tr('No screenshot: %1$s', e.message), true, e.allow ? 'allowScreen' : '');
    } finally {
      attachments.end(t);
      shooting = false;
    }
    hub.changed();
  }

  async function addFiles(over, files) {
    for (const f of files)
      try {
        await ctx.attachments.addFile(f);
      } catch (e) {
        wrong(over, path.basename(f) + ': ' + e.message);
      }
    hub.changed();
  }

  async function chooseFiles(over) {
    if (MAC && over) app.focus({ steal: true });
    const options = {
      properties: ['openFile', 'multiSelections'],
      filters: [{ name: tr('Images, PDFs, text'), extensions: ['png', 'jpg', 'jpeg', 'heic', 'gif', 'webp', 'pdf', 'txt', 'md', 'csv', 'json'] }, { name: tr('All files'), extensions: ['*'] }],
    };
    const r = over ? await dialog.showOpenDialog(options) : await dialog.showOpenDialog(main.win, options);
    await addFiles(over, r.filePaths || []);
    if (over) await ctx.platform.focus.giveBack(MAC && !main.visible() ? () => app.hide() : undefined);
    hub.changed();
  }

  // ---------------------------------------------------------------- links

  function openExternal(url) {
    if (/^(https?:|mailto:|x-apple\.systempreferences:|ms-settings:)/.test(String(url))) shell.openExternal(url);
  }

  /** A link to an assistant, to the cloud, or with a key for Vercel: its page shows what it does, and asks. */
  function handleUrl(url) {
    const vercel = /^[a-z-]+:\/\/key\/vercel\/?#([\x21-\x7e]+)$/i.exec(String(url).trim());
    if (vercel) return void main.open('vercel:' + vercel[1]);
    let cloud = null;
    try {
      cloud = cloudLib.parseLink(url);
    } catch (e) {
      return void problems.tell({ title: tr("This link can't be used"), text: e.message });
    }
    if (cloud) return void main.open('cloud:' + JSON.stringify(cloud));
    if (/^https?:/i.test(url)) return void main.open(); // Some page's address: nothing of ours.
    const free = [0, 1].find((a) => !assistants.ready(ctx).includes(a));
    return void main.open(`connect:${free === undefined ? 0 : free}:${url}`);
  }

  // ---------------------------------------------------------------- updates, reports

  function makeUpdater() {
    updater = new Updater({
      prefs: ctx.prefs,
      log: ctx.log,
      version: app.getVersion(),
      appPath: appPathOf(app.getPath('exe')),
      ...(flavor.beta ? { feed: 'https://' + flavor.cloudHost + '/beta/latest.json', bundleId: flavor.bundleId } : {}),
      notify: (version) => {
        if (!Notification.isSupported()) return;
        const n = new Notification({ title: tr('%1$s %2$s is out', flavor.name, version), body: tr('Open the app and click Update.') });
        n.on('click', () => main.open('home'));
        n.show();
      },
      quit: () => app.quit(),
      busy: () => !!hub.now || hub.busy.length > 0 || !screenRecorder.idle(),
      swap: ctx.platform.updating(),
      was: ctx.versionBefore,
    });
    recorder.updating = () => updater.s.installing;
  }

  function makeEverything() {
    const name = () => `${flavor.name} ${app.getVersion()} (${ctx.platform.system})`;
    return new Everything({
      dir: ctx.files.everything,
      state: new FilePrefs(ctx.files.everything + '.json'),
      link: (to) => linkTo(() => ctx, to),
      requestId: () => require('crypto').randomUUID(),
      // Without the notes meant for the other assistant and the log's lines with its address: they aren't this one's business.
      technical: (to) => {
        let notes;
        try {
          notes = ctx.history.list(100, 0).filter((e) => concerns(e.json, to)).map((e) => steps(e.json)).join('\n');
        } catch (e) {
          notes = `(couldn't be read: ${e.name})`;
        }
        return `${name()}\nSpeech model: ${ctx.profile.fixedModel()}\nLive text: ${talkAccess.names(ctx)}\nTechnical data: ${ctx.telemetry.line()}\n\n== Recent recordings: steps ==\n${notes}\n\n== Technical data not sent yet ==\n${ctx.telemetry.read()}\n\n== Network log ==\n${netLog.report(name(), require('../core/outbox').ownLog(ctx, to))}`;
      },
      // The newest one that isn't written down and isn't meant for another assistant.
      recording: async (to) => {
        const e = ctx.history.list(100, 0).find((n) => n.json.status === 'needs attention' && concerns(n.json, to) && fs.existsSync(require('../core/writer').recording(ctx, n.id())));
        if (!e) return null;
        const file = require('../core/writer').recording(ctx, e.id());
        return { id: e.id(), created: e.json.created, why: e.json.transcribeFailed, bytes: fs.statSync(file).size, read: () => fs.promises.readFile(file) };
      },
      inCall: (to) => !!hub && hub.callWith() === to,
      onChange: () => ctx.emit('settings', 'everything'),
      log: ctx.log,
    });
  }

  // ---------------------------------------------------------------- quitting

  /** A recording going on is kept; what is just being sent or written down gets a moment, then goes on at the next start. */
  function quitting() {
    let going = false;
    const away = () => {
      try {
        recorder.close();
        small.end();
        audio.win.destroy();
      } catch (e) {
        ctx.log('app: quitting: ' + e.message);
      }
      // Quitting once stalled with the windows gone and the app still running: past this, it exits.
      setTimeout(() => {
        ctx.log('app: quitting stalled for 5 s: exiting');
        app.exit(0);
      }, 5000).unref();
    };
    app.on('before-quit', (event) => {
      if (!hub) return;
      if (going) return away();
      event.preventDefault();
      going = true;
      (async () => {
        if (hub.now) hub.close(hub.now.id);
        for (const until = Date.now() + 6000; hub.now && Date.now() < until; ) await sleep(50);
        for (const until = Date.now() + 5000; !screenRecorder.idle() && Date.now() < until; ) await sleep(50);
        for (const until = Date.now() + 6000; hub.busy.length && Date.now() < until; ) await sleep(50);
        // What's being written down or sent goes on at the next start.
        const stopped = Promise.all([require('../core/writer').stop(ctx), require('../core/outbox').stop(ctx), require('../core/link').stop(ctx)]);
        await Promise.race([stopped, sleep(3000)]);
        await ctx.vault.flush?.();
      })().catch((e) => ctx.log('app: quitting: ' + e.message)).then(() => app.quit());
      return undefined;
    });
  }

  // ---------------------------------------------------------------- what the app's window may ask for

  function windowShell() {
    return {
      start: async (how = {}) => {
        const r = await recorder.start({ assistant: NOBODY, ...how });
        if (r) main.open('chat:' + r.id);
      },
      stop: () => hub.stop(),
      page: (name) => main.open(name),
      push: (name, payload) => main.event(name, payload),
      updater: () => updater,
      recording: () => !!hub.now,
      working: () => hub.working(),
      shortcuts: () => Object.fromEntries(Object.keys(SHORTCUTS).map((kind) => {
        const accel = shortcutOf(kind), command = ctx.platform.shortcuts.command(kind);
        return [kind, { accel, label: ctx.platform.shortcuts.readable(accel), fallback: ctx.platform.shortcuts.defaults[kind] || '', problem: accel ? shortcutProblems[kind] || '' : '', command: command ? command.command : '', where: command ? command.where : '' }];
      })),
      setShortcut,
      // While a new one is typed, the app's own mustn't fire.
      suspendShortcuts: (on) => {
        if (on) ctx.platform.shortcuts.suspend(true);
        else registerShortcuts();
      },
      tray: () => tray.there(),
      microphones: () => audio.micDevices(),
      useMicrophone: (deviceId) => recorder.live() && audio.listenSwitch({ deviceId }).then((why) => why && problems.tell({ title: tr('Microphone'), text: why })),
      voices: () => audio.voices(),
      openExternal,
      copy: (text) => clipboard.writeText(String(text)),
      chooseFile: async (options) => {
        const r = await dialog.showOpenDialog(main.win, { properties: ['openFile'], ...options });
        return r.canceled ? null : r.filePaths[0];
      },
      saveFile: async (options) => {
        const r = await dialog.showSaveDialog(main.win, options);
        return r.canceled ? null : r.filePath;
      },
      testInsert: (text) => insert(text),
    };
  }
}
