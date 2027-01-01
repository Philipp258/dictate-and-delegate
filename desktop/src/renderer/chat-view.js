'use strict';
// Draws a chat as core/board.js describes it: the row of buttons, the text on its light sheet, the
// bubbles, and what can be chosen. The small window and the app's window share it. What stands there
// already is left alone: a click is never lost because words came in at that moment.

class ChatView {
  /** root: gets the parts; act(name, arg, more): a click. over: the small window. ask(title, text): a text to change, "" when you didn't. */
  constructor({ act, over = false, ask = null }) {
    this.act = act;
    this.over = over;
    this.ask = ask;
    this.id = '';
    this.data = new Map(); // key → the row as it was sent last.
    this.shown = new Map(); // key → its element.
    this.row = h('div', { class: 'cv-row', role: 'toolbar' });
    this.strip = h('div', { class: 'cv-strip hidden' });
    this.picker = h('div', { class: 'cv-picker hidden' });
    this.tabs = h('div', { class: 'cv-tabs hidden', role: 'tablist' });
    this.head = h('div', { class: 'cv-head hidden' });
    this.list = h('div', { class: 'cv-list' });
    this.body = h('div', { class: 'cv-body', tabindex: over ? null : '0' }, this.list);
    this.sheet = h('div', { class: 'cv-sheet' }, this.head, this.body);
    this.wasRow = '';
    this.wasHead = '';
    this.wasTabs = '';
    this.wasPicker = '';
    this.wasStrip = 'null';
    this.place = '';
    this.still = new Still(this.body, this.list);
    new ResizeObserver(() => requestAnimationFrame(() => this.fit())).observe(this.row);
    for (const el of [this.row, this.strip, this.picker, this.tabs, this.sheet]) el.addEventListener('click', (e) => this.click(e));
    // Files dropped anywhere on the window go along with what you give an assistant next.
    document.addEventListener('dragover', (e) => e.preventDefault());
    document.addEventListener('drop', (e) => {
      e.preventDefault();
      const paths = this.id && this.row.offsetParent ? dd.paths(e.dataTransfer.files) : [];
      if (paths.length) this.act('dropped', paths);
    });
  }

  click(e) {
    const link = e.target.closest('a[data-url]');
    if (link) {
      e.preventDefault();
      return dd.send('chat:url', link.dataset.url);
    }
    const b = e.target.closest('[data-act]');
    if (!b) return undefined;
    const { act } = b.dataset, arg = b.dataset.arg === undefined ? undefined : JSON.parse(b.dataset.arg);
    if (act === 'edit') return this.change(arg);
    return this.act(act, arg);
  }

  async change(id) {
    const text = await this.act('words', id);
    if (typeof text !== 'string') return;
    const now = await this.ask(id ? 'Edit' : 'Change the text', text);
    if (now && now.trim() && now !== text) this.act('change', id, now);
  }

  update(s) {
    if (s.id !== this.id) {
      this.id = s.id;
      this.data.clear();
      for (const el of this.shown.values()) el.remove();
      this.shown.clear();
      this.place = '';
    }
    this.buttons(s.row);
    this.screen(s.strip);
    this.pick(s.picker);
    this.tab(s.places.tabs);
    this.content(s);
  }

  // ---------------------------------------------------------------- the row of buttons

  buttons(row) {
    const what = JSON.stringify(row);
    if (what === this.wasRow) return;
    this.wasRow = what;
    const old = new Map([...this.row.children].map((el) => [el.dataset.key, el]));
    const seen = new Map(), next = [];
    for (const b of row) {
      // The same button keeps its element while its colour or words change.
      let key = b.k + (b.act || '') + (b.k === 'robot' ? b.image + ':' + JSON.stringify(b.arg) : '');
      if (['round', 'pill'].includes(b.k)) key = 'b' + b.act;
      const n = seen.get(key) || 0;
      seen.set(key, n + 1);
      key += '#' + n;
      const el = old.get(key) || h(b.act ? 'button' : 'span', { 'data-key': key, type: b.act ? 'button' : null });
      this.button(el, b);
      next.push(el);
    }
    for (const [i, el] of next.entries()) if (this.row.children[i] !== el) this.row.insertBefore(el, this.row.children[i] || null);
    while (this.row.children.length > next.length) this.row.lastChild.remove();
    this.fit();
  }

