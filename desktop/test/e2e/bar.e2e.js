'use strict';
// The real small window as a bar, clicked with the mouse.
const assert = require('assert/strict'), fs = require('fs'), path = require('path');
const { screen } = require('electron');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { fakeLink } = require('../support/fake-link');
const { sleep, waitFor } = require('../../src/core/util');
module.exports = async function bar(dd) {
  const { ctx, hub, recorder, small } = dd, out = process.env.DD_UI_OUT; fs.mkdirSync(out, { recursive: true });
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({ chat: () => 'ok', transcript: () => 'said in the tunnel.' }), service = await fakeLink({ name: 'Alfred' });
  Object.assign(process.env, { DD_SONIOX_URL: soniox.url, DD_OPENROUTER_URL: router.url });
  ctx.prefs.set('onboarded', true); ctx.vault.set('openrouterKey', 'sk-or-v1-test'); ctx.vault.set('sonioxKey', 'test');
  const { connect } = require('../../src/core/link'); await connect(ctx, 0, service.link);
  const say = (...a) => console.log('BAR', ...a), bad = [];
  const check = (ok, what) => { say(ok ? 'ok  ' : 'FAIL', what); if (!ok) bad.push(what); };
  const js = (c) => small.win.webContents.executeJavaScript(c), W = () => small.win.getBounds();
  const shot = async (n) => { await sleep(250); fs.writeFileSync(path.join(out, n + '.png'), (await small.win.webContents.capturePage()).toPNG()); };
  const spot = (sel) => js(`(()=>{const e=[...document.querySelectorAll(${JSON.stringify(sel)})].find(x=>x.offsetParent);if(!e)return null;const r=e.getBoundingClientRect();return {x:Math.round(r.x+r.width/2),y:Math.round(r.y+r.height/2)}})()`);
  const mouse = (type, p) => small.win.webContents.sendInputEvent({ type, x: p.x, y: p.y, button: 'left', clickCount: 1, globalX: W().x + p.x, globalY: W().y + p.y });
  const click = async (sel) => { const p = await spot(sel); assert.ok(p, 'no ' + sel); mouse('mouseDown', p); mouse('mouseUp', p); return p; };
  const SIZE = '.cv-row [data-act=expand], .cv-row [data-act=bar], .cv-row button[data-act=show]:not(.cv-state)';
  const at = async () => { const p = await spot(SIZE); return { x: W().x + p.x, y: W().y + p.y }; };
  const begin = async (how) => { const n = soniox.connections; await recorder.start(how); await waitFor(() => soniox.connections > n && soniox.bytes > 3200, 8000, 'live'); return hub.now.id; };
  const over = () => waitFor(() => !hub.now && !hub.busy.length, 12000, 'the end');
  service.answer = (f, x) => { x.say('It takes six minutes.', { to: f.id, call: f.call }); x.done(f.id); };

  const one = await begin({ assistant: 0 }); await waitFor(() => small.win.isVisible(), 3000, 'window'); await sleep(500);
  check(W().height === 158, 'starts small ' + JSON.stringify(W()));
  const p1 = await at(); await click(SIZE); await sleep(300); check(W().height === 340, 'whole ' + W().height); const p2 = await at(); await shot('1-whole');
  await click(SIZE); await sleep(150); check(W().height === 52, 'bar ' + JSON.stringify(W())); const p3 = await at();
  check(Math.abs(p1.x - p2.x) < 3 && Math.abs(p1.x - p3.x) < 3, `size button stays: ${JSON.stringify([p1, p2, p3])}`);
  await click(SIZE); await sleep(120); check(small.board.state().bar, 'a second click at once does nothing');
  await sleep(500); await shot('2-listening');
  await soniox.say('How long do I boil eggs so that the yolk stays soft and the white is firm?', { stay: true }); await shot('3-talking');
  await soniox.say(' Tell me.'); await click('[data-act=send]'); await waitFor(() => service.of('said').length === 1, 8000, 'sent from the bar'); check(true, 'Send in the bar sends'); await sleep(900); await shot('4-answered');
  const txt = await js('document.body.innerText'); check(!/six minutes/.test(txt.replace(/\n/g, ' ')) || !small.board.state().bar, 'the answer is not in the bar: ' + JSON.stringify(txt.slice(0, 120)));
  const b0 = W(), s0 = await spot('.cv-state'); mouse('mouseDown', s0); await sleep(30);
  for (const d of [10, 30, 60]) { small.win.webContents.sendInputEvent({ type: 'mouseMove', x: s0.x + d, y: s0.y - d, button: 'left', modifiers: ['leftButtonDown'], globalX: b0.x + s0.x + d, globalY: b0.y + s0.y - d }); await sleep(40); }
  mouse('mouseUp', { x: s0.x, y: s0.y }); await sleep(300);
  check(W().x !== b0.x && small.board.state().bar, `dragged by its line, still a bar: ${JSON.stringify([b0, W()])}`); check(W().height === 52, 'keeps its height');
  const px = ctx.prefs.get('chatWidth', null); check(px === null || px >= 420, 'width kept: ' + px);
  await soniox.say('Tell me more, please?'); await shot('3b-question');
  for (let n = 2; n < 6; n++) { small.board.act('send'); await waitFor(() => service.of('said').length === n, 8000, 'message ' + n); await sleep(500); await soniox.say('And number ' + n + ', what about that one, tell me at length?'); }
  small.board.act('send'); await sleep(900); await click('.cv-state'); await sleep(700);
  check(W().height === 158, 'Show it opens the text'); const sc = await js("(()=>{const b=document.querySelector('.cv-body');return [b.scrollHeight-b.scrollTop-b.clientHeight,b.scrollHeight]})()"); check(sc[0] < 4 && sc[1] > 300, 'at the newest answer: ' + sc); await shot('4b-shown');
  await click(SIZE); await sleep(300); await click(SIZE); await sleep(1000);
  soniox.refuse = 503; soniox.ws.terminate(); await sleep(2500); await shot('5-lost'); check((await js("!!document.querySelector('.cv-state .bad')")), 'a lost connection stands there in red'); check(!!hub.now, 'it goes on');
  soniox.refuse = 0; await waitFor(() => js("!document.querySelector('.cv-state .bad')"), 20000, 'back'); await sleep(300);
  await click('[data-act=stop]'); await over(); await sleep(600); check(W().height === 52, 'bar after Stop'); await shot('6-stopped');
  await click('.cv-state'); await sleep(500); check([158, 340].includes(W().height), 'a click on the line shows the text ' + W().height); await shot('7-text');
  small.board.act('close'); await sleep(300);
  // next talk: as left
  await begin({ assistant: 0 }); await sleep(500); check(W().height === 158, 'left through the line: the next talk has its text'); await click(SIZE); await sleep(300); await click(SIZE); await sleep(1000);
  await click(SIZE); await sleep(1000); check(W().height === 158, 'text by the button'); await click('[data-act=stop]'); await over(); small.board.act('close'); await sleep(300);
  await begin({ assistant: 0 }); await sleep(500); check(W().height === 158, 'the next talk as you left it: text'); await click(SIZE); await sleep(300); await click(SIZE); await sleep(1000); await click('[data-act=stop]'); await over(); small.board.act('close'); await sleep(300);
  await begin({}); await soniox.say('Dear Anna, see you at ten.'); await sleep(500); check(W().height === 158, 'a dictation has its text'); await shot('8-dictation'); small.board.act('stop'); await over(); check(W().height === 158, 'also after Stop');
  // a long name, and the same spot low on the screen
  small.board.act('close'); await sleep(200); hub.name = () => 'The research assistant of the whole department on the third floor';
  service.answer = (f, x) => { x.say('Six.', { to: f.id, call: f.call }); x.done(f.id); };
  await begin({ assistant: 0 }); await sleep(500); const q1 = await at(); check(W().height === 52, 'starts as the bar'); await click(SIZE); await sleep(1000); check(W().height === 158, 'now small'); const q2 = await at();
  check(q1.x === q2.x && q1.y === q2.y, 'the size button is at the same spot, small and bar: ' + JSON.stringify([q1, q2]));
  await click(SIZE); await sleep(300); await click(SIZE); await sleep(1000); await soniox.say('How long?'); await click('[data-act=send]'); await waitFor(() => js("/answered/.test(document.querySelector('.cv-state').textContent)"), 10000, 'the offer').catch(async (e) => { say(JSON.stringify(hub.of(hub.now.id).chat.items.map((i) => [i.who, i.text, i.sent, i.request])), service.of('said').length, JSON.stringify(small.board.state().bar), await js('document.body.innerText')); throw e; }); await sleep(300); await shot('10-long');
  check(await js("(()=>{const e=document.querySelector('.cv-state > span');return /Show it$/.test(e.textContent)&&e.scrollHeight<=e.clientHeight+1})()"), 'a long offer is whole');
  await click('[data-act=stop]'); await over();
  // edges of the screen: at the right, low, with a wide window set
  small.board.act('close'); await sleep(200); const a = screen.getPrimaryDisplay().workArea; ctx.prefs.set('chatWidth', 900); ctx.prefs.set('chatX', a.width - 100); ctx.prefs.set('chatY', a.height - 100);
  await begin({ assistant: 0 }); await sleep(500); const e = W(); check(e.x + e.width <= a.x + a.width && e.y + e.height <= a.y + a.height, 'whole on the screen in the corner, wide setting ' + JSON.stringify(e)); await shot('9-corner');
  await sleep(300); await click('[data-act=show]:not(.cv-state)'); await sleep(500); check(W().width === 900, 'your width is back ' + W().width);
  small.board.act('stop'); await over(); soniox.close(); router.close();
  if (bad.length) throw new Error(bad.join('\n'));
};
