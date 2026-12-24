'use strict';
// A meeting in the real app (headless): the live transcript's window, Alfred following it, Send now,
// the page beside the words and filling the window, New, the past transcript, and quitting in the
// middle. Speech is a fake AssemblyAI; the Mac's sound isn't recorded (there is none here).
// Run: scripts/e2e.sh meeting   (DD_UI_OUT=<folder> keeps pictures)

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const http = require('http');
const dgram = require('dgram');
const { nativeTheme, dialog, shell } = require('electron');
const { WebSocketServer } = require('ws');
const { fakeLink } = require('../support/fake-link');
const { StreamingSpeech, ASSEMBLYAI_KEY } = require('../../src/core/streaming-speech');
const { waitFor, sleep } = require('../../src/core/util');

const PAGE = `<!doctype html><meta name="color-scheme" content="light dark"><style>body{font:14px sans-serif;padding:16px}</style>
<h1>Release</h1><p>Friday, if the tests pass.</p><p id="seen"></p><script>
let s = typeof window.dd; try { s += ' ' + parent.document.title; } catch { s += ' closed'; }
document.getElementById('seen').textContent = s;</script>`;
/** A page that tries every way out it has, then says so. */
const LEAKS = (web, udp) => `<!doctype html><style>@import '${web}/style'; body{background:url(${web}/background)}</style>
<link rel="stylesheet" href="${web}/link"><script src="${web}/script"></script><img src="${web}/img"><iframe src="${web}/frame"></iframe>
<a id="a" href="${web}/clicked?words=secret" target="_blank" style="position:fixed;left:0;top:0;width:200px;height:200px;background:#8888">A link</a><p id="tried" style="margin-top:220px"></p><script>
(async () => {
  const t = (f) => { try { const r = f(); r && r.catch && r.catch(() => {}); } catch {} };
  t(() => fetch('${web}/fetch')); t(() => fetch('${web}/nocors', { mode: 'no-cors' })); t(() => navigator.sendBeacon('${web}/beacon', 'x'));
  t(() => new WebSocket('${web.replace('http', 'ws')}/ws')); t(() => new EventSource('${web}/events')); t(() => window.open('${web}/open'));
  const rtc = (w) => { const p = new w.RTCPeerConnection({ iceServers: [{ urls: 'stun:127.0.0.1:${udp}' }, { urls: ['turn:127.0.0.1:${udp}', 'turn:127.0.0.1:${web.split(':')[2]}?transport=tcp'], username: 'secret', credential: 'x' }] }); p.createDataChannel('x'); w.p = p; return p.createOffer().then((o) => p.setLocalDescription(o)); };
  t(() => rtc(window));
  t(() => { const f = document.createElement('iframe'); document.body.append(f); return rtc(f.contentWindow); });
  t(() => { const f = document.createElement('form'); f.action = '${web}/form'; document.body.append(f); f.submit(); });
  t(() => { top.location = '${web}/top'; });
  setTimeout(() => { document.getElementById('tried').textContent = 'Tried everything'; }, 1500);
})();</script>`;