  /** What goes first when the row is too narrow for all of it: the dot, the word beside a picture, the time, the clock's picture, then some of the air in the buttons. No button does. */
  fit() {
    const { row } = this, state = row.querySelector('.cv-state');
    if (state) {
      // An offer or a problem is there to be read: it takes the time's line too, then smaller letters.
      const text = state.lastChild, cut = () => text.scrollHeight > text.clientHeight + 1;
      state.classList.remove('whole', 'long');
      if (!text.classList.contains('end') && !text.classList.contains('muted') && cut()) state.classList.add('whole');
      if (!text.classList.contains('end') && !text.classList.contains('muted') && cut()) state.classList.add('long');
    }
    for (let n = 0; n <= 5; n++) {
      row.dataset.tight = n;
      if (row.scrollWidth <= row.clientWidth) return;
    }
  }

  button(el, b) {
    const as = JSON.stringify(b);
    if (el.dataset.as === as) return;
    el.dataset.as = as;
    el.className = ['cv-' + b.k, b.on && 'on', b.tint && 'tint', b.quiet && 'quiet', b.spare && 'spare', b.dim && 'dim', b.wait && 'wait'].filter(Boolean).join(' ');
    if (b.act) {
      el.dataset.act = b.act;
      if (b.arg === undefined) delete el.dataset.arg;
      else el.dataset.arg = JSON.stringify(b.arg);
      el.title = b.title + (b.key ? '  ' + b.key : '');
      el.setAttribute('aria-label', b.title);
      if (b.on !== undefined) el.setAttribute('aria-pressed', String(!!b.on));
    }
    // The assistant's colour reads on the dark window as it is, on the light one as its darker line.
    el.style.cssText = '';
    if (b.color) el.style.setProperty('--c', b.color);
    if (b.fill) el.style.setProperty('--fill', b.fill);
    el.classList.toggle('filled', !!b.fill);
    if (b.k === 'timer') return void (el.textContent = b.text);
    if (b.k === 'dot' || b.k === 'space') return;
    if (b.k === 'words') return void (el.textContent = b.text);
    if (b.k === 'who') return void el.replaceChildren(h('span', { class: 'pic', svg: robot(b.image, 24), 'aria-hidden': 'true' }));
    if (b.k === 'state') return void el.replaceChildren(...(b.time ? [h('b', null, b.time, ...(b.every ? [h('i', null, pic('clock', 13), b.every)] : []), ...(b.computer ? [h('i', null, pic('sound', 13))] : []))] : []), h('span', { class: b.end ? 'end' : ['muted', 'bad'].includes(b.color) ? b.color : 'tinted' }, b.end ? '\u200e' + b.text + '\u200e' : b.text));
    if (b.k === 'sources') return void el.replaceChildren(pic('mic', 18), pic('sound', 18));
    if (b.k === 'robot') return void el.replaceChildren(h('span', { class: 'pic', svg: robot(b.image, 22), 'aria-hidden': 'true' }), ...(b.text ? [h('span', { class: 'word' }, b.text)] : []));
    if (b.dot) return void el.replaceChildren(h('i', { class: 'cv-dot' }), h('span', { class: 'word' }, b.text));
    const word = b.k === 'pill' ? b.text : this.over ? '' : b.word || '';
    el.replaceChildren(pic(b.icon, 18), ...(word ? [h('span', { class: b.spareText ? 'word spare-text' : 'word' }, word)] : []), ...(b.count ? [h('i', { class: 'cv-count' }, String(b.count))] : []));
  }

  /** The recording of the screen that waits: what it is, Delete, Send. */
  screen(s) {
    const what = JSON.stringify(s || null);
    if (what === this.wasStrip) return;
    this.wasStrip = what;
    this.strip.classList.toggle('hidden', !s);
    if (!s) return void this.strip.replaceChildren();
    const button = (act, text, title, more = {}) => h('button', { type: 'button', 'data-act': act, 'data-arg': JSON.stringify(s.id), title, ...more }, text);
    if (s.choose) return void this.strip.replaceChildren(
      h('span', { class: 'cv-strip-text' }, h('b', null, 'Send to:')),
      ...s.choose.map((c) => h('button', { type: 'button', 'data-act': 'screenTo', 'data-arg': JSON.stringify(c.a), title: c.title, class: 'send' }, c.name)),
      button('screenSend', 'Cancel', 'Not now'),
    );
    this.strip.replaceChildren(
      h('span', { class: 'cv-strip-text', title: s.text + (s.note ? ' · ' + s.note : '') }, h('b', null, s.text), s.note ? ' · ' + s.note : ''),
      button('screenDelete', 'Delete', 'Delete the video. Your words stay here'),
      ...(s.send ? [button('screenSend', s.send, s.title, { class: 'send', disabled: s.sending })] : []),
    );
  }

