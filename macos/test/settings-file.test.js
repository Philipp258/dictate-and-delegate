'use strict';
// The settings file both apps read and write: what's in it, what an import takes, adds and leaves.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const file = require('../src/core/settings-file');
const { MemoryPrefs, MemoryVault } = require('../src/core/store');
const { createMethods } = require('../src/main/api');

const T = (id, name, text) => ({ id, name, text });
const wrap = (prefs, more = {}) => JSON.stringify({ app: 'dictate-and-delegate', format: 1, from: 'android', version: '4.1.0', exported: '2026-12-23T15:00:00Z', prefs, ...more });
const read = (prefs, here = {}, more = {}) => file.read(wrap(prefs, more), new MemoryPrefs(here));

/** Every setting changed from its default. */
const CHANGED = {
  model: 'openai/whisper-1', fallbackModel: 'none', refineClaude: 'claude-opus-5-6', refineModel: 'some/model', refineModelName: 'Some model',
  processingPrompt: 'Shorter.', profileTopics: '["Emails"]', profileWords: '["Kubernetes","Ümläut 🌻"]', profileAbout: 'I live in Tromsø.',
  templates: JSON.stringify([T('t1', 'Application', 'Dear …\nBest')]),
  hfVoice: 'android', hfSendWords: 'over, send', hfEndWords: 'bye', hfEndOfTurnPauseMs: 2500, hfGate: 4.5, hfTakeMs: 700, hfSounds: false,
  hfVoiceWaitMs: 5000, hfOpenAudio: false, hfLive: false, hfLiveModel: 'el-scribe', retainAudio: false, telemetryOn: false, bubbleOpacity: 40,
  hotkey: 'Control+Alt+D', callHotkey: 'Control+Alt+C', insertMethod: 'direct', autoInsert: true, windowLog: true, macVoice: 'Anna',
};

test('theFileHasEverySettingInEffectAndNothingElse', () => {
  const out = file.build(new MemoryPrefs({ chiefId: 'thr_x', linkSettled: true, onboarded: true, micDevice: 'usb', sessionId: 's1', panelX: 3, anOldSetting: 'x', model: 'no/longer-offered' }), '1.1.0');
  assert.deepEqual([out.app, out.format, out.from, out.version], ['dictate-and-delegate', 1, 'mac', '1.1.0']);
  assert.deepEqual(Object.keys(out).sort(), ['app', 'exported', 'format', 'from', 'prefs', 'version']);
  assert.deepEqual(Object.keys(out.prefs).sort(), Object.keys(CHANGED).sort());
  assert.equal(out.prefs.model, 'microsoft/mai-transcribe-2.5');
  assert.equal(out.prefs.processingPrompt, '');
  assert.equal(out.prefs.hfSounds, true);
  assert.equal(out.prefs.hfEndOfTurnPauseMs, 5000);
});

test('anotherMacIsTheSameAfterwards', () => {
  const live = require('../src/core/streaming-speech').CHOICES.map((c) => c.id);
  const claude = require('../src/core/anthropic').MODELS.map((c) => c.id);
  const mine = { ...CHANGED, hfLiveModel: live[live.length - 1], refineClaude: claude[claude.length - 1] };
  const out = file.build(new MemoryPrefs(mine), 'x');
  assert.deepEqual(out.prefs, mine);
  for (const there of [{}, { hfLive: true, model: 'openai/gpt-transcribe', profileWords: '[]' }]) {
    const prefs = new MemoryPrefs(there);
    const r = file.read(JSON.stringify(out), prefs);
    for (const [k, v] of Object.entries(r.prefs)) prefs.set(k, v);
    assert.deepEqual([r.skipped, r.unknown, r.count, r.hadKeys], [[], [], 30, false]);
    assert.deepEqual(file.inEffect(prefs), mine);
  }
  // Defaults replace what the other one had changed.
  const changed = new MemoryPrefs({ hfSounds: false, hfGate: 9, fallbackModel: 'none' });
  const r = file.read(JSON.stringify(file.build(new MemoryPrefs(), 'x')), changed);
  assert.deepEqual([r.prefs.hfSounds, r.prefs.hfGate, r.prefs.fallbackModel], [true, 3, '']);
});

