'use strict';
// A recording's two places (Android's ChatPlaces and what ChatView shows), as data for a window to
// draw. The text, on a light sheet: exactly what Insert and Copy take, first what you said, then also
// what an assistant or you made of it, each as another version. And the chat, where you talk with an
// assistant or others. Without anybody else in it a recording is only the sheet.
//
// Every row has a key that stays the same while its words grow, so the window can leave everything
// that stands there where it is.

const { Chat, Item, NOBODY, BUILT_IN, YOU, HEARD, PART, MISSED } = require('./chat');
const markdown = require('./markdown');
const { KEPT } = require('./screen-recordings');
const { tr } = require('./util');

const AUTO = 0, TEXT = 1, CHAT = 2;
/** The version that is what you said; the others are their item's ID. */
const SAID = -1;

const person = (i) => i.who === 'ME' || i.who === 'OTHER';

/** One sentence that ends as one. */
function sentence(why) {
  const w = String(why || '').trim();
  return !w ? '' : /[.!?…]$/.test(w) ? w : w + '.';
}

/** It goes along with a recording of the screen: what is said about it then is a sentence of its own. */
const ofScreen = (c, item) => !!item.why && c.items.some((i) => i.screen && i.request === item.request);

/** The last of what was said during the same recording of the screen, which has it with it until you send that. */
const heldLast = (c, item) => c.items.filter((i) => person(i) && i.held === item.held && !i.request).pop() === item;

class Places {
  /** hub: name(item or number), robot(a) → {image, color}, filling(id, item), along(request) → names. over: the small window. */
  constructor({ hub, over = false }) {
    this.hub = hub;
    this.over = over;
    this.tab = AUTO;
    this.at = AUTO; // The version you picked.
    this.had = '';
    this.of = '';
    this.before = AUTO;
    this.talked = false;
    this.text = true;
    this.chat = false;
  }

  newest() {
    this.tab = AUTO;
    this.at = AUTO;
  }

  pick(text) {
    this.tab = text ? TEXT : CHAT;
  }

  /** You put a text there yourself: it is in front. */
  toText() {
    this.tab = TEXT;
    this.at = AUTO;
  }

  version(id) {
    this.tab = TEXT;
    this.at = id;
  }

  /** The text shown; null: what you said. */
  shown(s) {
    const c = s.chat;
    if (this.at === SAID) return null;
    if (this.at !== AUTO && c.get(this.at)) return c.get(this.at);
    const texts = c.texts();
    if (!texts.length || (s.view && s.view.assistant === NOBODY)) return null;
    const last = texts[texts.length - 1];
    if (s.view) return last; // What you say now is on its way to an assistant.
    // Dictated since: that belongs to the text, so it's what you said again.
    for (const i of c.items.slice(c.index(last.id) + 1))
      if (person(i) && (i.handedTo === NOBODY || (i.handedTo === BUILT_IN && i.dictated)) && !i.sound && i.text.trim()) return null;
    return last;
  }

  /** What Insert and Copy take: exactly what stands on the sheet. */
  words(s) {
    const i = this.shown(s);
    return i ? i.text.trim() : s.chat.mine((x) => this.hub.name(x));
  }

  /** What is in front has been seen now. A short sentence that came with the text stands in the line above it. */
  seen(s) {
    const said = this.text && !s.view ? along(s.chat, this.shown(s)) : null;
    return { texts: this.text, talk: this.chat || (!!said && said.text.length <= 60) };
  }

  /** An answer, or going on: then what is newest is shown again. */
  news(s) {
    let has = s.view ? 'live' + s.view.assistant : 'over';
    for (const i of s.chat.items) if (i.who === 'ASSISTANT' && !(i.insert && !i.request && (i.number === YOU || !s.view))) has += ' ' + i.id;
    if (this.had !== has) this.newest();
    this.had = has;
  }

