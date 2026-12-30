'use strict';
// The settings file: one format for the phone and the computer (Android's SettingsFile), so a phone's
// settings fit the computer and the other way round.
//
//   { "app": "dictate-and-delegate", "format": 1, "from": "mac" | "windows" | "linux" | "android", "version", "exported", "prefs": { … } }
//
// prefs has the settings under the names and in the form both apps keep them, with the value in
// effect, also when it was never changed: otherwise the other device would keep its own. What only
// one app has is in the file too, for a second device of that kind; the other app passes over it.
// Never in it: keys, links and assistants' names, notes, recordings, positions, running state, and
// what belongs to the one device (onboarded, the microphone). Shortcuts are taken only from a file of
// the same system.
//
// Mac 1.0.0 and before wrote the same without format and from, and with the keys: still read, but
// not the keys.

const { tr } = require('./util');
const anthropic = require('./anthropic');
const textModel = require('./text-model');
const { Profile, OFFERED, DEFAULT_MODEL } = require('./profile');
const templatesLib = require('./templates');
const voiceLib = require('./voice');
const sendWord = require('./send-word');
const talkAccess = require('./talk-access');
const languages = require('./languages');
const telemetry = require('./telemetry');

const APP_ID = 'dictate-and-delegate';
const FORMAT = 1;
/** The longest file read, in characters. */
const MAX_LENGTH = 2_000_000;
/** The longest single text (templates aside). */
const MAX_TEXT = 100_000;

/** The shortcuts: starting and stopping, starting with your assistant (answers read aloud), and inserting (none). */
const HOTKEYS = process.platform === 'darwin' ? { hotkey: 'Control+Shift+Space', callHotkey: 'Control+Alt+Shift+Space', insertHotkey: '' } : { hotkey: 'Super+Shift+D', callHotkey: 'Super+Control+Shift+D', insertHotkey: '' };
/** Which of the system's voices reads answers aloud when "The Mac's voice" (the computer's) is chosen ("" = the default English one). */
const MAC_VOICE = 'macVoice';
/** Your language (hub.js); "" is the computer's. */
const MINE = 'talkMine';
/** What a file from here is from. */
const FROM = { darwin: 'mac', win32: 'windows' }[process.platform] || 'linux';

/** Names only Android has, and of hands-free calls and the panel in the Mac's versions before 2.0: passed over. */
const NOT_HERE = new Set(['volumeKey', 'holdMs', 'hfBluetooth', 'keyChooses', 'volumeStart', 'assistant2Key', 'bubbleMode', 'transcriptPhoneSound', 'bubbleOpacity', 'hfSounds', 'hfGate', 'hfOpenAudio', 'hfEndOfTurnPauseMs', 'hfLive', 'hfLiveModel', 'hfEndWords', 'hfTakeMs']);
/** In files of Mac 1.0.0 and before, and each device's own: passed over. */
const DEVICE_ONLY = new Set(['onboarded', 'micDevice']);
/** Texts the user wrote: an empty one in the file doesn't take away the one here. */
const KEEP_WHEN_EMPTY = new Set(['profileAbout', 'processingPrompt']);
const LISTS = new Set(['profileTopics', 'profileWords', 'templates']);

/** The settings the window may set, each with what it takes (the file too); throws for a bad value. */
function validators() {
  const bool = (v) => {
    if (typeof v !== 'boolean') throw new Error('expected true or false');
    return v;
  };
  const text = (max) => (v) => String(v == null ? '' : v).substring(0, max);
  const int = (lo, hi) => (v) => {
    const n = Math.round(Number(v));
    if (!Number.isFinite(n) || n < lo || n > hi) throw new Error(tr('Enter a number between %1$s and %2$s.', lo, hi));
    return n;
  };
  const oneOf = (values) => (v) => {
    if (!values.includes(v)) throw new Error('not one of the choices');
    return v;
  };
  return {
    onboarded: bool,
    retainAudio: bool,
    [telemetry.ON]: bool,
    windowLog: bool,
    model: oneOf([...OFFERED]),
    fallbackModel: oneOf(['', 'none', ...OFFERED]),
    [textModel.PREF_CLAUDE]: oneOf(anthropic.MODELS.map((c) => c.id)),
    [sendWord.VOICE]: oneOf(voiceLib.CHOICES.map((c) => c.id)),
    [sendWord.SEND_WORDS]: text(400),
    [sendWord.VOICE_WAIT_MS]: int(0, 600_000), // Stored as typed (in range); the getter clamps, as on Android.
    [MINE]: (v) => {
      if (v !== '' && !languages.known(v)) throw new Error('not a language');
      return v;
    },
    [talkAccess.SERVICE]: oneOf([talkAccess.AUTO, ...talkAccess.ALL]),
    [talkAccess.BACKUP]: (v) => {
      if (typeof v !== 'string' || (v && !v.split(',').every((s) => talkAccess.ALL.includes(s.replace(/^-/, ''))))) throw new Error('not one of the choices');
      return v;
    },
    [talkAccess.VOICES]: bool,
    insertMethod: oneOf(['paste', 'direct']),
    autoInsert: bool,
    micDevice: text(300),
    [MAC_VOICE]: text(200),
  };
}

