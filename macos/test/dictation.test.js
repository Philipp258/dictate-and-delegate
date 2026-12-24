'use strict';
// DictationService's behaviour, ported from the device tests (MvpFlowTest, PanelTest, ControlsTest
// and the dictation parts of BbFlowTest) with fakes for everything outside: the microphone, the
// speech model, Jev, the text model, the link, inserting and the notes.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { MemoryPrefs, MemoryVault } = require('../src/core/store');
const { deferred, waitFor } = require('../src/core/util');
const D = require('../src/core/dictation');
const { panelModel } = require('../src/core/panel-model');

const SPEECH = 0.0012,
  JEV = 0.00003,
  TEXT = 0.004;
const ASSISTANT_LINK = 'https://service.example/chat';

/** Timers that only move when the test says so. */
class FakeTimers {
  constructor() {
    this.now = 0;
    this.items = new Map();
    this.next = 1;
  }
  setTimeout(f, ms) {
    const id = this.next++;
    this.items.set(id, { at: this.now + ms, f });
    return id;
  }
  clearTimeout(id) {
    this.items.delete(id);
  }
  advance(ms) {
    const until = this.now + ms;
    for (;;) {
      let first = null;
      for (const [id, t] of this.items) if (t.at <= until && (!first || t.at < first[1].at)) first = [id, t];
      if (!first) break;
      this.items.delete(first[0]);
      this.now = first[1].at;
      first[1].f();
    }
    this.now = until;
  }
  /** When the earliest pending timer fires, relative to now (null: none). */
  pending() {
    let min = null;
    for (const t of this.items.values()) if (min === null || t.at < min) min = t.at;
    return min === null ? null : min - this.now;
  }
}

/** A microphone that sends 20 ms frames when the test speaks. */
class FakeMic {
  constructor() {
    this.onFrame = null;
    this.onFail = null;
    this.running = false;
    this.starts = 0;
    this.refuse = null;
  }
  async start(onFrame, onFail) {
    if (this.refuse) throw this.refuse;
    this.onFrame = onFrame;
    this.onFail = onFail;
    this.running = true;
    this.starts++;
    return this.label ? { label: this.label, rate: 16000 } : undefined;
  }
  async stop() {
    this.running = false;
  }
  /** ms of audio at this amplitude, in 20 ms frames. */
  speak(ms, amplitude = 3000) {
    for (let t = 0; t < ms; t += 20) {
      const frame = Buffer.alloc(D.FRAME_BYTES);
      for (let i = 0; i < D.FRAME_BYTES; i += 2) frame.writeInt16LE(i % 4 ? amplitude : -amplitude, i);
      this.onFrame(frame);
    }
  }
}

function harness(opt = {}) {
  const prefs = new MemoryPrefs({ model: 'microsoft/mai-transcribe-2', ...(opt.prefs || {}) });
  const vault = new MemoryVault();
  const notes = new Map();
  const timers = new FakeTimers();
  const mic = new FakeMic();
  const pending = opt.pending || new D.MemoryPendingAudio();
  let now = 1_700_000_000_000;
  const fx = {
    key: true,
    transcripts: ['um hi Jana see you at ten'],
    transcribeError: null,
    speechCost: SPEECH,
    jev: { template: 'none', cost: JEV }, // an answer, an Error or a promise; asked only with templates
    templates: [],
    replies: ['Hi Jana, see you at ten.'], // Refine's texts, or an Error / promise
    anthropic: false,
    assistant: false, // a link is set up
    assistantError: null,
    assistantGate: null,
    insert: 'inserted', // or 'pasted', 'copied', 'permission', null (refuses), 'throw'
    field: null, // a fake text field: { text } when Insert should land in one
    calls: [],
  };
  const calls = { transcribe: [], decide: [], refine: [], assistant: [], insert: [], replace: [], copy: [], call: [], links: [], notices: [], took: [], warmed: 0 };
  const clipboard = { text: 'something I still need' };
  const d = new D.Dictation({
    prefs,
    vault,
    pending,
    microphone: mic,
    clock: () => now,
    timers,
    uuid: (() => {
      let n = 0;
      return () => 'note-' + ++n;
    })(),
    requestId: () => 'request-' + (calls.assistant.length + 1).toString().padStart(3, '0'),
    hasKey: () => fx.key,
    transcribe: async (wav, words, model) => {
      calls.transcribe.push({ wav, words, model });
      if (fx.transcribeError) throw fx.transcribeError;
      const text = fx.transcripts.length > 1 ? fx.transcripts.shift() : fx.transcripts[0];
      return { text, cost: fx.speechCost };
    },
    decide: async (transcript, o) => {
      calls.decide.push({ transcript, ...o });
      const a = await fx.jev;
      if (a instanceof Error) throw a;
      return a;
    },
    templates: () => fx.templates,
    refine: async (text, o) => {
      calls.refine.push({ text, ...o });
      let r = fx.replies.length > 1 ? fx.replies.shift() : fx.replies[0];
      r = await r;
      if (r instanceof Error) throw r;
      if (fx.anthropic) return { text: r, cost: 0.003, model: 'claude-sonnet-5-5', anthropic: true, fallback: null, keyProblem: false };
      return { text: r, cost: TEXT, model: 'anthropic/claude-sonnet-5.5', anthropic: false, fallback: null, keyProblem: false };
    },
    refineModel: () => 'anthropic/claude-sonnet-5.5',
    link: { configured: () => fx.assistant, needsLink: () => fx.needsLink === true, who: () => 'Henry', open: () => ASSISTANT_LINK, host: () => 'service.example', warm: () => calls.warmed++ },
    send: async (note, text, request) => {
      calls.assistant.push({ note, text, request });
      if (fx.assistantGate) await fx.assistantGate;
      if (fx.assistantError) throw fx.assistantError;
      return { files: 0, failed: [] };
    },
    took: async (id) => calls.took.push(id),
    openLink: (url) => calls.links.push(url),
    insert: async (text) => {
      calls.insert.push(text);
      if (fx.insert === 'throw') throw new Error('gone');
      if (fx.insert === null) return null;
      if (fx.insert === 'copied' || fx.insert === 'permission') {
        clipboard.text = text;
        return { how: 'copied', reason: fx.insert === 'permission' ? 'permission' : undefined };
      }
      if (fx.field) fx.field.text += text;
      if (fx.insert === 'pasted') clipboard.text = text;
      return { how: fx.insert };
    },
    replaceInPlace: async (oldText, newText, earlier) => {
      calls.replace.push({ oldText, newText, earlier });
      if (!fx.field || !fx.field.text.includes(oldText)) return null;
      fx.field.text = fx.field.text.replace(oldText, newText);
      return { how: 'inserted' };
    },
    copy: (text) => {
      calls.copy.push(text);
      clipboard.text = text;
    },
    loadNote: async (id) => (notes.has(id) ? JSON.parse(JSON.stringify(notes.get(id))) : null),
    saveNote: async (e) => notes.set(e.id, JSON.parse(JSON.stringify(e))),
    attachments: {
      items: opt.attached || [],
      pendingCount() {
        return this.items.length;
      },
      claimPending(id) {
        const n = this.items.length;
        this.claimed = { id, n };
        this.items = [];
        return n;
      },
      clearPending() {
        this.items = [];
      },
    },
    startCall: (o) => calls.call.push(o),
    log: () => {},
  });
  d.on('notice', (t) => calls.notices.push(t));
  const h = {
    d,
    prefs,
    vault,
    notes,
    timers,
    mic,
    pending,
    fx,
    calls,
    clipboard,
    now: () => now,
    advance(ms) {
      now += ms;
      timers.advance(ms);
    },
    note() {
      return notes.get(d.session.noteId);
    },
    latest() {
      return [...notes.values()].pop();
    },
    panel() {
      return panelModel(d.snapshot());
    },
    /** Record for ms of speech, stop, wait for the transcript and Jev's template (if asked). */
    async dictate(ms = 1200) {
      await d.start();
      assert.equal(d.state, D.RECORDING, d.detail);
      mic.speak(ms);
      await d.stop();
      assert.equal(d.state, D.COPIED, d.detail);
      await d.idle();
    },
  };
  return h;
}

const steps = (e) => (e.steps || []).map((s) => s.kind);
const close = (a, b) => Math.abs(a - b) < 1e-12;

// ---------------------------------------------------------------- MvpFlowTest

