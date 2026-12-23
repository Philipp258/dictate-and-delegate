'use strict';
// The network log (NetLog.java's port): the line, redaction, bounds across a restart, the kinds
// of failure, Copy last call's slice, the Mac's network description, and the link's lines.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const NetLog = require('../src/core/net-log');
const NetState = require('../src/core/net-state');
const { Link, parse } = require('../src/core/link');
const { MemoryPrefs } = require('../src/core/store');
const { fakeLink } = require('./support/fake-link');

const T0 = Date.UTC(2026, 9, 29, 19, 15, 3, 123); // 20:15:03.123 in UTC+01:00
let now = T0;

/** A fresh log file, a fixed clock in UTC+01:00, and a fixed network. */
function fresh(network = () => 'wifi (en0), v4+v6') {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-netlog-'));
  const file = path.join(dir, 'network.log');
  now = T0;
  NetLog.configure({ clock: () => now, offset: () => 60, zone: () => 'Europe/Berlin' });
  NetLog.init(file, network);
  return file;
}

const lines = () => NetLog.read().split('\n').filter((l) => l);

test.after(() => NetLog.init(null));

test('aRequestIsOneLineWithEverythingButContent', async () => {
  fresh();
  await NetLog.request('link file', 'PUT', 'https://service.example/some/path/v1/files/abc12345', async (net) => {
    net.request('abc123').sent(1234).status(200).received(310).note('flac');
  }, { retry: 1 });
  const [l] = lines();
  assert.match(
    l,
    /^2026-10-29T20:15:03\.123\+01:00 \| link file \| req abc123 \| PUT service\.example\/some\/path\/v1\/files\/abc12345 \| HTTP 200 \| \d+ ms \| retry 1 \| ↑1\.2 kB ↓310 B \| wifi \(en0\), v4\+v6 \| flac$/,
  );
  assert.equal(NetLog.time(l), T0);
});

test('theNetworkIsSaidAtTheStartAndAtTheEndWhenItChanged', async () => {
  let n = 'wifi (en0), v4+v6';
  fresh(() => n);
  await NetLog.request('link connect', 'GET', 'https://service.example/v1/ws', async (net) => {
    n = 'offline';
    net.fail(Object.assign(new Error('getaddrinfo ENOTFOUND service.example'), { code: 'ENOTFOUND' }));
  });
  assert.ok(lines()[0].includes(' | DNS failure | '), lines()[0]);
  assert.ok(lines()[0].includes(' | wifi (en0), v4+v6 → offline'), lines()[0]);
});

test('aThrownFailureIsLoggedAndPassedOn', async () => {
  fresh();
  const err = new Error('fetch failed', { cause: Object.assign(new Error('read ECONNRESET'), { code: 'ECONNRESET' }) });
  await assert.rejects(NetLog.request('OpenRouter chat x', 'POST', 'https://openrouter.ai/api/v1/chat/completions', async () => { throw err; }), err);
  assert.ok(lines()[0].includes(' | connection reset | '), lines()[0]);
});

