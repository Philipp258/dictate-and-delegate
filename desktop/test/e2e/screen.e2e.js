'use strict';
// A recording of the screen in the real app, on a made-up screen: clicked with the mouse, what is said
// meanwhile stays here until Send, the talk goes on beside it, Delete, and the end of the recording while
// the screen is recorded. DD_SCREEN_PAGE: a page with at(second) to record; DD_SCREEN_SECONDS: how long;
// DD_UI_OUT: a folder for the pictures and the video. Run: DD_SCREEN=3024x1890 scripts/e2e.sh screen

const assert = require('assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync } = require('child_process');
const { BrowserWindow, screen } = require('electron');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { fakeLink } = require('../support/fake-link');
const { sleep, waitFor } = require('../../src/core/util');

/** Chromium's own made-up microphone would make up the screen too, so this is one: a tone that comes and goes. */
const MICROPHONE = `(() => {
  const c = new AudioContext(), o = c.createOscillator(), g = c.createGain(), b = c.createOscillator(), h = c.createGain(), to = c.createMediaStreamDestination();
  o.frequency.value = 220; g.gain.value = 0.15; b.frequency.value = 0.7; h.gain.value = 0.15;
  b.connect(h).connect(g.gain); o.connect(g).connect(to); o.start(); b.start();
  navigator.mediaDevices.getUserMedia = async () => to.stream.clone();
  navigator.mediaDevices.enumerateDevices = async () => [{ kind: 'audioinput', deviceId: 'default', groupId: '1', label: 'Made up' }];
})()`;
const PAGE = `<body style="margin:0;font:13px Arial;background:#fff"><h2 id=h></h2><pre id=p></pre><script>
function at(s){h.textContent='Order #'+(4200+s);p.textContent=Array.from({length:60},(_,i)=>'14:20:'+i+'  INFO job '+(9000+i*13+s)+' done in '+(i*29%400)+' ms').join('\\n')}at(0)</script>`;

module.exports = async function screenRecording(dd) {
  const { ctx, audio, hub, recorder, small, screenRecorder } = dd, out = process.env.DD_UI_OUT || fs.mkdtempSync(path.join(os.tmpdir(), 'dd-screen-'));
  fs.mkdirSync(out, { recursive: true });
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({ transcript: () => 'said without live text.' });
  const service = await fakeLink({ name: 'Alfred', accepts: ['files', 'report', 'data', 'recording'] });
  service.answer = (f, x) => {
    x.say('I see.', { to: f.id, call: f.call });
    x.done(f.id);
  };
  Object.assign(process.env, { DD_SONIOX_URL: soniox.url, DD_OPENROUTER_URL: router.url });
  ctx.prefs.set('onboarded', true);
  ctx.vault.set('openrouterKey', 'sk-or-v1-test');
  ctx.vault.set('sonioxKey', 'test');
  await require('../../src/core/link').connect(ctx, 0, service.link);
  await audio.win.webContents.executeJavaScript(MICROPHONE);
  const { bounds } = screen.getPrimaryDisplay(), zoom = bounds.width / 1512;
  const page = new BrowserWindow({ ...bounds, frame: false, show: false, focusable: false, webPreferences: { zoomFactor: zoom } });
  const own = path.join(out, 'page.html');
  fs.writeFileSync(own, PAGE);
  await page.loadFile(process.env.DD_SCREEN_PAGE || own);
  page.webContents.setZoomFactor(zoom);
  page.showInactive();
  small.win.moveTop();
  const show = (s) => page.webContents.executeJavaScript(`at(${s})`);

  const js = (c) => small.win.webContents.executeJavaScript(c), W = () => small.win.getBounds();
  const shot = async (n) => (await sleep(300), fs.writeFileSync(path.join(out, n + '.png'), (await small.win.webContents.capturePage()).toPNG()));
  const spot = (sel) => js(`(()=>{const e=[...document.querySelectorAll(${JSON.stringify(sel)})].find(x=>x.offsetParent);if(!e)return null;const r=e.getBoundingClientRect();return {x:Math.round(r.x+r.width/2),y:Math.round(r.y+r.height/2)}})()`);
  const click = async (sel) => {
    const p = await spot(sel);
    assert.ok(p, 'no ' + sel);
    for (const type of ['mouseDown', 'mouseUp']) small.win.webContents.sendInputEvent({ type, x: p.x, y: p.y, button: 'left', clickCount: 1, globalX: W().x + p.x, globalY: W().y + p.y });
  };
  const begin = async (how) => {
    const n = soniox.connections;
    await recorder.start(how);
    await waitFor(() => soniox.connections > n && soniox.bytes > 3200, 8000, 'the live service');
    await waitFor(() => small.win.isVisible(), 3000, 'the small window');
    await sleep(500);
    return hub.now.id;
  };
  const over = () => waitFor(() => !hub.now && !hub.busy.length && screenRecorder.idle(), 15_000, 'the end');
  const said = () => service.of('said'), RECORD = '.cv-row [data-act=screen]';
  const begun = async () => {
    try {
      await waitFor(() => screenRecorder.now || (small.board.message && small.board.message.bad), 30_000, 'the screen is recorded');
      if (!screenRecorder.now) throw new Error('it did not begin');
    } catch (e) {
      throw new Error(e.message + ': ' + JSON.stringify({ said: small.board.message, starting: !!screenRecorder.starting, log: fs.readFileSync(ctx.files.log, 'utf8').split('\n').slice(-12) }, null, 1));
    }
  };
  const record = async () => {
    await click(RECORD);
    await begun();
  };
  const ended = () => waitFor(() => screenRecorder.idle(), 8000, 'its last piece');

  // ---------------------------------------------- in a call
  const one = await begin({ assistant: 0, aloud: true });
  await shot('1-offer');
  await soniox.say('I want to show you something.');
  const rowAt = W().y + (await spot(RECORD)).y;
  await record();
  await sleep(1200);
  const seconds = Number(process.env.DD_SCREEN_SECONDS || 6), lines = { 1: 'So this is the order list.', 4: 'Here, this order, over.', 21: 'When I press recalculate, I get this down here.', 38: 'This number is wrong.', 53: 'Now it works.' };
  const saidAt = [];
  for (let s = 0, t0 = Date.now(); s < seconds; s++) {
    await show(s);
    if (lines[s]) saidAt.push(Date.now() - screenRecorder.now.rec.at), await soniox.say(lines[s]);
    if (s === 2) await shot('2-going');
    await sleep(Math.max(0, t0 + (s + 1) * 1000 - Date.now()));
  }
  await sleep(2500); // "over" would have acted by now.
  assert.equal(said().length, 0, 'the send word sends nothing of it');
  await click('[data-act=send]');
  await waitFor(() => said().length === 1, 8000, 'what was said before it');
  assert.equal(said()[0].text, 'I want to show you something.', 'Send takes only what was said before');
  assert.ok(screenRecorder.now, 'and the screen is still recorded');
  await click(RECORD);
  await waitFor(() => small.board.state().strip, 8000, 'the line with Delete and Send');
  await shot('3-waits');
  assert.ok(hub.now && !hub.now.stopped, 'the call goes on');
  assert.ok(Math.abs(W().y + (await spot(RECORD)).y - rowAt) <= 1, 'the buttons stay where they were');
  const rec = ctx.screens.of(one), file = ctx.screens.file(rec.id), ms = rec.ms;
  await soniox.say('What is the time?');
  await click('[data-act=send]');
  await waitFor(() => said().length === 2, 8000, 'the talk goes on beside it');
  assert.equal(said()[1].text, 'What is the time?');
  await sleep(600);
  fs.copyFileSync(file, path.join(out, 'sent.webm'));
  await click('[data-act=screenSend]');
  await waitFor(() => said().length === 3, 20_000, 'the recording there');
  const f = said()[2], [v] = f.files;
  fs.writeFileSync(path.join(out, 'sent.json'), JSON.stringify(f, null, 1));
  assert.equal(f.text, 'So this is the order list. Here, this order, over.' + Object.entries(lines).filter(([s]) => s > 4 && s < seconds).map(([, t]) => ' ' + t).join(''));
  assert.match(v.name, /^Screen recording \d\d-\d\d-\d\d\.webm$/);
  assert.equal(v.type, 'video/webm');
  assert.equal(v.recording.ms, ms);
  assert.deepEqual(v.recording.words.map((x) => x.text), Object.entries(lines).filter(([s]) => s < seconds).map(([, t]) => t));
  for (const [n, x] of v.recording.words.entries()) assert.ok(Math.abs(x.at - saidAt[n]) < 1200, `${x.text} at ${x.at}, said at ${saidAt[n]}`);
  assert.equal(service.files.get(v.file).data.length, fs.statSync(path.join(out, 'sent.webm')).size);
  const probe = JSON.parse(execFileSync('ffprobe', ['-v', 'error', '-count_packets', '-show_entries', 'stream=codec_type,codec_name,width,height,nb_read_packets', '-show_entries', 'packet=pts_time', '-of', 'json', path.join(out, 'sent.webm')], { maxBuffer: 1e8 }));
  assert.deepEqual(probe.streams.map((s) => s.codec_type), ['video'], 'no sound in it');
  const last = Number(probe.packets.at(-1).pts_time) * 1000;
  assert.ok(Math.abs(last - ms) < 1500, `the video is as long as it says: ${last} and ${ms}`);
  console.log('SCREEN', JSON.stringify({ ...probe.streams[0], ms, bytes: fs.statSync(path.join(out, 'sent.webm')).size, folder: out }));
  await waitFor(() => !ctx.screens.of(one), 5000, 'the video is deleted once it was answered');
  assert.equal(fs.existsSync(file), false);
  await shot('4-sent');

  // ---------------------------------------------- deleted: the words stay, and go nowhere
  await sleep(500);
  await record();
  await sleep(1300);
  await soniox.say('Forget this one.');
  await click(RECORD);
  await ended();
  await waitFor(() => small.board.state().strip, 3000, 'the line');
  await sleep(600);
  await click('[data-act=screenDelete]');
  await waitFor(() => !ctx.screens.of(one), 3000, 'deleted');
  assert.deepEqual(fs.readdirSync(ctx.files.screens), []);
  await soniox.say('Something else.');
  await sleep(600);
  await click('[data-act=send]');
  await waitFor(() => said().length === 4, 8000, 'the next message');
  assert.equal(said()[3].text, 'Something else.');
  assert.ok(hub.of(one).chat.items.some((i) => i.text === 'Forget this one.' && !i.request), 'still in the chat');

  // ---------------------------------------------- Stop while the screen is recorded, then a failure and once more; the bar
  small.board.act('bar');
  await sleep(700);
  await record();
  await sleep(1300);
  await soniox.say('The last one.');
  await shot('5-bar-going');
  await click('[data-act=stop]');
  await over();
  await waitFor(() => small.board.state().strip, 3000, 'the line after Stop');
  await shot('6-bar-waits');
  assert.equal(said().length, 4, 'Stop sends nothing of it');
  service.fileStatus = 413;
  await sleep(500);
  await click('[data-act=screenSend]');
  await waitFor(() => (small.board.state().strip || {}).note === 'not sent', 8000, 'it says that it failed');
  await shot('7-failed');
  assert.equal(said().length, 4, 'and the words wait with it');
  service.fileStatus = 201;
  await sleep(500);
  await click('[data-act=screenSend]');
  await waitFor(() => said().length === 5, 10_000, 'sent once more');
  assert.equal(said()[4].text, 'The last one.');
  assert.equal(said()[4].files.length, 1);
  await waitFor(() => !ctx.screens.of(one), 5000, 'and gone');

  // ---------------------------------------------- for nobody, without a word
  small.board.act('close');
  await sleep(300);
  const two = await begin({});
  await record();
  await sleep(1500);
  await click(RECORD);
  await ended();
  await shot('8-nobody');
  await sleep(600);
  assert.equal(small.board.state().strip.send, 'Send to Alfred');
  await click('[data-act=screenSend]');
  await waitFor(() => said().length === 6, 10_000, 'without a word');
  assert.equal(said()[5].text, '');
  assert.deepEqual(said()[5].files[0].recording.words, []);
  small.board.act('stop');
  await over();
  assert.ok(hub.of(two));

  // ---------------------------------------------- the narrowest window holds all of it
  small.board.act('close');
  ctx.prefs.set('chatWidth', 420);
  await begin({ assistant: 0, aloud: true });
  await record();
  hub.every(180);
  hub.translate(true);
  await sleep(500);
  await shot('9-narrow');
  const row = await js("(()=>{const r=document.querySelector('.cv-row');return [r.scrollWidth,r.clientWidth]})()");
  assert.ok(row[0] <= row[1], 'nothing is cut off: ' + row);

  // ---------------------------------------------- its window dies: what there is stays
  await sleep(1500);
  screenRecorder.win.webContents.forcefullyCrashRenderer();
  await waitFor(() => (small.board.state().strip || {}).note, 8000, 'it ended by itself');
  assert.match(small.board.state().strip.note, /part of the app that records it stopped/);
  assert.ok(hub.now && !hub.now.stopped, 'the recording of the sound goes on');
  await shot('10-crashed');
  small.board.act('stop');
  await over();
  page.destroy();
  soniox.close();
  router.close();
};
