'use strict';
// Port of Link.java. An assistant's link on this computer: the one link the user pasted (in the vault),
// the connection over it (link-client.js, its state in a file), and where what comes over it goes: into
// the chat that asked (ctx.hub), or, for notes from before there were chats, onto the note. The app knows
// nothing of what is behind it but the name it gives itself and the page it offers to open.
//
// Every function takes the app's ctx first (Java's Context) and the assistant, 0 or 1. bound(ctx) is the
// same with ctx filled in. What 1.2.0 had (one link, link.json and linkKey) is taken over at the first
// look at it, and left as it is, so 1.2.0 still finds it (takeOver).

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { tr, sleep, SerialQueue } = require('./util');
const netLog = require('./net-log');
const assistants = require('./assistants');
const flow = require('./note-flow');
const telemetry = require('./telemetry');
const { LinkClient, Address, Block, Refused, FileRefused, CALL, T, newId } = require('./link-client');
const { HistoryEntry } = require('./history-entry');

// These use the link too: looked up when they're needed.
const writer = () => require('./writer');
const outbox = () => require('./outbox');
const problems = () => require('./problems');

/** The vault's entry with the link, and the settings beside it, per assistant (assistants.key). */
const ADDRESS = 'linkAddress',
  HOST = 'linkHost',
  NAME = 'linkName',
  OPEN = 'linkOpen',
  ACCEPTS = 'linkAccepts',
  SINCE = 'linkSince';
/** Setting: when it was last asked something. */
const ASKED = 'linkAsked';
/** Setting: what 1.2.0 had is taken over (or there was nothing). */
const TAKEN_OVER = 'linkTakenOver';

/** Lowered by tests. */
const TIMES = {
  /** A message is waited for this long: without a connection, and in all. */
  GONE_MS: 8_000,
  WAIT_MS: 60_000,
  /** A picture holds its message back at most so long, and is tried so often while there is a connection. */
  PICTURE_MS: 45_000,
  PICTURE_TRIES: 3,
  /** Then its message says what it waits for. */
  SLOW_MS: 3_000,
  PICTURE_AGAIN_MS: 1_000,
  /** A recording of the screen is tried again so long after you sent it: as long as a message goes by itself (note-flow's AUTO_MS). */
  RECORDING_MS: 15 * 60_000,
  RECORDING_AGAIN_MS: [2_000, 5_000, 10_000, 20_000, 30_000],
  /** After a message the connection stays this long for its answer. */
  ANSWER_MS: 10 * 60_000,
  /** An answer that takes long is looked for this often, for this long; later it comes when you open the app. */
  VISIT_EVERY_MS: 15 * 60_000,
  VISIT_MS: 6 * 3600_000,
};

/** Per ctx: the links in use, and a line for what goes one after the other (a hold must not come after its own release). */
const APPS = new WeakMap();
function app(ctx) {
  if (!APPS.has(ctx)) APPS.set(ctx, { links: [], each: new SerialQueue(), looked: false });
  return APPS.get(ctx);
}

const chatOf = (request) => (/^(.{36})-\d+$/.exec(String(request || '')) || ['', ''])[1];
/** An ID that is the same for the same text (Java's UUID.nameUUIDFromBytes). */
function nameId(text) {
  const h = crypto.createHash('md5').update(text, 'utf8').digest();
  h[6] = (h[6] & 0x0f) | 0x30;
  h[8] = (h[8] & 0x3f) | 0x80;
  return h.toString('hex').replace(/^(.{8})(.{4})(.{4})(.{4})(.{12})$/, '$1-$2-$3-$4-$5');
}

const APP = { darwin: 'mac', win32: 'windows' }[process.platform] || 'linux';
const device = () => os.hostname().replace(/\.local$/, '');

const client = (ctx, address, disk, listener) => new LinkClient(address, APP, ctx.version || '', device(), disk, listener);

/** Vault entries that must be on the disk before anything relies on them; when they can't be, it's as before. */
async function store(ctx, name, value) {
  const before = ctx.vault.get(name);
  try {
    ctx.vault.set(name, value);
    if (ctx.vault.flush) await ctx.vault.flush();
  } catch (ex) {
    ctx.vault.set(name, before);
    throw ex;
  }
}

/** The other side doesn't take this picture. Any other status (a proxy before it, a service that restarts, too much at once) passes. */
const forGood = (ex) => ex instanceof FileRefused && [400, 403, 405, 413, 415, 422].includes(ex.status);

/** One try, given up when the time is over, also while it stands still. */
async function within(going, until, slow) {
  let end;
  const moment = setTimeout(slow, TIMES.SLOW_MS);
  try {
    await Promise.race([going, new Promise((_, no) => (end = setTimeout(() => no(new Error('it took too long')), Math.max(0, until - Date.now()))))]);
  } finally {
    clearTimeout(moment);
    clearTimeout(end);
  }
}

