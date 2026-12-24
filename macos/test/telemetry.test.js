'use strict';
// Port of TelemetryTest.java, and the Mac's collecting and delivery with fakes: no network, a connection gone
// in the middle, a service that doesn't take it, a kill, a full file, a clock set back.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const T = require('../src/core/telemetry');
const netLog = require('../src/core/net-log');
const { MemoryPrefs } = require('../src/core/store');
const { Outbox } = require('../src/core/outbox');
const CallWait = require('../src/core/call-wait');
const { NotConnected, Refused } = require('../src/core/link');

const NOW = 1_797_900_000_000;

/** The service's side: keeps events by ID; mode: how it answers. */
function desk() {
  const d = { mode: 'ok', events: new Map(), envelopes: [], calls: 0 };
  d.send = async ({ t, ...e }) => {
    d.calls++;
    assert.equal(t, 'data');
    if (d.mode === 'no network') throw new NotConnected("service.example can't be reached: no network");
    if (d.mode === 'refused') throw new Refused('not here', false);
    if (d.mode === 'broken') throw new Refused('database is locked', true);
    assert.ok(e.events.length <= 200 && JSON.stringify(e).length <= 61_000);
    d.envelopes.push(e);
    for (const x of e.events) if (!d.events.has(x.id)) d.events.set(x.id, x);
    if (d.mode === 'gone after') throw new NotConnected('gone'); // It has them; its yes got lost.
  };
  return d;
}

function make(t, over = {}) {
  const dir = over.dir || fs.mkdtempSync(path.join(os.tmpdir(), 'dd-telemetry-'));
  if (!over.dir) t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const now = over.now || { ms: NOW };
  const timers = { due: [], setTimeout(fn, ms) { const x = { fn, ms }; this.due.push(x); return x; }, clearTimeout(x) { this.due = this.due.filter((y) => y !== x); } };
  const d = over.desk || desk();
  const logged = [];
  const m = new T.Telemetry({
    file: path.join(dir, 'telemetry.jsonl'),
    state: over.state || new MemoryPrefs(),
    prefs: over.prefs || new MemoryPrefs(),
    link: { configured: () => over.connected !== false, accepts: () => d.mode !== 'not taken', who: () => 'Henry', send: (frame) => d.send(frame) },
    network: () => over.network || 'wifi (en0), v4',
    counts: async () => ({ waiting: 0, queued: 0 }),
    os: '27.1',
    app: '0.7.0',
    clock: () => now.ms,
    timers,
    log: (x) => logged.push(x),
  });
  m.state.set('alive', now.ms); // The daily one has its own test.
  return { m, d, now, timers, dir, logged, events: () => m.lines().map((l) => JSON.parse(l)) };
}

const SECRET = 'My doctor said Tuesday';

test('codesNeverCarryText', () => {
  assert.equal(T.code('HTTP 503'), 'HTTP 503');
  assert.equal(T.code('app error (TypeError)'), 'app error TypeError');
  assert.equal(T.code('Größe überschritten'), 'other');
  assert.equal(T.code('x'.repeat(81)), 'other');
  assert.equal(T.code('a "quoted" word'), 'other');
  assert.equal(T.code(null), '');
});

test('errorsAreStatusOrKindOrPlaceNeverTheirMessage', () => {
  assert.equal(T.error(Object.assign(new Error(SECRET), { status: 429 })), 'HTTP 429');
  assert.equal(T.error(Object.assign(new Error('all busy'), { cause: Object.assign(new Error(SECRET), { status: 503 }) })), 'HTTP 503');
  assert.match(T.error(Object.assign(new Error(SECRET), { code: 'ENOSPC' })), /^ENOSPC/);
  for (const e of [new Error(SECRET), new TypeError(SECRET), Object.assign(new Error(SECRET), { cause: new Error(SECRET) })]) assert.ok(!T.error(e).includes('doctor'), T.error(e));
  const loop = new Error('a');
  loop.cause = loop;
  assert.ok(T.error(loop));
  assert.equal(T.error(null), '');
  const at = new Error('x');
  at.stack = 'Error: x\n    at node:internal/x:1:1\n    at f (/Applications/D.app/Contents/Resources/app/src/core/dictation.js:1842:7)';
  assert.equal(T.at(at), ' at dictation:1842');
});

