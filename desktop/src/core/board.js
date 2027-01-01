'use strict';
// What one window shows of a chat, and what a click in it does: the small window over other apps
// (Android's ChatPanel) and the right side of the app's own window (ChatActivity). No Electron and no
// DOM in here: state() is plain data the window draws, act() what comes back from it.
//
// shell: { copy(text), insert(text, earlier) → { ok, say, inserted }, start({ assistant, goOn, aloud }),
//   computerSound(on), open(id): in the app's window, attached() → [{ id, name }], detach(id),
//   pasteCopied(), chooseFiles(), autoInsert(), asBar(want): whether the small window is a bar; with want it is kept,
//   screen(on): records the screen, screenStarts(): it is about to,
//   keys() → { stop, send, insert }, serviceName(service) }

const { EventEmitter } = require('events');
const { NOBODY, BUILT_IN, YOU, HEARD } = require('./chat');
const screenRecordings = require('./screen-recordings');
const { Places, SAID, saying } = require('./places');
const { row, withWhom, how, translating, every, EVERY, COLORS } = require('./chat-row');
const talkAccess = require('./talk-access');
const { tr } = require('./util');

/** Nothing goes on any more: the small window goes by itself after this long without a touch, later while an answer is awaited. */
const IDLE_MS = 60_000, WAIT_MS = 5 * 60_000, INSERTED_MS = 8_000;
/** Insert waits this long for the final text, then takes the live one. */
const FINAL_MS = 4000;

const person = (i) => i.who === 'ME' || i.who === 'OTHER';
const sentence = (why) => require('./places').sentence(why);

/** Without a word because there was none: not when writing it down or saving it failed. */
function heardNothing(s) {
  const status = (s.entry && s.entry.json.status) || '';
  return status === 'no speech' || !s.problem;
}

const isReady = (i) => ({ text: i.title ? tr('%1$s is ready. Show it', i.title) : tr('A text is ready. Show it'), color: COLORS.YOU, act: 'version', arg: i.id });

/** The bar tells for this long that another service writes than the chosen one, or that a stretch has no live text; then the line is free again. */
const INSTEAD_MS = 6000;

class Board extends EventEmitter {
  constructor({ hub, shell, over = false, now = () => Date.now() }) {
    super();
    this.hub = hub;
    this.shell = shell;
    this.over = over;
    this.clock = now;
    this.places = new Places({ hub, over });
    this.id = '';
    this.reset();
    this.expanded = false;
    /** wantsBar: you chose the bar for this chat. talk: an assistant is in the chat, or was at Stop. The bar needs both. */
    this.wantsBar = this.talk = false;
    /** Another service writes than the chosen one, and since when. */
    this.instead = { text: '', at: 0 };
    /** The stretch without live text the bar told last, and since when. */
    this.missed = { key: '', at: 0 };
    this.sent = new Map();
    this.timers = new Set();
    // A picture of this chat that didn't get through.
    hub.on('told', ({ id, text, bad }) => id === this.id && this.say(text, bad, 'attach'));
  }

  reset() {
    this.message = null; // { text, bad, until }
    this.inserting = false;
    this.inserted = null;
    this.letGo = false;
    /** The shortcut for Insert was pressed while it recorded: Stop, then Insert. */
    this.insertWhenStopped = false;
    this.picker = '';
    this.had = '';
    this.wasLive = false;
    this.touched = this.clock();
  }

  /** The chat it shows, "" none. */
  show(id) {
    if (id === this.id) return;
    if (this.id) this.hub.seenNow.delete(this.id);
    this.id = id;
    this.reset();
    this.places.newest();
    if (this.over) this.expanded = false;
    const s = this.over && id ? this.hub.of(id) : null;
    this.wantsBar = !!s && !!s.view && this.shell.asBar();
    this.talk = false;
    this.missed = { key: '', at: 0 };
    this.sent.clear();
    this.emit('change');
  }

  /** The window was loaded (again): it has nothing yet. */
  fresh() {
    this.sent.clear();
  }

  later(ms, fn) {
    const t = setTimeout(() => {
      this.timers.delete(t);
      this.hub.run(fn);
    }, ms);
    this.timers.add(t);
    if (t.unref) t.unref();
  }

