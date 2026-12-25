'use strict';
// The translator's windows and its channel ("translate"): choosing and starting a conversation, the
// conversation as it goes on, and the small window that floats over a video call. The conversation
// itself is core/translate/translator.js; its sound comes from the audio window as two sources, the
// microphone and what the Mac plays.

const fs = require('fs');
const path = require('path');
const { app, BrowserWindow, dialog, ipcMain, powerSaveBlocker, screen } = require('electron');
const { pathToFileURL } = require('url');
const { Translator } = require('../core/translate/translator');
const { TextModels } = require('../core/translate/text');
const { LANGUAGES } = require('../core/translate/words');
const access = require('../core/translate/access');
const { OpenRouter } = require('../core/openrouter');
const { TranscriptStore } = require('../core/live-transcript');
const { Voice, choice: voiceChoice, wavHeader, DEFAULT: DEFAULT_VOICE } = require('../core/voice');
const HandsFree = require('../core/handsfree');
const { makePlayer } = require('./call');
const nativeMac = require('./macos-native');

const RENDERER = path.join(__dirname, '..', 'renderer');
const PAGE = path.join(RENDERER, 'translate.html'),
  FLOAT = path.join(RENDERER, 'float.html');
/** The settings last used, and the floating window's (JSON). */
const PREF = 'translator',
  PREF_FLOAT = 'translatorFloat';
const PUSH_MS = 80;
/** Items a push carries; the window has the older ones. */
const RECENT = 40;
/** A voice that hasn't begun by then: the Mac's own reads. */
const VOICE_WAIT_MS = 6000;
const WHAT = 'translator';

/** Which sources each way of using it listens to. */
const WHERE = {
  call: { mode: 'talk', mic: true, system: true },
  room: { mode: 'talk', mic: true, system: false },
  mac: { mode: 'listen', mic: false, system: true },
  nearby: { mode: 'listen', mic: true, system: false },
};

/** Voices that only speak English well; other languages get one that speaks them. */
const ENGLISH_ONLY = /^(kokoro|mai-|voxtral-)/;
const MANY_LANGUAGES = 'fish-drama';
/** The Mac's voice for a language, as `say -v` knows them. */
const MAC_VOICES = { de: 'Anna', es: 'Mónica', fr: 'Thomas', it: 'Alice', pt: 'Luciana', tr: 'Yelda', ar: 'Majed', pl: 'Zosia', ru: 'Milena', uk: 'Lesya', nl: 'Xander', el: 'Melina', ro: 'Ioana', zh: 'Tingting', ja: 'Kyoko', hi: 'Lekha' };

/** A WAV file that grows while the conversation runs; its header is right after every write. */
function wavFile(file) {
  const fd = fs.openSync(file, 'w');
  fs.writeSync(fd, wavHeader(16000, 1, 0));
  let held = [],
    bytes = 0;
  const flush = () => {
    if (!held.length) return;
    const b = Buffer.concat(held);
    held = [];
    fs.writeSync(fd, b, 0, b.length, 44 + bytes);
    bytes += b.length;
    fs.writeSync(fd, wavHeader(16000, 1, bytes), 0, 44, 0);
  };
  return {
    add(pcm) {
      held.push(Buffer.from(pcm));
      if (held.length >= 50) flush();
    },
    end() {
      flush();
      fs.closeSync(fd);
    },
  };
}