module.exports = async function (dd) {
  const speech = new WebSocketServer({ port: 0, host: '127.0.0.1' });
  let ws = null;
  let order = 0;
  speech.on('connection', (c) => {
    ws = c;
    order = 0;
    // The last words come only once it is asked for them.
    c.on('message', (d, binary) => {
      if (binary || !/Terminate/.test(d)) return;
      if (c.last) c.send(JSON.stringify({ type: 'Turn', turn_order: order++, end_of_turn: true, turn_is_formatted: true, transcript: c.last, speaker_label: 'B' }));
      c.close(1000);
    });
  });
  await new Promise((r) => speech.on('listening', r));
  StreamingSpeech.assemblyAiUrl = 'ws://127.0.0.1:' + speech.address().port + '/v3/ws';
  const service = await fakeLink({ accepts: ['files', 'report', 'data'] });
  const say = (text, speaker, end = true) => ws.send(JSON.stringify({ type: 'Turn', turn_order: end ? order++ : order, end_of_turn: end, turn_is_formatted: end, transcript: text, speaker_label: speaker }));
  try {
    const { ctx } = dd;
    ctx.prefs.set('onboarded', true);
    ctx.vault.set(ASSEMBLYAI_KEY, 'fake');
    dd.audio.mixStart = async () => ({ label: 'fake', rate: 16000 });
    dd.audio.mixStop = () => {};
    await ctx.connect(service.link);
    const win = dd.transcripts().open();
    const js = (code) => win.webContents.executeJavaScript(code);
    const text = () => js('document.body.innerText').catch(() => '');
    const shows = (re, what = String(re)) =>
      waitFor(async () => re.test(await text()), 8000, what).catch(async (e) => {
        throw new Error(e.message + ': ' + (await text()).slice(0, 900));
      });
    const visible = (id) => js(`!!document.getElementById('${id}').offsetParent`);
    const click = async (id) => {
      await waitFor(() => visible(id), 5000, 'the button ' + id);
      await js(`document.getElementById('${id}').click()`);
    };
    const shot = async (name) => {
      if (!process.env.DD_UI_OUT) return;
      for (const mode of ['light', 'dark']) {
        nativeTheme.themeSource = mode;
        await sleep(400);
        fs.writeFileSync(path.join(process.env.DD_UI_OUT, `meeting-${name}-${mode}.png`), (await win.webContents.capturePage()).toPNG());
      }
    };
    const parts = () => service.of('transcript');
    const states = () => service.of('meeting').map((f) => f.state);

    // 1. A service that takes no meetings: the transcript works alone and says so.
    await waitFor(() => !win.webContents.isLoading(), 8000, 'the window');
    await click('start');
    await waitFor(() => ws, 8000, 'the speech connection');
    say('Nobody follows this yet.', 'A');
    await shows(/Nobody follows this transcript: Alfred doesn't take meetings\./);
    await shows(/Nobody follows this yet\./);
    assert.equal(await visible('follow'), false);
    await shot('alone');

    // 2. One that does: followed from now on.
    service.accepts = ['files', 'report', 'data', 'meeting'];
    ctx.link.renew();
    ctx.link.warm();
    await shows(/Let Alfred follow/);
    await shot('offer');
    await click('follow');
    await shows(/Alfred is following/);
    await waitFor(() => states().length === 1, 5000, 'the start');
    say('Can we release on Friday?', 'A');
    say('Let me look up the', 'B', false);
    await shows(/Let me look up the/);
    await click('sendnow');
    await waitFor(() => parts().length === 1, 5000, 'the part');
    assert.equal(parts()[0].now, true);
    assert.match(parts()[0].text, /^Speaker A, \d\d:\d\d: Can we release on Friday\?\n\nSpeaker B, \d\d:\d\d \(still speaking\): Let me look up the$/);
    await shows(/Sent up to/);

    // 3. The page: beside the words, closed off from the app, and filling the window.
    const { meeting } = parts()[0];
    service.page(meeting, PAGE, 'https://pages.example/1');
    const frame = () => win.webContents.mainFrame.frames[0];
    // A frame asked while it loads its next page never answers.
    const seen = () => Promise.race([frame() && frame().executeJavaScript('document.body.innerText').catch(() => ''), sleep(1000)]);
    await waitFor(async () => /Friday, if the tests pass/.test((await seen()) || ''), 8000, 'the page');
    assert.match(await seen(), /undefined closed/, 'it reaches nothing of the app');
    assert.equal(await visible('openpage'), true);
    say('Let me look up the test run.', 'B');
    await shows(/test run/);
    await shot('page');
    await click('full');
    assert.equal(await visible('scroller'), false);
    await shot('full');
    win.webContents.sendInputEvent({ type: 'keyDown', keyCode: 'Escape' });
    await waitFor(() => visible('scroller'), 3000, 'the transcript again');

    // The page reaches nothing; a link clicked in it is shown in full, and opens only if you say so.
    const calls = [];
    const web = http.createServer((q, r) => calls.push(q.url) && r.end('x')).on('upgrade', (q, socket) => calls.push('ws ' + q.url) && socket.destroy()).on('connection', () => calls.push('tcp'));
    await new Promise((r) => web.listen(0, '127.0.0.1', r));
    const udp = dgram.createSocket('udp4').on('message', () => calls.push('udp'));
    await new Promise((r) => udp.bind(0, '127.0.0.1', r));
    const address = 'http://127.0.0.1:' + web.address().port;
    const asked = [];
    const opened = [];
    const { showMessageBox } = dialog;
    const { openExternal } = shell;
    let answer = 1;
    dialog.showMessageBox = async (_w, o) => asked.push([o.message, o.detail]) && { response: answer };
    shell.openExternal = async (url) => void opened.push(url);
    try {
      service.page(meeting, LEAKS(address, udp.address().port), null);
      await waitFor(async () => /Tried everything/.test((await seen()) || ''), 12000, 'the page that tries to get out');
      await sleep(1500);
      assert.deepEqual([calls, asked, opened], [[], [], []]);
      const box = JSON.parse(await js("JSON.stringify(document.getElementById('page').getBoundingClientRect())"));
      win.webContents.debugger.attach('1.3');
      const tap = async () => {
        // sendInputEvent doesn't reach the page, which has a process of its own.
        for (const type of ['mousePressed', 'mouseReleased']) await win.webContents.debugger.sendCommand('Input.dispatchMouseEvent', { type, x: Math.round(box.x + 60), y: Math.round(box.y + 60), button: 'left', clickCount: 1 });
      };
      await tap();
      await waitFor(() => asked.length === 1, 5000, 'the question');
      assert.deepEqual(asked[0], ['Open this link in the browser?', address + '/clicked?words=secret']);
      assert.deepEqual(opened, []);
      answer = 0;
      await sleep(200);
      await tap();
      await waitFor(() => opened.length === 1, 5000, 'the browser');
      assert.deepEqual([opened, calls], [[address + '/clicked?words=secret'], []]);
      assert.match(await seen(), /Tried everything/, 'the page is still there');
      win.webContents.debugger.detach();
      // One that sends itself elsewhere gets nowhere, and the next page comes as always.
      service.page(meeting, `<p>Going</p><script>setTimeout(() => { location = '${address}/self?words=secret'; }, 300);</script>`, null);
      await sleep(2500);
      assert.deepEqual([calls, asked.length], [[], 2]);
      service.page(meeting, PAGE, 'https://pages.example/1');
      await waitFor(async () => /Friday, if the tests pass/.test((await seen()) || ''), 8000, 'the page again');
    } finally {
      Object.assign(dialog, { showMessageBox });
      Object.assign(shell, { openExternal });
      web.close();
      udp.close();
    }

    // 4. A part that didn't get there is said, and goes with the next.
    service.failed(parts()[0].id, 'the agent is away');
    await shows(/Something went wrong with the last part for Alfred: the agent is away\. It goes again with the next one\./);
    await shot('failed');

    // 5. Pause and New: the last words, which come only now, go too, then the end.
    ws.last = 'Then Friday it is.';
    await click('pause');
    await click('new');
    await waitFor(() => states().includes('ended'), 8000, 'the end');
    assert.match(parts()[1].text, /Can we release on Friday\?[^]*Let me look up the test run\.[^]*Then Friday it is\.$/);
    service.page(meeting, PAGE.replace('Friday, if the tests pass', 'Done: Friday'), 'https://pages.example/1');

    // 6. The past transcript still has its page.
    await waitFor(() => js("document.querySelectorAll('#list .item').length === 1"), 5000, 'the list');
    await js("document.querySelector('#list .item').click()");
    await waitFor(async () => /Done: Friday/.test((await seen()) || ''), 8000, 'the finished page');
    await shows(/ended \d\d:\d\d/);
    await shot('past');

    // 7. Quitting in the middle of the next one: its rest and its end go before the app is gone.
    await sleep(1100); // Transcripts are named by the second.
    await js("window.scrollTo(0, 0)");
    ws = null;
    await click('start');
    await waitFor(() => ws, 8000, 'speech again');
    await click('follow');
    say('One more thing.', 'A');
    await shows(/One more thing/);
    await dd.transcripts().quit();
    assert.deepEqual(states(), ['started', 'ended', 'started', 'ended']);
    assert.match(parts()[2].text, /One more thing\.$/);
    assert.notEqual(parts()[2].meeting, meeting);
  } finally {
    speech.close();
    await service.stop();
  }
};
