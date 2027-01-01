'use strict';
// The app's window: your recordings on the left; on the right the one you opened, your assistants or
// the settings. This file moves between them; the pages are in the files beside it.

const PAGES = {
  welcome: pageWelcome, access1: pageMode, cloud1: pageCloud, key1: pageKey, soniox1: pageKey, allow1: pageAllow, try1: pageTry, over1: pageOver, connect1: pageConnect,
  home: pageHome, details: pageDetails,
  assistants: pageAssistants, builtin: pageBuiltIn, connect: pageConnect,
  settings: pageSettings, general: pageGeneral, speech: pageSpeech, language: pageLanguage, words: pageWords, mic: pageMic, send: pageSend, start: pageStart, method: pageMethod,
  permissions: pagePermissions, data: pageData, privacy: pagePrivacy, debug: pageDebug,
  access: pageAccess, mode: pageMode, cloud: pageCloud, key: pageKey, soniox: pageKey, vercel: pageKey, anthropic: pageKey, service: pageService, order: pageOrder, models: pageModels, voices: pageVoices,
  refineModel: pageRefineModel, refine: pageRefine, templates: pageTemplates, template: pageTemplate, about: pageAboutYou,
  usage: pageUsage, activity: pageActivity, netlog: pageNetLog,
};

// ------------------------------------------------------------------ moving between pages

function leave() {
  ui.notice = null;
  ui.explain = false;
  closeMenu();
  for (const t of ui.timers) clearInterval(t);
  ui.timers = [];
  if (ui.recorderCancel) ui.recorderCancel();
  if (ui.page === 'chat') dd.send('chat:show', '');
}

function to(page, params) {
  ui.page = PAGES[page] ? page : 'home';
  ui.params = params || {};
  render(true);
}

function go(page, params = {}) {
  leave();
  ui.stack = [];
  to(page, params);
}

function open(page, params = {}) {
  const from = { page: ui.page, params: ui.params };
  leave();
  ui.stack.push(from);
  to(page, params);
}

function goBack() {
  const prev = ui.stack[ui.stack.length - 1];
  if (!prev) return go(S && S.onboarded ? 'home' : 'welcome');
  if (prev.page === 'chat') return showChat(prev.params.id);
  leave();
  ui.stack.pop();
  return to(prev.page, prev.params);
}

/** The frame around every page: which half shows, what is chosen on the left. */
function drawFrame() {
  const isChat = ui.page === 'chat';
  chatEl.classList.toggle('hidden', !isChat);
  document.getElementById('content').classList.toggle('hidden', isChat);
  document.body.classList.toggle('setup', inSetup(ui.page) && ui.page !== 'try1' && !(S && S.onboarded));
  const section = (ui.stack[0] || ui).page === 'assistants' ? 'assistants' : isChat || inSetup(ui.page) ? '' : ui.page === 'home' ? 'home' : 'settings';
  for (const b of document.querySelectorAll('#nav .nav')) b.classList.toggle('on', b.dataset.page === section);
  for (const r of historyEl.querySelectorAll('.note[data-id]')) {
    const on = isChat && r.dataset.id === ui.params.id;
    r.classList.toggle('on', on);
    r.setAttribute('aria-selected', String(on));
  }
}

async function render(fresh = false) {
  const token = ++ui.renderToken;
  if (ui.recorderCancel) ui.recorderCancel(); // A shortcut recorder still listening stops.
  const { page } = ui;
  let state = S;
  try {
    state = await api('state');
  } catch (e) {
    toast(e.message);
  }
  if (token !== ui.renderToken) return;
  S = state;
  document.title = S.appName;
  document.body.classList.toggle('mac', S.mac);
  drawStart(list.now);
  drawFrame();
  if (page === 'chat') return;
  const root = h('div', { class: 'page', 'data-page': page });
  try {
    await PAGES[page](root);
  } catch (e) {
    console.warn('page ' + page + ': ' + ((e && e.stack) || e));
    add(root, p('This page couldn’t be shown: ' + e.message, 'warn gap-16'));
  }
  if (token !== ui.renderToken) return;
  const box = document.getElementById('content'), scroll = box.scrollTop;
  contentEl.replaceChildren(root);
  box.scrollTop = fresh ? 0 : scroll;
}