test('whatOnlyAndroidHasIsPassedOverWithoutAWord', () => {
  const r = read({ volumeStart: 'up', holdMs: 400, assistant2Key: 'x', hfBluetooth: 'both', bubbleMode: 'always', transcriptPhoneSound: true, onboarded: true, micDevice: 'x', hfLive: false, brandNew: 1 });
  assert.deepEqual([r.prefs, r.count, r.skipped, r.unknown], [{ hfLive: false }, 1, [], ['brandNew']]);
});

test('valuesOfAnotherKindOrOutOfRangeAreNamedAndTheRestIsTaken', () => {
  const bad = { model: { evil: 1 }, hfVoice: 'no-such-voice', bubbleOpacity: 500, hfLive: 'yes', profileWords: 7, hfGate: '3', hfTakeMs: null, templates: 'no', profileTopics: '{}', refineModel: ' ', hfSounds: 1 };
  const r = read({ ...bad, hfEndOfTurnPauseMs: 2500 });
  assert.deepEqual(r.prefs, { hfEndOfTurnPauseMs: 2500 });
  assert.equal(r.count, 1);
  assert.deepEqual(r.skipped.sort(), Object.keys(bad).sort());
  assert.deepEqual(read({ profileWords: '["a",7]' }).prefs, { profileWords: '["a"]' });
  assert.deepEqual(read({ profileWords: '["a",7]' }).skipped, ['profileWords']);
  assert.deepEqual(Object.keys(read(JSON.parse('{"__proto__":"x","constructor":"y","hfLive":true}')).prefs), ['hfLive']);
});

