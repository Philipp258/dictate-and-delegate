'use strict';
// Port of Chat.java. A recording is a chat: bubbles in the order they were said, yours, other
// people's and an assistant's. This is the chat as it is kept and shown; ChatSession fills it while
// it's recorded, the hub afterwards. Whoever shares it hands out copies.

/** Who a bubble is from: "ME"; "OTHER", another person (number says which); "ASSISTANT"; "GAP", sound that isn't written down (from, to). */
const WHO = ['ME', 'OTHER', 'ASSISTANT', 'GAP'];

/** The assistants: none, the app's own, and the connected ones (assistants.js: 0, 1). */
const NOBODY = -2,
  BUILT_IN = -1;
/** Not an assistant: a text you changed by hand. */
const YOU = -3;

/** How far a bubble handed to an assistant is. FAILED: it didn't get there, or no answer comes; why says it. */
const SENT = ['NO', 'SENDING', 'THERE', 'FAILED', 'ANSWERED'];

/** Reading aloud (Item.heard). */
const HEARD = 'heard',
  PART = 'part',
  MISSED = 'missed';

const str = (v) => (v === undefined || v === null ? '' : String(v));
const long = (v, fallback = 0) => {
  const n = v === undefined || v === null || v === '' ? NaN : Number(v);
  return Number.isFinite(n) ? Math.trunc(n) : fallback;
};
const blank = (s) => s.trim() === '';
const value = (names, name, other) => (names.includes(name) ? name : other);

class Item {
  constructor(values = {}) {
    this.id = 0;
    this.who = 'ME';
    /** OTHER: 2, 3 …; ASSISTANT: which. */
    this.number = 0;
    this.text = '';
    this.lang = '';
    /** Its translation: "" none; trWaits while it's on its way; trFailed says why there is none. */
    this.tr = '';
    this.trLang = '';
    this.trFailed = '';
    this.trWaits = false;
    this.at = 0;
    /** Where it is in the recording's sound, ms; -1 unknown. part: which one, once you went on after a stop. */
    this.from = -1;
    this.to = -1;
    this.part = 0;
    /** It is being written down once more: what comes back takes its place. */
    this.job = false;
    /** It was dictated for nobody and given to an assistant after Stop, in this message ("" it wasn't): what was given together is one text of yours. */
    this.dictated = '';
    /** Not said: it hands over the recording's sound. */
    this.sound = false;
    /** Not said either: it hands over this recording of the screen. */
    this.screen = '';
    /** Said while this recording of the screen was made: it goes nowhere before you send that. screen-recordings.js' KEPT: you deleted it. lines: when in it what was said, [{ at, text }]. */
    this.held = '';
    this.lines = null;

    /** The message it was handed over in ("" none), and to whom. */
    this.request = '';
    this.handedTo = NOBODY;
    this.sent = 'NO';
    this.why = '';

    // An assistant's
    /** It's a text to insert, not talk: it stands in the text's own place. title: what it is, "" unknown. */
    this.insert = false;
    this.title = '';
    /** More of it is coming. */
    this.open = false;
    /** Reading it aloud was wanted: "" isn't known yet or not wanted, else HEARD, PART or MISSED. */
    this.heard = '';
    /** The other side's numbers of it, for telling what was heard. */
    this.lastNumber = 0;
    /** You haven't seen it yet. */
    this.fresh = false;
    Object.assign(this, values);
  }

  copy() {
    return new Item(this);
  }

  person() {
    return this.who === 'ME' || this.who === 'OTHER';
  }

