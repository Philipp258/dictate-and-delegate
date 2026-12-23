'use strict';
// The call controller (HandsFreeService's platform-free part) wired to fakes: no Java test of its
// own (the service's statics are in handsfree-live.test.js), so these check the wiring.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const HandsFree = require('../src/core/handsfree');
const { HandsFreeCall } = require('../src/core/handsfree-call');
const { Link, parse } = require('../src/core/link');
const { MemoryPrefs } = require('../src/core/store');
const { frame, until } = require('./support/handsfree-fakes');
const { fakeLink } = require('./support/fake-link');

const QUICK = { again: [20, 20, 40], stood: 0, linger: 20 };

/** A call's pieces, at a service of its own that says nothing by itself. */
async function fakes(t, { texts = [], live = null } = {}) {
  const w = { notes: [], spoken: [], cues: [], heard: [], ended: false, changes: 0, log: [] };
  w.prefs = new MemoryPrefs({ [HandsFree.PAUSE_MS]: 1000, [HandsFree.LIVE]: live != null });
  w.service = await fakeLink({ answer: () => {} });
  w.state = new MemoryPrefs();
  w.link = new Link({ state: w.state, key: () => w.service.key, hello: { version: '1', device: 'Mac' }, times: QUICK });
  w.link.use(parse(w.service.link), { t: 'welcome', name: 'Alfred', open: '', accepts: [], box: 'box-1', n: 0 });
  w.link.start();
  w.link.on('arrived', (e) => w.notes.push(e.note));
  w.withdrawn = [];
  w.link.on('withdrawn', (e, why) => w.withdrawn.push([e.note.text, why]));
  t.after(async () => {
    if (w.call) await w.call.finish();
    w.link.stop();
    await w.service.stop();
  });
  w.start = (o) => {
    w.call = new HandsFreeCall(w.opts);
    w.session = w.call.start(o);
    return w.call;
  };
  w.said = () => w.service.of('said');
  w.end = () => w.service.of('call').find((f) => f.state === 'ended');
  w.voice = {
    callOpen: false,
    warmed: 0,
    openCall() {
      this.callOpen = true;
    },
    warm() {
      this.warmed++;
    },
    shutdown() {
      this.shut = true;
    },
  };
  w.speaker = {
    prepare: (request, text) => text,
    play(request, text, prepared, p) {
      w.spoken.push(text);
      w.playback = p;
      p.started(1000);
    },
    stop() {
      const p = w.playback;
      w.playback = null;
      if (p) p.ended(false);
    },
  };
  w.opts = {
    prefs: w.prefs,
    link: w.link,
    log: (line) => w.log.push(line),
    speechModel: 'test/model',
    hintWords: ['Jana'],
    transcribe: async (wav, { model, hints }) => {
      w.hints = hints;
      return { text: texts.shift(), cost: 0.0001 };
    },
    judge: null,
    createLive: live,
    speaker: w.speaker,
    voice: w.voice,
    voiceChoice: { tag: () => 'Kokoro', model: 'hexgrad/kokoro-82m' },
    playCue: (c) => {
      w.cues.push(c);
      return true;
    },
    microphone: null,
    onChange: () => w.changes++,
    onEnded: () => (w.ended = true),
  };
  return w;
}

/** Speech, then the pause that ends it, fed to the call. */
function talk(call) {
  for (let i = 0; i < 50; i++) call.frame(frame(50));
  for (let i = 0; i < 60; i++) call.frame(frame(6000));
  for (let i = 0; i < 60; i++) call.frame(frame(50));
}