  end() {
    for (const t of this.timers) clearTimeout(t);
    if (this.id) this.hub.seenNow.delete(this.id);
  }

  touch() {
    this.touched = this.clock();
  }

  looks() {
    const h = this.hub;
    return { offered: () => h.offered(), robot: (a) => h.robot(a), name: (a) => h.name(a) };
  }

  /** What it was made from is gone (deleted), or there is no chat: null. visible: somebody can see it, so what came is seen. */
  state({ visible = true } = {}) {
    const s = this.id ? this.hub.of(this.id) : null;
    if (!s) return null;
    this.news(s);
    if (visible) this.hub.seenNow.add(this.id);
    else this.hub.seenNow.delete(this.id);
    if (this.wasLive && !s.view) this.stopped(s);
    this.wasLive = !!s.view;
    if (s.view) this.letGo = false;
    if (this.inserting && !s.view && !s.writing) this.insertNow(s);
    const places = this.places.show(s, this.hint(s));
    const attached = this.shell.attached();
    const keys = this.shell.keys();
    // Only an assistant's answers can do without the text.
    if (s.view) this.talk = s.view.assistant !== NOBODY;
    else if (!this.talk) this.wantsBar = false; // Its text is in view: it stays there when an assistant gets it.
    const bar = this.wantsBar && this.talk;
    const host = { over: this.over, wide: true, expanded: this.expanded, bar: bar ? this.standing(s) : null, text: !!places.sheet, inserting: this.inserting, letGo: this.letGo, attached: attached.length, screen: s.screen, screenStarts: !!(this.shell.screenStarts && this.shell.screenStarts()), keys };
    const out = {
      id: s.id,
      live: !!s.view,
      writing: s.writing,
      level: s.level || 0,
      row: row(s, host, this.looks()),
      places,
      picker: this.pick(s, attached),
      strip: this.strip(s.screen),
      expanded: this.expanded,
      bar,
    };
    if (this.over) {
      out.line = bar ? null : this.line(s, places);
      if (visible && !bar) this.saw(s);
    } else {
      Object.assign(out, this.head(s));
      if (visible && this.unseen(s)) this.hub.seen(s.id, ...Object.values(this.places.seen(s)));
    }
    // One bubble of a long chat grows, the others stand there already: only what changed goes to the window.
    for (const part of [places.sheet, places.chat]) if (part) part.rows = part.rows.map((r) => this.once(r));
    return out;
  }

  /** The recording of the screen that waits for you: Delete or Send, nothing else. */
  strip(r) {
    if (!r || !r.there || r.going) return null;
    const h = this.hub, one = r.to.length === 1 ? h.name(r.to[0]) : '', note = !r.to.length ? tr('No connected assistant takes screen recordings. It stays here.') : r.failed ? tr('not sent') : r.why;
    return { id: r.id, text: screenRecordings.title(r), note, send: !r.to.length ? '' : r.sending ? tr('Sending…') : one && r.named ? tr('Send to %1$s', one) : tr('Send'), sending: r.sending, title: one ? tr('Send it to %1$s, with what you said', one) : tr('Send it, with what you said'), choose: this.choosing === r.id && r.to.length > 1 && !r.sending ? r.to.map((a) => ({ a, name: h.name(a), title: tr('Send to %1$s', h.name(a)) })) : null };
  }

  once(r) {
    const as = JSON.stringify(r);
    if (this.sent.get(r.key) === as) return r.key;
    this.sent.set(r.key, as);
    return r;
  }

  unseen(s) {
    const { texts, talk } = this.places.seen(s);
    return s.chat.items.some((i) => i.fresh && (i.insert ? texts : talk));
  }

  /** In the small one, folded, only what stands there is seen. */
  saw(s) {
    if (!this.unseen(s)) return;
    const { texts, talk } = this.places.seen(s);
    this.hub.seen(s.id, texts, talk);
  }

  /** An answer, the final text or a failure came: from then on there is time to read it. */
  news(s) {
    let has = s.id + s.writing;
    for (const i of s.chat.items)
      if (i.who === 'ASSISTANT') has += ` ${i.id}.${i.text.length}`;
      else if (i.sent === 'FAILED') has += ' !' + i.request;
    if (this.had !== has) this.touch();
    this.had = has;
  }

