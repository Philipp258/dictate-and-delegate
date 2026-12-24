'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const net = require('net');
const { Link, Refused, NotConnected, parse, probe, newId } = require('../src/core/link');
const { MemoryPrefs } = require('../src/core/store');
const { fakeLink, KEY } = require('./support/fake-link');

// silent and deaf leave room for a busy computer's standstills, which would look like a dead line and connect once more.
const QUICK = { again: [20, 20, 40], stood: 0, beat: 15, ping: 40, silent: 1200, deaf: 600, linger: 20, look: 60, handshake: 2000, welcome: 2000 };
/** For tests that count connections: on a busy computer QUICK takes a moment's standstill for a dead line and connects again. */
const PATIENT = { ...QUICK, silent: 10_000, deaf: 10_000, handshake: 10_000, welcome: 10_000 };
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(f, what = 'it', ms = 3000) {
  const end = Date.now() + ms;
  for (;;) {
    const v = f();
    if (v) return v;
    if (Date.now() > end) assert.fail('never: ' + what);
    await pause(3);
  }
}

/** A service, and an app at it. app(state) makes another one from the same file, as after a restart. */
async function setup(t, serviceOptions, linkOptions = {}) {
  const service = await fakeLink(serviceOptions);
  const state = new MemoryPrefs();
  const made = [];
  const app = (o = {}) => {
    const link = new Link({ state, key: () => service.key, hello: { version: '1.0.0', device: 'Test Mac' }, times: QUICK, ...linkOptions, ...o });
    link.came_ = [];
    link.gone_ = [];
    for (const e of ['say', 'insert', 'done', 'failed', 'progress']) link.on(e, (m) => link.came_.push(m));
    link.on('withdrawn', (e, why) => link.gone_.push({ frame: e.frame, note: e.note, why }));
    made.push(link);
    if (!link.s.address) link.use(parse(service.link));
    return link.start();
  };
  t.after(async () => {
    made.forEach((l) => l.stop());
    await service.stop();
  });
  return { service, state, app, link: app() };
}

const said = (text, o = {}) => ({ from: 'dictation', call: null, text, missed: [], ...o });
const texts = (link, t = 'say') => link.came_.filter((m) => m.t === t).map((m) => m.text);

