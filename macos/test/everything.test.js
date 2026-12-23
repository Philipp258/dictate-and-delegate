'use strict';
// Send everything: what goes along, waiting without a network, never twice, Cancel at any moment.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const zlib = require('zlib');
const { Everything, steps, TECHNICAL, CALLS } = require('../src/core/everything');
const flac = require('../src/core/flac');
const { MemoryPrefs } = require('../src/core/store');
const { Refused } = require('../src/core/link');

const NOW = 1_797_900_000_000;

async function until(ok) {
  while (!ok()) await new Promise((r) => setTimeout(r, 1));
}

function make(t, over = {}) {
  const dir = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'dd-everything-')), 'waits');
  t.after(() => fs.rmSync(path.dirname(dir), { recursive: true, force: true }));
  const x = { now: NOW, sent: [], fail: null, due: [], n: 0, dir, accepts: ['files', 'report'], up: new Map() };
  x.state = new MemoryPrefs();
  x.options = {
    dir,
    state: x.state,
    link: {
      configured: () => true,
      accepts: (what) => x.accepts.includes(what),
      who: () => 'Henry',
      upload: async (id, { name, data }) => {
        if (x.refuse) throw new Refused(x.refuse);
        x.up.set(id, data);
        return { file: id, name };
      },
      send: async ({ t, id, text, files }) => {
        assert.equal(t, 'report');
        x.sent.push({ said: text, request: id, files: files.map((f) => ({ name: f.name, data: x.up.get(f.file) })) });
        if (x.gate) await x.gate;
        if (x.fail) throw new Error(x.fail);
      },
    },
    technical: () => 'the technical part',
    calls: () => 'you: hello',
    recording: async () => ({ id: 'abcdefgh-1234', bytes: 64000, read: async () => Buffer.alloc(64000, 1) }),
    requestId: () => 'req' + ++x.n,
    clock: () => x.now,
    timers: { setTimeout: (fn, ms) => (x.due.push({ fn, ms }), x.due.at(-1)), clearTimeout: (o) => (x.due = x.due.filter((d) => d !== o)) },
    ...over,
  };
  x.e = new Everything(x.options);
  return x;
}

