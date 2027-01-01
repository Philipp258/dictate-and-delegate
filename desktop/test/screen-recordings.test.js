'use strict';
// Recordings of the screen: how they are kept, what was said in them, and what becomes of them after Stop.
// While you record: chat-session.test.js; the real thing: e2e/screen.e2e.js.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { ScreenRecordings, stretches, wordsOf, title, MOST_MS, MOST_BYTES, WEEK, KEPT } = require('../src/core/screen-recordings');
const { Chat, Item, NOBODY } = require('../src/core/chat');
const { HistoryEntry } = require('../src/core/history-entry');
const { waitFor } = require('../src/core/util');
const links = require('../src/core/link');
const { app } = require('./support/app');
const { hubOn } = require('./support/hub');
const { linkServer } = require('./support/link-server');

function kept(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-screens-')), clock = { now: new Date(2027, 0, 1, 18, 52, 10).getTime() }, lines = [];
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return { dir, clock, lines, open: () => new ScreenRecordings({ dir, now: () => clock.now, log: (l) => lines.push(l) }) };
}

test('whatIsRecordedIsOnTheDiskAtOnceAndThereAfterAStart', (t) => {
  const k = kept(t), s = k.open(), r = s.begin({ chat: 'c', part: 0, from: 1500 });
  assert.equal(r.name, 'Screen recording 18-52-10.webm');
  s.add(r.id, Buffer.from('one'));
  assert.equal(fs.readFileSync(s.file(r.id), 'utf8'), 'one');
  k.clock.now += 72_000;
  s.add(r.id, Buffer.from('two'));
  s.end(r.id, { to: 73_500, ms: 72_000 });
  const again = k.open().of('c');
  assert.deepEqual([again.ms, again.from, again.to, again.going, again.why], [72_000, 1500, 73_500, false, '']);
  assert.equal(title(again), 'Screen recording · 1:12');
});

test('closedInTheMiddleWhatThereIsOfItWaits', (t) => {
  const k = kept(t), s = k.open(), r = s.begin({ chat: 'c', part: 0, from: 1000 }), e = s.begin({ chat: 'd', part: 0, from: 0 });
  s.add(r.id, Buffer.from('one'));
  fs.utimesSync(s.file(r.id), new Date(r.at + 9000), new Date(r.at + 9000));
  const after = k.open(), { kept: there, empty } = after.recover();
  assert.deepEqual([there.map((x) => x.id), empty.map((x) => x.id)], [[r.id], [e.id]]);
  assert.deepEqual([after.of('c').ms, after.of('c').to, after.of('c').going], [9000, 10_000, false]);
  assert.match(after.of('c').why, /app was closed/);
  assert.equal(after.of('d'), null);
  assert.deepEqual(k.open().recover(), { kept: [], empty: [] });
});

test('atTenMinutesItEndsAndSaysSo', (t) => {
  const k = kept(t), s = k.open(), r = s.begin({ chat: 'c', part: 0, from: 0 });
  k.clock.now += MOST_MS - 1000;
  assert.equal(s.add(r.id, Buffer.from('a')), '');
  k.clock.now += 1000;
  assert.match(s.add(r.id, Buffer.from('b')), /10 minutes are the most/);
  assert.equal(s.end(r.id, { to: MOST_MS + 300, ms: MOST_MS + 300 }).ms, MOST_MS);
  assert.equal(fs.readFileSync(s.file(r.id), 'utf8'), 'ab');
});

test('tooLargeItEndsBeforeThatAndHasNoHole', (t) => {
  const k = kept(t), s = k.open(), r = s.begin({ chat: 'c', part: 0, from: 0 });
  fs.truncateSync(s.file(r.id), MOST_BYTES - 1_000_000);
  assert.match(s.add(r.id, Buffer.alloc(10)), /85 MB are the most/);
  assert.match(s.add(r.id, Buffer.alloc(1_100_000)), /85 MB are the most/);
  s.add(r.id, Buffer.alloc(5)); // It would fit, but the one before it is missing.
  assert.equal(s.bytes(r.id), MOST_BYTES - 1_000_000 + 10);
});

