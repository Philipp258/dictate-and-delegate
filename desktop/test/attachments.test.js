'use strict';
// Mac: Attachments with file paths instead of Uris, images as they are or through toJpeg.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Attachments, MAX_ITEMS, MAX_FILE, sniff } = require('../src/core/attachments');

/** A folder of its own, gone after the test. */
function tmp(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-attach-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return path.join(dir, 'attachments');
}

const PNG = Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), Buffer.alloc(20)]);
const PDF = Buffer.from('%PDF-1.4\n...');

function setup(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-attach-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const put = (name, data) => {
    const f = path.join(dir, 'picked', name);
    fs.mkdirSync(path.dirname(f), { recursive: true });
    fs.writeFileSync(f, data);
    return f;
  };
  return { dir, put };
}

test('filesAreSniffedAndBecomePartsForRefine', async (t) => {
  const { dir, put } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments') });
  a.addText('  The offer:\nflat on Hauptstraße, 3 rooms, available from December, 1,200 € a month  ');
  await a.addFile(put('photo.dat', PNG)); // the bytes say PNG
  await a.addFile(put('offer.pdf', PDF));
  await a.addFile(put('notes.md', '# Notes\nbring "papers"'));
  const pending = a.pending();
  assert.deepEqual(pending.map((i) => i.kind), ['text', 'image', 'pdf', 'file']);
  assert.equal(pending[0].name, 'The offer: flat on Hauptstraße, 3 rooms,…');
  assert.equal(pending[1].mime, 'image/png'); // No toJpeg: kept as PNG.

  assert.equal(a.claimPending('rec-1'), 4);
  assert.deepEqual(a.pending(), []);
  const parts = a.parts('rec-1');
  assert.equal(parts[0].type, 'text');
  assert.ok(parts[0].text.startsWith('<attachment name="The offer: flat on Hauptstraße, 3 rooms,…">\nThe offer:\nflat'));
  assert.equal(parts[1].image_url.url, 'data:image/png;base64,' + PNG.toString('base64'));
  assert.equal(parts[2].file.filename, 'offer.pdf');
  assert.equal(parts[2].file.file_data, 'data:application/pdf;base64,' + PDF.toString('base64'));
  assert.equal(parts[3].text, '<attachment name="notes.md">\n# Notes\nbring "papers"\n</attachment>');

  const summary = a.summary('rec-1');
  assert.ok(summary.startsWith('The user attached:\n- pasted text ('));
  assert.ok(summary.endsWith('\n- an image (photo.dat)\n- a PDF (offer.pdf)\n- a file (notes.md)'));
  assert.deepEqual(a.texts('rec-1').map((x) => x[0]), ['pasted text', 'notes.md']);
  const bins = a.binaries('rec-1');
  assert.deepEqual(bins.map((b) => [b.kind, b.mimeType, b.fileName()]), [
    ['image', 'image/png', 'photo.png'],
    ['pdf', 'application/pdf', 'offer.pdf'],
    ['file', 'text/plain', 'notes.md'], // The link takes any file.
  ]);
  assert.ok(bins[0].data.equals(PNG));
  a.deleteNote('rec-1');
  assert.deepEqual(a.of('rec-1'), []);
});

test('imagesBecomeJpegWithAConverterAndLimitsHold', async (t) => {
  const { dir, put } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments'), toJpeg: async () => Buffer.from([0xff, 0xd8, 0xff, 1]) });
  await a.addFile(put('Screen Shot.png', PNG));
  const [image] = a.pending();
  assert.equal(image.kind, 'image');
  assert.ok(image.file.endsWith('.jpg'));
  assert.ok(!('mime' in image));
  a.claimPending('rec-2');
  assert.equal(a.binaries('rec-2')[0].fileName(), 'Screen_Shot.jpg');
  assert.ok(a.parts('rec-2')[0].image_url.url.startsWith('data:image/jpeg;base64,'));

  await assert.rejects(a.addFile(put('big.pdf', Buffer.alloc(MAX_FILE + 1))), /too large/);
  await assert.rejects(a.addFile(path.join(dir, 'missing.txt')), /Could not read this file/);
  assert.throws(() => a.addText('   '), /Nothing to paste/);
  for (let i = 0; i < MAX_ITEMS; i++) a.addText('t' + i);
  assert.throws(() => a.addText('one more'), /At most 12 attachments/);
  a.remove(a.pending()[0]);
  assert.equal(a.pending().length, MAX_ITEMS - 1);
  a.clearPending();
  assert.deepEqual(a.pending(), []);
  assert.throws(() => a.of('../x'), /Invalid note ID/);
});