  hint(s) {
    if (s.view) {
      if (!s.heard) return tr('Opening the microphone…');
      if (s.view.line === 'CONNECTING') return tr("Connecting… it's recording already.");
      return this.over ? tr("Say something. It's written down here.") : tr("Say something. It's written down here.\n\nClick a robot to have it do something with what you say: it gets it when you click Send or Stop.");
    }
    return s.writing ? tr('Writing it down…') : s.entry && s.entry.json.status === 'audio discarded' ? tr('You discarded the audio; nothing was written down or sent.') : heardNothing(s) ? tr('No speech recognized.') : tr('No text yet');
  }

  // ---------------------------------------------------------------- the app's window: above the chat

  head(s) {
    const v = s.view, kind = this.hub.kind(s), said = how(s, this.looks(), this.hub.sendWords(), this.shell.keys().send, this.by(s));
    let wrong = s.writing ? (s.waits ? tr('Trying again: %1$s', s.waits) : '') : s.problem || s.instead || '';
    let again = s.again && !s.writing;
    if (this.message && this.message.bad) {
      wrong = this.message.text;
      again = false;
    }
    return {
      kind,
      title: v ? kind : title(s.chat, s.entry) || kind,
      under: v ? said || this.translating(s) || tr('Written down by %1$s', this.shell.serviceName(s.writes)) : '',
      created: v || !s.entry ? 0 : s.entry.created(),
      ms: s.recordedMs,
      toast: this.message && !this.message.bad ? this.message.text : '',
      problem: wrong ? { text: wrong, again } : null,
      with: withWhom(s.chat),
    };
  }

  // ---------------------------------------------------------------- the small window: the one line about how it stands

  line(s, places) {
    const h = this.hub, muted = 'muted', wrong = this.wrong(s);
    if (wrong) return wrong;
    const { ready, answered } = this.came(s), awaited = s.chat.awaited();
    if (ready && !places.sheet) return isReady(ready);
    if (!s.view && awaited) {
      const l = this.places.state(s, awaited);
      if (l) return l.color === 'bad' ? { ...l, text: tr('%1$s Click to try again.', l.text) } : l;
    }
    if (places.note) return places.note;
    if (answered && places.sheet) return { text: tr('%1$s answered. Show it', h.name(answered)), color: h.robot(answered.number).color, act: 'toChat' };
    const said = (!(s.view && s.view.sending) && s.instead) || how(s, this.looks(), h.sendWords(), this.shell.keys().send, this.by(s));
    if (said) return { text: said, color: muted };
    const translates = this.translating(s);
    return translates ? { text: translates, color: muted } : null;
  }

  /** What translates: the live service itself, or the text model beside it. */
  by(s) {
    return s.writes === talkAccess.SONIOX ? talkAccess.title(s.writes) : s.writes ? 'Qwen' : '';
  }

  /** Which services translate, and between which languages. */
  translating(s) {
    return translating(s, s.writes ? talkAccess.title(s.writes) : '', s.writes === talkAccess.SONIOX ? '' : 'Qwen');
  }

  /** What went wrong, or what was just done; null nothing. */
  wrong(s) {
    const h = this.hub;
    if (this.message) return { text: this.message.text, color: this.message.bad ? 'bad' : COLORS.TRANSLATION, ...(this.message.act ? { act: this.message.act } : {}) };
    let wrong = s.problem;
    if (!wrong && s.writing && s.waits) wrong = tr('Trying again: %1$s', s.waits);
    if (wrong) return { text: wrong, color: 'bad', act: s.again ? 'tryAgain' : 'open' };
    const awaited = s.chat.awaited();
    // A message that failed is told also while you go on talking.
    if (s.view && awaited && awaited.sent === 'FAILED') return { text: tr('%1$s: %2$s Click to try again.', h.name(awaited.handedTo), sentence(awaited.why)), color: 'bad', act: 'sendAgain', arg: awaited.request };
    return null;
  }

  /** What came that you haven't seen: the last text, the last answer. */
  came(s) {
    let ready = null, answered = null;
    for (const i of s.chat.items)
      if (i.who === 'ASSISTANT' && i.fresh)
        if (i.insert) ready = i;
        else answered = i;
    return { ready, answered };
  }