class Link {
  constructor(ctx, assistant, address) {
    this.ctx = ctx;
    this.assistant = assistant;
    const file = state(ctx, assistant);
    this.client = client(ctx, address, disk(file), this);
    if (this.client.broken === null) return;
    // Its state couldn't be read, so it begins anew: what had waited in it may be lost, and you hear of it.
    try {
      fs.renameSync(file, file + '.unreadable');
    } catch (ex) {
      netLog.event('link: unreadable state not kept', '', ex.code || ex.name, '', '');
    }
    const why = this.client.broken;
    setImmediate(() => {
      problems().linkStateLost(ctx, assistant);
      outbox().failure(ctx, 'link-state:' + assistant, 'call', "The link's stored state", why);
    });
  }

  // ---------------------------------------------------------------- the call

  /** Reading aloud is on: the assistant is told it's in a call. */
  call(id) {
    this.client.callStarted(id, Date.now());
  }

  /** It's over: told once, with what you didn't hear ([{ n, upTo }]). It goes by itself. */
  callEnded(id, at, missed) {
    this.client.callEnded(id, at, missed);
    this.client.hold('call over', 20_000);
    this.client.release(CALL);
    if (this.client.pending()) outbox().soon(this.ctx, 5_000);
  }

  /** Why the connection is gone, "" while it's there or only just went. */
  trouble() {
    if (!this.client.gone()) return '';
    return this.client.block() === Block.NONE ? words(this.client.why()) : why(this.client, host(this.ctx, this.assistant));
  }

  heard(n) {
    this.client.heard(n);
  }

  reading(n) {
    this.client.reading(n);
  }

  /** It's here to go by itself, or arrived since the app started. */
  has(request) {
    return this.client.has(request);
  }

  accepts(what) {
    return accepts(this.ctx, this.assistant, what);
  }

  // ---------------------------------------------------------------- what goes

  /**
   * Sends a note's message with what belongs to it, and waits until it's there. The same request ID again
   * is the same message. Resolves { files, failed: names }; throws Later or another error when it isn't there.
   */
  async send(request, ofCall, text, at, pasted, files) {
    const { client: c } = this;
    c.hold('send', TIMES.WAIT_MS * 3);
    try {
      const parts = pasted.map((p) => ({ kind: 'pasted', text: p }));
      const { named, failed } = await this.upload(request, files);
      parts.push(...failed.map(notPassedOn));
      c.said(request, ofCall ? 'call' : 'dictation', ofCall, text, at, [], parts, named, false);
      await this.there(request);
      return { files: named.length, failed };
    } finally {
      c.release('send');
    }
  }

  /**
   * A message of a chat with what belongs to it. It's kept until it's there and goes again by itself;
   * waits a while for that. lost: gets the names of pictures that didn't get through, and whether they were
   * refused there, before the words go without them. slow: once, when the words wait for a picture for more than a moment.
   * there: what recording() brought there, to go along.
   * Throws Later (ex.later) when it isn't there yet, and why when it isn't taken.
   */
  async turn(request, ofCall, text, at, missed, parts, pasted, files, lost = () => {}, slow = () => {}, there = []) {
    const { client: c, ctx } = this;
    c.hold('send', TIMES.WAIT_MS * 3);
    try {
      const all = [...parts, ...pasted.map((p) => ({ kind: 'pasted', text: p }))];
      const { named, failed, missing, refused } = await this.upload(request, files, slow);
      if (missing.length) lost(missing, false);
      if (refused.length) lost(refused, true);
      all.push(...failed.map(notPassedOn));
      c.hold('send', TIMES.WAIT_MS * 3); // A large file took a while.
      c.said(request, ofCall ? 'call' : 'dictation', ofCall, text, at, missed, all, [...there, ...named], true);
      await this.there(request);
      c.hold('answer', TIMES.ANSWER_MS);
    } finally {
      c.release('send');
      ctx.prefs.set(assistants.key(this.assistant, ASKED), Date.now());
      outbox().soon(ctx, c.pending() ? 60_000 : TIMES.VISIT_EVERY_MS);
    }
  }

  /**
   * Brings a recording of the screen there: { name, type, file, recording }. Returns it as its message names it. A network
   * that fails is tried again for RECORDING_MS; way(why): how far it is. Throws when it isn't taken, or never got there.
   */
  async recording(message, f, way = () => {}) {
    const { client: c } = this, id = 'f' + nameId(message + '/screen/' + f.name), size = fs.statSync(f.file).size, until = Date.now() + TIMES.RECORDING_MS;
    if (!this.accepts('recording')) throw new Error(tr("%1$s doesn't take screen recordings.", assistants.name(this.ctx, this.assistant)));
    try {
      for (let tries = 0; ; tries++) {
        c.hold('recording', TIMES.RECORDING_MS);
        let told = -1;
        try {
          await c.upload(id, f.file, f.type, (sent) => {
            const share = Math.min(99, Math.floor((sent * 100) / size));
            if (share - told < 5) return;
            told = share;
            way(tr('%1$d %% of the screen recording is there', share));
          });
          return { file: id, name: f.name, type: f.type, recording: f.recording };
        } catch (no) {
          if (forGood(no)) throw new Error(tr("The screen recording wasn't taken: HTTP %1$d", no.status));
          const wait = TIMES.RECORDING_AGAIN_MS[Math.min(tries, TIMES.RECORDING_AGAIN_MS.length - 1)];
          if (Date.now() + wait > until) throw no;
          way(tr("The screen recording didn't get through (%1$s). It is tried again.", no instanceof FileRefused ? 'HTTP ' + no.status : writer().friendly(no)));
          await sleep(wait);
        }
      }
    } finally {
      c.release('recording');
    }
  }

