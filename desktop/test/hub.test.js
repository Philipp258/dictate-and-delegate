'use strict';
// The hub at the app's start: what the app was closed, killed or refused by the disk in the middle of.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const { Chat, Item } = require('../src/core/chat');
const { HistoryEntry } = require('../src/core/history-entry');
const { waitFor } = require('../src/core/util');
const { Recording } = require('../src/core/hub');
const talkAccess = require('../src/core/talk-access');
const { SCRIBE, MAI, SONIOX, INWORLD } = require('../src/core/live-speech');
const { app } = require('./support/app');
const { hubOn } = require('./support/hub');

/** So many ms of a loud tone. */
function tone(ms) {
  const b = Buffer.alloc(ms * 32);
  for (let i = 0; i + 1 < b.length; i += 2) b.writeInt16LE((i / 2) % 40 < 20 ? 3000 : -3000, i);
  return b;
}

/** A recording as it is on the disk while it goes on: its words up to heard ms, its sound of length ms. */
function going(ctx, { id = 'r1', heard = 1000, length = 4000 } = {}) {
  const e = HistoryEntry.create(id, 'microsoft/mai-transcribe-2.5', 0), c = new Chat();
  if (heard) c.add(new Item({ text: 'This was heard.', at: Date.now(), from: 0, to: heard, open: true }));
  Object.assign(e.json, { status: 'recording', chat: c.json(), parts: 1, text: heard ? 'This was heard.' : '' });
  ctx.history.save(e);
  fs.writeFileSync(ctx.hub.file(id, 0), tone(length));
  return id;
}

const items = (ctx, id) => Chat.from(ctx.history.get(id).json.chat).items;

test('killedWhileRecordingTheWordsStayAndTheRestIsWrittenDownFromTheSound', async (t) => {
  const ctx = app(t, { transcribe: async () => ({ text: 'And this was not.', cost: 0.001 }) }), hub = hubOn(ctx), id = going(ctx);
  hub.recover();
  const e = ctx.history.get(id);
  assert.deepEqual([e.json.status, e.json.interrupted, e.duration()], ['complete', true, 4]);
  assert.match(ctx.told[0].title, /ended by itself/);
  await waitFor(() => items(ctx, id).every((i) => i.who === 'ME') && !hub.working());
  assert.deepEqual(items(ctx, id).map((i) => i.text), ['This was heard.', 'And this was not.']);
  assert.ok(items(ctx, id).every((i) => !i.request && !i.open), 'nothing goes to anybody by itself');
  assert.ok(ctx.archive.get(id), 'its sound is kept for playing');
  assert.equal(fs.existsSync(hub.file(id, 0)), false, 'and the one of the recording is not needed any more');
});

test('whatCannotBeWrittenDownKeepsItsPlaceAndItsSound', async (t) => {
  const ctx = app(t), hub = hubOn(ctx, { ready: false }), id = going(ctx);
  hub.recover();
  await waitFor(() => !hub.working() && items(ctx, id)[1].why);
  assert.deepEqual([items(ctx, id)[1].who, items(ctx, id)[1].from, items(ctx, id)[1].to], ['GAP', 1000, 4000]);
  assert.ok(fs.existsSync(hub.file(id, 0)));
});

test('killedRightAfterTheLastWordNothingIsMissing', (t) => {
  const ctx = app(t), hub = hubOn(ctx), id = going(ctx, { heard: 3500 });
  hub.recover();
  assert.deepEqual(items(ctx, id).map((i) => i.who), ['ME']);
});

test('aNoteThatCannotBeReadKeepsItsSoundAndSaysWhere', (t) => {
  const ctx = app(t), hub = hubOn(ctx), id = going(ctx);
  fs.writeFileSync(ctx.history.file(id), '{"id": "r1", "te');
  hub.recover();
  assert.ok(fs.existsSync(hub.file(id, 0)));
  assert.ok(ctx.told.some((p) => p.id === id && p.text.includes(hub.file(id, 0))));
  assert.equal(fs.readFileSync(ctx.history.file(id), 'utf8'), '{"id": "r1", "te', 'and is left as it is');
});

test('theSoundOfADeletedRecordingGoes', (t) => {
  const ctx = app(t), hub = hubOn(ctx), id = going(ctx);
  fs.rmSync(ctx.history.file(id));
  hub.recover();
  assert.equal(fs.existsSync(hub.file(id, 0)), false);
  assert.deepEqual(ctx.told, []);
});

