'use strict';
// Dictate & Delegate for macOS. A global shortcut starts and stops a dictation
// (like the Android volume key), a floating panel offers Insert / Refine / Send, a second
// shortcut (or 📞) starts a hands-free call with the assistant behind the link. The logic is the Android app's, ported to src/core; this file wires it to
// macOS.

const fs = require('fs');
const path = require('path');
const {
  app,
  BrowserWindow,
  Menu,
  globalShortcut,
  ipcMain,
  screen,
  shell,
  clipboard,
  dialog,
  systemPreferences,
  powerMonitor,
} = require('electron');

const { createContext } = require('./context');
const keychainNotice = require('./keychain-notice');
const { AudioBridge } = require('./audio-bridge');
const insertion = require('./insert');
const { Dictation, FilePendingAudio } = require('../core/dictation');
const { CallLeftovers } = require('../core/call-sounds');
const { CallNotes } = require('../core/call-notes');
const { Outbox } = require('../core/outbox');
const netLog = require('../core/net-log');
const telemetry = require('../core/telemetry');
const { Everything, steps } = require('../core/everything');
const { FilePrefs } = require('../core/store');
const handsFreeLog = require('../core/handsfree-log');
const { panelModel } = require('../core/panel-model');
const { newId, parse, hostOf } = require('../core/link');
const { LinkNotes } = require('../core/link-notes');
const openrouter = require('../core/openrouter');
const { ActivationGate, giveFocusBack } = require('../core/activation');
const { caller } = require('../core/window-log');
const { sleep, tr } = require('../core/util');
const nativeMac = require('./macos-native');
const flavor = require('./flavor');
const cloudLib = require('../core/cloud');
const { Updater, appPathOf } = require('./updater');

const RENDERER = path.join(__dirname, '..', 'renderer');
const PRELOAD = path.join(RENDERER, 'preload.js');

/** Settings of the Mac app (Android keeps these keys for its own start options). */
const HOTKEY = 'hotkey', CALL_HOTKEY = 'callHotkey', INSERT_METHOD = 'insertMethod', MIC = 'micDevice';
// Not ⌥ or ⌥⇧ alone: macOS 15 refuses global shortcuts with only those modifiers.
const { hotkey: DEFAULT_HOTKEY, callHotkey: DEFAULT_CALL_HOTKEY } = flavor;

// End-to-end tests on Linux (scripts/e2e.js): their own data folder, a WAV file as the microphone.
if (process.env.DD_E2E) {
  if (process.env.DD_TRACE) fs.appendFileSync(process.env.DD_TRACE, `main: loaded ${Date.now()}\n`);
  app.whenReady().then(() => process.env.DD_TRACE && fs.appendFileSync(process.env.DD_TRACE, `main: ready ${Date.now()}\n`));
  if (process.env.DD_USER_DATA) app.setPath('userData', process.env.DD_USER_DATA);
  app.commandLine.appendSwitch('use-fake-ui-for-media-stream');
  app.commandLine.appendSwitch('use-fake-device-for-media-stream');
  if (process.env.DD_FAKE_MIC) app.commandLine.appendSwitch('use-file-for-fake-audio-capture', process.env.DD_FAKE_MIC);
  app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
}

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.setAsDefaultProtocolClient(flavor.scheme);
  start();
}