test('aDamagedDescriptionIsSaidAndItsVideoIsLeft', (t) => {
  const k = kept(t), s = k.open(), r = s.begin({ chat: 'c', part: 0, from: 0 });
  fs.writeFileSync(path.join(k.dir, r.id + '.json'), '{"id');
  assert.equal(k.open().of('c'), null);
  assert.ok(k.lines.some((l) => l.includes(r.id)));
  assert.ok(fs.existsSync(s.file(r.id)));
});

test('aStretchOfSoundIsCutWhereOneBeginsAndEnds', () => {
  const one = [{ id: 'v', from: 2000, to: 5000 }];
  assert.deepEqual(stretches(1000, 8000, one), [{ from: 1000, to: 2000, held: '' }, { from: 2000, to: 5000, held: 'v' }, { from: 5000, to: 8000, held: '' }]);
  assert.deepEqual(stretches(3000, 4000, one), [{ from: 3000, to: 4000, held: 'v' }]);
  assert.deepEqual(stretches(6000, 7000, one), [{ from: 6000, to: 7000, held: '' }]);
  assert.deepEqual(stretches(1000, 9000, [{ id: 'v', from: 4000, to: Infinity }]), [{ from: 1000, to: 4000, held: '' }, { from: 4000, to: 9000, held: 'v' }]);
});

test('theWordsHaveTheirTimeInTheVideo', () => {
  const rec = { id: 'v', from: 2000, ms: 10_000 }, me = (o) => Object.assign(new Item({ text: o.text }), o);
  const of = [
    me({ text: 'Before it.' }),
    me({ text: 'Here. And here.', held: 'v', lines: [{ at: 1000, text: 'Here.' }, { at: 4000, text: 'And here.' }] }),
    me({ text: 'Changed by hand.', held: 'v', lines: [{ at: 5000, text: 'Changed by hnd.' }] }),
    me({ text: 'Written down later.', held: 'v', from: 9000 }),
    me({ text: 'At the very end.', held: 'v', from: 13_000 }),
  ];
  assert.deepEqual(wordsOf(rec, of).map((w) => [w.at, w.text]), [[1000, 'Here.'], [4000, 'And here.'], [5000, 'Changed by hand.'], [7000, 'Written down later.'], [10_000, 'At the very end.']]);
});

// ---------------------------------------------------------------- after Stop

/** A chat with a recording of the screen in it, over; its assistant's service at the other end. */
async function waiting(t, { accepts = ['files', 'recording'], text = 'And this is wrong.' } = {}) {
  const service = await linkServer(), ctx = app(t);
  t.after(() => service.close());
  service.accepts = accepts;
  await links.connect(ctx, 0, service.link());
  const hub = hubOn(ctx, { links: { quietly: () => null, warm() {}, cool() {}, need: (a) => links.need(ctx, a), accepts: (a, what) => links.need(ctx, a).accepts(what) }, offered: () => [0] });
  const rec = ctx.screens.begin({ chat: CHAT, part: 0, from: 1000 });
  ctx.screens.add(rec.id, Buffer.from('a video'));
  rec.for = 0;
  ctx.screens.end(rec.id, { to: 5000, ms: 4000 });
  const c = new Chat(), e = HistoryEntry.create(CHAT, 'm', 6);
  c.add(new Item({ text: 'Look at this.', at: 1, from: 0, to: 900 }));
  if (text) c.add(Object.assign(new Item({ text, at: 2, from: 2000, to: 3000, held: rec.id }), { lines: [{ at: 1000, text }] }));
  Object.assign(e.json, { status: 'complete', chat: c.json(), text: 'x' });
  ctx.history.save(e);
  return { ctx, hub, service, rec, items: () => Chat.from(ctx.history.get(CHAT).json.chat).items, strip: () => hub.of(CHAT).screen };
}

const CHAT = '11111111-2222-3333-4444-555555555555';