test('requestsHaveOneNameEach', () => {
  assert.equal(T.what('OpenRouter transcribe microsoft/mai-transcribe-2'), 'transcribe');
  assert.equal(T.model('OpenRouter transcribe microsoft/mai-transcribe-2'), 'microsoft/mai-transcribe-2');
  assert.equal(T.model('link connect'), '');
  assert.equal(T.what('link data'), null);
  assert.equal(T.what('link connect'), 'link connect');
  assert.equal(T.what('link said'), 'link send');
  assert.equal(T.what('link file'), 'link file');
  assert.equal(T.net('wifi (en0), v4+v6'), 'wifi');
  assert.equal(T.net('offline'), 'none');
  assert.equal(T.net('wifi (en0) → ethernet (en5)'), 'ethernet');
  assert.equal(T.net(''), 'other');
});

test('theFileKeepsTheNewestThousandOfTwoWeeks', () => {
  const line = (at, id) => JSON.stringify({ at, id });
  const old = NOW - T.KEEP_MS - 1;
  assert.deepEqual(T.bounded([line(old, 'a'), line(NOW, 'b'), '{"at":17979', line(NOW + 86400_000, 'tomorrow')], NOW).map((l) => JSON.parse(l).id), ['b', 'tomorrow']);
  const many = Array.from({ length: 1200 }, (_, i) => line(NOW, i));
  const kept = T.bounded(many, NOW);
  assert.equal(kept.length, 1000);
  assert.equal(JSON.parse(kept[0]).id, 200);
});

test('everyRequestOfTheNetworkLogComesAsNumbers', (t) => {
  const { m, events } = make(t);
  const r = { what: 'OpenRouter transcribe a/b', result: 'ok 200', status: 200, failed: false, started: NOW - 900, ms: 900, retry: 0, up: 5000, down: 40, network: 'wifi (en0)', noteId: '12345678-aaaa', request: '' };
  m.request(r);
  m.request({ ...r, what: 'link connect' }); // Fine: noise.
  m.request({ ...r, what: 'link data', status: 500, failed: true });
  m.request({ ...r, result: 'cancelled', failed: true, status: 0 });
  m.request({ ...r, result: 'connect timeout', failed: true, status: 0, down: -1, retry: 2 });
  const [ok, bad, ...rest] = events();
  assert.equal(rest.length, 0);
  const { id, ...fields } = ok;
  assert.deepEqual(fields, { kind: 'request', what: 'transcribe', model: 'a/b', result: 'ok', ms: 900, status: 200, up: 5000, down: 40, flow: '12345678', at: NOW - 900, net: 'wifi' });
  assert.match(id, /^[0-9a-f]{8}-[0-9a-z]+-[0-9a-z]+$/);
  assert.equal(bad.result, 'connect timeout');
  assert.equal(bad.retry, 2);
  assert.ok(!('down' in bad) && !('status' in bad));
});

test('noEventHoldsWhatWasSaid', (t) => {
  const { m } = make(t);
  const why = new Error(SECRET);
  m.dictation({ noteId: 'n', model: SECRET + '!', format: 'flac', audioMs: 1, began: NOW, parts: 1, tries: 1, result: 'failed', why });
  m.message({ request: 'abc', ms: 5, why });
  m.problem('chief:abc', 'message', '„' + SECRET + '“');
  m.crash(why);
  m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
  assert.ok(!/doctor|Tuesday/.test(m.read()), m.read());
});

test('withoutANetworkTheEventsWaitAndAreTriedLessOften', async (t) => {
  const x = make(t);
  x.d.mode = 'no network';
  x.m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
  const waits = [];
  for (let i = 0; i < 7; i++) waits.push((await x.m.deliver()) / 60_000);
  assert.deepEqual(waits, [15, 30, 60, 120, 240, 360, 360]);
  assert.equal(x.events().length, 1);
  assert.match(x.m.line(), /^Nothing sent yet\. 1 waiting\. The last try failed: /);
  x.d.mode = 'ok';
  assert.equal(await x.m.deliver(), T.IDLE_MS);
  assert.equal(x.d.events.size, 1);
  assert.equal(x.m.line(), 'Last sent just now. 0 waiting.');
});