  async there(request) {
    try {
      await this.client.await(request, TIMES.GONE_MS, TIMES.WAIT_MS);
    } catch (no) {
      if (no instanceof Refused) this.client.back(request);
      throw no;
    }
  }

  /** A failure report, or the app's logs, for whoever looks after it. */
  async report(id, text, files = []) {
    const { client: c } = this;
    c.hold('send', TIMES.WAIT_MS * 3);
    try {
      const { named, failed } = await this.upload(id, files);
      c.report(id, text, named);
      await c.await(id, TIMES.GONE_MS, TIMES.WAIT_MS);
      return { files: named.length, failed };
    } finally {
      c.release('send');
    }
  }

  async data(envelope) {
    const id = newId();
    this.client.data(id, envelope);
    await this.client.await(id, TIMES.GONE_MS, TIMES.WAIT_MS);
  }

  /**
   * Uploads them: Binary (attachments.js), or { name, type, bytes } or { name, type, file }. Returns the
   * frame's list of them, and those that don't go, with why. A network that fails throws, except for a
   * picture: it holds back no words. While there is no connection the words can't go either, so it is
   * waited for; with one, a picture is tried PICTURE_TRIES times. After PICTURE_MS at the latest it is left out, and the
   * ones behind it aren't tried. missing, refused: the names of the pictures that don't go.
   */
  async upload(message, files, slow = () => {}) {
    const named = [],
      failed = [],
      missing = [],
      refused = [],
      picture = (f) => f.kind === 'image',
      until = Date.now() + TIMES.PICTURE_MS;
    let down = false,
      said = false;
    const once = () => {
      if (!said) slow();
      said = true;
    };
    if (!files.length) return { named, failed, missing, refused };
    if (!this.accepts('files')) return { named, missing, refused: files.filter(picture).map((f) => f.name), failed: files.map((f) => tr("%1$s (files aren't taken there)", f.name)) };
    for (const [i, f] of files.entries()) {
      // The same file of the same message has the same ID: sent again it's no second one.
      const id = 'f' + nameId(message + '/' + i + '/' + f.name),
        type = f.mimeType || f.type || 'application/octet-stream';
      try {
        for (let tries = 1; ; tries++)
          try {
            if (down && picture(f)) throw new Error('not tried');
            const going = this.client.upload(id, f.file || f.data || f.bytes, type);
            await (picture(f) ? within(going, until, once) : going);
            break;
          } catch (no) {
            if (!picture(f) || down || forGood(no)) throw no;
            if (!this.client.connected()) tries = 0;
            if (tries >= TIMES.PICTURE_TRIES || Date.now() > until) throw no;
            once();
            this.client.hold('send', TIMES.WAIT_MS * 3);
            await sleep(TIMES.PICTURE_AGAIN_MS);
            while (!this.client.connected() && Date.now() < until) await sleep(200);
          }
      } catch (no) {
        if (picture(f)) {
          const there = forGood(no);
          (there ? refused : missing).push(f.name);
          failed.push(f.name + (no instanceof FileRefused ? ' (HTTP ' + no.status + ')' : ' (the upload failed)'));
          down ||= !there;
          continue;
        }
        if (!(no instanceof FileRefused)) throw no;
        if (![413, 415, 422].includes(no.status)) throw new Error(tr("%1$s wasn't taken: HTTP %2$d", f.name, no.status));
        failed.push(f.name + ' (HTTP ' + no.status + ')');
        continue;
      }
      named.push({ file: id, name: f.fileName ? f.fileName() : f.name, type });
    }
    return { named, failed, missing, refused };
  }

  // ---------------------------------------------------------------- what comes (link-client.js' listener)

  async key(key) {
    const { ctx, assistant } = this;
    if (app(ctx).links[assistant] !== this) return false; // Replaced or forgotten meanwhile.
    const name = assistants.key(assistant, ADDRESS),
      a = Address.parse(ctx.vault.get(name));
    if (!a) return false;
    await store(ctx, name, a.base + '/#' + key);
    return true;
  }

  welcome(name, open, takes) {
    const { ctx, assistant } = this;
    const set = (k, v) => ctx.prefs.get(assistants.key(assistant, k), '') !== v && ctx.prefs.set(assistants.key(assistant, k), v);
    set(NAME, name);
    set(OPEN, open);
    set(ACCEPTS, takes.join(' '));
    if (outbox().waiting(ctx) || outbox().failuresWaiting(ctx) > 0) outbox().worked(ctx, assistant);
  }