test('attachmentsExpireAfterAWeekButPendingStays', (t) => {
  const { dir } = setup(t);
  let now = Date.now();
  const a = new Attachments({ dir: path.join(dir, 'attachments'), clock: () => now });
  a.addText('kept');
  a.claimPending('old');
  a.addText('waiting');
  now += 8 * 86_400_000;
  a.prune();
  assert.deepEqual(a.of('old'), []);
  assert.equal(a.pending().length, 1);
});

test('kindsAreSniffedFromBytesThenExtension', () => {
  assert.equal(sniff('x.txt', Buffer.from([0xff, 0xd8, 0xff, 0])).mime, 'image/jpeg');
  assert.equal(sniff('x', Buffer.from('....ftypheic....')).mime, 'image/heic');
  assert.equal(sniff('x.JPG', Buffer.from('?')).kind, 'image');
  assert.equal(sniff('x.pdf', Buffer.from('?')).kind, 'pdf');
  assert.equal(sniff('x.csv', Buffer.from('a,b')).kind, 'file');
});

test('whatIsAttachedLaterComesBesideWhatWasThere', async (t) => {
  const { dir, put } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments') });
  for (const n of ['a.pdf', 'b.pdf']) {
    await a.addFile(put(n, Buffer.concat([PDF, Buffer.from(n)])));
    a.claimPending('note');
  }
  assert.deepEqual(a.of('note').map((i) => i.name), ['a.pdf', 'b.pdf']);
  assert.deepEqual(a.pending(), []);
  a.claimPending('note');
  assert.equal(a.of('note').length, 2, 'Nothing waits: nothing changes');
});

test('aScreenshotBelongsToWhatWasSaidWhenItWasAskedFor', async (t) => {
  const { dir } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments'), toJpeg: async () => Buffer.from([0xff, 0xd8, 0xff, 1]) });
  const one = a.taking();
  a.claimPending('q-1'); // Sent before the picture was there.
  let gone = false;
  const sent = a.settled('q-1', 5000).then(() => (gone = true));
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(gone, false, 'the message waits');
  assert.equal(await a.taken(one, 'Screenshot 1', PNG), 'along');
  a.end(one);
  await sent;
  assert.deepEqual(a.of('q-1').map((i) => i.name), ['Screenshot 1']);
  assert.deepEqual(a.pending(), []);

  // One that takes too long holds nothing up, and goes along with the next message.
  const two = a.taking();
  a.claimPending('q-2');
  await a.settled('q-2', 10);
  assert.equal(await a.taken(two, 'Screenshot 2', PNG), 'late');
  a.end(two);
  assert.deepEqual(a.of('q-2'), []);
  assert.deepEqual(a.pending().map((i) => i.name), ['Screenshot 2']);
  // One that wasn't taken: nobody waits.
  const three = a.taking();
  a.claimPending('q-3');
  a.end(three);
  await a.settled('q-3', 60_000);
  assert.deepEqual(a.of('q-3').map((i) => i.name), ['Screenshot 2']);
});

test('aPictureThatDidntGetThroughIsMarkedAndGoesAlongWithTheNext', async (t) => {
  const { dir } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments') });
  await a.addImage('Screenshot 1', PNG);
  await a.addImage('Screenshot 2', PNG);
  a.claimPending('q-1');
  assert.equal(a.lost('c', 'q-1', ['Screenshot 2'], true), true);
  assert.deepEqual(a.of('q-1').map((i) => !!i.lost), [false, true]);
  assert.deepEqual(a.pending().map((i) => [i.name, !!i.lost]), [['Screenshot 2', false]]);
  assert.equal(a.lost('c', 'q-1', ['Screenshot 1'], false), false);
  assert.equal(a.pending().length, 1);
  // The whole message is sent again: nothing waits beside it, and nothing is lost.
  a.share('q-1', 'q-2');
  assert.deepEqual(a.pending(), []);
  assert.deepEqual(a.of('q-2').map((i) => !!i.lost), [false, false]);
});