test('tappedRefineCostsWhatOpenRouterReportedAndKeepsWhatYouSaid', async () => {
  const h = harness({ prefs: { profileWords: '["Jana"]' } });
  h.fx.templates = ['Weekly update'];
  await h.dictate();
  // Nothing starts by itself.
  assert.equal(h.calls.refine.length, 0);
  assert.equal(h.d.session.refine, D.IDLE);
  h.d.tapRefine();
  await h.d.idle();
  const e = h.note();
  assert.equal(e.processed, 'Hi Jana, see you at ten.');
  assert.equal(e.original, 'um hi Jana see you at ten');
  assert.equal(e.raw, 'um hi Jana see you at ten');
  assert.equal(e.text, 'Hi Jana, see you at ten.');
  assert.equal(e.version, 'processed');
  assert.equal(h.vault.get('transcript'), 'Hi Jana, see you at ten.');
  // Exactly what was reported: no fee on top.
  assert.equal(e.knownCost, '0.00523'); // Decimal strings, as Android writes them.
  assert.equal(e.steps[0].cost, '0.0012');
  assert.equal(e.unpriced, 0);
  assert.equal(e.unconfirmed, 0);
  assert.equal(e.requests, 1);
  assert.ok(close(e.jevCost, JEV));
  assert.ok(close(e.textCost, TEXT));
  assert.equal(e.textModel, 'anthropic/claude-sonnet-5.5');
  assert.equal(e.status, 'complete');
  // The activity log: speech, Jev's template answer, then Refine.
  assert.deepEqual(steps(e), ['speech', 'jev', 'refine']);
  assert.equal(e.steps[0].model, 'microsoft/mai-transcribe-2');
  assert.ok(close(e.steps[0].cost, SPEECH));
  assert.equal(e.steps[1].model, D.JEV_MODEL);
  assert.equal(e.steps[1].answer, '');
  assert.ok(close(e.steps[1].cost, JEV));
  assert.equal(e.steps[2].provider, 'openrouter');
  assert.ok(!('detail' in e.steps[2]));
  // What went out: WAV audio with the words, Jev with the dictation and the template names only.
  const speech = h.calls.transcribe[0];
  assert.equal(speech.wav.subarray(0, 4).toString('ascii'), 'RIFF');
  assert.equal(speech.wav.subarray(8, 12).toString('ascii'), 'WAVE');
  assert.equal(speech.model, 'microsoft/mai-transcribe-2');
  assert.deepEqual(speech.words, ['Jana']);
  assert.deepEqual(h.calls.decide[0], { transcript: 'um hi Jana see you at ten', templates: ['Weekly update'] });
  assert.equal(h.calls.refine[0].text, 'um hi Jana see you at ten');
  assert.equal(h.calls.refine[0].template, '');
  // The panel offers Insert refined; nothing touched the clipboard.
  assert.equal(h.d.session.refine, D.DONE);
  assert.equal(h.d.session.message, 'Refined');
  assert.equal(h.clipboard.text, 'something I still need');
  assert.deepEqual(h.calls.insert, []);
});

test('aNamedTemplateGoesToATappedRefine', async () => {
  const h = harness();
  h.fx.templates = ['Weekly update'];
  h.fx.transcripts = ['fill in my weekly update, shipped the panel'];
  h.fx.jev = { template: 'Weekly update', cost: JEV };
  h.fx.replies = ['Done: the panel\nNext: tests'];
  await h.dictate();
  // Named, but not refined until you tap ✨.
  assert.equal(h.calls.refine.length, 0);
  assert.equal(h.d.session.refine, D.IDLE);
  assert.equal(h.d.session.template, 'Weekly update');
  assert.deepEqual(h.calls.decide[0].templates, ['Weekly update']);
  assert.equal(h.note().steps[1].answer, 'Weekly update');
  h.d.tapRefine();
  await h.d.idle();
  assert.equal(h.note().template, 'Weekly update');
  assert.equal(h.calls.refine[0].template, 'Weekly update');
  // Tapped while recording: Refine waits for Jev's answer, then uses the template.
  const r = harness();
  r.fx.templates = ['Weekly update'];
  const gate = deferred();
  r.fx.jev = gate.promise;
  await r.d.start();
  r.d.tapRefine();
  r.mic.speak(600);
  await r.d.stop();
  await waitFor(() => r.calls.decide.length === 1);
  assert.equal(r.d.session.refine, D.QUEUED);
  assert.equal(r.calls.refine.length, 0);
  gate.resolve({ template: 'Weekly update', cost: JEV });
  await r.d.idle();
  assert.equal(r.calls.refine[0].template, 'Weekly update');
});

test('aTappedAssistantDoesntWaitForJevsTemplateAnswer', async () => {
  const h = harness();
  withAssistant(h);
  h.fx.templates = ['Weekly update'];
  const gate = deferred();
  h.fx.jev = gate.promise;
  await h.d.start();
  h.d.tapSend();
  h.mic.speak(600);
  await h.d.stop();
  await waitFor(() => h.calls.decide.length === 1);
  // Jev hasn't answered yet, and the assistant already has it.
  await waitFor(() => h.calls.assistant.length === 1);
  assert.ok(!h.d.session.decided);
  gate.resolve({ template: 'none', cost: JEV });
  await h.d.idle();
  assert.equal(h.calls.assistant.length, 1);
});

test('nothingIsRefinedOrSentUntilYouChoose', async () => {
  // Even when the dictation asks for a text and names the assistant, and older versions' routing
  // settings are still stored (they're no longer read).
  const h = harness({ prefs: { autoRefine: true, autoChief: true, chiefName: 'Henry' } });
  h.fx.assistant = true;
  h.fx.templates = ['Weekly update'];
  h.fx.transcripts = ['Henry, make this a polite email to Jana'];
  h.fx.jev = { refine: 0.97, assistant: 0.99, template: 'none', cost: JEV };
  await h.dictate();
  assert.equal(h.vault.get('transcript'), 'Henry, make this a polite email to Jana');
  const e = h.note();
  assert.ok(close(e.knownCost, SPEECH + JEV));
  assert.ok(!('processed' in e));
  assert.equal(h.calls.refine.length, 0);
  assert.equal(h.calls.assistant.length, 0);
  assert.equal(h.d.session.refine, D.IDLE);
  assert.equal(h.d.session.assistant, D.IDLE);
  assert.equal(h.d.session.message, '');
  assert.equal(h.d.detail, 'Your text is ready to insert');
  // Jev was asked only which template: nothing about refining or the assistant.
  assert.deepEqual(h.calls.decide[0], { transcript: 'Henry, make this a polite email to Jana', templates: ['Weekly update'] });
  // 🧑‍💼 is plain, never highlighted; one tap sends it.
  const assistant = h.panel().buttons.find((b) => b.id === 'assistant');
  assert.deepEqual([assistant.name, assistant.ring], ['Send to Henry', null]);
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.calls.assistant.length, 1);
  assert.equal(h.d.session.assistant, D.DONE);
});

test('withoutTemplatesJevIsntAsked', async () => {
  const h = harness();
  await h.dictate();
  assert.equal(h.vault.get('transcript'), 'um hi Jana see you at ten');
  assert.ok(close(h.note().knownCost, SPEECH));
  assert.deepEqual(steps(h.note()), ['speech']);
  assert.equal(h.calls.decide.length, 0);
  assert.equal(h.calls.refine.length, 0);
  assert.ok(h.d.session.decided);
});

test('whenJevFailsOrIsSlowNoTemplateIsUsed', async () => {
  const h = harness();
  h.fx.templates = ['Weekly update'];
  h.fx.transcripts = ['use my weekly update'];
  h.fx.jev = new Error('Jev is unavailable right now.');
  await h.dictate();
  let e = h.note();
  assert.deepEqual(steps(e), ['speech', 'jev']);
  assert.equal(e.steps[1].detail, 'Jev is unavailable right now.');
  assert.ok(!('processed' in e));
  assert.equal(h.calls.refine.length, 0);
  assert.ok(h.d.session.decided);
  assert.equal(h.d.session.template, '');
  // A tapped Refine still runs, without a template.
  h.d.tapRefine();
  await h.d.idle();
  assert.equal(h.calls.refine[0].template, '');
  // Slower than Jev's timeout counts as no answer, too (the adapter's call throws a timeout).
  h.d.close();
  const { TimeoutError } = require('../src/core/util');
  h.fx.jev = Promise.reject(new TimeoutError('Jev took longer than 3 s.'));
  h.fx.jev.catch(() => {});
  await h.dictate();
  e = h.note();
  assert.equal(e.steps[e.steps.length - 1].kind, 'jev');
  assert.ok(e.steps[e.steps.length - 1].detail);
  assert.ok(!('processed' in e));
  assert.equal(h.calls.refine.length, 1);
});

test('failedProcessingStillDeliversWhatYouSaid', async () => {
  const h = harness();
  h.fx.replies = [new Error('The text model is overloaded. Try again.'), 'Hi Jana, see you at ten.'];
  await h.dictate();
  h.d.tapRefine();
  await h.d.idle();
  let e = h.note();
  assert.equal(e.processingFailed, 'The text model is overloaded. Try again.');
  assert.equal(e.steps[1].detail, 'The text model is overloaded. Try again.');
  assert.equal(e.steps[1].model, 'anthropic/claude-sonnet-5.5');
  assert.equal(h.vault.get('transcript'), 'um hi Jana see you at ten');
  assert.equal(h.d.session.refine, D.FAILED);
  assert.equal(h.d.session.message, "Couldn't refine: The text model is overloaded. Try again.");
  assert.equal(h.panel().buttons.find((b) => b.id === 'refine').label, '✨ ↻');
  // ✨ ↻ tries again.
  h.d.tapRefine();
  assert.equal(h.d.session.refine, D.RUNNING);
  await h.d.idle();
  e = h.note();
  assert.equal(h.d.session.refine, D.DONE);
  assert.equal(e.processed, 'Hi Jana, see you at ten.');
  assert.ok(!('processingFailed' in e));
  assert.equal(h.d.session.refined, 'Hi Jana, see you at ten.');
});