  knows(request) {
    return !!this.ctx.hub && !!request && this.ctx.hub.knows(request);
  }

  sent(request, state, why) {
    this.ctx.hub.sent(chatOf(request), request, state, why);
  }

  connection(up) {
    if (this.ctx.hub) this.ctx.hub.connection(this.assistant, up ? '' : this.trouble());
    if (this.ctx.emit) this.ctx.emit('settings', 'link');
  }

  async say(n, to, ofCall, text, at) {
    if (to) telemetry.answered(to, at);
    if (!this.ctx.hub || !(await this.ctx.hub.came(this.assistant, n, to, ofCall, text, false, '', true))) netLog.event('link: an answer to nothing that is there', '', '', to, '');
  }

  async insert(n, to, title, text, at) {
    const { ctx, assistant } = this;
    if (to) telemetry.answered(to, at);
    if (this.knows(to)) return (await ctx.hub.came(assistant, n, to, '', text, true, title, false)) !== false;
    try {
      let onNote = false;
      if (to)
        writer().changeByRequest(ctx, to, (e) => {
          // The newest is on the message's note; another one before it becomes a note of its own.
          const earlier = Number(e.json.chiefReplyN) || n,
            has = e.json.chiefReply !== undefined;
          if (has && earlier > n) return;
          if (has && earlier < n) writer().save(ctx, this.received(earlier, e.json.chiefReplyTitle || '', e.json.chiefReply, Number(e.json.chiefReplyAt) || 0));
          Object.assign(e.json, { chiefReply: text, chiefReplyAt: at, chiefReplyN: n, chiefReplyTitle: title });
          onNote = true;
        });
      if (!onNote) writer().save(ctx, this.received(n, title, text, at));
    } catch (ex) {
      netLog.event('link: a text not stored', '', ex.code || ex.name, '', '');
      problems().textNotStored(ctx, assistant, writer().friendly(ex));
      return false;
    }
    return true;
  }

  /** A text that came as a note of its own; the same one again is the same note. */
  received(n, title, text, at) {
    const { ctx, assistant } = this;
    const e = HistoryEntry.create(nameId(host(ctx, assistant) + '/' + at + '/' + n), '', 0);
    Object.assign(e.json, { created: at > 0 ? at : Date.now(), status: 'complete', text, raw: text, original: text, received: title || tr('Text from %1$s', assistants.name(ctx, assistant)), assistant, chiefReplyN: n });
    return e;
  }

  done(to) {
    if (this.knows(to)) this.sent(to, 'ANSWERED', '');
  }

  /** Frames and pages of a meeting that 1.2.0 left: nothing waits for them any more. */
  meeting() {}
  page() {}

  failed(to, reason) {
    const { ctx, assistant } = this;
    telemetry.problem('chief:' + to, 'message', 'not answered');
    if (this.knows(to)) return this.sent(to, 'FAILED', reason);
    try {
      writer().changeByRequest(ctx, to, (e) => {
        const now = Date.now();
        flow.unanswered(e.json, assistant, reason, now);
        flow.event(e.json, now, 'no answer comes: ' + reason);
        problems().unanswered(ctx, e, reason);
      });
    } catch (ex) {
      netLog.event('link: a failure not noted', '', ex.code || ex.name, to, '');
    }
  }

  state(to, what, reason) {
    const away = reason || (what === 'waiting' ? tr('no answer') : ''); // With what is there: what went wrong with its screen recording.
    if (this.knows(to)) this.sent(to, 'THERE', away);
    else if (this.ctx.emit) this.ctx.emit('notes', ''); // Its note says that it waits.
  }

  arrived(said, made) {
    const { ctx, assistant } = this,
      { id } = said,
      now = Date.now();
    if (this.knows(id)) {
      telemetry.message({ assistant, noteId: chatOf(id), request: id, ms: now - made, waitedFrom: made, handsFree: !!said.call });
      return this.sent(id, 'THERE', '');
    }
    outbox().resolved(ctx, 'call:' + id);
    try {
      if (writer().changeByRequest(ctx, id, (e) => flow.sendDone(e.json, now))) return;
      const e = this.note(said, made);
      flow.sendDone(e.json, now);
      writer().save(ctx, e);
    } catch (ex) {
      netLog.event('link: a sent message not noted', '', ex.code || ex.name, id, '');
    }
  }

  stays(said, made, reason) {
    const { ctx, assistant } = this,
      { id } = said,
      now = Date.now();
    reason = reason || tr("it couldn't be sent for %1$d minutes", Math.round(T.FRESH_MS / 60_000));
    if (this.knows(id)) {
      this.sent(id, 'FAILED', reason);
      return true;
    }
    try {
      let kept = null;
      const change = (e) => {
        flow.notSent(e.json, assistant, reason, now);
        flow.event(e.json, now, 'not sent: ' + reason);
        kept = e;
      };
      if (!writer().changeByRequest(ctx, id, change)) {
        change(this.note(said, made));
        writer().save(ctx, kept);
      }
      problems().notSent(ctx, kept, reason);
    } catch (ex) {
      netLog.event("link: an unsent message couldn't become a note", '', ex.code || ex.name, id, '');
      return false;
    }
    return true;
  }