test('cutMidSendTheSameIdsGoAgain', async (t) => {
  const x = make(t);
  x.m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
  x.d.mode = 'gone after';
  await x.m.deliver();
  assert.equal(x.d.events.size, 1);
  assert.equal(x.events().length, 1);
  x.d.mode = 'ok';
  await x.m.deliver();
  assert.equal(x.d.envelopes.length, 2);
  assert.deepEqual(x.d.envelopes[0].events, x.d.envelopes[1].events);
  assert.equal(x.d.events.size, 1);
  assert.equal(x.events().length, 0);
});

test('aServiceThatDoesntTakeItIsAskedOnceADay', async (t) => {
  for (const mode of ['not taken', 'refused']) {
    const x = make(t);
    x.d.mode = mode;
    x.m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
    assert.equal(await x.m.deliver(), T.UNSUPPORTED_MS);
    x.now.ms += 3600_000;
    assert.equal(await x.m.deliver(), T.UNSUPPORTED_MS - 3600_000);
    assert.equal(x.d.calls, mode === 'refused' ? 1 : 0);
    assert.match(x.m.line(), /Henry doesn't take it; asked again once a day/);
    assert.equal(x.m.delivers(), false);
    // Another link is asked at once.
    x.m.linkChanged();
    x.d.mode = 'ok';
    await x.m.deliver();
    assert.equal(x.d.events.size, 1);
    assert.equal(x.m.delivers(), true);
    // A passing trouble is tried again soon, not in a day.
    x.m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
    x.d.mode = 'broken';
    assert.equal(await x.m.deliver(), T.RETRY_MS);
  }
});

test('whatCameDuringADeliveryStays', async (t) => {
  const x = make(t);
  const call = () => x.m.call({ ms: 1, turns: 1, ended: 'by hand', reconnects: 0, liveModel: '' });
  call();
  const { send } = x.d;
  x.d.send = async (frame) => {
    if (x.d.calls === 0) call();
    return send(frame);
  };
  await x.m.deliver();
  assert.deepEqual(x.d.envelopes.map((e) => e.events.length), [1, 1]);
  assert.equal(x.d.events.size, 2);
});

test('killedWhileWritingLosesOnlyThatLine', async (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 1 });
  fs.appendFileSync(x.m.file, '\n{"kind":"mess'); // The app was killed here.
  const later = make(t, { dir: x.dir, state: x.m.state, desk: x.d });
  later.m.message({ request: 'b', ms: 1 });
  await later.m.deliver();
  assert.deepEqual([...x.d.events.values()].map((e) => e.request), ['a', 'b']);
  assert.equal(new Set([...x.d.events.keys()].map((id) => id.slice(0, 8))).size, 1); // Still the same installation.
});

test('aFullFileDropsTheOldestAndSaysHowMany', async (t) => {
  const x = make(t);
  for (let i = 0; i < 1100; i++) x.m.message({ request: 'r' + i, ms: 1 });
  let wait = await x.m.deliver();
  while (wait === T.BUSY_MS) wait = await x.m.deliver();
  assert.equal(x.d.events.size, 1000);
  assert.equal([...x.d.events.values()][0].request, 'r100');
  assert.equal(x.d.envelopes[0].dropped, 100);
  assert.equal(x.d.envelopes.at(-1).dropped, 0);
});

test('aClockSetBackStopsNothing', async (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 1 });
  await x.m.deliver();
  x.d.mode = 'not taken';
  x.m.message({ request: 'b', ms: 1 });
  await x.m.deliver();
  x.now.ms -= 30 * 86400_000;
  x.d.mode = 'ok';
  x.m.message({ request: 'c', ms: 1 });
  assert.ok((await x.m.deliver()) >= 0);
  assert.deepEqual([...x.d.events.values()].filter((e) => e.kind === 'message').map((e) => e.request), ['a', 'b', 'c']);
    x.m.dictation({ noteId: 'n', model: 'a/b', format: 'flac', audioMs: 1, began: NOW, parts: 1, tries: 1, result: 'ok' });
  assert.equal(x.events()[0].ms, 0);
});