/** Draws the page again when nothing is being typed on it (typing would lose its place). */
function refreshSoon() {
  const a = document.activeElement;
  if (a && contentEl.contains(a) && ['INPUT', 'TEXTAREA', 'SELECT'].includes(a.tagName)) return;
  if (!modalEl.classList.contains('hidden') || ui.recorderCancel) return;
  clearTimeout(refreshSoon.timer);
  refreshSoon.timer = setTimeout(() => render(), 60);
}

// ------------------------------------------------------------------ what comes from the main process

/** "home", "chat:<id>", "connect:0", "cloud:{…}", "vercel:<key>": from the small window, a notification, a link you opened. */
function navigate(target) {
  const at = String(target).indexOf(':'), page = at < 0 ? String(target) : target.slice(0, at), rest = at < 0 ? '' : target.slice(at + 1);
  if (page === 'chat') return rest ? showChat(rest) : go('home');
  if (page === 'connect') return go('connect', { a: Number(rest.split(':', 1)[0]) || 0, link: rest.replace(/^\d*:?/, '') });
  if (page === 'cloud') return go(S && S.onboarded ? 'cloud' : 'cloud1', rest ? JSON.parse(rest) : {});
  if (page === 'vercel' && rest) return go('vercel', { offered: rest });
  return go(page);
}

dd.on('navigate', navigate);
dd.on('event', (name, payload) => {
  if (name === 'now') {
    const other = !!payload !== !!list.now;
    drawStart(payload);
    if (other && ui.page === 'try1') refreshSoon();
  } else if (name === 'history') {
    historySoon();
    if (ui.page === 'try1' || ui.page === 'details') refreshSoon();
  } else if (name === 'settings') {
    refreshSoon();
    historySoon();
  } else if (name === 'update') {
    const u = document.getElementById('update-progress');
    if (S) S.update = payload;
    if (u && payload && payload.downloading) u.textContent = payload.waits ? 'Update ready: it waits for the recording to end' : fmt('Downloading… %1$d%', downloaded(payload));
    else refreshSoon();
  } else if (name === 'toast') toast(payload);
});

// Something may have been allowed in the system's settings meanwhile.
window.addEventListener('focus', () => S && ['settings', 'mic', 'start', 'permissions'].includes(ui.page) && refreshSoon());

for (const b of document.querySelectorAll('#nav .nav')) {
  b.prepend(pic({ home: 'home', assistants: 'aloud', settings: 'gear' }[b.dataset.page], 17));
  b.addEventListener('click', () => go(b.dataset.page));
}

// ------------------------------------------------------------------ the keyboard

document.addEventListener('keydown', (e) => {
  if (!modalEl.classList.contains('hidden') || e.defaultPrevented) return;
  const typing = ['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement && document.activeElement.tagName);
  const mod = S && S.mac ? e.metaKey : e.ctrlKey;
  const does = (fn) => {
    e.preventDefault();
    fn();
  };
  if (mod && e.key === ',') return does(() => go('settings'));
  if (mod && e.key.toLowerCase() === 'f') return does(() => {
    searchEl.focus();
    searchEl.select();
  });
  if (mod && e.key.toLowerCase() === 'n') return does(() => attempt(null, () => api(list.now ? 'stop' : 'start')));
  if (ui.page === 'chat' && chat.state) {
    const live = chat.state.live;
    if (mod && e.key === 'Enter' && live) return does(() => chatAct('send'));
    if (mod && e.key.toLowerCase() === 'c' && !typing && !String(getSelection())) return does(() => chatAct(live ? 'copyAll' : 'copy'));
    if (mod && e.key.toLowerCase() === 'e' && !live && !typing) return does(() => chatView.change());
  }
  if (e.key === 'Escape') {
    if (chat.menu) return does(closeMenu);
    if (typing) return document.activeElement.blur();
    if (ui.stack.length) return does(goBack);
    if (ui.page !== 'home' && !inSetup(ui.page)) return does(() => go('home'));
  }
  return undefined;
});

(async () => {
  const first = new URLSearchParams(location.search).get('page') || 'home';
  try {
    S = await api('state');
  } catch (e) {
    toast(e.message);
  }
  loadHistory();
  navigate(first);
  dd.send('app:ready');
})();