test('aScreenshotGoesToNobodyInAnotherRecording', async (t) => {
  const { dir } = setup(t);
  const a = new Attachments({ dir: path.join(dir, 'attachments') });
  for (let n = 0; n < 2; n++) {
    const x = a.taking('one');
    await a.taken(x, 'Screenshot', PNG);
    a.end(x);
  }
  a.addText('for whatever comes next');
  assert.deepEqual(a.pending().map((i) => i.name), ['Screenshot', 'Screenshot 2', 'for whatever comes next']);
  assert.ok(a.waits('one'));
  a.keepApart('one'); // Say more: they go along.
  assert.equal(a.pending().length, 3);
  a.keepApart('two');
  assert.deepEqual(a.pending().map((i) => i.name), ['for whatever comes next']);
  assert.deepEqual(a.of('one').map((i) => i.name), ['Screenshot', 'Screenshot 2']);
  assert.equal(a.binaries('one').length, 2);

  // Stop, then an assistant while it is still being taken.
  const late = a.taking('two');
  a.claimPending('two');
  a.share('two', 'two-1');
  await a.taken(late, 'Late', PNG);
  a.end(late);
  assert.ok(a.of('two-1').some((i) => i.name === 'Late'));
});

test('aPictureThatComesLateStaysOutOfTheNextRecording', async (t) => {
  const a = new Attachments({ dir: tmp(t) }), names = (x) => x.map((i) => i.name);
  a.keepApart('one');
  const shot = a.taking('one');
  // Sent in one, and it is over; another one goes on when its picture turns out lost, and one more is only there now.
  a.add('image', 'Lost', PNG, '.jpg', 'image/jpeg', 'one-1', {});
  a.keepApart('two');
  assert.equal(a.lost('one', 'one-1', ['Lost'], true), false, 'it does not wait for what is said here');
  assert.equal(a.of('one-1')[0].lost, true);
  assert.equal(await a.taken(shot, 'Late', PNG), 'apart');
  a.end(shot);
  assert.deepEqual(a.pending(), []);
  assert.deepEqual(names(a.of('one')), ['Lost', 'Late']);

  // Stopped without words, then an older chat is given to an assistant: what waits isn't for that.
  const two = a.taking('two');
  await a.taken(two, 'Mine', PNG);
  a.end(two);
  a.addText('for whatever comes next');
  const going = a.taking('two');
  assert.equal(a.claimPending('old-3'), 1);
  assert.equal(going.note, 'pending');
  a.end(going);
  assert.deepEqual(names(a.of('old-3')), ['for whatever comes next']);
  assert.deepEqual(names(a.pending()), ['Mine']);
  assert.equal(a.claimPending('two-1'), 1);
  assert.equal(a.binaries('two-1').length, 1);

  // Written down after Stop, and there were no words.
  assert.deepEqual(a.back('two', 'two-1'), { picture: true, waits: true });
  assert.deepEqual(names(a.pending()), ['Mine']);
  a.claimPending('two-1');
  a.keepApart('three');
  assert.deepEqual(a.back('two', 'two-1'), { picture: true, waits: false });
  assert.deepEqual([a.pending(), names(a.of('two'))], [[], ['Mine']]);
  assert.deepEqual(a.back('three', 'three-1'), { picture: false, waits: true });
});

test('aLeftoverWithoutItsFileStopsNothing', async (t) => {
  const a = new Attachments({ dir: tmp(t) });
  const one = a.taking('one');
  await a.taken(one, 'Gone', PNG);
  a.end(one);
  fs.rmSync(path.join(a.folder('pending'), a.pending()[0].file));
  a.keepApart('two');
  assert.deepEqual(a.pending(), []);
});