  /** For the bar: the words you are saying, else how it stands. An answer never stands there. */
  standing(s) {
    const h = this.hub, v = s.view, muted = (text) => ({ text, color: 'muted' }), wrong = this.wrong(s);
    // Where there is nothing to try again a click brings the text back, not the whole app over what you look at.
    if (wrong) return wrong.act === 'open' ? { text: wrong.text, color: wrong.color } : wrong;
    // What happens now, then what waits for you, then that nothing does.
    if (v && v.phase !== 'RECORDING') return muted(tr('Writing down the last words…'));
    if (v && v.sending) return muted(tr('Sending…'));
    if ((s.instead || '') !== this.instead.text) this.instead = { text: s.instead || '', at: this.clock() };
    if (this.instead.text && this.clock() - this.instead.at < INSTEAD_MS) return muted(this.instead.text);
    const words = v ? saying(s) : '';
    if (words) return { text: words, color: '', end: true };
    if (v && v.speaking) return muted(tr('Reading aloud'));
    if (v && (!s.heard || v.line === 'CONNECTING')) return muted(this.hint(s));
    const { ready } = this.came(s), answered = s.chat.items.filter((i) => i.who === 'ASSISTANT' && i.fresh && !i.insert && i.heard !== HEARD).pop();
    // What came last stands first; a failure older than that waits until you have seen it.
    const newest = Math.max(-1, ...[ready, answered].map((i) => (i ? s.chat.index(i.id) : -1)));
    const awaited = s.chat.awaited(), failed = s.chat.items.filter((i) => person(i) && i.sent === 'FAILED').pop();
    if (awaited || (failed && s.chat.index(failed.id) > newest)) {
      const { text, color, act, arg } = this.places.state(s, awaited || failed);
      return color === 'bad' ? { text: tr('%1$s Click to try again.', text), color, act, arg } : muted(text);
    }
    const gap = s.chat.items.filter((i) => i.who === 'GAP').pop(), rest = gap && this.places.gap(s, gap);
    // A stretch without text is named for a moment, and after Stop once more, then for as long as nothing else waits for you.
    const key = gap ? gap.id + (v ? '' : ' stopped') : '';
    if (gap && this.missed.key !== key && (!v || newest < 0)) {
      this.missed = { key, at: this.clock() };
      this.later(INSTEAD_MS + 50, () => this.emit('change')); // After Stop nothing else draws it anew.
    }
    const named = !!gap && this.missed.key === key && this.clock() - this.missed.at < INSTEAD_MS;
    if (!v && gap && (named || newest < 0)) return rest.again ? { text: tr('%1$s Click to try again.', sentence(rest.text)), color: 'bad', act: 'again', arg: gap.id } : muted(rest.text);
    if (ready) return isReady(ready);
    if (answered) return { text: tr('%1$s answered. Show it', h.name(answered)), color: h.robot(answered.number).color, act: 'toChat' };
    if (!v) return muted(s.chat.anyWords() ? tr("Stopped. It's in the history.") : this.hint(s));
    if (named) return muted(rest.text);
    if (s.screen && s.screen.going) return muted(how(s, this.looks(), [], ''));
    return muted(s.instead || this.translating(s) || tr('Listening'));
  }

  // ---------------------------------------------------------------- what can be chosen, in the window itself

  /** Shown above or in place of the text, never as a menu of its own: that would take the focus on some systems. */
  pick(s, attached) {
    if (this.picker === 'often' && s.view && s.view.assistant !== NOBODY) {
      const now = s.view.every;
      return {
        title: tr('Send by itself every'),
        choices: [...EVERY.map((n) => ({ act: 'every', arg: n, text: every(n), on: n === now })), ...(now ? [{ act: 'every', arg: 0, text: tr('Off'), icon: 'close' }] : [])],
      };
    }
    if (this.picker === 'attach')
      return {
        title: attached.length ? tr('Goes along with what you give an assistant next') : tr('Attach something for an assistant'),
        choices: [...attached.map((f) => ({ act: 'detach', arg: f.id, text: f.name, icon: 'close', title: tr('Remove %1$s', f.name), on: true })), { act: 'pasteCopied', text: tr('What you copied'), icon: 'copy' }, { act: 'chooseFiles', text: tr('Choose files…'), icon: 'clip' }],
      };
    this.picker = '';
    return null;
  }

  // ---------------------------------------------------------------- clicks