test('afterStopItWaitsAndSendTakesItWithEverythingSaid', async (t) => {
  const { ctx, hub, service, rec, items, strip } = await waiting(t);
  assert.deepEqual([strip().there, strip().going, strip().to], [true, false, [0]]);
  assert.equal(service.of('said').length, 0);
  hub.sendScreen(CHAT);
  await waitFor(() => service.of('said').length);
  const [f] = service.of('said'), [v] = f.files;
  assert.equal(f.text, 'Look at this. And this is wrong.');
  assert.deepEqual([v.name, v.type, v.recording], [rec.name, 'video/webm', { ms: 4000, words: [{ at: 1000, text: 'And this is wrong.' }] }]);
  assert.equal(service.files.get(v.file).toString(), 'a video');
  await waitFor(() => !hub.working());
  assert.equal(strip(), null, 'it is on its way, or there');
  assert.ok(items().every((i) => i.request === f.id && i.handedTo === 0));
  hub.change(CHAT, (c) => c.items.forEach((i) => (i.sent = 'THERE')));
  hub.settleScreens();
  assert.ok(ctx.screens.get(rec.id), 'there, but not answered yet: kept');
  hub.change(CHAT, (c) => c.items.forEach((i) => (i.sent = 'ANSWERED')));
  hub.settleScreens();
  assert.equal(fs.existsSync(ctx.screens.file(rec.id)), false);
});

test('withNothingSaidTheVideoGoesAlone', async (t) => {
  const { hub, service } = await waiting(t, { text: '' });
  hub.change(CHAT, (c) => c.items.slice().forEach((i) => c.remove(i)));
  hub.sendScreen(CHAT);
  await waitFor(() => service.of('said').length);
  assert.deepEqual([service.of('said')[0].text, service.of('said')[0].files[0].recording.words], ['', []]);
});

test('notTakenItIsBackWithItsReasonAndGoesAgain', async (t) => {
  const { ctx, hub, service, rec, items, strip } = await waiting(t);
  service.fileStatus = 413;
  hub.sendScreen(CHAT);
  await waitFor(() => strip() && strip().failed && !hub.working());
  assert.match(items()[0].why, /HTTP 413/);
  assert.equal(service.of('said').length, 0);
  assert.ok(ctx.screens.get(rec.id));
  service.fileStatus = 0;
  hub.sendScreen(CHAT);
  await waitFor(() => service.of('said').length);
  assert.equal(service.of('said')[0].text, 'Look at this. And this is wrong.');
});

test('deletedTheVideoGoesAndTheWordsStayWithNobody', async (t) => {
  const { ctx, hub, service, rec, items, strip } = await waiting(t);
  hub.deleteScreen(CHAT);
  assert.equal(fs.existsSync(ctx.screens.file(rec.id)), false);
  assert.equal(strip(), null);
  assert.deepEqual(items().map((i) => [i.text, i.held, i.sent, i.request]), [['Look at this.', '', 'NO', ''], ['And this is wrong.', KEPT, 'NO', '']]);
  assert.equal(service.of('said').length, 0);
});

test('deletedAfterItDidNotGetThroughTheWordsAreAsNeverSent', async (t) => {
  const { hub, service, items, strip } = await waiting(t);
  service.fileStatus = 413;
  hub.sendScreen(CHAT);
  await waitFor(() => strip() && strip().failed && !hub.working());
  hub.deleteScreen(CHAT);
  assert.deepEqual(items().map((i) => [i.text, i.sent, i.request, i.handedTo]), [['Look at this.', 'NO', '', NOBODY], ['And this is wrong.', 'NO', '', NOBODY]]);
});

test('withNobodyWhoTakesOneItStaysAndSaysSo', async (t) => {
  const { ctx, hub, service, rec, strip } = await waiting(t, { accepts: ['files'] }), told = [];
  hub.tell = (_id, text) => told.push(text);
  assert.deepEqual(strip().to, []);
  hub.sendScreen(CHAT);
  assert.match(told[0], /No connected assistant takes screen recordings/);
  assert.equal(service.of('said').length, 0);
  assert.ok(ctx.screens.get(rec.id));
});

test('aDeletedChatTakesItsRecordingWithIt', async (t) => {
  const { ctx, hub, rec } = await waiting(t);
  ctx.history.remove ? ctx.history.remove(CHAT) : fs.rmSync(ctx.history.file(CHAT));
  hub.settleScreens();
  assert.equal(ctx.screens.get(rec.id), null);
});

