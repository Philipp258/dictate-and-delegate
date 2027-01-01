'use strict';
// What every page of the app's window uses: the way to the main process, dialogs, money and time,
// shortcuts, and the parts a page is made of. Everything goes through dd.invoke('api', …)
// (src/main/api.js); changes arrive as dd.on('event', name, payload).

const contentEl = document.getElementById('page');
const toastEl = document.getElementById('toast');
const modalEl = document.getElementById('modal');

/** The app's state from main (api.state()), read again with each page. */
let S = null;

const ui = { page: '', params: {}, stack: [], renderToken: 0, usageMonth: 0, modelsSort: 'recommended', modelsQuery: '', refineOpenRouterTab: false, refineQuery: '', refineData: null, notice: null, explain: false, beforeLeave: null, timers: [] };

async function api(method, ...args) {
  const r = await dd.invoke('api', method, ...args);
  if (!r || r.ok !== true) throw new Error((r && r.error) || 'No answer');
  return r.value;
}

/** Runs an API call for a button: disabled meanwhile; a failure is shown as a toast. */
async function attempt(button, fn) {
  if (button) button.disabled = true;
  try {
    return await fn();
  } catch (e) {
    toast(e.message);
    return undefined;
  } finally {
    if (button && button.isConnected) button.disabled = false;
  }
}

/** A click that calls the API: a failure toasts, then `then` runs (the page again, by default). */
const openUrl = (url) => act(() => api('openExternal', url), null);

async function act(fn, then = () => render()) {
  const r = await attempt(null, fn);
  if (then) then(r);
  return r;
}

function toast(message) {
  if (!message) return;
  toastEl.textContent = message;
  toastEl.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => toastEl.classList.remove('show'), Math.min(8000, 2600 + message.length * 30));
}

/**
 * A small dialog: resolves true for the first button, false for Cancel/Keep or Escape. text: a field with that in it, whose
 * content the first button resolves. checks: [{ key, label, checked }] adds a box each; the first button then resolves { key: ticked }.
 */
function confirmDialog({ title, message = '', ok = 'OK', cancel = 'Cancel', danger = false, checks = null, text = null }) {
  return new Promise((resolve) => {
    const done = (v) => {
      modalEl.classList.add('hidden');
      modalEl.replaceChildren();
      document.removeEventListener('keydown', onKey, true);
      resolve(v);
    };
    const onKey = (e) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        done(false);
      } else if (field && e.key === 'Enter' && (e.metaKey || e.ctrlKey)) done(answer());
    };
    const boxes = (checks || []).map((c) => [c.key, h('input', { type: 'checkbox', checked: c.checked }), c.label]);
    const field = text === null ? null : h('textarea', { rows: 9, class: 'editor', 'aria-label': title, value: text });
    const answer = () => (field ? field.value : checks ? Object.fromEntries(boxes.map(([key, input]) => [key, input.checked])) : true);
    const okBtn = h('button', { class: 'btn primary' + (danger ? ' recording' : ''), onclick: () => done(answer()) }, ok);
    modalEl.replaceChildren(
      h('div', { class: 'dialog' }, h('h2', { text: title }), message ? h('p', { class: 'pre', text: message }) : null, field, boxes.map(([, input, text]) => h('label', { class: 'check' }, input, text)), h('div', { class: 'btns' }, cancel ? h('button', { class: 'btn outline', onclick: () => done(false) }, cancel) : null, okBtn)),
    );
    modalEl.classList.remove('hidden');
    document.addEventListener('keydown', onKey, true);
    (field || okBtn).focus();
  });
}

// ------------------------------------------------------------------ money, time, keys

function money(value, decimals) {
  if (S && S.cloud && S.cloud.on) return `${((Number(value) || 0) * 1000).toLocaleString('en-US', { maximumFractionDigits: 1 })} credits`; // As core/money.js.
  return new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: decimals, maximumFractionDigits: decimals }).format(Number(value) || 0);
}

function exact(value) {
  const s = (Number(value) || 0).toFixed(6).replace(/0+$/, '');
  const dot = s.indexOf('.');
  return money(value, Math.max(4, Math.min(6, dot < 0 ? 0 : s.length - dot - 1)));
}