/** Every setting the file carries, with the value in effect. */
function inEffect(prefs) {
  const profile = new Profile(prefs);
  const text = (name) => String(prefs.get(name, '') || '');
  const fallback = text('fallbackModel');
  const service = text(talkAccess.SERVICE),
    backup = text(talkAccess.BACKUP);
  return {
    // What is chosen for your own keys, also while the cloud is used: its choices are its own.
    model: OFFERED.has(text('model')) ? text('model') : DEFAULT_MODEL,
    fallbackModel: fallback === 'none' || OFFERED.has(fallback) ? fallback : '',
    [textModel.PREF_CLAUDE]: textModel.claude(prefs).id,
    [textModel.PREF_MODEL]: textModel.ownModel(prefs),
    [textModel.PREF_NAME]: textModel.ownModelName(prefs),
    processingPrompt: text('processingPrompt'), // "" is the default, whatever it says in each version.
    profileTopics: JSON.stringify(profile.topics()),
    profileWords: JSON.stringify(profile.words()),
    profileAbout: text('profileAbout'),
    templates: JSON.stringify(new templatesLib.Templates({ prefs }).all()),
    [sendWord.VOICE]: voiceLib.choice(prefs.get(sendWord.VOICE, '')).id,
    [sendWord.SEND_WORDS]: String(prefs.get(sendWord.SEND_WORDS, sendWord.DEFAULT_SEND)),
    [sendWord.VOICE_WAIT_MS]: sendWord.voiceWaitMs(prefs),
    [MINE]: languages.known(text(MINE)) ? text(MINE) : '',
    [talkAccess.SERVICE]: talkAccess.ALL.includes(service) ? service : talkAccess.AUTO,
    [talkAccess.BACKUP]: backup && talkAccess.order(prefs).map((x) => (x.on ? '' : '-') + x.id).join(','),
    [talkAccess.VOICES]: prefs.get(talkAccess.VOICES, false) === true,
    retainAudio: prefs.get('retainAudio', true) !== false,
    [telemetry.ON]: prefs.get(telemetry.ON, true) !== false,
    // Only a computer has these.
    ...Object.fromEntries(Object.entries(HOTKEYS).map(([k, v]) => [k, String(prefs.get(k, v))])),
    insertMethod: prefs.get('insertMethod', 'paste') === 'direct' ? 'direct' : 'paste',
    autoInsert: prefs.get('autoInsert', false) === true,
    windowLog: prefs.get('windowLog', false) === true,
    [MAC_VOICE]: text(MAC_VOICE),
  };
}

/** What goes into the file. */
function build(prefs, version = '', now = new Date()) {
  return { app: APP_ID, format: FORMAT, from: FROM, version, exported: now.toISOString(), prefs: inEffect(prefs) };
}

const plain = (o) => !!o && typeof o === 'object' && !Array.isArray(o);
const same = (a, b) => a.trim().toLowerCase() === b.trim().toLowerCase();

/** The list in this JSON text; throws for anything else. */
function listOf(value) {
  const array = JSON.parse(value);
  if (!Array.isArray(array)) throw new Error('not a list');
  return array;
}

/** The words here, then the file's that aren't there yet, whatever their case. */
function mergeWords(mine, theirs) {
  const out = [...mine];
  for (const w of theirs) if (w.trim() !== '' && !out.some((x) => same(x, w))) out.push(w.trim());
  return out;
}

/**
 * The templates here with the file's added: the same id is replaced, the same name and text isn't
 * added twice, and a text under a name that another one has gets "Name (2)", as asking for a
 * template by its name finds only one. The ones the file doesn't have keep their names. Reading
 * the same file again changes nothing.
 */
function mergeTemplates(mine, theirs) {
  const ids = new Set(theirs.map((t) => t.id));
  const kept = mine.filter((t) => !ids.has(t.id));
  const named = [...kept];
  const byId = new Map();
  for (const t of theirs) {
    if (byId.has(t.id)) continue;
    if (!mine.some((x) => x.id === t.id) && kept.some((x) => same(x.name, t.name) && x.text === t.text)) continue;
    let name = t.name;
    for (let n = 2; name !== '' && named.some((x) => same(x.name, name)); n++) name = `${t.name} (${n})`;
    const out = { id: t.id, name, text: t.text };
    byId.set(t.id, out);
    named.push(out);
  }
  const here = new Set(mine.map((t) => t.id));
  return [...mine.map((t) => byId.get(t.id) || t), ...[...byId.values()].filter((t) => !here.has(t.id))];
}

