'use strict';
// The live transcript's window and its channel ("transcript"): Start and Pause, New, the list of
// past transcripts, and Copy or Save as Markdown. The recording itself is core/live-transcript.js;
// its audio, the microphone and what the Mac plays, comes from the audio window (AudioBridge.mixStart).
// A transcript linked to a bb thread is a meeting (core/meeting.js): its agent gets the words, and
// the page it keeps shows beside them.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { BrowserWindow, clipboard, dialog, ipcMain, shell } = require('electron');
const { pathToFileURL } = require('url');
const { LiveTranscript, TranscriptStore, toMarkdown, PER_HOUR } = require('../core/live-transcript');
const streaming = require('../core/streaming-speech');
const { MeetingFeed } = require('../core/meeting');

const PAGE = path.join(__dirname, '..', 'renderer', 'transcript.html');

/** How often the timer checks whether the agent is due an update and whether its page changed. */
const TICK_MS = 15_000;

function createTranscripts({ ctx, audio, preload }) {
  const store = new TranscriptStore(ctx.files.transcripts);
  let win = null;
  let live = null;
  let pushTimer = null;
  /** The transcript the window shows ('' = the one recording): its meeting page is kept current. */
  let viewed = '';
  const feed = new MeetingFeed({ bb: ctx.bb, save: (t) => store.save(t), log: ctx.log, name: () => ctx.prefs.get('bbUserName', ''), onChange: () => push() });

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
    return { ...s, meeting: (t && t.meeting) || null, feed: { sending: feed.sending, error: feed.error, everyMs: feed.everyMs } };
  }

  // ---------------------------------------------------------------- meeting mode

  function pageFile(id) {
    return path.join(ctx.files.meetingPages, id + '.html');
  }

  /** The agent's page for a transcript, as the window loads it; '' before there is one. */
  function meetingPageUrl(id) {
    const f = pageFile(id);
    if (!fs.existsSync(f)) return '';
    return pathToFileURL(f).href + '?v=' + fs.statSync(f).mtimeMs;
  }

  /** A meeting that just ended: its agent finishes the page after the last message, so it's fetched for a while still. */
  let ended = null;
  const ENDED_WATCH_MS = 10 * 60_000;

  /** Sends the agent what's new when it's due, and fetches the shown meeting's page when it changed. */
  async function tick() {
    const t = live && live.transcript;
    if (t && live.state === 'recording' && feed.due(t)) await feed.send(t).catch(() => {}); // feed.error shows it.
    if (ended && Date.now() > ended.until) ended = null;
    const open = win && !win.isDestroyed();
    const ids = new Set([open ? viewed || (t ? t.id : '') : '', ended ? ended.id : '']);
    for (const id of ids) {
      if (!id) continue;
      const shown = load(id);
      if (!shown.meeting) continue;
      const page = await feed.page(shown);
      if (!page) continue;
      if (page.html !== null) fs.writeFileSync(pageFile(id), page.html);
      if (open) win.webContents.send('transcript:page', { id, url: meetingPageUrl(id), artifact: page.artifact });
    }
  }
  /** One tick at a time: a slow bb mustn't stack them. */
  let ticking = false;
  function tickOnce() {
    if (ticking) return;
    ticking = true;
    tick()
      .catch((e) => ctx.log(`meeting: the agent's page didn't load (${e.message})`))
      .finally(() => (ticking = false));
  }
  setInterval(tickOnce, TICK_MS);

  function liveTranscript() {
    if (live) return live;
    const key = ctx.vault.get(streaming.ASSEMBLYAI_KEY);
    if (!key) throw new Error('Add your AssemblyAI key first: Settings → Hands-free → Streaming transcription.');
    live = new LiveTranscript({ key, store, log: ctx.log, onChange: push });
    return live;
  }

  /** A saved transcript, or the one recording now (its turns as they are). */
  function load(id) {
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
    state: () => ({ ...snapshot(), perHour: PER_HOUR }),
    start,
    pause,
    /** Ends this transcript: the next Start begins a new one. */
    async newTranscript() {
      audio.mixStop();
      const t = live && live.transcript;
      if (live) live.finish();
      if (t && t.meeting) {
        ended = { id: t.id, until: Date.now() + ENDED_WATCH_MS };
        await feed.send(t, { ended: true });
      }
      return snapshot();
    },
    /** Links a transcript to its meeting agent's bb thread. */
    async link(id, idOrLink) {
      await feed.link(load(id), idOrLink);
      return load(id);
    },
    /** Makes a new bb thread for the transcript being recorded: its agent gets what's said from now on. */
    async startNew(id) {
      await feed.startNew(load(id));
      return load(id);
    },
    unlink(id) {
      feed.unlink(load(id));
      return load(id);
    },
    /** What was said goes to the agent at once, with the words still being spoken. */
    async sendNow() {
      const t = live.transcript;
      await feed.send(t, { now: true, partial: live.partial });
      return snapshot();
    },
    /** The window shows this transcript now: its page URL, '' if the agent wrote none yet. */
    view(id) {
      viewed = id;
      const shownId = id || (live && live.transcript ? live.transcript.id : '');
      tickOnce();
      return shownId ? meetingPageUrl(shownId) : '';
    },
    /** Opens the meeting page's claude.ai artifact in the browser. */
    openArtifact(id) {
      const link = load(id).meeting.artifact;
      if (!/^https:\/\/claude\.ai\//.test(link)) throw new Error("The meeting agent's artifact link is not a claude.ai link: " + link);
      shell.openExternal(link);
    },
    list: () => store.list(),
    load,
    copy(id) {
      clipboard.writeText(toMarkdown(load(id)));
      return true;
    },
    async save(id) {
      const t = load(id);
      const d = new Date(t.startedAt);
      const two = (n) => String(n).padStart(2, '0');
      const name = `Transcript ${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())} ${two(d.getHours())}.${two(d.getMinutes())}.md`;
      const r = await dialog.showSaveDialog(win, {
        defaultPath: path.join(os.homedir(), 'Documents', name),
        filters: [{ name: 'Markdown', extensions: ['md'] }, { name: 'Text', extensions: ['txt'] }],
      });
      if (r.canceled || !r.filePath) return '';
      fs.writeFileSync(r.filePath, toMarkdown(t));
      return r.filePath;
    },
    async remove(id) {
      if (live && live.transcript && live.transcript.id === id) throw new Error('This transcript is still being recorded: press Pause, then New, before deleting it.');
      const r = await dialog.showMessageBox(win, { type: 'warning', message: 'Delete this transcript?', detail: 'It is removed from this Mac.', buttons: ['Delete', 'Cancel'], defaultId: 1, cancelId: 1 });
      if (r.response !== 0) return false;
      store.remove(id);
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

  function open() {
    if (win && !win.isDestroyed()) {
      win.show();
      win.focus();
      return win;
    }
    win = new BrowserWindow({
      width: 960,
      height: 680,
      minWidth: 640,
      minHeight: 420,
      title: 'Live transcript',
      titleBarStyle: 'hiddenInset',
      show: false,
      webPreferences: { preload, contextIsolation: true, sandbox: true },
    });
    win.loadFile(PAGE);
    win.once('ready-to-show', () => win.show());
    win.webContents.on('will-navigate', (e) => e.preventDefault());
    // Closing the window pauses: nothing records without the window that shows it.
    win.on('closed', () => {
      win = null;
      if (live && live.state === 'recording') pause();
    });
    return win;
  }

  return { open, pause, recording: () => !!live && live.state === 'recording' };
}

module.exports = { createTranscripts };
