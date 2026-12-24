'use strict';
// Notes over the link, both ways: the real Link, Dictation and history against the small service.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Link, parse, probe } = require('../src/core/link');
const { LinkNotes } = require('../src/core/link-notes');
const { Dictation, createEntry } = require('../src/core/dictation');
const { HistoryStore } = require('../src/core/history-store');
const { HistoryEntry } = require('../src/core/history-entry');
const { MemoryPrefs } = require('../src/core/store');
const flow = require('../src/core/note-flow');
const { fakeLink } = require('./support/fake-link');

const QUICK = { again: [20, 20, 40], stood: 0, beat: 15, ping: 40, silent: 250, deaf: 90, linger: 20, look: 60, handshake: 500, welcome: 500 };

async function until(f, what = 'it', ms = 3000) {
  const end = Date.now() + ms;
  for (;;) {
    const v = f();
    if (v) return v;
    if (Date.now() > end) assert.fail('never: ' + what);
    await new Promise((r) => setTimeout(r, 3));
  }
}

async function app(t, options = {}) {
  const service = await fakeLink({ answer: () => {}, ...options });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-link-notes-'));
  const history = new HistoryStore(path.join(dir, 'notes'));
  const x = { service, history, texts: [], files: [], problems: [], live: new Set() };
  const link = (x.link = new Link({ state: new MemoryPrefs(), key: () => service.key, hello: { version: '1', device: 'd' }, times: QUICK }));
  x.dictation = new Dictation({
    prefs: new MemoryPrefs(),
    loadNote: async (id) => history.load(id),
    saveNote: async (n) => void history.save(new HistoryEntry(n)),
    newId: () => 'request-' + String(++x.n).padStart(3, '0'),
    link: { configured: () => true, who: (start) => link.who(start), open: () => link.open(), host: () => link.host(), warm() {} },
    send: (...a) => x.notes.send(...a),
    took: (id) => x.notes.took(id),
  });
  x.n = 0;
  x.notes = new LinkNotes({
    link,
    history: { all: () => history.all(), saveJson: (j) => history.save(new HistoryEntry(j)) },
    attachments: { texts: () => x.texts, binaries: () => x.files },
    dictation: () => x.dictation,
    inCall: (id) => x.live.has(id),
    problem: (p) => x.problems.push(p),
  });
  link.use(parse(service.link), await probe(parse(service.link), { version: '1', device: 'd' }));
  link.start();
  link.warm();
  await until(() => link.box(), 'the first connection'); // From here on, what comes is yours.
  t.after(async () => {
    x.dictation.destroyed = true;
    link.stop();
    await service.stop();
    await x.notes.last;
    fs.rmSync(dir, { recursive: true, force: true });
  });
  x.note = (text, more = {}) => {
    const e = { ...createEntry('note-' + ++x.n, '', 1, 1000), status: 'complete', text, raw: text, original: text, ...more };
    history.save(new HistoryEntry(e));
    return e;
  };
  x.saved = (id) => history.load(id).json || history.load(id);
  x.all = () => history.all().map((e) => e.json);
  x.settled = async () => {
    await x.notes.last;
    await x.dictation.idle();
  };
  return x;
}

const file = (name, data) => ({ fileName: () => name, mimeType: 'image/png', data: Buffer.from(data) });

test('a note goes with what you pasted and attached', async (t) => {
  const x = await app(t);
  x.texts = [['pasted text', 'the quote'], ['notes.txt', 'the file']];
  x.files = [file('a.png', 'AAA'), file('b.png', 'BBB')];
  assert.deepEqual(await x.notes.send(x.note('Look at this'), 'Look at this', 'request-100'), { files: 2, failed: [] });
  const [f] = x.service.of('said');
  assert.deepEqual([f.id, f.from, f.call, f.text, f.missed], ['request-100', 'dictation', null, 'Look at this', []]);
  assert.deepEqual(f.parts, [{ kind: 'pasted', text: 'the quote' }, { kind: 'context', from: 'notes.txt', text: 'the file' }]);
  assert.deepEqual(f.files.map((a) => a.name), ['a.png', 'b.png']);
  assert.equal(x.service.files.get(f.files[1].file).data.toString(), 'BBB');
});