test('problemsStayOneUntilTheyAreOver', (t) => {
  const x = make(t);
  x.m.problem('chief:a', 'message', 'HTTP 502');
  x.now.ms += 1000;
  const later = make(t, { dir: x.dir, state: x.m.state, now: x.now }); // Restarted between.
  later.m.problem('chief:a', 'message', 'HTTP 502');
  later.m.settled('chief:a', 'message');
  later.m.settled('chief:a', 'message'); // Once is enough.
  later.m.settled('chief:never', 'message');
  const e = later.events();
  assert.deepEqual(e.map((p) => [p.count, p.first, !!p.resolved]), [[1, NOW, false], [2, NOW, false], [undefined, NOW, true]]);
});

test('aCrashIsAOneOffAndNeverStaysOpen', (t) => {
  const { m, events } = make(t);
  m.crash(new RangeError(SECRET));
  const [e] = events();
  assert.equal(e.what, 'crash');
  assert.match(e.error, /^RangeError/);
  assert.equal(e.count, 1);
  assert.deepEqual(m.state.get('open', {}), {});
  m.crash(undefined); // Anything can be thrown.
  assert.equal(events().length, 2);
});

test('switchedOffNothingIsKeptOrSent', async (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 1 });
  x.m.turn(false);
  x.m.message({ request: 'b', ms: 1 });
  x.m.problem('k', 'message', 'x');
  assert.equal(x.m.read(), '');
  assert.equal(await x.m.deliver(), -1);
  assert.equal(x.d.calls, 0);
  assert.equal(x.timers.due.length, 0);
  assert.equal(x.m.line(), 'Off. Nothing technical is sent by itself.');
  x.m.turn(true);
  assert.equal(x.timers.due.length, 1);
});

test('nothingGoesWhileTheAppIsBusy', async (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 1 });
  x.m.busy = () => true;
  assert.equal(await x.m.deliver(), T.BUSY_MS);
  assert.equal(x.d.calls, 0);
});

test('duringACallItGoesOnceQuietAProblemAfterItsLongest', async (t) => {
  const x = make(t);
  const asked = [];
  let wait = 1234;
  x.m.callWait = (since, longest) => (asked.push([since, longest]), wait);
  x.m.message({ request: 'a', ms: 1 });
  assert.equal(await x.m.deliver(), 1234);
  assert.deepEqual(asked.at(-1), [0, Infinity], 'nothing wrong: only a quiet call will do');
  x.m.problem('k', 'call', 'HTTP 502');
  await x.m.deliver();
  assert.deepEqual(asked.at(-1), [NOW, CallWait.PROBLEM_MS]);
  assert.equal(x.d.calls, 0);
  wait = 0;
  await x.m.deliver();
  assert.ok(x.d.events.size >= 2);
});

test('notConnectedNothingIsAsked', async (t) => {
  const x = make(t, { connected: false });
  x.m.message({ request: 'a', ms: 1 });
  await x.m.deliver();
  assert.equal(x.d.calls, 0);
  assert.match(x.m.line(), /1 waiting\. No assistant is connected\./);
});

test('aProblemGoesSoonerAndTheDailyAliveComesOnce', async (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 1 });
  x.m.message({ request: 'b', ms: 1 });
  assert.deepEqual(x.timers.due.map((d) => d.ms), [T.SOON_MS]);
  x.m.problem('k', 'message', 'HTTP 500');
  assert.deepEqual(x.timers.due.map((d) => d.ms), [T.PROBLEM_MS]);
  x.m.state.remove('alive');
  await x.m.deliver();
  await x.m.deliver();
  assert.equal([...x.d.events.values()].filter((e) => e.kind === 'alive').length, 1);
});

test('theAnswersTimeRunsFromTheServicesYesOnce', (t) => {
  const x = make(t);
  x.m.message({ request: 'a', ms: 700 });
  x.now.ms += 60_000;
  x.m.answered('a', NOW + 20_000); // Read late: when it was published counts.
  x.m.answered('a', NOW + 20_000);
  x.m.answered('unknown');
  assert.deepEqual(x.events().filter((e) => e.kind === 'answer').map((e) => [e.request, e.ms]), [['a', 20_000]]);
});

