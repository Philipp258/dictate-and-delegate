'use strict';
// The live transcript's window and its channel ("transcript"): Start and Pause, New, the list of
// past transcripts, and Copy or Save as Markdown. The recording itself is core/live-transcript.js;
// its audio, the microphone and what the Mac plays, comes from the audio window (AudioBridge.mixStart).

const fs = require('fs');
const os = require('os');
const path = require('path');
const { BrowserWindow, clipboard, dialog, ipcMain } = require('electron');
const { pathToFileURL } = require('url');
const { LiveTranscript, TranscriptStore, toMarkdown, PER_HOUR } = require('../core/live-transcript');
const streaming = require('../core/streaming-speech');

const PAGE = path.join(__dirname, '..', 'renderer', 'transcript.html');

function createTranscripts({ ctx, audio, preload }) {
  const store = new TranscriptStore(ctx.files.transcripts);
  let win = null;
  let live = null;
  let pushTimer = null;
  /** The window hears each change, at most every 100 ms (a turn's words change many times a second). */
  function push() {
    if (pushTimer) return;
    pushTimer = setTimeout(() => {
      pushTimer = null;
      if (win && !win.isDestroyed()) win.webContents.send('transcript:update', snapshot());
    }, 100);
  }

  function snapshot() {
    return live ? live.snapshot() : { state: 'idle', connection: 'closed', error: '', id: '', startedAt: 0, recordedMs: 0, turns: [], partial: null };
  }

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
    newTranscript() {
      audio.mixStop();
      if (live) live.finish();
      return snapshot();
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