test('onlyWhatWasTickedGoesAlong', async (t) => {
  const x = make(t);
  await x.e.prepare({});
  assert.equal(await x.e.send(true), null);
  assert.deepEqual(x.sent[0].files.map((f) => f.name), [TECHNICAL]);
  assert.equal(zlib.gunzipSync(x.sent[0].files[0].data).toString(), 'the technical part');
  assert.match(x.sent[0].said, /^\[app data\] I tapped "Send everything" in Dictate & Delegate/);
  assert.ok(!x.sent[0].said.includes('recording'));
  await x.e.prepare({ calls: true, audio: true });
  await x.e.send(true);
  const files = x.sent[1].files;
  assert.deepEqual(files.map((f) => f.name), [CALLS, TECHNICAL, 'recording-abcdefgh.flac']);
  assert.deepEqual(files[2].data, flac.encode(Buffer.alloc(64000, 1)));
  assert.match(x.sent[1].said, /recording-abcdefgh\.flac \(00:02\): couldn't be written down/);
  assert.ok(!fs.existsSync(x.dir));
  assert.equal(x.e.line(), 'Sent just now.');
});

test('withoutANetworkItWaitsAndKeepsItsRequest', async (t) => {
  const x = make(t);
  x.fail = "service.example can't be reached.";
  await x.e.prepare({});
  assert.equal(await x.e.send(true), x.fail);
  assert.equal(x.e.line(), "Not sent yet: service.example can't be reached. It goes by itself when it can.");
  assert.deepEqual(x.due.map((d) => d.ms), [15_000]);
  await assert.rejects(x.e.prepare({}), /still on its way/);
  // The app was quit: another run finds it and sends the same request.
  x.fail = null;
  const later = new Everything(x.options);
  later.kick();
  await later.sending.done;
  assert.deepEqual(x.sent.map((s) => s.request), ['req1', 'req1']);
  assert.equal(later.waiting(), false);
  assert.equal(await later.send(true), '');
  assert.equal(x.sent.length, 2);
});

test('killedInTheMiddleOfASendCountsAsATry', async (t) => {
  const x = make(t);
  await x.e.prepare({});
  x.gate = new Promise(() => {}); // Killed here.
  x.e.send(true);
  await until(() => x.sent.length === 1);
  x.gate = null;
  await new Everything(x.options).send(true);
  assert.deepEqual(x.sent.map((s) => s.request), ['req1', 'req1']);
  assert.equal(x.state.get('sent', 0), NOW);
});

test('cancelledWhileItIsSentANewOneStillGoes', async (t) => {
  const x = make(t);
  await x.e.prepare({});
  let open;
  x.gate = new Promise((r) => (open = r));
  const first = x.e.send(true);
  await until(() => x.sent.length > 0);
  x.fail = 'gone';
  x.e.drop();
  assert.equal(x.e.line(), '');
  await x.e.prepare({});
  const second = x.e.send(true);
  open();
  assert.equal(await first, ''); // Cancelled: neither sent nor a failure.
  x.fail = null;
  assert.equal(await second, null);
  assert.deepEqual(x.sent.map((s) => s.request), ['req1', 'req2']);
});

test('cancelledWhileItIsPutTogetherNothingWaits', async (t) => {
  let open;
  const x = make(t, { recording: () => new Promise((r) => (open = () => r(null))) });
  const p = x.e.prepare({ audio: true });
  x.e.forget();
  open();
  await assert.rejects(p, /Cancelled/);
  assert.equal(x.e.waiting(), false);
  assert.ok(!fs.existsSync(x.dir));
});

test('aFailureWhilePuttingItTogetherLeavesNothing', async (t) => {
  const x = make(t, { technical: () => { throw new Error('disk full'); } });
  await assert.rejects(x.e.prepare({}), /disk full/);
  assert.equal(x.e.waiting(), false);
  assert.ok(!fs.existsSync(x.dir));
});

test('aFileItDoesntTakeIsNamedAndTheRestGoes', async (t) => {
  const x = await make(t);
  x.refuse = 'HTTP 413';
  await x.e.prepare({});
  assert.equal(await x.e.send(true), null);
  assert.deepEqual(x.sent[0].files, []);
  assert.equal(x.e.line(), `Sent just now. Couldn't go along: ${TECHNICAL} (HTTP 413)`);
});

test('aServiceThatTakesNoReportsIsSaid', async (t) => {
  const x = make(t);
  x.accepts = [];
  await x.e.prepare({});
  assert.equal(await x.e.send(true), "Henry doesn't take what an app sends about itself.");
  assert.equal(x.e.waiting(), true);
});

test('aClockSetBackWaitsAQuarterHourAtMost', async (t) => {
  const x = make(t);
  x.fail = 'offline';
  await x.e.prepare({});
  await x.e.send(true);
  x.now -= 30 * 86400_000;
  await x.e.send();
  assert.equal(x.sent.length, 1);
  assert.equal(x.due.at(-1).ms, 900_000);
});

test('aNotesStepsHoldNoText', () => {
  const s = steps({ id: 'a', status: 'complete', text: 'secret', raw: 'secret', chiefText: 'secret', title: 'secret', log: [{ at: 1, text: 'sent' }], processingMs: 5 });
  assert.ok(!s.includes('secret'));
  assert.deepEqual(JSON.parse(s), { id: 'a', processingMs: 5, status: 'complete', log: [{ at: 1, text: 'sent' }] });
});

test('aRecordingOverFiveMinutesIsNeitherReadNorHidden', async (t) => {
  let read = 0;
  const x = make(t, { recording: async () => ({ id: 'abcdefgh', bytes: 32000 * 301, read: async () => read++ }) });
  const o = await x.e.offer();
  assert.equal(o.recording, '');
  assert.match(o.stays, /\(05:01\) is longer than 5 minutes and stays here/);
  await x.e.prepare({ audio: true });
  await x.e.send(true);
  assert.equal(read, 0);
  assert.equal(x.e.missing(), " Couldn't go along: a recording of 05:01");
});

test('anUnreadableRecordingIsSaidAndTheRestGoes', async (t) => {
  const gone = Object.assign(new Error('x'), { code: 'EACCES' });
  const x = make(t, { recording: async () => ({ id: 'abcdefgh', bytes: 32000, read: async () => { throw gone; } }) });
  await x.e.prepare({ audio: true });
  assert.equal(await x.e.send(true), null);
  assert.match(x.sent[0].said, /couldn't be read \(EACCES/);
  assert.equal(x.e.missing(), " Couldn't go along: a recording of 00:01, it couldn't be read");
  const y = make(t, { recording: async () => { throw gone; } });
  assert.match((await y.e.offer()).stays, /can't be read and stays here/);
});

test('duringACallOnlyTheUserSends', async (t) => {
  let call = true;
  const x = make(t, { inCall: () => call });
  await x.e.prepare({});
  x.e.kick();
  await x.e.sending.done;
  assert.equal(x.sent.length, 0);
  assert.equal(x.due.at(-1).ms, 60_000);
  call = false;
  x.e.kick();
  await x.e.sending.done;
  assert.equal(x.sent.length, 1);
  call = true;
  await x.e.prepare({});
  assert.equal(await x.e.send(true), null); // Tapped.
});

test('everythingDeletedWhileOneIsSentLeavesNothing', async (t) => {
  const x = make(t);
  await x.e.prepare({});
  let open;
  x.gate = new Promise((r) => (open = r));
  const going = x.e.send(true);
  await until(() => x.sent.length > 0);
  x.e.forget();
  open();
  assert.equal(await going, '');
  assert.deepEqual(x.state.all(), {});
  assert.ok(!fs.existsSync(x.dir));
});