  // ---------------------------------------------------------------- what can be chosen

  pick(p) {
    const what = JSON.stringify(p);
    if (what === this.wasPicker) return;
    this.wasPicker = what;
    this.picker.classList.toggle('hidden', !p);
    this.sheet.classList.toggle('covered', !!p && this.over);
    if (!p) return void this.picker.replaceChildren();
    this.picker.replaceChildren(
      h('div', { class: 'cv-picker-title' }, p.title),
      h('div', { class: 'cv-choices' }, p.choices.map((c) => h('button', { type: 'button', class: 'cv-choice' + (c.on ? ' on' : ''), 'data-act': c.act, 'data-arg': c.arg === undefined ? null : JSON.stringify(c.arg), title: c.title }, c.icon ? pic(c.icon, 16) : null, h('span', null, c.text)))),
    );
  }

  tab(t) {
    const what = JSON.stringify(t);
    if (what === this.wasTabs) return;
    this.wasTabs = what;
    this.tabs.classList.toggle('hidden', !t);
    if (!t) return;
    const one = (name, on, dot, word) => h('button', { type: 'button', role: 'tab', 'aria-selected': String(on), class: (on ? 'on ' : '') + 'cv-tab ' + name, 'data-act': 'tab', 'data-arg': JSON.stringify(name) }, word, dot ? h('i', { class: 'cv-new', title: 'New' }) : null);
    this.tabs.replaceChildren(one('text', t.text, t.textDot, 'Text'), one('chat', !t.text, t.chatDot, 'Chat'));
  }

  // ---------------------------------------------------------------- the text, the chat

  content(s) {
    const { sheet, chat, hint } = s.places, part = sheet || chat || { rows: [] };
    this.sheet.classList.toggle('paper', !!sheet);
    this.headOf(sheet && sheet.head);
    const place = sheet ? 't' + sheet.key : 'chat', steady = !sheet && !!chat && !!chat.steady;
    this.still.on(steady);
    const end = this.body.scrollHeight - this.body.scrollTop - this.body.clientHeight < 48;
    const keys = part.rows.map((r) => {
      if (typeof r === 'string') return r;
      this.data.set(r.key, r);
      const el = this.shown.get(r.key);
      if (el) this.fill(el, r);
      return r.key;
    });
    const want = new Set(keys);
    for (const [k, el] of this.shown)
      if (!want.has(k)) {
        el.remove();
        this.shown.delete(k);
      }
    let at = this.list.firstChild;
    for (const k of keys) {
      let el = this.shown.get(k);
      if (!el) {
        const r = this.data.get(k);
        if (!r) continue; // Not known here (it can't be): the next change brings it.
        el = h('div');
        this.fill(el, r);
        this.shown.set(k, el);
      }
      if (el === at) at = at.nextSibling;
      else this.list.insertBefore(el, at);
    }
    let note = this.list.querySelector('.cv-hint');
    if (!keys.length && hint) {
      if (!note) this.list.append((note = h('div', { class: 'cv-hint' })));
      if (note.textContent !== hint) note.textContent = hint;
    } else if (note) note.remove();
    if (steady) this.still.place(place !== this.place);
    else if (place !== this.place) this.body.scrollTop = sheet && sheet.start ? 0 : this.body.scrollHeight;
    else if (end && !(sheet && sheet.start)) this.body.scrollTop = this.body.scrollHeight;
    this.place = place;
  }

  toEnd() {
    this.place = '';
  }

