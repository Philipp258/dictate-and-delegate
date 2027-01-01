'use strict';
// The small window over other apps: placing it, moving it, its two heights and its width, the bar, and when it comes and
// goes. What stands in it is the Board's (core/board.js); it never takes the keyboard.

const path = require('path');
const { BrowserWindow, ipcMain, screen } = require('electron');

const { sleep } = require('../core/util');

const RENDERER = path.join(__dirname, '..', 'renderer');
const WIDTH = 480, WIDTH_MIN = 420, LOW = 158, HIGH = 340, HIGH_MIN = 190, HIGH_SHARE = 0.8, EDGE = 28;
/** The bar's height; and how much narrower it is while you talk: it has no Close button then, and the size button stays where it was. */
const BAR = 52, NARROWER = 34;
/** The line with the recording of the screen that waits, above the buttons: it is added on top, so they stay where they are. */
const STRIP = 34;
/** So long until the screen is drawn without it. */
const AWAY_MS = 150;
/** And never longer than this. */
const AWAY_MOST_MS = 3000;
/** Where it was put, how high it is unfolded, and how wide. */
const X = 'chatX', Y = 'chatY', HEIGHT = 'chatHeight', WIDE = 'chatWidth', FROM_BELOW = 'chatFromBelow';

class SmallWindow {
  /** covered(id): the app's own window is in front and shows this chat; then this one isn't needed. */
  constructor({ ctx, hub, board, covered, openExternal, onTouch = () => {} }) {
    Object.assign(this, { ctx, hub, board, covered, onTouch, bar: false, live: false, strip: 0, dragged: null, last: '', timer: null });
    const { floating } = ctx.platform;
    this.win = new BrowserWindow({
      width: WIDTH,
      height: LOW,
      frame: false,
      transparent: !this.square(),
      backgroundColor: this.square() ? '#1b1f26' : '#00000000',
      resizable: false,
      movable: true,
      hasShadow: this.square(),
      alwaysOnTop: true,
      fullscreenable: false,
      maximizable: false,
      minimizable: false,
      show: false,
      title: ctx.flavor.name,
      ...floating.options,
      webPreferences: { preload: path.join(RENDERER, 'preload.js'), contextIsolation: true, sandbox: true, backgroundThrottling: false },
    });
    const { win } = this;
    const prepare = (when) => ctx.windowLog.log('small window: ' + when, String(floating.prepare(win) || ''));
    prepare('created');
    win.on('show', () => prepare('shown'));
    win.loadFile(path.join(RENDERER, 'small.html'));
    win.on('close', (e) => {
      if (this.quitting) return;
      e.preventDefault(); // Closed by the desktop (Alt+F4, the taskbar): as with its own button.
      board.act('close');
    });
    // A crash of its page must not take the way to Stop away.
    win.webContents.on('render-process-gone', (_e, d) => {
      ctx.log(`small window: its page ended (${d.reason}); loading it again`);
      if (!win.isDestroyed()) win.webContents.reload();
    });

    const mine = (fn) => (e, ...a) => (!win.isDestroyed() && e.sender === win.webContents ? fn(...a) : undefined);
    ipcMain.on('small:ready', mine(() => {
      win.webContents.send('small:look', { square: this.square(), nativeDrag: ctx.platform.caps().floatingWindow.how === 'a window' });
      board.fresh();
      this.last = '';
      this.draw();
    }));
    ipcMain.on('small:touch', mine(() => {
      onTouch();
      board.touch();
    }));
    ipcMain.handle('small:act', mine((name, arg, more) => {
      onTouch();
      return this.hub.run(() => board.act(name, arg, more));
    }));
    ipcMain.on('chat:url', mine((url) => openExternal(url)));
    ipcMain.on('small:drag', mine((what, how, dx, dy) => this.drag(what, how, dx, dy)));
    hub.on('change', () => this.soon());
    board.on('change', () => this.soon());
    this.tick = setInterval(() => this.second(), 1000);
    // A screen was taken away or changed: it must stay where it can be reached.
    for (const e of ['display-removed', 'display-metrics-changed']) screen.on(e, () => win.isVisible() && this.place());
  }