  /** Returns what the window asked for, if anything (the words to change). */
  act(name, arg, more) {
    this.touch();
    const h = this.hub, id = this.id, s = id ? h.of(id) : null;
    if (!s) return undefined;
    const live = !!s.view;
    if (!['often', 'attach'].includes(name)) this.picker = ['detach', 'pasteCopied', 'dropped'].includes(name) ? 'attach' : '';
    switch (name) {
      case 'touch':
        return undefined;
      case 'stop':
        if (live) h.stop();
        break;
      case 'computerSound':
        if (live) this.shell.computerSound(!!arg);
        break;
      case 'translate':
        if (live) h.translate(!!arg);
        break;
      case 'choose':
        this.wantsBar = false; // Chosen here, its text is in view: it stays there.
        if (live) h.choose(Number(arg));
        break;
      case 'aloud':
        if (live) h.aloud(!!arg);
        break;
      case 'screenshot':
        if (live) this.shell.screenshot();
        break;
      case 'screen':
        if (live) this.shell.screen(!!arg);
        break;
      // arg: the one you saw; another one isn't meant.
      case 'screenSend':
        if (!s.screen || s.screen.id !== arg) break;
        if (s.screen.to.length > 1) this.choosing = this.choosing === arg ? '' : arg;
        else h.sendScreen(id);
        this.emit('change');
        break;
      case 'screenTo':
        this.choosing = '';
        if (s.screen && s.screen.to.includes(arg)) h.sendScreen(id, arg);
        this.emit('change');
        break;
      case 'screenDelete':
        if (s.screen && s.screen.id === arg) h.deleteScreen(id);
        break;
      case 'allowScreen':
        this.shell.allowScreen();
        break;
      case 'often':
      case 'attach':
        this.wantsBar = false; // The list stands where the text is.
        this.picker = this.picker === name ? '' : name;
        break;
      case 'every':
        if (live) h.every(Math.max(0, Number(arg) || 0));
        break;
      case 'send':
        if (!live) break;
        h.send(); // What was said just now may still be on its way.
        break;
      case 'give':
        if (!live) h.give(id, Number(arg));
        this.letGo = false;
        break;
      case 'letGo':
        this.letGo = true;
        break;
      case 'more':
        if (!live) this.shell.start({ assistant: this.letGo ? NOBODY : withWhom(s.chat), goOn: id });
        break;
      case 'insert':
        this.insert(s);
        break;
      case 'copy':
        this.copy(this.places.shown(s), this.places.words(s));
        break;
      case 'expand':
        this.expanded = !this.expanded;
        break;
      case 'bar':
      case 'show':
        this.wantsBar = name === 'bar';
        this.expanded = false;
        this.shell.asBar(this.wantsBar);
        break;
      case 'close':
        h.close(id);
        h.leftFailed(id);
        break;
      case 'open':
        this.shell.open(id);
        break;
      case 'tryAgain':
        if (live) h.now.session.again();
        else h.finalAgain(id);
        break;
      case 'sendAgain':
        h.sendAgain(id, String(arg));
        break;
      case 'toChat':
        this.wantsBar = false;
        this.places.pick(false);
        break;
      case 'tab':
        this.places.pick(arg === 'text');
        break;
      case 'version':
        this.wantsBar = false;
        this.places.version(Number(arg));
        break;
      case 'again': {
        const i = s.chat.get(Number(arg));
        // A stretch in the text isn't a bubble of the chat: whatever isn't written down is tried again.
        if (!i || i.who === 'GAP') h.fill(id);
        else if (i.trFailed) h.translateAgain(id, i.id);
        else if (i.sent === 'FAILED') h.sendAgain(id, i.request);
        break;
      }
      case 'copyMessage': {
        const i = s.chat.get(Number(arg));
        if (i) this.copy(i, i.insert ? i.text.trim() : s.chat.message(i, h.names) || i.text + (i.tr ? '\n' + i.tr : ''));
        break;
      }
      case 'copyAll':
        this.copy(null, s.chat.text(h.names));
        break;
      case 'asText': {
        const i = s.chat.get(Number(arg));
        if (!i || i.who !== 'ASSISTANT' || i.open) break;
        h.text(id, i.number, '', i.text, 0);
        this.places.toText();
        break;
      }
      case 'words': // To change it: what stands there now.
        return arg ? (s.chat.get(Number(arg)) || { text: '' }).text : this.places.words(s);
      case 'change': {
        const to = String(more || '').trim();
        if (!to || live) break;
        if (arg) h.edit(id, Number(arg), to);
        else {
          const shown = this.places.shown(s);
          h.text(id, YOU, '', to, shown ? shown.id : 0);
          if (!shown || shown.number !== YOU) this.places.toText();
        }
        break;
      }
      case 'detach':
        this.shell.detach(arg);
        break;
      case 'dropped':
        this.wantsBar = false; // What was dropped is listed where the text is.
        this.shell.addFiles((Array.isArray(arg) ? arg : []).map(String));
        break;
      case 'pasteCopied':
        this.shell.pasteCopied();
        break;
      case 'chooseFiles':
        this.shell.chooseFiles();
        break;
      default:
        throw new Error('not known: ' + name);
    }
    this.emit('change');
    return undefined;
  }

