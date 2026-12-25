'use strict';
// The live transcript through Soniox (your own key, or the cloud) instead of AssemblyAI: the same
// transcript, turns and file, with the translator's connection under it, which loses nothing when
// it breaks. Speakers are told apart by voice; their letters start afresh after a pause.

const { LiveTranscript } = require('../live-transcript');
const { LiveSpeech } = require('./live-speech');
const { Soniox } = require('./protocols');
const { Activity, rms } = require('./levels');

class SpokenTranscript extends LiveTranscript {
  /** access(), explain(ex): as LiveSpeech takes them. onCredits: what the cloud says meanwhile. */
  constructor({ access, explain, onCredits = () => {}, openSocket, ...rest }) {
    super({ key: '', ...rest });
    Object.assign(this, { access, explain, onCredits, openSocket });
    this.voice = new Activity();
    this.speech = null;
    this.left = 0;
    this.closers = new Set();
  }

  connect() {
    const t = this.transcript;
    const mine = () => this.speech === speech;
    // Words that come after a pause were said before it. They stay at the end all the same: a followed meeting counts the turns.
    const said = () => speech.endedAt || this.clock();
    const speaker = (v) => (v ? String.fromCharCode(64 + Math.min(26, Number(v.split('.').pop()) || 1)) : '');
    const speech = new LiveSpeech({
      service: 'soniox',
      access: this.access,
      config: Soniox.config({ mode: 'write', translate: false, voices: true }),
      explain: this.explain,
      ...(this.openSocket ? { open: this.openSocket } : {}),
      on: {
        live: (p) => {
          speech.partial = p && p.text ? { speaker: speaker(p.voice), text: p.text } : null;
          if (!mine()) return;
          this.partial = p && p.text ? { key: '', speaker: speaker(p.voice), text: p.text } : null;
          this.onChange();
        },
        line: (l) => {
          speech.partial = null;
          if (mine()) this.partial = null;
          t.turns.push({ speaker: speaker(l.voice), text: l.text, at: said() });
          this.save(t);
          this.onChange();
        },
        more() {},
        nothing: () => {
          speech.partial = null;
          if (mine()) this.partial = null;
          this.onChange();
        },
        gap: (g) => {
          if (g.lostMs < 1000) return;
          t.turns.push({ speaker: '', text: `[About ${Math.round(g.lostMs / 1000)} s of speech are missing here: the connection was lost.]`, at: said() });
          this.save(t);
        },
        credits: this.onCredits,
        state: (state, { error } = {}) => {
          if (this.state !== 'recording' && state === 'reconnecting' && speech.ending) {
            if (this.error !== this.waits) this.before = this.error; // Why it stopped is said again after it.
            this.error = this.waits = error.message + ' The last words are kept and written down once it is back.';
            return this.onChange();
          }
          if (this.state !== 'recording' && state === 'refused' && speech.ending) {
            this.error = error.message;
            return this.onChange();
          }
          if (!mine() || this.state !== 'recording') return;
          if (state === 'refused') return this.stopWith(error.message);
          this.connection = state === 'reconnecting' ? 'retrying' : state === 'connecting' ? 'connecting' : 'open';
          this.before = '';
          this.error = this.waits = error ? error.message + ' Your words are kept meanwhile.' : '';
          this.onChange();
        },
      },
    });
    this.speech = speech;
    speech.start();
  }

  audio(frame) {
    if (this.state !== 'recording' || !this.speech) return;
    this.speech.audio(Buffer.from(frame), this.voice.push(rms(frame)));
  }

  /** The app quits: what can't be sent any more is marked as missing. */
  giveUp() {
    for (const s of this.closers) s.giveUp();
  }

  closing() {
    return this.left > 0;
  }

  /** The last words are waited for; they go to the transcript they were said in. */
  endSession() {
    const s = this.speech;
    this.connection = 'closed';
    if (!s) return;
    const t = this.transcript;
    this.left++;
    s.ending = true;
    s.endedAt = this.clock();
    this.closers.add(s);
    s.close().finally(() => {
      this.closers.delete(s);
      // Words nobody finished any more are kept as they are.
      if (s.partial) {
        t.turns.push({ ...s.partial, at: s.endedAt });
        this.save(t);
      }
      if (this.error && this.error === this.waits) this.error = this.before || '';
      this.left--;
      if (this.speech === s) {
        this.speech = null;
        this.partial = null;
      }
      this.onChange();
    });
  }
}

module.exports = { SpokenTranscript };