test('anUnknownCostIsNeverShownAsFree', async () => {
  const h = harness();
  h.fx.speechCost = null;
  await h.dictate();
  const e = h.note();
  assert.equal(e.unpriced, 1);
  assert.equal(e.knownCost, '0');
  assert.ok(!('cost' in e.steps[0]));
});

test('usedUpCreditsKeepTheRecording', async () => {
  const h = harness();
  h.fx.transcribeError = new Error('Your OpenRouter credits are used up. Add credits, then retry.');
  await h.d.start();
  h.mic.speak(1200);
  await h.d.stop();
  assert.equal(h.d.state, D.ERROR);
  assert.match(h.d.detail, /credits are used up/);
  assert.ok(h.pending.exists());
  assert.ok(h.d.hasSavedRecording());
  const e = h.latest();
  assert.equal(e.status, 'needs attention');
  assert.equal(e.unconfirmed, 1); // A lost response stays an explicit unknown charge.
  assert.match(e.steps[0].detail, /credits are used up/);
  // A new recording waits until the saved one is retried or discarded.
  await h.d.start();
  assert.equal(h.d.state, D.ERROR);
  assert.equal(h.d.detail, 'A saved recording needs retry or discard first.');
  // Retry, with credits again: the same note completes.
  h.fx.transcribeError = null;
  await h.d.retry();
  assert.equal(h.d.state, D.COPIED);
  assert.equal(h.notes.size, 1);
  assert.equal(h.note().status, 'complete');
  assert.ok(!h.pending.exists());
});

test('withoutAKeyNothingIsRecorded', async () => {
  const h = harness();
  h.fx.key = false;
  await h.d.start();
  assert.equal(h.d.state, D.ERROR);
  assert.match(h.d.detail, /OpenRouter key/);
  assert.equal(h.mic.starts, 0);
  assert.ok(!h.d.busy());
  assert.ok(!h.pending.exists());
  assert.equal(h.panel().mode, 'message');
  h.advance(D.FEEDBACK_MS);
  assert.equal(h.panel().mode, 'hidden');
});

test('pastedTextGoesWithTheRequestAndStaysWithTheNote', async () => {
  const h = harness({ attached: [{ kind: 'text', name: 'pasted' }] });
  h.fx.transcripts = ['write a short application for this flat'];
  h.fx.replies = ['Application for Hauptstraße 5.'];
  await h.d.start();
  assert.equal(h.panel().buttons.find((b) => b.id === 'attach').label, '📎 1');
  h.d.tapRefine();
  h.mic.speak(1000);
  await h.d.stop();
  await h.d.idle();
  const e = h.note();
  assert.equal(e.attached, 1);
  assert.equal(h.vault.get('transcript'), 'Application for Hauptstraße 5.');
  assert.deepEqual(h.d.attachments.claimed, { id: e.id, n: 1 });
  // Refine gets the note's attachments (by its recording).
  assert.equal(h.calls.refine[0].recordingId, e.id);
});

// ---------------------------------------------------------------- PanelTest

test('insertPutsTheTranscriptAtTheCursorThenRefinedReplacesItInPlace', async () => {
  const h = harness();
  h.fx.transcripts = ['um so see you at ten I mean eleven'];
  h.fx.replies = ['See you at eleven.'];
  h.fx.field = { text: 'Hi Jana, ' };
  await h.d.start();
  let p = h.panel();
  assert.equal(p.mode, 'recording');
  assert.equal(p.buttons[0].name, 'Stop recording');
  assert.ok(p.buttons.some((b) => b.name === '✨ Refine'));
  h.d.tapRefine();
  h.mic.speak(1200);
  await h.d.stop();
  assert.equal(h.panel().buttons[0].name, 'Insert');
  await h.d.insert();
  assert.equal(h.fx.field.text, 'Hi Jana, um so see you at ten I mean eleven');
  await h.d.idle();
  assert.equal(h.d.session.message, 'Refined');
  // Refine (tapped while recording) ran and its button became Insert refined.
  p = h.panel();
  assert.equal(p.buttons.find((b) => b.id === 'refine').name, 'Insert refined');
  await h.d.tapRefine();
  assert.equal(h.fx.field.text, 'Hi Jana, See you at eleven.');
  assert.equal(h.d.session.message, 'Replaced with the refined text');
  // Inserting, refining and replacing never touched the clipboard.
  assert.equal(h.clipboard.text, 'something I still need');
  assert.equal(h.note().processed, 'See you at eleven.');
  assert.equal(h.note().original, 'um so see you at ten I mean eleven');
});

test('insertMessageSaysInsertedOrThatAPasteLeftItOnTheClipboard', async () => {
  const h = harness();
  await h.dictate();
  await h.d.insert();
  assert.equal(h.d.session.message, 'Inserted');
  h.fx.insert = 'pasted';
  await h.d.insert();
  assert.equal(h.d.session.message, "Inserted · this app only takes pastes, so it's on the clipboard too");
});

test('editedMeanwhileTheRefinedTextGoesAtTheCursorInstead', async () => {
  const h = harness();
  h.fx.transcripts = ['see you at ten'];
  h.fx.replies = ['See you at 10.'];
  h.fx.field = { text: '' };
  await h.dictate();
  await h.d.insert();
  assert.equal(h.fx.field.text, 'see you at ten');
  // Text around it doesn't matter: the transcript is still there, unchanged.
  h.fx.field.text = 'Ok, see you at ten, then';
  h.d.tapRefine();
  await h.d.idle();
  await h.d.tapRefine();
  assert.equal(h.fx.field.text, 'Ok, See you at 10., then');
  // Changed by hand: the refined text goes at the cursor instead.
  h.fx.field.text = 'see you at 10 then';
  await h.d.tapRefine();
  assert.equal(h.fx.field.text, 'see you at 10 thenSee you at 10.');
  assert.equal(h.d.session.message, 'Inserted');
});

test('refineChosenWhileRecordingRunsOnceTheTranscriptIsReady', async () => {
  const h = harness();
  h.fx.transcripts = ['hello there'];
  const gate = deferred();
  h.fx.replies = [gate.promise];
  await h.d.start();
  h.d.tapRefine();
  assert.equal(h.d.session.refine, D.QUEUED);
  assert.equal(h.panel().buttons.find((b) => b.id === 'refine').name, '✨ Refine ✓');
  assert.equal(h.calls.transcribe.length + h.calls.refine.length, 0);
  h.mic.speak(800);
  await h.d.stop();
  await waitFor(() => h.calls.refine.length === 1);
  assert.equal(h.d.session.refine, D.RUNNING);
  assert.equal(h.panel().buttons.find((b) => b.id === 'refine').name, '✨ Refining…');
  gate.resolve('Hello there!');
  await h.d.idle();
  assert.equal(h.panel().buttons.find((b) => b.id === 'refine').name, 'Insert refined');
  assert.equal(h.note().processed, 'Hello there!');
});

test('choicesWhileRecordingTapAgainUndoes', async () => {
  const h = harness();
  h.fx.assistant = true;
  await h.d.start();
  h.d.tapRefine();
  h.d.tapSend();
  assert.equal(h.panel().buttons.find((b) => b.id === 'assistant').label, '🧑‍💼 ✓');
  h.d.tapRefine();
  h.d.tapSend();
  assert.equal(h.d.session.refine, D.IDLE);
  assert.equal(h.d.session.assistant, D.IDLE);
  h.mic.speak(600);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.refine.length, 0);
  assert.equal(h.calls.assistant.length, 0);
});

test('withoutTheServiceInsertCopiesInstead', async () => {
  const h = harness();
  h.fx.transcripts = ['copy me please'];
  h.fx.insert = 'permission';
  await h.dictate();
  await h.d.insert();
  assert.match(h.d.session.message, /^Copied instead, paste with ⌘V\. Insert needs the Accessibility permission/);
  assert.equal(h.clipboard.text, 'copy me please');
  // The app refused: copied by the panel, which says so.
  h.fx.insert = null;
  h.clipboard.text = '';
  await h.d.insert();
  assert.equal(h.d.session.message, 'Copied instead, paste with ⌘V');
  assert.equal(h.clipboard.text, 'copy me please');
  assert.equal(h.panel().status, 'Copied instead, paste with ⌘V');
  // The app went away mid-way: copied, too.
  h.fx.insert = 'throw';
  h.clipboard.text = '';
  await h.d.insert();
  assert.equal(h.clipboard.text, 'copy me please');
});

test('cancelWhileRecordingThrowsItAwayAndCostsNothing', async () => {
  const h = harness({ attached: [{ kind: 'text' }] });
  await h.d.start();
  h.mic.speak(800);
  // ✕ on the outer edge: right of every other button.
  const p = h.panel();
  assert.equal(p.buttons[p.buttons.length - 1].name, 'Cancel: nothing is transcribed or sent');
  await h.d.close();
  assert.equal(h.d.state, D.READY);
  assert.equal(h.panel().mode, 'hidden');
  assert.equal(h.calls.transcribe.length + h.calls.decide.length + h.calls.refine.length, 0);
  assert.ok(!h.pending.exists());
  assert.equal(h.notes.size, 0);
  assert.equal(h.d.attachments.pendingCount(), 0);
  assert.deepEqual(h.calls.notices, ['Cancelled. Nothing was transcribed or sent.']);
  assert.equal(h.prefs.get('sessionId', ''), '');
});

