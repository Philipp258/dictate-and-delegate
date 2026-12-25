'use strict';
// A conversation on screen, for the translator's window, the small floating one and past
// conversations in the transcripts: bubbles of pairs (what was said, its translation), where an
// original never takes more than one line, and text that stays still while it's read. The rules are
// in docs/translator-behaviour.md, "On screen".

const Bubbles = (() => {
  const el = (tag, cls, ...kids) => {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    for (const k of kids) if (k != null) e.append(k);
    return e;
  };
  const realWords = (x) => (x || '').split(/\s+/).filter((w) => w.replace(/[.,!?¿¡…—-]/g, '').length > 1).length;

  // ---------------------------------------------------------------- one line per original

  let widths = {};
  function charWidth(px, bold) {
    const key = px.toFixed(1) + (bold ? 'b' : '');
    if (!widths[key]) {
      const c = (charWidth.canvas = charWidth.canvas || document.createElement('canvas')).getContext('2d');
      c.font = `${bold ? '600 ' : ''}${px}px ${getComputedStyle(document.body).fontFamily}`;
      const sample = 'Pero ahora la mayoría de los quesos que están vendiendo, and the weather was good für die Zeit.';
      widths[key] = c.measureText(sample).width / sample.length;
    }
    return widths[key];
  }

  const JOINERS = new Set('y e o u que porque pero cuando donde como si and or but because when where that which und oder aber weil wenn dass als et ou mais parce quand qui ve ama çünkü'.split(' '));
  /** Where a line may end: [position, 3 sentence, 2 comma, 1.5 before "and", 1 any space]. */
  function marks(text) {
    const out = [];
    for (let i = 0; i < text.length; i++) {
      if (text[i + 1] !== ' ') continue;
      const next = (text.slice(i + 2).match(/^[^\s.,;:!?]+/) || [''])[0].toLowerCase();
      out.push([i + 1, /[.!?…]/.test(text[i]) ? 3 : /[,;:—–]/.test(text[i]) ? 2 : JOINERS.has(next) ? 1.5 : 1]);
    }
    return out;
  }

  /** Balanced: as many lines as needed, each cut near its share, at the best mark there. */
  function cutPoints(text, max) {
    const all = marks(text),
      cuts = [];
    let start = 0;
    while (text.length - start > max) {
      const n = Math.ceil((text.length - start) / max),
        target = start + (text.length - start) / n;
      let can = all.filter((m) => m[0] > start + 6 && m[0] - start <= max && text.length - m[0] <= max * (n - 1));
      if (!can.length) can = all.filter((m) => m[0] > start + 6 && m[0] - start <= max);
      if (!can.length) break; // No spaces: it wraps rather than cutting a word.
      const bonus = { 3: 0.45, 2: 0.3, 1.5: 0.15, 1: 0 };
      const score = (m) => Math.abs(m[0] - target) / max - bonus[m[1]];
      const best = can.reduce((x, y) => (score(y) < score(x) ? y : x));
      cuts.push(best);
      start = best[0];
    }
    return cuts;
  }

  /** The matching places in the translation; null where there's none. */
  function cutTranslation(tr, length, cuts) {
    const all = marks(tr),
      out = [];
    let last = 0;
    cuts.forEach(([pos, kind], k) => {
      const want = (pos / length) * tr.length,
        left = cuts.length - k - 1;
      const can = all.filter((m) => m[0] > last + 2 && tr.length - m[0] > 2 * left + 2 && Math.abs(m[0] - want) < tr.length * 0.3);
      if (!can.length) return out.push(null);
      const score = (m) => Math.abs(m[0] - want) / tr.length - (Math.floor(m[1]) === Math.floor(kind) ? 0.12 : 0) - (m[1] > 1 ? 0.03 : 0) - (m[1] === 1.5 && kind === 1.5 ? 0.1 : 0); // "y" belongs to "und".
      const best = can.reduce((a, b) => (score(b) < score(a) ? b : a));
      out.push(best[0]);
      last = best[0];
    });
    return out;
  }

  const pieces = (text, at) => {
    const out = [];
    let a = 0;
    for (const p of at) {
      out.push(text.slice(a, p).trim());
      a = p;
    }
    out.push(text.slice(a).trim());
    return out;
  };

  /** [[part of the original, part of the translation]]; a translation of null is still coming. */
  function splitPair(orig, tr, max, live = false) {
    orig = (orig || '').trim();
    const ratio = tr ? Math.max(1, tr.length / Math.max(1, orig.length)) : 1;
    const room = Math.max(16, Math.min(max.o, Math.floor(max.t / ratio)));
    let cuts = cutPoints(orig, room);
    if (!cuts.length) return [[orig, tr]];
    const at = (cs) => cs.map((c) => c[0]);
    if (!tr) return pieces(orig, at(cuts)).map((o) => [o, tr]);
    if (live) {
      // The translation lags behind the words: filled in from the top.
      const os = pieces(orig, at(cuts)),
        ts = pieces(tr, at(cutPoints(tr, max.t)));
      while (ts.length > os.length) {
        const x = ts.pop();
        ts[ts.length - 1] += ' ' + x;
      }
      return os.map((o, i) => [o, ts[i] || null]);
    }
    const tc = cutTranslation(tr, orig.length, cuts);
    cuts = cuts.filter((_, i) => tc[i] != null);
    const ts = pieces(tr, tc.filter((x) => x != null));
    const out = pieces(orig, at(cuts)).map((o, i) => [o, ts[i] || '']);
    // A translation much shorter than its original isn't chopped into single words.
    for (let i = out.length - 1; i > 0; i--)
      if ((realWords(out[i][1]) < 2 && realWords(out[i][0]) >= 3) || (realWords(out[i - 1][1]) < 2 && realWords(out[i - 1][0]) >= 3)) {
        out[i - 1] = [out[i - 1][0] + ' ' + out[i][0], (out[i - 1][1] + ' ' + out[i][1]).trim()];
        out.splice(i, 1);
      }
    return out;
  }

  /** Pieces of 1 or 2 words go with their neighbour, while it's still one line. */
  function join(parts, max) {
    const out = [];
    for (const p of parts) {
      let k = out.length - 1;
      if (!p.reaction) while (k >= 0 && out[k].reaction) k--;
      const prev = out[k];
      const short = (x) => realWords(x.text) <= 2;
      if (prev && !prev.reaction && !p.reaction && prev.state !== 'failed' && p.state !== 'failed' && prev.lang === p.lang && prev.state === p.state && (short(prev) || short(p)) && (prev.text + ' ' + p.text).length <= max)
        out[k] = { ...prev, text: prev.text + ' ' + p.text, tr: ((prev.tr || '') + ' ' + (p.tr || '')).trim() };
      else out.push(p);
    }
    return out;
  }

  // ---------------------------------------------------------------- bubbles

  /** Items as bubbles: lines of one group together, with the words still being spoken where they'll end up. */
  function groups(view) {
    const out = [];
    for (const x of view.items) {
      const prev = out.length && out[out.length - 1];
      if (x.kind === 'note' || x.kind === 'gap') out.push(x);
      else if (prev && prev.lines && x.group && prev.group === x.group) prev.lines.push(x);
      else out.push({ lines: [x], group: x.group });
    }
    const p = view.partial;
    if (p || view.speaking) {
      const at = p ? p.joins : view.openTurn;
      let g = null;
      for (let i = out.length - 1; at && i >= 0 && !g; i--) if (out[i].lines && out[i].group === at) g = out[i];
      // Words can only go on in the newest bubble, or the text would grow above what's being read.
      if (!g || out.slice(out.indexOf(g) + 1).some((x) => x.lines)) out.push((g = { lines: [], group: 0, fresh: true }));
      if (p) g.live = p;
      else g.speaking = true;
    }
    return out;
  }

  const time = (ms) => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });

  function gap(x) {
    if (x.paused) return el('div', 'bgap', `Paused ${time(x.at)} to ${time(x.to)}`);
    const lost = Math.round((x.lostMs || 0) / 1000);
    return el('div', 'bgap' + (lost ? ' bad' : ''), `Connection lost ${time(x.at)} to ${time(x.to)}, ` + (lost ? `about ${lost} s of speech missing` : 'nothing missed'));
  }

  const READ = {
    other: 'Not read aloud: the other person started speaking',
    stopped: 'Reading stopped: someone started speaking',
    muted: 'Not read aloud: muted',
    paused: 'Not read aloud: paused',
    failed: "Couldn't be read aloud",
  };

  /** view: { items, partial, speaking, openTurn, mine, theirs, mode }; opts: { max, retry(id), names }. */
  function bubble(g, view, { max, retry = null, names = { me: 'You', them: 'Partner' } }) {
    if (g.kind === 'gap') return gap(g);
    if (g.kind === 'note') {
      const b = el('div', 'bnote' + (g.greeting ? ' greeting' : ''));
      if (g.better) {
        const fix = el('div', 'fix', g.said + ' → ');
        fix.append(el('b', '', g.better));
        b.append(fix);
      }
      if (g.mine) b.append(el('div', 'bmine' + (g.better ? ' why' : ''), g.mine));
      if (g.theirs && g.theirs !== g.mine) b.append(el('div', 'btheirs', g.theirs));
      return b;
    }
    const first = g.lines.find((l) => !l.reaction) || g.lines[0] || g.live || {};
    const who = first.who || 'unsure';
    const box = el('div', 'bub ' + (who === 'unsure' && (first.lang === view.mine) ? 'me unsure' : who === 'unsure' ? 'them unsure' : who));
    const pair = (orig, tr, lang, live, failed) => {
      const mine = who === 'src' ? false : lang ? lang === view.mine : who === 'me';
      const o = el('div', (mine ? 'bmine' : 'btheirs') + ' orig' + (live ? ' live' : ''), orig);
      const d = el('div', 'pair', o);
      if (tr === '') {
        o.classList.add('only');
        return d;
      }
      const t = el('div', (mine ? 'btheirs' : 'bmine') + ' tr' + (live ? ' live' : ''), tr == null && !failed ? '…' : tr);
      if (failed) {
        t.classList.add('failed');
        t.append("⚠ Couldn't be translated. ");
        if (retry && failed !== true) {
          const b = el('button', 'link', 'Try again');
          b.addEventListener('click', () => retry(failed));
          t.append(b);
        }
      }
      d.append(t);
      return d;
    };
    const chip = (text, by) => el('div', 'chip ' + by, el('b', null, (names[by] || '') + (names[by] ? ': ' : '')), text);
    for (const l of join(g.lines, max.o)) {
      if (l.reaction) box.append(chip(l.text, l.who));
      else if (l.state === 'failed') box.append(pair(l.text, null, l.lang, false, l.id || true));
      else for (const [o, t] of splitPair(l.text, !l.to && !l.tr ? '' : l.tr || (l.state === 'waiting' ? null : ''), max)) box.append(pair(o, t, l.lang));
    }
    const p = g.live;
    if (p && p.reaction) box.append(chip(p.text, p.who));
    else if (p) {
      const none = view.mode === 'talk' ? view.mine === view.theirs : p.lang === view.mine;
      for (const [o, t] of splitPair(p.text, p.tr || (none ? '' : null), max, true)) box.append(pair(o, t, p.lang, true));
    }
    if (g.speaking) box.append(el('div', 'speaking', 'Someone is speaking…'));
    const read = g.lines.map((l) => l.read).filter(Boolean).pop();
    if (read === 'now') box.append(el('div', 'bread', '🔊 Reading aloud'));
    else if (READ[read]) box.append(el('div', 'bread', READ[read]));
    return box;
  }

  function maxChars(width, orig, tr) {
    const fit = (px, bold) => Math.max(20, Math.floor((width / charWidth(px, bold)) * 0.9));
    return { o: fit(orig, false), t: fit(tr, true) };
  }

  /**
   * Keeps a scrolling element showing a conversation. Only bubbles that changed are drawn again.
   * The view moves only when a new bubble begins (it starts in free space, 40 % of the height) or
   * when the space under the current one runs out; scrolled up, it stays and onAway(true) offers
   * the way back.
   */
  class Stream {
    constructor(scroller, { retry, names, onAway = () => {}, sizes = [14, 15], inset = 40, share = 0.78, last = 0, still = false } = {}) {
      Object.assign(this, { scroller, retry, names, onAway, sizes, inset, share, last, still });
      this.box = el('div', 'stream');
      this.space = el('div', 'space');
      scroller.replaceChildren(this.box, this.space);
      this.shown = [];
      this.follow = true;
      this.setTo = 0;
      for (const w of ['wheel', 'touchmove', 'keydown', 'pointerdown']) scroller.addEventListener(w, () => (this.userAt = performance.now()), { passive: true });
      scroller.addEventListener('scroll', () => {
        if (performance.now() - (this.userAt || -1e9) > 1500) return;
        this.away(scroller.scrollTop < this.setTo - 60);
        if (this.follow) this.setTo = Math.max(this.setTo, scroller.scrollTop);
      });
      new ResizeObserver(() => {
        if (this.width === scroller.clientWidth) return this.place(false);
        this.width = scroller.clientWidth;
        this.shown = [];
        if (this.view) this.draw(this.view);
      }).observe(scroller);
    }

    away(on) {
      this.follow = !on;
      this.onAway(on);
    }

    draw(view) {
      this.view = view;
      const subs = view.mode === 'listen';
      const max = maxChars((this.scroller.clientWidth - this.inset) * (subs ? 1 : this.share) - 28, this.sizes[0], this.sizes[1]);
      let gs = groups(view);
      if (this.last) gs = gs.filter((g) => !g.greeting).slice(-this.last);
      const before = this.shown.length;
      const sigs = gs.map((g) => JSON.stringify(g));
      sigs.forEach((s, i) => {
        if (this.shown[i] === s) return;
        const b = bubble(gs[i], view, { max, retry: this.retry, names: this.names });
        if (this.box.children[i]) this.box.children[i].replaceWith(b);
        else this.box.append(b);
      });
      while (this.box.children.length > sigs.length) this.box.lastChild.remove();
      this.shown = sigs;
      this.place(sigs.length > before);
    }

    place(starts, again = false) {
      const s = this.scroller,
        cur = this.box.lastElementChild;
      const free = Math.round(s.clientHeight * 0.4);
      this.space.style.height = (this.last || this.still ? 0 : free) + 'px';
      if (this.still) return; // A past conversation: read from the top.
      if (!cur || !this.follow) return;
      if (this.last) return void (s.scrollTop = s.scrollHeight);
      const top = cur.offsetTop,
        bottom = top + cur.offsetHeight;
      const to = (y) => {
        s.scrollTop = Math.max(0, y);
        this.setTo = s.scrollTop;
      };
      if (again || (starts && top - (s.clientHeight - free) > s.scrollTop)) to(top - (s.clientHeight - free));
      if (bottom - s.scrollTop > s.clientHeight - free * 0.4) to(bottom - (s.clientHeight - free));
    }

    newest() {
      this.away(false);
      this.place(false, true);
    }

    clear() {
      this.shown = [];
      this.box.replaceChildren();
      this.setTo = 0;
      this.away(false);
    }
  }

  return { Stream, splitPair, groups, time };
})();
if (typeof module !== 'undefined') module.exports = Bubbles;