/**
 * Reads a settings file (its text) for these settings: { prefs: what to set, count: the settings
 * taken from the file, skipped: names with a value that can't be used, unknown: names no app has
 * now, hadKeys, from }; throws with a readable message for a file that can't be used. Sets nothing.
 */
function read(text, current) {
  const notOurs = () => new Error(tr("This file isn't a Dictate & Delegate settings file."));
  if (typeof text !== 'string' || text.length > MAX_LENGTH) throw notOurs();
  let root;
  try {
    root = JSON.parse(text.replace(/^\uFEFF/, ''));
  } catch {
    throw notOurs();
  }
  if (!plain(root) || root.app !== APP_ID) throw notOurs();
  const damaged = () => new Error(tr('The settings file is damaged.'));
  if (root.format !== undefined && (!Number.isInteger(root.format) || root.format < 1)) throw damaged();
  if (root.format > FORMAT) throw new Error(tr('This file is from a newer version of the app. Update this one first.'));
  if (!plain(root.prefs)) throw damaged();

  const here = inEffect(current);
  const check = validators();
  const prefs = {};
  const skipped = [];
  const unknown = [];
  let count = 0;
  for (const [k, v] of Object.entries(root.prefs)) {
    if (NOT_HERE.has(k) || DEVICE_ONLY.has(k) || (Object.hasOwn(HOTKEYS, k) && root.from && root.from !== FROM)) continue;
    if (!Object.hasOwn(here, k)) {
      unknown.push(k.substring(0, 60));
      continue;
    }
    try {
      // The same kind of value as here: "yes" is no switch, 7 no text.
      if (typeof v !== typeof here[k]) throw new Error('another kind of value');
      if (LISTS.has(k)) {
        const list = listOf(v);
        const good = list.filter((x) => (k === 'templates' ? plain(x) && typeof x.id === 'string' && x.id !== '' && typeof x.name === 'string' && typeof x.text === 'string' : typeof x === 'string'));
        if (good.length < list.length) skipped.push(k); // Said, and the good ones are still taken.
        if (list.length && !good.length) continue;
        if (k === 'profileTopics') prefs[k] = JSON.stringify(good);
        else if (k === 'profileWords') prefs[k] = JSON.stringify(mergeWords(listOf(here[k]), good));
        else
          prefs[k] = JSON.stringify(
            mergeTemplates(
              listOf(here[k]),
              good.map((t) => ({ id: t.id, name: t.name.trim(), text: t.text.trim().substring(0, templatesLib.MAX_TEXT) })),
            ),
          );
      } else {
        const value = Object.hasOwn(check, k) ? check[k](v) : v;
        if (typeof value === 'string' && value.length > MAX_TEXT) throw new Error('too long');
        if ((k === textModel.PREF_MODEL || k === textModel.PREF_NAME) && value.trim() === '') throw new Error('no model');
        if (!(KEEP_WHEN_EMPTY.has(k) && value.trim() === '')) prefs[k] = value;
      }
      count++;
    } catch {
      skipped.push(k);
    }
  }
  // One shortcut can't do two things.
  const after = { ...here, ...prefs };
  const keys = Object.keys(HOTKEYS), clash = new Set();
  for (const a of keys) for (const b of keys) if (a !== b && sameAccelerator(after[a], after[b])) clash.add(a);
  for (const k of clash)
    if (Object.hasOwn(prefs, k)) {
      delete prefs[k];
      skipped.push(k);
      count--;
    }
  const hadKeys = plain(root.keys) && Object.keys(root.keys).length > 0;
  return { prefs, count, skipped, unknown, hadKeys, from: ['android', 'mac', 'windows', 'linux'].includes(root.from) ? root.from : '' };
}

/** The same key combination, whatever the order of its modifiers ("Shift+Alt+A" = "Alt+Shift+A"). */
function sameAccelerator(a, b) {
  const norm = (x) => {
    const alias = { Option: 'Alt', Cmd: 'Command', CommandOrControl: 'Command', CmdOrCtrl: 'Command', Ctrl: 'Control', Return: 'Enter' };
    return String(x || '')
      .split('+')
      .map((k) => alias[k] || k)
      .map((k) => k.toLowerCase())
      .sort()
      .join('+');
  };
  return !!a && !!b && norm(a) === norm(b);
}

module.exports = {
  build,
  read,
  inEffect,
  validators,
  mergeTemplates,
  mergeWords,
  sameAccelerator,
  APP_ID,
  FORMAT,
  MAX_LENGTH,
  HOTKEYS,
  MAC_VOICE,
};
