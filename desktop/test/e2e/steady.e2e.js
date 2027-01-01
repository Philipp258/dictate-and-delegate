'use strict';
// A conversation in two languages while somebody reads along: how often words that stand there move,
// in the small window (folded, open, made wider) and in the app's; that the globe stays with an
// assistant; that the window can be pulled wider. DD_UI_OUT: pictures; DD_PART: only
// some of folded,open,window. Run: scripts/e2e.sh steady

const fs = require('fs');
const path = require('path');
const { nativeTheme } = require('electron');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { sleep, waitFor } = require('../../src/core/util');
const { BUILT_IN } = require('../../src/core/chat');
const { seed } = require('../support/samples');

const TALK = [
  ['Good evening, and thank you for coming all the way out here on such short notice, I know it is late.', 'Guten Abend, und danke, dass Sie so kurzfristig den ganzen Weg hierher gekommen sind, ich weiß, es ist spät.', 'en', 'de'],
  ['Kein Problem, der Zug war pünktlich, und vom Bahnhof sind es ja nur zehn Minuten zu Fuß.', 'No problem, the train was on time, and it is only ten minutes on foot from the station.', 'de', 'en'],
  ['Then let us begin with the garden. The old wall along the river has to be taken down before the spring.', 'Dann fangen wir mit dem Garten an. Die alte Mauer am Fluss muss vor dem Frühling abgerissen werden.', 'en', 'de'],
  ['Die Mauer steht unter Denkmalschutz, soweit ich weiß. Haben Sie schon mit der Stadt gesprochen?', 'The wall is a listed structure, as far as I know. Have you already spoken to the city?', 'de', 'en'],
  ['Not yet.', 'Noch nicht.', 'en', 'de'],
  ['Dann rufe ich morgen früh dort an und frage, welche Unterlagen wir brauchen und wie lange es dauert.', 'Then I will call there tomorrow morning and ask which documents we need and how long it takes.', 'de', 'en'],
];

/** In the page: looks at every frame where each word stands; a move is a stretch in which words that were there already are somewhere else than before. */
function watch() {
  const at = { was: new Map(), moves: 0, last: 0, on: true, words: 0 };
  const look = () => {
    if (!at.on) return;
    const now = new Map(), body = document.querySelector('.cv-body').getBoundingClientRect();
    [...document.querySelectorAll('.cv-list > *')].forEach((line, n) => {
      for (const kind of ['cv-said', 'cv-tr'])
        for (const el of line.querySelectorAll('.' + kind)) {
          let i = 0;
          const w = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
          while (w.nextNode())
            for (const m of w.currentNode.data.matchAll(/\S+/g)) {
              const r = document.createRange();
              r.setStart(w.currentNode, m.index);
              r.setEnd(w.currentNode, m.index + m[0].length);
              const b = r.getClientRects()[0];
              if (b && b.bottom > body.top && b.top < body.bottom) now.set(n + kind + i + m[0], [b.left, b.top]);
              i++;
            }
        }
    });
    let moved = false;
    for (const [k, [x, y]] of now) {
      const o = at.was.get(k);
      if (o && Math.hypot(o[0] - x, o[1] - y) > 1.5) moved = true;
    }
    const t = performance.now();
    if (moved) {
      if (t - at.last > 250) at.moves++;
      at.last = t;
    }
    at.was = now;
    at.words = Math.max(at.words, now.size);
    requestAnimationFrame(look);
  };
  window.steadyWatch = at;
  look();
}