  /** Where a window can't be see-through (no compositor), its corners are square. */
  square() {
    return !!process.env.DD_SQUARE || (process.platform === 'linux' && !!process.env.DD_E2E);
  }

  /** While the screen is recorded it isn't in the picture, where the system can leave a window out (not on Linux). */
  hidden(on) {
    if (process.platform !== 'linux' && !this.win.isDestroyed()) this.win.setContentProtection(on);
  }

  /** Out of the picture while something looks at the screen; back whatever becomes of that. */
  async away(look) {
    const { win } = this, shown = win.isVisible(), see = process.platform !== 'linux'; // There a window can't be made see-through at once.
    if (shown) {
      if (see) {
        win.setOpacity(0);
        win.setIgnoreMouseEvents(true); // A click goes to what is under it.
      } else {
        this.out = true;
        win.hide();
      }
      await sleep(AWAY_MS);
    }
    const back = () => {
      this.out = false;
      if (!shown || win.isDestroyed()) return;
      if (see) {
        win.setOpacity(1);
        win.setIgnoreMouseEvents(false);
      }
      this.soon();
    };
    // Stop is in it: where the system takes long (or asks which screen), it comes back before the picture.
    const long = setTimeout(back, AWAY_MOST_MS);
    try {
      return await look();
    } finally {
      clearTimeout(long);
      back();
    }
  }

  soon() {
    if (this.timer) return;
    this.timer = setTimeout(() => {
      this.timer = null;
      this.hub.run(() => this.draw());
    }, 40);
  }

  second() {
    const { board, hub } = this;
    if (hub.now && this.win.isVisible()) this.soon(); // The time in it.
    if (!board.id || !this.win.isVisible() || !board.idle()) return;
    const { id } = board;
    hub.close(id);
    hub.leftFailed(id);
  }

  draw() {
    const { win, board, hub } = this;
    if (win.isDestroyed() || this.out) return;
    board.show(hub.shown);
    const wanted = !!hub.shown && !this.covered(hub.shown);
    const s = hub.shown ? board.state({ visible: wanted }) : null;
    if (!s || !wanted) {
      if (win.isVisible()) win.hide();
      return;
    }
    win.webContents.send('small', s);
    const strip = s.strip ? STRIP : 0, height = (s.bar ? BAR : s.expanded ? this.high() : LOW) + strip, resized = strip !== this.strip || s.bar !== this.bar || (s.bar && s.live !== this.live);
    this.bar = s.bar;
    this.strip = strip;
    if (!this.dragged) this.live = s.live; // Ended while it was dragged: it gets its width after that.
    if (!win.isVisible()) {
      this.place(height);
      win.showInactive();
      win.moveTop();
    } else if (!this.dragged && (resized || win.getBounds().height !== height)) this.place(height);
    clearTimeout(this.again);
    if (hub.now) this.again = setTimeout(() => this.soon(), 200); // How loud it is.
  }

  area() {
    const p = this.at();
    return (p ? screen.getDisplayNearestPoint(p) : screen.getDisplayNearestPoint(screen.getCursorScreenPoint())).workArea;
  }

  /** Where you put it, null when you never did. */
  at() {
    const x = this.ctx.prefs.get(X, null), y = this.ctx.prefs.get(Y, null);
    return x === null || y === null ? null : { x, y };
  }

  high(area = this.area()) {
    return Math.max(HIGH_MIN, Math.min(Number(this.ctx.prefs.get(HEIGHT, HIGH)) || HIGH, Math.round(area.height * HIGH_SHARE)));
  }

  wide(area = this.area()) {
    const most = area.width - 16;
    return Math.min(most, Math.max(WIDTH_MIN, Number(this.ctx.prefs.get(WIDE, WIDTH)) || WIDTH));
  }