  /** Where to look first: at the text, unless what came last is talk. */
  auto(s) {
    if (s.view) return CHAT;
    const c = s.chat;
    if (c.kind() === 'CHAT' && c.ownLast()) return TEXT; // Dictated since, for nobody else.
    const awaited = c.awaited();
    if (awaited && awaited.dictated && awaited.handedTo === BUILT_IN) return TEXT;
    let last = null;
    for (const i of c.items) if (i.who === 'ASSISTANT') last = i;
    if (!last && c.notMade()) return TEXT; // Nothing came of it: there are your words, to insert or to try again.
    if (awaited) return this.before !== AUTO ? this.before : CHAT;
    if (!last) return CHAT; // Other people, or a translation.
    if (last.insert) return TEXT;
    return c.texts().some((i) => last.request && i.request === last.request) ? TEXT : CHAT;
  }

  /**
   * What the window draws: { tabs: null | {text, textDot, chatDot}, sheet: null | {head, rows}, chat:
   * null | {rows}, note: null | {text, color, act}, hint }.
   */
  show(s, hint = '') {
    const c = s.chat, v = s.view;
    if (s.id !== this.of) {
      this.of = s.id;
      this.had = '';
      this.before = AUTO;
      this.talked = false;
    }
    this.news(s);
    const joined = !!v && (v.assistant !== NOBODY || !!v.into);
    this.talked = c.talk() || joined || (this.talked && !!v && c.several());
    const any = c.anyWords(), texts = c.texts().length > 0;
    const hasText = !this.talked || texts || (!v && any && (c.own() || c.given() || c.notMade()));
    const now = !this.talked ? TEXT : !hasText ? CHAT : this.tab !== AUTO ? this.tab : this.auto(s);
    if (this.tab === AUTO) this.before = now;
    this.text = now === TEXT;
    this.chat = now === CHAT;
    const fresh = (insert) => c.items.some((i) => i.who === 'ASSISTANT' && i.fresh && i.insert === insert);
    return {
      tabs: this.talked && hasText ? { text: this.text, textDot: !this.text && fresh(true), chatDot: !this.chat && fresh(false) } : null,
      sheet: this.text ? this.sheet(s, any) : null,
      chat: this.chat ? { rows: this.rows(s), steady: steady(s) } : null,
      note: this.beside(s),
      hint,
    };
  }

  sheet(s, any) {
    const c = s.chat, shown = this.shown(s), texts = c.texts(), count = texts.length + (any ? 1 : 0);
    let at = shown ? count : 1;
    if (shown) at = texts.findIndex((t) => t.id === shown.id) + 1 + (any ? 1 : 0);
    const id = (n) => (n < 1 || n > count ? null : n - (any ? 2 : 1) < 0 ? SAID : texts[n - (any ? 2 : 1)].id);
    const what = !shown ? tr('What you said') : shown.title || this.hub.name(shown.number);
    const head = {
      what: s.view && count <= 1 ? '' : what,
      count: count > 1 ? tr('%1$d of %2$d', at, count) : '',
      back: count > 1 ? id(at - 1) : null,
      forward: count > 1 ? id(at + 1) : null,
      several: count > 1,
      tools: !s.view && count > 0,
    };
    if (shown) return { head, key: 'v' + shown.id, rows: [{ key: 'v' + shown.id, k: 'page', text: shown.text, pale: 0 }], start: true };
    const all = c.sheet((x) => this.hub.name(x)), rows = [];
    for (const i of all.items) rows.push(i.who === 'GAP' ? { key: 'g' + i.part + '.' + i.from, k: 'gap', ...this.gap(s, i) } : { key: 'p' + rows.length, k: 'page', text: i.text, pale: 0 });
    const l = s.view && s.view.live;
    if (l && l.text) {
      const last = rows[rows.length - 1];
      if (last && last.k === 'page') Object.assign(last, more(last.text, l.text));
      else rows.push({ key: 'p' + rows.length, k: 'page', ...more('', l.text) });
    }
    return { head, key: 'said', rows, start: !s.view };
  }

