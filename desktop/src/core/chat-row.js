'use strict';
// The row of buttons to a chat (Android's ChatRow), as data: the small window and the app's own
// window draw the same list. While it's recorded: stop, what is heard, translation, the assistants;
// with one chosen: what is heard, translation, reading aloud, sending by itself, Send. After that: what you can do
// with the text. As a bar it has how it stands instead of the text, and only what is needed without it.
//
// A button: { k: 'round'|'pill'|'robot'|'sources'|'space'|'dot'|'timer'|'words'|'who'|'state', act, arg, icon,
// text (stands on it), word (what the wide window writes beside the picture), title (what it does),
// fill/color ('' the window's own), on, spare (goes first when there's no room) }.

const { NOBODY, BUILT_IN } = require('./chat');
const languages = require('./languages');
const { tr } = require('./util');

const COLORS = { REC: '#ff5d55', YOU: '#f2c14e', TRANSLATION: '#4fd1b5', ON: '#0e1013' };
/** Seconds. */
const EVERY = [10, 30, 60, 180];

/** The assistant a stopped chat is with: the one last asked. NOBODY without one. */
function withWhom(chat) {
  let who = NOBODY;
  for (const i of chat.items) if ((i.who === 'ME' || i.who === 'OTHER') && i.handedTo !== NOBODY) who = i.handedTo;
  return who;
}

function clock(ms) {
  const s = Math.floor(ms / 1000), two = (n) => String(n).padStart(2, '0');
  return s >= 3600 ? `${Math.floor(s / 3600)}:${two(Math.floor(s / 60) % 60)}:${two(s % 60)}` : `${Math.floor(s / 60)}:${two(s % 60)}`;
}

function every(seconds) {
  return seconds % 60 === 0 ? tr('%1$d min', seconds / 60) : tr('%1$d s', seconds);
}

/**
 * The buttons. host: { over (the small window), expanded, bar (how it stands, as { text, color, act, arg, end },
 * when it has no text; else null), text (the text is in view), inserting, letGo, attached, screen (hub.screen), screenStarts, keys: { stop, insert… } }. looks: { offered(), robot(a) → {image, color}, name(a) }.
 */
function row(s, host, looks) {
  if (host.bar) return bar(s, host, looks);
  return s.view ? live(s, host, looks) : stopped(s, host, looks);
}

function bar(s, host, looks) {
  const out = [], v = s.view, recording = !!v && v.phase === 'RECORDING', who = v ? v.assistant : withWhom(s.chat), bad = host.bar.color === 'bad';
  if (recording) out.push(stop(host));
  if (who !== NOBODY) out.push({ k: 'who', image: looks.robot(who).image, color: looks.robot(who).color });
  // What goes wrong takes the time's line too: it is longer.
  out.push({ k: 'state', time: recording && !bad ? clock(s.recordedMs) : '', every: recording && v.every > 0 ? every(v.every) : '', computer: recording && !!s.computerSound, title: host.bar.text, act: 'show', ...host.bar });
  if (recording) {
    camera(out, host);
    screen(out, host);
    out.push(send(v, host, looks));
  }
  else if (!v) out.push(more(who, looks));
  out.push({ k: 'round', act: 'show', icon: 'expand', title: tr('Show the text'), quiet: true });
  if (!v) out.push({ k: 'round', act: 'close', icon: 'close', title: tr('Close'), quiet: true });
  return out;
}

const stop = (host) => ({ k: 'round', act: 'stop', icon: 'stop', word: tr('Stop'), title: tr('Stop'), key: host.keys && host.keys.stop, fill: COLORS.REC, color: COLORS.ON });
const send = (v, host, looks) => ({ k: 'round', act: 'send', icon: 'send', word: v.sending ? tr('Sending…') : tr('Send'), title: v.sending ? tr('Sending…') : tr('Send to %1$s', looks.name(v.assistant)), key: host.keys && host.keys.send, dim: v.sending });
const more = (who, looks) => ({ k: 'round', act: 'more', icon: 'mic', word: tr('Say more'), title: tr('Say more'), color: who === NOBODY ? '' : looks.robot(who).color, tint: who !== NOBODY });

