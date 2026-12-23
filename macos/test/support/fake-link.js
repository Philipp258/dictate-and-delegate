'use strict';
// A small service at the other end of the link: the protocol, its mailbox, and faults on request.
// answer(frame, service) decides what becomes of a message; by default "Heard: …" and done.

const http = require('http');
const { WebSocketServer } = require('ws');

const KEY = 'test-key-0123456789';

async function fakeLink({ port = 0, key = KEY, name = 'Alfred', open = 'https://chat.example/1', accepts = ['files', 'report', 'data'], answer = null } = {}) {
  const items = [];
  let invites = 0;
  const s = {
    key,
    name,
    open,
    accepts,
    answer,
    box: 'box-1',
    /** Every frame that came, also a second time. */
    frames: [],
    /** The ones taken, once each. */
    taken: [],
    files: new Map(),
    hellos: [],
    pasts: [],
    connections: 0,
    ws: null,
    mute: false, // Takes everything in and says nothing, not even a pong.
    version: 1,
    fileStatus: 201,
    /** (frame) => "refuse" | "busy" | "cut before" | "cut after" | "ignore" | null */
    fault: () => null,
    say: (text, o = {}) => push({ t: 'say', to: null, call: null, text, at: Date.now(), ...o }),
    insert: (text, o = {}) => push({ t: 'insert', to: null, title: null, text, at: Date.now(), ...o }),
    done: (to) => push({ t: 'done', to, at: Date.now() }),
    failed: (to, why = 'it broke', again = true) => push({ t: 'failed', to, why, again, at: Date.now() }),
    /** A meeting's page: fetched by its file. pageStatus answers instead of the page while it isn't 200. */
    page: (meeting, html, open = null) => {
      const file = 'page-' + String(items.length + 1).padStart(8, '0');
      s.files.set(file, { type: 'text/html', data: Buffer.from(html) });
      push({ t: 'page', meeting, file, size: Buffer.byteLength(html), open, at: Date.now() });
      return file;
    },
    pageStatus: 200,
    fetched: [],
    state: (to, what, why = null) => put({ t: 'state', to, what, why }),
    cut: () => s.ws && s.ws.terminate(),
    of: (t) => s.taken.filter((f) => f.t === t),
    get n() {
      return items.length;
    },
    async down() {
      if (s.ws) s.ws.terminate();
      await new Promise((r) => server.close(r));
      server.closeAllConnections();
    },
    async up() {
      await listen(s.port);
    },
    async stop() {
      for (const c of wss.clients) c.terminate();
      server.closeAllConnections();
      if (server.listening) await new Promise((r) => server.close(r));
    },
  };

  const put = (m) => s.ws && s.ws.readyState === 1 && !s.mute && s.ws.send(JSON.stringify(m));
  const push = (m) => {
    const item = { n: items.length + 1, ...m };
    items.push(item);
    put(item);
    return item.n;
  };

  const take = (ws, f) => {
    s.frames.push(f);
    const fault = s.fault(f);
    if (fault === 'ignore') return;
    if (fault === 'cut before') return ws.terminate();
    if (fault === 'refuse' || fault === 'busy') return put({ t: 'refused', id: f.id, why: fault === 'busy' ? 'busy just now' : 'not like this', again: fault === 'busy' });
    const known = s.taken.some((x) => x.id === f.id);
    if (!known) s.taken.push(f);
    if (fault === 'cut after') return ws.terminate();
    put({ t: 'got', id: f.id });
    if (known || f.t !== 'said') return;
    if (s.answer) return s.answer(f, s);
    s.say('Heard: ' + f.text, { to: f.id, call: f.call });
    s.done(f.id);
  };

  /** Its key, or an invitation, which is worth nothing once the key it gave was used. */
  const allowed = (req) => {
    const key = (req.headers.authorization || '').replace(/^Bearer /, '');
    if (key === s.key) s.invitation = null;
    return key === s.key || (!!s.invitation && key === s.invitation);
  };
  const server = http.createServer((req, res) => {
    if (!allowed(req)) return res.writeHead(401).end();
    const m = /^(?:\/base)?\/v1\/files\/([\w-]{8,64})$/.exec(req.url);
    if (req.method === 'GET' && m) {
      s.fetched.push(m[1]);
      const f = s.files.get(m[1]);
      if (s.pageStatus !== 200 || !f) return res.writeHead(s.pageStatus !== 200 ? s.pageStatus : 404, { Location: '/elsewhere' }).end();
      return res.writeHead(200, { 'Content-Type': f.type }).end(f.data);
    }
    if (req.method !== 'PUT' || !m) return res.writeHead(404).end();
    const parts = [];
    req.on('data', (d) => parts.push(d));
    req.on('end', () => {
      if (s.fileStatus === 201) s.files.set(m[1], { type: req.headers['content-type'], data: Buffer.concat(parts) });
      res.writeHead(s.fileStatus).end();
    });
  });
  const wss = new WebSocketServer({ noServer: true, autoPong: false });
  server.on('upgrade', (req, socket, head) => {
    const no = (status) => socket.end(`HTTP/1.1 ${status} no\r\nContent-Length: 0\r\nConnection: close\r\n\r\n`);
    if (!allowed(req)) return no(401);
    const invited = req.headers.authorization === 'Bearer ' + s.invitation;
    if (!/^(\/base)?\/v1\/ws$/.test(req.url)) return no(404);
    wss.handleUpgrade(req, socket, head, (ws) => {
      s.connections++;
      ws.on('error', () => {});
      ws.on('ping', (d) => !s.mute && ws.pong(d));
      ws.once('message', (raw) => {
        const hello = JSON.parse(raw);
        s.hellos.push(hello);
        if (hello.v !== s.version) {
          ws.send(JSON.stringify({ t: 'refused', why: 'update the app', again: false }));
          return ws.close(4400);
        }
        if (s.mute) return;
        if (s.ws && s.ws.readyState === 1) s.ws.close(4409);
        s.ws = ws;
        ws.send(JSON.stringify({ t: 'welcome', v: 1, box: s.box, n: items.length, name: s.name, open: s.open, accepts: s.accepts, ...(invited && { key: s.key }) }));
        if (hello.box === s.box) for (const i of items.slice(hello.after)) ws.send(JSON.stringify(i));
        ws.on('message', (r) => {
          if (s.mute) return;
          const f = JSON.parse(r);
          if (f.t === 'past') return void s.pasts.push(f.n);
          take(ws, f);
        });
      });
    });
  });
  const listen = (p) => new Promise((r) => server.listen(p, '127.0.0.1', r));
  await listen(port);
  s.port = server.address().port;
  s.address = 'http://127.0.0.1:' + s.port;
  s.link = s.address + '/#' + key;
  /** A link that works once: the key it brings is a new one, and the one before is over. */
  s.invite = () => {
    s.key = 'given-key-' + ++invites + '-0123456789';
    s.invitation = 'invitation-' + invites + '-0123456789';
    return s.address + '/#' + s.invitation;
  };
  /** Another mailbox: the service lost its memory. */
  s.forget = () => {
    items.length = 0;
    s.box = 'box-' + (s.connections + 100);
  };
  return s;
}

module.exports = { fakeLink, KEY };