test('a pasted link: address and key', () => {
  assert.deepEqual(parse(' https://host.example/some/path/#abc '), { address: 'https://host.example/some/path', key: 'abc' });
  assert.deepEqual(parse('https://host.example/#a-b_c'), { address: 'https://host.example', key: 'a-b_c' });
  assert.deepEqual(parse('dictate-delegate://host.example:8443/x/#k'), { address: 'https://host.example:8443/x', key: 'k' });
  assert.deepEqual(parse('http://127.0.0.1:8790/#k'), { address: 'http://127.0.0.1:8790', key: 'k' });
  for (const bad of ['', 'host', 'https://host.example/', 'https://host.example/#', 'ftp://host/#k', '#k']) assert.throws(() => parse(bad), /isn't a complete link/, bad);
  assert.throws(() => parse('http://host.example/#k'), /Only https/);
});

test('trying a link says what is wrong with it', async (t) => {
  const s = await fakeLink();
  t.after(() => s.stop());
  const hello = { version: '1', device: 'd' };
  assert.equal((await probe(parse(s.link), hello)).name, 'Alfred');
  assert.equal(s.hellos[0].app, 'mac');
  assert.equal(s.hellos[0].box, null);
  await assert.rejects(probe({ address: s.address, key: 'wrong' }, hello), (ex) => ex.kind === 'key' && /doesn't accept this link\. A link works only once/.test(ex.message));
  await assert.rejects(probe({ address: s.address + '/elsewhere', key: KEY }, hello), /isn't a service for this app/);
  s.version = 2;
  await assert.rejects(probe(parse(s.link), hello), (ex) => ex.kind === 'version' && /update the app/.test(ex.message));
  await s.down();
  await assert.rejects(probe(parse(s.link), hello), (ex) => ex instanceof NotConnected && ex.kind === 'gone' && /can't be reached/.test(ex.message));
});

test('an invitation: the welcome brings the key, and works until that was used', async (t) => {
  const s = await fakeLink();
  t.after(() => s.stop());
  const hello = { version: '1', device: 'd' };
  const link = parse(s.invite());
  const { key } = await probe(link, hello);
  assert.equal(key, s.key);
  assert.equal((await probe(link, hello)).key, key, 'the app died before it kept the key: once more');
  assert.equal((await probe({ ...link, key }, hello)).key, key);
  await assert.rejects(probe(link, hello), /127\.0\.0\.1:\d+ doesn't accept this link\. A link works only once, and only for a day: ask for a new one\./);
});

test('a key given in a running connection is saved before anything else; if it cannot be, the old one stays', async (t) => {
  let saved = KEY;
  let fails = true;
  const newKey = async (k) => {
    if (fails) throw new Error('the disk is full');
    saved = k;
  };
  const { service, link } = await setup(t, { answer: () => {} }, { key: () => saved, newKey });
  link.stop();
  saved = parse(service.invite()).key;
  const invitation = saved;
  link.start();
  const sent = link.said(said('Hello'), { keep: true });
  await until(() => /disk is full/.test(link.status().why), 'why not');
  assert.equal(saved, invitation);
  assert.equal(service.taken.length, 0);
  fails = false;
  await sent;
  assert.equal(saved, service.key);
});

test('a message goes, is answered, and the connection ends by itself', async (t) => {
  const { service, link } = await setup(t, {}, { times: PATIENT });
  await link.said(said('Hello'));
  await until(() => link.came_.some((m) => m.t === 'done'), 'done');
  assert.equal(link.name(), 'Alfred');
  assert.equal(link.open(), 'https://chat.example/1');
  await until(() => service.pasts.at(-1) === 2, 'past');
  await until(() => !link.ready, 'closed');
  await pause(80);
  assert.equal(service.connections, 1);
  assert.equal(link.status().why, '');
});

test('frames arrive in the order they were made, whenever the connection comes', async (t) => {
  const { service, link } = await setup(t);
  await service.down();
  link.callStarted('call-0001');
  const all = [1, 2, 3].map((i) => link.said({ from: 'call', call: 'call-0001', text: 'm' + i, missed: [] }, { keep: true }));
  await pause(100);
  assert.match(link.status().why, /can't be reached/);
  await service.up();
  await Promise.all(all);
  assert.deepEqual(service.taken.map((f) => f.text || f.state), ['started', 'm1', 'm2', 'm3']);
});

for (const fault of ['cut before', 'cut after', 'busy after'])
  test('cut around a message (' + fault + '): once, under the same id', async (t) => {
    const { service, link } = await setup(t);
    let n = 0;
    service.fault = (f) => (f.t === 'said' && n++ < 3 && fault !== 'busy after' ? fault : null);
    const id = await link.said(said('Once'), { keep: true });
    await until(() => link.came_.some((m) => m.t === 'done') || fault === 'cut after', 'done');
    assert.equal(service.of('said').length, 1);
    assert.ok(service.frames.every((f) => f.id === id));
    assert.equal(service.frames.length, fault === 'busy after' ? 1 : 4);
  });

test('a cut at every moment of a call: each message once, each answer once', async (t) => {
  const { service, link } = await setup(t);
  service.answer = (f, s) => {
    for (const p of ['a', 'b', 'c']) setTimeout(() => s.say(f.text + p, { to: f.id, call: f.call }), 4 * Math.random());
    setTimeout(() => s.done(f.id), 5);
  };
  const release = link.hold();
  await link.callStarted('call-0002');
  const saw = setInterval(() => service.cut(), 13);
  for (let i = 0; i < 30; i++) {
    link.said({ from: 'call', call: 'call-0002', text: 'm' + i, missed: [] }, { keep: true });
    await pause(6);
  }
  clearInterval(saw);
  await until(() => link.came_.filter((m) => m.t === 'done').length >= 30, 'all done', 10000);
  release();
  assert.deepEqual(service.of('said').map((f) => f.text), Array.from({ length: 30 }, (_, i) => 'm' + i));
  assert.equal(link.came_.length, service.n);
  assert.deepEqual(link.came_.map((m) => m.n), Array.from({ length: service.n }, (_, i) => i + 1));
  assert.ok(service.connections > 5);
});

test('an assistant that pauses: the connection stays until the answer, also after a restart', async (t) => {
  const { service, link, app } = await setup(t, { answer: () => {} }, { times: { ...QUICK, await: 400 } });
  const id = await link.said(said('Long work'), { keep: true });
  service.state(id, 'delivered');
  service.state(id, 'waiting', 'usage limit until 16:00');
  await until(() => link.waits(id) === 'usage limit until 16:00', 'why it waits');
  await pause(1000);
  assert.ok(link.ready, 'still connected long after it stopped waiting for others');
  link.stop();
  const next = app();
  assert.equal(next.waits(id), 'usage limit until 16:00');
  await until(() => next.ready, 'connected by itself');
  service.state(id, 'working');
  await until(() => next.waits(id) === '', 'it goes on');
  service.insert('Done at last', { to: id });
  service.done(id);
  await until(() => texts(next, 'insert').includes('Done at last'), 'the answer');
  assert.deepEqual(next.came_.filter((m) => m.t === 'failed'), []);
  await until(() => !next.ready, 'the connection goes');
});

test('refused: said so, not sent again', async (t) => {
  const { service, link } = await setup(t);
  service.fault = () => 'refuse';
  link.callStarted('call-0007').catch(() => {});
  const inCall = { from: 'call', call: 'call-0007', text: 'No', missed: [] };
  await assert.rejects(link.said(inCall, { keep: true }), (ex) => ex instanceof Refused && !ex.again && ex.message === 'not like this');
  assert.deepEqual(link.gone_, []);
  link.live.clear(); // After its end nobody can say it again: a note.
  await assert.rejects(link.said(inCall, { keep: true, note: 7 }), (ex) => ex.withdrawn === true);
  assert.equal(link.gone_[0].note, 7);
  service.fault = () => 'busy';
  await assert.rejects(link.said(said('Later')), (ex) => ex instanceof Refused && ex.again);
  assert.equal(service.frames.length, 4);
  assert.equal(link.queue.length, 0);
});

test("one that isn't kept is given up in time, and at once when no try helps", async (t) => {
  const { service, link } = await setup(t);
  await service.down();
  await assert.rejects(link.said(said('x'), { within: 80 }), /can't be reached/);
  await service.up();
  link.key = () => 'taken back';
  link.renew();
  const from = Date.now();
  await assert.rejects(link.said(said('y')), (ex) => ex.kind === 'key');
  assert.ok(Date.now() - from < 1000);
  assert.equal(service.taken.length, 0);
});

test('a line that is dead but looks open is noticed, and what went into it goes again', async (t) => {
  const { service, link } = await setup(t);
  link.hold();
  await until(() => link.ready, 'ready');
  service.mute = true;
  const p = link.said(said('Into the void'), { keep: true });
  await pause(30);
  const was = service.connections;
  service.mute = false;
  service.ws.removeAllListeners('message'); // That connection stays dead.
  service.ws.removeAllListeners('ping');
  await p;
  assert.ok(service.connections > was);
  assert.equal(service.of('said').length, 1);
});

test('the Mac slept: a new connection at once', async (t) => {
  let skew = 0;
  const { service, link } = await setup(t, {}, { clock: () => Date.now() + skew });
  link.hold();
  await until(() => link.ready, 'ready');
  skew = 60_000;
  await until(() => service.connections === 2 && link.ready, 'connected again', 1000); // Sooner than by its silence.
});

test('another app with the same link takes over: not taken back until you do something', async (t) => {
  const { service, link } = await setup(t, {}, { times: PATIENT });
  link.hold();
  await until(() => link.ready, 'ready');
  const other = new (require('ws'))(service.address.replace('http', 'ws') + '/v1/ws', { headers: { Authorization: 'Bearer ' + KEY } });
  other.on('open', () => other.send(JSON.stringify({ t: 'hello', v: 1, box: null, after: 0 })));
  await until(() => link.status().kind === 'replaced', 'replaced');
  await pause(150);
  assert.equal(service.connections, 2);
  await link.said(said('Mine again'));
  assert.equal(service.connections, 3);
  other.terminate();
});

test('what came while it was away comes afterwards; from another mailbox nothing old does', async (t) => {
  const { service, link } = await setup(t);
  service.answer = () => {};
  const id = await link.said(said('Wait for it'));
  service.cut();
  service.insert('Text', { to: id });
  service.done(id);
  await until(() => texts(link, 'insert').length === 1 && link.came_.at(-1).t === 'done', 'insert');
  const second = await link.said(said('Lost by it'));
  service.forget();
  service.say('Old', {});
  service.cut();
  await until(() => link.came_.at(-1).t === 'failed', 'failed');
  assert.equal(link.came_.at(-1).to, second);
  assert.deepEqual(texts(link), []);
});

test('killed in a call: what you said still goes, and its end names what you may not have heard', async (t) => {
  const { service, state, app, link } = await setup(t);
  link.hold();
  await link.callStarted('call-0003');
  await link.said({ from: 'call', call: 'call-0003', text: 'one', missed: [] }, { keep: true });
  await until(() => texts(link).length === 1, 'answer');
  await link.heard([1], 'call-0003');
  await link.said({ from: 'call', call: 'call-0003', text: 'two', missed: [] }, { keep: true });
  await until(() => texts(link).length === 2, 'answer');
  await service.down();
  link.said({ from: 'call', call: 'call-0003', text: 'three', missed: [] }, { keep: true, note: { text: 'three' } });
  const file = JSON.parse(JSON.stringify(state.get('link', {})));
  link.stop();
  state.set('link', file);
  await service.up();
  const again = app();
  const notes = [];
  again.on('arrived', (e) => notes.push(e.note.text));
  await until(() => service.of('call').length === 2, 'the end');
  assert.deepEqual(service.taken.map((f) => f.text || f.state || f.t), ['started', 'one', 'heard', 'two', 'three', 'ended']);
  assert.deepEqual(service.taken.at(-1).missed, [{ n: 3, upTo: null }]);
  assert.equal(service.taken.at(-1).at, null);
  await until(() => notes.length, 'the note');
  assert.deepEqual(notes, ['three']);
});

test('the end of a call names each answer you missed once', async (t) => {
  const { service, link } = await setup(t);
  service.answer = (f, s) => ['a', 'b'].forEach((p) => s.say(f.text + p, { to: f.id, call: f.call }));
  await link.callStarted('call-0004');
  await link.said({ from: 'call', call: 'call-0004', text: '1', missed: [] }, { keep: true });
  await until(() => texts(link).length === 2, 'answers');
  await link.said({ from: 'call', call: 'call-0004', text: '2', missed: [{ n: 1, upTo: 'a' }, { n: 2, upTo: '' }] }, { keep: true });
  await until(() => texts(link).length === 4, 'answers');
  await link.callEnded('call-0004', 123, new Map([[4, 'half of it']]));
  assert.deepEqual(service.of('call').at(-1), { t: 'call', id: service.taken.at(-1).id, call: 'call-0004', state: 'ended', at: 123, missed: [{ n: 3, upTo: '' }, { n: 4, upTo: 'half of it' }] });
  service.say('Too late', { call: 'call-0004' });
  await pause(30);
  assert.ok(!texts(link).includes('Too late'));
});

test('said long ago, no call on: becomes a note instead of going by surprise', async (t) => {
  let skew = 0;
  const { service, link } = await setup(t, {}, { clock: () => Date.now() + skew });
  await service.down();
  link.said({ from: 'call', call: 'call-0005', text: 'Old words', missed: [] }, { keep: true, note: { a: 1 } }).catch(() => {});
  link.stop();
  skew = 16 * 60_000;
  const again = new Link({ ...link, state: link.state, key: link.key, hello: link.hello, clock: link.clock, times: QUICK });
  const gone = [];
  again.on('withdrawn', (e, why) => gone.push([e.frame.text, e.frame.call, e.note, why]));
  await service.up();
  again.start();
  t.after(() => again.stop());
  assert.equal(gone.length, 1);
  assert.deepEqual(gone[0].slice(0, 3), ['Old words', 'call-0005', { a: 1 }]);
  await pause(60);
  assert.equal(service.of('said').length, 0);
});

test('in a call nothing gets too old', async (t) => {
  let skew = 0;
  const { service, link } = await setup(t, {}, { clock: () => Date.now() + skew });
  link.hold();
  link.callStarted('call-0006');
  await service.down();
  const p = link.said({ from: 'call', call: 'call-0006', text: 'Still wanted', missed: [] }, { keep: true });
  await pause(50);
  skew = 40 * 60_000;
  await pause(50);
  await service.up();
  await p;
  assert.deepEqual(link.gone_, []);
});

test('files go up first, and a refused one is told from a failed one', async (t) => {
  const { service, link } = await setup(t);
  const id = newId() + '-0';
  assert.deepEqual(await link.upload(id, { name: 'a.png', type: 'image/png', data: Buffer.from('png') }), { file: id, name: 'a.png', type: 'image/png' });
  assert.equal(service.files.get(id).data.toString(), 'png');
  assert.equal(service.files.get(id).type, 'image/png');
  service.fileStatus = 413;
  await assert.rejects(link.upload(newId(), { name: 'b', data: Buffer.from('b') }), Refused);
  service.fileStatus = 500;
  await assert.rejects(link.upload(newId(), { name: 'b', data: Buffer.from('b') }), NotConnected);
});

test('forgetting the link: what nobody got becomes notes', async (t) => {
  const { service, link } = await setup(t);
  await service.down();
  const p = link.said(said('Kept'), { keep: true, note: 1 });
  link.forget();
  await assert.rejects(p, (ex) => ex.withdrawn === true);
  assert.equal(link.gone_[0].frame.text, 'Kept');
  assert.equal(link.configured(), false);
  await assert.rejects(link.said(said('x')), (ex) => ex.kind === 'none');
});

test('an answer that takes long is looked for when somebody is there', async (t) => {
  let skew = 0;
  const { service, link } = await setup(t, { answer: () => {} }, { clock: () => Date.now() + skew });
  const id = await link.said(said('Take your time'));
  skew = 11 * 60_000;
  link.tend(); // As by itself every 30 s.
  await until(() => !link.ready && !link.ws, 'let go');
  await pause(60);
  const was = service.connections;
  service.insert('Finally', { to: id });
  service.done(id);
  await pause(60);
  assert.equal(service.connections, was);
  link.look();
  await until(() => texts(link, 'insert')[0] === 'Finally', 'insert');
  await until(() => !link.ws, 'let go');
  link.look();
  await pause(40);
  assert.equal(service.connections, was + 1, 'nothing is missing any more');
});

test('a server that accepts and never speaks is a failed try with its reason', async (t) => {
  const deaf = net.createServer((c) => c.on('error', () => {}));
  await new Promise((r) => deaf.listen(0, '127.0.0.1', r));
  t.after(() => deaf.close());
  await assert.rejects(probe({ address: 'http://127.0.0.1:' + deaf.address().port, key: 'k' }, {}, { times: { ...QUICK, handshake: 80 } }), /can't be reached/);
});