  /** At the bottom in the middle until you put it elsewhere; always whole on a screen. Low down it grows upwards. */
  place(height = this.win.getBounds().height) {
    const area = this.area(), p = this.at(), wide = this.wide(area), width = this.bar ? Math.min(wide, WIDTH) - (this.live ? NARROWER : 0) : wide;
    const x = p ? p.x : Math.round(area.x + (area.width - wide) / 2);
    // Its lower edge stays when it was put into the lower half.
    const bottom = p ? p.y + LOW : area.y + area.height - EDGE;
    const low = !p || this.ctx.prefs.get(FROM_BELOW, bottom > area.y + area.height / 2);
    // The bar stands where the small window has its buttons, so the size button stays there.
    const y = low ? bottom - (this.bar ? LOW + this.strip : height) : p.y - this.strip;
    this.bounds(area, x, y, width, height);
  }

  bounds(area, x, y, width, height) {
    const h = Math.min(height, area.height);
    this.win.setBounds({
      x: Math.round(Math.min(Math.max(x, area.x), area.x + area.width - width)),
      y: Math.round(Math.min(Math.max(y, area.y), area.y + area.height - h)),
      width,
      height: h,
    });
  }

  /** Pulled at an edge or a corner: "s", "e", "w", "se" or "sw". What isn't pulled stays where it is. */
  sized(from, how, area, dx, dy) {
    const b = { ...from };
    if (how.includes('s')) b.height = Math.max(HIGH_MIN, Math.min(from.height + dy, Math.round(area.height * HIGH_SHARE), area.y + area.height - from.y));
    if (how.includes('e')) b.width = Math.max(WIDTH_MIN, Math.min(from.width + dx, area.width - 16, area.x + area.width - from.x));
    if (how.includes('w')) {
      b.width = Math.max(WIDTH_MIN, Math.min(from.width - dx, area.width - 16, from.x + from.width - area.x));
      b.x = from.x + from.width - b.width;
    }
    return b;
  }

  drag(what, how, dx, dy) {
    const { win } = this;
    if (what === 'start') {
      this.dragged = { from: win.getBounds(), how: ['s', 'e', 'w', 'se', 'sw'].includes(how) ? how : 'move' };
      return;
    }
    const d = this.dragged;
    if (!d) return;
    if (what === 'move') {
      const at = screen.getDisplayNearestPoint(screen.getCursorScreenPoint()).workArea;
      if (d.how !== 'move') win.setBounds(this.sized(d.from, d.how, at, Math.round(Number(dx) || 0), Math.round(Number(dy) || 0))); else this.bounds(at, d.from.x + (Number(dx) || 0), d.from.y + (Number(dy) || 0), d.from.width, d.from.height);
      d.moved = true;
      return;
    }
    this.dragged = null;
    this.soon();
    if (!d.moved) return;
    const b = win.getBounds(), { prefs } = this.ctx;
    if (/[ns]/.test(d.how) && d.how !== 'move') prefs.set(HEIGHT, b.height - this.strip);
    if (/[ew]/.test(d.how) && d.how !== 'move') prefs.set(WIDE, b.width);
    // Kept as where the folded one stands: its lower edge in the lower half, else its upper one.
    const area = screen.getDisplayNearestPoint({ x: b.x, y: b.y }).workArea, low = b.y + b.height > area.y + area.height / 2;
    prefs.set(FROM_BELOW, low); // The window's height varies, so the saved place alone doesn't say which half it was put in.
    prefs.set(X, b.x);
    prefs.set(Y, low && !this.bar ? b.y + b.height - LOW : b.y + this.strip);
  }

  end() {
    this.quitting = true;
    clearInterval(this.tick);
    clearTimeout(this.timer);
    clearTimeout(this.again);
    this.board.end();
    if (!this.win.isDestroyed()) this.win.destroy();
  }
}

module.exports = { SmallWindow, X, Y, HEIGHT, WIDE };