  /** A note for a message of a call that has none (the app was stopped before it was written). */
  note(said, made) {
    const e = HistoryEntry.create(crypto.randomUUID(), '', 0),
      { text } = said;
    Object.assign(e.json, { created: made, text, raw: text, original: text, status: 'complete', requests: 1, handsFree: true, call: said.call || '', route: 'chief', assistant: this.assistant, chiefRequest: said.id });
    return e;
  }
}

const notPassedOn = (f) => ({ kind: 'context', from: 'Dictate & Delegate', text: "Attached, but it couldn't be passed on: " + f });

// ------------------------------------------------------------------ setting it up

const pref = (ctx, a, name) => String(ctx.prefs.get(assistants.key(a, name), '') || '');

/** The host behind the link, "" without one. */
function host(ctx, a) {
  takeOver(ctx);
  return pref(ctx, a, HOST);
}

/** Is a link set up for this assistant? */
const ready = (ctx, a) => host(ctx, a) !== '';

/** The name the assistant gives itself, "" before it said so. */
const named = (ctx, a) => (ready(ctx, a) ? pref(ctx, a, NAME) : '');

/** Which link it is, "" without one: a new one from the same place is another (its side doesn't know what the old one began). */
function identity(ctx, a) {
  const at = host(ctx, a),
    since = pref(ctx, a, SINCE);
  return at && since ? at + '#' + since : at;
}

/** The page where the conversation can be read, "" without one. */
function open(ctx, a) {
  const page = pref(ctx, a, OPEN);
  return page.startsWith('https://') ? page : '';
}

const accepts = (ctx, a, what) => pref(ctx, a, ACCEPTS).split(' ').includes(what);

/** The assistant's link; null when none is set up. Throws when it's there but can't be used. */
function of(ctx, a) {
  const { links } = app(ctx);
  if (links[a]) return links[a];
  if (!ready(ctx, a)) return null;
  let address, reason = '–';
  try {
    address = Address.parse(ctx.vault.get(assistants.key(a, ADDRESS)));
  } catch (ex) {
    reason = ex.message;
  }
  if (!address) throw new Error(tr("The link couldn't be read from this computer's storage: %1$s. Paste it again under Assistants.", reason));
  return (links[a] = new Link(ctx, a, address));
}

/** The same; throws in plain words when none is set up. */
function need(ctx, a) {
  const l = of(ctx, a);
  if (!l) throw new Error(assistants.needsLink(ctx, a) ? tr('Your assistant needs a new link: paste it under Assistants.') : tr("%1$s isn't set up: see Assistants.", assistants.name(ctx, a)));
  return l;
}

/** The same for what can do without: null when there is none or it can't be used (logged). */
function quietly(ctx, a) {
  try {
    return of(ctx, a);
  } catch (ex) {
    netLog.event("link: can't be used", '', String(ex.message), '', '');
    return null;
  }
}

const inChat = (ctx, a) => {
  if (ctx.hub && ctx.hub.callWith && (typeof ctx.hub.callWith === 'function' ? ctx.hub.callWith() : ctx.hub.callWith) === a) throw new Error(tr('%1$s is in the chat going on. Stop it first.', assistants.name(ctx, a)));
};

/**
 * Tries a link and, when it works, uses it from now on; resolves the name behind it. Throws in plain
 * words what doesn't work; then everything stays as it was. The same link asked for twice at once (a
 * second click) is tried once: an invitation works only once.
 */
function connect(ctx, a, pasted) {
  const s = app(ctx),
    what = a + ' ' + String(pasted || '').trim();
  if (s.connecting && s.connecting.what === what) return s.connecting.done;
  const before = s.connecting ? s.connecting.done.catch(() => {}) : Promise.resolve();
  const mine = { what, done: before.then(() => connectNow(ctx, a, pasted)) };
  s.connecting = mine;
  const over = () => s.connecting === mine && (s.connecting = null);
  mine.done.then(over, over);
  return mine.done;
}

