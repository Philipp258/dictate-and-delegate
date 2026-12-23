'use strict';
// What a call left, as the window has it: its note says it's a call's, and Retry and Discard on that
// note act on its own sound, never on the dictation's saved recording.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { createMethods } = require('../src/main/api');
const { AudioArchive } = require('../src/core/audio-archive');
const { CallLeftovers, STATE } = require('../src/core/call-sounds');
const { CallNotes } = require('../src/core/call-notes');
const { Dictation, FilePendingAudio } = require('../src/core/dictation');
const { HistoryStore } = require('../src/core/history-store');
const { HistoryEntry } = require('../src/core/history-entry');
const { MemoryPrefs } = require('../src/core/store');

function app(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-calls-'));
  const prefs = new MemoryPrefs();
  const history = new HistoryStore(path.join(dir, 'notes'));
  const x = { dir, prefs, history, text: 'what I said', down: false };
  x.dictation = new Dictation({
    prefs,
    pending: new FilePendingAudio(path.join(dir, 'recording.pcm')),
    transcribe: async () => {
      if (x.down) throw new Error('the model is down');
      return { text: x.text, cost: '0' };
    },
    loadNote: async (id) => history.load(id),
    saveNote: async (n) => void history.save(new HistoryEntry(n)),
  });
  t.after(() => {
    x.dictation.destroyed = true;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  x.leftovers = new CallLeftovers({ root: path.join(dir, 'call-sounds') });
  x.calls = new CallNotes({ dir: path.join(dir, 'call-recordings'), leftovers: x.leftovers, dictation: x.dictation });
  const ctx = {
    prefs, history, log() {}, emit() {}, link: { configured: () => false, who: () => 'Henry', open: () => '', host: () => '', status: () => ({}) },
    vault: { get: () => '', remove() {} },
    profile: { fixedModel: () => 'm' },
    archive: new AudioArchive({ dir: path.join(dir, 'audio'), prefs }),
    attachments: { of: () => [], deleteNote() {} },
  };
  const asked = [];
  x.asked = asked;
  x.api = createMethods(ctx, {
    dictationState: () => ({ ...x.dictation.snapshot(), hasSavedRecording: x.dictation.hasSavedRecording() }),
    callNotes: () => x.calls,
    retryRecording: () => asked.push('retry'),
    discardRecording: () => asked.push('discard'),
  });
  x.leave = (id, seconds, words) => {
    fs.mkdirSync(path.join(dir, 'call-sounds', id), { recursive: true });
    for (let i = 0; i < seconds; i++) fs.writeFileSync(path.join(dir, 'call-sounds', id, String(i).padStart(8, '0') + '.pcm'), Buffer.alloc(32000, 5));
    fs.writeFileSync(path.join(dir, 'call-sounds', id, STATE), JSON.stringify({ words, from: 0 }));
  };
  return x;
}

const settled = async (x) => {
  for (let i = 0; i < 500 && x.calls.busy(); i++) await new Promise((r) => setTimeout(r, 5));
};

test('aCallsNoteSaysWhatItIsAndIsRetriedOnItsOwnSound', async (t) => {
  const x = app(t);
  x.leave('c1', 75, 'the start');
  await x.calls.adopt();
  let n = x.api.note('c1');
  assert.equal(n.recorded, 'From a hands-free call · 01:15 recorded');
  assert.match(n.state.line, /^From a hands-free call \(.+\): not written down: the app stopped before these words went\. The audio is kept\.$/);
  assert.ok(n.state.canRetry && n.state.canDiscard && n.state.problem);
  assert.equal(n.state.retryLabel, 'Retry');
  x.down = true;
  assert.equal(x.api.retryRecording('c1'), true);
  assert.match(x.api.note('c1').state.line, /being written down/);
  assert.ok(!x.api.note('c1').state.canRetry && !x.api.note('c1').state.canDiscard);
  assert.throws(() => x.api.deleteNote('c1'), /Wait until/);
  await assert.rejects(x.api.deleteLocalData(), /Finish recording/);
  await settled(x);
  assert.ok(x.api.note('c1').state.canRetry, 'kept');
  x.down = false;
  x.api.retryRecording('c1');
  await settled(x);
  n = x.api.note('c1');
  assert.equal(n.text, 'the start\nwhat I said');
  assert.ok(n.state.plain && !n.state.sent && !n.state.canRetry, 'written down, not sent');
  assert.equal(n.recorded, 'From a hands-free call · 01:15 recorded', 'still says so');
  assert.deepEqual(x.asked, [], 'the dictation has nothing to do with it');
});

test('aCallsNoteIsDiscardedOrDeletedWithItsSound', async (t) => {
  const x = app(t);
  x.leave('c1', 2, '');
  x.leave('c2', 2, '');
  await x.calls.adopt();
  await x.api.discardRecording('c1');
  const s = x.api.note('c1').state;
  assert.match(s.line, /you discarded the audio/);
  assert.ok(!s.canRetry && !s.canDiscard && !s.problem);
  x.api.deleteNote('c2');
  assert.equal(x.api.note('c2'), null);
  assert.deepEqual(fs.readdirSync(path.join(x.dir, 'call-recordings')), []);
  // Without a call's note, they are the saved recording's, as ever.
  x.api.retryRecording();
  await x.api.discardRecording();
  assert.deepEqual(x.asked, ['retry', 'discard']);
});