function createTranslator({ ctx, audio, preload, showConversation = () => {}, openSettings = () => {} }) {
  const store = new TranscriptStore(ctx.files.transcripts);
  let win = null,
    float = null,
    talk = null,
    last = null,
    timer = null,
    full = true,
    blocker = -1,
    stopping = null;

  const read = (key, fallback) => {
    try {
      return { ...fallback, ...JSON.parse(ctx.prefs.get(key, '{}')) };
    } catch {
      return fallback;
    }
  };
  const base = () => {
    const own = app.getLocale().split('-')[0];
    const mine = LANGUAGES.some((l) => l.code === own) ? own : 'en';
    return { where: 'call', mine, theirs: mine === 'es' ? 'en' : 'es', role: '', read: false, silenceMs: 2000, service: '', keepSound: false };
  };
  const settings = () => read(PREF, base());
  const floatSettings = () => read(PREF_FLOAT, { zoom: 1, hidden: true, bounds: null });
  const save = (key, all, patch) => ctx.prefs.set(key, JSON.stringify({ ...all, ...patch }));

  const services = () => access.services({ vault: ctx.vault, cloud: ctx.cloud });
  const service = () => {
    const can = services();
    const want = settings().service;
    return can.includes(want) ? want : can[0] || '';
  };

  // ---------------------------------------------------------------- the windows hear

  const windows = () => [win, float].filter((w) => w && !w.isDestroyed());

  function push(all = false) {
    full = full || all;
    if (timer) return;
    timer = setTimeout(() => {
      timer = null;
      const t = talk || last;
      const view = t ? t.snapshot(full ? 0 : Math.min(t.chat.changedFrom(), Math.max(0, t.chat.items.length - RECENT))) : null;
      full = false;
      for (const w of windows()) w.webContents.send('translate:update', { talk: view, ...around() });
    }, PUSH_MS);
  }

  /** What surrounds the conversation: settings, what can be used, credits. */
  function around() {
    return {
      settings: settings(),
      services: services(),
      service: service(),
      cloud: { on: ctx.cloud.on(), signedIn: ctx.cloud.signedIn(), credits: ctx.cloud.credits },
      floating: !!(float && !float.isDestroyed()),
      float: { zoom: floatSettings().zoom, hidden: floatSettings().hidden },
      ended: !talk && !!last,
      problem,
    };
  }
  let problem = '';

  // ---------------------------------------------------------------- reading aloud

  function speaker() {
    let language = 'en';
    const own = () => (language === 'en' ? ctx.prefs.get('macVoice', '') : MAC_VOICES[language] || '');
    const voice = new Voice({ vault: ctx.vault, player: makePlayer(audio, ctx.prefs, own), log: (l) => ctx.log('translator voice: ' + l) });
    const say = (text, { lang, ended, fellBack }) => {
      let stopped = false;
      language = lang;
      let c = voiceChoice(ctx.prefs.get(HandsFree.VOICE, DEFAULT_VOICE.id));
      if (language !== 'en' && ENGLISH_ONLY.test(c.id)) c = voiceChoice(MANY_LANGUAGES);
      voice.prepare(c, text, VOICE_WAIT_MS).then((ready) => {
        if (stopped) return ready.stream && ready.stream.cancel();
        if (ready.fallback) fellBack(ready.fallback);
        voice.play(ready, text, { started() {}, ended: (played) => !stopped && ended(played) });
      });
      return {
        stop() {
          stopped = true;
          voice.stop();
        },
      };
    };
    say.close = () => voice.shutdown();
    return say;
  }

  // ---------------------------------------------------------------- a conversation

  async function listen(t) {
    const s = t.settings;
    await audio.mixStart(
      // Echo cancelling always, not only while reading aloud: switching it takes a new microphone, and a second of speech.
      { deviceId: ctx.prefs.get('micDevice', ''), pair: true, mic: s.mic, system: s.system, echo: s.mode === 'talk', what: WHAT },
      (mic, sys) => t.audio(mic, sys),
      (why, again) => (again ? relisten(t, why) : stopFor(t, why)),
    );
    t.solved('sound');
  }

  function stopFor(t, why) {
    ctx.log('translator: ' + why);
    pause().then(() => t.problem('sound', why));
  }

  /** The audio window died, or sends nothing: once more by itself, with a mark; again within a minute, it stops and says so. */
  async function relisten(t, why) {
    if (talk !== t || !t.running || t.relistening) return;
    const now = Date.now();
    if (now - (t.relistened || 0) < 60_000) return stopFor(t, why);
    const from = now - t.silentMs(); // Since when nothing came, not since when that was noticed.
    t.relistened = now;
    t.relistening = true;
    ctx.log('translator: no sound arrives (' + why + '); starting it again');
    audio.mixStop(WHAT);
    try {
      await listen(t);
      t.silentTicks = 0;
      if (t.running) t.soundGap(from);
      else if (!resuming) audio.mixStop(WHAT); // Paused or ended meanwhile: nothing stays open.
    } catch (ex) {
      if (ex.message !== 'stopped') stopFor(t, ex.message); // Else: paused or ended meanwhile.
    } finally {
      t.relistening = false;
    }
  }

  function awake(on) {
    if (on && blocker < 0) blocker = powerSaveBlocker.start('prevent-display-sleep');
    if (!on && blocker >= 0) {
      powerSaveBlocker.stop(blocker);
      blocker = -1;
    }
  }

  async function start() {
    if (talk) return;
    if (stopping) await stopping;
    problem = '';
    const s = settings();
    const use = service();
    if (!use) throw new Error(ctx.cloud.on() ? 'Sign in to the cloud first.' : 'Add a key first: Soniox, or OpenRouter.');
    const where = WHERE[s.where] || WHERE.call;
    const all = { ...where, where: s.where, mine: s.mine, theirs: where.mode === 'talk' ? s.theirs : '', role: where.mode === 'talk' ? s.role : '', read: where.mode === 'talk' && s.read, silenceMs: s.silenceMs, service: use, greet: s.where === 'room' };
    const text = new TextModels({ client: (kind) => new OpenRouter({ vault: ctx.vault, prefs: ctx.prefs, version: ctx.version, kind }) });
    const say = speaker();
    const t = new Translator({
      settings: all,
      store,
      text,
      say,
      log: (l) => ctx.log('translator: ' + l),
      access: async (which) => access.live({ vault: ctx.vault, cloud: ctx.cloud, service: which, silenceMs: s.silenceMs }),
      explain: (ex) => access.explain(ex, { service: use, viaCloud: ctx.cloud.on() }),
      onCredits: (c) => ctx.cloud.heard(c),
      onChange: () => push(),
    });
    if (s.keepSound) {
      try {
        t.recorder = wavFile(path.join(ctx.files.transcripts, t.record.id + '.wav'));
        t.record.sound = t.record.id + '.wav';
      } catch (ex) {
        t.problem('recorder', "The sound can't be kept: " + ex.message);
      }
    }
    t.onSilent = () => relisten(t, 'No sound arrives any more, neither from the microphone nor from the Mac. It is paused; press Resume to go on.');
    t.closeVoice = say.close;
    // Refused (credit, key): the sound stops with it.
    t.onStopped = () => {
      audio.mixStop(WHAT);
      awake(false);
    };
    // The microphone and macOS's permission first: nothing is billed while they're asked for.
    talk = t;
    last = null;
    t.state = 'starting';
    push(true);
    try {
      await listen(t);
    } catch (ex) {
      audio.mixStop(WHAT);
      if (t.recorder) t.recorder.end();
      if (t.record.sound) fs.rmSync(path.join(ctx.files.transcripts, t.record.sound), { force: true });
      if (talk === t) talk = null;
      push(true);
      if (ex.message === 'stopped') return;
      throw ex;
    }
    if (talk !== t) return audio.mixStop(WHAT); // Ended while macOS was asking.
    t.start();
    awake(true);
    ctx.log(`translator: started ${t.record.id} (${s.where}, ${all.mine}/${all.theirs || '-'}, ${use}${ctx.cloud.on() ? ', cloud' : ''}${all.role ? ', ' + all.role : ''}${all.read ? ', read aloud' : ''})`);
  }

  async function pause() {
    audio.mixStop(WHAT);
    awake(false);
    if (talk) await talk.pause();
    push();
  }

  let resuming = null;
  const resume = () => (resuming = resuming || resumeNow().finally(() => (resuming = null)));

  async function resumeNow() {
    const t = talk;
    if (!t) return;
    await t.pausing;
    if (t.running || talk !== t || t.over) return;
    await listen(t);
    if (talk !== t || t.over) return audio.mixStop(WHAT); // Ended meanwhile.
    await t.resume();
    awake(true);
    push();
  }

  function end() {
    if (stopping || !talk) return stopping;
    const t = talk;
    audio.mixStop(WHAT);
    awake(false);
    if (float && !float.isDestroyed()) float.close();
    stopping = t.finish().then((r) => {
      t.closeVoice();
      ctx.log(`translator: ended ${r.id}, ${r.turns.length} items, listened ${Math.round(t.speech.openMs / 1000)} s`);
      if (talk === t) talk = null;
      last = t;
      stopping = null;
      push(true);
      if (ctx.cloud.on()) ctx.cloud.account().catch(() => {});
    });
    return stopping;
  }

  /** A change while it runs, or of the choices for the next one. */
  async function change(patch) {
    const allowed = ['where', 'mine', 'theirs', 'role', 'read', 'silenceMs', 'service', 'keepSound'];
    const p = Object.fromEntries(Object.entries(patch || {}).filter(([k]) => allowed.includes(k)));
    save(PREF, settings(), p);
    if (talk) {
      const { where, service: _s, keepSound, ...now } = p;
      talk.change(now);
    }
    push(true);
  }

  const methods = {
    state: () => {
      const t = talk || last;
      return { talk: t ? t.snapshot(0) : null, ...around(), languages: LANGUAGES };
    },
    start,
    pause,
    resume,
    end: () => void end(),
    /** The end doesn't wait any longer for the connection. */
    giveUp: () => talk && talk.speech.giveUp(),
    /** The end couldn't be saved: once more. */
    saveAgain: () => last && last.save(true),
    change,
    /** Back to the choices, for a new conversation. */
    fresh() {
      if (last && last.problems.some((p) => p.id === 'save')) throw new Error('This conversation isn’t saved yet.');
      last = null;
      problem = '';
      push(true);
    },
    retryLine(id) {
      const t = talk || last;
      if (t) t.retryLine(id);
    },
    retryNow: () => talk && talk.speech.retryNow(),
    mute: (on) => talk && talk.change({ muted: !!on }),
    float: (on) => (on ? openFloat() : float && !float.isDestroyed() && float.close()),
    changeFloat(patch) {
      const p = {};
      if (typeof patch.zoom === 'number') p.zoom = Math.min(2, Math.max(0.7, patch.zoom));
      if (typeof patch.hidden === 'boolean') p.hidden = patch.hidden;
      save(PREF_FLOAT, floatSettings(), p);
      if (float && !float.isDestroyed()) float.setContentProtection(floatSettings().hidden);
      push();
    },
    show: () => open(),
    /** The conversation just ended, among the transcripts. */
    showSaved: () => last && showConversation(last.record.id),
    settings: (page) => openSettings(page),
  };

  const pages = [PAGE, FLOAT].map((f) => pathToFileURL(f).href);
  ipcMain.handle('translate', async (event, method, ...args) => {
    const url = ((event.senderFrame && event.senderFrame.url) || '').replace(/[?#].*$/, '');
    if (!pages.includes(url)) return { ok: false, error: 'not allowed' };
    if (!Object.prototype.hasOwnProperty.call(methods, method)) return { ok: false, error: 'Unknown method: ' + method };
    try {
      const value = await methods[method](...args);
      return { ok: true, value: method === 'state' ? value : undefined };
    } catch (ex) {
      ctx.log(`translator: ${method} failed (${(ex && ex.message) || ex})`);
      if (method === 'start' || method === 'resume') {
        problem = ex.message;
        push();
      }
      return { ok: false, error: (ex && ex.message) || String(ex) };
    }
  });
  ctx.cloud.onChange(() => push());

  // ---------------------------------------------------------------- the windows

  function hold(w) {
    w.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    w.webContents.on('will-navigate', (e) => e.preventDefault());
  }

  function open() {
    if (win && !win.isDestroyed()) {
      win.show();
      win.focus();
      return win;
    }
    win = new BrowserWindow({
      width: 900,
      height: 720,
      minWidth: 460,
      minHeight: 420,
      title: 'Translator',
      titleBarStyle: 'hiddenInset',
      show: false,
      webPreferences: { preload, contextIsolation: true, sandbox: true },
    });
    hold(win);
    win.loadFile(PAGE);
    win.once('ready-to-show', () => win.show());
    // Nothing listens without a window that shows it: closing asks, unless the small one stays.
    win.on('close', (e) => {
      if (!talk || win.closing || (float && !float.isDestroyed())) return;
      e.preventDefault();
      dialog
        .showMessageBox(win, { type: 'question', message: 'A conversation is going on.', detail: 'It is saved when it ends.', buttons: ['End it', 'Keep it in the small window', 'Cancel'], defaultId: 1, cancelId: 2 })
        .then(async (r) => {
          if (r.response === 2) return;
          win.closing = true;
          if (r.response === 1) openFloat();
          else await end();
          if (win && !win.isDestroyed()) win.close();
        });
    });
    win.on('closed', () => (win = null));
    return win;
  }

  function openFloat() {
    if (float && !float.isDestroyed()) return float.showInactive();
    const area = screen.getDisplayNearestPoint(screen.getCursorScreenPoint()).workArea;
    let b = floatSettings().bounds;
    // Where it was, if that screen is still there.
    if (b && !screen.getAllDisplays().some((d) => b.x < d.workArea.x + d.workArea.width - 60 && b.x + b.width > d.workArea.x + 60 && b.y >= d.workArea.y - 10 && b.y < d.workArea.y + d.workArea.height - 40)) b = null;
    float = new BrowserWindow({
      ...(b || { width: 620, height: 220, x: Math.round(area.x + (area.width - 620) / 2), y: area.y + area.height - 240 }),
      type: 'panel',
      minWidth: 320,
      minHeight: 110,
      frame: false,
      transparent: true,
      hasShadow: false,
      resizable: true,
      fullscreenable: false,
      skipTaskbar: true,
      alwaysOnTop: true,
      acceptFirstMouse: true,
      focusable: false,
      show: false,
      title: 'Translator, small',
      webPreferences: { preload, contextIsolation: true, sandbox: true },
    });
    const w = float;
    w.setAlwaysOnTop(true, 'screen-saver');
    w.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true, skipTransformProcessType: true });
    w.setContentProtection(floatSettings().hidden);
    hold(w);
    // A click on it mustn't take the focus from the call.
    const calm = () => {
      try {
        const mac = nativeMac.load();
        if (mac) mac.preventActivation(w.getNativeWindowHandle());
      } catch (ex) {
        ctx.log('translator: small window: ' + ex.message);
      }
    };
    calm();
    w.on('show', calm);
    const keep = () => save(PREF_FLOAT, floatSettings(), { bounds: w.getBounds() });
    w.on('moved', keep);
    w.on('resized', keep);
    w.loadFile(FLOAT);
    w.once('ready-to-show', () => {
      w.showInactive();
      push(true);
    });
    w.on('closed', () => {
      float = null;
      if (talk && (!win || win.isDestroyed())) open(); // The conversation stays visible somewhere.
      push();
    });
    push();
  }

  /** Quitting: the end as always; a connection that stays away is waited for 15 s, then what is missing is marked. */
  async function quit() {
    const t = talk;
    const late = t && setTimeout(() => t.speech.giveUp(), 15_000);
    await end();
    clearTimeout(late);
  }

  return { open, end, pause, methods, talk: () => talk, last: () => last, window: () => win, float: () => float, running: () => !!talk, quit };
}

module.exports = { createTranslator };