async function connectNow(ctx, a, pasted) {
  const to = Address.parse(pasted);
  if (!to) throw new Error(tr("That isn't a complete link: it starts with https:// and has a # and a key at the end."));
  if (!to.safe()) throw new Error(tr('Only https:// works, except for an address on this device.'));
  const { vault, prefs } = ctx,
    link = String(to),
    k = (name) => assistants.key(a, name);
  for (const other of assistants.ready(ctx)) if (other !== a && link === vault.get(assistants.key(other, ADDRESS))) throw new Error(tr('%1$s uses this link already. Ask for one of its own.', assistants.name(ctx, other)));
  if (ready(ctx, a) && link === vault.get(k(ADDRESS))) return test(ctx, a);
  inChat(ctx, a);
  let key = to.key,
    said = null;
  const quiet = () => {};
  const trial = client(ctx, to, { load: () => '', save: quiet }, {
    key: (x) => ((key = x), true),
    welcome: (name, page, takes) => (said = { name, page, takes }),
    connection: quiet, say: quiet, insert: () => true, done: quiet, failed: quiet, state: quiet, arrived: quiet, stays: () => true, meeting: quiet, page: quiet,
  });
  try {
    trial.hold('test', 60_000);
    await check(trial, to.host(), true);
  } finally {
    trial.stop();
  }
  inChat(ctx, a); // It took a moment.
  await letGo(ctx, a);
  await store(ctx, k(ADDRESS), to.base + '/#' + key);
  for (const [name, v] of [[NAME, said.name], [OPEN, said.page], [ACCEPTS, said.takes.join(' ')], [SINCE, newId()], [HOST, to.host()]]) prefs.set(k(name), v);
  if (a === 0) prefs.set(TAKEN_OVER, true);
  assistants.linkSettled(ctx, a);
  // An invitation is worthless once the key that came for it was used: that's now.
  if (key !== to.key) need(ctx, a).client.hold('new key', 20_000);
  telemetry.connected();
  outbox().worked(ctx, a);
  if (ctx.emit) ctx.emit('settings', 'link');
  return assistants.name(ctx, a);
}

/** Tries the link that is set up; resolves the name behind it. */
async function test(ctx, a) {
  const l = need(ctx, a);
  l.client.hold('test', 60_000);
  try {
    await check(l.client, host(ctx, a), false);
  } finally {
    l.client.release('test');
  }
  return assistants.name(ctx, a);
}

/** Waits until it's connected; throws why it isn't. */
async function check(c, at, pasted) {
  const until = Date.now() + 20_000;
  while (!c.connected()) {
    if (Date.now() > until || c.block() !== Block.NONE || c.gone()) {
      if (pasted && c.block() === Block.KEY) throw new Error(tr("%1$s doesn't accept this link. A link works only once, and only for a day: ask for a new one.", at));
      throw new Error(why(c, at));
    }
    await sleep(50);
  }
}

/** Why there is no connection, in plain words. */
function why(c, at) {
  switch (c.block()) {
    case Block.KEY:
      return tr("%1$s doesn't accept this link. It may have been taken back: ask for a new one.", at);
    case Block.VERSION:
      return tr('%1$s needs another version of the app: %2$s', at, c.why());
    case Block.REPLACED:
      return tr('Another device or app uses this link now.');
    case Block.NOT_IT:
      return tr("%1$s can't be reached: %2$s", at, tr('something else answers there (%1$s)', c.why()));
    default:
      return tr("%1$s can't be reached: %2$s", at, words(c.why()));
  }
}

/** The client's own reasons, in the user's language; others as they are. */
function words(reason) {
  switch (reason) {
    case '':
    case 'no answer':
      return tr('no answer');
    case 'address not found':
      return tr("its address wasn't found");
    case 'connection refused':
      return tr('nothing answers at its address');
    case 'HTTP 401':
      return tr("the link isn't accepted any more, a new one is needed");
    default:
      return /^HTTP \d+$/.test(reason) ? tr('something else answers there (%1$s)', reason) : tr(reason.replace(/%/g, '%%'));
  }
}

/** The link is used no more: what hasn't arrived becomes notes first. Throws when that isn't possible. */
async function forget(ctx, a) {
  inChat(ctx, a);
  await letGo(ctx, a);
  ctx.vault.remove(assistants.key(a, ADDRESS));
  for (const k of [HOST, NAME, OPEN, ACCEPTS, SINCE]) ctx.prefs.remove(assistants.key(a, k));
  if (a === 0) {
    // What 1.2.0 knows of it too: forgotten is forgotten.
    ctx.prefs.set(TAKEN_OVER, true);
    ctx.vault.remove('linkKey');
    if (ctx.files.link) fs.rmSync(ctx.files.link, { force: true });
  }
  outbox().forget(ctx, a);
  if (ctx.emit) ctx.emit('settings', 'link');
}

/** Everything on this computer is deleted: the link too, with what it hadn't sent. */
function drop(ctx, a) {
  const { links } = app(ctx);
  if (links[a]) links[a].client.stop();
  links[a] = null;
  fs.rmSync(state(ctx, a), { force: true });
  ctx.vault.remove(assistants.key(a, ADDRESS));
}

/** Its message went out, but whether it arrived isn't known: it may be there already. */
function mayBeThere(ctx, a, request) {
  const l = request ? quietly(ctx, a) : null;
  return !!l && l.client.mayBeThere(request);
}

/** You let a note go: its message isn't sent any more. */
function take(ctx, a, request) {
  if (!request) return;
  setImmediate(() => {
    const l = quietly(ctx, a);
    if (l) l.client.take(request);
  });
}

async function letGo(ctx, a) {
  const l = quietly(ctx, a);
  if (l) {
    if (!(await l.client.giveUp(tr('its link was changed before it went'), tr('its link was changed before the answer came')))) throw new Error(tr("What hasn't been sent yet couldn't be kept as recordings. Check available storage, then retry."));
    l.client.stop();
  }
  app(ctx).links[a] = null;
  fs.rmSync(state(ctx, a), { force: true });
}