  json() {
    const o = { who: this.who, at: this.at };
    if (this.number !== 0) o.number = this.number;
    for (const k of ['text', 'lang', 'tr', 'trLang', 'trFailed', 'request', 'why', 'heard', 'title', 'dictated', 'screen', 'held']) if (this[k]) o[k] = this[k];
    if (this.lines) o.lines = this.lines;
    if (this.from >= 0) o.from = this.from;
    if (this.to >= 0) o.to = this.to;
    if (this.part > 0) o.part = this.part;
    for (const k of ['job', 'sound', 'trWaits', 'insert', 'open', 'fresh']) if (this[k]) o[k] = true;
    if (this.handedTo !== NOBODY) o.handedTo = this.handedTo;
    if (this.sent !== 'NO') o.sent = this.sent;
    if (this.lastNumber > 0) o.n = this.lastNumber;
    return o;
  }

  static from(o, id) {
    const i = new Item({ id, who: value(WHO, o.who, 'OTHER'), sent: value(SENT, o.sent, 'NO') });
    for (const k of ['text', 'lang', 'tr', 'trLang', 'trFailed', 'request', 'why', 'heard', 'title', 'dictated', 'screen', 'held']) i[k] = str(o[k]);
    if (Array.isArray(o.lines)) i.lines = o.lines.filter((l) => l && typeof l === 'object').map((l) => ({ at: long(l.at), text: str(l.text) }));
    for (const k of ['job', 'sound', 'trWaits', 'insert', 'open', 'fresh']) i[k] = o[k] === true;
    i.at = long(o.at);
    i.number = long(o.number);
    i.from = long(o.from, -1);
    i.to = long(o.to, -1);
    i.part = long(o.part);
    i.handedTo = long(o.handedTo, NOBODY);
    i.lastNumber = long(o.n);
    return i;
  }
}

class Chat {
  constructor() {
    this.items = [];
    this.ids = 0;
  }

  /** The ID the next one gets. */
  nextId() {
    return this.ids + 1;
  }

  add(i) {
    i.id = ++this.ids;
    this.items.push(i);
    return i;
  }

  /** Behind the item with this ID; at the end when it's gone. */
  addAfter(id, i) {
    i.id = ++this.ids;
    const at = this.index(id);
    this.items.splice(at < 0 ? this.items.length : at + 1, 0, i);
    return i;
  }

  index(id) {
    return this.items.findIndex((i) => i.id === id);
  }

  /** null when it's gone. */
  get(id) {
    return this.items.find((i) => i.id === id) || null;
  }

  last() {
    return this.items[this.items.length - 1] || null;
  }

  remove(item) {
    const at = this.items.indexOf(item);
    if (at >= 0) this.items.splice(at, 1);
  }

  copy() {
    const c = new Chat();
    c.ids = this.ids;
    c.items = this.items.map((i) => i.copy());
    return c;
  }

  // ------------------------------------------------------------------ kept

  json() {
    return { v: 1, items: this.items.map((i) => i.json()) };
  }

  static from(o) {
    const c = new Chat();
    for (const x of o && Array.isArray(o.items) ? o.items : []) if (x && typeof x === 'object') c.items.push(Item.from(x, ++c.ids));
    return c;
  }

  // ------------------------------------------------------------------ what's in it

  /**
   * Did several people speak? A voice service now and then takes a word or two of one person for
   * somebody else's: that alone doesn't make it a conversation.
   */
  several() {
    let me = 0,
      others = 0;
    for (const i of this.items) {
      if (i.who === 'ME') me += count(i.text);
      else if (i.who === 'OTHER') others += count(i.text);
    }
    return others > 0 && (me === 0 || others >= Math.max(6, 0.15 * (me + others)));
  }

  translated() {
    return this.items.some((i) => i.tr || i.trWaits || i.trFailed);
  }

  anyWords() {
    return this.items.some((i) => i.person() && !i.screen && !blank(i.text));
  }

  /**
   * text(names): the whole chat as text, for copying and sharing.
   * text(from, title, text, over, now): puts a text into the text's own place. over: the version it
   * was made from; one that was yours already goes on in it.
   */
  text(...args) {
    return typeof args[0] === 'function' ? this.asText(args[0]) : this.putText(...args);
  }