test('closeHidesThePanelAndTheNoteStays', async () => {
  const h = harness();
  h.fx.transcripts = ['a note to keep'];
  await h.dictate();
  const p = h.panel();
  assert.equal(p.buttons[0].id, 'insert');
  assert.equal(p.buttons[p.buttons.length - 1].name, 'Close');
  await h.d.close();
  assert.equal(h.panel().mode, 'hidden');
  assert.equal(h.latest().text, 'a note to keep');
});

/** A link is set up. */
function withAssistant(h) {
  h.fx.assistant = true;
}

test('theAssistantsTextBackAppearsInThePanelAndInserts', async () => {
  const h = harness();
  withAssistant(h);
  h.fx.transcripts = ["write Tom that I'm running late"];
  h.fx.field = { text: '' };
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.panel().buttons.find((b) => b.id === 'assistant').name, 'Open ↗');
  const request = h.note().chiefRequest;
  assert.ok(request);
  // Waiting for the text: the panel stays five minutes.
  assert.equal(h.timers.pending(), D.PANEL_WAIT_MS);
  h.d.replied('another-one', 'Not for this note.');
  assert.equal(h.panel().extra.length, 0);
  h.d.replied(request, "Hi Tom, I'm running about ten minutes late.");
  assert.equal(h.d.session.message, 'Henry sent text to insert');
  const p = h.panel();
  assert.equal(p.extra.length, 1);
  assert.equal(p.extra[0].name, 'Insert what Henry sent');
  assert.deepEqual(h.calls.took, []);
  await h.d.insertReply();
  assert.equal(h.fx.field.text, "Hi Tom, I'm running about ten minutes late.");
  await h.d.idle();
  assert.deepEqual(h.calls.took, [h.note().id]);
  // Open ↗ opens where the conversation can be read.
  h.d.tapSend();
  assert.deepEqual(h.calls.links, [ASSISTANT_LINK]);
});

test('refineThenAssistantWrapsWholeButtonsInsteadOfSqueezingThem', async () => {
  // The panel's layout is the renderer's; here: the assistant got what was said, not the refined text.
  const h = harness();
  withAssistant(h);
  h.fx.transcripts = ['sag Tom, dass ich mich verspäte, und mach es höflich'];
  h.fx.replies = ['Hallo Tom, ich verspäte mich etwas. Entschuldige!'];
  await h.dictate();
  h.d.tapRefine();
  await h.d.idle();
  assert.equal(h.d.session.refine, D.DONE);
  h.d.tapSend();
  await h.d.idle();
  const p = h.panel();
  assert.deepEqual(
    p.buttons.map((b) => b.name),
    ['Insert', 'Insert refined', 'Open ↗', 'Close'],
  );
  assert.equal(h.calls.assistant[0].text, 'sag Tom, dass ich mich verspäte, und mach es höflich');
  assert.equal(h.calls.assistant[0].request, h.note().chiefRequest);
  // A Refine you tapped isn't dropped for the assistant.
  assert.equal(h.d.session.refine, D.DONE);
});

test('aVolumeKeyStartAfterAnotherDictationShowsTheRecordingPanel', async () => {
  const h = harness();
  h.fx.transcripts = ['the first one', 'the second one'];
  await h.d.toggle();
  h.mic.speak(600);
  await h.d.toggle();
  assert.equal(h.d.state, D.COPIED);
  assert.equal(h.panel().buttons[0].name, 'Insert');
  await h.d.toggle();
  assert.equal(h.d.state, D.RECORDING);
  const p = h.panel();
  assert.equal(p.buttons[0].name, 'Stop recording');
  assert.ok(p.buttons.some((b) => b.name === '✨ Refine'));
  h.mic.speak(600);
  await h.d.toggle();
  assert.equal(h.d.state, D.COPIED);
  assert.equal(h.d.session.transcript, 'the second one');
  assert.equal(h.notes.size, 2);
});

test('theHotkeyDoesNothingWhileTranscribing', async () => {
  const h = harness();
  await h.d.start();
  h.mic.speak(400);
  let release;
  const held = new Promise((r) => (release = r));
  const transcribe = h.d.transcribeChunk;
  h.d.transcribeChunk = async (...a) => {
    await held;
    return transcribe(...a);
  };
  const stopping = h.d.toggle();
  await waitFor(() => h.d.state === D.UPLOADING);
  assert.equal(h.panel().mode, 'processing');
  assert.deepEqual(
    h.panel().buttons.map((b) => [b.id, b.label, b.enabled]),
    [
      ['insert', '…', false],
      ['refine', '✨', true],
    ],
  );
  await h.d.toggle();
  assert.equal(h.mic.starts, 1);
  release();
  await stopping;
  await h.d.idle();
  assert.equal(h.d.state, D.COPIED);
});

// ---------------------------------------------------------------- ControlsTest

test('smallRecordingIconCanBeHiddenWithoutStoppingCapture', async () => {
  const h = harness();
  h.fx.transcripts = ['Quick Settings works.'];
  await h.d.toggle();
  assert.equal(h.panel().mode, 'recording');
  h.d.hide();
  assert.equal(h.panel().mode, 'hidden');
  assert.ok(h.d.busy());
  h.mic.speak(600);
  await h.d.toggle();
  assert.equal(h.d.state, D.COPIED);
  // Without the panel, a notice says what it would show.
  assert.deepEqual(h.calls.notices, ['Your text is ready to insert']);
  assert.equal(h.vault.get('transcript'), 'Quick Settings works.');
  assert.ok(!h.pending.exists());
});

// ---------------------------------------------------------------- BbFlowTest (the dictation parts)

test('aTappedAssistantGetsTheTaskWithThePastedText', async () => {
  const h = harness({ attached: [{ kind: 'text', name: 'Flights' }] });
  withAssistant(h);
  h.fx.transcripts = ['find the cheapest of these flights'];
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.calls.refine.length, 0);
  assert.equal(h.calls.assistant.length, 1);
  const e = h.note();
  assert.equal(h.calls.assistant[0].note.id, e.id); // Its attachments go along.
  assert.equal(h.calls.assistant[0].request, e.chiefRequest);
  assert.equal(e.chiefThread, 'service.example');
  assert.equal(e.chiefLink, ASSISTANT_LINK);
  assert.equal(e.route, 'chief');
  assert.ok(!('chiefFailed' in e));
  assert.ok(close(e.knownCost, SPEECH));
  const step = e.steps[e.steps.length - 1];
  assert.equal(step.kind, 'link');
  assert.equal(step.model, 'Henry');
  assert.ok(!('cost' in step));
  assert.ok(!('detail' in step));
  // Nothing was copied by itself.
  assert.equal(h.clipboard.text, 'something I still need');
});

test('chosenWhileRecordingTheAssistantGetsItOnceTheTranscriptIsReady', async () => {
  const h = harness();
  withAssistant(h);
  h.fx.transcripts = ['the build is red again'];
  await h.d.start();
  h.d.tapSend();
  assert.equal(h.panel().buttons.find((b) => b.id === 'assistant').name, '🧑‍💼 Goes to Henry ✓');
  assert.equal(h.calls.assistant.length, 0);
  h.mic.speak(600);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.assistant[0].text, 'the build is red again');
});