  copy(item, text) {
    if (!text.trim()) return;
    this.shell.copy(text);
    this.hub.took(item);
    this.say(tr('Copied'), false);
  }

  // ---------------------------------------------------------------- Insert

  /** Stopped just now: with "insert by itself" on, what was only dictated goes in as soon as it's there. */
  stopped(s) {
    if (this.insertWhenStopped) {
      this.insertWhenStopped = false;
      return this.insert(s);
    }
    if (!this.over || !this.shell.autoInsert() || withWhom(s.chat) !== NOBODY) return;
    if (s.chat.several() || s.chat.translated() || !(s.writing || s.chat.anyWords())) return undefined;
    return this.insert(s);
  }

  insert(s) {
    if (s.view && !s.stopped) return this.say(tr('Insert comes after Stop.'));
    if (s.view || (s.writing && this.places.shown(s) === null)) {
      // The final text is a moment away; then it goes in, or the live one does.
      this.inserting = true;
      const id = this.id;
      this.later(FINAL_MS, () => {
        const now = this.hub.of(id);
        if (this.inserting && this.id === id && now) this.insertNow(now);
      });
    } else this.insertNow(s);
    return undefined;
  }

  insertNow(s) {
    this.inserting = false;
    const i = this.places.shown(s), text = this.places.words(s), live = s.writing, id = this.id, earlier = this.inserted;
    if (!text.trim()) return;
    this.hub.took(i);
    this.hub.work(async () => {
      const r = await this.shell.insert(text, earlier);
      if (this.id !== id) return;
      if (r.how !== 'copied') this.inserted = text;
      const copied = r.how === 'copied';
      this.say(copied ? r.say : r.replaced ? tr('Replaced with this text') : live ? tr('Inserted (the live text: the final one took too long)') : r.say || tr('Inserted'), copied);
    });
  }

  /** act: what a click on it does. */
  say(text, bad, act = '') {
    this.touch();
    const m = (this.message = { text, bad, act });
    this.later(bad ? 9000 : this.over && this.inserted ? INSERTED_MS + 1000 : 3000, () => {
      if (this.message !== m) return;
      this.message = null;
      this.emit('change');
    });
    this.emit('change');
  }

  /** The small window goes away by itself: whether it's time. */
  idle() {
    const s = this.id ? this.hub.of(this.id) : null;
    if (!s || s.view) return false;
    const waits = !!(s.screen && s.screen.there) || s.writing || this.inserting || !!s.problem || s.chat.items.some((i) => person(i) && ['SENDING', 'THERE', 'FAILED'].includes(i.sent));
    const inserted = this.inserted !== null && this.message && !this.message.bad;
    return this.clock() - this.touched >= (waits ? WAIT_MS : inserted ? INSERTED_MS : IDLE_MS);
  }
}

/** The first words; what a list shows too. "" none. */
function title(c, e) {
  if (e && e.json.received) return String(e.json.received);
  if (e && e.json.title) return String(e.json.title);
  for (const i of c.items)
    if (i.text.trim()) {
      const t = i.text.replace(/\s+/g, ' ').trim();
      return t.length > 60 ? t.slice(0, 60) + '…' : t;
    }
  return '';
}

module.exports = { Board, title, IDLE_MS, WAIT_MS, INSERTED_MS, FINAL_MS, SAID, BUILT_IN };