module.exports = async function steady(dd) {
  const { ctx, hub } = dd, parts = (process.env.DD_PART || 'folded,open,window').split(','), out = process.env.DD_UI_OUT || '/tmp/dd-ui', before = !!process.env.DD_BEFORE, wrong = [];
  fs.mkdirSync(out, { recursive: true });
  nativeTheme.themeSource = 'dark';
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({ chat: () => 'Fine.' });
  process.env.DD_SONIOX_URL = soniox.url;
  process.env.DD_OPENROUTER_URL = router.url;
  await seed(ctx);
  const { win, board } = dd.small;
  win.webContents.on('console-message', (e) => ['error', 'warning'].includes(e.level) && wrong.push(e.message));
  const js = (code, w = win) => w.webContents.executeJavaScript(code);
  const shot = async (name, w = win) => {
    await sleep(350);
    fs.writeFileSync(path.join(out, name + '.png'), (await w.webContents.capturePage()).toPNG());
  };
  const start = async () => {
    await dd.recorder.press();
    await waitFor(() => soniox.ws && soniox.bytes > 3200, 8000, 'sound at the live service');
  };
  const stop = async () => {
    board.act('stop');
    await waitFor(() => !hub.now, 10000, 'the end of the recording');
    await sleep(300);
  };
  const results = {};
  const talk = async (name, w = win, shots = []) => {
    await js(`(${watch})()`, w);
    let n = 0;
    for (const [text, tr, lang, trLang] of TALK) {
      const said = soniox.both(text, tr, { lang, trLang, ms: 70, back: n % 2 === 1 });
      if (shots.includes(n)) {
        await sleep(900);
        fs.writeFileSync(path.join(out, `${name}-${n}-live.png`), (await w.webContents.capturePage()).toPNG());
      }
      await said;
      if (shots.includes(n)) await shot(`${name}-${n}`, w);
      n++;
    }
    results[name] = await js('steadyWatch.on = false; ({ moves: steadyWatch.moves, words: steadyWatch.words })', w);
  };
  const width = async (name, size) => {
    // Every button of the row in view, none pushed out.
    const over = await js("(() => { const r = document.querySelector('.cv-row'), b = r.getBoundingClientRect(); return Math.max(...[...r.children].map((c) => c.getBoundingClientRect().right)) - b.right; })()");
    if (over > 0.5) wrong.push(`${name}: the buttons need ${over} px more than there is at ${size}`);
  };

  if (parts.includes('folded')) {
    await start();
    board.act('translate', true);
    await sleep(500);
    await shot('small-0-on');
    await soniox.say('Hello, can you hear me?', { lang: 'en' });
    await shot('small-0-one-language');
    await talk('folded', win, [1, 3]);
    board.act('choose', BUILT_IN);
    await sleep(300);
    if (!before && !(await js("!!document.querySelector('[data-act=translate].on')"))) wrong.push('the globe is gone with an assistant');
    board.act('aloud', true);
    board.act('every', 180);
    await shot('small-1-assistant');
    if (!before) await width('assistant', 480);
    board.act('choose', -1);
    await stop();
  }
  if (parts.includes('open')) {
    await start();
    board.act('translate', true);
    board.act('expand');
    await sleep(500);
    await talk('open', win, [0, 2, 5]);
    if (!before) {
      const was = win.getBounds();
      const pull = (what, how, x, y) => js(`dd.send('small:drag', ${JSON.stringify(what)}, ${JSON.stringify(how)}, ${x}, ${y})`);
      await pull('start', 'e', 0, 0);
      await pull('move', 'e', 260, 0);
      await pull('end', 'e', 0, 0);
      await sleep(300);
      const now = win.getBounds();
      if (now.width !== was.width + 260 || now.x !== was.x || now.height !== was.height) wrong.push(`pulled wider: ${JSON.stringify(was)} → ${JSON.stringify(now)}`);
      await shot('small-2-wide');
      board.act('expand');
      await sleep(300);
      if (win.getBounds().width !== was.width + 260) wrong.push('folded, it is as narrow as before');
      board.act('expand');
      await pull('start', 'sw', 0, 0);
      await pull('move', 'sw', 2000, 90);
      await pull('end', 'sw', 0, 0);
      await sleep(300);
      const least = win.getBounds();
      if (least.width !== 420 || least.x + least.width !== now.x + now.width) wrong.push(`pulled at the left corner: ${JSON.stringify(least)}`);
      await shot('small-2-narrow');
      board.act('choose', BUILT_IN);
      board.act('aloud', true);
      board.act('every', 180);
      await sleep(300);
      await width('narrow', 420);
      await shot('small-2-narrow-assistant');
      for (const n of [1, 2]) dd.ctx.attachments.add('image', 'Screenshot ' + n, Buffer.from('JPG'), '.jpg', 'image/jpeg');
      dd.hub.changed();
      await sleep(400);
      await width('narrow, with two screenshots', 420);
      await shot('small-2-narrow-screenshots');
      dd.ctx.attachments.clearPending();
    }
    await stop();
    await shot('small-3-stopped');
  }
  if (parts.includes('window')) {
    await start();
    board.act('translate', true);
    dd.main.open('chat:' + hub.now.id);
    await waitFor(() => dd.main.win && dd.main.visible(), 5000, 'the window');
    dd.main.win.setSize(1000, 700);
    await sleep(700);
    await talk('window', dd.main.win, [2, 5]);
    await stop();
    await shot('window-stopped', dd.main.win);
  }
  console.log('words that stood there moved: ' + JSON.stringify(results));
  soniox.close();
  router.close();
  if (!before) for (const [name, most] of [['folded', 11], ['open', 8], ['window', 5]]) if (results[name] && results[name].moves > most) wrong.push(`${name}: the text moved ${results[name].moves} times, more than ${most}`);
  if (wrong.length) throw new Error([...new Set(wrong)].join('\n'));
};