test('aCallSaysItStartedSendsATurnKeepsItsNoteReadsTheAnswerAndSaysItEnded', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hf-call-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const w = await fakes(t, { texts: ['Book the hotel. Over.'] });
  w.opts.logFile = path.join(dir, 'handsfree.log');
  const call = w.start();
  await until(() => w.service.of('call').length === 1);
  assert.equal(w.service.of('call')[0].call, call.callId);
  talk(call);
  await until(() => w.said().length === 1);
  const [m] = w.said();
  assert.equal(m.text, 'Book the hotel.');
  assert.equal(m.from, 'call');
  assert.equal(m.call, call.callId);
  assert.deepEqual(m.missed, []);
  assert.ok(w.hints.includes('Jana') && w.hints.includes('over') && w.hints.includes('end the call'));
  await until(() => w.notes.length === 1);
  const note = w.notes[0];
  assert.equal(note.text, 'Book the hotel.');
  assert.equal(note.handsFree, true);
  assert.equal(note.call, call.callId);
  assert.equal(note.chiefRequest, m.id);
  assert.equal(note.knownCost, '0.0001');
  assert.ok(note.handsFreeLog.some((l) => l.includes('speech model test/model: ')), String(note.handsFreeLog));
  assert.deepEqual(note.steps.map((x) => x.kind), ['speech', 'link']);
  assert.equal(call.snapshot().liveLabel, 'Sent ✓');
  // The answer comes in pieces.
  w.service.say('Booked.', { to: m.id, call: call.callId });
  await until(() => w.spoken.length === 1);
  let snap = call.snapshot();
  assert.equal(snap.live, 'PLAYING');
  assert.equal(snap.reply, 'Booked.');
  assert.equal(snap.canSend, false);
  assert.equal(snap.cost, 0.0001);
  w.service.say('For Friday.', { to: m.id, call: call.callId });
  await until(() => w.session.held() === 1);
  w.playback.ended(true);
  await until(() => w.spoken.length === 2);
  assert.equal(w.cues.filter((c) => c === 'REPLY').length, 1, 'one answer, one sound');
  w.service.done(m.id);
  await until(() => !w.session.waitsForReply());
  w.playback.ended(true);
  snap = call.snapshot();
  assert.equal(snap.liveLabel, 'Mic paused after the reply');
  assert.ok(w.cues.includes('HEARD') && w.cues.includes('SENT') && w.cues.includes('REPLY'), String(w.cues));
  await until(() => w.service.of('heard').length === 2);
  assert.deepEqual(w.service.of('heard').map((f) => f.ns), [[1], [2]]);
  const before = Date.now();
  await call.finish();
  assert.ok(w.ended);
  assert.deepEqual(w.end().missed, []);
  assert.ok(Math.abs(w.end().at - before) < 500);
  assert.equal(call.snapshot().live, 'ENDED');
  assert.equal(call.current(), null);
  const log = fs.readFileSync(w.opts.logFile, 'utf8');
  assert.ok(/── call started \d\d:\d\d ──/.test(log), log);
  assert.ok(log.includes('started · send [over] · end [end the call] · voice Kokoro · live transcription off · pause 1000 ms'), log);
  assert.ok(log.includes('call ended · $0.0001 on OpenRouter'), log);
  assert.ok(log.includes('audio: kept open for the call'), log);
  assert.equal(w.voice.warmed, 1);
  assert.ok(w.voice.shut, 'the voice shut down at the end');
});

test('hangingUpInAnAnswerSaysWhichPiecesWereNotHeard', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel. Over.'] });
  w.speaker.heardChars = () => 'The first one is'.length;
  const call = w.start();
  talk(call);
  await until(() => w.said().length === 1);
  const { id } = w.said()[0];
  for (const text of ['The first one is by the river.', 'The second is in town.']) w.service.say(text, { to: id, call: call.callId });
  await until(() => w.spoken.length === 1 && w.session.held() === 1);
  await call.finish();
  assert.deepEqual(w.end().missed, [{ n: 1, upTo: 'The first one is' }, { n: 2, upTo: '' }]);
});

test('lastWordsGoBeforeTheEndAlsoWithoutAConnection', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel.'] });
  const call = w.start();
  await until(() => w.service.of('call').length === 1);
  await w.service.down();
  talk(call);
  await until(() => w.session.pending() !== '');
  const { END_WAIT_MS } = require('../src/core/handsfree-call');
  const from = Date.now();
  await call.finish();
  assert.ok(Date.now() - from < END_WAIT_MS + 2000, 'quitting needn\'t wait for the connection');
  assert.ok(w.session.reasons().every((r) => !r.text.startsWith('Sent')), 'not said to be sent');
  assert.equal(call.snapshot().shortLabel, 'Not sent yet');
  assert.ok(w.link.unsent());
  await w.service.up();
  await until(() => w.end());
  assert.deepEqual(w.service.taken.map((f) => f.text || f.state), ['started', 'Book the hotel.', 'ended']);
  await until(() => w.notes.length === 1);
  assert.ok(!w.link.unsent());
  assert.equal(call.snapshot().shortLabel, 'Ended');
});