test('oneThatCannotBeSavedKeepsItsSoundAndIsSavedLater', async (t) => {
  const ctx = app(t, { transcribe: async () => ({ text: 'And this was not.', cost: null }) }), hub = hubOn(ctx), id = going(ctx), { save } = ctx.history;
  ctx.history.save = () => { throw new Error('No room.'); };
  hub.recover();
  assert.ok(fs.existsSync(hub.file(id, 0)));
  assert.match(ctx.told.find((p) => p.id === id).title, /Not saved/);
  ctx.history.save = save;
  hub.saveAgain(id);
  await waitFor(() => !hub.working() && items(ctx, id).length === 2 && items(ctx, id)[1].who === 'ME');
  assert.equal(ctx.history.get(id).json.status, 'complete');
});

// Room comes back between two steps of the start: the note mustn't be called complete without its gap.
test('aSaveThatFailsOnlyOnceLosesNothing', (t) => {
  const ctx = app(t), hub = hubOn(ctx, { ready: false }), id = going(ctx), { save } = ctx.history;
  let failed = 0;
  ctx.history.save = function (e) {
    if (!failed++) throw new Error('No room.');
    return save.call(this, e);
  };
  hub.recover();
  assert.ok(failed > 0);
  assert.ok(fs.existsSync(hub.file(id, 0)), 'its sound is all there is of the rest');
  hub.saveAgain(id);
  assert.deepEqual(items(ctx, id).map((i) => i.who), ['ME', 'GAP']);
});

test('aRecordingWhoseSoundIsGoneIsComplete', (t) => {
  const ctx = app(t), hub = hubOn(ctx), id = going(ctx);
  fs.rmSync(hub.file(id, 0));
  hub.recover();
  assert.equal(ctx.history.get(id).json.status, 'complete');
});

test('whatWasOnItsWayWithNobodySendingItIsInYourHands', (t) => {
  const ctx = app(t), hub = hubOn(ctx), e = HistoryEntry.create('r2', '', 1), c = new Chat();
  c.add(new Item({ text: 'Hello', at: 1, handedTo: 0, request: 'r2-1', sent: 'SENDING' }));
  Object.assign(e.json, { status: 'complete', chat: c.json(), parts: 1, text: 'Hello' });
  ctx.history.save(e);
  hub.recover();
  const [i] = items(ctx, 'r2');
  assert.equal(i.sent, 'FAILED');
  assert.match(i.why, /was closed before/);
});

// The key that refused the live text is the one the writing down after Stop would use, too.
test('aRefusedKeyPromisesNoOtherModel', () => {
  const refused = (...refusals) => Recording.prototype.problem.call({ hub: { openRouter: { ready: () => true }, writer: { model: () => 'a/model-x' }, access: { words: () => 'Refused.' } }, service: { refusals: () => refusals } }, { line: 'REFUSED', code: refusals.at(-1).code, into: '', assistant: -2 });
  const said = (service, code) => refused({ service, code });
  assert.doesNotMatch(said(SCRIBE, 'key_refused'), /model-x/);
  assert.match(said(SCRIBE, 'provider_refused'), /After Stop, model-x/);
  assert.match(said(MAI, 'key_refused'), /After Stop, model-x/);
  const both = refused({ service: INWORLD, code: 'key_refused' }, { service: SONIOX, code: 'service_no_credit' });
  assert.match(both, /Inworld: Refused\. Soniox: Refused\./);
  assert.doesNotMatch(both, /model-x/);
});

test('whoWritesInsteadIsSaidWhileItDoesButIsNoProblem', () => {
  const r = { hub: { access: { why: (code) => 'because of ' + code } }, standIn: () => ({ chosen: SONIOX, now: INWORLD, code: 'service_no_credit' }) };
  const v = (line) => ({ line, code: '', assistant: -2, notice: '' });
  assert.equal(Recording.prototype.instead.call(r, v('OPEN')), 'Inworld writes this down instead of Soniox: because of service_no_credit');
  assert.equal(Recording.prototype.instead.call(r, v('RETRYING')), '');
  assert.equal(Recording.prototype.problem.call(r, v('OPEN')), '');
});

