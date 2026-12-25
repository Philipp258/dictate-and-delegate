'use strict';
// The main window: setup, Home, Notes, Hands-free and Settings, the pages of the Android app's
// MainActivity adapted to the Mac (a shortcut instead of the volume key, ⌘V instead of a long
// press, System Settings instead of Android's). Everything goes through dd.invoke('api', …)
// (src/main/api.js); changes arrive as dd.on('event', name, payload).
// `dd` is the global the preload exposes; it must not be redeclared here.

// ------------------------------------------------------------------ plumbing

const contentEl = document.getElementById('content');
const toastEl = document.getElementById('toast');
const modalEl = document.getElementById('modal');

/** The app's state from main (api.state()), refreshed on each render. */
let S = null;

const ui = {
  page: '',
  params: {},
  stack: [],
  renderToken: 0,
  openCalls: new Set(),
  notesQuery: '',
  usageMonth: 0,
  modelsSort: 'recommended',
  modelsQuery: '',
  refineOpenRouterTab: false,
  refineQuery: '',
  refineData: null,
  showOriginal: false,
  notice: null,
  beforeLeave: null,
  timers: [],
  callArea: null,
  callActive: null,
};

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

function h(tag, props, ...kids) {
  const el = document.createElement(tag);
  if (props)
    for (const [k, v] of Object.entries(props)) {
      if (v === null || v === undefined || v === false) continue;
      if (k === 'class') el.className = v;
      else if (k === 'text') el.textContent = v;
      else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
      else if (k === 'style') el.style.cssText = v; // CSSOM, which the CSP allows (a style attribute it doesn't).
      else if (k === 'value') el.value = v;
      else if (k === 'checked') el.checked = !!v;
      else if (k === 'disabled') el.disabled = !!v;
      else el.setAttribute(k, v === true ? '' : String(v));
    }
  add(el, kids);
  return el;
}

function add(el, kids) {
  for (const k of (Array.isArray(kids) ? kids : [kids]).flat(Infinity)) {
    if (k === null || k === undefined || k === false) continue;
    el.append(k instanceof Node ? k : document.createTextNode(String(k)));
  }
  return el;
}

/** "%1$s" and "%s" in a text, as the Android texts write them. */
function fmt(text, ...args) {
  let i = 0;
  return text.replace(/%(?:(\d+)\$)?([sd])/g, (m, n) => String(args[n ? Number(n) - 1 : i++]));
}

function toast(message) {
  if (!message) return;
  toastEl.textContent = message;
  toastEl.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => toastEl.classList.remove('show'), Math.min(8000, 2600 + message.length * 30));
}

/**
 * A small dialog: resolves true for the first button, false for Cancel/Keep or Escape. checks:
 * [{ key, label, checked }] adds a box each; the first button then resolves { key: ticked }.
 */
function confirmDialog({ title, message = '', ok = 'OK', cancel = 'Cancel', danger = false, checks = null }) {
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
        done(false);
      }
    };
    const boxes = (checks || []).map((c) => [c.key, h('input', { type: 'checkbox', checked: c.checked }), c.label]);
    const answer = () => (checks ? Object.fromEntries(boxes.map(([key, input]) => [key, input.checked])) : true);
    const okBtn = h('button', { class: 'btn primary' + (danger ? ' recording' : ''), onclick: () => done(answer()) }, ok);
    modalEl.replaceChildren(
      h('div', { class: 'dialog' }, h('h2', { text: title }), message ? h('p', { class: 'pre', text: message }) : null, boxes.map(([, input, text]) => h('label', { class: 'check' }, input, text)), h('div', { class: 'btns' }, h('button', { class: 'btn outline', onclick: () => done(false) }, cancel), okBtn)),
    );
    modalEl.classList.remove('hidden');
    document.addEventListener('keydown', onKey, true);
    okBtn.focus();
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

/** "Alt+Shift+Space" → "⌥⇧Space", in the Mac's order (⌃⌥⇧⌘). */
function accelLabel(accel) {
  if (!accel) return 'Off';
  const parts = String(accel).split('+');
  const mods = { Control: '⌃', Ctrl: '⌃', Alt: '⌥', Option: '⌥', Shift: '⇧', Command: '⌘', Cmd: '⌘', CommandOrControl: '⌘', CmdOrCtrl: '⌘', Super: '⌘', Meta: '⌘' };
  const order = '⌃⌥⇧⌘';
  const keys = { Return: '↩', Enter: '↩', Up: '↑', Down: '↓', Left: '←', Right: '→', Backspace: '⌫', Delete: '⌦', Tab: '⇥', Escape: '⎋', Plus: '+' };
  const m = [];
  let key = '';
  for (const p of parts) {
    if (mods[p]) m.push(mods[p]);
    else key = keys[p] || p;
  }
  m.sort((a, b) => order.indexOf(a) - order.indexOf(b));
  return m.join('') + key;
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
  if (e.metaKey) mods.push('Command');
  if (!mods.length && !/^F\d+$/.test(key)) return { error: 'Use the key with at least one of ⌘ ⌥ ⌃ ⇧.' };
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
  const prev = ui.stack[ui.stack.length - 1].page;
  const names = { home: 'Home', settings: 'Settings', notes: 'Notes', handsfree: 'Hands-free', hfsettings: 'Hands-free', templates: 'Templates', activity: 'Activity', assistant: 'Assistant', start: 'Start and insert' };
  return h('button', { class: 'back', onclick: goBack }, '‹ ' + (names[prev] || 'Back'));
}

function heading(root, title, subtitle) {
  add(root, [back(), h('h1', { class: 'title' }, title), subtitle ? h('p', { class: 'subtitle' }, subtitle) : null]);
}

