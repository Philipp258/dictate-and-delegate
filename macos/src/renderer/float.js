'use strict';
// The small window over a call: the newest bubbles, and the few things worth a click there.

const $ = (id) => document.getElementById(id);
const call = (method, ...args) => dd.invoke('translate', method, ...args);
let view = null,
  info = null,
  stream = null,
  zoom = 0;

const STATES = { starting: 'Starting…', connecting: 'Connecting…', listening: 'Listening', sleeping: 'Listening', reconnecting: 'Connection lost, trying again. Your words are kept.', paused: 'Paused', pausing: 'Pausing…', ending: 'Ending…' };

function render() {
  const f = info.float;
  if (f.zoom !== zoom) {
    zoom = f.zoom;
    document.documentElement.style.setProperty('--o', 13 * zoom + 'px');
    document.documentElement.style.setProperty('--t', 17 * zoom + 'px');
    // One line per original at this size; the newest three bubbles.
    stream = new Bubbles.Stream($('scroller'), { sizes: [13 * zoom, 17 * zoom], inset: 28, share: 1, last: 3 });
  }
  $('hide').textContent = f.hidden ? 'Only for me' : 'Can be shared';
  $('hide').title = f.hidden
    ? 'Asks macOS to leave this window out when you share your screen. Newer versions of macOS may show it anyway when the whole screen is shared; sharing a single window never shows it. Click to let it be seen.'
    : 'The others see this window when you share your screen. Click to keep it to yourself.';
  if (!view) return;
  $('pause').textContent = view.running ? 'Pause' : 'Resume';
  $('pause').disabled = ['pausing', 'ending', 'starting'].includes(view.state);
  $('dot').className = ['listening', 'sleeping'].includes(view.state) ? 'rec' : '';
  const bad = view.state === 'refused' && view.error ? view.error.message : view.problems.length ? view.problems[view.problems.length - 1].text : '';
  $('state').textContent = bad || (view.reading ? 'Reading aloud' : STATES[view.state] || '');
  $('state').title = $('state').textContent;
  $('state').className = bad ? 'bad' : '';
  const s = view.settings;
  stream.draw({ items: view.items.slice(-12), partial: view.partial, speaking: view.speaking, openTurn: view.openTurn, mine: s.mine, theirs: s.theirs, mode: s.mode });
}

$('less').onclick = () => call('changeFloat', { zoom: zoom - 0.1 });
$('more').onclick = () => call('changeFloat', { zoom: zoom + 0.1 });
$('hide').onclick = () => call('changeFloat', { hidden: !info.float.hidden });
$('pause').onclick = () => view && call(view.running ? 'pause' : 'resume');
$('show').onclick = () => call('show');
$('close').onclick = () => call('float', false);

function take({ talk, ...rest }) {
  info = rest;
  view = talk;
  render();
}
dd.on('translate:update', take);
call('state').then((r) => r.ok && take(r.value));