// Recorded further while a stretch of the first part still waits for its text, then killed: two sound files are there.
test('killedWhileGoingOnTheLastPartIsRecoveredAndTheFirstKeepsItsStretch', (t) => {
  const ctx = app(t), hub = hubOn(ctx, { ready: false }), e = HistoryEntry.create('r3', 'm', 0), c = new Chat();
  c.add(new Item({ text: 'First.', at: 1, part: 0, from: 0, to: 1000 }));
  c.add(new Item({ who: 'GAP', at: 2, part: 0, from: 1000, to: 3000, why: 'No connection.' }));
  c.add(new Item({ text: 'Second.', at: 3, part: 1, from: 0, to: 1000, open: true }));
  Object.assign(e.json, { status: 'recording', chat: c.json(), parts: 2, text: 'First. Second.' });
  ctx.history.save(e);
  fs.writeFileSync(hub.file('r3', 0), tone(3000));
  fs.writeFileSync(hub.file('r3', 1), tone(6000));
  hub.recover();
  assert.deepEqual(items(ctx, 'r3').filter((i) => i.who === 'GAP').map((i) => [i.part, i.from, i.to]), [[0, 1000, 3000], [1, 1000, 6000]]);
  assert.equal(ctx.history.get('r3').json.status, 'complete');
  for (const n of [0, 1]) assert.ok(fs.existsSync(hub.file('r3', n)), 'the sound of part ' + n);
});

// Ended, and the disk had no room for it: what was said and changed stays as it is on the screen.
test('whatIsChangedWhileItCannotBeSavedIsSavedToo', (t) => {
  const ctx = app(t), hub = hubOn(ctx, { ready: false }), id = going(ctx, { heard: 1000, length: 4000 }), { save } = ctx.history;
  const c = new Chat(), said = new Item({ text: 'This was heard.', at: 1, from: 0, to: 1000 }), late = new Item({ text: 'And this, live.', at: 2, from: 1100, to: 3900 });
  c.add(said);
  c.add(late);
  ctx.history.save = () => { throw new Error('No room.'); };
  hub.keepUnsaved(id, c);
  assert.deepEqual(hub.of(id).chat.items.map((i) => i.text), ['This was heard.', 'And this, live.']);
  assert.match(hub.of(id).problem, /Not saved yet/);
  hub.edit(id, late.id, 'And this, changed.');
  hub.saveAgain(id);
  assert.equal(hub.of(id).chat.items[1].text, 'And this, changed.');
  hub.give(id, 0);
  assert.ok(ctx.told.some((p) => p.id === id && p.title === 'Not sent'), 'nothing goes to anybody, and that is said');
  assert.equal(hub.answer(id, id + '-1', 0, 7, 'A text.', true, '', false), false, 'the link brings it again');
  assert.ok(hub.of(id).chat.items.every((i) => !i.request));
  ctx.history.save = save;
  hub.saveAgain(id);
  assert.deepEqual(items(ctx, id).map((i) => i.text), ['This was heard.', 'And this, changed.']);
  assert.equal(ctx.history.get(id).json.status, 'complete');
  assert.equal(hub.of(id).problem, '');
});

test('aChangeThatCannotBeSavedIsTold', (t) => {
  const ctx = app(t), hub = hubOn(ctx), id = going(ctx, { heard: 3500 });
  hub.recover();
  ctx.told.length = 0;
  ctx.history.save = () => { throw new Error('No room.'); };
  hub.edit(id, items(ctx, id)[0].id, 'Changed.');
  assert.ok(ctx.told.some((p) => p.id === id && /Not saved/.test(p.title)));
});

test('voicesAreToldApartOnlyWhereOthersAreExpected', (t) => {
  const ctx = app(t), hub = hubOn(ctx), r = { hub, computerSound: false };
  ctx.prefs.set('talkMine', 'de');
  const asked = (into) => {
    hub.access.service = (_kind, _translating, speech) => (r.speech = speech);
    Recording.prototype.hearing.call(r, {}, () => ({ into, theirs: '' })).close();
    return JSON.parse(r.speech(SONIOX).hello());
  };
  const alone = asked('');
  assert.deepEqual([alone.enable_speaker_diarization, alone.language_hints], [false, ['de']]);
  const translating = asked('de');
  assert.deepEqual([translating.enable_speaker_diarization, 'language_hints' in translating], [true, false]);
  r.computerSound = true;
  assert.ok(asked('').enable_speaker_diarization);
  r.computerSound = false;
  ctx.prefs.set(talkAccess.VOICES, true);
  assert.ok(asked('').enable_speaker_diarization);
});