function live(s, host, looks) {
  const v = s.view, out = [];
  if (v.phase !== 'RECORDING') {
    out.push({ k: 'words', text: tr('Writing down the last words…') }, { k: 'space' });
    return windowButtons(out, host);
  }
  const chosen = v.assistant !== NOBODY;
  out.push({ k: 'dot', spare: true });
  if (!chosen || !host.over || host.wide) out.push({ k: 'timer', text: clock(s.recordedMs) });
  out.push(stop(host));
  out.push({ k: 'sources', act: 'computerSound', arg: !s.computerSound, on: s.computerSound, wait: !!s.computerWait, title: s.computerSound ? tr("The computer's sound is heard too. Switch it off") : tr('Hear what the computer plays, too') });
  // With an assistant chosen it goes on translating, so the way to switch it is there too.
  const on = !!v.into;
  out.push({ k: 'round', act: 'translate', arg: !on, icon: 'globe', word: chosen ? '' : on ? tr('Translating') : tr('Translate'), title: on ? tr('Translation is on. Switch it off') : tr('Translate'), fill: on ? COLORS.TRANSLATION : '', color: on ? COLORS.ON : '', on });
  if (host.over) camera(out, host);
  else attach(out, host);
  screen(out, host);
  out.push({ k: 'space' });
  if (!chosen) robots(out, looks, 'choose', !host.over, host.over);
  else {
    const { color } = looks.robot(v.assistant), who = looks.name(v.assistant);
    robot(out, looks, v.assistant, { act: 'choose', arg: NOBODY, on: true, title: tr('%1$s is in the chat. Click to let go', who) });
    out.push(v.aloud
      ? { k: 'pill', act: 'aloud', arg: false, icon: 'aloud', text: tr('Aloud'), title: tr('Answers are read aloud. Switch it off'), fill: color, color: COLORS.ON, on: true, spareText: true }
      : { k: 'round', act: 'aloud', arg: true, icon: 'aloud', word: tr('Read aloud'), title: tr('Read answers aloud'), color, tint: true });
    out.push(v.every > 0
      ? { k: 'pill', act: 'often', icon: 'clock', text: every(v.every), title: tr('Sent by itself every %1$s. Change it or switch it off', every(v.every)), fill: color, color: COLORS.ON, on: true }
      : { k: 'round', act: 'often', icon: 'clock', title: tr('Send by itself again and again'), color, tint: true });
    out.push(send(v, host, looks));
  }
  return windowButtons(out, host, chosen);
}

function stopped(s, host, looks) {
  const out = [], who = host.letGo ? NOBODY : withWhom(s.chat);
  const any = s.chat.anyWords() || s.chat.texts().length > 0, text = any && host.text;
  if (text) {
    // In the app's own window there is no field to insert into: Copy comes first there.
    if (host.over) out.push({ k: 'pill', act: 'insert', icon: 'insert', text: host.inserting ? tr('One moment…') : tr('Insert'), title: tr('Insert the text where the cursor is'), key: host.keys && host.keys.insert, fill: COLORS.YOU, color: COLORS.ON });
    if (host.over) out.push({ k: 'round', act: 'copy', icon: 'copy', title: tr('Copy') });
  }
  if (!host.over) attach(out, host);
  out.push({ k: 'space' });
  if (any) {
    if (who === NOBODY) robots(out, looks, 'give', true, host.over);
    else robot(out, looks, who, { act: 'letGo', on: true, title: tr('%1$s is in the chat. Click to choose another', looks.name(who)) });
  }
  if (who !== NOBODY || !any || !host.over) out.push(more(who, looks));
  return windowButtons(out, host);
}

/** Each by its name, the app's own too: it is an assistant like the others, not one thing it does. over: little room. */
function robots(out, looks, act, words, over) {
  for (const a of looks.offered()) robot(out, looks, a, { act, arg: a, word: !words ? '' : a === BUILT_IN && over ? tr('Built-in') : looks.name(a), title: tr('Hand it to %1$s', looks.name(a)) });
}

function robot(out, looks, a, { act, arg, on = false, word = '', title }) {
  const { image, color } = looks.robot(a);
  out.push({ k: 'robot', act, arg, image, color, on, text: word, title });
}

