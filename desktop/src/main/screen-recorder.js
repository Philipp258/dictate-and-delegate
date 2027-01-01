'use strict';
// Records the screen the pointer is on as a video, without sound, from your click on the button beside
// the camera to the next one, or to the end of the recording it belongs to. A hidden window of its own
// makes it (renderer/screen.js), so nothing that happens there touches the microphone. Each second's
// piece is written at once (core/screen-recordings.js). Nothing is looked at before or after.

const path = require('path');
const { BrowserWindow, desktopCapturer, ipcMain, screen, session } = require('electron');
const { withTimeout, tr } = require('../core/util');
const { sentence } = require('../core/places');
const { allowed, sourceOf, NotTaken } = require('./screenshot');

/** Wide enough for small letters, and few pictures: what stands on a screen is to be read, not watched. */
const MAX_WIDTH = 2560, FRAMES = 5;
/** Ten minutes of it stay below what is taken. */
const BITS = 1_000_000;
/** On some Linux desktops a question comes first: which screen. */
const START_MS = process.platform === 'linux' ? 90_000 : 15_000;
const LAST_MS = 4_000;

class ScreenRecorder {
  /** small: the small window; say(text, bad, act): told in it. */
  constructor({ ctx, hub, small, say }) {
    Object.assign(this, { ctx, hub, small, say, win: null, now: null, starting: null });
    const own = session.fromPartition('screen-recorder');
    own.setDisplayMediaRequestHandler((_request, callback) => {
      this.source().then((video) => callback({ video }), (e) => {
        if (this.starting) this.starting.why = e;
        callback();
      });
    });
    own.setPermissionRequestHandler((_w, what, answer) => answer(['media', 'display-capture'].includes(what)));
    const mine = (fn) => (e, ...a) => this.win && !this.win.isDestroyed() && e.sender === this.win.webContents && fn(...a);
    ipcMain.on('screen:ready', mine(() => this.win.webContents.send('screen:start', { width: MAX_WIDTH, frames: FRAMES, bits: BITS })));
    ipcMain.on('screen:started', mine((how) => this.starting && this.starting.begun(how)));
    ipcMain.on('screen:failed', mine((why) => (this.starting ? this.starting.failed(new Error(why)) : this.ends(why))));
    ipcMain.on('screen:piece', mine((bytes) => this.piece(Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength))));
    ipcMain.on('screen:alive', mine(() => this.now && (this.now.seen = Date.now())));
    ipcMain.on('screen:over', mine(() => this.over()));
  }

  /** The screen the pointer was on when you clicked. */
  async source() {
    const all = await desktopCapturer.getSources({ types: ['screen'], thumbnailSize: { width: 0, height: 0 } });
    const found = sourceOf(all, this.display, screen.getAllDisplays());
    if (!found) throw new Error(tr('the system gave no picture of this screen'));
    return found;
  }

  /** In the recording going on. */
  async start() {
    const r = this.hub.now;
    if (!r || r.stopped || this.starting || this.now || this.win) return;
    if (this.hub.screens.of(r.id)) return void this.say(tr('One screen recording at a time: send or delete the one that waits first.'), true);
    this.display = screen.getDisplayNearestPoint(screen.getCursorScreenPoint());
    const starting = (this.starting = { chat: r.id, why: null });
    this.hub.changed();
    let begun = null;
    try {
      if (!(await allowed())) throw new NotTaken(tr('The screen is not recorded: allow it in macOS, then restart the app. Click to allow'), true);
      const how = await withTimeout(new Promise((yes, no) => {
        Object.assign(starting, { begun: yes, failed: no });
        this.open();
      }), START_MS, tr('the system did not answer'));
      if (this.hub.now !== r || r.stopped) return void this.close(); // Stopped before it began.
      const rec = this.hub.screenBegins(r, how.at);
      begun = this.now = { rec, r, endedAt: 0, to: 0, why: '', timer: null };
      this.small.hidden(true);
      this.ctx.log(`screen recording: ${how.width} × ${how.height}, ${how.type}`);
      for (const b of starting.early || []) this.piece(b);
    } catch (e) {
      this.close();
      const why = starting.why || e;
      this.ctx.log('screen recording: not begun: ' + ((why && why.stack) || why));
      this.say(why instanceof NotTaken ? why.message : tr('The screen is not recorded: %1$s', why.message), true, why.allow ? 'allowScreen' : '');
    } finally {
      this.starting = null;
      this.hub.changed();
    }
    if (begun) {
      // Not a word from it any more: it hangs.
      begun.seen = Date.now();
      begun.watch = setInterval(() => this.now === begun && !begun.endedAt && Date.now() - begun.seen > 15_000 && this.ends(tr('No pictures came any more')), 2_000);
    }
  }

  open() {
    const win = (this.win = new BrowserWindow({
      show: false, width: 200, height: 100,
      webPreferences: { preload: path.join(__dirname, '..', 'renderer', 'preload.js'), contextIsolation: true, sandbox: true, backgroundThrottling: false, partition: 'screen-recorder' },
    }));
    win.webContents.on('render-process-gone', (_e, d) => {
      if (win !== this.win) return;
      if (this.starting && !this.now) this.starting.failed(new Error(d.reason));
      else if (this.now) {
        this.ends(tr('The part of the app that records it stopped (%1$s)', d.reason));
        this.over(); // Nothing more comes.
      }
    });
    win.webContents.on('console-message', (e) => ['warning', 'error'].includes(e.level) && this.ctx.log('screen recording: ' + e.message));
    win.loadFile(path.join(__dirname, '..', 'renderer', 'screen.html'));
  }

  piece(bytes) {
    const n = this.now;
    if (!n) return void (this.starting && (this.starting.early ||= []).push(bytes));
    n.seen = Date.now();
    if (!bytes.length || n.full) return;
    try {
      const why = this.hub.screens.add(n.rec.id, bytes);
      if (why && !n.endedAt) this.ends(why);
    } catch (e) {
      n.full = true; // What is written already stays a whole video; a hole in it wouldn't.
      this.ends(tr("It can't be written: %1$s", e.message));
    }
  }

  /** You stop it, or the recording it belongs to ends. */
  stop() {
    this.ends('');
  }

  /** reason: it ends by itself. The recording of what you say goes on. */
  ends(reason) {
    const n = this.now, why = reason && sentence(reason);
    if (!n || n.endedAt) return;
    Object.assign(n, { endedAt: Date.now(), to: n.r.session.screenEnds(n.rec.id), why });
    clearInterval(n.watch);
    this.small.hidden(false);
    if (this.win && !this.win.isDestroyed()) this.win.webContents.send('screen:stop');
    n.timer = setTimeout(() => this.over(), LAST_MS);
  }

  /** Its last piece is here. */
  over() {
    const n = this.now;
    if (!n) return;
    if (!n.endedAt) this.ends(tr('The system stopped it'));
    clearTimeout(n.timer);
    this.now = null;
    this.close();
    let made = null;
    try {
      made = this.hub.screenEnded(n.rec, { to: n.to, ms: n.endedAt - n.rec.at, why: n.why });
    } catch (e) {
      this.ctx.log('screen recording: its end could not be saved: ' + e.message); // The disk is full: the next start finds it as one that was cut off.
      made = n.rec;
    }
    if (!made) this.say(tr('Nothing of the screen was recorded. %1$s', n.why).trim(), true);
    else if (n.why) this.say(tr('The screen recording ended by itself. %1$s It waits for Delete or Send.', n.why), true);
  }

  close() {
    const { win } = this;
    this.win = null;
    if (win && !win.isDestroyed()) win.destroy();
  }

  /** What is going on: '', 'starting'. */
  state() {
    return this.starting ? 'starting' : '';
  }

  /** Nothing is on its way to the disk any more. */
  idle() {
    return !this.now;
  }
}

module.exports = { ScreenRecorder };