const two = (n) => String(n).padStart(2, '0');
const clock = (ms) => {
  const d = new Date(ms);
  return two(d.getHours()) + ':' + two(d.getMinutes()) + ':' + two(d.getSeconds());
};
const timeShort = (ms) => new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
const dateTime = (ms) => new Date(ms).toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' });
const dateTimeShort = (ms) => new Date(ms).toLocaleString([], { dateStyle: 'short', timeStyle: 'short' });

function dayStart(ms) {
  const d = new Date(ms);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}

function dayLabel(ms) {
  const days = Math.round((dayStart(Date.now()) - dayStart(ms)) / 86_400_000);
  if (days === 0) return 'Today';
  if (days === 1) return 'Yesterday';
  return new Date(ms).toLocaleDateString([], { dateStyle: 'medium' });
}

function monthName(monthsAgo) {
  const d = new Date();
  d.setDate(1);
  d.setMonth(d.getMonth() - monthsAgo);
  const name = d.toLocaleDateString('en-US', { month: 'long' });
  return monthsAgo === 0 ? name : name + ' ' + d.getFullYear();
}


const KEY_CODES = {
  Space: 'Space', Enter: 'Return', Tab: 'Tab', Backspace: 'Backspace', Delete: 'Delete', ArrowUp: 'Up', ArrowDown: 'Down',
  ArrowLeft: 'Left', ArrowRight: 'Right', Home: 'Home', End: 'End', PageUp: 'PageUp', PageDown: 'PageDown', Minus: '-',
  Equal: '=', BracketLeft: '[', BracketRight: ']', Semicolon: ';', Quote: "'", Comma: ',', Period: '.', Slash: '/',
  Backslash: '\\', Backquote: '`',
};

/** The key combination of a keydown as an Electron accelerator: {accel}, {error}, or null (only modifiers so far). */
function accelFromEvent(e) {
  const code = e.code || '';
  let key = null;
  if (/^Key[A-Z]$/.test(code)) key = code.slice(3);
  else if (/^Digit[0-9]$/.test(code)) key = code.slice(5);
  else if (/^F([1-9]|1[0-9]|2[0-4])$/.test(code)) key = code;
  else key = KEY_CODES[code] || null;
  if (!key) return null;
  const mods = [];
  if (e.ctrlKey) mods.push('Control');
  if (e.altKey) mods.push('Alt');
  if (e.shiftKey) mods.push('Shift');
  if (e.metaKey) mods.push(S.mac ? 'Command' : 'Super');
  if (!mods.length && !/^F\d+$/.test(key)) return { error: (S.mac ? 'Use the key with at least one of ⌘ ⌥ ⌃ ⇧.' : 'Use the key together with Ctrl, Alt, Shift or the Windows key.') };
  return { accel: [...mods, key].join('+') };
}

// ------------------------------------------------------------------ building blocks

const p = (text, cls = 'body') => h('p', { class: 'text ' + cls }, text);
const label = (text) => h('div', { class: 'label' }, text);
const strong = (text, cls = '') => h('div', { class: 'strong ' + cls }, text);
const card = (cls, ...kids) => h('div', { class: 'card ' + (cls || '') }, ...kids);

function btn(text, kind, onclick, extra = {}) {
  return h('button', { class: 'btn ' + kind + (extra.block ? ' block' : '') + (extra.tall ? ' tall' : '') + (extra.danger ? ' danger' : ''), onclick, ...extra.attrs }, text);
}

function back() {
  if (!ui.stack.length) return null;
  return h('button', { class: 'back', onclick: goBack }, pic('back', 15), ' Back');
}

function heading(root, title, subtitle) {
  add(root, [back(), h('h1', { class: 'title' }, title), subtitle ? h('p', { class: 'subtitle' }, subtitle) : null]);
}

/** A page's title, and what it does behind an "i". info: a text, or several. */
function explained(root, title, info) {
  const text = h('div', { class: 'explain card panel' + (ui.explain ? '' : ' hidden'), id: 'explain' }, [].concat(info).filter(Boolean).map((t, i) => p(t, 'body small' + (i ? ' gap-8' : ''))));
  const i = h('button', { type: 'button', class: 'i' + (ui.explain ? ' on' : ''), 'aria-label': 'Explain this page', 'aria-expanded': String(ui.explain), 'aria-controls': 'explain', onclick: () => {
    ui.explain = !ui.explain;
    text.classList.toggle('hidden', !ui.explain);
    i.classList.toggle('on', ui.explain);
    i.setAttribute('aria-expanded', String(ui.explain));
  } }, 'i');
  add(root, [back(), h('div', { class: 'title-row' }, h('h1', { class: 'title' }, title), i), text]);
}