const state = (ctx, a) => path.join(ctx.files.data, 'link-' + a + '.json');

function disk(file) {
  return {
    load() {
      let text;
      try {
        text = fs.readFileSync(file, 'utf8');
      } catch (ex) {
        if (ex.code === 'ENOENT') return '';
        throw ex;
      }
      return text || 'empty'; // There but empty is no first start: it was lost (LinkClient.broken).
    },
    save(text, hard) {
      const temp = file + '.tmp',
        fd = fs.openSync(temp, 'w', 0o600);
      try {
        fs.writeFileSync(fd, text);
        if (hard) fs.fsyncSync(fd);
      } finally {
        fs.closeSync(fd);
      }
      fs.renameSync(temp, file);
    },
  };
}

// ------------------------------------------------------------------ what 1.2.0 had

/**
 * Its one link (link.json, its key in the vault) goes on as the first assistant's: the same address, the
 * same place in the mailbox, what was on its way and awaited. Its own files stay, for whoever goes back.
 */
function takeOver(ctx) {
  const s = app(ctx);
  if (s.looked) return;
  s.looked = true;
  const { prefs, vault } = ctx;
  if (prefs.get(TAKEN_OVER, false) === true) return;
  const done = () => prefs.set(TAKEN_OVER, true);
  const failed = (ex) => {
    if (ctx.log) ctx.log("link: 1.2.0's couldn't be taken over: " + ex.message);
    setImmediate(() => problems().linkNotTaken(ctx, writer().friendly(ex)));
  };
  try {
    const old = readOld(ctx.files.link);
    if (!old || !old.address) return done();
    const key = vault.get('linkKey');
    if (!key) return done(); // Forgotten, or never connected.
    const address = Address.parse(old.address + '/#' + key);
    if (!address) return done();
    const file = state(ctx, 0);
    if (!fs.existsSync(file)) disk(file).save(JSON.stringify(oldState(old)), true);
    const already = vault.get(ADDRESS);
    if (!already) vault.set(ADDRESS, String(address));
    for (const [k, v] of [[NAME, old.name], [OPEN, old.open], [ACCEPTS, (old.accepts || []).join(' ')], [SINCE, old.mark], [HOST, address.host()]]) prefs.set(k, String(v || ''));
    // Done only once its key is on the disk: until then the next start does it again.
    Promise.resolve(vault.flush ? vault.flush() : undefined).then(done).catch(failed);
  } catch (ex) {
    failed(ex);
  }
}

function readOld(file) {
  if (!file) return null;
  let text;
  try {
    text = fs.readFileSync(file, 'utf8');
  } catch (ex) {
    if (ex.code === 'ENOENT') return null;
    throw ex;
  }
  return JSON.parse(text).link || null;
}

/** What link-client.js reads, from what 1.2.0 kept. */
function oldState(old) {
  const awaited = Object.entries(old.awaited || {}),
    calls = Object.entries(old.calls || {}),
    after = Number(old.after) || 0;
  return {
    box: old.box || '',
    after,
    seen: after,
    unkept: [],
    call: '',
    // Those it was closed in: their end is told now.
    ending: calls.map(([id]) => id),
    frames: (old.queue || []).filter((q) => q && q.frame && q.frame.id).map((q) => ({ f: q.frame, made: Number(q.at) || Date.now(), went: true })),
    open: Object.fromEntries(awaited.map(([id, x]) => [id, Number(x.at) || Date.now()])),
    waits: Object.fromEntries(awaited.filter(([, x]) => x.waits).map(([id, x]) => [id, String(x.waits)])),
    answered: [],
    says: calls.flatMap(([call, c]) => (c.says || []).map((n) => ({ n, call, upTo: null }))),
  };
}

// ------------------------------------------------------------------ who needs the connection

/** One after the other, in order. */
function each(ctx, what) {
  void app(ctx).each.run(() => {
    for (const a of assistants.all()) {
      const l = quietly(ctx, a);
      if (l) what(l);
    }
  }).catch((ex) => netLog.event('link: went wrong', '', String(ex.message), '', ''));
}

/** A recording starts: connected by the time it's over. Never waits. */
const warm = (ctx) => each(ctx, (l) => l.client.hold('recording', 0));

/** It ended: held on while it's written down. */
const cool = (ctx) => each(ctx, (l) => l.client.hold('recording', 2 * 60_000));

/** A window is opened: a look, if an answer is still missing. */
function look(ctx) {
  settle(ctx);
  each(ctx, (l) => {
    if (l.client.awaits() || l.client.pending()) l.client.hold('look', 60_000);
  });
}

/** At the app's start (ctx.hub is there): a call it was stopped in is over, and what it left goes. */
function started(ctx) {
  each(ctx, (l) => l.client.callLost());
  look(ctx);
  if (pending(ctx)) outbox().soon(ctx, 5_000);
}