test('aCutInTheCallIsShownWithItsReasonAndHealsByItself', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel. Over.'] });
  let skew = 0;
  w.opts.clock = () => Date.now() + skew;
  const call = w.start();
  await until(() => w.service.of('call').length === 1);
  await w.service.down();
  await until(() => w.link.status().why !== '');
  assert.equal(call.snapshot().trouble, '', 'a short cut is not shown');
  skew = 3000;
  await until(() => call.snapshot().trouble !== '');
  assert.match(call.snapshot().trouble, /^The connection to Alfred is gone \(.+\)\. What you say is kept and goes once it's back\.$/);
  talk(call);
  await until(() => call.snapshot().live === 'SENDING');
  assert.equal(call.snapshot().shortLabel, 'Connection gone · trying again');
  await w.service.up();
  await until(() => w.said().length === 1);
  await until(() => call.snapshot().trouble === '');
  assert.ok(call.snapshot().reasons.some((r) => r.text === 'The connection to Alfred is back'));
  assert.equal(w.said()[0].text, 'Book the hotel.');
});

test('anAssistantThatCantBeReachedAFailureAndATextToInsertAreSaid', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel. Over.', 'Write to Jana. Over.'] });
  const call = w.start();
  talk(call);
  await until(() => w.said().length === 1);
  const first = w.said()[0].id;
  w.service.state(first, 'waiting', 'it restarts');
  await until(() => call.snapshot().trouble === "Waiting for Alfred: it restarts");
  w.service.state(first, 'working');
  await until(() => call.snapshot().trouble === '');
  w.service.failed(first, 'it gave up');
  await until(() => w.spoken.length === 1);
  assert.equal(w.spoken[0], 'No answer to your message: it gave up');
  assert.ok(!w.session.waitsForReply());
  w.playback.ended(true);
  await new Promise((r) => setTimeout(r, 900)); // The microphone's pause after a reply.
  talk(call);
  await until(() => w.said().length === 2);
  const second = w.said()[1].id;
  w.service.insert('Dear Jana', { to: second });
  w.service.done(second);
  await until(() => w.spoken.length === 2);
  assert.equal(w.spoken[1], 'The text is ready, in your notes.');
  await call.finish();
  assert.deepEqual(w.service.of('heard'), [], "the app's own words aren't told of");
});

test('aNewCallRightAfterKeepsItsOwnEventsAndTheOldOnesEndGoesFirst', async (t) => {
  const w = await fakes(t);
  const first = w.start();
  await until(() => w.service.of('call').length === 1);
  const done = first.finish();
  const second = new HandsFreeCall(w.opts);
  second.start();
  await done;
  await until(() => w.service.of('call').length === 3);
  const seen = w.service.of('call').map((f) => [f.call === first.callId ? 1 : 2, f.state]);
  assert.deepEqual(seen.filter(([c]) => c === 1), [[1, 'started'], [1, 'ended']]);
  w.service.say('News', { call: second.callId });
  await until(() => w.spoken.length === 1);
  await second.finish();
  assert.deepEqual(w.service.of('call').at(-1).missed, [{ n: 1, upTo: '' }]);
});

test('refusedWordsAreKeptAndGoWithTheNextMessageAndSoDoesTheirCost', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel. Over.', 'And the train. Over.'] });
  w.service.fault = (f) => (f.t === 'said' ? 'busy' : null);
  const call = w.start();
  talk(call);
  await until(() => w.session.error() === 'Not sent: busy just now');
  w.service.fault = () => null;
  await new Promise((r) => setTimeout(r, 400)); // Its sound isn't your speech.
  talk(call);
  await until(() => w.said().length === 1);
  assert.equal(w.said()[0].text, 'Book the hotel. And the train.');
  await until(() => w.notes.length === 1);
  assert.equal(w.notes[0].knownCost, '0.0002');
});