test('otherFilesAndNewerOnesAreRefused', () => {
  const here = new MemoryPrefs();
  for (const text of ['', 'not json', '[1]', 'null', JSON.stringify({ app: 'other', prefs: {} }), 'x'.repeat(2_000_001)]) assert.throws(() => file.read(text, here), /isn't a Dictate & Delegate settings file/);
  for (const more of [{ prefs: [] }, { prefs: undefined }, { format: 0 }, { format: '1' }, { format: 1.5 }]) assert.throws(() => file.read(wrap({}, more), here), /damaged/);
  assert.throws(() => file.read(wrap({}, { format: 2 }), here), /^Error: This file is from a newer version of the app\. Update this one first\.$/);
  assert.equal(file.read('\uFEFF' + wrap({ hfLive: false }), here).count, 1); // Saved again by an editor.
});

test('nothingYouWroteIsLost', () => {
  const here = {
    profileAbout: 'Mine', processingPrompt: 'My way', profileWords: '["Kubernetes","Ljubljana"]',
    templates: JSON.stringify([T('a', 'Application', 'mine'), T('b', 'Complaint', 'old'), T('c', 'Thanks', 'same')]),
  };
  const theirs = JSON.stringify([T('b', 'Complaint', 'new'), T('d', 'application', 'theirs'), T('e', 'Thanks', 'same'), T('f', 'New', 'n')]);
  const r = read({ profileAbout: '', processingPrompt: ' ', profileWords: '["KUBERNETES","Postgres"," "]', templates: theirs }, here);
  assert.ok(!('profileAbout' in r.prefs) && !('processingPrompt' in r.prefs));
  assert.equal(r.prefs.profileWords, '["Kubernetes","Ljubljana","Postgres"]');
  const merged = JSON.parse(r.prefs.templates);
  assert.deepEqual(merged, [T('a', 'Application', 'mine'), T('b', 'Complaint', 'new'), T('c', 'Thanks', 'same'), T('d', 'application (2)', 'theirs'), T('f', 'New', 'n')]);
  // The same file again changes nothing; an empty list takes nothing away.
  assert.deepEqual(JSON.parse(read({ templates: theirs }, { templates: JSON.stringify(merged) }).prefs.templates), merged);
  assert.deepEqual(JSON.parse(read({ templates: '[]' }, here).prefs.templates), JSON.parse(here.templates));
});

test('templateNamesStaySingleBackAndForth', () => {
  const m = file.mergeTemplates;
  assert.deepEqual(m([T('a', 'X', '1')], [T('b', 'X', '2'), T('a', 'X (2)', '1')]), [T('a', 'X (2)', '1'), T('b', 'X', '2')]);
  assert.deepEqual(m([T('a', 'X', '1'), T('b', 'Y', '2')], [T('a', 'Y', '1'), T('b', 'X', '2')]), [T('a', 'Y', '1'), T('b', 'X', '2')]); // Names swapped.
  assert.deepEqual(m([], [T('a', '', '1'), T('b', '', '2'), T('a', 'Z', '3')]), [T('a', '', '1'), T('b', '', '2')]);
  const long = JSON.stringify([T('1', 'Long', 'x'.repeat(500_000))]);
  assert.equal(JSON.parse(read({ templates: long }).prefs.templates)[0].text.length, 8000);
  const half = read({ templates: JSON.stringify([{ name: 'no id' }, T('1', 'Good', 'g')]) });
  assert.deepEqual([JSON.parse(half.prefs.templates).length, half.skipped], [1, ['templates']]);
});

test('oneShortcutForBothIsNotTaken', () => {
  const clash = read({ hotkey: 'Ctrl+Alt+D', callHotkey: 'Alt+Control+D' });
  assert.deepEqual([clash.prefs, clash.skipped, clash.count], [{}, ['hotkey', 'callHotkey'], 0]);
  assert.deepEqual(read({ hotkey: 'Control+Alt+Shift+Space' }).skipped, ['hotkey']); // The call's, here.
  const swapped = { hotkey: 'Control+Alt+Shift+Space', callHotkey: 'Control+Shift+Space' };
  assert.deepEqual(read(swapped).prefs, swapped);
});

/** The API over a folder, with the two file dialogs answering. */
function app(t, prefs, vault = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-settings-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const x = { file: path.join(dir, 's.json'), logs: [], prefs: new MemoryPrefs(prefs), vault: new MemoryVault(vault) };
  const ctx = { prefs: x.prefs, vault: x.vault, version: '1.1.0', log: (l) => x.logs.push(l), emit() {}, link: { configured: () => false, who: () => '', status: () => ({}) }, profile: {}, history: {} };
  x.api = createMethods(ctx, { saveFile: async () => x.file, chooseFile: async () => x.file });
  return x;
}

test('theFileGoesOutPrivateAndWithoutKeys', async (t) => {
  const x = app(t, { profileAbout: 'About me', linkAddress: 'wss://example.org/link' }, { openrouterKey: 'sk-or-1', linkKey: 'link-key', anthropicKey: 'sk-ant' });
  fs.writeFileSync(x.file, 'older', { mode: 0o644 });
  assert.equal(await x.api.exportSettings(), 'Exported to s.json');
  const text = fs.readFileSync(x.file, 'utf8');
  assert.equal(fs.statSync(x.file).mode & 0o777, 0o600);
  assert.doesNotMatch(text, /sk-or|sk-ant|link-key|example\.org|"keys"/);
  assert.match(text, /About me/);
});

test('aFileOfAnOlderMacIsReadButNotItsKeys', async (t) => {
  const x = app(t, {}, { openrouterKey: 'mine' });
  fs.writeFileSync(x.file, JSON.stringify({ app: 'dictate-and-delegate', version: '1.0.0', exported: 'x', prefs: { onboarded: true, micDevice: 'usb', hfLive: false, hfGate: 500 }, keys: { openrouterKey: 'sk-old', elevenlabsKey: 'el' } }));
  assert.equal(await x.api.importSettings(), 'Imported 1 settings. The keys in the file were left out: enter them by hand. Skipped, as they had unexpected values: hfGate.');
  assert.deepEqual(x.vault.values, { openrouterKey: 'mine' });
  assert.deepEqual(x.prefs.values, { hfLive: false });
  assert.doesNotMatch(x.logs.join('\n'), /sk-old/);
});

test('aFileThatCannotBeReadSaysSoAndChangesNothing', async (t) => {
  const x = app(t, { hfLive: true });
  await assert.rejects(x.api.importSettings(), /The file couldn't be read \(ENOENT\)\./);
  fs.writeFileSync(x.file, wrap({ hfLive: false }, { format: 2 }));
  await assert.rejects(x.api.importSettings(), /newer version/);
  assert.deepEqual(x.prefs.values, { hfLive: true });
});