  asText(names) {
    const labels = this.several() || this.items.some((i) => i.who === 'ASSISTANT');
    const out = [];
    for (const i of this.items) {
      if (i.who === 'GAP' || blank(i.text)) continue;
      out.push((labels ? names(i) + (i.title ? ' (' + i.title + '): ' : ': ') : '') + i.text.trim() + (i.tr ? '\n[' + i.tr.trim() + ']' : ''));
    }
    return out.join('\n\n');
  }

  putText(from, title, text, over, now) {
    const old = from === YOU ? this.get(over) : null;
    if (old && old.number === YOU) {
      old.text = text;
      return old;
    }
    return this.add(new Item({ who: 'ASSISTANT', number: from, insert: true, title, text, at: now }));
  }

  // The text's own place: what Insert and Copy take. Its first version is what was said, the others are
  // what an assistant, or you, put there. Nothing in it replaces what was said.

  /** The texts that were put there, oldest first. */
  texts() {
    return this.items.filter((i) => i.who === 'ASSISTANT' && i.insert && !blank(i.text));
  }

  /** Said to nobody: a text of yours, not a message to an assistant. Those have their place in the chat. */
  isOwn(i) {
    return i.person() && !i.sound && this.alone(i) && !blank(i.text);
  }

  /** Not handed over, and no part of a text the built-in assistant has. */
  alone(i) {
    return i.handedTo === NOBODY && (!i.dictated || !this.given());
  }

  /** Something in it was said to nobody. */
  own() {
    return this.items.some((i) => this.isOwn(i));
  }

  /** The built-in assistant was to make a text and couldn't: what you said is still the text. */
  notMade() {
    const i = this.awaited();
    return i !== null && i.handedTo === BUILT_IN && i.sent === 'FAILED';
  }

  /** A text of yours that the built-in assistant got after Stop: it can still be taken as you said it. */
  given() {
    return this.items.some((i) => i.dictated && i.handedTo === BUILT_IN && !blank(i.text));
  }

  /** You asked an assistant, and dictated since: nothing it was asked comes after that. */
  ownLast() {
    for (let n = this.items.length - 1; n >= 0; n--) {
      const i = this.items[n];
      if (i.who !== 'GAP' && i.number !== YOU) return this.isOwn(i);
    }
    return false;
  }

  /** What the text's first version is made of: what was said to nobody; else what you gave to an assistant last; else what it couldn't make a text of; else everything. */
  forText() {
    const own = this.own(),
      failed = this.notMade() ? this.awaited().request : '';
    let given = '';
    for (const i of this.items) if (i.dictated) given = i.dictated;
    if (failed && !this.awaited().dictated && !this.texts().length) given = ''; // Said to it since.
    if (!own && !given && !failed) return this.items.filter((i) => !i.sound); // The line that hands over the sound was never said.
    return this.items.filter((i) => (own ? this.isOwn(i) || (i.who === 'GAP' && this.alone(i)) : given ? i.dictated === given : i.request === failed));
  }

  /** What was said, as the text: with who said it only when several people really spoke. */
  mine(names) {
    const items = this.forText();
    if (this.several()) return said(items, names, false);
    return items
      .filter((i) => i.person() && !i.sound && !blank(i.text))
      .map((i) => i.text.trim())
      .join(' ');
  }

  /** What was said as one running text, with the stretches that aren't written down in their places: for showing it. */
  sheet(names) {
    const c = new Chat();
    if (this.several()) {
      c.add(new Item({ text: this.mine(names) }));
      return c;
    }
    let on = null;
    for (const i of this.forText()) {
      if (i.who === 'GAP') {
        c.add(i.copy());
        on = null;
      } else if (i.person() && !i.sound && !blank(i.text)) {
        if (!on) on = c.add(new Item());
        on.text += (on.text ? ' ' : '') + i.text.trim();
      }
    }
    return c;
  }

