'use strict';
// Starting and stopping, whichever way it was asked for (a shortcut, a button, the command line), and
// the sound of the recording going on: the microphone and, when switched on, what the computer plays.

const { powerSaveBlocker } = require('electron');
const { NOBODY, BUILT_IN } = require('../core/chat');
const assistants = require('../core/assistants');
const { tr } = require('../core/util');

const MIC = 'micDevice';
/** This long without a frame, and the microphone is opened again. */
const QUIET_MS = 3000;

class Recorder {
  /** hub comes later (set): it needs the microphone, this. tell(problem): shown where nobody sees the window. */
  constructor({ ctx, audio, tell }) {
    Object.assign(this, { ctx, audio, tell, hub: null, opening: null, blocker: -1 });
  }

  /** The hub's microphone. */
  part() {
    return {
      reopen: (call) => this.reopen(call),
      close: () => this.close(),
    };
  }

  live() {
    const r = this.hub.now;
    return r && !r.stopped ? r : null;
  }

  /** Throws in words when it can't begin. assistant: who it's for; goOn: the chat it goes on in. */
  async start({ assistant = NOBODY, goOn = '', aloud = false } = {}) {
    if (this.live()) return this.live();
    if (this.opening) await this.opening.catch(() => {}); // Stopped before its microphone was open: this one is a new one.
    if (this.live()) return this.live();
    if (this.updating && this.updating()) throw new Error(tr('The app is being updated. It starts again in a moment.'));
    const begin = (async () => {
      if (this.hub.now) await this.hub.next(); // The last words of the one before are still coming.
      if (this.hub.now) throw new Error(tr("The last recording isn't finished yet. Try again in a moment."));
      const r = this.hub.start(assistant, goOn, { aloud });
      await this.open(r, aloud && assistant !== NOBODY);
      return r.isOver ? null : r;
    })();
    this.opening = begin;
    try {
      return await begin;
    } finally {
      this.opening = null;
    }
  }

  /** again: it was open already, and stopped by itself. */
  async open(r, call, again = false) {
    const { hub } = this;
    this.call = call;
    const here = () => hub.now === r && !r.isOver;
    const note = (key) => (why) => {
      if (!here()) return;
      r[key] = why || '';
      hub.changed();
    };
    const warning = note('warning');
    try {
      const got = await this.audio.listenStart(
        { deviceId: this.ctx.prefs.get(MIC, ''), call, mic: true, computer: false },
        {
          frame: (pcm, byComputer) => {
            this.heardAt = Date.now();
            if (again) {
              again = false;
              const s = Math.round((Date.now() - r.goneAt) / 1000);
              this.ctx.log(`audio: sound arrives again, ${s} s are missing`);
              warning('');
              this.tell({ id: 'gone:' + r.id, page: 'chat:' + r.id, title: tr('Part of a recording is missing'), text: tr('No sound arrived for about %1$d s. What was said then is not in it. It goes on now.', s) });
            }
            r.audio(pcm, byComputer);
          },
          failed: (why) => this.lost(r, why),
          warning,
          computerStopped: (why) => {
            r.computer(false);
            note('computerNote')(why);
          },
        },
      );
      if (!here() || r.stopped) return this.audio.listenStop(); // Stopped before it was open.
      r.input = got.label || '';
      if (got.instead) warning(tr("The chosen microphone isn't there: %1$s records.", got.label || tr('the default one')));
      if (this.call !== call) this.reopen(this.call);
      this.heardAt = Date.now();
      this.watch(r);
      if (this.blocker < 0) this.blocker = powerSaveBlocker.start('prevent-app-suspension');
    } catch (e) {
      if (again) throw e;
      this.release();
      const stopped = r.stopped;
      if (here())
        if (r.bytes) hub.stop(e.message); // Something was said already: that stays.
        else hub.never(r);
      if (stopped) return undefined; // You stopped it before the microphone was open.
      throw e;
    }
    return undefined;
  }