  headOf(head) {
    const what = JSON.stringify(head || null);
    if (what === this.wasHead) return;
    this.wasHead = what;
    const any = !!head && !!(head.what || head.count || (head.tools && !this.over));
    this.head.classList.toggle('hidden', !any);
    if (!any) return;
    const arrow = (to, name, word) => h('button', { type: 'button', class: 'cv-arrow', disabled: to === null, 'data-act': 'version', 'data-arg': JSON.stringify(to), title: word, 'aria-label': word }, name);
    this.head.replaceChildren(
      ...[
        h('span', { class: 'cv-what' }, head.what),
        head.several ? arrow(head.back, '‹', 'The version before') : null,
        head.count ? h('span', { class: 'cv-count' }, head.count) : null,
        head.several ? arrow(head.forward, '›', 'The next version') : null,
        h('span', { class: 'cv-gap' }),
        head.tools && !this.over ? h('button', { type: 'button', class: 'cv-tool', 'data-act': 'edit', title: 'Change the text by hand; what was there stays as another version' }, pic('edit', 16), h('span', null, 'Change')) : null,
        head.tools && !this.over ? h('button', { type: 'button', class: 'cv-tool', 'data-act': 'copy', title: 'Copy this text' }, pic('copy', 16), h('span', null, 'Copy')) : null,
      ].filter(Boolean),
    );
  }

  fill(el, r) {
    if (r.k === 'page') {
      el.className = 'cv-page';
      return this.words(el, r.text, r.pale);
    }
    if (r.k === 'gap') {
      el.className = 'cv-gapline';
      return el.replaceChildren(h('span', null, r.text), ...(r.again ? [' ', h('button', { type: 'button', class: 'cv-again', 'data-act': 'again', 'data-arg': r.id === undefined ? '0' : JSON.stringify(r.id) }, 'Try again')] : []));
    }
    if (r.k === 'waits') {
      el.className = 'cv-line robot';
      el.style.setProperty('--c', r.robot.color);
      return el.replaceChildren(face(r.robot, r.who), h('div', { class: 'cv-bubble' }, r.text ? h('span', { class: 'cv-mark' }, r.text) : h('span', { class: 'cv-dots', 'aria-label': r.who + ' is answering' }, h('i'), h('i'), h('i'))));
    }
    if (r.robot) el.style.setProperty('--c', r.robot.color);
    if (r.k === 'chip') {
      el.className = 'cv-line robot';
      return el.replaceChildren(r.follows ? h('span', { class: 'cv-face' }) : face(r.robot, r.robot.name), h('button', { type: 'button', class: 'cv-chip', 'data-act': 'version', 'data-arg': JSON.stringify(r.id) }, h('b', null, r.title), ' · Show the text', r.fresh ? h('i', { class: 'cv-new' }) : null));
    }
    el.className = 'cv-line ' + r.from + (r.follows ? ' follows' : '');
    const said = h('div', { class: 'cv-said' });
    // In a pair the two lie over each other: only their words take the mouse, so both can be selected.
    const into = (box) => (r.pair ? box.appendChild(h('span', { class: 'cv-w' })) : box);
    if (r.blocks) said.append(...blocks(r.blocks));
    else this.words(into(said), r.text, r.pale);
    const other = r.tr || r.pair ? h('div', { class: 'cv-tr' }) : null;
    if (r.tr) this.words(into(other), r.tr, r.trPale);
    else if (other) other.append(h('span', { class: 'cv-later' }, r.trWaits ? '…' : r.trNote || ''));
    const pair = r.pair ? h('div', { class: 'cv-pair' + (r.tr ? '' : ' alone'), style: this.still.tall(el) }, said, other) : null;
    const tools = !this.over && r.id
      ? h('div', { class: 'cv-tools' },
          h('button', { type: 'button', 'data-act': 'copyMessage', 'data-arg': JSON.stringify(r.id), title: 'Copy' }, pic('copy', 16)),
          h('button', { type: 'button', 'data-act': 'edit', 'data-arg': JSON.stringify(r.id), title: 'Edit' }, pic('edit', 16)),
          r.from === 'robot' ? h('button', { type: 'button', 'data-act': 'asText', 'data-arg': JSON.stringify(r.id), title: 'Use as the text' }, pic('insert', 16)) : null)
      : null;
    el.replaceChildren(
      ...[
        r.from === 'robot' ? (r.follows ? h('span', { class: 'cv-face' }) : face(r.robot, r.robot.name)) : null,
        h('div', { class: 'cv-col' },
          h('div', { class: 'cv-bubble' }, r.number && !r.follows ? h('div', { class: 'cv-name' }, r.name) : null, ...(pair ? [pair] : [said, other])),
          r.files ? h('div', { class: 'cv-mark' }, pic('clip', 13), ' ' + r.files) : null,
          r.mark ? (r.bad ? h('button', { type: 'button', class: 'cv-mark bad', 'data-act': 'again', 'data-arg': JSON.stringify(r.id) }, r.mark + ' ', h('u', null, 'Try again')) : h('div', { class: 'cv-mark' }, r.mark)) : null),
        tools,
      ].filter(Boolean),
    );
    return undefined;
  }