/** A line of a list: value at the right, bad when something is wrong with it; sub only for what can't be said in a word; picks: a click chooses it, nothing opens. */
function row({ title, sub, value, bad, onclick, control, warn, id, picks }) {
  const text = h('div', { class: 'row-text' }, h('div', { class: 'row-title' + (warn ? ' warn' : '') }, title), sub ? h('div', { class: 'row-sub' }, sub) : null);
  const at = value ? h('span', { class: 'row-value' + (bad ? ' warn' : '') }, value) : null;
  if (onclick && !control) return h('button', { type: 'button', class: 'row', onclick, id }, text, at, picks ? null : h('span', { class: 'chev', 'aria-hidden': 'true' }, '›'));
  return h('div', { class: 'row', id }, text, at, control || null);
}

function switchEl(checked, onchange, name) {
  const input = h('input', { type: 'checkbox', checked, 'aria-label': name || 'Switch' });
  input.addEventListener('change', () => onchange(input.checked, input));
  return h('label', { class: 'switch' }, input, h('span', { class: 'knob' }));
}

/** A row with a switch that saves a setting. */
function prefRow(title, sub, key, value) {
  return row({
    title,
    sub,
    control: switchEl(value, (on, input) =>
      api('setPref', key, on).catch((e) => {
        input.checked = !on;
        toast(e.message);
      }), title),
  });
}

function chips(options, selected, onpick) {
  return h('div', { class: 'chips' }, options.map(([value, text]) => h('button', { class: 'chip' + (value === selected ? ' on' : ''), onclick: () => onpick(value) }, text)));
}

function input({ value = '', placeholder = '', type = 'text', id, maxlength, cls } = {}) {
  return h('input', { type, value, placeholder, id, maxlength, class: cls, spellcheck: 'false', autocomplete: 'off' });
}

/** Text settings save as you type; "✓ Saved" under the field says so after each change. */
function autosave(field, save, delay = 400) {
  const saved = h('div', { class: 'saved' }, '✓ Saved');
  let timer = null;
  const flush = async () => {
    clearTimeout(timer);
    timer = null;
    try {
      const r = await save(field.value);
      saved.textContent = typeof r === 'string' && r ? r : '✓ Saved';
      saved.className = 'saved show' + (typeof r === 'string' && r ? ' warn' : '');
    } catch (e) {
      saved.textContent = e.message;
      saved.className = 'saved show warn';
    }
  };
  field.addEventListener('input', () => {
    clearTimeout(timer);
    timer = setTimeout(flush, delay);
  });
  field.addEventListener('blur', () => timer && flush());
  return [field, saved];
}

/**
 * A line under an action: what happened, in green or as a warning. slot names the action, so an
 * outcome shows under the button that ran it after the page is drawn again.
 */
function resultLine(slot) {
  const el = h('div', { class: 'text gap-8 hidden', 'data-slot': slot });
  if (ui.notice && ui.notice.slot === slot) {
    el.textContent = ui.notice.message;
    el.className = 'text gap-8 ' + (ui.notice.ok ? 'ok' : 'warn');
  }
  return el;
}

function showResult(el, r) {
  el.textContent = r.message;
  el.className = 'text gap-8 ' + (r.ok === false ? 'warn' : r.ok ? 'ok' : 'muted');
}

/**
 * Runs an action that returns {ok, message}: "working…" meanwhile, then the page again with the
 * outcome, which stays however often the page is drawn again, until you go elsewhere (leave).
 */
async function linkAction(button, resultEl, working, fn) {
  const page = ui.page;
  if (button) button.disabled = true;
  showResult(resultEl, { message: working });
  let r;
  try {
    r = await fn();
  } catch (e) {
    r = { ok: false, message: e.message };
  }
  if (page !== ui.page) return toast(r.message);
  ui.notice = { ...r, slot: resultEl.dataset.slot };
  render();
}