  /** Somebody else is in it: an assistant, other people, another language. Without that a recording is only a text. */
  talk() {
    return this.asked() || this.several() || this.translated();
  }

  asked() {
    return this.items.some((i) => i.handedTo !== NOBODY || (i.who === 'ASSISTANT' && i.number !== YOU));
  }

  /**
   * The message this bubble ends, whole, for copying: what you handed to an assistant at once, or what
   * it answered to that. "" when it isn't the last of one, or nobody was asked.
   */
  message(of, names) {
    if (of.insert || blank(of.text) || of.who === 'GAP' || (of.person() && of.handedTo === NOBODY)) return '';
    if (!of.request) return of.text.trim();
    const all = this.items.filter((i) => i.request === of.request && i.person() === of.person() && (of.person() || i.number === of.number) && i.who !== 'GAP' && !i.insert && !blank(i.text));
    if (!all.length || all[all.length - 1].id !== of.id) return '';
    if (of.person()) {
      const c = new Chat();
      c.items = all.map((i) => i.copy());
      if (!c.several()) for (const i of c.items) i.who = 'ME'; // A stray word taken for somebody else's.
      return said(c.items, names, true);
    }
    return all.map((i) => i.text.trim()).join('\n\n');
  }

  /** What it is to you: "DICTATION", you alone; "CHAT" with an assistant; "CONVERSATION", people talking. */
  kind() {
    if (this.asked()) return 'CHAT';
    return this.several() || this.translated() ? 'CONVERSATION' : 'DICTATION';
  }

  /**
   * The message you handed over last, as one bubble, while it has no answer (yet, or because it
   * failed); null when it has one.
   */
  awaited() {
    let last = null;
    for (const i of this.items) if (i.person() && i.request) last = i;
    if (!last || last.sent === 'ANSWERED' || last.sent === 'NO') return null;
    const all = last.copy();
    all.text = said(this.items.filter((i) => i.request === last.request), english, false);
    return all;
  }

  /** Everything said that wasn't handed to anyone yet. What belongs to a recording of the screen isn't among it: that goes only when you send it. */
  unsent() {
    return this.items.filter((i) => i.person() && i.sent === 'NO' && !i.request && !i.held && !blank(i.text));
  }

  /** What goes when you send this recording of the screen: everything you said and nobody has, in order. */
  withScreen(id) {
    return this.items.filter((i) => i.person() && i.sent === 'NO' && !i.request && (!i.held || i.held === id) && !blank(i.text));
  }
}

/** The words of a text, for counting. */
function count(text) {
  const t = text.trim();
  return t ? t.split(/\s+/).length : 0;
}

/** What was said, one bubble after the other; with several people, who said it (names(item)) before each. */
function said(of, names, translations) {
  let me = 0,
    others = 0;
  const numbers = new Set();
  for (const i of of) {
    if (i.who === 'ME' && !i.screen) me += count(i.text);
    if (i.who === 'OTHER') {
      others += count(i.text);
      numbers.add(i.number);
    }
  }
  const several = (me > 0 && others > 0) || numbers.size > 1;
  let b = '';
  for (const i of of) {
    if (!i.person() || i.screen || blank(i.text)) continue;
    if (b) b += several || (translations && i.tr) ? '\n\n' : ' ';
    if (several) b += names(i) + ': ';
    b += i.text.trim();
    if (translations && i.tr) b += '\n[' + i.tr.trim() + ']';
  }
  return b;
}

/** For an assistant, whatever language you use: "Me", "Person 2". */
const english = (i) => (i.who === 'ME' ? 'Me' : i.who === 'OTHER' ? 'Person ' + i.number : 'Assistant');

Object.assign(Chat, { Item, NOBODY, BUILT_IN, YOU, HEARD, PART, MISSED, WHO, SENT, count, said, english });

module.exports = { Chat, Item, NOBODY, BUILT_IN, YOU, HEARD, PART, MISSED, WHO, SENT, count, said, english };