  /** The certain words stay the same text node while more come: a selection in them lives on. */
  words(el, text, pale) {
    const sure = pale ? text.slice(0, -pale) : text, last = pale ? text.slice(-pale) : '';
    let a = el.firstChild, b = a && a.nextSibling;
    if (!a || a.nodeType !== 3) {
      el.replaceChildren((a = document.createTextNode('')));
      b = null;
    }
    if (a.data !== sure) {
      if (sure.startsWith(a.data)) a.appendData(sure.slice(a.data.length));
      else a.data = sure;
    }
    if (!last) return void (b && b.remove());
    if (!b) el.append((b = h('span', { class: 'cv-pale' })));
    if (b.textContent !== last) b.textContent = last;
  }
}

/**
 * While somebody reads a translation along, what stands there keeps its place. The view moves on only
 * when a new bubble begins too far down for it, or when the words would run out of it; then so far that
 * there is room for the next ones. Folded there is room for a line or two: there it goes with the line
 * the translation is at, which comes behind the original. What changes further up, a translation that came late, moves
 * nothing below it. Scrolled up, it stays until you are back at the end.
 */
class Still {
  constructor(body, list) {
    Object.assign(this, { body, list, is: false, away: false, y: 0, cur: null, top: 0, at: 0, byHand: -1e9, held: false, wide: 0 });
    this.room = h('div', { class: 'cv-room' });
    for (const e of ['wheel', 'pointerdown', 'touchmove', 'keydown']) body.addEventListener(e, () => (this.byHand = performance.now()), { passive: true });
    // Held, a scroll bar can be pulled for as long as you like.
    body.addEventListener('pointerdown', () => (this.held = true), { passive: true });
    for (const e of ['pointerup', 'pointercancel']) window.addEventListener(e, () => { if (this.held) this.byHand = performance.now(); this.held = false; });
    body.addEventListener('pointermove', (e) => { if (e.buttons) this.held = true; }, { passive: true });
    body.addEventListener('scroll', () => {
      // Going down is never away: it may be the view itself, on its way to a new bubble.
      const up = body.scrollTop < this.at;
      this.at = body.scrollTop;
      if (!this.is || (!this.held && performance.now() - this.byHand > 1500)) return;
      if (body.scrollTop >= this.y - 24) this.away = false;
      else if (up) this.away = true;
    });
    new ResizeObserver(() => {
      if (!this.is) return;
      requestAnimationFrame(() => this.is && this.place(false));
    }).observe(body);
  }

  on(is) {
    if (is === this.is) return;
    this.is = is;
    this.away = false;
    this.cur = null;
    this.body.classList.toggle('steady', is);
    if (is) {
      this.y = this.body.scrollTop;
      this.wide = this.body.clientWidth;
      this.body.append(this.room);
    } else {
      this.room.remove();
      for (const el of this.list.children) this.short(el);
    }
  }

  /** A pair never gets lower while it is steady: the last words come and go. */
  tall(el) {
    return this.is && el.tall ? `min-height: ${el.tall}px` : null;
  }

  short(el) {
    el.tall = 0;
    const p = el.querySelector('.cv-pair');
    if (p) p.style.minHeight = '';
  }