/**
 * A note says that its message goes by itself, but no link has it any more (the app was stopped in
 * between, its state is gone, or its note couldn't be changed): it's in your hands.
 */
function settle(ctx) {
  void app(ctx).each.run(() => {
    const now = Date.now();
    for (const e of writer().recent(ctx)) {
      if (e.json.chiefWaits === undefined) continue;
      const a = flow.assistant(e.json),
        request = String(e.json.chiefRequest || ''),
        reason = tr("it isn't known whether it arrived"),
        l = quietly(ctx, a);
      if (l && l.client.has(request)) continue;
      try {
        let mine = false;
        writer().update(ctx, e.id(), (x) => {
          if (x.json.chiefWaits === undefined) return;
          mine = true;
          flow.notSent(x.json, a, reason, now);
          flow.event(x.json, now, 'not sent: no link has it any more');
        });
        if (mine) problems().notSent(ctx, e, reason);
      } catch (ex) {
        netLog.event('link: a note not settled', '', ex.code || ex.name, request, '');
      }
    }
  });
}

/** The network is another one now, or the computer woke up. */
function networkChanged(ctx) {
  for (const l of app(ctx).links) if (l) l.client.networkChanged();
}

/** The app quits: the connections end; what hadn't gone is on the disk. */
function stop(ctx) {
  const s = app(ctx);
  for (const l of s.links)
    if (l) {
      l.client.writeNow();
      l.client.stop();
    }
  s.links = [];
}

/** Why the answer to a sent message waits (the assistant can't be reached, or pauses at a usage limit); "" when it doesn't. */
function waits(ctx, a, request) {
  const l = request ? quietly(ctx, a) : null,
    reason = l ? l.client.waits(request) : null;
  return reason === null ? '' : reason || tr('no answer');
}

const links = (ctx) => assistants.all().map((a) => quietly(ctx, a)).filter(Boolean);

/** Something kept by a link hasn't arrived yet. The outbox looks after it. */
const pending = (ctx) => links(ctx).some((l) => l.client.pending());

/** The same for one assistant: Disconnect would leave it unsent. */
function unsent(ctx, a) {
  const l = quietly(ctx, a);
  return !!l && l.client.pending();
}

/** How long the newest of it has waited, ms. */
const waiting = (ctx) => links(ctx).filter((l) => l.client.pending()).reduce((least, l) => Math.min(least, l.client.waiting()), Infinity) % Infinity || 0;

/** The line in Settings: "Connected to …" only while it is; else what is wrong, or just where it leads. */
function line(ctx, a) {
  const l = quietly(ctx, a);
  if (l && l.client.connected()) return tr('Connected to %1$s', assistants.name(ctx, a));
  if (l && l.client.gone()) return l.trouble();
  return assistants.name(ctx, a) + ' · ' + host(ctx, a);
}

async function flush(ctx) {
  for (const l of links(ctx)) if (l.client.pending()) await l.client.flush(20_000);
}

function awaited(ctx, l) {
  const ago = Date.now() - (Number(ctx.prefs.get(assistants.key(l.assistant, ASKED), 0)) || 0);
  return l.client.awaits() && ago >= 0 && ago < TIMES.VISIT_MS;
}

const visits = (ctx) => links(ctx).some((l) => awaited(ctx, l));

/** In the background: connected for a moment, so an answer that waits there comes. Takes up to 25 s. */
async function visit(ctx) {
  for (const l of links(ctx)) {
    if (!awaited(ctx, l) || l.client.connected()) continue;
    l.client.hold('visit', 30_000);
    try {
      for (let i = 0; i < 100 && !l.client.connected(); i++) await sleep(200);
      if (l.client.connected()) await sleep(3_000);
    } finally {
      l.client.release('visit');
    }
  }
}

/** You took a text (inserted, copied or opened it): told once. */
function took(ctx, e) {
  const n = Number(e.json.chiefReplyN) || 0;
  if (n <= 0 || e.json.chiefReplyTaken === true) return;
  setImmediate(() => {
    const l = quietly(ctx, assistants.of(e.json));
    if (!l) return;
    try {
      let first = false;
      writer().update(ctx, e.id(), (x) => {
        first = x.json.chiefReplyTaken !== true && Number(x.json.chiefReplyN) === n;
        x.json.chiefReplyTaken = true;
      });
      if (first) l.client.heard(n);
    } catch {
      /* Deleted meanwhile. */
    }
  });
}

const API = { need, quietly, of, ready, named, host, identity, open, accepts, connect, test, forget, drop, mayBeThere, take, takeOver, warm, cool, look, started, settle, networkChanged, stop, waits, pending, unsent, waiting, line, flush, visits, visit, took };

/** The same functions with ctx filled in: links.need(a), links.connect(a, pasted)… */
const bound = (ctx) => Object.fromEntries(Object.entries(API).map(([name, fn]) => [name, (...args) => fn(ctx, ...args)]));

module.exports = {
  ...API,
  bound,
  words,
  nameId,
  chatOf,
  ADDRESS,
  TIMES,
};