test('oneThatIsThereWithoutAnAnswerGoesAfterAWeek', async (t) => {
  const { ctx, hub, rec } = await waiting(t);
  const marked = (at) => hub.change(CHAT, (c) => {
    for (const i of c.items.filter((x) => x.screen)) c.remove(i);
    Object.assign(c.add(new Item({ text: 'x', at })), { screen: rec.id, request: 'q', sent: 'THERE' });
  });
  marked(Date.now() - WEEK + 60_000);
  hub.settleScreens();
  assert.ok(ctx.screens.get(rec.id));
  marked(Date.now() - WEEK - 1);
  hub.settleScreens();
  assert.equal(ctx.screens.get(rec.id), null);
});

test('killedWhileTheScreenWasRecordedItWaitsAndItsSoundIsWrittenDownApart', async (t) => {
  const ctx = app(t, { transcribe: async () => ({ text: 'Written down.', cost: 0.001 }) }), hub = hubOn(ctx), id = 'r1';
  const e = HistoryEntry.create(id, 'microsoft/mai-transcribe-2.5', 0), c = new Chat();
  c.add(new Item({ text: 'This was heard.', at: Date.now(), from: 0, to: 1000, open: true }));
  Object.assign(e.json, { status: 'recording', chat: c.json(), parts: 1, text: 'This was heard.' });
  ctx.history.save(e);
  const sound = Buffer.alloc(8000 * 32);
  for (let i = 0; i + 1 < sound.length; i += 2) sound.writeInt16LE((i / 2) % 40 < 20 ? 3000 : -3000, i);
  fs.writeFileSync(hub.file(id, 0), sound);
  const rec = ctx.screens.begin({ chat: id, part: 0, from: 4000 });
  ctx.screens.add(rec.id, Buffer.from('a video'));
  fs.utimesSync(ctx.screens.file(rec.id), new Date(rec.at + 4000), new Date(rec.at + 4000));
  hub.recover();
  assert.ok(ctx.told.some((p) => p.id === id && /screen recording ended by itself/.test(p.title)));
  const items = () => Chat.from(ctx.history.get(id).json.chat).items;
  await waitFor(() => !hub.working() && items().every((i) => i.who === 'ME'));
  assert.deepEqual(items().map((i) => i.held), ['', '', rec.id]);
  assert.ok(items().every((i) => !i.request), 'nothing goes by itself');
  assert.deepEqual([ctx.screens.get(rec.id).ms, ctx.screens.get(rec.id).going], [4000, false]);
});

// ---------------------------------------------------------------- on its way