test("a file it doesn't take is named, and the words go", async (t) => {
  const x = await app(t);
  x.service.fileStatus = 413;
  x.files = [file('big.mov', 'x')];
  const r = await x.notes.send(x.note('Look'), 'Look', 'request-100');
  assert.equal(r.files, 0);
  assert.match(r.failed[0], /^big\.mov \(/);
  const [f] = x.service.of('said');
  assert.deepEqual(f.files || [], []);
  assert.match(f.parts[0].text, /couldn't be passed on: big\.mov/);
});

test('a file that got nowhere holds the words back: the next try sends both', async (t) => {
  const x = await app(t);
  x.service.fileStatus = 503;
  x.files = [file('a.png', 'AAA')];
  await assert.rejects(x.notes.send(x.note('Look'), 'Look', 'request-100'));
  assert.equal(x.service.of('said').length, 0);
  x.service.fileStatus = 201;
  await x.notes.send(x.note('Look'), 'Look', 'request-100');
  assert.equal(x.service.of('said')[0].files.length, 1);
});

test('text to insert comes to its note, and heard goes once you take it', async (t) => {
  const x = await app(t);
  const { id } = x.note('Write to Tom', { chiefRequest: 'request-100', chiefSent: 1 });
  x.link.hold('test');
  const n = x.service.insert('Dear Tom', { to: 'request-100' });
  await until(() => x.saved(id).chiefReply === 'Dear Tom', 'the text');
  await x.settled();
  assert.equal(x.service.of('heard').length, 0);
  await x.notes.took(id);
  await until(() => x.service.of('heard').length, 'heard');
  assert.deepEqual(x.service.of('heard')[0].ns, [n]);
  await x.notes.took(id); // Taken again: said once.
  assert.ok(!('chiefReplyN' in x.saved(id)));
  assert.equal(x.service.of('heard').length, 1);
});

test('taken only after the service began a new mailbox, its old number says nothing', async (t) => {
  const x = await app(t);
  const { id } = x.note('Write to Tom', { chiefRequest: 'request-100', chiefReply: 'Dear Tom', chiefReplyN: 7, chiefReplyBox: 'an-old-box' });
  x.link.hold('test');
  await until(() => x.link.box() === 'box-1', 'connected');
  await x.notes.took(id);
  await x.link.said({ from: 'dictation', call: null, text: 'after', missed: [] });
  assert.equal(x.service.of('heard').length, 0);
});

test('a second text pushes out nothing, and one for no note is a note of its own', async (t) => {
  const x = await app(t);
  const { id } = x.note('Write to Tom', { chiefRequest: 'request-100', chiefSent: 1 });
  x.link.hold('test');
  x.service.insert('First', { to: 'request-100' });
  x.service.insert('Second', { to: 'request-100' });
  x.service.insert('A recipe', { title: 'Bread' });
  await until(() => x.all().length === 3, 'three notes');
  await x.settled();
  assert.equal(x.saved(id).chiefReply, 'Second');
  const others = x.all().filter((n) => n.id !== id);
  assert.deepEqual(others.map((n) => [n.title, n.text]).sort(), [['Bread', 'A recipe'], ['Text from Alfred', 'First']]);
});

test('no answer comes: the note says so, and sending it again is a new message', async (t) => {
  const x = await app(t);
  const { id } = x.note('Do it', { chiefRequest: 'request-100', chiefSent: 1, chiefThread: 'h' });
  x.link.hold('test');
  x.service.failed('request-100', 'the agent broke off');
  await until(() => x.problems.length, 'said');
  assert.deepEqual([x.problems[0].id, x.problems[0].title, x.problems[0].text], [id, 'No answer from Alfred', 'the agent broke off']);
  const n = x.saved(id);
  assert.equal(n.chiefFailed, 'It arrived, but no answer came: the agent broke off');
  assert.ok(!n.chiefSent);
  assert.ok(!n.chiefRequest || n.chiefRequest !== 'request-100');
  assert.equal(flow.delivery(n, Date.now()), flow.Delivery.NEEDS_OK); // Never again by itself.
});

test('in the call it belongs to, no notice: you hear it', async (t) => {
  const x = await app(t);
  x.live.add('call-1');
  const { id } = x.note('Do it', { chiefRequest: 'request-100', chiefSent: 1, handsFree: true, call: 'call-1' });
  x.link.hold('test');
  x.service.failed('request-100');
  await until(() => JSON.stringify(x.saved(id)).includes('no answer came'), 'its event');
  await x.settled();
  assert.deepEqual(x.problems, []);
  assert.ok(!x.saved(id).chiefFailed);
});

test("a call's words that didn't go become a note, which goes with its call, its id and what you missed", async (t) => {
  const x = await app(t);
  x.link.emit('withdrawn', { frame: { t: 'said', id: 'request-100', from: 'call', call: 'call-1', text: 'And milk', at: 5000, missed: [{ n: 3, heard: 'The', rest: 'train' }] }, note: { id: 'n1', handsFree: true, call: 'call-1' } }, 'no connection for a long time');
  await x.settled();
  const n = x.saved('n1');
  assert.deepEqual([n.text, n.fromCall, n.chiefRequest, n.created], ['And milk', 'call-1', 'request-100', 5000]);
  assert.equal(x.problems[0].id, 'n1');
  await x.notes.send(n, n.text, n.chiefRequest);
  const [f] = x.service.of('said');
  assert.deepEqual([f.id, f.from, f.call, f.missed], ['request-100', 'call', 'call-1', [{ n: 3, heard: 'The', rest: 'train' }]]);
});

test("a call's message that arrived is in the notes", async (t) => {
  const x = await app(t);
  const id = 'c1';
  x.link.said({ from: 'call', call: 'call-1', text: 'Hello', missed: [] }, { note: { ...createEntry(id, '', 1, 1000), status: 'complete', text: 'Hello', handsFree: true, call: 'call-1' } });
  await until(() => x.history.load(id), 'the note');
  assert.ok(x.saved(id).chiefSent > 0);
});
