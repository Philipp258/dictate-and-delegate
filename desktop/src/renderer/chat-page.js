'use strict';
// The right side when a recording is open: its head, the text and the chat, the row of buttons below.

const chatEl = document.getElementById('chat');
const chat = { state: null, menu: null };

const chatAct = (name, arg, more) => dd.invoke('chat:act', name, arg, more);
const chatView = new ChatView({
  act: chatAct,
  ask: (title, text) => confirmDialog({ title, text, ok: 'Save', cancel: 'Cancel' }),
});
const chatTitle = h('h1', { class: 'chat-title' });
const chatUnder = h('div', { class: 'chat-under' });
const chatMenu = h('button', { type: 'button', class: 'icon-btn', title: 'More', 'aria-label': 'More', 'aria-haspopup': 'menu' }, pic('menu', 20));
const chatProblem = h('button', { type: 'button', class: 'chat-problem hidden' });
chatEl.append(
  h('header', { class: 'chat-head' }, h('div', { class: 'chat-names' }, chatTitle, chatUnder), chatMenu),
  chatProblem,
  chatView.tabs,
  chatView.sheet,
  chatView.picker,
  h('footer', { class: 'chat-foot' }, chatView.strip, chatView.row),
);
chatProblem.addEventListener('click', () => chat.state && chat.state.problem && chat.state.problem.again && chatAct('tryAgain'));

/** A recording, by a click in the list, the small window, a notification. */
function showChat(id) {
  if (ui.page === 'chat' && ui.params.id === id) return;
  leave();
  ui.stack = [];
  ui.page = 'chat';
  ui.params = { id };
  chat.state = null;
  drawFrame();
  dd.send('chat:show', id);
}

dd.on('chat', (s, id) => {
  if (ui.page !== 'chat' || (ui.params.id || '') !== id) return;
  if (!s) {
    chat.state = null;
    return go('home'); // It was deleted.
  }
  chat.state = s;
  chatEl.classList.toggle('live', s.live);
  chatView.update(s);
  if (chatTitle.textContent !== s.title) chatTitle.textContent = s.title;
  const under = s.live ? s.under : [s.kind, dateTime(s.created), s.ms > 0 ? length(s.ms) : ''].filter(Boolean).join(' · ');
  if (chatUnder.textContent !== under) chatUnder.textContent = under;
  chatProblem.classList.toggle('hidden', !s.problem);
  if (s.problem) chatProblem.replaceChildren(s.problem.text, ...(s.problem.again ? [' ', h('u', null, 'Try again')] : []));
  if (s.toast && s.toast !== chat.toast) toast(s.toast);
  chat.toast = s.toast;
});

const length = (ms) => {
  const s = Math.floor(ms / 1000);
  return s >= 3600 ? Math.floor(s / 3600) + ':' + two(Math.floor(s / 60) % 60) + ':' + two(s % 60) : Math.floor(s / 60) + ':' + two(s % 60);
};

// ------------------------------------------------------------------ the menu

function closeMenu() {
  if (!chat.menu) return;
  chat.menu.remove();
  chat.menu = null;
  document.removeEventListener('pointerdown', outside, true);
}
const outside = (e) => chat.menu && !chat.menu.contains(e.target) && !chatMenu.contains(e.target) && closeMenu();

chatMenu.addEventListener('click', async () => {
  if (chat.menu) return closeMenu();
  const s = chat.state;
  if (!s) return;
  const more = s.live ? null : await attempt(null, () => api('chatMenu', s.id));
  const item = (text, fn, warn) => h('button', { type: 'button', role: 'menuitem', class: warn ? 'warn' : '', onclick: () => {
    closeMenu();
    fn();
  } }, text);
  chat.menu = h('div', { class: 'menu', role: 'menu' }, item('Copy all of it', () => chatAct('copyAll')));
  if (more) {
    if (more.page) add(chat.menu, item(fmt("Open %1$s's page", more.who), () => openUrl(more.page)));
    if (more.meeting) add(chat.menu, item("The meeting's page", () => act(() => api('openMeeting', s.id), null)));
    if (more.sound) {
      add(chat.menu, item('Save the sound as a file…', () => act(() => api('saveSound', s.id), (r) => r && toast(r))));
      for (const a of more.takesSound) add(chat.menu, item(fmt('Give the sound to %1$s', a.name), () => act(() => api('giveSound', s.id, a.a), null)));
    }
    add(chat.menu, [item('Sound, costs and log', () => open('details', { id: s.id })), item('Delete…', deleteChat, true)]);
  }
  document.querySelector('.chat-head').append(chat.menu);
  document.addEventListener('pointerdown', outside, true);
  chat.menu.querySelector('button').focus();
});

async function deleteChat() {
  const s = chat.state;
  if (!s || s.live) return;
  const what = { Dictation: 'dictation', Conversation: 'conversation' }[s.kind] || 'chat';
  if (!(await confirmDialog({ title: fmt('Delete this %1$s?', what), message: 'Its text and its sound are deleted from ' + S.computer + '.', ok: 'Delete', cancel: 'Keep', danger: true }))) return;
  const next = nextOf(s.id);
  if ((await attempt(null, () => api('deleteChat', s.id))) === undefined) return;
  if (next) showChat(next);
  else go('home');
}

/** What is beside it in the list, for after it is gone. */
function nextOf(id) {
  const ids = [...historyEl.querySelectorAll('.note[data-id]')].map((r) => r.dataset.id), at = ids.indexOf(id);
  return at < 0 ? '' : ids[at + 1] || ids[at - 1] || '';
}