  /** Only you end a recording. When the sound stops by itself, it's opened again until it works, and that is said meanwhile. */
  async lost(r, why) {
    const { hub } = this, here = () => hub.now === r && !r.isOver && !r.stopped;
    if (!here() || r.reopening) return;
    r.reopening = true;
    r.goneAt = this.heardAt || Date.now();
    this.ctx.log('audio: no sound any more: ' + why);
    try {
      for (let wait = 500; here(); wait = Math.min(wait * 2, 5000)) {
        r.warning = tr('Nothing is recorded right now: %1$s It is tried again by itself.', why);
        hub.changed();
        this.audio.listenStop();
        await new Promise((go) => setTimeout(go, wait));
        if (!here()) return;
        try {
          const computer = r.computerSound;
          await this.open(r, this.call, true);
          if (computer) await this.computerSound(true);
          return;
        } catch (e) {
          why = /[.!?]$/.test(e.message) ? e.message : e.message + '.';
        }
      }
    } finally {
      r.reopening = false;
    }
  }

  /** Frames come every 20 ms, also in silence. None at all: something between the microphone and here stands still. */
  watch(r) {
    clearInterval(this.watching);
    this.watching = setInterval(() => {
      if (this.hub.now !== r || r.stopped) return clearInterval(this.watching);
      const now = Date.now(), slept = now - (this.lookedAt || now) > 4000; // The computer slept: a moment for the sound to come back.
      this.lookedAt = now;
      if (slept) this.heardAt = now;
      else if (now - this.heardAt > QUIET_MS) this.lost(r, tr('no sound arrives from the microphone.'));
      return undefined;
    }, 1000);
    this.lookedAt = 0;
  }

  /** With reading aloud on, the app's own voice is kept out of the microphone. */
  reopen(call) {
    this.call = call;
    const r = this.live();
    if (!r || !this.audio.sink) return;
    this.audio.listenSwitch({ call }).then((why) => {
      if (!why || this.hub.now !== r) return;
      r.warning = why;
      this.hub.changed();
    }, (e) => this.ctx.log('microphone: ' + e.message));
  }

  close() {
    this.audio.listenStop();
    this.release();
  }

  release() {
    if (this.blocker >= 0) powerSaveBlocker.stop(this.blocker);
    this.blocker = -1;
  }

  async computerSound(on) {
    const r = this.live();
    if (!r) return;
    r.computerWait = on;
    r.computerNote = '';
    this.hub.changed();
    let why;
    try {
      why = await this.audio.listenSwitch({ computer: on });
    } catch (e) {
      why = e.message;
    }
    r.computerWait = false;
    r.computer(on && !why);
    r.computerNote = why || '';
    this.hub.changed();
  }

  // ---------------------------------------------------------------- the shortcuts

  /** The first shortcut: starts, or stops; while answers are read aloud it sends. */
  async press() {
    const r = this.live();
    if (!r) return this.begin({});
    if (r.session.view().aloud) return this.hub.send();
    return this.hub.stop();
  }

  /** The second: talks with your assistant, answers read aloud; again, and it ends. */
  async talk() {
    if (this.live()) return this.hub.stop();
    const [first = this.hub.offered().includes(BUILT_IN) ? BUILT_IN : NOBODY] = assistants.ready(this.ctx);
    if (first === NOBODY) return this.tell({ page: 'assistants', title: tr('No assistant is connected'), text: tr('Connect one in the app to talk with it.') });
    return this.begin({ assistant: first, aloud: true });
  }

  /** As start(), and what goes wrong is told. */
  async begin(how) {
    try {
      return await this.start(how);
    } catch (e) {
      this.ctx.log('recording not started: ' + e.message);
      this.tell({ page: this.hub.blocked() ? 'access' : 'home', title: tr("It isn't recording"), text: e.message });
      return null;
    }
  }
}

module.exports = { Recorder, MIC };
