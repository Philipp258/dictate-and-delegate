'use strict';
// The app as it is used, with made-up services: a dictation that is cleaned up, a connected assistant
// that answers and sends a text, a conversation with translation, a connection that breaks, a text
// changed by hand, going on after Stop, deleting. Run: scripts/e2e.sh flows

const assert = require('assert/strict');
const fs = require('fs');
const path = require('path');
const { fakeSoniox, fakeOpenRouter } = require('../support/fake-speech');
const { fakeLink } = require('../support/fake-link');
const { sleep, waitFor } = require('../../src/core/util');

module.exports = async function flows(dd) {
  const { ctx, hub, recorder, small } = dd, out = process.env.DD_UI_OUT;
  const soniox = await fakeSoniox(), router = await fakeOpenRouter({
    chat: () => 'Here it is.\n<insert title="Email to Anna">Dear Anna,\n\nsee you at ten.</insert>',
    transcript: () => 'and this was said in the tunnel.',
  }), service = await fakeLink({ name: 'Alfred' });
  Object.assign(process.env, { DD_SONIOX_URL: soniox.url, DD_OPENROUTER_URL: router.url });
  ctx.prefs.set('onboarded', true);
  ctx.vault.set('openrouterKey', 'sk-or-v1-test');
  ctx.vault.set('sonioxKey', 'test');
  const problems = [];
  const tell = dd.problems.tell.bind(dd.problems);
  dd.problems.tell = (p) => (problems.push(p), tell(p));
  const step = (name) => ctx.log('flows: ' + name);
  const board = small.board, act = (...a) => board.act(...a);
  const texts = (id) => hub.of(id).chat.items.map((i) => `${i.who}: ${i.text}`);
  const shot = async (name) => {
    if (!out) return;
    fs.mkdirSync(out, { recursive: true });
    await sleep(250);
    fs.writeFileSync(path.join(out, name + '.png'), (await small.win.webContents.capturePage()).toPNG());
  };
  const begin = async (how) => {
    const n = soniox.connections;
    await (how ? recorder.start(how) : recorder.press());
    assert.ok(hub.now, 'a recording');
    await waitFor(() => soniox.connections > n && soniox.bytes > 3200, 8000, 'sound at the live service');
    return hub.now.id;
  };
  const over = () => waitFor(() => !hub.now && !hub.busy.length, 12_000, 'the end');

  // ------------------------------------------------ a dictation, cleaned up afterwards
  step('dictation');
  const one = await begin();
  await waitFor(() => small.win.isVisible(), 3000, 'the small window');
  assert.equal(small.win.isFocused(), false, 'it never has the keyboard');
  await soniox.say('Dear Anna, see you at ten.');
  await waitFor(() => texts(one).length === 1, 3000, 'the words');
  act('stop');
  await over();
  assert.deepEqual(texts(one), ['ME: Dear Anna, see you at ten.']);
  assert.ok(ctx.archive.get(one), 'its sound is kept');
  assert.equal(fs.readdirSync(ctx.files.recordings).length, 0, 'nothing waits');
  assert.ok(small.win.isVisible(), 'it waits for you');
  act('give', -1);
  await waitFor(() => texts(one).length === 3, 8000, 'the built-in assistant');
  await shot('flow-cleaned');
  let s = board.state({ visible: true });
  assert.equal(hub.of(one).chat.texts().at(-1).title, 'Email to Anna');
  assert.match(JSON.stringify(s), /Email to Anna/);

  // ------------------------------------------------ a text changed by hand: a version of its own
  step('change by hand');
  const made = hub.of(one).chat.texts().at(-1);
  act('change', null, 'Dear Anna,\n\nsee you at eleven.');
  assert.equal(hub.of(one).chat.texts().length, 2, 'what the assistant made is still there');

  // ------------------------------------------------ a connected assistant
  step('connect');
  const { connect } = require('../../src/core/link');
  assert.equal(await connect(ctx, 0, service.link), 'Alfred');
  service.answer = (f, x) => {
    x.say('It takes six minutes.', { to: f.id, call: f.call });
    x.insert('Boil the eggs for six minutes.', { to: f.id, title: 'Recipe' });
    x.done(f.id);
  };
  step('ask it while recording');
  const two = await begin();
  act('choose', 0);
  await soniox.say('How long do I boil eggs?');
  const note = path.join(ctx.files.data, 'eggs.txt');
  fs.writeFileSync(note, 'Six eggs, size M.');
  act('dropped', [note, path.join(ctx.files.data, 'gone.txt')]);
  await waitFor(() => ctx.attachments.pending().length === 1, 3000, 'the file dropped');
  // A screenshot, and a second one that is still being taken when the message goes.
  // Behind the small window the screen is orange: nothing else may be in the picture.
  const { BrowserWindow, screen } = require('electron');
  const behind = new BrowserWindow({ ...screen.getPrimaryDisplay().bounds, frame: false, show: false, focusable: false, backgroundColor: '#ff8800' });
  await behind.loadURL('data:text/html,<body style="background:%23ff8800">');
  behind.showInactive();
  small.win.moveTop();
  await sleep(500);
  const covered = small.win.getBounds();
  act('screenshot');
  await waitFor(() => ctx.attachments.pending().length === 2, 8000, 'the screenshot');
  await waitFor(() => small.win.isVisible(), 3000, 'the window is back');
  assert.match(board.state({ visible: true }).line.text, /^Screenshot added/);
  await shot('flow-screenshot');
  await sleep(1100); // Its name is the time.
  act('screenshot');
  act('send');
  await waitFor(() => service.of('said').length === 1, 8000, 'the message there');
  const pictures = service.of('said')[0].files.filter((f) => f.type === 'image/jpeg');
  assert.equal(pictures.length, 2, 'also the one that was still being taken');
  assert.match(pictures[0].name, /^Screenshot_\d\d-\d\d-\d\d\.jpg$/);
  const picture = require('electron').nativeImage.createFromBuffer(service.files.get(pictures[0].file).data);
  assert.deepEqual(picture.getSize(), { width: 1440, height: 900 });
  const pixels = picture.toBitmap(), at = (x, y) => [...pixels.subarray((y * 1440 + x) * 4, (y * 1440 + x) * 4 + 3)];
  const orange = ([b, g, r]) => r > 235 && Math.abs(g - 136) < 20 && b < 25;
  for (const [x, y] of [[20, 20], [720, 450], [1420, 880], [covered.x + (covered.width >> 1), covered.y + (covered.height >> 1)], [covered.x + 20, covered.y + 20]])
    assert.ok(orange(at(x, y)), `the screen without the small window at ${x},${y}: ${at(x, y)}`);
  behind.destroy();
  if (out) fs.writeFileSync(path.join(out, 'flow-screenshot-sent.jpg'), service.files.get(pictures[0].file).data);
  assert.equal(ctx.attachments.pending().length, 0);
  assert.match(service.of('said')[0].text, /^How long do I boil eggs\?/);
  assert.match(JSON.stringify(service.of('said')[0]), /eggs/);
  await waitFor(() => texts(two).length === 3, 8000, 'its answer');
  await shot('flow-assistant');
  await soniox.say('Thank you.');
  act('stop');
  await waitFor(() => service.of('said').length === 2, 8000, 'the rest, sent by Stop');
  assert.equal(service.of('said')[1].text, 'Thank you.');
  await over();
  assert.equal(hub.of(two).chat.texts().length, 2);

  // ------------------------------------------------ going on in it, now for nobody
  step('go on');
  const seen = soniox.connections;
  act('more');
  await waitFor(() => hub.now && hub.now.id === two, 8000, 'it goes on in the same chat');
  await waitFor(() => soniox.connections > seen, 8000, 'the live service');
  await sleep(300);
  await soniox.say('One more thing.');
  act('stop');
  await over();
  assert.ok(texts(two).some((x) => x.endsWith('One more thing.')), texts(two).join(' | '));

  // ------------------------------------------------ the service is away: it's kept and said, and goes later
  step('assistant away');
  const file = await service.port;
  await service.stop();
  const three = await begin({ assistant: 0 });
  await soniox.say('Buy milk.');
  act('stop');
  await waitFor(() => !hub.now, 12_000, 'the end');
  await sleep(300);
  assert.ok(['SENDING', 'FAILED'].includes(hub.of(three).chat.items[0].sent), 'it says that it is not there yet');
  const back = await fakeLink({ port: file, name: 'Alfred' });
  back.box = service.box;
  require('../../src/core/link').networkChanged(ctx);
  require('../../src/core/outbox').kick(ctx);
  await waitFor(() => back.of('said').some((f) => f.text === 'Buy milk.'), 25_000, 'the kept message there');

  // ------------------------------------------------ a conversation, translated
  step('conversation');
  const four = await begin();
  act('translate', true);
  await sleep(400);
  await soniox.say('Good morning, shall we start?', { voice: '1', lang: 'en', tr: 'Guten Morgen, fangen wir an?', trLang: 'de' });
  await soniox.say('Guten Morgen, ja gerne, die Lieferung kommt am Donnerstag.', { voice: '2', lang: 'de', tr: 'Good morning, yes, the delivery comes on Thursday.', trLang: 'en' });
  await shot('flow-conversation');
  act('stop');
  await over();
  const talk = hub.of(four).chat;
  assert.equal(talk.kind(), 'CONVERSATION', JSON.stringify(talk.json()));
  assert.match(talk.items.at(-1).tr, /delivery comes on Thursday/);

  // ------------------------------------------------ the connection breaks: nothing is lost
  step('connection lost');
  const five = await begin();
  await soniox.say('We went into');
  soniox.refuse = 503;
  soniox.ws.terminate();
  await sleep(2500);
  await shot('flow-lost');
  act('stop');
  await over();
  assert.match(texts(five).join(' '), /We went into.*said in the tunnel|We went into/s);
  assert.ok(texts(five).some((t) => /tunnel/.test(t)), 'the rest is written down from the sound: ' + texts(five).join(' | '));
  soniox.refuse = 0;

  // ------------------------------------------------ the last words: no answer to Stop, and a break right after it
  for (const how of ['silent', 'broken']) {
    step('stop, ' + how);
    const id = await begin();
    await soniox.say('This is finished.');
    await soniox.say('and this is the important', { stay: true });
    await sleep(900);
    const ws = soniox.ws;
    ws.removeAllListeners('message');
    ws.on('message', (d) => !d.length && how === 'broken' && ws.terminate());
    act('stop');
    await over();
    await waitFor(() => /This is finished.*in the tunnel/.test(texts(id).join(' ')), 8000, 'the last words, from the sound').catch((e) => {
      throw new Error(e.message + ': ' + texts(id).join(' | '));
    });
    hub.delete ? hub.delete(id) : ctx.history.delete(id);
  }

  // ------------------------------------------------ the disk is full as it ends
  step('not saved');
  {
    const id = await begin(), save = ctx.history.save;
    await soniox.say('Kept on a full disk.');
    await sleep(2500);
    ctx.history.save = () => { throw new Error('ENOSPC'); };
    act('stop');
    await over();
    assert.ok(problems.some((p) => /Not saved/.test(p.title)), 'it says so');
    hub.fillAll();
    await sleep(300);
    assert.equal(fs.readdirSync(ctx.files.recordings).filter((f) => f.startsWith(id)).length, 1, 'its sound stays');
    ctx.history.save = save;
    hub.saveAgain(id);
    assert.equal(ctx.history.get(id).json.status, 'complete');
    assert.match(texts(id).join(' '), /Kept on a full disk/);
    await waitFor(() => ctx.archive.get(id), 5000, 'its sound in the archive');
    await waitFor(() => !hub.busy.length, 8000, 'the rest written down');
    hub.delete ? hub.delete(id) : ctx.history.delete(id);
    problems.length = 0;
  }

  // ------------------------------------------------ closing the small window: it's kept, for nobody
  step('closed');
  const six = await begin({ assistant: 0 });
  await soniox.say('Never mind.');
  const before = back.of('said').length;
  act('close');
  await over();
  await sleep(300);
  assert.equal(small.win.isVisible(), false);
  assert.equal(back.of('said').length, before, 'it went to nobody');
  assert.deepEqual(texts(six), ['ME: Never mind.']);

  // ------------------------------------------------ costs, search, deleting
  step('history');
  dd.main.open('home');
  await waitFor(() => dd.main.visible(), 5000, 'the window');
  const api = (name, ...args) => dd.main.win.webContents.executeJavaScript(`dd.invoke('api', ${JSON.stringify(name)}, ...${JSON.stringify(args)})`).then((r) => (assert.ok(r.ok, `${name}: ${r.error}`), r.value));
  await sleep(500);
  const all = await api('history', '', 50);
  assert.equal(all.total, 6);
  assert.ok(all.items.every((i) => i.cost), JSON.stringify(all.items.map((i) => [i.text, i.cost])));
  assert.deepEqual((await api('history', 'thursday', 50)).items.map((i) => i.id), [four]);
  const spent = (await api('usage', 0)).paid;
  await api('deleteChat', one);
  assert.equal(ctx.history.get(one), null);
  assert.equal(ctx.archive.get(one), null, 'its sound goes with it');
  assert.equal((await api('usage', 0)).paid, spent, 'what it cost stays in the month');
  const wrong = problems.filter((p) => !/not sent|away|reach/i.test(p.title + p.text));
  assert.deepEqual(wrong, [], 'nothing else went wrong');
  soniox.close();
  router.close();
};