  /** The chat's rows, oldest first. */
  rows(s) {
    const c = s.chat, live = s.view && s.view.live, out = [];
    this.steady = steady(s);
    let on = false;
    for (let n = 0; n < c.items.length; n++) {
      const i = c.items[n];
      if (i.number === YOU) continue; // Only a version of the text.
      const goesOn = live && live.on === i.id ? live : null;
      on = on || !!goesOn;
      out.push(this.bubble(s, i, goesOn, n > 0 && sameAnswer(c.items[n - 1], i)));
      // Its answer isn't there yet: three dots stand for it.
      if (person(i) && i.sent === 'THERE' && lastOf(c, i)) out.push({ key: 'w' + i.request, k: 'waits', robot: this.hub.robot(i.handedTo), who: this.hub.name(i.handedTo), text: ofScreen(c, i) ? sentence(i.why) : i.why ? tr('%1$s waits: %2$s', this.hub.name(i.handedTo), i.why) : '' });
    }
    if (live && live.text && !on) {
      const i = new Item();
      Object.assign(i, { who: live.who, number: live.number, lang: live.lang, id: 0 });
      out.push(this.bubble(s, i, live, false));
    }
    // Nobody can say yet what yours goes into: told where the translation will stand.
    const last = out[out.length - 1];
    if (s.view && s.view.into && !s.view.theirs && last && last.pair && !last.tr && !last.trWaits && !last.bad) last.trNote = tr('Translated once another language is heard');
    return out;
  }

  bubble(s, i, live, follows) {
    // The words that were still being recognised become the next bubble: it has their place already.
    const key = 'b' + (i.id || s.chat.nextId());
    if (i.who === 'GAP') return { key, id: i.id, k: 'gap', ...this.gap(s, i) };
    const robot = i.who === 'ASSISTANT' ? { ...this.hub.robot(i.number), name: this.hub.name(i.number) } : null;
    if (i.insert) return { key, id: i.id, k: 'chip', robot, follows, title: i.title || tr('Text'), fresh: i.fresh };
    const said = live ? more(i.text, live.text) : { text: i.text, pale: 0 };
    const other = live && live.tr ? more(i.tr, live.tr) : { text: i.tr, pale: 0 };
    const out = {
      key, id: i.id, k: 'bubble', from: i.who === 'ME' ? 'me' : robot ? 'robot' : 'other', robot, follows,
      number: i.who === 'OTHER' ? i.number : 0, name: this.hub.name(i),
      ...said, tr: other.text, trPale: other.pale, trWaits: i.trWaits && !i.tr,
      // Original and translation in lines that take turns, so neither moves the other as they grow.
      pair: person(i) && (!!other.text || i.trWaits || this.steady), trNote: '',
      copies: !live && !!s.chat.message(i, (x) => this.hub.name(x)),
      fresh: i.fresh,
    };
    if (robot) out.blocks = markdown.shown(i.text);
    return { ...out, ...this.marks(s, i) };
  }

  /** What there is to say about a bubble: on its way, not there, not heard. */
  marks(s, i) {
    const who = i.handedTo === NOBODY ? '' : this.hub.name(i.handedTo);
    let mark = '', bad = false, files = '';
    if (person(i) && i.request && lastOf(s.chat, i)) {
      files = this.hub.along(i.request);
      if (i.sent === 'SENDING') mark = ofScreen(s.chat, i) ? sentence(i.why) : i.why ? tr('Goes to %1$s by itself: %2$s', who, i.why) : tr('On its way to %1$s…', who);
      if (i.sent === 'FAILED') {
        mark = `${who}: ${sentence(i.why)}`;
        bad = true;
      }
    }
    if (person(i) && i.held && !i.request && heldLast(s.chat, i)) mark = i.held === KEPT ? tr('Not sent: the screen recording was deleted') : tr('Goes with the screen recording');
    if (i.trFailed) {
      mark = tr('Not translated: %1$s', sentence(i.trFailed));
      bad = true;
    }
    if (i.who === 'ASSISTANT') mark = i.heard === MISSED ? tr('Not read aloud') : i.heard === PART ? tr('Read aloud in part') : '';
    return { mark, bad, files };
  }