function start() {
  let ctx, audio, dictation, panel, mainWindow, call, updater, transcripts, translator;
  let pendingUrls = [];
  const callListeners = new Set();

  app.on('open-url', (event, url) => {
    event.preventDefault();
    if (ctx) handleUrl(url);
    else pendingUrls.push(url);
  });
  app.on('second-instance', () => openMain());
  // A Dock click opens the window. A click on the panel or a notification activates the app too;
  // then it stays closed (decided a moment later, when the click's own handler has run).
  const activation = new ActivationGate({ quietMs: 1500 });
  app.on('activate', (_e, hasVisibleWindows) => {
    if (!ctx) return;
    wlog('macOS: activate (Dock click or reopen)', `visible windows: ${hasVisibleWindows}`);
    setTimeout(() => {
      if (activation.opensWindow()) openMain();
      else wlog('activate: window stays closed', 'the panel or a notification was just used');
    }, 250);
  });
  // The window log (opt-in, Settings → Data): what opened windows and took the focus.
  const wlog = (what, detail) => ctx && ctx.windowLog.log(what, detail);
  const winName = (w) => (!w ? 'none' : w.isDestroyed() ? 'a closed window' : w === mainWindow ? 'main window' : w === panel ? 'panel' : `window ${w.id} "${w.getTitle()}"`);
  const activeNow = () => {
    try {
      const mac = nativeMac.load();
      return mac ? (mac.appActive() ? 'app active' : 'app not active') : '';
    } catch {
      return '';
    }
  };
  app.on('did-become-active', () => {
    if (!ctx) return;
    wlog('macOS: app became active');
    // Should a click on the panel still activate the app, hand the focus straight back, so macOS
    // doesn't keep the main window in front of the app you're typing in. Decided a moment later,
    // when the panel's mouse-down has arrived.
    setTimeout(() => {
      const mac = nativeMac.load();
      if (activation.opensWindow() || !mac || !mac.appActive()) return;
      mac.deactivate();
      // deactivate() is queued on the run loop: log once it has run, so activeNow() shows the result.
      setTimeout(() => wlog('app: activated by the panel or a notification; gave the focus back', activeNow()), 100);
    }, 150);
  });
  app.on('did-resign-active', () => wlog('macOS: app no longer active'));
  app.on('browser-window-focus', (_e, w) => wlog('window focused', winName(w)));
  app.on('browser-window-blur', (_e, w) => wlog('window lost the focus', winName(w)));
  app.on('window-all-closed', () => {
    /* The app keeps running without windows: the shortcut and the panel work on their own. */
  });
  app.on('will-quit', () => globalShortcut.unregisterAll());
  let readyToQuit = false;
  app.on('before-quit', (event) => {
    // A call's end (your last words, then the end) is told first, as
    // Android's service stays up until it's delivered: at most END_BUDGET_MS. So is a meeting's end.
    if (!readyToQuit && (call || (translator && translator.running()))) {
      event.preventDefault();
      readyToQuit = true;
      const ending = !call ? null : call.active() ? call.end() : call.settled();
      Promise.race([Promise.all([Promise.resolve(ending).catch(() => {}), transcripts && transcripts.quit().catch(() => {}), translator && translator.quit().catch(() => {})]), new Promise((r) => setTimeout(r, 30_000))]).then(() => app.quit());
      return;
    }
    ctx.link.stop();
    // Then the microphone and the audio window: a renderer holding the microphone can hold up quitting.
    try {
      // A recording stays on disk: the next start offers to retry or discard it.
      if (dictation && dictation.busy()) dictation.stopMicrophone();
      if (transcripts) transcripts.pause(); // Saved as it is.
      audio.micStop();
      audio.win.destroy();
    } catch {}
    // Quitting once stalled with the windows gone and the app still running, so nothing could
    // record until it was force-stopped (on macOS's "Quit & Reopen" after allowing system audio):
    // past this, it exits.
    setTimeout(() => {
      ctx.log('app: quitting stalled for 5 s: exiting');
      app.exit(0);
    }, 5000).unref();
  });

  app.whenReady().then(() => ready().catch((e) => {
    dialog.showErrorBox(flavor.name + ' could not start', String((e && e.stack) || e));
    app.exit(1);
  }));

  async function ready() {
    // Moving the keys out of the Keychain (once, from versions up to 0.5.8): macOS asks before
    // anything works. Said on screen before the vault is read (that blocks), never a silent dead app.
    const notice = await keychainNotice.showIfNeeded({ BrowserWindow, screen, dataDir: app.getPath('userData'), version: app.getVersion(), skip: !!process.env.DD_E2E });
    ctx = await createContext({ log: (line) => process.env.DD_TRACE && fs.appendFileSync(process.env.DD_TRACE, line + '\n') });
    notice.done();
    ctx.log(`app: ${flavor.name} ${app.getVersion()} started (Electron ${process.versions.electron}, macOS ${process.getSystemVersion ? process.getSystemVersion() : ''})`);
    const vault = ctx.vault || {};
    // What you'd enter again; the rest (the last transcript) comes back by itself.
    const what = { openrouterKey: 'your OpenRouter key', anthropicKey: 'your Anthropic key', assemblyaiKey: 'your live transcription key (AssemblyAI)', elevenlabsKey: 'your ElevenLabs key', linkKey: "your assistant's link" };
    const lost = [...new Set((vault.unmoved || []).map((n) => what[n]).filter(Boolean))];
    const problems = [];
    if (vault.broken) problems.push(`Its key file (secrets.json) couldn't be read (${vault.broken}); it's kept aside in the app's data folder.${vault.moved ? ' The keys from the Keychain were moved again.' : " Your keys and your assistant's link are gone from this Mac: enter them again in Settings."}`);
    if (vault.moveFailed) problems.push(`The keys moved out of the Keychain couldn't be saved (${vault.moveFailed}). They work until you quit; the next start tries again.`);
    if (lost.length) problems.push(`${flavor.name} no longer uses the Keychain, and macOS didn't let it read these one last time: ${lost.join(', ')}. Enter them again in Settings. macOS won't ask again.`);
    if (problems.length) {
      ctx.log(`vault: ${problems.join(' ')}`);
      dialog.showMessageBox({ type: 'warning', message: flavor.name + "'s saved keys", detail: problems.join('\n\n') }).catch(() => {});
    }
    // Fail loudly, never by quitting: a JavaScript error is logged with its stack (Settings → App log)
    // and shown as a notification; the app, your notes and a saved recording stay.
    process.on('uncaughtException', (e) => {
      telemetry.crash(e);
      ctx.log('app: error: ' + ((e && e.stack) || e));
      problemNotice({ id: '', title: 'Something went wrong in ' + flavor.name, text: String((e && e.message) || e) + ' (details in Settings → App log)' });
    });
    process.on('unhandledRejection', (e) => {
      if (netLog.classify(e) !== 'cancelled') telemetry.crash(e);
      ctx.log('app: unhandled: ' + ((e && e.stack) || e));
    });
    audio = new AudioBridge({ log: ctx.log });
    ctx.outbox = createOutbox();
    ctx.callLeftovers = new CallLeftovers({ root: ctx.files.callSounds });
    dictation = createDictation();
    ctx.callNotes = new CallNotes({ dir: ctx.files.callRecordings, leftovers: ctx.callLeftovers, dictation });
    ctx.everything = createEverything();
    ctx.linkNotes = new LinkNotes({
      link: ctx.link,
      history: ctx.history,
      attachments: ctx.attachments,
      dictation: () => dictation,
      inCall: (id) => !!(call && call.active() && call.controller().callId === id),
      changed: (id) => {
        ctx.prefs.set('historyRevision', Date.now());
        ctx.emit('notes', id);
      },
      problem: (p) => problemNotice(p),
      log: ctx.log,
    });
    ctx.telemetry.desk = { has: () => ctx.outbox.deskHas(), lost: () => ctx.outbox.deskLost(), stuck: () => ctx.outbox.deskStuck() };
    // Technical data goes only while nothing the user waits for is going on.
    ctx.telemetry.busy = () => {
      const s = dictation.session;
      return dictation.busy() || dictation.sendingNotes.size > 0 || [s.refine, s.assistant].includes('running');
    };
    ctx.telemetry.callWait = callWait;
    ctx.telemetry.counts = async () => ({ waiting: (dictation.hasSavedRecording() ? 1 : 0) + ctx.callNotes.kept().length, queued: (await ctx.outbox.queued()).length });
    transcripts = require('./transcript').createTranscripts({ ctx, audio, preload: PRELOAD, problem: (p) => problemNotice({ id: '', ...p }), talking: () => (translator && translator.talk() ? translator.talk().record.id : '') });
    translator = require('./translator').createTranslator({ ctx, audio, preload: PRELOAD, showConversation: (id) => transcripts.open(id), openSettings: (page) => openMain(page) });
    panel = createPanel();
    try {
      call = require('./call').createCall({ ctx, audio, shell: callShell() });
      let wasActive = false;
      call.onChange((snap) => {
        for (const fn of callListeners) fn(snap);
        if (!!snap.active !== wasActive) {
          wasActive = !!snap.active;
          registerHotkeys(); // The headset's play/pause key sends only during a call.
          // The call's failures, if any, go to the assistant once the end of the call is through.
          if (!wasActive && ctx.outbox.failuresWaiting() > 0) ctx.outbox.schedule(60_000);
        }
      });
    } catch (e) {
      ctx.log(`app: hands-free unavailable (${e.message})`);
      call = null;
    }
    // Updates from GitHub (Settings → About → Check for updates; a banner on Home when there's one).
    updater = new Updater({
      prefs: ctx.prefs,
      log: ctx.log,
      version: app.getVersion(),
      appPath: appPathOf(app.getPath('exe')),
      ...(flavor.beta ? { feed: 'https://' + flavor.cloudHost + '/beta/latest.json', bundleId: flavor.bundleId } : {}),
      notify: (version) => {
        const { Notification } = require('electron');
        if (!Notification.isSupported()) return;
        const n = new Notification({ title: `Update to ${flavor.name} ${version} available`, body: 'Open the app and click Update.' });
        n.on('click', () => openMain('home'));
        n.show();
      },
      quit: () => app.quit(),
    });
    // Packaged apps check on their own; a run from the repo (and the e2e runs) only when asked.
    if (app.isPackaged && !process.env.DD_E2E && (!flavor.beta || flavor.cloudHost)) updater.start();
    try {
      require('./api').registerApi(ctx, appShell());
    } catch (e) {
      ctx.log(`app: settings API not loaded (${e.message})`);
    }
    registerHotkeys();
    ctx.on('settings', (key) => {
      if (key === HOTKEY || key === CALL_HOTKEY) registerHotkeys();
    });
    // It answers again: what waited goes now.
    ctx.link.on('status', async ({ ready }) => {
      if (ready && (ctx.outbox.failuresWaiting() > 0 || (await ctx.outbox.waiting()))) ctx.outbox.worked();
      if (ready) ctx.everything.kick();
    });
    ctx.link.start();
    transcripts.finishLeft();
    for (const url of pendingUrls.splice(0)) handleUrl(url);
    if (process.env.DD_E2E) {
      global.__dd = { ctx, audio, dictation: () => dictation, panel: () => panel, call: () => call, openMain, panelAction, startCall, toggleDictation, mainWindow: () => mainWindow, activation, updater: () => updater, transcripts: () => transcripts, translator: () => translator, handleUrl };
      const done = (code, message) => {
        const line = message + '\n';
        if (process.env.DD_TRACE) fs.appendFileSync(process.env.DD_TRACE, line);
        // A normal quit can wait on a renderer (a microphone, a capture); a test run mustn't.
        try {
          fs.writeSync(1, line);
        } catch {}
        process.reallyExit(code);
      };
      require(process.env.DD_E2E)(global.__dd).then(
        () => done(0, `E2E ${path.basename(process.env.DD_E2E)}: OK`),
        (e) => done(1, 'E2E FAILED: ' + (e && e.stack ? e.stack : e)),
      );
      return;
    }
    if (!ctx.prefs.get('onboarded', false) || !openrouter.hasKey(ctx.vault)) openMain('welcome');
    setInterval(async () => {
      try {
        // Not the attachments of a note still queued.
        const queued = new Set((await ctx.outbox.queued()).map((n) => n.recordingId || n.id));
        ctx.attachments.prune(queued);
        ctx.archive.prune();
      } catch {}
    }, 6 * 3600_000);
    // Notes not sent yet, and failures not reported: a try now, and when the Mac wakes up.
    ctx.outbox.kick();
    await dictation.settleNothing().catch((e) => ctx.log(`dictation: ${e.message}`));
    await ctx.callNotes.adopt(); // What a call left that the app quit in.
    // A recording left from before (the app quit while recording or writing it down): say so.
    if (dictation.hasSavedRecording())
      problemNotice({ id: ctx.prefs.get('sessionId', ''), title: 'Recording not written down', text: 'A saved recording is waiting. Open ' + flavor.name + ' to retry or discard it.' });
    // An update that didn't install is over once another version runs.
    if (ctx.telemetry.state.get('version', '') !== app.getVersion()) {
      telemetry.settled('update', 'update');
      ctx.telemetry.state.set('version', app.getVersion());
    }
    ctx.telemetry.kick();
    ctx.everything.kick();
    powerMonitor.on('resume', () => {
      ctx.link.renew(); // Its connection didn't live through the sleep.
      ctx.link.look();
      ctx.outbox.kick();
      ctx.telemetry.kick();
      ctx.everything.kick();
    });
    app.on('did-become-active', () => ctx.telemetry.kick());
    if (ctx.netState)
      ctx.netState.watch((online) => {
        if (!online) return;
        ctx.link.renew();
        ctx.link.look();
        ctx.outbox.kick();
        ctx.telemetry.kick();
        ctx.everything.kick();
      });
  }

  // ---------------------------------------------------------------- the outbox

  /** How long what waits since then still waits for a call (CallWait); 0: it goes. */
  function callWait(since, longest) {
    return call ? call.waits(since, longest) : 0;
  }

  function createOutbox() {
    return new Outbox({
      prefs: ctx.prefs,
      notes: async () => ctx.history.list(300, 0).map((e) => e.json),
      sendNote: (id, mode) => dictation.sendNote(id, mode || 'AUTO'),
      update: (id, change) => dictation.update(id, change),
      notify: (p) => problemNotice(p),
      who: () => ctx.link.who(),
      tell: (text, id) => ctx.link.send({ t: 'report', id, text, files: [] }),
      takesReports: () => ctx.link.accepts('report'),
      inCall: () => !!(call && call.active()),
      callWait,
      readLog: () => netLog.read(),
      app: flavor.name + ' ' + app.getVersion() + ' (macOS ' + (process.getSystemVersion ? process.getSystemVersion() : '') + ')',
      requestId: () => newId(),
      log: ctx.log,
    });
  }

  // ---------------------------------------------------------------- send everything

  function createEverything() {
    const name = () => flavor.name + ' ' + app.getVersion() + ' (macOS ' + (process.getSystemVersion ? process.getSystemVersion() : '') + ')';
    return new Everything({
      dir: ctx.files.everything,
      state: new FilePrefs(ctx.files.everything + '.json'),
      link: ctx.link,
      requestId: () => newId(),
      technical: () => {
        let notes;
        try {
          notes = ctx.history.list(100, 0).map((e) => steps(e.json)).join('\n');
        } catch (e) {
          notes = `(couldn't be read: ${e.name})`;
        }
        return `${name()}\nSpeech model: ${ctx.profile.fixedModel()}\nTechnical data: ${ctx.telemetry.line()}\n\n== Recent notes: steps ==\n${notes}\n\n== Technical data not sent yet ==\n${ctx.telemetry.read()}\n\n== Network log ==\n${netLog.report(name(), netLog.read())}`;
      },
      calls: () => handsFreeLog.read(ctx.files.handsFreeLog),
      // The dictation's recording that isn't written down (there's at most one), else the newest a call left.
      recording: async () => {
        if (!dictation.hasSavedRecording() || (await dictation.nothingRecorded())) return ctx.callNotes.newest();
        return { id: ctx.prefs.get('recordingId', '') || ctx.prefs.get('sessionId', ''), bytes: dictation.pending.length(), read: () => fs.promises.readFile(ctx.files.recording) };
      },
      inCall: () => !!(call && call.active()),
      callWait,
      onChange: () => ctx.emit('settings', 'everything'),
      log: ctx.log,
    });
  }

  // ---------------------------------------------------------------- dictation

  function createDictation() {
    const d = new Dictation({
      prefs: ctx.prefs,
      vault: ctx.vault,
      log: ctx.log,
      pending: new FilePendingAudio(ctx.files.recording),
      microphone: {
        start: (onFrame, onFail) =>
          audio.micStart({ call: false, deviceId: ctx.prefs.get(MIC, '') }, onFrame, (why) => onFail(new Error(why))),
        stop: () => audio.micStop(),
      },
      hasKey: () => openrouter.hasKey(ctx.vault),
      transcribe: (wav, words, model, opts) => ctx.openRouter.transcribe(wav, model || ctx.profile.fixedModel(), words, opts),
      decide: (t, o) => ctx.decide(t, o),
      templates: () => ctx.templates.names(),
      refine: (text, o) => ctx.refine(text, o),
      refineModel: () => require('../core/text-model').model(ctx.prefs),
      link: ctx.link,
      send: (note, text, request) => ctx.linkNotes.send(note, text, request),
      took: (id) => ctx.linkNotes.took(id),
      outbox: ctx.outbox,
      openLink: (url) => openExternal(url),
      insert: async (text) => {
        await focusBack();
        const r = await insertion.insert(text, { method: ctx.prefs.get(INSERT_METHOD, 'paste'), log: ctx.log });
        if (r.how === 'copied') return { how: 'copied', reason: 'permission' };
        return { how: r.how, clipboard: false };
      },
      replaceInPlace: async (oldText, newText) => {
        await focusBack();
        const r = await insertion.replace(oldText, newText, { method: ctx.prefs.get(INSERT_METHOD, 'paste'), log: ctx.log });
        return r ? { how: r.how, clipboard: false } : null;
      },
      copy: (text) => clipboard.writeText(text),
      loadNote: (id) => ctx.history.load(id),
      saveNote: (note) => {
        ctx.history.saveJson(note);
      },
      attachments: {
        pendingCount: () => ctx.attachments.pending().length,
        claimPending: (id) => ctx.attachments.claimPending(id),
        clearPending: () => ctx.attachments.clearPending(),
      },
      openAttach: () => attachMenu(),
      archiveAudio: (id, pending) => {
        const file = pending && (pending.file || pending.path);
        if (file && fs.existsSync(file)) ctx.archive.retain(id, file);
      },
      startCall: ({ pcm }) => startCall({ seed: pcm }),
    });
    d.on('change', (snap) => {
      showPanel(panelModel(snap));
    });
    d.on('notice', (text) => ctx.log(`dictation: ${text}`));
    d.on('notes', (id) => ctx.emit('notes', id));
    // Fail loudly: a recording not written down or a note not sent is a notification too.
    d.on('needsLink', () => openMain('assistant'));
    d.on('problem', (p) => problemNotice(p));
    d.on('resolved', (id) => clearProblem(id));
    return d;
  }

  /** One notification per note that wasn't written down or sent, until it's resolved; a click opens the note. */
  const problems = new Map();
  function problemNotice({ id, title, text }) {
    try {
      const { Notification } = require('electron');
      if (!Notification.isSupported()) return;
      clearProblem(id);
      const n = new Notification({ title, body: text });
      n.on('click', () => openMain(id ? 'note:' + id : 'home'));
      n.show();
      if (id) problems.set(id, n);
      ctx.log(`problem: ${title}: ${text}`);
    } catch (e) {
      ctx.log(`problem notification: ${e.message}`);
    }
  }

  function clearProblem(id) {
    const n = id && problems.get(id);
    if (!n) return;
    problems.delete(id);
    try {
      n.close();
    } catch {}
  }

  function toggleDictation() {
    if (call && call.active()) return call.sendNow();
    dictation.toggle();
  }

  /** 📎 while recording: paste what you copied, or attach a file. */
  async function attachMenu() {
    const copied = await clipboard.readText().catch(() => '');
    const menu = Menu.buildFromTemplate([
      {
        label: 'Paste what you copied',
        enabled: !!copied.trim(),
        click: () => {
          try {
            ctx.attachments.addText(copied);
            dictation.touch && dictation.touch();
          } catch (e) {
            ctx.log(`attach: ${e.message}`);
          }
        },
      },
      {
        label: 'Attach a file…',
        click: async () => {
          app.focus({ steal: true });
          const r = await dialog.showOpenDialog({
            properties: ['openFile', 'multiSelections'],
            filters: [{ name: 'Images, PDFs, text', extensions: ['png', 'jpg', 'jpeg', 'heic', 'gif', 'webp', 'pdf', 'txt', 'md', 'csv', 'json'] }, { name: 'All files', extensions: ['*'] }],
          });
          for (const f of r.filePaths || []) {
            try {
              await ctx.attachments.addFile(f);
            } catch (e) {
              dialog.showMessageBox({ type: 'warning', message: e.message });
            }
          }
          if (!mainWindow || !mainWindow.isVisible()) app.hide(); // Back to the app you dictate into.
          dictation.touch && dictation.touch();
        },
      },
    ]);
    menu.popup({ window: panel });
  }

  // ---------------------------------------------------------------- the floating panel

  function createPanel() {
    const win = new BrowserWindow({
      type: 'panel',
      width: 320,
      height: 60,
      frame: false,
      transparent: true,
      resizable: false,
      movable: true,
      hasShadow: false,
      focusable: false,
      acceptFirstMouse: true,
      alwaysOnTop: true,
      skipTaskbar: true,
      fullscreenable: false,
      show: false,
      webPreferences: { preload: PRELOAD, contextIsolation: true, sandbox: true },
    });
    win.setAlwaysOnTop(true, 'floating');
    win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true, skipTransformProcessType: true });
    // A click on the panel must never make the app active: that brought its main window in front
    // of the app you're typing in, and Insert's ⌘V went to it.
    const nonActivating = (when) => {
      try {
        const mac = nativeMac.load();
        if (mac) wlog(`panel: non-activating (${when})`, mac.preventActivation(win.getNativeWindowHandle()));
      } catch (e) {
        wlog(`panel: couldn't make it non-activating (${when})`, e.message);
      }
    };
    nonActivating('created');
    win.on('show', () => nonActivating('shown'));
    win.loadFile(path.join(RENDERER, 'panel.html'), { query: { app: flavor.name } });
    win.on('moved', () => {
      const [x, y] = win.getPosition();
      ctx.prefs.set('panelX', x);
      ctx.prefs.set('panelY', y);
    });
    const mine = (e) => !win.isDestroyed() && e.sender === win.webContents;
    ipcMain.on('panel:ready', (e) => mine(e) && showPanel(panelModel(dictation.snapshot())));
    ipcMain.on('panel:action', (e, id) => {
      if (!mine(e)) return;
      activation.quiet(); // Should a click on the panel still activate the app: no window for that.
      wlog(`panel: ${id === 'touch' ? 'cursor on it' : 'click on ' + id}`, activeNow());
      panelAction(id);
    });
    ipcMain.on('panel:size', (e, w, h, visible) => {
      if (!mine(e)) return;
      if (!visible) return win.isVisible() && win.hide();
      placePanel(win, w, h);
      if (!win.isVisible()) win.showInactive();
    });
    return win;
  }

  function placePanel(win, w, h) {
    const x0 = ctx.prefs.get('panelX', null);
    const y0 = ctx.prefs.get('panelY', null);
    let x, y;
    if (x0 === null || y0 === null) {
      const area = screen.getDisplayNearestPoint(screen.getCursorScreenPoint()).workArea;
      x = Math.round(area.x + (area.width - w) / 2);
      y = Math.round(area.y + area.height - h - 28);
    } else {
      const area = screen.getDisplayNearestPoint({ x: x0, y: y0 }).workArea;
      x = Math.min(Math.max(x0, area.x), area.x + area.width - w);
      y = Math.min(Math.max(y0, area.y), area.y + area.height - h);
    }
    win.setBounds({ x, y, width: Math.max(60, w), height: Math.max(30, h) });
  }

  function showPanel(model) {
    if (panel && !panel.isDestroyed()) panel.webContents.send('panel', model);
  }

  function panelAction(id) {
    const d = dictation;
    switch (id) {
      case 'stop':
        return d.stop();
      case 'refine':
        return d.tapRefine();
      case 'assistant':
        return d.tapSend();
      case 'call':
        return d.call();
      case 'attach':
        return d.attach();
      case 'insert':
        return d.insert();
      case 'insertReply':
        return d.insertReply();
      case 'close':
        return d.close();
      case 'touch':
        return d.touch && d.touch();
      case 'icon':
        if (d.hasSavedRecording && d.hasSavedRecording()) return openMain('home');
        return d.toggle();
    }
  }

  // ---------------------------------------------------------------- hands-free

  function startCall({ seed = null } = {}) {
    if (!call) return dialog.showMessageBox({ type: 'warning', message: 'Hands-free is not available in this build.' });
    // While dictating, the call takes the dictation over (as 📞 does), so they never share the microphone.
    if (!seed && dictation.snapshot().state === 'recording') return dictation.call();
    if (call.active()) return;
    if (!ctx.link.configured()) {
      openMain('assistant');
      return;
    }
    call.start({ seed });
  }

  /** What the call controller gets from the Mac. */
  function callShell() {
    return {
      openMain: (page) => openMain(page),
      panelPosition: () => (panel && panel.isVisible() ? panel.getPosition() : null),
      log: ctx && ctx.log,
    };
  }

  // ---------------------------------------------------------------- hotkeys

  function registerHotkeys() {
    globalShortcut.unregisterAll();
    const problems = {};
    const add = (key, fallback, fn) => {
      const accel = ctx.prefs.get(key, fallback);
      if (!accel) return;
      try {
        if (optionOnly(accel)) problems[key] = `macOS doesn't allow a shortcut with only ⌥ or ⌥⇧: add ⌃ or ⌘`;
        else if (!globalShortcut.register(accel, fn)) problems[key] = `${accel} couldn't be set: another app uses it, or macOS doesn't allow it`;
      } catch (e) {
        problems[key] = `${accel}: ${e.message}`;
      }
    };
    add(HOTKEY, DEFAULT_HOTKEY, () => toggleDictation());
    add(CALL_HOTKEY, DEFAULT_CALL_HOTKEY, () => (call && call.active() ? call.end() : startCall()));
    // The headset's play/pause key sends during a call, as on Android (macOS needs Accessibility).
    if (call && call.active() && insertion.accessibility(false)) {
      try {
        globalShortcut.register('MediaPlayPause', () => call.sendNow());
      } catch {}
    }
    for (const [k, v] of Object.entries(problems)) ctx.log(`hotkey: ${v}`);
    hotkeyProblems = problems;
    return problems;
  }
  let hotkeyProblems = {};

  /** ⌥ or ⌥⇧ as the only modifiers: macOS 15 refuses such global shortcuts. */
  function optionOnly(accel) {
    const parts = String(accel).split('+').slice(0, -1).map((p) => p.toLowerCase());
    const mods = parts.filter((p) => !['alt', 'option', 'shift'].includes(p));
    return parts.some((p) => p === 'alt' || p === 'option') && mods.length === 0;
  }

  function setHotkey(key, fallback, accel) {
    const before = ctx.prefs.get(key, fallback);
    ctx.prefs.set(key, accel || '');
    const problems = registerHotkeys();
    if (problems[key]) {
      ctx.prefs.set(key, before);
      registerHotkeys();
      return { ok: false, error: problems[key] };
    }
    return { ok: true };
  }

  // ---------------------------------------------------------------- the main window

  function openMain(page = 'home') {
    wlog(`main window: open (${page})`, caller(new Error().stack));
    if (mainWindow && !mainWindow.isDestroyed()) {
      mainWindow.webContents.send('navigate', page);
      mainWindow.show();
      mainWindow.focus();
      app.focus({ steal: true });
      return mainWindow;
    }
    mainWindow = new BrowserWindow({
      width: 980,
      height: 720,
      minWidth: 720,
      minHeight: 520,
      title: flavor.name,
      titleBarStyle: 'hiddenInset',
      show: false,
      webPreferences: { preload: PRELOAD, contextIsolation: true, sandbox: true },
    });
    mainWindow.loadFile(path.join(RENDERER, 'app.html'), { query: { page, app: flavor.name } });
    mainWindow.once('ready-to-show', () => {
      mainWindow.show();
      app.focus({ steal: true });
    });
    // Links open in the browser, never inside the app.
    mainWindow.webContents.setWindowOpenHandler(({ url }) => {
      openExternal(url);
      return { action: 'deny' };
    });
    // Only the app's own page: a dropped file or a link mustn't replace it (or get its API).
    const appPage = require('url').pathToFileURL(path.join(RENDERER, 'app.html')).href;
    mainWindow.webContents.on('will-navigate', (e, url) => {
      if (url.split(/[?#]/)[0] === appPage) return;
      e.preventDefault();
      if (!url.startsWith('file:')) openExternal(url);
    });
    for (const ev of ['show', 'focus', 'restore']) mainWindow.on(ev, () => wlog(`main window: ${ev}`, activeNow()));
    for (const ev of ['show', 'restore']) mainWindow.on(ev, () => ctx.link.look()); // Text to insert that came meanwhile.
    mainWindow.on('closed', () => {
      mainWindow = null;
      registerHotkeys(); // In case the shortcut recorder was still listening.
    });
    mainWindow.webContents.on('did-start-navigation', (e) => e.isMainFrame && !e.isSameDocument && registerHotkeys());
    return mainWindow;
  }

  function openExternal(url) {
    if (/^(https?:|x-apple\.systempreferences:|mailto:)/.test(String(url))) shell.openExternal(url);
  }

  /**
   * A click on the panel or a notification made this app the active one: the focus goes back to
   * the app you were typing in before Insert presses ⌘V, so the text lands in your field.
   */
  async function focusBack() {
    const how = await giveFocusBack({ mac: nativeMac.load(), hide: () => app.hide(), sleep });
    if (how === 'deactivated' || how === 'hidden') ctx.log(`insert: gave the focus back to your app first (${how})`);
    wlog('insert: focus', how === 'not-active' ? 'your app had it' : how);
  }

  // ---------------------------------------------------------------- a link you opened

  /** dictate-delegate://…/#key: says where it leads, and asks first. */
  async function handleUrl(url) {
    const say = (options) => {
      const w = openMain('assistant');
      return dialog.showMessageBox(w, options);
    };
    let cloud = null;
    try {
      cloud = cloudLib.parseLink(url);
    } catch (e) {
      return say({ type: 'warning', message: e.message });
    }
    // An invitation or a sign-in: the page shows which server it is and what it does, and asks.
    if (cloud) return void openMain('access:' + encodeURIComponent(JSON.stringify(cloud)));
    let to;
    try {
      to = hostOf(parse(url).address);
    } catch (e) {
      return say({ type: 'warning', message: e.message });
    }
    const { link } = ctx;
    const { response } = await say({
      type: 'question',
      message: tr('Connect to %1$s?', to),
      detail: tr('Calls, dictations for your assistant, files, text to insert and failure reports then go over one connection to that address.') + (link.configured() ? ' ' + tr('It replaces %1$s (%2$s).', link.who(), link.host()) : ''),
      buttons: [tr('Connect'), tr('Cancel')],
      defaultId: 0,
      cancelId: 1,
    });
    if (response !== 0) return;
    let r;
    try {
      if (call && call.active()) throw new Error(tr('A call is on. End it first.'));
      r = { ok: true, message: await ctx.connect(url) };
    } catch (e) {
      r = { ok: false, message: e.message };
    }
    openMain('assistant').webContents.send('event', 'link', r);
  }

  // ---------------------------------------------------------------- what the settings window may ask

  function appShell() {
    return {
      startDictation: () => (call && call.active() ? null : dictation.start()),
      toggleDictation: () => toggleDictation(),
      startCall: () => startCall(),
      callAvailable: () => !!call,
      // The shortcut recorder listens: the app's own shortcuts mustn't fire meanwhile.
      suspendHotkeys: (on) => {
        if (on) globalShortcut.unregisterAll();
        else registerHotkeys();
        return true;
      },
      endCall: () => call && call.end(),
      sendNow: () => call && call.sendNow(),
      updater: () => updater,
      callSnapshot: () => (call ? call.snapshot() : null),
      onCallChange: (fn) => {
        callListeners.add(fn);
        return () => callListeners.delete(fn);
      },
      hotkey: () => ctx.prefs.get(HOTKEY, DEFAULT_HOTKEY),
      setHotkey: (a) => setHotkey(HOTKEY, DEFAULT_HOTKEY, a),
      callHotkey: () => ctx.prefs.get(CALL_HOTKEY, DEFAULT_CALL_HOTKEY),
      setCallHotkey: (a) => setHotkey(CALL_HOTKEY, DEFAULT_CALL_HOTKEY, a),
      hotkeyProblems: () => hotkeyProblems,
      permissions: () => ({
        microphone: process.platform === 'darwin' ? systemPreferences.getMediaAccessStatus('microphone') : 'granted',
        accessibility: insertion.accessibility(false),
        notifications: require('electron').Notification.isSupported(),
      }),
      requestMicrophone: async () => (process.platform === 'darwin' ? systemPreferences.askForMediaAccess('microphone') : true),
      requestAccessibility: () => insertion.accessibility(true),
      openTranscript: () => {
        transcripts.open();
        return true;
      },
      openTranslator: () => {
        translator.open();
        return true;
      },
      openPrivacySettings: (kind) => {
        const pane = { microphone: 'Privacy_Microphone', accessibility: 'Privacy_Accessibility' }[kind];
        openExternal(pane ? `x-apple.systempreferences:com.apple.preference.security?${pane}` : 'x-apple.systempreferences:com.apple.preference.notifications');
      },
      micDevices: () => audio.micDevices(),
      systemVoices: () => audio.voices(),
      openExternal: (url) => openExternal(url),
      copy: (text) => clipboard.writeText(String(text)),
      chooseFile: async (opts = {}) => {
        const r = await dialog.showOpenDialog(mainWindow || undefined, { properties: ['openFile'], ...opts });
        return r.canceled ? null : r.filePaths[0];
      },
      saveFile: async (opts = {}) => {
        const r = await dialog.showSaveDialog(mainWindow || undefined, opts);
        return r.canceled ? null : r.filePath;
      },
      testInsert: async (text) => {
        app.hide();
        await new Promise((r) => setTimeout(r, 400));
        return insertion.insert(text, { method: ctx.prefs.get(INSERT_METHOD, 'paste'), log: ctx.log });
      },
      /** A conversation or live transcript is running (it would write its file again). */
      listening: () => {
        const l = transcripts && transcripts.live();
        if (l && l.giveUp) l.giveUp(); // Last words still waiting for a connection: not any more.
        return !!(translator && translator.running()) || !!(transcripts && transcripts.recording());
      },
      dictationState: () => ({ ...dictation.snapshot(), hasSavedRecording: dictation.hasSavedRecording(), recordingId: ctx.prefs.get('recordingId', '') }),
      callNotes: () => ctx.callNotes,
      refineNote: (id, template) => dictation.refineNote(id, template),
      sendNote: (id, mode) => dictation.sendNote(id, mode || 'USER'),
      updateNote: (id, change) => dictation.update(id, change),
      // Send report: what failed goes now, or as soon as the service takes messages again.
      sendReport: async (what, why) => {
        ctx.outbox.askReport(what, why);
        return (await ctx.outbox.flush(true)) && !ctx.outbox.failures().some((f) => f.kind === 'asked'); // What failed meanwhile is another report's.
      },
      retryRecording: () => dictation.retry().then(() => true),
      discardRecording: () => dictation.discard().then(() => true),
      attach: () => attachMenu(),
      // Redo with a smarter model (Android's COMPARE): the kept audio becomes the pending recording
      // again, transcribed with the chosen model as a new version of the note.
      redo: async (noteId, model) => {
        if (dictation.busy() || dictation.hasSavedRecording()) throw new Error('Finish or discard the pending recording first.');
        const note = ctx.history.load(noteId);
        const recordingId = (note && note.recordingId) || noteId;
        const saved = ctx.archive.get(recordingId);
        if (!saved) throw new Error('Audio has expired or was deleted. Text is still saved.');
        fs.copyFileSync(saved, ctx.files.recording);
        ctx.prefs.set('recordingId', recordingId);
        ctx.prefs.set('sessionModel', model);
        ctx.prefs.set('sessionId', require('crypto').randomUUID());
        ctx.prefs.set('sessionCreated', Date.now());
        dictation.retry();
        return true;
      },
    };
  }
}