test('aBrokenLineIsTriedAgainAndSaid', async (t) => {
  const service = await linkServer(), ctx = app(t), said = [], again = links.TIMES.RECORDING_AGAIN_MS;
  t.after(() => { links.TIMES.RECORDING_AGAIN_MS = again; return service.close(); });
  links.TIMES.RECORDING_AGAIN_MS = [20];
  service.accepts = ['files', 'recording'];
  await links.connect(ctx, 0, service.link());
  const file = path.join(ctx.files.data, 'v.webm'), f = { name: 'v.webm', type: 'video/webm', file, recording: { ms: 1, words: [] } };
  fs.writeFileSync(file, Buffer.alloc(300_000));
  service.fileStatus = 503;
  const way = (why) => (said.push(why), /tried again/.test(why) && (service.fileStatus = 0));
  const there = await links.need(ctx, 0).recording('m', f, way);
  assert.equal(service.files.get(there.file).length, 300_000);
  assert.ok(said.some((x) => /didn't get through \(HTTP 503\)/.test(x)));
  assert.ok(said.some((x) => /^\d+ % of the screen recording is there$/.test(x)), said.join());
  links.TIMES.RECORDING_MS = 30;
  service.fileStatus = 503;
  await assert.rejects(links.need(ctx, 0).recording('n', f), /503/);
  links.TIMES.RECORDING_MS = 15 * 60_000;
});

test('what belongs to it is not in what the built-in assistant is told', () => {
  const { messages } = require('../src/core/built-in');
  const { Chat, Item } = require('../src/core/chat');
  const c = new Chat();
  for (const text of ['Before.', 'Kept back.', 'Now this.']) {
    const i = Object.assign(new Item(), { who: 'ME', text });
    if (text.startsWith('Kept')) i.held = 'v';
    if (text.startsWith('Now')) i.request = 'r-1';
    c.items.push(i);
  }
  const told = JSON.stringify(messages(c, 'r-1', () => '', []));
  assert.ok(told.includes('Before.') && told.includes('Now this.') && !told.includes('Kept back.'), told);
});

/** A message (its request) that still waits for a stretch of sound, as Stop leaves it. */
function stillWaits(ctx, hub, request, from, over = {}) {
  fs.mkdirSync(path.dirname(hub.file(CHAT, 0)), { recursive: true });
  fs.writeFileSync(hub.file(CHAT, 0), Buffer.alloc(32));
  hub.fillingNow.add(`${CHAT}/0/${from}`);
  hub.change(CHAT, (c) => {
    c.add(new Item({ text: 'After it.', at: 3, from: from - 500, to: from, request, handedTo: 0, sent: 'SENDING', ...over }));
    c.add(new Item({ who: 'GAP', at: 4, from, to: from + 500, request, handedTo: 0, sent: 'SENDING', ...over }));
  }, (x) => request && (x.json.chatAsk = { to: 0, request, at: Date.now() })); // As 2.6.0 wrote it.
}

/** The stretch from there is written down. */
function writtenDown(hub, from, text) {
  hub.fillingNow.delete(`${CHAT}/0/${from}`);
  hub.change(CHAT, (c) => Object.assign(c.items.find((i) => i.who === 'GAP' && i.from === from), { who: 'ME', text }));
  hub.ask(CHAT);
}

test('aRecordingWaitsForItsOwnWordsBesideAMessageThatWaitsForItsOwn', async (t) => {
  const { ctx, hub, service, rec } = await waiting(t);
  stillWaits(ctx, hub, `${CHAT}-1`, 6000);
  hub.fillingNow.add(`${CHAT}/0/4000`);
  hub.change(CHAT, (c) => c.add(new Item({ who: 'GAP', at: 2, from: 4000, to: 4500, held: rec.id })));
  hub.sendScreen(CHAT);
  await new Promise((r) => setTimeout(r, 200));
  assert.equal(service.of('said').length, 0, 'not without its words');
  writtenDown(hub, 4000, 'And the total.');
  await waitFor(() => service.of('said').length === 1);
  assert.match(service.of('said')[0].text, /^Look at this\. And this is wrong\. And the total\.$/);
  writtenDown(hub, 6000, 'The end.');
  await waitFor(() => service.of('said').length === 2);
  assert.deepEqual([service.of('said')[1].text, service.of('said')[1].id], ['After it. The end.', `${CHAT}-1`]);
  assert.equal(ctx.history.get(CHAT).json.chatAsks, undefined);
});

test('aMessageThatWaitedGoesWithTheWordsOfADeletedRecordingToTheOneYouClick', async (t) => {
  const { ctx, hub, service, items } = await waiting(t);
  stillWaits(ctx, hub, `${CHAT}-1`, 6000);
  hub.deleteScreen(CHAT);
  hub.give(CHAT, 0);
  writtenDown(hub, 6000, 'The end.');
  await waitFor(() => service.of('said').length);
  assert.equal(service.of('said')[0].text, 'Look at this. And this is wrong. After it. The end.');
  assert.equal(new Set(items().map((i) => i.request)).size, 1);
});

test('aRecordingThatWasOnItsWayWhenTheAppClosedIsYoursAgainAlsoWhenAnotherMessageWaits', async (t) => {
  const { ctx, hub, service, rec, items, strip } = await waiting(t);
  stillWaits(ctx, hub, `${CHAT}-1`, 6000);
  hub.change(CHAT, (c) => {
    c.items.filter((i) => !i.request).forEach((i) => Object.assign(i, { request: `${CHAT}-2`, handedTo: 0, sent: 'SENDING' }));
    c.add(new Item({ text: title(rec), sound: true, screen: rec.id, at: 5, request: `${CHAT}-2`, handedTo: 0, sent: 'SENDING' }));
  });
  hub.settleMessages();
  await waitFor(() => strip() && strip().failed);
  assert.ok(items().filter((i) => i.request === `${CHAT}-1`).every((i) => i.sent === 'SENDING'), 'that one still waits');
  writtenDown(hub, 6000, 'The end.');
  await waitFor(() => service.of('said').length);
  assert.equal(service.of('said')[0].text, 'After it. The end.');
});

test('theWordsOfAMessageThatWaitedAreNotLeftBehindBetweenTwoTriesToWriteThemDown', async (t) => {
  const { ctx, hub, service } = await waiting(t);
  hub.fill = () => {}; // The first try failed, the next one comes later.
  stillWaits(ctx, hub, `${CHAT}-1`, 6000);
  hub.fillingNow.clear();
  hub.deleteScreen(CHAT);
  hub.give(CHAT, 0);
  await new Promise((r) => setTimeout(r, 200));
  assert.equal(service.of('said').length, 0);
  writtenDown(hub, 6000, 'The end.');
  await waitFor(() => service.of('said').length);
  assert.equal(service.of('said')[0].text, 'Look at this. And this is wrong. After it. The end.');
});

test('twoMessagesThatWaitedGoAsOneWithThePicturesOfBoth', async (t) => {
  const { ctx, hub, service, items } = await waiting(t, { text: '' });
  hub.deleteScreen(CHAT);
  stillWaits(ctx, hub, `${CHAT}-1`, 6000);
  hub.change(CHAT, () => {}, (x) => (x.json.chatAsks = [1, 2].map((n) => ({ to: 0, request: `${CHAT}-${n}`, at: Date.now() }))) && delete x.json.chatAsk);
  hub.change(CHAT, (c) => c.add(new Item({ text: 'And more.', at: 9, from: 7000, to: 8000, request: `${CHAT}-2`, handedTo: 0, sent: 'SENDING' })));
  for (const n of [1, 2]) await new Promise((r) => setTimeout(r, 5)), hub.attachments.add('image', 'Shot ' + n, Buffer.from('JPG' + n), '.jpg', 'image/jpeg', `${CHAT}-${n}`);
  hub.give(CHAT, 0);
  writtenDown(hub, 6000, 'The end.');
  await waitFor(() => service.of('said').length);
  const [f] = service.of('said');
  assert.match(f.text, /After it\. The end\. And more\.$/);
  assert.equal(f.files.length, 2);
  assert.equal(new Set(items().map((i) => i.request)).size, 1);
});

test('wordsThatCantBeWrittenDownHoldARecordingOnlySoLongAndThatIsSaid', async (t) => {
  const { hub, service, rec, strip } = await waiting(t), timed = [], real = Date.now;
  hub.fill = () => {}; // Its next try is hours away.
  fs.mkdirSync(path.dirname(hub.file(CHAT, 0)), { recursive: true });
  fs.writeFileSync(hub.file(CHAT, 0), Buffer.alloc(32));
  hub.change(CHAT, (c) => c.add(new Item({ who: 'GAP', at: 2, from: 4000, to: 4500, held: rec.id })));
  hub.later = (ms, fn) => timed.push([ms, fn]);
  hub.sendScreen(CHAT);
  hub.ask(CHAT);
  hub.ask(CHAT);
  const mine = timed.filter(([ms]) => ms > 60_000);
  assert.equal(mine.length, 1);
  t.after(() => (Date.now = real));
  Date.now = () => real() + mine[0][0];
  mine[0][1]();
  assert.ok(strip() && strip().failed, 'yours to send or delete again');
  assert.equal(service.of('said').length, 0);
});

test('aClickWithNothingToGiveLeavesNothingBehind', async (t) => {
  const { ctx, hub, rec } = await waiting(t);
  hub.fill = () => {};
  fs.mkdirSync(path.dirname(hub.file(CHAT, 0)), { recursive: true });
  fs.writeFileSync(hub.file(CHAT, 0), Buffer.alloc(32));
  hub.fillingNow.add(`${CHAT}/0/4000`);
  hub.change(CHAT, (c) => c.add(new Item({ who: 'GAP', at: 2, from: 4000, to: 4500, held: rec.id })));
  hub.sendScreen(CHAT);
  hub.give(CHAT, 0);
  assert.equal(ctx.history.get(CHAT).json.chatAsks.length, 1);
});