test('whenItCantBeReachedTheNoteKeepsWhatYouSaidAndSendsAgain', async () => {
  const h = harness();
  withAssistant(h);
  h.fx.assistantError = new Error("service.example isn't reachable right now (HTTP 503).");
  h.fx.transcripts = ['book the table for Friday'];
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  let e = h.note();
  assert.match(e.chiefFailed, /isn't reachable right now \(HTTP 503\)/);
  assert.match(e.steps[e.steps.length - 1].detail, /HTTP 503/);
  assert.equal(h.d.session.assistant, D.FAILED);
  // Kept and queued: the outbox sends it again by itself, with the same request ID.
  assert.equal(e.chiefQueued, true);
  assert.equal(e.chiefTries, 1);
  assert.equal(e.chiefRequest, h.calls.assistant[0].request);
  assert.match(h.d.session.message, /^Not sent yet: .* It's tried again by itself for a few minutes; the note says how it stands\.$/);
  assert.equal(h.panel().buttons.find((b) => b.id === 'assistant').name, '🧑‍💼 Send again');
  assert.equal(h.clipboard.text, 'something I still need');
  // Send again.
  h.fx.assistantError = null;
  h.d.tapSend();
  await h.d.idle();
  e = h.note();
  assert.ok(!('chiefFailed' in e));
  assert.ok(!('chiefQueued' in e));
  assert.equal(e.chiefTries, 1); // It says it took a second try.
  assert.equal(e.chiefLink, ASSISTANT_LINK);
  assert.equal(h.calls.assistant[1].text, 'book the table for Friday');
  // The same request, so it can't arrive twice.
  assert.equal(h.calls.assistant[1].request, h.calls.assistant[0].request);
  assert.equal(h.d.session.assistant, D.DONE);
  // An error that wasn't written for the user reads as unreachable, with what it said.
  const h2 = harness();
  withAssistant(h2);
  h2.fx.assistantError = new TypeError('fetch failed');
  await h2.dictate();
  h2.d.tapSend();
  await h2.d.idle();
  assert.equal(h2.note().chiefFailed, "Henry couldn't be reached. Try again. (fetch failed)");
});

test('withoutAAssistantThereIsNoAssistantButton', async () => {
  const h = harness();
  h.fx.transcripts = ['tell my assistant to call the plumber'];
  await h.dictate();
  assert.equal(h.calls.assistant.length, 0);
  assert.ok(!h.panel().buttons.some((b) => b.id === 'assistant'));
  // Tapping it anyway (no button, but the action) says how to set it up.
  h.d.tapSend();
  assert.equal(h.d.session.message, 'Connect your assistant in Dictate & Delegate → Settings → Assistant.');
});

// ---------------------------------------------------------------- the panel stays, then goes

test('thePanelHidesAfterAMinuteOrFiveWhileRefineRunsOrTheAssistantsTextIsAwaited', async () => {
  const h = harness();
  await h.dictate();
  assert.equal(h.timers.pending(), D.PANEL_IDLE_MS);
  h.advance(D.PANEL_IDLE_MS - 1000);
  h.d.touch(); // A tap or drag: another minute.
  h.advance(D.PANEL_IDLE_MS - 1000);
  assert.equal(h.panel().mode, 'result');
  h.advance(1000);
  assert.equal(h.panel().mode, 'hidden');

  const r = harness();
  const gate = deferred();
  r.fx.replies = [gate.promise];
  await r.d.start();
  r.d.tapRefine();
  r.mic.speak(400);
  await r.d.stop();
  await waitFor(() => r.d.session.refine === D.RUNNING);
  assert.equal(r.timers.pending(), D.PANEL_WAIT_MS);
  r.advance(D.PANEL_IDLE_MS + 1000);
  assert.equal(r.panel().mode, 'result');
  gate.resolve('Done.');
  await r.d.idle();
  assert.equal(r.timers.pending(), D.PANEL_IDLE_MS); // Refined: back to a minute.
  const c = harness();
  withAssistant(c);
  c.fx.transcripts = ['draft it'];
  await c.dictate();
  c.d.tapSend();
  await c.d.idle();
  assert.equal(c.timers.pending(), D.PANEL_WAIT_MS);
  c.advance(D.PANEL_WAIT_MS);
  assert.equal(c.panel().mode, 'hidden');
});

test('errorsAndNoSpeechShowBrieflyThenGo', async () => {
  const h = harness();
  h.fx.transcripts = ['   '];
  await h.d.start();
  h.mic.speak(400);
  await h.d.stop();
  assert.equal(h.d.state, D.EMPTY);
  assert.equal(h.d.detail, 'No speech recognized. Ready to record again.');
  assert.equal(h.latest().status, 'no speech');
  assert.ok(!h.pending.exists());
  const p = h.panel();
  assert.equal(p.mode, 'message');
  assert.equal(p.icon.name, 'No speech recognized');
  h.advance(D.FEEDBACK_MS);
  assert.equal(h.panel().mode, 'hidden');
  // Stopped before any audio came: nothing to transcribe.
  await h.d.start();
  await h.d.stop();
  assert.equal(h.d.state, D.EMPTY);
  assert.equal(h.d.detail, 'No audio captured. Ready to try again.');
});

test('aRecordingOfOnlySilenceIsntSentNamesTheInputAndDoesntHoldUpTheNext', async () => {
  // A headphone jack's input recorded zeros, and every note used to say
  // "No speech recognized" after a paid upload.
  const h = harness();
  h.mic.label = 'Default - External Microphone (Built-in)';
  h.fx.transcripts = ['now it works'];
  const problems = [];
  h.d.on('problem', (p) => problems.push(p));
  await h.d.start();
  h.mic.speak(1200, 0);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 0, 'nothing uploaded');
  assert.equal(h.d.state, D.EMPTY);
  assert.equal(h.d.detail, 'Only silence from “External Microphone” (headphone jack): nothing sent. Check System Settings → Sound → Input.');
  const e = h.latest();
  assert.equal(e.status, 'no speech', 'a final result, nothing to retry');
  assert.equal(e.input, 'External Microphone (Built-in)');
  assert.equal(e.silent, h.d.detail);
  assert.ok(JSON.stringify(e).includes('the recording is only silence (peak 0, input External Microphone (Built-in))'), JSON.stringify(e));
  assert.equal(problems.length, 0, 'the panel says it; no failure report');
  assert.ok(!h.pending.exists(), 'not kept for Retry');
  // It stays on screen longer than other feedback.
  h.advance(D.FEEDBACK_MS);
  assert.equal(h.d.state, D.EMPTY);
  h.advance(D.SILENCE_SHOWN_MS);
  assert.equal(h.panel().mode, 'hidden');
  // The next dictation isn't held up by it.
  h.mic.label = 'Default - MacBook Pro Microphone (Built-in)';
  await h.d.start();
  h.mic.speak(1200);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 1);
  assert.equal(h.d.state, D.COPIED, h.d.detail);
});

test('silenceWithoutThePanelIsANotificationAndTheAppsOwnMicrophoneIsNamed', async () => {
  const h = harness({ prefs: { micDevice: 'usb-123' } });
  const problems = [];
  h.d.on('problem', (p) => problems.push(p));
  await h.d.start();
  h.mic.speak(1200, 0);
  h.d.hide();
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 0);
  assert.equal(problems.length, 1);
  assert.match(problems[0].text, /^Only silence from .*: nothing sent\. Check Settings → Start and insert → Microphone\.$/);
});

test('aSilentNoteMeantForTheAssistantIsntSentOrWaitingAndSaysWhy', async () => {
  const h = harness();
  withAssistant(h);
  h.mic.label = 'Default - External Microphone (Built-in)';
  const problems = [];
  h.d.on('problem', (p) => problems.push(p));
  await h.d.start();
  h.d.tapSend();
  h.mic.speak(1200, 0);
  h.d.hide();
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 0);
  assert.equal(h.calls.assistant.length, 0, 'nothing sent');
  const e = h.latest();
  assert.equal(e.status, 'no speech');
  assert.match(e.silent, /^Only silence from “External Microphone” \(headphone jack\)/);
  assert.equal(problems.length, 1, 'a notification, the panel being hidden');
  const st = flow.status(e, Date.now(), false, false, 'your assistant');
  assert.equal(st.problem, true);
  assert.match(st.line, /^For your assistant: Only silence from/);
  assert.doesNotMatch(st.line, /waiting|not sent yet/i);
  assert.equal(flow.badge(e, Date.now(), false, false), 'only silence');
  assert.notEqual(flow.delivery(e, Date.now()), flow.Delivery.WAITING);
});

test('aShortSilentTapIsStillSentAsBefore', async () => {
  const h = harness();
  h.fx.transcripts = [''];
  await h.d.start();
  h.mic.speak(600, 0); // Under a second: a microphone warming up.
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 0);
  assert.equal(h.d.detail, 'No speech recognized. Ready to record again.');
});

test('aTapOrAMicrophoneThatGaveNothingIsNoSpeechNotAFailure', async () => {
  for (const [ms, amplitude, sent] of [[80, 3000, 0], [100, 3000, 1], [980, 0, 0], [600, 40, 1]]) {
    const kept = [];
    const problems = [];
    const h = harness({ pending: new D.MemoryPendingAudio() });
    h.d.archiveAudio = async (id) => kept.push(id);
    h.d.outbox = { failure: (...a) => problems.push(a), resolved() {}, worked() {}, failuresWaiting: () => 0, waiting: async () => false };
    h.d.on('problem', (p) => problems.push(p));
    h.fx.transcripts = [''];
    await h.d.start();
    h.mic.speak(ms, amplitude);
    await h.d.stop();
    await h.d.idle();
    assert.equal(h.calls.transcribe.length, sent, ms + ' ms at ' + amplitude);
    assert.equal(h.d.detail, 'No speech recognized. Ready to record again.');
    const note = h.notes.get('note-1');
    assert.equal(note.status, 'no speech');
    if (!sent) assert.match(note.log.map((l) => l.what || JSON.stringify(l)).join('\n'), /nothing recorded/);
    assert.deepEqual(kept, ['note-1']); // Its audio is kept like any other's.
    assert.deepEqual(problems, []);
    assert.equal(h.d.hasSavedRecording(), false);
  }
});