test('liveTranscriptionWithoutItsKeyIsSaidAtTheStart', async (t) => {
  const w = await fakes(t, { live: () => ({ missingKey: 'AssemblyAI' }) });
  const lines = [];
  w.opts.log = (l) => lines.push(l);
  const call = new HandsFreeCall(w.opts);
  call.start();
  assert.equal(call.snapshot().liveKeyMissing, 'AssemblyAI');
  assert.equal(call.snapshot().shortLabel, 'Live off · no AssemblyAI key');
  assert.ok(lines.some((l) => l.includes('live transcription on, but no AssemblyAI key: written down from audio')), lines.join('\n'));
  await call.finish();
});

test('liveTranscriptionGetsTheKeytermsAndItsTextGoesToTheSession', async (t) => {
  let terms = null;
  const live = {
    choice: { model: 'u3-rt-pro', provider: 'assemblyai' },
    changed: null,
    onFailure: null,
    events: null,
    opened: 0,
    speech() {
      this.opened++;
    },
    audio() {},
    text: () => '',
    take: async () => '',
    discard() {},
    working: () => true,
    failure: () => '',
    close() {
      this.closed = true;
    },
  };
  const w = await fakes(t, { live: (keyterms) => ((terms = keyterms), live) });
  const lines = [];
  w.opts.log = (l) => lines.push(l);
  const call = new HandsFreeCall(w.opts);
  const session = call.start();
  assert.deepEqual(terms, ['over', 'end the call']);
  assert.equal(session.live, live);
  assert.equal(live.opened, 1, 'opened at the start');
  assert.equal(typeof live.changed, 'function');
  assert.ok(lines.some((l) => l.includes('live transcription u3-rt-pro (assemblyai)')), lines.join('\n'));
  await call.finish();
  await until(() => live.closed === true);
});

test('microphoneAudioInAnyChunksBecomesTwentyMillisecondFrames', async (t) => {
  const w = await fakes(t);
  let onFrame = null;
  w.opts.microphone = {
    start(f) {
      onFrame = f;
    },
    stop() {
      w.micStopped = true;
    },
  };
  const call = new HandsFreeCall(w.opts);
  const session = call.start();
  const seen = [];
  const original = session.frame.bind(session);
  session.frame = (f) => {
    seen.push(f.length);
    original(f);
  };
  onFrame(Buffer.alloc(1000));
  onFrame(Buffer.alloc(1000));
  assert.deepEqual(seen, [640, 640, 640]);
  await call.finish();
  assert.ok(w.micStopped);
});

test('theSpeakerIsMadeForTheCallItsVoiceFailuresAndCostsGoToTheSessionNotesAndTheCallsCost', async (t) => {
  const w = await fakes(t, { texts: ['Book the hotel. Over.'] });
  let hooks = null;
  w.opts.speaker = null;
  w.opts.createSpeaker = (h) => {
    hooks = h;
    return w.speaker;
  };
  const updates = [];
  w.opts.updateNote = async (request, fn) => {
    const e = new (require('../src/core/history-entry').HistoryEntry)({ id: 'n', knownCost: '0.0001' });
    fn(e);
    updates.push([request, e.json]);
  };
  const call = new HandsFreeCall(w.opts);
  const session = call.start();
  talk(call);
  await until(() => w.said().length === 1);
  hooks.onVoiceFailed('Kokoro: HTTP 503: No provider available', true);
  assert.equal(session.voiceError(), 'Kokoro: HTTP 503: No provider available');
  await hooks.onCost({ request: w.said()[0].id, choice: { model: 'hexgrad/kokoro-82m' }, cost: 0.00003, costText: '0.00003', ms: 420 });
  assert.equal(updates.length, 1);
  assert.equal(updates[0][0], w.said()[0].id);
  assert.equal(updates[0][1].voiceCost, '0.00003');
  assert.equal(updates[0][1].knownCost, '0.00013');
  assert.equal(updates[0][1].voiceModel, 'hexgrad/kokoro-82m');
  assert.deepEqual(updates[0][1].steps, [{ kind: 'voice', model: 'hexgrad/kokoro-82m', ms: 420, cost: '0.00003' }]);
  assert.equal(call.snapshot().cost, 0.00013);
  hooks.event('voice line');
  await call.finish();
});