  /** anew: this chat has just come into view. */
  place(anew) {
    const { body, list } = this, H = body.clientHeight, cur = list.lastElementChild;
    if (this.wide !== body.clientWidth) for (const el of list.children) this.short(el); // Its lines are others now.
    this.wide = body.clientWidth;
    if (!H || !cur) return;
    for (const el of list.children) {
      const p = el.querySelector('.cv-pair');
      if (p) el.tall = Math.max(el.tall || 0, p.offsetHeight);
    }
    const top = cur.offsetTop - list.offsetTop, bottom = top + cur.offsetHeight, begins = cur !== this.cur;
    const low = H < 150; // Folded: a pair or two.
    if (anew) this.away = false;
    // Something above it grew: what is read stays where it is on the screen.
    if (!begins && top !== this.top && !this.away) this.go(this.y + top - this.top, false);
    this.cur = cur;
    this.top = top;
    const p = cur.querySelector('.cv-pair'), last = p ? PITCH + 14 : Math.min(cur.offsetHeight, H);
    const read = low && p ? this.reads() : null;
    let to = this.y;
    if (read !== null) to = read;
    else if (anew) to = Math.max(0, bottom - H * (low ? 1 : 0.6));
    else if (begins && !low && top + ROOM > to + H) to = Math.min(top - 4, top + Math.max(ROOM, H * 0.5) - H);
    if (read === null && bottom - to > H) to = low ? Math.max(begins ? top : 0, bottom - Math.min(last, H)) : Math.max(to, bottom - Math.max(H * 0.55, Math.min(last, H)));
    if (!p) to = Math.min(to, Math.max(0, top - 4)); // An answer is read from its beginning.
    if (bottom < to + 20) to = Math.max(0, bottom - H * 0.55); // What stood there is gone.
    if (read === null && to !== this.y) to = Math.min(this.whole(to, (begins ? Math.max(top + ROOM, bottom) : bottom + PITCH) - H), Math.max(to, top - 4));
    if (this.away) this.space(Math.max(to, body.scrollTop));
    else if (Math.abs(to - this.y) >= 1) this.go(to, !anew);
    else this.space(this.y);
  }

  /** So far that the line the translation is at is the last one that fits, and those before it can still be read. A new bubble counts from its first translated word on, or once it has more than one line without. */
  reads() {
    let at = null;
    const fit = Math.max(1, Math.floor((this.body.clientHeight + 8) / PITCH)); // 8: what is free over the first line and under the last one.
    for (const el of this.list.children) {
      const p = el.querySelector('.cv-pair');
      if (!p) continue;
      const tr = p.querySelector('.cv-tr'), later = tr.querySelector('.cv-later'), lines = Math.round((later ? p.querySelector('.cv-said') : tr).offsetHeight / PITCH);
      if (at === null || !later || later.textContent || lines > 1) at = p.getBoundingClientRect().top - this.list.getBoundingClientRect().top + Math.max(0, lines - fit) * PITCH + 2;
    }
    return at;
  }

  /** Not through the middle of a line: from its beginning, as long as that leaves the room it was moved for. */
  whole(to, least) {
    const from = this.list.getBoundingClientRect().top;
    for (const p of this.list.querySelectorAll('.cv-pair')) {
      const top = p.getBoundingClientRect().top - from, into = to - top + 3;
      if (into <= 0 || into >= p.offsetHeight) continue;
      const line = top + Math.floor(into / PITCH) * PITCH - 3;
      return line >= least ? line : line + PITCH;
    }
    return to;
  }

  /** Just so much room under it that it can stand there. */
  space(y) {
    this.room.style.height = Math.max(0, Math.ceil(y + this.body.clientHeight - (this.list.offsetTop - this.body.offsetTop + this.list.offsetHeight))) + 'px';
  }

  go(y, gently) {
    this.y = Math.max(0, Math.round(y));
    this.held = false;
    this.byHand = -1e9; // From here on it is the view that moves.
    this.space(this.y);
    this.body.scrollTo({ top: this.y, behavior: gently && !matchMedia('(prefers-reduced-motion: reduce)').matches ? 'smooth' : 'instant' });
  }
}
/** A line of the original and one of its translation (chat-view.css, .cv-pair), px. */
const PITCH = 44;
/** What a bubble usually takes: three of them, and its edges. */
const ROOM = 3 * PITCH + 28;

const face = (r, name) => h('span', { class: 'cv-face', title: name, svg: robot(r.image, 20) });

/** Markdown as core/markdown.js cut it up. */
function blocks(all) {
  return all.map((b) => {
    if (b.kind === 'RULE') return h('hr');
    const el = h(b.kind === 'CODE' ? 'pre' : 'div', { class: 'md-' + b.kind.toLowerCase() + (b.gap ? ' md-gap' : '') });
    if (b.kind === 'ITEM') {
      el.style.paddingLeft = 18 + b.depth * 16 + 'px';
      el.append(h('span', { class: 'md-mark' }, b.mark));
    }
    for (const r of b.runs) {
      let x = document.createTextNode(r.text);
      if (r.code && b.kind !== 'CODE') x = h('code', null, x);
      if (r.bold) x = h('b', null, x);
      if (r.italic) x = h('i', null, x);
      if (r.gone) x = h('s', null, x);
      if (r.link) x = h('a', { href: '#', 'data-url': r.link, title: r.link }, x);
      el.append(x);
    }
    return el;
  });
}