test('aLeftoverWithNothingInItIsSettledAtTheStart', async () => {
  // An earlier version left one behind as "needs attention"; no network is needed to settle it.
  const h = harness();
  h.fx.transcribeError = new Error('no network');
  await h.d.start();
  h.mic.speak(400);
  await h.d.stop();
  assert.equal(h.notes.get('note-1').status, 'needs attention');
  assert.equal(await h.d.settleNothing(), false); // It holds something: it waits for Retry.
  h.d.pending.create();
  h.d.pending.append(Buffer.alloc(640, 9));
  assert.equal(await h.d.settleNothing(), true);
  assert.equal(h.notes.get('note-1').status, 'no speech');
  assert.equal(h.d.hasSavedRecording(), false);
  assert.equal(h.calls.transcribe.length, 1);
  assert.equal(h.d.snapshot().visible, false);
  assert.equal(await h.d.settleNothing(), false);
});

test('silenceMessagesWithoutAnInputAndForOtherInputs', () => {
  assert.equal(D.silenceMessage('', false), 'Only silence from the microphone: nothing sent. Check System Settings → Sound → Input.');
  assert.equal(D.silenceMessage('Logitech USB Headset', false), 'Only silence from “Logitech USB Headset”: nothing sent. Check System Settings → Sound → Input.');
});

test('aQuietButRealRecordingIsStillSent', async () => {
  const h = harness();
  h.fx.transcripts = ['quiet words'];
  await h.d.start();
  h.mic.speak(1200, 40); // Far quieter than speech, louder than digital silence.
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.calls.transcribe.length, 1);
  assert.equal(h.d.state, D.COPIED, h.d.detail);
});

test('peakOfReadsTheLoudestSampleAndInputLabelDropsDefault', async () => {
  const p = new D.MemoryPendingAudio();
  p.create();
  const b = Buffer.alloc(3 * 1024 * 1024);
  b.writeInt16LE(-431, 2 * 1024 * 1024 + 10);
  p.append(b);
  assert.equal(await D.peakOf(p), 431);
  const z = new D.MemoryPendingAudio();
  z.create();
  z.append(Buffer.alloc(3 * 1024 * 1024));
  assert.equal(await D.peakOf(z), 0);
  assert.equal(D.inputLabel('Default - MacBook Pro Microphone (Built-in)'), 'MacBook Pro Microphone (Built-in)');
  assert.equal(D.inputLabel(undefined), '');
});

// ---------------------------------------------------------------- Mac: Insert automatically

test('autoInsertInsertsTheTranscriptAsSoonAsItIsReady', async () => {
  const h = harness({ prefs: { autoInsert: true } });
  h.fx.field = { text: '' };
  await h.dictate();
  assert.equal(h.fx.field.text, 'um hi Jana see you at ten');
  assert.equal(h.d.session.message, 'Inserted');
  assert.equal(h.calls.insert.length, 1);
  // Off (the default, as on Android): nothing is inserted by itself.
  const off = harness();
  off.fx.field = { text: '' };
  await off.dictate();
  assert.equal(off.calls.insert.length, 0);
});

test('autoInsertWaitsForRefineAndInsertsTheRefinedText', async () => {
  // Chosen while recording.
  const t = harness({ prefs: { autoInsert: true } });
  t.fx.field = { text: '' };
  await t.d.start();
  t.d.tapRefine();
  t.mic.speak(400);
  await t.d.stop();
  await t.d.idle();
  assert.deepEqual(t.calls.insert, ['Hi Jana, see you at ten.']);
  // Refine fails: the transcript instead.
  const f = harness({ prefs: { autoInsert: true } });
  f.fx.replies = [new Error('overloaded')];
  await f.d.start();
  f.d.tapRefine();
  f.mic.speak(400);
  await f.d.stop();
  await f.d.idle();
  assert.deepEqual(f.calls.insert, ['um hi Jana see you at ten']);
});

test('autoInsertDoesNotWaitForJev', async () => {
  // Jev only names the template for a Refine you tap, so the transcript goes in right away.
  const h = harness({ prefs: { autoInsert: true } });
  h.fx.templates = ['Weekly update'];
  const gate = deferred();
  h.fx.jev = gate.promise;
  h.fx.field = { text: '' };
  await h.d.start();
  h.mic.speak(400);
  await h.d.stop();
  await waitFor(() => h.calls.insert.length === 1);
  assert.equal(h.calls.decide.length, 1);
  assert.equal(h.fx.field.text, 'um hi Jana see you at ten');
  gate.resolve({ template: 'none', cost: JEV });
  await h.d.idle();
  assert.equal(h.calls.insert.length, 1);
});

test('autoInsertLeavesWhatGoesToTheAssistantOut', async () => {
  const h = harness({ prefs: { autoInsert: true } });
  withAssistant(h);
  h.fx.transcripts = ['book a table'];
  await h.d.start();
  h.d.tapSend();
  h.mic.speak(400);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.d.session.assistant, D.DONE);
  assert.equal(h.calls.insert.length, 0);
});

// ---------------------------------------------------------------- chunks, recovery, the call

test('aChunkIsCutAtTheQuietestFrameOfItsLastTwoSeconds', () => {
  const pending = new D.MemoryPendingAudio();
  pending.create();
  const seconds = 130;
  const pcm = Buffer.alloc(seconds * D.BYTES_PER_SECOND);
  for (let i = 0; i < pcm.length; i += 2) pcm.writeInt16LE(i % 4 ? 2000 : -2000, i);
  // A quiet frame 1.5 s before the two-minute mark (frame-aligned within the final two seconds).
  const quiet = D.CHUNK_BYTES - 1.5 * D.BYTES_PER_SECOND;
  pcm.fill(0, quiet, quiet + D.FRAME_BYTES);
  pending.append(pcm);
  const first = D.readChunk(pending, 0);
  assert.equal(first.nextOffset, quiet + D.FRAME_BYTES / 2);
  assert.equal(first.wav.length, 44 + first.nextOffset);
  assert.equal(first.wav.readInt32LE(24), 16000);
  assert.equal(first.wav.readInt32LE(40), first.nextOffset);
  // The rest, no sample dropped.
  const second = D.readChunk(pending, first.nextOffset);
  assert.equal(second.nextOffset, pcm.length);
  assert.equal(first.wav.length - 44 + second.wav.length - 44, pcm.length);
  assert.throws(() => D.readChunk(pending, pcm.length), /no readable audio/);
  // A recording shorter than a chunk is one chunk.
  const short = new D.MemoryPendingAudio();
  short.append(Buffer.alloc(D.BYTES_PER_SECOND * 3));
  assert.equal(D.readChunk(short, 0).nextOffset, D.BYTES_PER_SECOND * 3);
});

test('aLongRecordingIsTranscribedInChunksAndResumesAfterAFailure', async () => {
  const h = harness();
  h.fx.transcripts = ['first part', 'second part', 'third part'];
  await h.d.start();
  h.mic.speak(250_000); // over two chunks
  let n = 0;
  const transcribe = h.d.transcribeChunk;
  h.d.transcribeChunk = async (...a) => {
    if (++n === 2) throw new Error('The connection to OpenRouter was lost.');
    return transcribe(...a);
  };
  await h.d.stop();
  assert.equal(h.d.state, D.ERROR);
  let e = h.latest();
  assert.equal(e.text, 'first part');
  assert.ok(e.offset > 0 && e.offset <= D.CHUNK_BYTES);
  assert.equal(e.requests, 1);
  assert.equal(e.unconfirmed, 1);
  // Retry goes on from the checkpoint; the speech step adds up.
  await h.d.retry();
  assert.equal(h.d.state, D.COPIED);
  e = h.latest();
  assert.equal(e.text, 'first part\nsecond part\nthird part');
  assert.equal(e.requests, 3);
  assert.equal(h.calls.transcribe.length, 3);
  assert.ok(close(e.knownCost, 3 * SPEECH));
  assert.ok(close(e.duration, 250));
  assert.deepEqual(steps(e), ['speech', 'speech']); // The failed chunk's step keeps its error.
  assert.match(e.steps[0].detail, /connection/);
});

