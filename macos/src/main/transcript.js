'use strict';
// The live transcript's window and its channel ("transcript"): Start and Pause, New, the list of
// past transcripts, and Copy or Save as Markdown. The recording itself is core/live-transcript.js;
// its audio, the microphone and what the Mac plays, comes from the audio window (AudioBridge.mixStart).
// The assistant can follow it (core/meeting.js): it gets the words, and the page it keeps shows beside them.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { BrowserWindow, clipboard, dialog, ipcMain, session, shell } = require('electron');
const { pathToFileURL } = require('url');
const { LiveTranscript, TranscriptStore, toMarkdown, PER_HOUR } = require('../core/live-transcript');
const streaming = require('../core/streaming-speech');
const { MeetingFeed, followed } = require('../core/meeting');
const { SpokenTranscript } = require('../core/translate/written');
const access = require('../core/translate/access');
const { closedOff } = require('../core/meeting-page');
const { sleep } = require('../core/util');

const PAGE = path.join(__dirname, '..', 'renderer', 'transcript.html');
/** How often it looks whether the next part is due. */
const TICK_MS = 5_000;
/** At quitting, the end of a meeting may take this long to arrive; else it goes at the next start. */
const QUIT_MS = 6_000;

function createTranscripts({ ctx, audio, preload, problem = () => {}, talking = () => '' }) {
  const store = new TranscriptStore(ctx.files.transcripts);
  let win = null;
  let live = null;
  let pushTimer = null;
  /** The meeting that is over while its last words still come. */
  let closing = null;
  let shut = null;
  /** Whether you are being asked about a link. */
  let asking = false;
  const feed = new MeetingFeed({
    link: ctx.link,
    load: (id) => load(id),
    save: (t) => store.save(t),
    page(id, html) {
      const f = pageFile(id);
      fs.writeFileSync(f + '.tmp', closedOff(html));
      fs.renameSync(f + '.tmp', f);
    },
    log: ctx.log,
    onChange: () => push(),
    onPage: (id) => win && !win.isDestroyed() && win.webContents.send('transcript:page', { id, url: pageUrlOf(id), meeting: load(id).meeting }),
    problem,
  });
  ctx.link.on('status', () => push());

  /** The window hears each change, at most every 100 ms (a turn's words change many times a second). */
  function push() {
    if (pushTimer) return;
    pushTimer = setTimeout(() => {
      pushTimer = null;
      if (win && !win.isDestroyed()) win.webContents.send('transcript:update', snapshot());
    }, 100);
  }

  function snapshot() {
    const s = live ? live.snapshot() : { state: 'idle', connection: 'closed', error: '', id: '', startedAt: 0, recordedMs: 0, turns: [], partial: null };
    const t = live && live.transcript;
    return { ...s, meeting: (t && t.meeting) || null, feed: feed.state(s.id) };
  }

  // ---------------------------------------------------------------- meeting mode

  function pageFile(id) {
    store.file(id); // Throws when it isn't a transcript's.
    return path.join(ctx.files.meetingPages, id + '.html');
  }

  /** The assistant's page for a transcript, as the window loads it; '' before there is one. */
  function pageUrlOf(id) {
    const f = id ? pageFile(id) : '';
    return f && fs.existsSync(f) ? pathToFileURL(f).href + '?v=' + fs.statSync(f).mtimeMs : '';
  }

  const recorded = () => (live && live.state === 'recording' ? live.transcript : null);

  setInterval(() => {
    const t = recorded();
    try {
      feed.keepConnected(followed(t));
      if (t && feed.due(t)) feed.send(t);
    } catch (e) {
      ctx.log('meeting: ' + e.message);
    }
  }, TICK_MS);

  /** The transcript is over: once its last words are written down they go, then the end. */
  async function endMeeting(l, t) {
    if (!followed(t)) return;
    closing = t;
    for (let i = 0; i < 35 && l.closing(); i++) await sleep(100);
    const arrived = feed.end(t);
    if (closing === t) closing = null;
    await arrived;
  }

  /** The app stopped in the middle of a meeting: nobody records it any more, so its rest and its end go now. A page it missed comes. */
  function finishLeft() {
    for (const id of store.ids()) {
      try {
        const t = store.load(id);
        feed.recall(t);
      } catch (e) {
        ctx.log('meeting: ' + id + ' not finished: ' + e.message);
      }
    }
  }

  /** What a method that changed a transcript's meeting gives the window. */
  const shownAs = (id) => ({ ...load(id), feed: feed.state(id) });

  /** What writes it down: the cloud, your AssemblyAI key, or your Soniox key. */
  function how() {
    if (ctx.cloud.on()) return 'cloud';
    if (!ctx.vault.get(streaming.ASSEMBLYAI_KEY) && ctx.vault.get(access.SONIOX_KEY)) return 'soniox';
    return 'assemblyai';
  }

  function liveTranscript() {
    const through = how();
    // Another way was chosen since (the cloud, another key): the next recording uses it.
    if (live && (live.transcript || live.through === through)) return live;
    if (through === 'soniox' || through === 'cloud') {
      const { vault, cloud } = ctx;
      live = new SpokenTranscript({
        store,
        log: ctx.log,
        onChange: push,
        access: async () => access.live({ vault, cloud, service: 'soniox', kind: 'transcript' }),
        explain: (ex) => access.explain(ex, { service: 'soniox', viaCloud: cloud.on() }),
        onCredits: (c) => cloud.heard(c),
      });
      live.through = through;
      return live;
    }
    const key = ctx.vault.get(streaming.ASSEMBLYAI_KEY);
    if (!key) throw new Error('Add a Soniox key (Settings → Models & providers) or an AssemblyAI key (Settings → Hands-free → Live transcription model) first.');
    live = new LiveTranscript({ key, store, log: ctx.log, onChange: push });
    live.through = through;
    return live;
  }

  /** A saved transcript, or the one recording now, or just over (its turns as they are). */
  function load(id) {
    if (closing && closing.id === id) return closing;
    if (live && live.transcript && live.transcript.id === id) return live.transcript;
    return store.load(id);
  }

  async function start() {
    const l = liveTranscript();
    if (l.state === 'recording') return snapshot();
    l.start();
    try {
      await audio.mixStart({ deviceId: ctx.prefs.get('micDevice', '') }, (frame) => l.audio(frame), (why) => {
        ctx.log('live transcript: ' + why);
        audio.mixStop();
        l.pause();
        l.error = why;
        push();
      });
    } catch (e) {
      l.pause();
      if (e.message === 'stopped') return snapshot(); // Pause came while it started: nothing went wrong.
      l.error = e.message;
      push();
      throw e;
    }
    return snapshot();
  }

  function pause() {
    audio.mixStop();
    if (live) live.pause();
    return snapshot();
  }

  const methods = {
    state: () => ({ ...snapshot(), perHour: PER_HOUR, how: how() }),
    start,
    pause,
    /** Ends this transcript: the next Start begins a new one. */
    newTranscript() {
      audio.mixStop();
      const t = live && live.transcript;
      if (live) live.finish();
      if (t) endMeeting(live, t).catch((e) => ctx.log('meeting: ' + e.message)); // The window needn't wait for it.
      return snapshot();
    },
    /** The assistant follows the transcript being recorded, from now on. */
    follow(id) {
      if (!live || !live.transcript || live.transcript.id !== id) throw new Error('Only the transcript being recorded can be followed.');
      feed.follow(live.transcript);
      feed.keepConnected(live.state === 'recording');
      return shownAs(id);
    },
    /** What was said until now goes, then nobody follows it. */
    unfollow(id) {
      feed.end(load(id));
      return shownAs(id);
    },
    /** What was said goes at once, with the words still being spoken. */
    sendNow() {
      feed.send(live.transcript, { now: true, partial: live.partial });
      return snapshot();
    },
    /** Something of a meeting's end didn't arrive: once more. */
    sendAgain(id) {
      feed.again(load(id));
      return shownAs(id);
    },
    /** The address of a transcript's meeting page ('' = the one recording), '' while there is none. */
    pageOf: (id) => pageUrlOf(id || (live && live.transcript ? live.transcript.id : '')),
    /** Opens the page, or the conversation about it, in the browser. */
    openPage(id) {
      const m = load(id).meeting;
      const at = (m && (m.open || m.artifact)) || '';
      if (!/^https:\/\//.test(at)) throw new Error('This meeting has no address to open.');
      return shell.openExternal(at);
    },
    list: () => store.list(),
    load: shownAs,
    copy(id) {
      clipboard.writeText(toMarkdown(load(id)));
      return true;
    },
    async save(id) {
      const t = load(id);
      const d = new Date(t.startedAt);
      const two = (n) => String(n).padStart(2, '0');
      const name = `${t.kind === 'conversation' ? 'Conversation' : 'Transcript'} ${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())} ${two(d.getHours())}.${two(d.getMinutes())}.md`;
      const r = await dialog.showSaveDialog(win, {
        defaultPath: path.join(os.homedir(), 'Documents', name),
        filters: [{ name: 'Markdown', extensions: ['md'] }, { name: 'Text', extensions: ['txt'] }],
      });
      if (r.canceled || !r.filePath) return '';
      fs.writeFileSync(r.filePath, toMarkdown(t));
      return r.filePath;
    },
    async remove(id) {
      if (talking() === id) throw new Error('This conversation is still going on: end it in the translator first.');
      if (live && live.transcript && live.transcript.id === id) throw new Error('This transcript is still being recorded: press Pause, then New, before deleting it.');
      const r = await dialog.showMessageBox(win, { type: 'warning', message: 'Delete this transcript?', detail: 'It is removed from this Mac.', buttons: ['Delete', 'Cancel'], defaultId: 1, cancelId: 1 });
      if (r.response !== 0) return false;
      feed.forget(id);
      store.remove(id);
      fs.rmSync(path.join(ctx.files.transcripts, id + '.wav'), { force: true }); // A conversation's sound, if it was kept.
      fs.rmSync(pageFile(id), { force: true });
      return true;
    },
  };

  const pageUrl = pathToFileURL(PAGE).href;
  ipcMain.handle('transcript', async (event, method, ...args) => {
    const url = ((event.senderFrame && event.senderFrame.url) || '').replace(/[?#].*$/, '');
    if (url !== pageUrl) return { ok: false, error: 'not allowed' };
    if (!Object.prototype.hasOwnProperty.call(methods, method)) return { ok: false, error: 'Unknown method: ' + method };
    try {
      return { ok: true, value: await methods[method](...args) };
    } catch (ex) {
      ctx.log(`live transcript: ${method} failed (${(ex && ex.message) || ex})`);
      return { ok: false, error: (ex && ex.message) || String(ex) };
    }
  });

  /**
   * The window's own session: nothing in it reaches the network, whatever the meeting page tries.
   * Requests are refused; what isn't one (WebRTC) finds only a proxy that isn't there.
   */
  async function shutSession() {
    const s = session.fromPartition('transcript');
    s.webRequest.onBeforeRequest({ urls: ['http://*/*', 'https://*/*', 'ws://*/*', 'wss://*/*'] }, (_d, done) => done({ cancel: true }));
    s.setPermissionRequestHandler((_wc, _what, done) => done(false));
    s.setPermissionCheckHandler(() => false);
    await s.setProxy({ mode: 'fixed_servers', proxyRules: 'http://127.0.0.1:1', proxyBypassRules: '<-loopback>' });
    return s;
  }

  /** which: a saved one to show ('' leaves it as it is). */
  function open(which = '') {
    if (win && !win.isDestroyed()) {
      if (which) win.webContents.send('transcript:show', which);
      win.show();
      win.focus();
      return win;
    }
    if (!shut) {
      shut = session.fromPartition('transcript');
      shutSession().catch((e) => ctx.log('live transcript: its session: ' + e.message));
    }
    win = new BrowserWindow({
      width: 960,
      height: 680,
      minWidth: 640,
      minHeight: 420,
      title: 'Live transcript',
      titleBarStyle: 'hiddenInset',
      show: false,
      webPreferences: { preload, contextIsolation: true, sandbox: true, session: shut },
    });
    win.loadFile(PAGE, which ? { query: { show: which } } : {});
    win.once('ready-to-show', () => win.show());
    const wc = win.webContents;
    wc.setWebRTCIPHandlingPolicy('disable_non_proxied_udp'); // WebRTC only through the proxy, which isn't there.
    // A link clicked in the page asks to go here (closedOff); the browser lets it only after a real click.
    wc.on('will-navigate', (e) => {
      e.preventDefault();
      askToOpen(e.url);
    });
    // The page itself stays where it is.
    wc.on('will-frame-navigate', (e) => {
      if (!e.isMainFrame && !String(e.url).startsWith(pathToFileURL(ctx.files.meetingPages).href + '/')) e.preventDefault();
    });
    wc.setWindowOpenHandler(() => ({ action: 'deny' }));
    // Closing the window pauses: nothing records without the window that shows it.
    win.on('closed', () => {
      win = null;
      if (live && live.state === 'recording') pause();
    });
    return win;
  }

  /** A link in a meeting page: its address can carry what was said, so you see all of it first. */
  async function askToOpen(url) {
    if (asking || !win || win.isDestroyed() || !/^https?:\/\//.test(url)) return;
    asking = true;
    try {
      const r = await dialog.showMessageBox(win, { type: 'question', message: 'Open this link in the browser?', detail: url, buttons: ['Open', 'Cancel'], defaultId: 1, cancelId: 1 });
      if (r.response === 0) await shell.openExternal(url);
    } catch (e) {
      ctx.log('meeting: link not opened: ' + e.message);
      if (win && !win.isDestroyed()) dialog.showErrorBox("The link couldn't be opened", e.message);
    } finally {
      asking = false;
    }
  }

  /** Quitting: the recording is saved as it is, and a meeting's end goes, or waits for the next start. */
  async function quit() {
    const t = live && live.transcript;
    const l = live;
    pause();
    const meeting = t && Promise.race([endMeeting(l, t), sleep(QUIT_MS)]);
    // The last words are waited for; after 15 s what is missing is marked.
    if (l && l.giveUp) {
      for (let i = 0; i < 150 && l.closing(); i++) await sleep(100);
      if (l.closing()) l.giveUp();
      for (let i = 0; i < 30 && l.closing(); i++) await sleep(100);
    }
    await meeting;
  }

  return { open, pause, quit, finishLeft, methods, feed, live: () => live, recording: () => !!live && live.state === 'recording' };
}

module.exports = { createTranscripts };