test('secretsNeverReachTheLog', async (t) => {
  fresh();
  const secret = 'something-Zq8_kLmNpQrs_tUvW5xYz_aB1c';
  assert.equal(
    NetLog.target('https://user:pass@service.example/' + secret + '/json?since=1761768000&poll=1&auth=c2VjcmV0', secret),
    'service.example/***/json?since=1761768000&poll=1&auth=***',
  );
  // A short secret only the caller knows is secret; a token-like path segment always is.
  assert.equal(NetLog.target('https://service.mine.example:8443/myownsecret/json?since=Kx2b', 'myownsecret'), 'service.mine.example:8443/***/json?since=Kx2b');
  assert.equal(NetLog.target('https://api.example.com/v1/keys/sk-or-v1-0123456789abcdef0123456789/usage'), 'api.example.com/v1/keys/***/usage');
  assert.equal(NetLog.target('wss://streaming.assemblyai.com/v3/ws?sample_rate=16000&token=eyJhbGciOi&encoding=pcm_s16le'), 'streaming.assemblyai.com/v3/ws?sample_rate=16000&token=***&encoding=pcm_s16le');
  assert.equal(NetLog.target('not a url'), '(unreadable address)');

  // Through the link: neither its key nor what was said or answered, only the ids.
  const service = await fakeLink({ key: 'tok-SECRET-1234567890abcdef' });
  t.after(() => service.stop());
  const link = new Link({ state: new MemoryPrefs(), key: () => service.key, hello: { version: '1', device: 'd' } });
  t.after(() => link.stop());
  link.use(parse(service.link));
  link.start();
  const done = new Promise((r) => link.on('done', r));
  await link.upload('k3x9qa7m-0', { name: 'plan.txt', type: 'text/plain', data: Buffer.from('Lisbon') });
  await link.said({ id: 'k3x9qa7m', from: 'dictation', call: null, text: 'my secret plans for Lisbon', missed: [] });
  await done;
  const log = NetLog.read();
  for (const no of ['tok-SECRET', 'Lisbon', 'Bearer']) assert.ok(!log.includes(no), log);
  assert.match(log, / \| link connect \| GET 127\.0\.0\.1:\d+\/v1\/ws \| /);
  assert.match(log, / \| link file \| .*PUT 127\.0\.0\.1:\d+\/v1\/files\//);
  assert.match(log, / \| link said \| req k3x9qa7m \| /);
  assert.match(log, / \| link say \| req k3x9qa7m \| .* \| \d+ characters$/m);
});

test('theLogKeepsAThousandEntriesOfSevenDaysAcrossARestart', () => {
  const file = fresh();
  now = T0 - 8 * 24 * 3600 * 1000;
  NetLog.event('link say', '', 'id old', '', '5 characters');
  now = T0;
  for (let i = 0; i < NetLog.KEEP + 100; i++) NetLog.event('link say', '', 'id m' + i, '', '5 characters');
  let kept = lines();
  assert.equal(kept.length, NetLog.KEEP);
  assert.ok(kept[0].includes('id m100'), kept[0]);
  assert.ok(!NetLog.read().includes('id old'));
  // The file itself is trimmed too: never far past the bounds.
  assert.ok(fs.readFileSync(file, 'utf8').split('\n').length <= NetLog.KEEP + NetLog.TRIM_EVERY + 1);
  // A restart: the same file, read again.
  NetLog.init(null);
  assert.equal(NetLog.read(), '');
  NetLog.init(file, () => '');
  kept = lines();
  assert.equal(kept.length, NetLog.KEEP);
  assert.ok(kept[kept.length - 1].includes('id m' + (NetLog.KEEP + 99)));
  // A week later they're all too old.
  now = T0 + NetLog.KEEP_MS + 1;
  assert.equal(NetLog.read(), '');
});

test('failuresAreSaidByKindNeverByTheirText', () => {
  const coded = (code, message = 'secret answer text') => Object.assign(new Error(message), { code });
  const named = (name) => Object.assign(new Error('x'), { name });
  const cases = [
    [coded('ENOTFOUND'), 'DNS failure'],
    [coded('EAI_AGAIN'), 'DNS failure'],
    [coded('UND_ERR_CONNECT_TIMEOUT'), 'connect timeout'],
    [coded('ETIMEDOUT'), 'connect timeout'],
    [coded('UND_ERR_HEADERS_TIMEOUT'), 'read timeout'],
    [coded('UND_ERR_BODY_TIMEOUT'), 'read timeout'],
    [named('TimeoutError'), 'timeout'],
    [named('AbortError'), 'cancelled'],
    [coded('ECONNREFUSED'), 'connection refused'],
    [coded('ECONNRESET'), 'connection reset'],
    [coded('EPIPE'), 'broken pipe'],
    [coded('ENETUNREACH'), 'network unreachable'],
    [coded('EHOSTUNREACH'), 'no route to host'],
    [coded('UND_ERR_SOCKET'), 'connection closed early'],
    [new Error('other side closed'), 'connection closed early'],
    [coded('CERT_HAS_EXPIRED'), 'TLS certificate error'],
    [coded('UNABLE_TO_VERIFY_LEAF_SIGNATURE'), 'TLS certificate error'],
    [coded('DEPTH_ZERO_SELF_SIGNED_CERT'), 'TLS certificate error'],
    [coded('ERR_TLS_CERT_ALTNAME_INVALID'), 'TLS certificate error'],
    [coded('ERR_SSL_WRONG_VERSION_NUMBER'), 'TLS error'],
    [new Error('Opening handshake has timed out'), 'connect timeout'],
    [new TypeError('fetch failed'), 'network error'],
    [new RangeError('secret answer text'), 'app error (RangeError)'],
  ];
  for (const [err, kind] of cases) assert.equal(NetLog.classify(err), kind, String(err.code || err.name || err.message));
  // fetch's wrapper, its cause, and happy eyeballs' AggregateError.
  assert.equal(NetLog.classify(new TypeError('fetch failed', { cause: coded('ECONNREFUSED') })), 'connection refused');
  assert.equal(NetLog.classify(new AggregateError([coded('ECONNREFUSED'), coded('ECONNREFUSED')], 'x')), 'connection refused');
  assert.ok(!NetLog.classify(new RangeError('secret answer text')).includes('secret'));
});

test('theResultSaysTheStatusAndWhatFollowed', () => {
  assert.equal(NetLog.result(200, null), 'HTTP 200');
  assert.equal(NetLog.result(502, new Error('the app said so')), 'HTTP 502 bad gateway');
  assert.equal(NetLog.result(504, null), 'HTTP 504 gateway timeout');
  assert.equal(NetLog.result(429, null), 'HTTP 429 too many requests');
  assert.equal(NetLog.result(200, Object.assign(new Error('x'), { name: 'TimeoutError' })), 'HTTP 200, then read timeout');
  assert.equal(NetLog.result(200, Object.assign(new Error('x'), { code: 'ECONNRESET' })), 'HTTP 200, then connection reset');
  assert.equal(NetLog.result(0, null), 'no answer');
  assert.equal(NetLog.result(0, Object.assign(new Error('x'), { code: 'ENOTFOUND' })), 'DNS failure');
});

test('copyLastCallTakesTheEntriesSinceThoseCallsStarted', () => {
  fresh();
  NetLog.event('before', '', 'x', '', '');
  NetLog.callStarted();
  NetLog.event('first call', '', 'x', '', '');
  NetLog.callStarted();
  NetLog.event('second call', '', 'x', '', '');
  const log = NetLog.read();
  const last = NetLog.lastCalls(log, 1);
  assert.ok(last.startsWith('2026-10-29T20:15:03.123+01:00 | ' + NetLog.CALL_STARTED), last);
  assert.ok(last.includes('second call') && !last.includes('first call'));
  assert.ok(NetLog.lastCalls(log, 2).includes('first call') && !NetLog.lastCalls(log, 2).includes('before'));
  assert.equal(NetLog.lastCalls(log, 3), log);
  assert.equal(NetLog.lastCalls('', 1), '');
});

test('theReportSaysHowToReadTheTimes', () => {
  fresh();
  NetLog.event('link closed', '', 'ended by the server', '', '');
  const r = NetLog.report('Dictate & Delegate 0.1.1 for macOS', NetLog.read());
  assert.ok(r.startsWith('Network log · Dictate & Delegate 0.1.1 for macOS · copied 2026-10-29T20:15:03.123+01:00 · 1 entry\n'), r);
  assert.ok(r.includes('Times: local (Europe/Berlin, UTC+01:00), when each request started'), r);
  assert.ok(NetLog.report('x', '').endsWith('(no entries yet)\n'));
});

test('aNetworkChangeIsLoggedOnce', () => {
  fresh();
  NetLog.networkChanged('wifi (en0), v4+v6');
  NetLog.networkChanged('wifi (en0), v4+v6');
  NetLog.networkChanged('iPhone USB (en8), v4+v6');
  assert.deepEqual(lines().map((l) => l.split(' | ').slice(1).join(' | ')), ['network now | wifi (en0), v4+v6', 'network now | iPhone USB (en8), v4+v6']);
});

test('theMacsNetworkComesFromTheDefaultRoute', async () => {
  const ports = 'Hardware Port: Wi-Fi\nDevice: en0\nEthernet Address: aa\n\nHardware Port: iPhone USB\nDevice: en8\n\nHardware Port: USB 10/100/1000 LAN\nDevice: en7\n';
  assert.deepEqual(NetState.parsePorts(ports), { en0: 'Wi-Fi', en8: 'iPhone USB', en7: 'USB 10/100/1000 LAN' });
  assert.equal(NetState.parseRoute('   route to: default\ndestination: default\n  gateway: 192.168.1.1\n  interface: en0\n'), 'en0');
  const v4 = { address: '192.168.1.20', family: 'IPv4', internal: false };
  const v6 = { address: '2a02:8109::1', family: 'IPv6', internal: false };
  const link = { address: 'fe80::1', family: 'IPv6', internal: false };
  assert.equal(NetState.describe('en0', NetState.parsePorts(ports), { en0: [v4, v6, link] }), 'wifi (en0), v4+v6');
  assert.equal(NetState.describe('en7', NetState.parsePorts(ports), { en7: [v4, link] }), 'ethernet (en7), v4 only');
  assert.equal(NetState.describe('en8', NetState.parsePorts(ports), { en8: [v6] }), 'iPhone USB (en8), v6 only');
  assert.equal(NetState.describe('utun4', {}, { utun4: [v4] }), 'vpn (utun4), v4 only');
  assert.equal(NetState.describe('', {}, {}), 'offline');

  let route = 'interface: en0\n';
  const changes = [];
  const failures = [];
  // route without a default route exits 1 with "not in table"; 'busy' stands for route not
  // answering in time (execFile's timeout kills it).
  const exec = (cmd, args, opts, cb) =>
    setImmediate(() => {
      if (!cmd.endsWith('route')) return cb(null, ports, '');
      if (route === 'busy') return cb(Object.assign(new Error('Command failed: /sbin/route -n get default'), { killed: true }), '', '');
      return route ? cb(null, route, '') : cb(new Error('Command failed'), '', 'route: writing to routing socket: not in table');
    });
  const s = new NetState.NetState({ exec, interfaces: () => ({ en0: [v4, v6] }), onChange: (d) => changes.push(d), onFailed: (w) => failures.push(w) });
  assert.equal(s.describe(), '');
  await s.refresh();
  // When the route command fails or doesn't answer in time, that says nothing about the network: it stays online.
  route = 'busy';
  await s.refresh();
  assert.ok(!s.offline());
  assert.deepEqual(failures, ['route: Command failed: /sbin/route -n get default']);
  route = '';
  await s.refresh();
  await s.refresh();
  assert.deepEqual(changes, ['wifi (en0), v4+v6', 'offline']);

  // A call watches whether there's an internet connection: told on each change between the two.
  const told = [];
  const unwatch = s.watch((online) => told.push(online));
  assert.ok(s.offline());
  route = 'interface: en0\n';
  await s.refresh();
  assert.ok(!s.offline());
  route = '';
  await s.refresh();
  unwatch();
  route = 'interface: en0\n';
  await s.refresh();
  assert.deepEqual(told, [true, false]);
});