function attach(out, host) {
  if (!host.attached) out.push({ k: 'round', act: 'attach', icon: 'clip', title: tr('Attach something'), word: tr('Attach') });
  else out.push({ k: 'pill', act: 'attach', icon: 'clip', text: String(host.attached), title: tr('%1$d attached. Change it', host.attached), fill: COLORS.YOU, color: COLORS.ON });
}

/** Each click takes one; how many things go along stands on it. */
function camera(out, host) {
  if (!host.attached) out.push({ k: 'round', act: 'screenshot', icon: 'camera', title: tr('Take a screenshot') });
  else out.push({ k: 'round', act: 'screenshot', icon: 'camera', count: host.attached, title: tr('%1$d attached. Take another screenshot', host.attached), fill: COLORS.YOU, color: COLORS.ON });
}

/** Records the screen, and ends that. The app's own window has it only while it goes on: it would be in the picture itself. */
function screen(out, host) {
  const s = host.screen;
  if (s && s.there && s.going) return void out.push({ k: 'pill', act: 'screen', arg: false, dot: true, text: clock(s.ms), title: tr('The screen is being recorded. Stop that'), on: true });
  if (s && s.offer && host.over) out.push({ k: 'round', act: 'screen', arg: true, icon: 'record', title: tr('Record the screen'), wait: host.screenStarts, dim: s.there });
}

/** One button goes through the sizes. talk: with an assistant, the bar comes after the whole chat. */
function windowButtons(out, host, talk = false) {
  if (!host.over) return out;
  if (talk && host.expanded) out.push({ k: 'round', act: 'bar', icon: 'bar', title: tr('Hide the text'), quiet: true });
  else out.push({ k: 'round', act: 'expand', icon: host.expanded ? 'fold' : 'expand', title: host.expanded ? tr('Smaller') : tr('Show the whole chat'), quiet: true });
  out.push({ k: 'round', act: 'close', icon: 'close', title: tr('Close'), quiet: true });
  return out;
}

/** How what you say gets to the assistant that is chosen, while something is there to send; "" else. by: what translates meanwhile. */
function how(s, looks, sendWords, sendKey, by = '') {
  const v = s.view;
  if (v && v.phase === 'RECORDING' && s.screen && s.screen.going) return tr('What you say now goes with the screen recording, when you send that');
  if (!v || v.assistant === NOBODY || v.phase !== 'RECORDING') return '';
  if (v.sending) return tr('Sending…');
  if (!v.live && !s.chat.unsent().length) return '';
  const who = looks.name(v.assistant);
  // The assistant's own button is lit: beside what translates there is no room for its name.
  if (v.into && by) {
    if (sendKey) return sendWords.length ? tr('%1$s translates · Say “%2$s” or press %3$s', by, sendWords[0], sendKey) : tr('%1$s translates · Press %2$s to send', by, sendKey);
    return sendWords.length ? tr('%1$s translates · Say “%2$s” or click Send', by, sendWords[0]) : tr('%1$s translates · Click Send', by);
  }
  if (sendKey) return sendWords.length ? tr('Say “%1$s” or press %2$s: it goes to %3$s', sendWords[0], sendKey, who) : tr('Press %1$s and it goes to %2$s', sendKey, who);
  return sendWords.length ? tr('Say “%1$s” or click Send: it goes to %2$s', sendWords[0], who) : tr('Click Send and it goes to %1$s', who);
}

/** What translates, and between which languages; "" while nothing does. who: the live service, by: the model that translates beside it, "" when it does that itself. */
function translating(s, who, by) {
  const v = s.view;
  if (!v || !v.into || v.phase !== 'RECORDING' || !who) return '';
  const mine = languages.of(v.into).name;
  if (!v.theirs) return tr('Waiting for a language other than %1$s · %2$s translates', mine, by || who);
  const both = `${mine} ⇄ ${languages.of(v.theirs).name}`;
  return by ? tr('%1$s · %2$s writes, %3$s translates', both, who, by) : tr('%1$s · %2$s translates', both, who);
}

module.exports = { row, withWhom, clock, every, how, translating, EVERY, COLORS };