  gap(s, i) {
    const seconds = Math.max(1, Math.round((i.to - i.from) / 1000));
    const filling = this.hub.filling(s.id, i) || s.writing;
    if (filling) return { text: tr('%1$d s are being written down…', seconds), again: false };
    if (s.view) return { text: tr('%1$d s without live text: written down after Stop', seconds), again: false };
    return { text: tr('%1$d s not written down yet', seconds) + (i.why ? ': ' + sentence(i.why) : ''), again: true };
  }

  /** What happens in the chat while the text is in front; null nothing. */
  beside(s) {
    if (!this.text || !this.talked) return null;
    const c = s.chat;
    if (s.view) { // Your words stay in view.
      const words = saying(s);
      return words ? { text: words, color: 'muted', act: 'toChat', end: true } : null;
    }
    const awaited = c.awaited();
    if (awaited) return this.state(s, awaited);
    const said = along(c, this.shown(s));
    return said ? { text: markdown.plain(said.text).replace(/\s+/g, ' '), color: this.hub.robot(said.number).color, act: 'toChat' } : null;
  }

  /** How a message stands that has no answer. */
  state(s, item) {
    const who = this.hub.name(item.handedTo);
    if (['SENDING', 'THERE'].includes(item.sent) && ofScreen(s.chat, item)) return { text: sentence(item.why), color: 'muted', busy: item.sent === 'THERE' };
    if (item.sent === 'SENDING') return { text: s.writing ? tr('Writing it down, then it goes to %1$s', who) : item.why ? tr('Goes to %1$s by itself: %2$s', who, item.why) : tr('On its way to %1$s…', who), color: 'muted' };
    if (item.sent === 'THERE') return { text: item.why ? tr('%1$s waits: %2$s', who, item.why) : tr('%1$s is answering…', who), color: 'muted', busy: true };
    if (item.sent === 'FAILED') return { text: `${who}: ${sentence(item.why)}`, color: 'bad', act: 'sendAgain', arg: item.request };
    return null;
  }
}

/** Somebody reads along with a translation: what stands there keeps its place (the window's part: renderer/chat-view.js). */
function steady(s) {
  return !!s.view && (!!s.view.into || s.chat.items.some((i) => person(i) && !!i.tr));
}

/** What you have said and are saying, not sent yet: the last of it; "" nothing. */
function saying(s) {
  const said = s.chat.items.filter((i) => person(i) && !i.request && i.text.trim()), l = s.view.live;
  return ((said.length ? said[said.length - 1].text : '') + (l ? ' ' + l.text : '')).trim();
}

/** The words that are certain, with those still being recognised after them: the last three are pale, as they may change. */
function more(text, live) {
  const all = text && live ? text + ' ' + live : text || live || '';
  let at = all.length;
  const begin = all.length - (live || '').length;
  for (let n = 0; n < 3 && at > begin; n++) at = Math.max(begin, all.lastIndexOf(' ', at - 1));
  return { text: all, pale: all.length - at };
}

/** What the assistant wrote in the chat along with this text; null nothing. */
function along(c, text) {
  if (!text || text.number === YOU) return null;
  for (let n = c.index(text.id) - 1; n >= 0; n--) {
    const i = c.items[n];
    if (i.who !== 'ASSISTANT' || i.number !== text.number || i.request !== text.request) return null;
    if (!i.insert) return i;
  }
  return null;
}

function sameAnswer(a, b) {
  return a.who === 'ASSISTANT' && b.who === 'ASSISTANT' && a.number === b.number && a.request === b.request;
}

function lastOf(c, i) {
  let last = null;
  for (const x of c.items) if (x.request === i.request) last = x;
  return last === i;
}

module.exports = { Places, SAID, sentence, along, more, HEARD, Chat, saying };