test('aDiskThatCantBeWrittenStopsNothing', (t) => {
  const x = make(t);
  x.m.file = path.join(x.dir, 'no', 'such', 'folder.jsonl');
  x.m.message({ request: 'a', ms: 1 });
  x.m.problem('k', 'message', 'x');
  assert.ok(x.logged.some((l) => /couldn't be kept \(ENOENT/.test(l)), x.logged.join());
});

/** An outbox beside an installed telemetry, wired as main.js does; told: the reports that went. */
function withOutbox(t) {
  const x = make(t);
  T.install(x.m);
  t.after(() => T.install(null));
  x.told = [];
  x.box = new Outbox({ prefs: new MemoryPrefs(), notes: async () => [], clock: () => x.now.ms, timers: { setTimeout: (fn, ms) => ({ ms }), clearTimeout() {} }, who: () => 'Henry', takesReports: () => true, tell: async (text) => x.told.push(text), log() {} });
  x.m.desk = { has: () => x.box.deskHas(), lost: () => x.box.deskLost(), stuck: () => x.box.deskStuck() };
  x.fail = (key, kind = 'chief') => x.box.failure(key, kind, 'Note ' + key, 'HTTP 502', Object.assign(new Error(SECRET), { status: 502 }));
  return x;
}

test('theReportWaitsForDeskAndIsDroppedOnceItHasEverything', async (t) => {
  const x = withOutbox(t);
  x.fail('chief:a');
  await x.box.flush(false);
  assert.equal(x.told.length, 1); // No data ever arrived: the report goes.
  await x.m.deliver();
  x.fail('chief:b');
  await x.box.flush(true);
  assert.equal(x.told.length, 1);
  assert.equal(x.box.failures().length, 1); // Kept until the other side has it.
  assert.equal(x.box.timer.ms, 3600_000);
  await x.m.deliver();
  assert.equal(x.box.failures().length, 0);
  assert.ok([...x.d.events.values()].some((e) => e.key === 'chief:b' && e.what === 'message'));
});

test('afterThreeFailedDeliveriesTheAssistantGetsTheReport', async (t) => {
  const x = withOutbox(t);
  x.m.message({ request: 'x', ms: 1 });
  await x.m.deliver();
  x.d.mode = 'broken';
  x.fail('chief:b');
  for (let i = 0; i < 2; i++) await x.m.deliver();
  await x.box.flush(true);
  assert.equal(x.told.length, 0);
  await x.m.deliver();
  assert.equal(x.box.timer.ms, 15_000); // Brought forward, not in an hour.
  await x.box.flush(false);
  assert.equal(x.told.length, 1);
  assert.match(x.told[0], /Note chief:b/);
});

test('aDeskThatCantTakeItAnyMoreLeavesTheReportToTheAssistant', async (t) => {
  for (const how of ['not taken', 'link forgotten', 'switched off']) {
    const x = withOutbox(t);
    x.m.message({ request: 'x', ms: 1 });
    await x.m.deliver();
    x.fail('chief:b');
    if (how === 'not taken') x.d.mode = how;
    if (how === 'link forgotten') x.m.link.configured = () => false;
    if (how === 'switched off') x.m.turn(false);
    await x.m.deliver();
    await x.box.flush(true);
    assert.equal(x.told.length, 1, how);
  }
});

test('sendReportGoesAtOnceAlsoWhileDeskTakesData', async (t) => {
  const x = withOutbox(t);
  x.m.message({ request: 'x', ms: 1 });
  await x.m.deliver();
  x.box.askReport('Recording', 'why');
  await x.box.flush(true);
  assert.equal(x.told.length, 1);
});

test('aFailureThatCouldntBeWrittenDownForDeskGoesToTheAssistant', async (t) => {
  const x = withOutbox(t);
  x.m.message({ request: 'x', ms: 1 });
  await x.m.deliver();
  const file = x.m.file;
  x.m.file = path.join(x.dir, 'no', 'folder.jsonl');
  x.fail('chief:b');
  x.m.file = file;
  await x.box.flush(true);
  assert.equal(x.told.length, 1);
});

test('aReportSetFarAheadByAClockSetBackStillGoes', async (t) => {
  const x = withOutbox(t);
  x.fail('chief:a');
  x.box.prefs.set('outboxReportNext', x.now.ms + 5 * 86400_000);
  await x.box.scheduleNext();
  assert.equal(x.box.timer.ms, 900_000);
  x.now.ms += 900_000;
  x.box.prefs.set('outboxReportNext', x.now.ms - 1);
  await x.box.flush(false);
  assert.equal(x.told.length, 1);
});

test('aLaterCallMessageSettlesTheFailedOnesBeforeIt', async (t) => {
  const x = withOutbox(t);
  x.fail('call:a', 'call');
  x.m.problem('call:old', 'call', 'HTTP 502'); // Its entry went to the other side already.
  x.fail('chief:n');
  x.box.callsArrive();
  const over = x.events().filter((e) => e.resolved).map((e) => e.key);
  assert.deepEqual(over, ['call:a', 'call:old']);
  assert.deepEqual(x.box.failures().map((f) => [f.key, !!f.resolved]), [['call:a', true], ['chief:n', false]]);
});

test('whatIsLetGoIsNoProblemAndInNoReport', (t) => {
  const x = withOutbox(t);
  x.fail('chief:a');
  x.box.letGo('chief:a', 'message');
  assert.equal(x.box.failures().length, 0);
  assert.deepEqual(x.events().filter((e) => e.resolved).map((e) => [e.key, e.letGo]), [['chief:a', true]]);
  // One that went through doesn't say so.
  x.fail('chief:b');
  x.box.resolved('chief:b');
  const b = x.events().find((e) => e.key === 'chief:b' && e.resolved);
  assert.ok(b && !('letGo' in b));
});

test('connectedAgainTheNextDeliveryGoesSoon', async (t) => {
  const x = make(t);
  let on = false;
  x.m.link.configured = () => on;
  x.m.message({ request: 'a', ms: 1 });
  x.m.schedule(await x.m.deliver());
  assert.equal(x.timers.due.at(-1).ms, T.UNSUPPORTED_MS);
  on = true; // Also without the app noticing: the next event brings it forward.
  x.m.message({ request: 'b', ms: 1 });
  assert.equal(x.timers.due.at(-1).ms, T.SOON_MS);
  x.m.linkChanged();
  assert.equal(x.timers.due.at(-1).ms, 5_000);
  await x.m.deliver();
  assert.equal([...x.d.events.values()].filter((e) => e.kind === 'message').length, 2);
});

test('deletedWhileADeliveryIsOnItsWayNothingIsLeft', async (t) => {
  for (const mode of ['ok', 'broken', 'refused', 'no network']) {
    const x = make(t);
    x.m.message({ request: 'a', ms: 1 });
    x.d.mode = mode;
    const { send } = x.d;
    x.d.send = async (frame) => {
      x.m.clear(true);
      return send(frame);
    };
    await x.m.deliver();
    assert.deepEqual(x.m.state.all(), {}, mode);
    assert.equal(x.m.read(), '');
  }
});

test('withoutAnInstalledOneTheHooksDoNothing', () => {
  T.install(null);
  T.message({ request: 'a', ms: 1 });
  T.problem('a', 'message', 'x');
  T.crash(new Error('x'));
  assert.equal(T.delivers(), false);
});

test('aRequestThroughTheNetworkLogIsSeen', async (t) => {
  const x = make(t);
  T.install(x.m);
  t.after(() => T.install(null));
  const secret = 'https://user.example/api/v1/' + SECRET.replace(/ /g, '%20');
  await netLog.request('link said', 'SEND', secret, async (net) => net.request('abc123').sent(1234).status(200).received(310).note(SECRET));
  await assert.rejects(netLog.request('OpenRouter transcribe a/b', 'POST', secret, async (net) => {
    net.status(503);
    throw new Error(SECRET);
  }));
  const [ok, bad] = x.events();
  assert.deepEqual([ok.what, ok.result, ok.request, ok.up, ok.down], ['link send', 'ok', 'abc123', 1234, 310]);
  assert.deepEqual([bad.what, bad.model, bad.status], ['transcribe', 'a/b', 503]);
  assert.ok(!/doctor|user\.example/.test(x.m.read()), x.m.read());
});