function row({ title, sub, onclick, control, warn, id }) {
  const text = h('div', { class: 'row-text' }, h('div', { class: 'row-title' + (warn ? ' warn' : '') }, title), sub ? h('div', { class: 'row-sub' }, sub) : null);
  if (onclick && !control) return h('button', { class: 'row', onclick, id }, text, h('span', { class: 'chev', 'aria-hidden': 'true' }, '›'));
  return h('div', { class: 'row', id }, text, control || null);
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

function example(root) {
  add(root, [
    card('panel gap-16', label('You say'), p('“Dear Mr. Weber, uh, the tap in the kitchen, no actually the one in the bathroom, has been dripping since Monday. Oh and make that a bit more formal please.”', 'body gap-4')),
    card('tint gap-8', label(S.appName + ' writes'), p('Dear Mr. Weber,\n\nI would like to let you know that the bathroom tap has been dripping since Monday.', 'pre gap-4')),
  ]);
}

// ------------------------------------------------------------------ navigation

const SETUP_PAGES = ['key1', 'allow1', 'how1', 'start1', 'insert1', 'try1', 'assistant1'];
/**
 * The beta asks first whether you use your own keys or the cloud. The app itself starts with your
 * key; "I have an invite" there leads to the account, and with one there's no key to add.
 */
const setup = () => {
  const cloud = !!(S && S.cloud && S.cloud.on);
  if (S && S.beta) return ['access1', ...(cloud ? SETUP_PAGES.slice(1) : SETUP_PAGES)];
  return cloud || ui.page === 'access1' ? ['access1', ...SETUP_PAGES.slice(1)] : SETUP_PAGES;
};
const SECTION = { home: 'home', usage: 'home', notes: 'notes', note: 'notes', handsfree: 'handsfree' };

function leave() {
  ui.noteShown = ui.notice = null;
  for (const t of ui.timers) clearInterval(t);
  ui.timers = [];
  ui.callArea = null;
  if (ui.beforeLeave) {
    const f = ui.beforeLeave;
    ui.beforeLeave = null;
    f();
  }
}

function go(page, params = {}) {
  leave();
  ui.stack = [];
  ui.page = page;
  ui.params = params;
  render(true);
}

function open(page, params = {}) {
  leave();
  ui.stack.push({ page: ui.page, params: ui.params });
  ui.page = page;
  ui.params = params;
  render(true);
}

function goBack() {
  leave();
  const prev = ui.stack.pop() || { page: S && S.onboarded ? 'home' : 'welcome', params: {} };
  ui.page = prev.page;
  ui.params = prev.params || {};
  render(true);
}

function nextSetupPage() {
  const all = setup();
  const i = all.indexOf(ui.page);
  if (i >= 0 && i + 1 < all.length) open(all[i + 1]);
  else finishSetup();
}

async function finishSetup() {
  await api('setPref', 'onboarded', true).catch(() => {});
  go('home');
}

/** Progress dots for the setup page shown now, and an optional Skip. */
function steps(root, skippable) {
  const current = Math.max(0, setup().indexOf(ui.page));
  add(root, h('div', { class: 'steps' }, setup().map((_, i) => h('div', { class: 'dot' + (i < current ? ' done' : i === current ? ' now' : '') })), skippable ? btn('Skip', 'quiet skip', nextSetupPage) : null));
}

function continueButton(root, text = 'Continue') {
  add(root, [h('div', { class: 'grow' }), btn(text, 'primary', nextSetupPage, { block: true, tall: true })]);
}

function laterButton(root) {
  add(root, btn('Later', 'quiet', finishSetup, { block: true, attrs: { style: 'margin-top:6px' } }));
}

async function render(fresh = false) {
  const token = ++ui.renderToken;
  // A shortcut recorder still listening stops (its shortcuts come back).
  if (ui.recorderCancel) ui.recorderCancel();
  // The page's pollers belong to this drawing of it: the old ones stop, a stale drawing's too.
  for (const t of ui.timers) clearInterval(t);
  const timers = [];
  ui.timers = timers;
  const page = ui.page;
  const fn = PAGES[page] || PAGES.home;
  let state;
  try {
    state = await api('state');
  } catch (e) {
    state = S;
    toast(e.message);
  }
  if (token !== ui.renderToken) return;
  S = state;
  const root = h('div', { class: 'page', 'data-page': page });
  try {
    await fn(root);
  } catch (e) {
    console.warn('page ' + page + ': ' + e.message);
    add(root, p('Could not show this page: ' + e.message, 'warn gap-16'));
  }
  if (token !== ui.renderToken) {
    for (const t of timers) clearInterval(t);
    return;
  }
  const scroll = contentEl.scrollTop;
  contentEl.replaceChildren(root);
  contentEl.scrollTop = fresh ? 0 : scroll;
  document.body.classList.toggle('setup', page === 'welcome' || setup().includes(page));
  document.body.classList.toggle('soft', page === 'settings');
  const section = SECTION[page] || 'settings';
  for (const b of document.querySelectorAll('#sidebar .nav')) b.classList.toggle('on', b.dataset.section === section);
  if (S) document.getElementById('brand').textContent = document.title = S.appName;
  const foot = document.getElementById('sidebar-foot');
  foot.replaceChildren();
  add(foot, [
    S && S.hotkey ? h('div', null, 'Dictate: ', h('kbd', null, accelLabel(S.hotkey))) : null,
    S && S.callHotkey && S.link && S.link.configured ? h('div', { class: 'gap-4' }, 'Hands-free: ', h('kbd', null, accelLabel(S.callHotkey))) : null,
  ]);
}

/** Re-renders when nothing is being typed on the page (typing would lose its place). */
function refreshSoon() {
  const a = document.activeElement;
  if (a && contentEl.contains(a) && (a.tagName === 'INPUT' || a.tagName === 'TEXTAREA' || a.tagName === 'SELECT')) return;
  if (!modalEl.classList.contains('hidden')) return;
  clearTimeout(refreshSoon.timer);
  refreshSoon.timer = setTimeout(() => render(), 60);
}

// ------------------------------------------------------------------ setup

function pageWelcomeBeta(root) {
  add(root, [
    h('div', { class: 'gap-24' }, h('span', { class: 'chip on' }, 'Beta')),
    h('h1', { class: 'title big gap-12' }, 'Talk in two languages.'),
    p('New here: a translator. On a video call or across the table, you read what each of you says in both languages, while you talk.', 'muted gap-12'),
    p('The rest is Dictate & Delegate as you know it: dictate anywhere, refine, live transcripts, your assistant.', 'muted gap-12'),
    h('div', { class: 'grow' }),
    btn('Get started', 'primary', () => open(setup()[0]), { block: true, tall: true }),
    p('A test version beside the app you use: its own data, settings and keys.', 'muted small center gap-12'),
  ]);
}

// ------------------------------------------------------------------ your own keys, or the cloud

const credits = (n) => Math.floor(Number(n) || 0).toLocaleString('en-US');
const KINDS = { translate: 'Translator', dictate: 'Dictation', refine: 'Refine', voice: 'Reading aloud', notes: 'Helper and teacher', transcript: 'Live transcript' };

/** "https://<cloud>/join#CODE" (or /signin#CODE), or the app's own link → { host, invite } or { host, code }; null: not a link. */
function invitation(text) {
  let u;
  try {
    u = new URL(text.trim());
  } catch {
    return null;
  }
  if (/^https?:$/.test(u.protocol)) {
    const what = { '/join': 'invite', '/signin': 'code' }[u.pathname];
    return what && u.hash.length > 1 ? { host: u.host, [what]: decodeURIComponent(u.hash.slice(1)) } : null;
  }
  const host = u.searchParams.get('host'), invite = u.searchParams.get('invite'), code = u.searchParams.get('code');
  return /^dictate-delegate/.test(u.protocol) && host && (invite || code) ? { host, ...(invite ? { invite } : { code }) } : null;
}

/** params: { host, invite, code } from a link you opened. */
async function pageAccess(root, onboarding) {
  const c = S.cloud;
  const from = ui.params || {};
  if (onboarding) steps(root, false);
  heading(root, onboarding ? 'How do you want to use it?' : 'Cloud or own keys', 'You can change this at any time in Settings.');
  if (c.on && c.signedIn && !from.invite && !from.code) {
    if (onboarding) {
      add(root, card('tint gap-16', strong('✓  You use the cloud'), p('Signed in as ' + c.name + '.', 'body gap-4')));
      return continueButton(root);
    }
    return cloudAccount(root);
  }
  const ask = from.code ? 'link' : from.invite ? 'signup' : ui.accessTab || (onboarding ? '' : c.on ? 'login' : 'keys');
  if (c.on && !c.signedIn) add(root, card('tint gap-16', strong('Signed out of the cloud'), p('Sign in again, or use your own keys.', 'body gap-4')));
  if (!from.invite && !from.code)
    add(root, h('div', { class: 'gap-16' },
      h('div', { class: 'card clickable' + (ask === 'keys' ? ' selected' : ''), onclick: () => { ui.accessTab = 'keys'; if (onboarding) act(() => api('useKeys'), S.beta ? nextSetupPage : () => open('key1')); else render(); } }, strong('Your own keys'), p('You pay the providers yourself. Nothing goes through a server of this app.', 'muted small gap-4')),
      h('div', { class: 'card clickable gap-8' + (ask && ask !== 'keys' ? ' selected' : ''), onclick: () => { ui.accessTab = 'signup'; render(); } }, strong('The cloud, with an invite'), p('Nothing to set up. You get credits to use; everything goes through the server of whoever invited you.', 'muted small gap-4'))));
  if (ask === 'keys' && !onboarding) {
    add(root, [card('list gap-16',
      row({ title: 'OpenRouter key', sub: S.keys.own ? 'Saved on this Mac' : 'Not set · dictation, Refine, the translator', onclick: () => open('key') }),
      row({ title: 'Soniox key', sub: S.keys.soniox ? 'Saved on this Mac' : 'Not set · the translator, word by word', onclick: () => open('soniox') })),
      c.signedIn ? h('div', { class: 'gap-12' }, btn('Use the cloud again as ' + c.name, 'outline', () => act(() => api('useCloud')))) : null]);
  }
  if (!ask || ask === 'keys') return;
  if (c.signedIn && ask === 'signup' && !from.invite) add(root, h('div', { class: 'gap-16' }, btn('Use the cloud as ' + c.name, 'primary', () => act(() => api('useCloud')), { block: true })));
  const result = h('div', { class: 'text gap-8 hidden', role: 'status' });
  const field = (id, placeholder, type = 'text', value = '') => h('div', { class: 'gap-8' }, input({ id, placeholder, type, value }));
  const value = (id) => { const e = document.getElementById(id); return e ? e.value : ''; };
  const go1 = btn(ask === 'signup' ? 'Create account' : 'Sign in', 'primary', async () => {
    go1.disabled = true;
    showResult(result, { message: ask === 'signup' ? 'Creating your account…' : 'Signing in…' });
    try {
      toast(await api('cloudIn', ask, { host: from.host || value('cloud-host'), invite: value('cloud-invite'), code: from.code, name: value('cloud-name'), password: value('cloud-password') }));
      ui.params = {};
      if (onboarding) { S = await api('state'); nextSetupPage(); } else render(true);
    } catch (e) {
      go1.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
  }, { block: true });
  const server = from.host ? p('Server: ' + from.host, 'muted small gap-12') : c.host ? p('Server: ' + c.host, 'muted small gap-12') : field('cloud-host', "The server's address, from your invitation");
  if (from.code) add(root, [card('gap-16', strong('Sign in on this Mac?'), p('The link signs this Mac in to an account on ' + from.host + '. What you dictate and translate then goes through that server.', 'body gap-4'))]);
  else add(root, [
    h('div', { class: 'gap-16' }, chips([['signup', 'I have an invite'], ['login', 'I have an account']], ask, (v) => { ui.params = from.host ? { host: from.host } : {}; ui.accessTab = v; render(); })),
    server,
    ask === 'signup' ? field('cloud-invite', 'Invite code or link', 'text', from.invite || '') : null,
    field('cloud-name', ask === 'signup' ? 'Choose a name' : 'Your name'),
    field('cloud-password', ask === 'signup' ? 'Choose a password' : 'Password', 'password'),
  ]);
  // The whole link may be pasted: its server is shown before anything goes there.
  const pasted = root.querySelector('#cloud-invite');
  if (pasted) pasted.addEventListener('input', () => {
    const link = invitation(pasted.value);
    if (!link) return;
    ui.params = link;
    render(true);
  });
  add(root, [h('div', { class: 'gap-12' }, go1), result, p('Your speech and text go through the server to the providers. It keeps no speech, no transcript and no text: only how many credits each use took.', 'muted small gap-12')]);
  if (from.code || from.invite) add(root, btn('Cancel', 'quiet', () => { ui.params = {}; render(true); }, { block: true }));
}

async function cloudAccount(root) {
  const c = S.cloud;
  const top = card('gap-16', strong('Signed in as ' + c.name), p(c.host, 'muted small gap-4'));
  add(root, top);
  let a = null;
  try {
    a = await api('cloudAccount');
    const share = a.credits.granted ? Math.max(0, Math.min(1, a.credits.left / a.credits.granted)) : 0;
    add(top, [
      h('div', { class: 'head-row gap-16' }, h('span', { class: 'strong', style: 'font-size:22px' }, credits(a.credits.left) + ' credits left'), h('span', { class: 'muted small' }, 'of ' + credits(a.credits.granted))),
      h('div', { class: 'track' }, h('div', { style: 'width:' + Math.round(share * 100) + '%' })),
      p(typeof a.hoursLeft === 'number' ? `Enough for about ${a.hoursLeft < 10 ? a.hoursLeft.toFixed(1) : Math.round(a.hoursLeft)} hours of translating.` : '', 'body gap-8'),
      p(`Used today: ${credits(a.usage.today)} · this month: ${credits(a.usage.month)}`, 'muted small gap-4'),
    ]);
    const u = await api('cloudUsage', 30);
    const by = {};
    for (const d of u.days || []) for (const [k, v] of Object.entries(d.byKind || {})) by[k] = (by[k] || 0) + v;
    const all = Object.entries(by).filter(([, v]) => v > 0).sort((x, y) => y[1] - x[1]);
    const most = all.length ? all[0][1] : 1;
    const box = card('gap-16', strong('What it went to, last 30 days'));
    if (!all.length) box.append(p('Nothing yet.', 'muted gap-8'));
    for (const [k, v] of all) add(box, [h('div', { class: 'head-row gap-12' }, h('span', { class: 'small', style: 'color:var(--ink)' }, KINDS[k] || k), h('span', { class: 'muted small' }, v < 1 ? 'under 1' : credits(v))), h('div', { class: 'track' }, h('div', { style: 'width:' + Math.max(2, Math.round((v / most) * 100)) + '%' }))]);
    add(root, box);
    const { devices } = await api('cloudDevices');
    add(root, [label('Devices'), card('list', devices.map((d) => row({ title: d.name + (d.current ? ' · this Mac' : ''), sub: 'Last used ' + dateTimeShort(new Date(d.seen).getTime()), control: d.current ? h('span') : btn('Sign out', 'quiet', () => act(() => api('cloudRemoveDevice', d.id))) })))]);
  } catch (e) {
    add(top, p(e.message, 'warn gap-12'));
  }
  const code = h('div', { class: 'text gap-8 hidden' });
  add(root, [
    h('div', { class: 'btns gap-16' },
      btn('Sign in another device', 'outline', async () => {
        const r = await attempt(null, () => api('cloudLinkCode'));
        if (r) showResult(code, { ok: true, message: `Open this link on the other device: https://${c.host}/signin#${r.code}\nIt works once${r.expiresAt ? ', until ' + timeShort(new Date(r.expiresAt).getTime()) : ''}.` });
      }),
      btn('Use my own keys', 'quiet', () => { ui.accessTab = 'keys'; act(() => api('useKeys')); })),
    S.keys.own ? p('Your own keys stay saved on this Mac.', 'muted small gap-8') : null,
    code,
    h('div', { class: 'btns gap-8' },
      btn('Sign out', 'quiet', () => act(() => api('cloudOut'), (r) => { ui.accessTab = ''; toast(r); render(true); })),
      btn('Delete account', 'quiet', async () => {
        const pw = input({ type: 'password', placeholder: 'Your password' });
        code.className = 'gap-8';
        code.replaceChildren(p('This deletes the account and its credits on the server. What is on this Mac stays.', 'warn'), h('div', { class: 'gap-8' }, pw), h('div', { class: 'btns gap-8' }, btn('Delete account', 'outline', () => act(() => api('cloudDelete', pw.value), (r) => r && (toast(r), render(true))), { danger: true })));
      }, { danger: true })),
  ]);
}

/** The Soniox key: the translator word by word, and live transcripts. */
function pageSoniox(root) {
  const saved = S.keys.soniox;
  heading(root, 'Soniox key', 'Soniox listens for the translator and translates while someone is still speaking. It also writes live transcripts.');
  if (saved) add(root, p("✓  A key is saved on this Mac, in the app's data folder (not encrypted).", 'ok gap-16'));
  const field = input({ type: 'password', placeholder: saved ? 'Paste a new key to replace it' : 'Paste your Soniox key', id: 'soniox-input' });
  const result = h('div', { class: 'text gap-8 hidden', role: 'status' });
  const check = btn('Check and save', saved ? 'outline' : 'primary', async () => {
    check.disabled = true;
    showResult(result, { message: 'Checking…' });
    try {
      toast(await api('checkSonioxKey', field.value));
      render();
    } catch (e) {
      check.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
  });
  field.addEventListener('keydown', (e) => e.key === 'Enter' && check.click());
  add(root, [h('div', { class: 'gap-16' }, field), result,
    h('div', { class: 'btns gap-12' }, check, btn('Get a key on soniox.com', 'quiet', () => openUrl('https://console.soniox.com')), saved ? btn('Remove key', 'quiet', () => act(() => api('removeSonioxKey')), { danger: true }) : null)]);
}

function pageWelcome(root) {
  if (S.beta) return pageWelcomeBeta(root);
  const keys = accelLabel(S.hotkey).split('').filter((c) => '⌃⌥⇧⌘'.includes(c));
  const key = accelLabel(S.hotkey).replace(/[⌃⌥⇧⌘]/g, '');
  add(root, [
    h(
      'div',
      { class: 'art', 'aria-hidden': 'true' },
      h('div', { class: 'page1' }, h('div', { class: 'label', style: 'margin:0' }, 'Article'), h('div', { class: 'ph' }), h('div', { class: 'ln' }), h('div', { class: 'ln', style: 'width:70%' }), h('div', { class: 'ln', style: 'width:85%' })),
      h('div', { class: 'keys' }, keys.map((k) => h('kbd', null, k)), key ? h('kbd', null, key) : null),
      h('div', { class: 'pill' }, '●   2:14    ■'),
    ),
    h('h1', { class: 'title big gap-24' }, 'Talk anywhere.'),
    p('Start ' + S.appName + ', then keep using any app: read, look things up, switch. When you stop, your words are written down, ready to insert where you type. Then decide: ✨ Refine makes them the text you need, and your assistant, if you connect one, takes on tasks.', 'muted gap-12'),
    h('div', { class: 'grow' }),
    btn('Get started', 'primary', () => open(setup()[0]), { block: true, tall: true }),
    p(S.beta ? 'A test version beside the app you use: its own data, settings and keys.' : 'Open source. With your own keys nothing goes through a server of this app.', 'muted small center gap-12'),
  ]);
}

/** The OpenRouter key: the first setup page, and Settings → Models & providers → OpenRouter key. */
function pageKey(root, onboarding) {
  const saved = S.keys.own;
  if (onboarding) {
    steps(root, false);
    heading(root, 'Your OpenRouter key', S.appName + ' calls the speech and text models through OpenRouter, with your own key. You pay OpenRouter for what you use, and nothing goes through a server of this app.');
  } else heading(root, 'OpenRouter key', S.appName + ' calls the speech and text models through OpenRouter with this key.');
  if (saved) add(root, p('✓  A key is saved on this Mac, in the app\'s data folder (not encrypted).', 'ok gap-16'));
  const field = input({ type: 'password', placeholder: saved ? 'Paste a new key to replace it' : 'sk-or-v1-…', id: 'key-input' });
  const result = h('div', { class: 'text gap-8 hidden' });
  const check = btn('Check and save', saved ? 'outline' : 'primary', async () => {
    const key = field.value.trim();
    if (!key) return toast('Paste your key first');
    check.disabled = true;
    showResult(result, { message: 'Checking…' });
    try {
      toast(await api('checkOpenRouterKey', key));
      if (onboarding) nextSetupPage();
      else render();
    } catch (e) {
      check.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
  });
  field.addEventListener('keydown', (e) => e.key === 'Enter' && check.click());
  add(root, [
    h('div', { class: 'gap-16' }, field),
    result,
    h('div', { class: 'btns gap-12' }, check, btn('Get a key on openrouter.ai', 'quiet', () => openUrl('https://openrouter.ai/keys'))),
    p('Create a key there and copy it, then paste it above. Add a few dollars of credits on OpenRouter too: a one-minute note usually costs well under one cent.', 'muted small gap-8'),
  ]);
  if (onboarding) {
    if (!S.beta) add(root, h('div', { class: 'gap-16' }, btn('I have an invite', 'outline', () => { ui.accessTab = 'signup'; open('access1'); }), p('An account instead of your own keys: you get credits, and speech and text go through the server you were invited to.', 'muted small gap-8')));
    if (saved) continueButton(root);
    return;
  }
  const actions = h('div', { class: 'btns gap-16' });
  if (saved)
    actions.append(
      btn('Remove key', 'quiet', async () => {
        if (await confirmDialog({ title: 'Remove your OpenRouter key?', message: S.appName + " can't dictate until you add a key again.", ok: 'Remove', cancel: 'Keep', danger: true })) {
          act(() => api('removeOpenRouterKey'));
        }
      }, { danger: true }),
    );
  actions.append(btn('Credits and usage on openrouter.ai', 'quiet', () => openUrl('https://openrouter.ai/settings/credits')));
  add(root, actions);
}

/** Settings → Models & providers → Anthropic key (optional). */
function pageAnthropic(root) {
  const saved = S.keys.anthropic;
  heading(root, 'Anthropic key', 'Optional. With your own Anthropic key, ✨ Refine goes to Claude directly and is paid from your Anthropic credits. Speech and Jev stay on OpenRouter. If Anthropic fails, Refine goes through OpenRouter instead.');
  if (saved) add(root, p('✓  A key is saved on this Mac, in the app\'s data folder (not encrypted).', 'ok gap-16'));
  const field = input({ type: 'password', placeholder: saved ? 'Paste a new key to replace it' : 'sk-ant-…' });
  const result = h('div', { class: 'text gap-8 hidden' });
  const check = btn('Check and save', saved ? 'outline' : 'primary', async () => {
    const key = field.value.trim();
    if (!key) return toast('Paste your key first');
    check.disabled = true;
    showResult(result, { message: 'Checking…' });
    try {
      toast(await api('checkAnthropicKey', key));
      render();
    } catch (e) {
      check.disabled = false;
      showResult(result, { ok: false, message: e.message });
    }
  });
  const actions = h('div', { class: 'btns gap-12' }, check, btn('Get a key on console.anthropic.com', 'quiet', () => openUrl('https://console.anthropic.com/settings/keys')));
  add(root, [h('div', { class: 'gap-16' }, field), result, actions]);
  if (saved)
    add(
      root,
      h(
        'div',
        { class: 'btns gap-16' },
        btn('Remove key', 'quiet', async () => {
          if (await confirmDialog({ title: 'Remove your Anthropic key?', message: 'Refine goes through OpenRouter again.', ok: 'Remove', cancel: 'Keep', danger: true })) {
            act(() => api('removeAnthropicKey'));
          }
        }, { danger: true }),
      ),
    );
}

function microphoneCard() {
  const mic = S.permissions.microphone;
  const c = card('gap-12', strong('Microphone'), p('Only while you record.', 'muted gap-4'));
  if (mic === 'granted') c.append(p('✓  Allowed', 'ok gap-8'));
  else if (mic === 'denied' || mic === 'restricted') {
    add(c, [
      p('macOS has the microphone turned off for ' + S.appName + '.', 'warn gap-8'),
      h('div', { class: 'btns gap-8' }, btn('Open System Settings', 'primary', () => act(() => api('openPrivacySettings', 'microphone'), null)), btn('Check again', 'quiet', () => render())),
      p('System Settings → Privacy & Security → Microphone: turn on ' + S.appName + '.', 'muted small gap-8'),
    ]);
  } else
    c.append(
      h('div', { class: 'btns gap-12' }, btn('Allow microphone', 'primary', async (e) => {
        await attempt(e.currentTarget, () => api('requestMicrophone'));
        render();
      })),
    );
  return c;
}

/** A key of your own for live transcription in calls is used in cloud mode too. */
const ownInCalls = () => {
  const own = [S.keys.assemblyai && 'AssemblyAI', S.keys.elevenlabs && 'ElevenLabs'].filter(Boolean);
  return own.length ? ` In hands-free calls, live transcription still goes straight to ${own.join(' or ')} with your own key.` : '';
};

/** What leaves the Mac, and where it goes. */
function dataCard() {
  return card(
    'tint gap-12',
    strong('What leaves your Mac'),
    S.cloud && S.cloud.on ? p('You use the cloud: what you say, dictate, translate and refine goes to ' + S.cloud.host + ' and from there to the speech and text models. The server keeps no speech and no text, only how many credits each use took. Notes, transcripts and conversations stay on this Mac. If you connect your assistant, what you send to it goes to the address in its link.' + ownInCalls(), 'body gap-8') : p("• Your notes, audio, words, templates, transcripts and conversations stay on this Mac.\n• The translator and live transcripts send the sound they listen to straight to Soniox, AssemblyAI or OpenRouter, whichever key you gave.\n• To write down what you said, your recording goes straight to OpenRouter with your key, and on to the speech model's provider. If you have templates, the text goes the same way to Jev, a fast model that picks the template you named, with your template names. When you refine it, it goes to the text model, with what you told " + S.appName + " about you, your words, the template you named and what you attached.\n• In calls, the text of what you say also goes to Jev the same way, to tell whether you're done.\n• With your own key for AssemblyAI, ElevenLabs or Anthropic, live transcription or Refine goes straight to that provider instead.\n• If you connect your assistant, what you say in a call or send to it goes to the address in its link, with what you attached.\n• With your own keys nothing goes through a server of this app, and it collects nothing. OpenRouter and the model providers handle the data under their own policies.", 'body pre gap-8'),
  );
}

function pageAllow(root) {
  steps(root, false);
  heading(root, 'Microphone and privacy');
  add(root, [microphoneCard(), dataCard(), h('div', { class: 'grow' })]);
  const granted = S.permissions.microphone === 'granted';
  add(root, btn('Continue', 'primary', () => (granted ? nextSetupPage() : toast('Allow the microphone first')), { block: true, tall: true, attrs: { style: granted ? '' : 'opacity:.5' } }));
}

function pageHow(root) {
  steps(root, false);
  heading(root, 'Transcript first, then you decide', "When you stop, your words are written down and a small panel floats over the app you're in.");
  const rows = [
    ['Insert', "Puts the text at the cursor, where you're typing."],
    ['✨ Refine', fmt('%1$s makes it the text you need: an email, a reply, a tidy note, your template. Then Insert refined.', S.labels.refineName)],
    ['🧑‍💼 Send', 'Hands it to your assistant, if you connect one.'],
    ['✕', 'Closes the panel. The note stays in ' + S.appName + '.'],
  ];
  add(root, card('gap-16', rows.map(([t, s], i) => [strong(t, i ? 'gap-12' : ''), p(s, 'muted gap-4')])));
  add(root, p('You can click Refine or Send while you\'re still talking. Nothing is refined or sent unless you click it. Say what you want in the same breath (“make this an email”, “use my apartment application”) and Refine follows it.', 'body gap-16'));
  example(root);
  add(root, p(S.cloud && S.cloud.on ? 'Each note shows how many credits it took: a minute of speech with the default model about 2.' : "Each note shows what it cost, as OpenRouter reports it. Picking the template you named costs about $0.00002, a minute of speech with the default model about $0.002.", 'muted small gap-12'));
  continueButton(root);
}

/** The global shortcut: shown, and a field that records the next key combination. */
function recorder(kind) {
  const current = kind === 'call' ? S.callHotkey : S.hotkey;
  const fallback = kind === 'call' ? 'Control+Alt+Shift+Space' : 'Control+Shift+Space';
  const problem = (S.hotkeyProblems || {})[kind === 'call' ? 'callHotkey' : 'hotkey'];
  const msg = h('div', { class: 'small gap-4 ' + (problem ? 'warn' : 'muted') }, problem || '');
  const cap = h('button', { class: 'keycap', 'aria-label': 'Shortcut, click to change' }, accelLabel(current));
  let listening = false;
  const stop = () => {
    if (listening) api('suspendHotkeys', false).catch(() => {});
    if (ui.recorderCancel === cancel) ui.recorderCancel = null;
    listening = false;
    cap.classList.remove('recording');
    window.removeEventListener('keydown', onKey, true);
    window.removeEventListener('blur', cancel);
  };
  const cancel = () => {
    stop();
    cap.textContent = accelLabel(current);
  };
  const save = async (accel) => {
    stop();
    cap.textContent = accelLabel(accel);
    try {
      const r = await api(kind === 'call' ? 'setCallHotkey' : 'setHotkey', accel);
      if (r && r.ok === false) {
        msg.className = 'small gap-4 warn';
        msg.textContent = r.error || 'That shortcut is taken.';
        cap.textContent = accelLabel(current);
        return;
      }
      render();
    } catch (e) {
      msg.className = 'small gap-4 warn';
      msg.textContent = e.message;
      cap.textContent = accelLabel(current);
    }
  };
  const onKey = (e) => {
    e.preventDefault();
    e.stopPropagation();
    if (e.key === 'Escape') return cancel();
    if ((e.key === 'Backspace' || e.key === 'Delete') && !e.metaKey && !e.altKey && !e.ctrlKey && !e.shiftKey) return save('');
    const r = accelFromEvent(e);
    if (!r) return;
    if (r.error) {
      msg.className = 'small gap-4 warn';
      msg.textContent = r.error;
      return;
    }
    save(r.accel);
  };
  cap.addEventListener('click', () => {
    if (listening) return cancel();
    if (ui.recorderCancel) ui.recorderCancel(); // The other recorder stops listening.
    listening = true;
    ui.recorderCancel = cancel;
    // The app's own shortcuts are off while it listens, so the current one can be typed too.
    api('suspendHotkeys', true).catch(() => {});
    cap.classList.add('recording');
    cap.textContent = 'Type the shortcut…';
    msg.className = 'small gap-4 muted';
    msg.textContent = 'Press the keys together. Esc cancels, ⌫ turns it off.';
    window.addEventListener('keydown', onKey, true);
    window.addEventListener('blur', cancel);
  });
  const reset = current !== fallback ? btn('Reset', 'quiet', () => save(fallback)) : null;
  return h('div', null, h('div', { class: 'btns' }, cap, reset), msg);
}

function shortcutCard(title) {
  return card('gap-16', strong(title), p('Press the shortcut in any app to start, press it again to stop. While you record, the panel shows the time; nothing stops on silence.', 'muted gap-4'), h('div', { class: 'gap-12' }, recorder('dictate')));
}

function panelCard(title) {
  return card('gap-12', strong(title), p('While you dictate, a small panel stays on top of other apps: click ■ to stop, then Insert, Refine or Send. It never takes the focus, so the cursor stays where you type. Drag it anywhere.', 'muted gap-4'));
}

function pageStart1(root) {
  steps(root, true);
  heading(root, 'Start from any app', "You don't need to open " + S.appName + ". Start and stop wherever you are.");
  add(root, [shortcutCard('1 · Your shortcut'), panelCard('2 · Floating panel')]);
  continueButton(root);
}

/** The Accessibility permission: what it's for, what it doesn't do, and where to turn it on. */
function accessCard() {
  const c = card(
    'tint gap-12',
    strong('Insert · Accessibility permission'),
    p(S.appName + " uses macOS's Accessibility permission for one thing only: to put your text at the cursor when you click Insert, by pressing ⌘V for you (or typing it directly, if you choose that in Settings). It reads nothing on your screen and looks up the text field you're typing in only when you click Insert. Dictate & Delegate is open source, so you can check.", 'body gap-4'),
  );
  if (S.permissions.accessibility) {
    c.append(p('✓  On', 'ok gap-8'));
    return c;
  }
  add(c, [
    h(
      'div',
      { class: 'btns gap-12' },
      btn('Open Accessibility settings', 'primary', async () => {
        await api('requestAccessibility').catch(() => {});
        await api('openPrivacySettings', 'accessibility').catch(() => {});
      }),
      btn('Check again', 'quiet', () => render()),
    ),
    p("System Settings → Privacy & Security → Accessibility: turn on " + S.appName + ". If it's listed but Insert still copies, remove it with − and add it again. Without it, Insert copies the text and you paste it with ⌘V.", 'muted small gap-8'),
  ]);
  return c;
}

function pageInsert1(root) {
  steps(root, true);
  heading(root, 'Insert where you type', 'With one permission, Insert puts your text right at the cursor. Without it, ' + S.appName + ' copies the text and you paste it with ⌘V.');
  add(root, accessCard());
  continueButton(root);
}

/** The record button and its status line, kept current while the page shows (Home, Try it once). */
function recordControls(root, startLabel) {
  const button = btn(startLabel, 'primary', async () => {
    if (!S.keys.openrouter) {
      toast('Add your OpenRouter key to start dictating');
      return open('key');
    }
    if (S.permissions.microphone !== 'granted' && S.permissions.microphone !== 'not-determined') {
      toast('Finish setup to start dictating');
      return open('start');
    }
    await attempt(null, () => api('toggleDictation'));
  }, { block: true, tall: true, attrs: { id: 'record' } });
  const status = h('div', { class: 'record-hint', id: 'record-status' }, S.hotkey ? ['or press ', h('kbd', null, accelLabel(S.hotkey)), ' in any app'] : '');
  const recovery = h('div', { class: 'btns gap-8 hidden', id: 'recovery' }, btn('Retry saved recording', 'outline', () => act(() => api('retryRecording'), null)), btn(S.profile.reportLabel, 'quiet', async (e) => {
    toast('Sending the report…');
    const r = await attempt(e.currentTarget, () => api('sendReport', ''));
    if (r) toast(r);
  }), btn('Discard saved audio', 'quiet', async () => {
    if (await confirmDialog({ title: 'Discard the saved audio?', message: 'Partial text and reported costs stay in your notes.', ok: 'Discard', cancel: 'Keep', danger: true })) act(() => api('discardRecording'), null);
  }));
  add(root, [button, status, recovery]);
  const hint = status.cloneNode(true);
  let last = '';
  const update = (s) => {
    if (!s || !button.isConnected) return;
    const recording = s.state === 'recording';
    const busy = !!s.busy;
    const pending = !!s.hasSavedRecording;
    const line = busy && !recording ? s.detail || '' : pending ? (s.state === 'error' ? fmt('%1$s The recording is saved.', s.detail || '') : 'A recording was saved but not transcribed.') : s.state === 'empty' ? (/^Only silence/.test(s.detail || '') ? s.detail : 'No speech recognized. Ready to try again.') : '';
    const key = [recording, busy, pending, line].join('|');
    if (key === last) return;
    last = key;
    button.textContent = recording ? 'Stop' : busy ? 'Transcribing…' : startLabel;
    button.classList.toggle('recording', recording);
    button.disabled = !recording && (busy || pending);
    recovery.classList.toggle('hidden', !pending);
    if (line) status.textContent = line;
    else status.replaceChildren(...hint.cloneNode(true).childNodes);
  };
  update(S.dictation);
  if (S.dictation) ui.timers.push(setInterval(() => api('dictationState').then(update, () => {}), 750));
}

function pageTry(root) {
  steps(root, false);
  heading(root, 'Try it once');
  add(root, p(fmt('1. Press %1$s (or click Start) and say a sentence.\n2. Press it again to stop. ' + S.appName + ' writes it down.\n3. Click into the box below, then 📥 Insert on the floating panel. Your clipboard stays as it was.', accelLabel(S.hotkey)), 'body pre gap-8'));
  const box = h('div', { class: 'gap-16' });
  recordControls(box, 'Start');
  root.append(box);
  const practice = h('textarea', { class: 'editor gap-16', placeholder: 'Insert here', rows: 3 });
  const done = p('That\'s it. It works the same in any app: start, talk, stop, insert. Your notes are saved in ' + S.appName + ', where you can also copy them or switch back to exactly what you said.', 'ok gap-12 hidden');
  const finish = btn('Continue', 'primary hidden', nextSetupPage, { block: true, tall: true });
  const skip = btn('Skip', 'quiet', nextSetupPage, { block: true });
  practice.addEventListener('input', () => {
    const pasted = practice.value.trim() !== '';
    done.classList.toggle('hidden', !pasted);
    finish.classList.toggle('hidden', !pasted);
    skip.classList.toggle('hidden', pasted);
  });
  add(root, [h('div', { class: 'gap-16' }, practice), done, h('div', { class: 'grow' }), finish, skip]);
}

// ------------------------------------------------------------------ the assistant

/** You had an assistant before the update: it's reached over a link now, and you haven't pasted one yet. */
const needsLinkText = () => [strong('Your assistant needs a new link'), p('Since this update the app reaches it over a link. Paste yours to go on.', 'small gap-4')];

function needsLinkCard() {
  if (!S.link.needsLink) return null;
  return h('div', { class: 'card warncard gap-12', id: 'needs-link' }, needsLinkText(), h('div', { class: 'btns gap-8' }, btn('Paste the link', 'primary', () => open('assistant'))));
}

/** The link: what is behind it and how it stands, or the field to paste one. Also the last setup page. */
function pageAssistant(root, onboarding) {
  const l = S.link;
  if (onboarding) {
    steps(root, false);
    heading(root, 'Connect your assistant', 'Optional. Without it, ' + S.appName + ' is a dictation app.');
  } else heading(root, 'Assistant');
  if (l.why && ui.notice && ui.notice.ok) ui.notice = null; // Not true any more.
  const result = resultLine('link');
  if (l.configured) {
    const test = btn('Test connection', 'outline', () => linkAction(test, result, 'Asking…', () => api('testLink')));
    const forget = btn('Forget this link', 'quiet', async () => {
      if (await confirmDialog({ title: 'Forget this link?', message: fmt("Calls and sending to %1$s stop until you paste a link again. Your notes stay.", l.who), ok: 'Forget', cancel: 'Keep', danger: true })) linkAction(forget, result, 'Forgetting…', () => api('forgetLink'));
    }, { danger: true });
    add(root, [
      card((l.why ? 'warncard' : 'tint') + ' gap-16', strong(l.why ? fmt('No connection to %1$s right now', l.who) : fmt('Connected through %1$s to %2$s', l.host, l.who)), l.why ? p(l.why, 'warn small gap-8') : null, l.open ? h('div', { class: 'btns gap-8' }, btn('Open ↗', 'quiet', () => openUrl(l.open))) : null),
      result,
      h('div', { class: 'btns gap-12' }, test, forget),
      strong('Another link', 'gap-24'),
    ]);
  }
  if (l.needsLink) add(root, h('div', { class: 'card warncard gap-16', id: 'needs-link' }, needsLinkText()));
  const field = input({ type: 'password', placeholder: 'https://…/#…', id: 'link-input' });
  const connect = btn('Connect', l.configured ? 'outline' : 'primary', () => {
    const said = l.configured ? other : result;
    linkAction(connect, said, 'Connecting…', () => api('connectLink', field.value));
  });
  const other = resultLine('other-link');
  field.addEventListener('keydown', (e) => e.key === 'Enter' && connect.click());
  add(root, [
    p('Paste the link you were given for this device; it works once. Calls, dictations for your assistant, files, text to insert and failure reports then go over one connection to that address.', 'muted small ' + (l.configured ? 'gap-4' : 'gap-16')),
    h('div', { class: 'gap-8' }, field),
    l.configured ? other : result,
    h('div', { class: 'btns gap-12' }, connect, l.needsLink && !onboarding ? btn('Go on without an assistant', 'quiet', () => act(() => api('withoutAssistant'))) : null),
  ]);
  if (onboarding) {
    add(root, h('div', { class: 'grow' }));
    if (l.configured) add(root, btn('Done', 'primary', finishSetup, { block: true, tall: true }));
    else laterButton(root);
  }
}

// ------------------------------------------------------------------ home and notes

/** The share of an update's download that's in, 0–100. */
function downloaded(u) {
  const d = u && u.downloading;
  return d && d.total ? Math.min(100, Math.round((100 * d.received) / d.total)) : 0;
}

/** Home's banner when a newer version is out: what's new, and Update (download, check, restart). */
function updateBanner() {
  const u = S.update;
  if (!u || !u.available) return null;
  const busy = !!(u.downloading || u.installing);
  return card('tint gap-12',
    strong(fmt('Update to %1$s', u.available.version)),
    u.available.notes ? h('p', { class: 'text muted small gap-4', style: 'white-space:pre-line' }, u.available.notes) : null,
    u.error ? p(u.error, 'warn small gap-8') : null,
    h('div', { class: 'head-row gap-8' },
      busy
        ? h('p', { class: 'text small', id: 'update-progress' }, u.installing ? 'Installing… the app restarts in a moment' : fmt('Downloading… %1$d%', downloaded(u)))
        : btn('Update', 'primary', () => act(() => api('installUpdate'))),
      u.available.url ? btn("What's new", 'quiet', () => openUrl(u.available.url)) : null));
}

/** Settings → About: this version, and what the last check found. */
function updateLine() {
  const u = S.update;
  if (!u) return fmt('Version %1$s', S.version);
  if (u.checking) return 'Checking…';
  if (u.error) return u.error;
  if (u.available) return fmt('Update to %1$s available: see Home', u.available.version);
  if (u.upToDate) return fmt('Up to date (%1$s)', S.version);
  return fmt('Version %1$s', S.version);
}

async function pageHome(root) {
  add(root, h('h1', { class: 'title' }, S.appName));
  add(root, updateBanner());
  add(root, needsLinkCard());
  if (S.cloud && S.cloud.on && !S.cloud.signedIn) add(root, h('button', { class: 'card warncard clickable gap-12 btn block', style: 'height:auto;padding:14px 16px;justify-content:flex-start', onclick: () => open('access') }, strong('Signed out of the cloud. Sign in to go on.')));
  else if (!S.keys.openrouter) add(root, h('button', { class: 'card warncard clickable gap-12 btn block', style: 'height:auto;padding:14px 16px;justify-content:flex-start', onclick: () => open('key') }, strong('Add your OpenRouter key to start dictating')));
  else if (S.permissions.microphone === 'denied' || S.permissions.microphone === 'restricted')
    add(root, h('button', { class: 'card warncard clickable gap-12 btn block', style: 'height:auto;padding:14px 16px;justify-content:flex-start', onclick: () => open('start') }, strong('Finish setup to start dictating')));
  const rec = h('div', { class: 'gap-16' });
  recordControls(rec, 'Start dictating');
  root.append(rec);
  add(root, h('div', { class: 'gap-12' }, btn('🌐 Translator: a conversation in two languages', 'outline', () => act(() => api('openTranslator')), { block: true })));
  add(root, h('div', { class: 'gap-12' }, btn('📝 Live transcript of the mic and the Mac', 'outline', () => act(() => api('openTranscript')), { block: true })));
  if ((S.link.configured || S.link.needsLink) && S.handsFreeAvailable) {
    const snap = await api('call').catch(() => null);
    add(root, [h('div', { class: 'gap-12' }, btn(snap && snap.active ? '🎧 Hands-free is on' : fmt('🎧 Hands-free with %1$s', S.link.who), 'outline', () => go('handsfree'), { block: true })), unsentLine()]);
  }
  add(root, h('div', { class: 'head-row gap-8' },
    p(S.attachmentsPending ? (S.attachmentsPending === 1 ? '1 attachment for this dictation' : fmt('%1$d attachments for this dictation', S.attachmentsPending)) : 'Talking about something? Add it, like an offer you reply to.', 'muted small'),
    btn('📎 Add', 'quiet', () => act(() => api('attach')), { attrs: { id: 'attach' } })));
  const data = await api('home');
  // What needs you, one line each; each opens its note, where Retry or Send acts on that note only.
  if (data.needs && data.needs.length) {
    add(root, h('div', { class: 'label gap-16' }, 'Needs you'));
    for (const x of data.needs)
      add(root, h(
        'button',
        { class: 'card warncard clickable gap-8 btn block', style: 'height:auto;display:block;padding:12px 16px;text-align:left;font-weight:400;white-space:normal', onclick: () => open('note', { id: x.id }) },
        p(dateTime(x.created) + ' · ' + x.elapsed + (x.preview ? ' · ' + x.preview.slice(0, 80) : ''), 'muted small'),
        p(x.line, 'warn gap-4'),
      ));
    if (data.moreNeeds) add(root, h('div', { class: 'btns gap-4' }, btn('More in All notes', 'quiet', () => go('notes'))));
  }
  const max = Math.max(0, ...data.month.days);
  if (S.cloud && S.cloud.on) {
    const left = S.cloud.credits && S.cloud.credits.left;
    if (S.cloud.signedIn) add(root, h('button', { class: 'card panel month gap-16 btn block', style: 'height:auto;display:block;text-align:left;font-weight:400', onclick: () => open('access') },
      h('div', { class: 'muted' }, 'Your cloud credits'),
      h('div', { class: 'amount' }, typeof left === 'number' ? credits(left) : '…'),
      p('What they went to, and your account ›', 'muted small gap-8')));
  } else add(root, h(
    'button',
    { class: 'card panel month gap-16 btn block', style: 'height:auto;display:block;text-align:left;font-weight:400', onclick: () => open('usage') },
    h('div', { class: 'head-row' }, h('span', { class: 'muted' }, fmt('%1$s so far', monthName(0))), h('span', { class: 'muted small' }, data.month.talked)),
    h('div', { class: 'amount' }, data.month.spent),
    h('div', { class: 'bars', 'aria-hidden': 'true' }, data.month.days.map((d, i) => h('div', { class: i === 13 ? 'today' : '', style: 'height:' + (max <= 0 ? 2 : Math.max(2, Math.round((40 * d) / max))) + 'px' }))),
    p(S.keys.soniox ? 'Without the translator’s Soniox minutes: soniox.com shows those.' : 'Days without dictation cost nothing.', 'muted small gap-8'),
  ));
  add(root, card(
    'list gap-8',
    row({ title: 'Voice-to-text model', sub: S.labels.speech + (S.labels.speechPerMinute ? ' · ' + S.labels.speechPerMinute : ''), onclick: () => open('models') }),
    row({ title: 'Text-to-speech model', sub: S.labels.voice, onclick: () => open('voices') }),
    row({ title: 'Refine', sub: S.labels.refine, onclick: () => open('refineModel') }),
  ));
  add(root, h('div', { class: 'head-row gap-16' }, h('div', { class: 'label', style: 'margin:0' }, 'Recent'), btn('All notes', 'quiet', () => go('notes'))));
  const list = h('div', { class: 'gap-4' });
  if (!data.recent.length) list.append(p('Your first note will appear here.', 'muted gap-8'));
  for (const item of data.recent)
    list.append(item.type === 'call'
      ? h('div', { class: 'note-row', onclick: () => {
        ui.openCalls.add(item.id);
        go('notes');
      } }, h('div', { class: 'note-main' }, h('div', { class: 'note-text one' }, item.title)), h('span', { class: 'cost' }, item.cost))
      : h('div', { class: 'note-row', onclick: () => open('note', { id: item.id }) }, h('div', { class: 'note-main' }, h('div', { class: 'note-text one' }, item.preview)), h('span', { class: 'cost' }, item.cost)));
  root.append(list);
}

function noteRow(n, turn) {
  return h(
    'div',
    { class: 'note-row' + (turn ? ' turn' : ''), onclick: () => open('note', { id: n.id }) },
    h('div', { class: 'note-main' }, h('div', { class: 'note-text' }, n.preview), h('div', { class: 'meta' }, h('span', { class: 'mono' }, timeShort(n.created) + ' · ' + n.elapsed + ' · ' + n.cost), n.badge ? h('span', { class: 'badge' }, n.badge) : null)),
  );
}

function callRow(c, redraw) {
  const opened = ui.openCalls.has(c.id);
  return h(
    'div',
    { class: 'note-row', onclick: () => {
      if (!ui.openCalls.delete(c.id)) ui.openCalls.add(c.id);
      redraw();
    } },
    h('div', { class: 'note-main' }, h('div', { class: 'call-title' }, (opened ? '▾ ' : '▸ ') + c.title), h('div', { class: 'note-text one muted', style: 'color:var(--muted);font-size:13px' }, c.first), h('div', { class: 'mono gap-4' }, timeShort(c.created) + ' · ' + c.elapsed + ' · ' + c.cost)),
  );
}

function pageNotes(root) {
  heading(root, 'Notes');
  const search = input({ type: 'search', value: ui.notesQuery, placeholder: 'Search your notes', cls: 'search', id: 'notes-search' });
  const list = h('div', { class: 'gap-8', id: 'notes-list' });
  const draw = async () => {
    const data = await api('notes', ui.notesQuery).catch((e) => (toast(e.message), { items: [] }));
    const out = [];
    if (!data.items.length) out.push(p(ui.notesQuery.trim() ? 'Nothing matches.' : 'No notes yet.', 'muted gap-12'));
    let dayFrom = Infinity;
    for (const item of data.items) {
      const at = item.type === 'call' ? item.latest : item.created;
      if (at < dayFrom) {
        dayFrom = dayStart(at);
        out.push(h('div', { class: 'label day' }, dayLabel(at)));
      }
      if (item.type === 'call') {
        out.push(callRow(item, draw));
        if (ui.openCalls.has(item.id)) for (const t of item.turns) out.push(noteRow(t, true));
      } else out.push(noteRow(item, false));
    }
    list.replaceChildren(...out);
  };
  search.addEventListener('input', () => {
    ui.notesQuery = search.value;
    clearTimeout(draw.timer);
    draw.timer = setTimeout(draw, 120);
  });
  add(root, [h('div', { class: 'gap-12' }, search), list]);
  return draw();
}

async function pageNote(root) {
  const id = ui.params.id;
  // Another note opens with its kept version, as Android's openNote.
  if (ui.noteShown !== id) ui.showOriginal = false;
  ui.noteShown = id;
  const n = await api('note', id);
  if (!n) {
    heading(root, 'Note not found');
    return;
  }
  add(root, [back(), p(dateTime(n.created) + ' · ' + n.recorded, 'muted small')]);
  // Where the note is, in plain words, and what can be done about it, for this note only.
  const st = n.state;
  const refresh = () => setTimeout(() => ui.page === 'note' && render(), 300);
  const sendNow = (label, kind) =>
    btn(label, kind, async (e) => {
      await saveEdits();
      toast('Sending…');
      const r = await attempt(e.currentTarget, () => api('sendAgain', id));
      if (r) toast(r);
      render();
    });
  if (st && st.sent && !n.redoing)
    add(root, [
      h('div', { class: 'btns gap-16' }, st.link ? btn('Open ↗', 'primary', () => openUrl(st.link)) : null),
      p(st.line, 'muted small gap-8'),
    ]);
  else if (st && st.plain && !n.redoing) {
    if (st.canSendPlain && S.link.configured) add(root, h('div', { class: 'btns gap-8' }, sendNow(fmt('Send to %1$s', S.link.who), 'quiet')));
  } else if (st && !n.redoing)
    add(root, card(
      (st.problem ? 'warncard' : 'panel') + ' gap-12',
      p(st.line, st.problem ? 'warn' : ''),
      h(
        'div',
        { class: 'btns gap-8' },
        st.canRetry ? btn(st.retryLabel, 'outline', () => act(() => api('retryRecording', id), null).then(refresh)) : null,
        st.canDiscard
          ? btn('Discard', 'quiet', async () => {
              if (await confirmDialog({ title: 'Discard the saved audio?', message: 'Partial text and reported costs stay in your notes.', ok: 'Discard', cancel: 'Keep', danger: true })) act(() => api('discardRecording', id), null).then(refresh);
            })
          : null,
        st.canSend ? sendNow(st.sendLabel, 'outline') : null,
        st.canDontSend
          ? btn("Don't send", 'quiet', async (e) => {
              const r = await attempt(e.currentTarget, () => api('dontSend', id));
              if (r) toast(r);
              render();
            })
          : null,
        st.problem && n.canSendReport
          ? btn(n.reportLabel, 'quiet', async (e) => {
              toast('Sending the report…');
              const r = await attempt(e.currentTarget, () => api('sendReport', id));
              if (r) toast(r);
              render();
            })
          : null,
      ),
    ));
  if (n.chiefReply)
    add(root, card('tint gap-16', label(fmt('From %1$s', S.link.who)), h('div', { class: 'text pre gap-4', style: 'font-size:15px;user-select:text' }, n.chiefReply), h('div', { class: 'btns gap-8' }, btn('Copy', 'quiet', () => act(() => api('copyReply', id), toast)))));
  if (n.processingFailed)
    add(root, [
      p(fmt("Couldn't refine this note: %1$s Below is what you said.", n.processingFailed), 'warn gap-12'),
      n.canRefineAgain ? h('div', { class: 'btns gap-8' }, btn('Refine again', 'outline', async (e) => {
        await saveEdits();
        toast('Refining your text…');
        const r = await attempt(e.currentTarget, () => api('refineAgain', id));
        if (r) toast(r);
        render();
      })) : null,
    ]);
  const original = n.twoVersions && (ui.showOriginal || n.version === 'original');
  const shown = original ? n.original : n.text;
  if (n.twoVersions)
    add(root, h('div', { class: 'gap-16' }, chips([['refined', 'Refined'], ['original', 'What you said']], original ? 'original' : 'refined', async (v) => {
      await saveEdits();
      ui.showOriginal = v === 'original';
      render();
    })));
  else if (n.assistant && n.assistant.sent) add(root, strong('What you said', 'gap-16'));
  const editor = h('textarea', { class: 'editor', placeholder: 'No text yet', id: 'note-editor', disabled: n.redoing });
  editor.value = shown;
  let base = shown;
  let timer = null;
  const saveEdits = async () => {
    clearTimeout(timer);
    timer = null;
    const now = editor.value.trim();
    if (now === base.trim()) return;
    base = now;
    try {
      // Edits belong to the version you are looking at, as Android's saveEdits decides it.
      await api('editNote', id, { original: ui.showOriginal, text: now });
    } catch (e) {
      toast('Could not save your changes');
    }
  };
  editor.addEventListener('input', () => {
    clearTimeout(timer);
    timer = setTimeout(saveEdits, 900);
  });
  editor.addEventListener('blur', saveEdits);
  ui.beforeLeave = saveEdits;
  ui.noteDirty = () => editor.value.trim() !== base.trim();
  add(root, [
    h('div', { class: 'gap-12' }, editor),
    h('div', { class: 'btns gap-12' }, btn('Copy', 'primary', async () => {
      await saveEdits();
      act(() => api('copy', editor.value), toast);
    })),
  ]);
  if (n.files.length) add(root, p('📎 ' + n.files.join(', '), 'muted small gap-12'));
  add(root, p(n.cost, 'muted small gap-12'));
  if (n.anthropicCost) add(root, p(n.anthropicCost, 'muted small gap-4'));
  if (n.anthropicWarning) add(root, p(n.anthropicWarning, 'warn small gap-4'));
  if (n.redoing) add(root, p('Redoing with a smarter model… You can leave this screen.', 'ok gap-8'));
  const redo = btn('Redo with a smarter model', 'outline', async (e) => {
    await saveEdits();
    const r = await attempt(e.currentTarget, () => api('redo', id));
    if (r) toast(r);
    setTimeout(() => ui.page === 'note' && render(), 300);
  });
  redo.disabled = !n.canRedo;
  add(root, [h('div', { class: 'btns gap-16' }, redo), p(n.redoNote, 'muted small gap-4'), h('div', { class: 'mono gap-16', style: 'font-size:11px' }, n.details)]);
  if (n.versions.length > 1) {
    add(root, label('Versions'));
    add(root, card('list', n.versions.map((v, i) => row({
      title: fmt('Version %1$d', i + 1) + (v.shown ? '  ✓' : ''),
      sub: v.model + ' · ' + dateTimeShort(v.created),
      control: v.shown ? h('span', { class: 'small ok' }, 'Shown') : btn('Keep this version', 'quiet', async () => {
        await saveEdits();
        act(() => api('preferVersion', v.id));
      }),
    }))));
  }
  if (n.steps.length) {
    add(root, label('Steps'));
    add(root, card('', n.steps.map((s, i) => p(s.line, (s.failed ? 'warn' : 'body') + ' small' + (i ? ' gap-4' : '')))));
  }
  const links = h('div', { class: 'btns gap-16' });
  // Every step and try of this note, with the real errors and its network log: out of the way, one click.
  links.append(btn('Details', 'quiet', () => open('notedetails', { id })));
  if (n.audio)
    links.append(btn('Delete audio', 'quiet', async () => {
      await attempt(null, () => api('deleteNoteAudio', id));
      render();
    }));
  links.append(btn('Delete note', 'quiet', async () => {
    if (!(await confirmDialog({ title: 'Delete this note?', message: "Its text, versions, costs and audio are removed. This can't be undone.", ok: 'Delete', cancel: 'Keep', danger: true }))) return;
    ui.beforeLeave = null;
    try {
      await api('deleteNote', id);
    } catch (e) {
      toast(e.message);
    }
    goBack();
  }, { danger: true }));
  root.append(links);
}

/** A note's details: every step and try, with what went wrong, and its network log; Copy copies it all. */
async function pageNoteDetails(root) {
  const text = await api('noteDetails', ui.params.id);
  heading(root, 'Details', 'Every step and try of this note, with what went wrong. Copy it to send it on.');
  add(root, h('div', { class: 'btns gap-8' }, btn('Copy', 'primary', () => act(() => api('copy', text), () => toast('Copied')))));
  add(root, h('div', { class: 'mono pre gap-12', style: 'font-size:11px;color:var(--ink);user-select:text;white-space:pre-wrap' }, text));
}

/** The whole network log, newest first on screen (at most 400 lines; Copy copies all). */
async function pageNetLog(root) {
  const log = await api('networkLog');
  heading(root, 'Network log', 'Every request of the last days: when, what, the result, how long, sizes, and the body of error answers. No keys or what you said.');
  add(root, h('div', { class: 'btns gap-8' }, btn('Copy', 'primary', () => act(() => api('copyNetworkLog'), toast))));
  const lines = log.split('\n');
  add(root, h('div', { class: 'mono pre gap-12', style: 'font-size:10px;color:var(--ink);user-select:text;white-space:pre-wrap' }, lines.slice(Math.max(0, lines.length - 400)).reverse().join('\n')));
}

async function pageActivity(root) {
  heading(root, 'Activity', "Every note's steps: which model did what, how long it took and what it cost. Kept on this Mac with your notes; times include the connection.");
  const entries = await api('activity');
  if (!entries.length) add(root, p('No notes yet.', 'muted gap-16'));
  for (const e of entries)
    root.append(h(
      'div',
      { class: 'card clickable gap-12', onclick: () => open('note', { id: e.recordingId }) },
      h('div', { class: 'head-row' }, h('span', { class: 'muted small' }, dateTimeShort(e.created) + (e.route ? ' · ' + e.route : '')), h('span', { class: 'cost', style: 'color:var(--ink)' }, e.cost)),
      h('div', { class: 'note-text gap-4' }, e.preview),
      e.steps.length ? e.steps.map((s) => p(s.line, (s.failed ? 'warn' : 'body') + ' small gap-4')) : h('div', { class: 'mono gap-8', style: 'font-size:11px' }, e.models),
    ));
}

async function pageUsage(root) {
  if (S.cloud && S.cloud.on) return open('access'); // Counted in credits there.
  const m = ui.usageMonth;
  add(root, back());
  add(root, h('div', { class: 'head-row' }, h('h1', { class: 'title' }, monthName(m)), h('div', { class: 'btns' }, btn('‹ Earlier', 'quiet', () => {
    ui.usageMonth++;
    render();
  }, { attrs: { 'aria-label': 'Previous month' } }), m > 0 ? btn('Later ›', 'quiet', () => {
    ui.usageMonth--;
    render();
  }, { attrs: { 'aria-label': 'Next month' } }) : null)));
  const u = await api('usage', m);
  add(root, h('div', { class: 'tiles gap-12' }, [['Spent', u.spent], ['Talked', u.talked], ['Notes', u.notes]].map(([k, v]) => h('div', { class: 'tile' }, h('div', { class: 'muted small' }, k), h('div', { class: 'v' }, v)))));
  const models = card('gap-16', strong('By model'));
  if (!u.byModel.length) models.append(p('Nothing this month.', 'muted gap-8'));
  for (const x of u.byModel)
    add(models, [h('div', { class: 'head-row gap-12' }, h('span', { class: 'small', style: 'color:var(--ink)' }, x.name), h('span', { class: 'muted small' }, x.value)), h('div', { class: 'track' }, h('div', { style: 'width:' + Math.max(2, Math.round(x.share * 100)) + '%' }))]);
  add(root, [models, p(u.footnote, 'muted small gap-16'), u.anthropic ? p(u.anthropic, 'muted small gap-8') : null]);
}

// ------------------------------------------------------------------ settings

function pageSettings(root) {
  heading(root, 'Settings');
  const L = S.labels;
  add(root, [
    S.cloud ? [label('Access'), card('list', row({ title: 'Cloud or own keys', sub: S.cloud.on ? (S.cloud.signedIn ? 'Cloud, signed in as ' + S.cloud.name : 'Cloud, signed out') : 'Your own keys', onclick: () => { ui.accessTab = ''; open('access'); } }))] : null,
    label('Models & providers'),
    card('list',
      S.cloud && S.cloud.on ? null : row({ title: 'Soniox key', sub: S.keys.soniox ? 'Saved on this Mac · translator and live transcripts' : 'Optional · the translator word by word', onclick: () => open('soniox') }),
      S.cloud && S.cloud.on ? null : row({ title: 'OpenRouter key', sub: S.keys.own ? 'Saved on this Mac · speech, decisions and Refine' : 'Not set', onclick: () => open('key') }),
      row({ title: 'Anthropic key', sub: S.keys.anthropic ? (S.cloud && S.cloud.on ? 'Saved on this Mac · not used in cloud mode' : 'Saved on this Mac · Refine uses your Anthropic credits') : 'Optional · Refine on your Anthropic credits', onclick: () => open('anthropic') }),
      row({ title: 'Voice-to-text', sub: L.speech, onclick: () => open('models') }),
      row({ title: 'Text-to-speech', sub: L.voice, onclick: () => open('voices') }),
      row({ title: 'Refine', sub: L.refineModel, onclick: () => open('refineModel') })),
    label('Costs and activity'),
    card('list',
      row({ title: 'Usage', sub: 'What each month cost', onclick: () => open('usage') }),
      row({ title: 'Activity', sub: 'Which model did what, how long it took, what it cost', onclick: () => open('activity') })),
    label('Dictation'),
    card('list',
      row({ title: 'Refine instructions', sub: L.refinePrompt, onclick: () => open('refine') }),
      row({ title: 'Templates', sub: L.templates, onclick: () => open('templates') }),
      row({ title: 'Words', sub: L.words, onclick: () => open('words') }),
      row({ title: 'About you', sub: L.about, onclick: () => open('aboutyou') })),
    label('Assistant'),
    card('list', row({ title: 'Connection', sub: L.connection, onclick: () => open('assistant') })),
    label('Using ' + S.appName),
    card('list',
      row({ title: 'Start and insert', sub: fmt('Shortcut %1$s · %2$s', accelLabel(S.hotkey), S.permissions.accessibility ? (S.mac.insertMethod === 'direct' ? 'Insert types directly' : 'Insert pastes with ⌘V') : 'Insert copies'), onclick: () => open('start') }),
      row({ title: 'Hands-free', sub: 'Send words and timing', onclick: () => open('hfsettings') }),
      row({ title: 'Permissions', sub: (S.permissions.microphone === 'granted' ? 'Microphone allowed' : 'Microphone not allowed') + ' · ' + (S.permissions.accessibility ? 'Accessibility on' : 'Accessibility off'), onclick: () => open('start') })),
    label('Data on this Mac'),
    card('list',
      prefRow('Keep audio for 7 days', 'Needed to redo a note with a smarter model', 'retainAudio', S.retainAudio),
      row({ title: 'Delete saved audio', onclick: deleteAudio }),
      row({ title: 'Export settings', sub: 'All settings as a file, for another phone or Mac. Without keys, assistants, notes or recordings.', onclick: exportSettings }),
      row({ title: 'Import settings', sub: 'From a file exported on a phone or Mac', onclick: importSettings }),
      row({ title: 'App log', sub: 'Copy it for a bug report', onclick: () => act(() => api('copyAppLog'), toast) }),
      row({ title: 'Network log', sub: "Every connection to your assistant and the models, with error answers: see or copy it when something didn't arrive", onclick: () => open('netlog') }),
      prefRow('Window log', 'Logs what opens windows and takes the focus, for a bug report', 'windowLog', S.windowLog),
      row({ title: 'Copy window log', sub: 'Paste it where you report the problem', onclick: () => act(() => api('copyWindowLog'), toast) }),
      row({ title: 'Delete local data', sub: "Notes, transcripts, audio, templates, keys, your assistant's link and settings", onclick: deleteLocalData, warn: true })),
    S.telemetry && (S.link.configured || (S.everything && S.everything.waiting)) ? [label('Problems and speed'), problemsCard()] : null,
    label('About'),
    card('list',
      h('div', { class: 'row' }, p(S.cloud && S.cloud.on ? 'In cloud mode your voice and text go through ' + S.cloud.host + ' to the providers.' + ownInCalls() : 'Your voice and text go only to the providers you choose. With your own keys nothing goes through a server of this app' + (S.beta ? '; only the check for a new version asks one.' : '.'), 'muted')),
      row({ title: 'Source code', sub: 'Open source, MIT License · github.com/Philipp258/dictate-and-delegate', onclick: () => openUrl(S.sourceUrl) }),
      row({ title: 'Report a problem', sub: 'On GitHub', onclick: () => openUrl(S.sourceUrl + '/issues') }),
      row({ title: 'Check for updates', sub: updateLine(), id: 'check-updates', onclick: () => act(() => api('checkUpdates')) })),
    p(S.appName + ' ' + S.version, 'muted small center gap-16'),
  ]);
}

/** What goes to whoever looks after the app by itself, and everything at once on a click. */
function problemsCard() {
  const waits = S.everything && S.everything.waiting;
  return card('list',
    row({
      title: 'Send technical data',
      sub: S.telemetry.line,
      control: switchEl(S.telemetry.on, (on, input) =>
        api('setTelemetry', on).then(() => render(), (e) => {
          input.checked = !on;
          toast(e.message);
        }), 'Send technical data'),
    }),
    row({ title: 'What is sent', sub: 'Times, sizes, models, errors. Never text or audio.', onclick: whatIsSent }),
    row({ title: 'Send everything', sub: (S.everything && S.everything.line) || "When something is slow or doesn't work", onclick: waits ? retryEverything : sendEverything, id: 'send-everything' }),
    waits ? row({ title: "Don't send it", onclick: dropEverything, warn: true, id: 'drop-everything' }) : null);
}

const whatIsSent = () =>
  confirmDialog({
    title: 'What is sent',
    message: "For each request: when, how long it took, how much was sent, the kind of network, the model, and the error if it failed. For each note and call: how long it was, how long it took and whether it worked. \n\nNever what you said, recordings, names, keys or addresses. It goes only to the address your link names, and waits here while there's no network.",
    ok: 'OK',
    cancel: 'Close',
  });

async function sendEverything() {
  const offer = await attempt(null, () => api('everythingOffer'));
  if (!offer) return;
  if (offer.waiting) return render();
  const picked = await confirmDialog({
    title: fmt('Send everything to %1$s?', S.link.who),
    message: "Always goes along: the network log, and each recent note's steps without its text. It goes to the address your link names; without a network it waits here and goes by itself." + (offer.stays ? '\n\n' + offer.stays : ''),
    ok: 'Send',
    cancel: 'Cancel',
    checks: [
      { key: 'calls', label: 'Call logs, with what was said', checked: true },
      offer.recording ? { key: 'audio', label: fmt("The recording that couldn't be written down (%1$s)", offer.recording), checked: false } : null,
    ].filter(Boolean),
  });
  if (!picked) return;
  toast('Sending…');
  const r = await attempt(null, () => api('sendEverything', picked));
  if (r) toast(r);
  refreshSoon();
}

/** One waits: tried now. */
async function retryEverything() {
  toast('Sending…');
  const r = await attempt(null, () => api('retryEverything'));
  if (r) toast(r);
  refreshSoon();
}

async function dropEverything() {
  if (!(await confirmDialog({ title: "Don't send it?", message: 'What was put together is deleted. If it is being sent right now, it may still arrive.', ok: "Don't send it", cancel: 'Keep', danger: true }))) return;
  await attempt(null, () => api('dropEverything'));
  refreshSoon();
}

async function deleteAudio() {
  if (!(await confirmDialog({ title: 'Delete all saved audio?', message: 'Text and costs stay. Notes can no longer be redone.', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
  const r = await attempt(null, () => api('deleteSavedAudio'));
  if (r) toast(r);
}

async function deleteLocalData() {
  const ok = await confirmDialog({
    title: 'Delete local data?',
    message: "This deletes what " + S.appName + " keeps on this Mac: your notes, transcripts and conversations, audio, templates, words, About you, your OpenRouter, Anthropic and live transcription keys, your assistant's link and settings. It can't be undone. Your accounts at OpenRouter and Anthropic stay as they are." + (S.cloud && S.cloud.signedIn ? ' So does your cloud account with its credits; this Mac is signed out of it.' : ''),
    ok: 'Delete everything',
    cancel: 'Keep',
    danger: true,
  });
  if (!ok) return;
  const r = await attempt(null, () => api('deleteLocalData'));
  if (r) {
    toast(r);
    go('welcome');
  }
}

async function exportSettings() {
  const r = await attempt(null, () => api('exportSettings'));
  if (r) toast(r);
}

async function importSettings() {
  const ok = await confirmDialog({ title: 'Import settings?', message: 'Your settings here are replaced by those in the file. Templates and words are added to yours. Keys, assistants, notes and recordings stay as they are.', ok: 'Choose file…', cancel: 'Cancel' });
  if (!ok) return;
  const r = await attempt(null, () => api('importSettings'));
  if (r) {
    toast(r);
    render();
  }
}

async function pageModels(root) {
  heading(root, 'Speech model', S.appName + ' uses this model for every note.');
  const list = h('div', { class: 'gap-8' });
  const foot = p('', 'muted small gap-16');
  const draw = async () => {
    const data = await api('speechModels', ui.modelsQuery, ui.modelsSort);
    foot.textContent = fmt('Word and speed dots are editorial estimates, not measurements of your voice. Prices per minute from %1$s.', data.priceDate);
    const out = data.models.map((m) =>
      h('div', { class: 'card clickable gap-8' + (m.id === data.selected ? ' selected' : ''), onclick: async () => {
        const r = await attempt(null, () => api('setSpeechModel', m.id));
        if (r) {
          toast(r);
          goBack();
        }
      } }, h('div', { class: 'head-row' }, strong(m.name), h('span', { class: 'cost', style: 'color:var(--ink)' }, m.perMinute)), h('div', { class: 'mono gap-4', style: 'font-size:11px' }, m.meta)));
    list.replaceChildren(...(out.length ? out : [p('No models match.', 'muted gap-8')]));
  };
  const sorts = chips([['recommended', 'Best overall'], ['accuracy', 'Most accurate'], ['cost', 'Cheapest'], ['speed', 'Fastest']], ui.modelsSort, (v) => {
    ui.modelsSort = v;
    render();
  });
  const search = input({ type: 'search', value: ui.modelsQuery, placeholder: 'Search models', cls: 'search' });
  search.addEventListener('input', () => {
    ui.modelsQuery = search.value;
    draw();
  });
  add(root, [h('div', { class: 'gap-12' }, sorts), h('div', { class: 'gap-12' }, search), list, foot]);
  await draw();
  // When the chosen model is busy or rate-limited (HTTP 429, 5xx): another host's model, same key.
  const fb = (await api('speechModels', '', 'recommended')).fallback;
  if (fb)
    add(root, [
      h('div', { class: 'label gap-16' }, "When it's busy"),
      p(fb.line, 'muted small gap-4'),
      h('div', { class: 'gap-8' }, chips(fb.choices.map((c) => [c.id, c.label]), (fb.choices.find((c) => c.on) || { id: '' }).id, async (v) => {
        await attempt(null, () => api('setPref', 'fallbackModel', v));
        render();
      })),
    ]);
}

async function pageVoices(root) {
  heading(root, 'Text-to-speech', "Reads your assistant's replies aloud in hands-free calls. Made for English; German works too, other languages aren't tried. The Mac's own voice is an English one until you pick another.");
  const v = await api('voices');
  add(root, card('list gap-12', v.choices.map((c) => row({
    title: (c.id === v.current ? '✓  ' : '') + c.name,
    sub: c.note,
    onclick: async () => {
      await attempt(null, () => api('setPref', 'hfVoice', c.id));
      render();
    },
  }))));
  const current = v.choices.find((c) => c.id === v.current);
  if (current && current.system) {
    const voices = await api('systemVoices').catch(() => []);
    const select = h('select', { 'aria-label': "The Mac's voice" }, h('option', { value: '' }, 'Default English voice'), voices.map((x) => h('option', { value: x.name }, x.name + (x.lang ? ' · ' + x.lang : ''))));
    select.value = v.macVoice;
    select.addEventListener('change', () => api('setPref', 'macVoice', select.value).then(() => toast('✓ Saved'), (e) => toast(e.message)));
    add(root, [strong("The Mac's voice", 'gap-16'), h('div', { class: 'gap-8' }, select)]);
  }
  add(root, p("The voice models run through OpenRouter with your key; what they cost shows on each note and in Usage. The Mac's voice works offline, and takes over when OpenRouter fails. When a voice model fails, the call bar says why.", 'muted small gap-12'));
}

function pageRefineModel(root) {
  const direct = S.keys.anthropic;
  const openRouterTab = !direct || ui.refineOpenRouterTab;
  heading(root, 'Refine model', direct
    ? 'With your Anthropic key, ✨ Refine goes to the Claude model you pick here. If Anthropic fails, it goes through OpenRouter, to the OpenRouter model.'
    : '✨ Refine goes through OpenRouter to the model you pick here. Add an Anthropic key under Models & providers to use Claude on your Anthropic credits.');
  if (direct)
    add(root, h('div', { class: 'gap-12' }, chips([['anthropic', 'Anthropic · ' + (ui.refineData ? ui.refineData.claudeName : 'Claude')], ['openrouter', 'OpenRouter · ' + (ui.refineData ? ui.refineData.openRouterName : '…')]], openRouterTab ? 'openrouter' : 'anthropic', (v) => {
      ui.refineOpenRouterTab = v === 'openrouter';
      render();
    })));
  const list = h('div', { class: 'gap-8' }, p("Loading OpenRouter's models…", 'muted gap-8'));
  const modelCard = (m, selected, onpick) => h('div', { class: 'card clickable gap-8' + (selected ? ' selected' : ''), onclick: onpick }, h('div', { class: 'head-row' }, strong(m.name), h('span', { class: 'cost', style: 'color:var(--ink)' }, m.price)), h('div', { class: 'mono gap-4', style: 'font-size:11px' }, m.meta));
  const fill = async () => {
    const data = await api('refineModels').catch((e) => ({ error: e.message, claude: [], openRouter: null }));
    const first = !ui.refineData;
    ui.refineData = data;
    if (!list.isConnected && !first) return;
    if (!openRouterTab) {
      list.replaceChildren(...data.claude.map((c) => modelCard(c, c.selected, async () => {
        act(() => api('setClaudeModel', c.id), (r) => (toast(r), render()));
      })), p("Prices per million tokens in / out, Anthropic's list prices.", 'muted small gap-12'));
      return;
    }
    if (!data.openRouter) return list.replaceChildren(p(data.error || 'Could not load the models.', 'warn gap-8'));
    const draw = () => {
      const q = ui.refineQuery.trim().toLowerCase();
      let shown = 0;
      const out = [];
      for (const m of data.openRouter) {
        if (q && !m.id.toLowerCase().includes(q) && !m.name.toLowerCase().includes(q)) continue;
        // The whole catalog is long; without a search, the first 40 (the default comes first).
        if (!q && shown >= 40 && m.id !== data.selected) continue;
        shown++;
        out.push(modelCard(m, m.id === data.selected, async () => {
          act(() => api('setRefineModel', m.id, m.name), (r) => (toast(r), render()));
        }));
      }
      rows.replaceChildren(...(out.length ? out : [p('No models match.', 'muted gap-8')]));
    };
    const search = input({ type: 'search', value: ui.refineQuery, placeholder: 'Search models', cls: 'search' });
    search.addEventListener('input', () => {
      ui.refineQuery = search.value;
      draw();
    });
    const rows = h('div');
    list.replaceChildren(search, rows, p('Prices per million tokens in / out' + (S.cloud && S.cloud.on ? '.' : ', from OpenRouter.'), 'muted small gap-12'));
    draw();
    if (first && direct) render();
  };
  root.append(list);
  fill();
}

function pageRefine(root) {
  heading(root, 'Refine instructions', "Your words come first, always. Then ✨ Refine turns them into the text you need: it works out what it's for (a message, an email, a note), follows what you asked for and fills in your templates.");
  example(root);
  const prompt = h('textarea', { rows: 12, maxlength: 4000, id: 'refine-prompt', style: 'font-size:13px' });
  api('refinePrompt').then((r) => (prompt.value = r.prompt));
  add(root, [
    strong('Instructions for Refine', 'gap-24'),
    p('About you, your words and the template you name are added automatically.', 'muted small gap-4'),
    h('div', { class: 'gap-8' }, autosave(prompt, (v) => api('setRefinePrompt', v))),
    h('div', { class: 'btns gap-8' }, btn('Reset to default', 'quiet', async () => {
      act(() => api('resetRefinePrompt'));
    })),
  ]);
}

async function pageTemplates(root) {
  heading(root, 'Templates', "Keep texts you write again and again, like an application for an apartment. Then dictate which one you want and what's different this time.");
  add(root, card('panel gap-16', label('You say'), p('“Use my apartment application for the two-room flat on Hauptstraße 5, the viewing is on Saturday, and mention that I work from home.”', 'body gap-4'), p('Click ✨ Refine and ' + S.appName + ' writes your application with these details, ready to paste.', 'muted gap-4')));
  const all = await api('templates');
  if (!all.length) add(root, p('No templates yet.', 'muted gap-16'));
  else add(root, card('list gap-16', all.map((t) => row({ title: t.name.trim() ? t.name : 'Untitled', sub: t.preview, onclick: () => open('template', { id: t.id }) }))));
  add(root, [
    h('div', { class: 'btns gap-16' }, btn('New template', 'primary', () => open('template', { id: '' }))),
    p('Your templates stay on this Mac. Only the one you ask for is sent to the AI, together with your dictation.', 'muted small gap-12'),
  ]);
}

async function pageTemplate(root) {
  const id = ui.params.id || '';
  const t = id ? await api('template', id) : null;
  const max = await api('templateMax').catch(() => 8000);
  heading(root, t ? 'Edit template' : 'New template');
  const name = input({ value: t ? t.name : '', placeholder: 'For example: Apartment application' });
  const text = h('textarea', { rows: 14, maxlength: max, placeholder: 'Your template' });
  text.value = t ? t.text : '';
  const save = btn('Save', 'primary', async () => {
    if (!name.value.trim() || !text.value.trim()) return toast('Give the template a name and a text');
    const r = await attempt(save, () => api('saveTemplate', t ? t.id : null, name.value, text.value));
    if (r) {
      toast('Template saved');
      goBack();
    }
  });
  add(root, [
    strong('Name', 'gap-16'),
    h('div', { class: 'gap-8' }, name),
    strong('Text', 'gap-16'),
    p("Paste or type the text as you'd send it.", 'muted small gap-4'),
    h('div', { class: 'gap-8' }, text),
    h('div', { class: 'btns gap-16' }, save, t ? btn('Delete template', 'quiet', async () => {
      if (!(await confirmDialog({ title: 'Delete this template?', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
      await attempt(null, () => api('deleteTemplate', t.id));
      goBack();
    }, { danger: true }) : null),
  ]);
}

async function pageWords(root) {
  heading(root, 'Words', 'Used to spell names and terms right, in transcription and processing.');
  const field = input({ placeholder: 'Add a word or name', id: 'word-input' });
  const box = h('div');
  const draw = (words) => {
    box.replaceChildren(label('Your words'), words.length ? h('div', { class: 'chips' }, words.map((w) => h('button', { class: 'chip word', 'aria-label': fmt('Remove %1$s', w), onclick: () => act(() => api('removeWord', w), (r) => (r ? draw(r) : render())) }, w + '   ✕'))) : p('No words yet.', 'muted'));
  };
  const addWord = async () => {
    const w = field.value;
    field.value = '';
    const r = await attempt(null, () => api('addWord', w));
    if (r) draw(r);
    field.focus();
  };
  field.addEventListener('keydown', (e) => e.key === 'Enter' && addWord());
  add(root, [h('div', { class: 'field-row gap-16' }, field, btn('Add', 'outline', addWord)), box]);
  draw(await api('words'));
}

async function pageAboutYou(root) {
  heading(root, 'About you', 'Helps ' + S.appName + ' spell names right and process each note for its purpose.');
  const a = await api('aboutYou');
  let selected = a.selected.slice();
  const topics = h('div', { class: 'chips gap-12' }, a.topics.map((t) => {
    const chip = h('button', { class: 'chip' + (selected.includes(t) ? ' on' : '') }, t);
    chip.addEventListener('click', async () => {
      selected = selected.includes(t) ? selected.filter((x) => x !== t) : [...selected, t];
      chip.classList.toggle('on', selected.includes(t));
      const r = await attempt(null, () => api('setTopics', selected));
      if (r) selected = r;
      else render();
    });
    return chip;
  }));
  const about = h('textarea', { rows: 5, maxlength: 2000, placeholder: 'For example: I build an app called Dictate & Delegate. Jana is a colleague. Write numbers as digits.' });
  about.value = a.about;
  add(root, [strong('What you usually dictate', 'gap-16'), topics, strong('Anything else ' + S.appName + ' should know?', 'gap-24'), h('div', { class: 'gap-8' }, autosave(about, (v) => api('setAbout', v)))]);
}

// ------------------------------------------------------------------ start (Mac)

async function pageStart(root) {
  heading(root, 'Start and insert', 'Start with your shortcut in any app; Insert puts the text where you type.');
  add(root, card('gap-16',
    strong('Dictation shortcut'),
    p('Starts and stops a dictation in any app. During a hands-free call it sends what you said at once.', 'muted small gap-4'),
    h('div', { class: 'gap-8' }, recorder('dictate')),
    strong('Hands-free shortcut', 'gap-16'),
    p('Starts a hands-free call with your assistant; pressed during a call, it ends it.', 'muted small gap-4'),
    h('div', { class: 'gap-8' }, recorder('call'))));
  const method = S.mac.insertMethod;
  const pick = (v) => async () => {
    await attempt(null, () => api('setPref', 'insertMethod', v));
    render();
  };
  add(root, [
    label('Insert'),
    card('list',
      row({ title: (method === 'paste' ? '✓  ' : '') + 'Paste — recommended', sub: 'Puts the text on the clipboard, presses ⌘V, then puts back what you had copied. Works in every app that takes ⌘V.', onclick: pick('paste') }),
      row({ title: (method === 'direct' ? '✓  ' : '') + 'Type directly through Accessibility', sub: "Sets the text in the field without the clipboard. Works in the Mac's own text fields; where it doesn't land, it pastes instead.", onclick: pick('direct') }),
      prefRow('Insert automatically when the transcript is ready', 'The transcript goes to the cursor by itself, without clicking Insert. Refine and Send still wait for you.', 'autoInsert', S.mac.autoInsert)),
  ]);
  const devices = await api('micDevices').catch(() => []);
  const select = h('select', { 'aria-label': 'Microphone' }, h('option', { value: '' }, 'System default'), devices.map((d) => h('option', { value: d.id }, d.label || 'Microphone')));
  select.value = devices.some((d) => d.id === S.mac.micDevice) ? S.mac.micDevice : '';
  select.addEventListener('change', () => api('setPref', 'micDevice', select.value).then(() => toast('✓ Saved'), (e) => toast(e.message)));
  const opacityValue = h('span', { class: 'muted small' }, S.mac.bubbleOpacity + ' %');
  const opacity = h('input', { type: 'range', min: 20, max: 100, step: 5, value: S.mac.bubbleOpacity, 'aria-label': 'Panel opacity' });
  opacity.addEventListener('input', () => (opacityValue.textContent = opacity.value + ' %'));
  opacity.addEventListener('change', () => api('setPref', 'bubbleOpacity', Number(opacity.value)).catch((e) => toast(e.message)));
  add(root, [
    label('Microphone and panel'),
    card('',
      strong('Microphone'),
      h('div', { class: 'gap-8' }, select),
      h('div', { class: 'head-row gap-16' }, strong('Panel opacity'), opacityValue),
      h('div', { class: 'gap-8' }, opacity),
      p('How solid the floating panel looks over other apps.', 'muted small gap-4')),
    label('Permissions'),
    microphoneCard(),
    accessCard(),
    h('div', { class: 'btns gap-12' }, btn('Test Insert in the app behind', 'quiet', async () => {
      const r = await attempt(null, () => api('testInsert', S.appName + ' inserted this.'));
      if (r && r.how) toast(r.how === 'copied' ? 'Copied instead, paste with ⌘V' : '✓ Inserted');
    })),
    p('Not needed: screen recording, contacts, location.', 'muted small gap-12'),
  ]);
}

// ------------------------------------------------------------------ hands-free

const quoteList = (words) => (words && words.length ? words.map((w) => '"' + w + '"').join(', ') : '–');

function liveLook(live) {
  switch (live) {
    case 'PLAYING':
    case 'REPLY_COMING':
      return ['🔊  ', 'play'];
    case 'SENDING':
      return ['📨  ', 'wait'];
    case 'SENT':
      return ['📨  ', ''];
    case 'REPLY_WAITING':
      return ['⏸  ', 'wait'];
    case 'WRITING':
      return ['✍️  ', 'wait'];
    case 'MUTED':
      return ['🔇  ', 'muted'];
    default:
      return ['🎙  ', ''];
  }
}

/** The call screen's meter: three bars moving with the microphone (full for your voice, faint for a sound, low for quiet). */
const HF_WEIGHT = [0.75, 1, 0.6];
function hfMeter(el, level, hearing) {
  const l = hearing === 'QUIET' ? 0 : Math.max(0, Math.min(1, Number(level) || 0));
  el.classList.toggle('sound', hearing === 'SOUND');
  el.classList.toggle('voice', hearing === 'VOICE');
  [...el.children].forEach((bar, i) => {
    bar.style.height = Math.max(4, Math.round(22 * Math.min(1, l * HF_WEIGHT[i] * 1.4))) + 'px';
  });
}

/** The last words of a call that is over, while they wait for the connection. */
const unsentLine = () => (S.link.unsent ? p(fmt("Not sent yet: the connection to %1$s is gone. It goes by itself once it's back.", S.link.who), 'warn gap-12') : null);

/** The call's part of the page, from a snapshot: started or not, the live line, reasons, words, cost. */
function callArea(snap) {
  const active = !!(snap && snap.active);
  ui.callActive = active;
  if (!active) {
    const start = btn('Start hands-free', 'primary', async () => {
      if (S.permissions.microphone !== 'granted' && S.permissions.microphone !== 'not-determined') {
        toast('Allow the microphone first');
        return open('start');
      }
      await attempt(start, () => api('startCall'));
    }, { block: true, tall: true });
    return h('div', null, p(fmt('Talk with %1$s while you drive or cook. Pause as long as you like; answers are read aloud.', S.link.who), 'body gap-4'), unsentLine(), h('div', { class: 'gap-16' }, start), h('div', { class: 'record-hint' }, 'or press ', h('kbd', null, accelLabel(S.callHotkey)), ' in any app'));
  }
  const live = h('div', { class: 'live', id: 'hf-live', role: 'status' });
  // What the microphone hears, moving with it, and what that means in words.
  const bars = h('span', { class: 'hf-meter', 'aria-hidden': 'true' }, h('i'), h('i'), h('i'));
  const hearing = h('span', { class: 'muted' }, '');
  const mic = h('div', { class: 'hf-mic gap-8' }, bars, hearing);
  // Why your words may not be coming through (live transcription failed, has no key, or brings no
  // words): for as long as it lasts.
  const off = p('', 'warn gap-8 hidden');
  const pending = p('', 'body gap-12 pre');
  const reasons = h('div', { class: 'reasons gap-4', id: 'hf-reasons' });
  const send = btn('Send now', 'primary', () => api('sendNow').catch((e) => toast(e.message)), { block: true, tall: true });
  const end = btn('End hands-free', 'quiet', () => api('endCall').catch((e) => toast(e.message)), { block: true, danger: true });
  const costLine = p('', 'muted small center gap-8');
  const area = h('div', null, live, mic, off, pending, strong('What it decided, and why', 'gap-16'), reasons, h('div', { class: 'gap-16' }, send), h('div', { class: 'gap-8' }, end), costLine, h('div', { class: 'record-hint' }, 'Send now: ', h('kbd', null, accelLabel(S.hotkey)), '   End: ', h('kbd', null, accelLabel(S.callHotkey))));
  area.update = (s) => {
    const [icon, cls] = liveLook(s.live);
    live.textContent = icon + (s.liveLabel || '');
    live.className = 'live ' + cls;
    off.textContent = s.trouble ? '⚠ ' + s.trouble : s.liveOff || '';
    off.classList.toggle('hidden', !s.trouble && !s.liveOff);
    hfMeter(bars, s.meter, s.hearing);
    hearing.textContent =
      s.hearing === 'VOICE'
        ? s.state === 'READING'
          ? 'Mic: your voice (it pauses the reply)'
          : s.liveWords
            ? 'Mic: your voice · words come live'
            : 'Mic: your voice · words come at your pause'
        : s.hearing === 'SOUND'
          ? 'Mic: a sound, not counted as speech'
          : 'Mic: quiet';
    const reasonList = Array.isArray(s.reasons) ? s.reasons.slice(0, 5) : [];
    // The state comes ten times a second (for the meter): the list is rebuilt only when it changed.
    const reasonsKey = JSON.stringify(reasonList);
    if (reasonsKey === area.reasonsKey) return rest(s);
    area.reasonsKey = reasonsKey;
    reasons.replaceChildren(...(reasonList.length ? reasonList.map((r) => h('div', null, h('span', { class: 't' }, r.at ? clock(r.at) : ''), r.text, r.times > 1 ? '  ×' + r.times : '')) : [h('div', { class: 'muted' }, 'Nothing yet.')]));
    rest(s);
  };
  const rest = (s) => {
    // Below it, always labelled: your words so far while listening, the assistant's while reading, or an error.
    const error = s.error || '';
    const heard = s.heard;
    pending.textContent = error
      ? error
      : s.phase === 'READING' && s.reply
        ? fmt('%1$s: %2$s', S.link.name || 'Assistant', s.reply)
        : s.pending
          ? fmt('You: %1$s', s.pending)
          : heard && !heard.counted
            ? fmt('Not counted as you: %1$s', '“' + heard.words + '”')
            : '';
    pending.className = 'text gap-12 pre ' + (error ? 'warn' : 'body');
    costLine.textContent = s.cost ? fmt('This call so far: %1$s', exact(s.cost)) : '';
    send.classList.toggle('hidden', !s.canSend);
  };
  area.update(snap);
  return area;
}

async function recentEvents(root) {
  const log = await api('handsFreeLog').catch(() => ({ empty: true }));
  add(root, strong('Recent events', 'gap-24'));
  const network = btn('Copy network log', 'outline', () => act(() => api('copyNetworkLog'), toast));
  if (log.empty) return add(root, [p("No events yet. They appear here once you've made a hands-free call.", 'muted small gap-4'), h('div', { class: 'btns gap-8' }, network)]);
  add(root, [
    h('div', { class: 'btns gap-8' }, btn('Copy last call', 'outline', () => act(() => api('copyHandsFreeLog', 1), toast)), btn('Copy last 3 calls', 'outline', () => act(() => api('copyHandsFreeLog', 3), toast)), network),
    h('div', { class: 'events gap-8', id: 'hf-events' }, log.lines),
  ]);
}

async function pageHandsFree(root) {
  heading(root, 'Hands-free');
  if (S.link.needsLink) return add(root, needsLinkCard());
  if (!S.link.configured) {
    add(root, [p('Connect your assistant first.', 'warn gap-16'), h('div', { class: 'btns gap-12' }, btn('Connect your assistant', 'outline', () => open('assistant')))]);
    return;
  }
  if (!S.handsFreeAvailable) add(root, p('Hands-free is not available in this build.', 'warn gap-12'));
  const snap = await api('call').catch(() => null);
  const holder = h('div', { id: 'hf-area' }, callArea(snap));
  ui.callArea = holder;
  root.append(holder);
  add(root, p(fmt('Talk as long as you like, pauses included: say %1$s at the end to send, %2$s to end. Send now and your shortcut send at once. A reply plays only while you\'re quiet with nothing unsent; one that comes while you talk is dropped, and your next message says so. Talk over a reply to stop it.', quoteList(S.handsFree.sendList), quoteList(S.handsFree.endList)), 'muted small gap-16'));
  add(root, h('div', { class: 'btns gap-8' }, btn('Hands-free settings', 'quiet', () => open('hfsettings'))));
  await recentEvents(root);
}

/** A 'call' event: the live parts update in place; a call that started or ended rebuilds them. */
function onCall(snap) {
  if (ui.page !== 'handsfree' || !ui.callArea || !ui.callArea.isConnected) return;
  const active = !!(snap && snap.active);
  const area = ui.callArea.firstChild;
  if (active !== ui.callActive || !area || !area.update) ui.callArea.replaceChildren(callArea(snap));
  else area.update(snap);
}

function wordsField(root, title, key, value, fallback) {
  const field = input({ value, placeholder: fallback });
  add(root, [strong(title, 'gap-16'), h('div', { class: 'gap-8' }, autosave(field, (v) => api('setPref', key, v)))]);
}

/** A number field in seconds, saved in milliseconds ("0.8", "30"). */
function secondsField(root, title, key, ms) {
  const field = input({ value: String(Math.round(ms) / 1000), cls: 'num' });
  field.style.maxWidth = '140px';
  add(root, [strong(title, 'gap-16'), h('div', { class: 'gap-8' }, autosave(field, (v) => {
    const n = Number(String(v).trim().replace(',', '.'));
    if (!Number.isFinite(n) || String(v).trim() === '') return 'Not a number yet.';
    return api('setPref', key, Math.round(n * 1000));
  }))]);
}

function decimalField(root, title, save, value) {
  const field = input({ value: Number(value).toFixed(1) });
  field.style.maxWidth = '140px';
  add(root, [strong(title, 'gap-16'), h('div', { class: 'gap-8' }, autosave(field, (v) => {
    const n = Number(String(v).trim().replace(',', '.'));
    if (!Number.isFinite(n) || String(v).trim() === '') return 'Not a number yet.';
    return save(n);
  }))]);
}

async function pageHfSettings(root) {
  const hf = S.handsFree;
  heading(root, 'Hands-free settings', "Only a send word at the end sends (a pause never does): Jev checks it was meant, after a moment of quiet (the send word alone, without Jev). Separate several with commas.");
  wordsField(root, 'Send words', 'hfSendWords', hf.sendWords, hf.defaultSend);
  wordsField(root, 'End words (send what came before, then end hands-free)', 'hfEndWords', hf.endWords, hf.defaultEnd);
  secondsField(root, 'Pause after which what you said is checked for a send word it missed (seconds)', 'hfEndOfTurnPauseMs', hf.pauseMs);
  add(root, [strong('Telling your voice from the background', 'gap-24'), p('Raise these if noise or other people take your turn; lower them if your quieter words are missed. The recent events below show each decision with its levels.', 'muted small gap-4')]);
  decimalField(root, 'Your voice must be this many times louder than the background', (v) => api('setPref', 'hfGate', v), hf.gate);
  decimalField(root, 'Speech needed to take your turn, within 1.5 seconds (seconds)', (v) => api('setPref', 'hfTakeMs', Math.round(v * 1000)), hf.takeMs / 1000);
  add(root, [strong('Sounds and voice', 'gap-24'), card('list gap-8', prefRow('Quiet sounds', 'Heard you, sent, reply coming, something failed', 'hfSounds', hf.sounds))]);
  secondsField(root, "Use the Mac's voice when the voice model takes longer than (seconds)", 'hfVoiceWaitMs', hf.voiceWaitMs);
  add(root, [
    card('list gap-12', prefRow('Keep the call audio open', "A reply starts at once; the call's audio stays on, silent, for the whole call", 'hfOpenAudio', hf.openAudio)),
    strong('Live transcription', 'gap-24'),
    card('list gap-8',
      prefRow('Live transcription', 'Your words are written down as you speak, and a send word sends at once. Off, or without a key: written down at each pause.', 'hfLive', hf.live),
      row({ title: 'Live transcription model', sub: S.labels.live, onclick: () => open('live') })),
  ]);
  await recentEvents(root);
}

async function pageLive(root) {
  heading(root, 'Live transcription model', "Writes down what you say while you speak, so a send word sends at once. It runs with your own key for the provider, billed by them for the time it's listening (closed after a minute without speech).");
  const data = await api('liveModels');
  add(root, card('list gap-12', data.choices.map((c) => row({
    title: (c.id === data.current ? '✓  ' : '') + c.name,
    sub: c.note,
    onclick: async () => {
      await attempt(null, () => api('setPref', 'hfLiveModel', c.id));
      render();
    },
  }))));
  for (const k of data.keys) {
    const field = input({ type: 'password', placeholder: k.saved ? 'Paste a new key to replace it' : 'Paste your key' });
    const save = btn('Save key', 'outline', async () => {
      if (!field.value.trim()) return toast('Paste your key first');
      const r = await attempt(save, () => api('saveLiveKey', k.provider, field.value));
      if (r) {
        toast(r);
        render();
      }
    });
    add(root, [
      strong(k.label, 'gap-24'),
      k.saved ? p('✓  A key is saved on this Mac, in the app\'s data folder (not encrypted).', 'ok small gap-4') : null,
      h('div', { class: 'gap-8' }, field),
      h('div', { class: 'btns gap-8' }, save, btn('Get a key', 'quiet', () => openUrl(k.url)), k.saved ? btn('Remove key', 'quiet', async () => {
        act(() => api('removeLiveKey', k.provider));
      }, { danger: true }) : null),
    ]);
  }
}

// ------------------------------------------------------------------ the page table and events

const PAGES = {
  welcome: pageWelcome,
  access1: (r) => pageAccess(r, true),
  access: (r) => pageAccess(r, false),
  soniox: pageSoniox,
  key1: (r) => pageKey(r, true),
  allow1: pageAllow,
  how1: pageHow,
  start1: pageStart1,
  insert1: pageInsert1,
  try1: pageTry,
  assistant1: (r) => pageAssistant(r, true),
  home: pageHome,
  notes: pageNotes,
  note: pageNote,
  notedetails: pageNoteDetails,
  netlog: pageNetLog,
  activity: pageActivity,
  usage: pageUsage,
  handsfree: pageHandsFree,
  hfsettings: pageHfSettings,
  live: pageLive,
  settings: pageSettings,
  key: (r) => pageKey(r, false),
  anthropic: pageAnthropic,
  models: pageModels,
  voices: pageVoices,
  refineModel: pageRefineModel,
  refine: pageRefine,
  templates: pageTemplates,
  template: pageTemplate,
  words: pageWords,
  aboutyou: pageAboutYou,
  assistant: (r) => pageAssistant(r, false),
  start: pageStart,
  setup: pageStart,
};

/** Pages main.js may ask for, mapped to this window's; before setup is done, the setup ones. */
function target(page) {
  const onboarded = S ? S.onboarded : true;
  if (!onboarded && page === 'access') return 'access1';
  if (!onboarded && page === 'assistant') return 'assistant1';
  if (!onboarded && page === 'key') return 'key1';
  return PAGES[page] ? page : 'home';
}

// A file dropped on the window must not replace the app with it.
for (const type of ['dragover', 'drop']) document.addEventListener(type, (e) => e.preventDefault());

for (const b of document.querySelectorAll('#sidebar .nav')) b.addEventListener('click', () => go(b.dataset.section));

/** "access:{…}": a cloud's invitation or sign-in link you opened. */
const linked = (page) => (String(page).startsWith('access:') ? JSON.parse(decodeURIComponent(String(page).slice(7))) : null);

dd.on('navigate', (page) => (linked(page) ? go(target('access'), linked(page)) : String(page).startsWith('note:') ? go('note', { id: String(page).slice(5) }) : go(target(page))));

dd.on('event', (name, payload) => {
  switch (name) {
    case 'call':
      return onCall(payload);
    case 'link': // One you opened from outside.
      if (!['assistant', 'assistant1'].includes(ui.page)) go(target('assistant'));
      ui.notice = { ok: !!payload.ok, message: String(payload.message || ''), slot: 'link' };
      return render();
    case 'notes':
      if (['home', 'notes', 'activity', 'usage'].includes(ui.page)) return refreshSoon();
      if (ui.page === 'note' && !(ui.noteDirty && ui.noteDirty())) return refreshSoon();
      return;
    case 'settings':
      if (ui.page === 'note' || ui.page === 'try1') return;
      return refreshSoon();
    case 'update': {
      if (S) S.update = payload;
      // While it downloads only the progress line changes; the rest redraws.
      const line = document.getElementById('update-progress');
      if (line && payload && payload.downloading) {
        line.textContent = fmt('Downloading… %1$d%', downloaded(payload));
        return;
      }
      if (['home', 'settings'].includes(ui.page)) return refreshSoon();
      return;
    }
  }
});

window.addEventListener('focus', () => {
  // Back from System Settings: permissions may have changed.
  if (['allow1', 'insert1', 'start', 'start1', 'home', 'settings'].includes(ui.page)) refreshSoon();
});

(async () => {
  const query = new URLSearchParams(location.search);
  const first = query.get('page') || '';
  if (query.get('app')) document.getElementById('brand').textContent = document.title = query.get('app');
  try {
    S = await api('state');
  } catch (e) {
    toast(e.message);
  }
  if (first.startsWith('note:')) {
    // From a "not written down / not sent" notification: that note.
    ui.page = 'note';
    ui.params = { id: first.slice(5) };
  } else if (linked(first)) {
    ui.page = target('access');
    ui.params = linked(first);
  } else ui.page = first ? target(first) : S && S.onboarded ? 'home' : 'welcome';
  render(true);
})();