test('anInterruptedRecordingIsFoundAtStartAndCanBeRetriedOrDiscarded', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dictation-'));
  try {
    const file = path.join(dir, 'pending.pcm');
    const first = harness({ pending: new D.FilePendingAudio(file) });
    await first.d.start();
    first.mic.speak(1000);
    await first.d.destroy(); // The app quit mid-recording.
    assert.equal(fs.statSync(file).size, D.BYTES_PER_SECOND);

    const again = harness({ pending: new D.FilePendingAudio(file), prefs: { ...first.prefs.all() } });
    again.fx.transcripts = ['saved words'];
    assert.equal(again.d.state, D.ERROR);
    assert.equal(again.d.detail, 'Saved recording found. Open Dictate & Delegate to retry or discard.');
    assert.ok(again.d.hasSavedRecording());
    await again.d.retry();
    assert.equal(again.d.state, D.COPIED);
    assert.equal(again.d.session.transcript, 'saved words');
    assert.equal(again.calls.transcribe[0].wav.length, 44 + D.BYTES_PER_SECOND);
    assert.ok(!fs.existsSync(file));

    const third = harness({ pending: new D.FilePendingAudio(file) });
    await third.d.start();
    third.mic.speak(500);
    await third.d.destroy();
    const discard = harness({ pending: new D.FilePendingAudio(file), prefs: { ...third.prefs.all() } });
    await discard.d.discard();
    assert.equal(discard.d.state, D.READY);
    assert.ok(!fs.existsSync(file));
    assert.equal(discard.prefs.get('sessionId', ''), '');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('aMicrophoneFailureKeepsWhatWasRecorded', async () => {
  const h = harness();
  await h.d.start();
  h.mic.speak(400);
  h.mic.onFail(new Error('Microphone was interrupted. Saved audio can be retried.'));
  await waitFor(() => h.d.state === D.ERROR);
  assert.equal(h.d.detail, 'Microphone was interrupted. Saved audio can be retried.');
  assert.ok(h.pending.exists());
  assert.equal(h.calls.transcribe.length, 0);
  // No microphone access: nothing starts.
  const m = harness();
  m.mic.refuse = new Error('Allow microphone access for Dictate & Delegate in System Settings first.');
  await m.d.start();
  assert.equal(m.d.state, D.ERROR);
  assert.match(m.d.detail, /microphone access/);
  assert.ok(!m.pending.exists());
});

test('theCallButtonHandsTheRecordingSoFarToAHandsFreeCall', async () => {
  const h = harness({ attached: [{ kind: 'text' }] });
  withAssistant(h);
  await h.d.start();
  const p = h.panel();
  assert.deepEqual(
    p.buttons.map((b) => b.id),
    ['stop', 'refine', 'assistant', 'call', 'attach', 'close'],
  );
  h.mic.speak(1000);
  await h.d.call();
  assert.equal(h.calls.call.length, 1);
  assert.equal(h.calls.call[0].pcm.length, D.BYTES_PER_SECOND);
  assert.equal(h.d.state, D.READY);
  assert.equal(h.panel().mode, 'hidden');
  // This dictation ends without a note or a transcription.
  assert.equal(h.notes.size, 0);
  assert.equal(h.calls.transcribe.length, 0);
  assert.ok(!h.pending.exists());
  assert.equal(h.d.attachments.pendingCount(), 0);
});

test('withoutItsNewLinkTheAssistantsButtonKeepsTheNoteForItAndSaysWhy', async () => {
  const h = harness();
  h.fx.needsLink = true;
  let pages = 0;
  const problems = [];
  h.d.on('needsLink', () => pages++);
  h.d.on('problem', (p) => problems.push(p));
  await h.d.start();
  assert.ok(h.panel().buttons.some((b) => b.id === 'assistant'), 'the button stays');
  h.mic.speak(1000);
  h.d.tapSend(); // While recording: only the line.
  assert.equal(h.d.state, D.RECORDING);
  assert.equal(h.panel().status, 'Your assistant needs a new link. What you said is kept as a note.');
  assert.equal(pages, 0);
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.panel().status, 'Your assistant needs a new link. What you said is kept as a note.');
  assert.equal(h.calls.assistant.length, 0, 'nothing is tried');
  assert.deepEqual(problems, []);
  const n = h.note();
  assert.equal(flow.delivery(n, h.now()), flow.Delivery.NEEDS_OK);
  assert.match(flow.status(n, h.now(), false, false, 'your assistant').line, /^Not sent to your assistant: no link was connected, so it waits for you\. Read it, then Send/);
  // Pressed on the finished note: the page opens too. With the link in, Send sends it.
  h.d.tapSend();
  await h.d.idle();
  assert.equal(pages, 1);
  h.fx.assistant = true;
  h.advance(1000);
  assert.equal(await h.d.sendNote(n.id, 'USER'), null);
  assert.equal(h.calls.assistant.length, 1);
  assert.equal(flow.delivery(h.note(), h.now()), flow.Delivery.SENT);
});

test('theCallButtonWithoutALinkThrowsNothingAway', async () => {
  for (const needs of [true, false]) {
    const h = harness();
    h.fx.needsLink = needs;
    await h.d.start();
    h.mic.speak(1000);
    await h.d.call();
    assert.equal(h.d.state, D.RECORDING, 'the recording goes on');
    assert.equal(h.calls.call.length, 0);
    assert.match(h.panel().status, needs ? /needs a new link\. What you said is kept/ : /^Connect your assistant/);
    await h.d.stop();
    await h.d.idle();
    assert.equal(h.notes.size, 1);
    assert.equal(flow.delivery(h.note(), h.now()), flow.Delivery.NONE, 'a plain note');
  }
});

test('theTimerTicksWhileRecording', async () => {
  const h = harness();
  let changes = 0;
  await h.d.start();
  h.d.on('change', () => changes++);
  h.advance(12_400);
  assert.ok(changes >= 12);
  assert.equal(h.panel().timer.label, '● 00:12  ■');
  h.advance(60_000);
  assert.equal(h.panel().timer.elapsed, '01:12');
});

test('costsAddUpExactlyAsDecimalStrings', () => {
  assert.equal(D.sum('0.1', '0.2'), '0.3');
  assert.equal(D.sum('0.00060', 0.00003), '0.00063');
  assert.equal(D.sum('0', 1e-7), '0.0000001');
  assert.equal(D.sum(undefined, '2'), '2');
});

test('jevsAnswerIsOnlyTheTemplate', () => {
  // Anything else in the answer (an older Jev's refine or assistant) is ignored.
  assert.deepEqual(D.readAnswers({ refine: 0.9, assistant: 0.9, template: 'T', cost: 0.00002 }), { template: 'T', cost: '0.00002' });
  assert.deepEqual(D.readAnswers({ template: 'none' }), { template: '', cost: null });
  assert.deepEqual(D.readAnswers(null), { template: '', cost: null });
  assert.equal(D.jevDetail({ template: 'Weekly update' }), 'Weekly update');
  assert.equal(D.jevDetail({ template: '' }), '');
});

// ---------------------------------------------------------------- the note's journey (0.4.0)

const flow = require('../src/core/note-flow');
const { Busy } = require('../src/core/openrouter');

test('aRetriedNoteMeantForTheAssistantGoesToTheAssistant', async () => {
  // 0.3.8: the Assistant choice lived only in the panel, so Retry transcribed the note and stopped there.
  const h = harness();
  withAssistant(h);
  h.fx.transcribeError = new Error('The connection to OpenRouter was lost.');
  await h.d.start();
  h.mic.speak(1200);
  h.d.tapSend(); // while recording
  await h.d.stop();
  await h.d.idle();
  assert.equal(h.d.state, D.ERROR);
  const id = h.prefs.get('sessionId', '');
  let e = h.notes.get(id);
  assert.equal(flow.meantForAssistant(e), true);
  assert.match(e.transcribeFailed, /was lost/);
  assert.match(flow.status(e, Date.now(), false, true, 'your assistant').line, /^For your assistant: not written down/);
  h.fx.transcribeError = null;
  await h.d.retry();
  await h.d.idle();
  assert.equal(h.calls.assistant.length, 1);
  assert.equal(h.calls.assistant[0].text, 'um hi Jana see you at ten');
  e = h.notes.get(id);
  assert.equal(flow.sent(e), true);
  assert.ok(e.log.some((x) => x.step === 'link' && x.ok));
});

test('aAssistantChoiceTakenBackStaysTakenBack', async () => {
  const h = harness();
  withAssistant(h);
  h.fx.transcribeError = new Error('The connection to OpenRouter was lost.');
  await h.d.start();
  h.mic.speak(1200);
  h.d.tapSend();
  h.d.tapSend(); // taken back
  await h.d.stop();
  await h.d.idle();
  h.fx.transcribeError = null;
  await h.d.retry();
  await h.d.idle();
  assert.equal(h.calls.assistant.length, 0);
});

test('aBusyModelFallsBackToTheOtherProvidersModelAndEveryTryIsOnTheNote', async () => {
  const h = harness();
  const used = [];
  h.d.transcribeChunk = async (wav, words, model, opts) => {
    used.push([model, opts && opts.busyTries]);
    if (model === 'microsoft/mai-transcribe-2') throw new Busy(429, 'HTTP 429 too many requests from Azure: Rate limit is exceeded.', 0);
    return { text: 'from the fallback', cost: 0.001 };
  };
  await h.d.start();
  h.mic.speak(1200);
  const stopping = h.d.stop();
  for (let i = 0; i < 50 && h.d.state !== D.COPIED; i++) {
    await new Promise((r) => setImmediate(r));
    h.advance(1000);
  }
  await stopping;
  await h.d.idle();
  assert.equal(h.d.state, D.COPIED, h.d.detail);
  assert.deepEqual(used.map((u) => u[0]), ['microsoft/mai-transcribe-2', 'microsoft/mai-transcribe-2', 'openai/gpt-transcribe']);
  assert.equal(used[0][1], 0); // busy answers are this loop's, not the client's
  const e = h.note();
  assert.equal(e.text, 'from the fallback');
  assert.equal(e.fallbackUsed, 'openai/gpt-transcribe');
  const tries = e.log.filter((x) => x.step === 'speech');
  assert.equal(tries.length, 3);
  assert.match(tries[0].error, /HTTP 429 too many requests from Azure/);
  assert.equal(tries[2].ok, true);
  // A 429 wasn't run, so nothing unknown is left to charge.
  assert.equal(e.unconfirmed, 0);
});

test('whenEveryTryIsBusyTheNoteSaysSoAndKeepsTheAudio', async () => {
  const h = harness({ prefs: { fallbackModel: 'none' } });
  h.d.transcribeChunk = async () => {
    throw new Busy(429, 'HTTP 429 too many requests: Rate limit exceeded', 0);
  };
  const problems = [];
  h.d.on('problem', (p) => problems.push(p));
  await h.d.start();
  h.mic.speak(1200);
  const stopping = h.d.stop();
  for (let i = 0; i < 200 && h.d.state !== D.ERROR; i++) {
    await new Promise((r) => setImmediate(r));
    h.advance(1000);
  }
  await stopping;
  assert.equal(h.d.state, D.ERROR);
  assert.match(h.d.detail, /Tried 5 times .* all busy\. Last answer: The model is busy or rate-limited \(HTTP 429/);
  const e = h.notes.get(h.prefs.get('sessionId', ''));
  assert.equal(e.status, 'needs attention');
  assert.match(e.transcribeFailed, /HTTP 429/);
  assert.equal(h.d.hasSavedRecording(), true);
  assert.equal(problems.length, 1);
  assert.equal(problems[0].title, 'Recording not written down');
});

test('itSaysWhenNoAnswerComesAndSendingAgainIsANewMessage', async () => {
  const h = harness();
  withAssistant(h);
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.calls.warmed, 1); // While you still talked.
  const { id, chiefRequest: first } = h.note();
  await h.d.update(id, (e) => flow.unanswered(e, 'It arrived, but no answer came: broke off', h.d.clock()));
  h.d.answerFailed(first, 'It arrived, but no answer came: broke off');
  assert.equal(h.d.session.assistant, D.FAILED);
  assert.equal(flow.delivery(h.note(), h.d.clock()), flow.Delivery.NEEDS_OK);
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.d.session.assistant, D.DONE);
  assert.deepEqual(h.calls.assistant.map((c) => c.request), ['request-001', 'request-002']);
});