test('aCallIsReportedAsTimesAndCountsNeverText', async (t) => {
  const telemetry = require('../src/core/telemetry');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hf-telemetry-'));
  const m = new telemetry.Telemetry({ file: path.join(dir, 'e.jsonl'), state: new MemoryPrefs(), prefs: new MemoryPrefs(), link: { accepts: () => false, status: () => ({}) }, network: () => 'wifi' });
  telemetry.install(m);
  try {
    const w = await fakes(t, { texts: ['Book the hotel. Over.'] });
    const arrived = [];
    w.opts.sent = (request) => arrived.push(request);
    const call = new HandsFreeCall(w.opts);
    call.start();
    talk(call);
    await until(() => arrived.length === 1);
    assert.deepEqual(arrived, [w.said()[0].id]);
    // One that fails is counted too, and settles nothing.
    w.service.fault = (f) => (f.t === 'said' ? 'refuse' : null);
    await assert.rejects(call.sendMessage('Book the hotel', 'request-2', 'test/model', { from: Date.now() - 600_000, tries: 3 }));
    w.service.fault = () => null;
    assert.equal(arrived.length, 1);
    call.voiceFailed('Kokoro: HTTP 503: Book the hotel', true);
    await call.finish();
    const events = m.lines().map((l) => JSON.parse(l));
    const of = (kind) => events.filter((e) => e.kind === kind);
    assert.deepEqual(of('call').map((e) => [e.turns, e.ended, e.reconnects]), [[1, 'by hand', 0]]);
    assert.deepEqual(of('message').map((e) => [e.result, e.request, e.handsFree]), [['ok', w.said()[0].id, true], ['failed', 'request-2', true]]);
    const [ok, late] = of('message');
    assert.ok(ok.tries === 1 && ok.waitMs >= ok.ms && ok.waitMs < 60_000, JSON.stringify(ok));
    assert.ok(late.tries === 3 && late.waitMs >= 600_000 && late.waitMs < 660_000 && late.ms < 60_000, JSON.stringify(late));
    assert.deepEqual(of('problem').map((e) => [e.key, e.error]), [['voice', 'HTTP 503']]);
    assert.ok(!m.read().includes('hotel'));
  } finally {
    telemetry.install(null);
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('whatACallCouldNotWriteDownOrHandOverIsLeftForANoteAndNothingElseIs', async (t) => {
  const { CallLeftovers, gather } = require('../src/core/call-sounds');
  const CallWait = require('../src/core/call-wait');
  const { HandsFreeSession } = require('../src/core/handsfree-session');
  const retry = HandsFreeSession.leftoverRetryMs;
  HandsFreeSession.leftoverRetryMs = 10;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'hf-left-'));
  t.after(() => {
    HandsFreeSession.leftoverRetryMs = retry;
    fs.rmSync(root, { recursive: true, force: true });
  });
  // The link: gone for a while, it keeps the words itself; forgotten, the call does.
  for (const how of ['fine', 'away', 'forgotten']) {
    const w = await fakes(t, { texts: ['Book the hotel.'] });
    let adopted = 0;
    const leftovers = new CallLeftovers({ root, adopt: async () => adopted++ });
    w.opts.openSounds = (id) => leftovers.open(id);
    w.opts.closeSounds = (sounds) => leftovers.close(sounds);
    const call = w.start();
    await until(() => w.service.of('call').length === 1);
    if (how === 'away') await w.service.down();
    if (how === 'forgotten') w.link.forget();
    talk(call);
    assert.ok(call.waits(0, CallWait.MESSAGE_MS) > 0, 'a call going on');
    assert.deepEqual(leftovers.waiting(), [], 'its folder is its own while it is on');
    await call.finish();
    await call.left;
    assert.equal(call.waits(0, CallWait.MESSAGE_MS), 0);
    assert.equal(adopted, how === 'forgotten' ? 1 : 0, how);
    if (how === 'forgotten') assert.equal((await gather(leftovers.waiting()[0].dir)).words, 'Book the hotel.');
    else assert.deepEqual(leftovers.waiting(), []);
    if (how === 'away') assert.ok(w.state.get('link', {}).queue.some((e) => e.frame.text === 'Book the hotel.'));
  }
});
