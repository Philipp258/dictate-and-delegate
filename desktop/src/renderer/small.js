'use strict';
// The small window over other apps. It never has the keyboard: the cursor stays in the app you're in.
// Between its buttons it can be dragged anywhere; its sides change its width, and unfolded, the lower
// edge its height and the corners both.

const box = document.getElementById('box');
/** A second click right after it became the bar, or the text again, would hit another button than the one you see. */
const SETTLE_MS = 400;
let asBar = false, live = false, strip = false, resized = -SETTLE_MS;
const act = (name, arg, more) => {
  if (performance.now() - resized < SETTLE_MS) return undefined;
  // Tried again, the bar's line says something else at once: a second click on it would bring the text back.
  if (asBar && ['tryAgain', 'sendAgain', 'again'].includes(name)) resized = performance.now();
  return dd.invoke('small:act', name, arg, more);
};
const view = new ChatView({ act, over: true });
const line = h('button', { type: 'button', class: 'line hidden' });
const attach = h('button', { type: 'button', 'data-act': 'attach', title: 'Attach something' }, pic('clip', 16), h('span', null, 'Attach'));
const grip = h('div', { class: 'grip', title: 'Drag to change the height', 'data-size': 's' });
const corner = h('div', { class: 'corner', title: 'Drag to change the size', 'data-size': 'se' });
const sides = ['w', 'e', 'sw', 'se'].map((to) => h('div', { class: 'side ' + to, 'data-size': to }));
const open = h('button', { type: 'button', title: 'Open it in the app' }, pic('open', 16), h('span', null, 'Open'));
const bottom = h('div', { class: 'bottom hidden' }, attach, grip, open, corner);
box.append(view.strip, view.row, line, view.tabs, view.picker, view.sheet, bottom, ...sides);

let said = null;
line.addEventListener('click', () => said && said.act && act(said.act, said.arg));
attach.addEventListener('click', () => act('attach'));
open.addEventListener('click', () => act('open'));

dd.on('small', (s) => {
  if (!s) return;
  // Before it is drawn: a hidden text can't be scrolled, so coming back it begins at its end again.
  if (asBar && !s.bar) view.toEnd();
  document.body.classList.toggle('bar', s.bar);
  view.update(s);
  said = s.line;
  line.classList.toggle('hidden', !s.line);
  if (s.line) {
    const fixed = ['muted', 'bad'].includes(s.line.color);
    line.className = 'line ' + (fixed ? s.line.color : '') + (s.line.act ? ' tap' : '') + (s.line.end ? ' end' : '');
    line.style.color = fixed ? '' : s.line.color || '';
    // The end of it is what counts while you talk (direction: rtl cuts the beginning off); the marks keep its order, also of a full stop.
    line.textContent = s.line.end ? '\u200e' + s.line.text + '\u200e' : s.line.text;
    line.title = s.line.text;
  }
  bottom.classList.toggle('hidden', !s.expanded || s.bar);
  box.classList.toggle('open', !!s.expanded);
  if (s.bar !== asBar || (s.bar && s.live !== live) || !!s.strip !== strip) resized = performance.now();
  asBar = s.bar;
  live = s.live;
  strip = !!s.strip;
});

// ---------------------------------------------------------------- moving it, by hand: a frameless window
// that never takes the focus gets no title bar drag on every system.
let from = null;
document.addEventListener('pointerdown', (e) => {
  if (e.button !== 0) return;
  dd.send('small:touch');
  const size = e.target.dataset && e.target.dataset.size, state = document.body.classList.contains('native-drag') ? null : e.target.closest('.cv-state');
  if (size) from = { how: size, x: e.screenX, y: e.screenY };
  else if ((!state && e.target.closest('button, a, .cv-body')) || document.body.classList.contains('native-drag')) return;
  else from = { how: 'move', x: e.screenX, y: e.screenY, state };
  document.body.setPointerCapture(e.pointerId);
  dd.send('small:drag', 'start', from.how);
});
document.addEventListener('pointermove', (e) => {
  if (!from) return;
  // A click on how it stands is one also when the hand shakes a little.
  if (from.state && Math.hypot(e.screenX - from.x, e.screenY - from.y) < 4) return;
  from.state = null;
  dd.send('small:drag', 'move', from.how, e.screenX - from.x, e.screenY - from.y);
});
for (const end of ['pointerup', 'pointercancel'])
  document.addEventListener(end, () => {
    if (from) dd.send('small:drag', 'end');
    if (from && from.state && end === 'pointerup') view.click({ target: from.state });
    from = null;
  });
document.addEventListener('pointerenter', () => dd.send('small:touch'));
document.addEventListener('wheel', () => dd.send('small:touch'), { passive: true });
dd.on('small:look', (look) => {
  document.body.classList.toggle('square', !!look.square);
  // Wayland moves a window only itself.
  document.body.classList.toggle('native-drag', !!look.nativeDrag);
});
dd.send('small:ready');