test('aRequestIdTooShortForTheLinkIsReplaced', async () => {
  const h = harness();
  withAssistant(h);
  await h.dictate();
  await h.d.update(h.d.session.noteId, (e) => (e.chiefRequest = 'abc123'));
  h.d.tapSend();
  await h.d.idle();
  assert.equal(h.calls.assistant[0].request, 'request-001');
});

test('whileItIsDoneOrOnItsWayThePanelSaysSo', async () => {
  const h = harness();
  withAssistant(h);
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  const request = h.note().chiefRequest;
  h.d.progress(request, 'waiting', 'it is asleep');
  assert.equal(h.d.session.message, "Waiting for Henry: it is asleep");
  h.d.progress(request, 'working', null);
  assert.equal(h.d.session.message, 'Sent to Henry');
  assert.equal(h.d.snapshot().waitingForReply, true);
  h.d.answerDone(request);
  assert.equal(h.d.snapshot().waitingForReply, false);
  assert.equal(h.timers.pending(), D.PANEL_IDLE_MS);
});

/** Telemetry as installed in the app, writing to a file of its own; events() reads them. */
function watched(t, h) {
  const telemetry = require('../src/core/telemetry');
  const dir = require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'dd-watched-'));
  const m = new telemetry.Telemetry({ file: require('path').join(dir, 'e.jsonl'), state: new MemoryPrefs(), prefs: h.prefs, link: { configured: () => false, accepts: () => false, who: () => 'Henry' }, network: () => 'wifi', timers: h.timers, clock: () => h.d.clock() });
  telemetry.install(m);
  h.d.outbox = new (require('../src/core/outbox').Outbox)({ prefs: h.prefs, timers: h.timers, log() {} });
  t.after(() => {
    telemetry.install(null);
    require('fs').rmSync(dir, { recursive: true, force: true });
  });
  return { m, events: () => m.lines().map((l) => JSON.parse(l)) };
}

test('aDictationAndItsMessageAreReportedAsTimesNeverText', async (t) => {
  const h = harness();
  withAssistant(h);
  const { m, events } = watched(t, h);
  h.fx.transcripts = ['my very private words'];
  h.fx.assistantError = Object.assign(new Error('my very private words'), { status: 502 });
  await h.dictate();
  h.d.tapSend();
  await h.d.idle();
  const [d, msg, problem] = events();
  assert.deepEqual([d.kind, d.result, d.model, d.parts, d.tries], ['dictation', 'ok', 'microsoft/mai-transcribe-2', 1, 1]);
  assert.ok(d.audioMs > 0 && d.ms >= 0 && !('again' in d));
  assert.deepEqual([msg.kind, msg.result, msg.error, msg.request], ['message', 'failed', 'HTTP 502', h.note().chiefRequest]);
  assert.deepEqual([problem.kind, problem.key, problem.what], ['problem', 'chief:' + msg.request, 'message']);
  assert.ok(!m.read().includes('private'));
});

test('aFailedRecordingStaysAProblemUntilRetriedOrDiscarded', async (t) => {
  for (const end of ['retry', 'discard']) {
    const h = harness();
    const { events } = watched(t, h);
    h.fx.transcribeError = Object.assign(new Error('denied'), { status: 401 });
    await h.d.start();
    h.mic.speak(1200);
    await h.d.stop();
    await h.d.idle();
    const first = events();
    assert.deepEqual(first.map((e) => [e.kind, e.result || e.what, e.error]), [['dictation', 'failed', 'HTTP 401'], ['problem', 'recording', 'HTTP 401']]);
    h.fx.transcribeError = null;
    if (end === 'retry') await h.d.retry();
    else await h.d.discard();
    await h.d.idle();
    const over = events().filter((e) => e.kind === 'problem' && e.resolved);
    assert.deepEqual(over.map((e) => [e.key, e.letGo === true]), [[first[1].key, end === 'discard']], end);
    if (end === 'retry') assert.equal(events().find((e) => e.kind === 'dictation' && e.result === 'ok').again, true);
  }
});

test('aShortWordIsSentATapIsNot', async () => {
  for (const [ms, asked] of [[80, 0], [120, 1], [250, 1]]) {
    const h = harness();
    h.fx.transcripts = ['Ja.'];
    await h.d.start();
    h.mic.speak(ms);
    await h.d.stop();
    await h.d.idle();
    assert.equal(h.calls.transcribe.length, asked, ms + ' ms');
  }
});

test('theNotesLogNamesTheRefusedFlacAlsoWhenTheWavFails', async () => {
  const h = harness();
  h.fx.transcribeError = Object.assign(new Error('HTTP 400'), { audioFormat: 'wav', formatNote: 'FLAC refused (HTTP 400), sent again as WAV' });
  await h.d.start();
  h.mic.speak(1200);
  await h.d.stop();
  await h.d.idle();
  assert.ok(JSON.stringify(h.latest().log).includes('FLAC refused (HTTP 400), sent again as WAV'));
});

test('aNoteDeletedWhileItsSendFailsIsNoProblem', async (t) => {
  const h = harness();
  withAssistant(h);
  const { events } = watched(t, h);
  await h.dictate();
  let fail;
  h.fx.assistantGate = new Promise((r) => (fail = r));
  h.fx.assistantError = new Error('gone');
  h.d.tapSend();
  await new Promise((r) => setTimeout(r, 20));
  h.notes.clear();
  fail();
  await h.d.idle();
  assert.equal(events().filter((e) => e.kind === 'problem').length, 0);
  assert.equal(h.d.outbox.failures().length, 0);
});

test('anHourOfflineIsAnHoursWaitAlsoAfterARestart', async (t) => {
  const h = harness();
  withAssistant(h);
  h.fx.assistantError = new Error('no network');
  const first = watched(t, h);
  await h.d.start();
  h.d.tapSend();
  h.mic.speak(1200);
  h.advance(1200);
  await h.d.stop();
  await h.d.idle();
  const id = h.note().id;
  const [failed] = first.events().filter((e) => e.kind === 'message');
  assert.equal(failed.result, 'failed');
  assert.ok(failed.waitMs < 60_000, String(failed.waitMs));
  // Quit; an hour later another run finds the note, and only it.
  const later = harness();
  withAssistant(later);
  later.notes.set(id, JSON.parse(JSON.stringify(h.notes.get(id))));
  later.advance(3600_000);
  const second = watched(t, later);
  assert.equal(await later.d.sendNote(id, 'USER'), null);
  const [ok] = second.events().filter((e) => e.kind === 'message');
  assert.deepEqual([ok.result, ok.request, ok.tries], ['ok', failed.request, 2]);
  assert.ok(ok.waitMs > 3590_000 && ok.waitMs < 3610_000, String(ok.waitMs));
  assert.ok(ok.ms < 60_000);
});

test('aWaitIsLeftOutWhenTheClockWasSetBack', async (t) => {
  const h = harness();
  withAssistant(h);
  const { events } = watched(t, h);
  await h.dictate();
  await h.d.update(h.d.session.noteId, (e) => (e.created += 86400_000));
  h.d.tapSend();
  await h.d.idle();
  const [e] = events().filter((x) => x.kind === 'message');
  assert.equal(e.result, 'ok');
  assert.ok(!('waitMs' in e));
});
