'use strict';
// What the hub (core/hub.js) needs, from this app's services: the core modules with the context
// already in them, the live services' words, reading aloud, the judge of the send word.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { app } = require('electron');
const { tr } = require('../core/util');
const talkAccess = require('../core/talk-access');
const openrouter = require('../core/openrouter');
const assistants = require('../core/assistants');
const robots = require('../core/robots');
const builtIn = require('../core/built-in');
const cloudLib = require('../core/cloud');
const jev = require('../core/jev');
const live = require('../core/live-speech');
const { HELD } = require('../core/speech-line');
const { makePlayer } = require('./player');

/** A core module whose functions take the context first, with it in them. */
function bound(lib, ctx) {
  const out = {};
  for (const [k, v] of Object.entries(lib)) out[k] = typeof v === 'function' && !/^class\b/.test(Function.prototype.toString.call(v)) ? (...a) => v(ctx, ...a) : v;
  return out;
}

/** What a refusal of the live service means, in words that say what to do (ChatHub.words). */
function refused(code, detail = '') {
  switch (code) {
    case 'offline':
    case '':
      return tr("no internet, or the service can't be reached");
    case 'key_refused':
      return tr("The service didn't accept your key. Check it in Settings → Models and keys.");
    case 'service_no_credit':
      return tr('Your account at the service has no credit left. Add some there, then resume.');
    case 'key_limit':
      return tr('Your OpenRouter key has reached its spending limit. Raise it on openrouter.ai.');
    case HELD:
      return tr("OpenRouter needs about $1 of credit that isn't in use for live text.");
    case live.Mai.NO_CREDIT:
      return tr("Your credit at Vercel is used up, so MAI doesn't write any more.");
    case live.Mai.BUDGET:
      return tr('Your Vercel key has reached the spending limit set for it at Vercel.');
    case live.Mai.UNVERIFIED:
      return tr('Vercel wants a payment method on your account before MAI writes.');
    case 'certificate':
      return tr("The connection isn't safe: the server's certificate is wrong. Are you in a network with a login page?");
    case 'provider_down':
      return tr('the service has a problem right now');
    case 'provider_refused':
      return tr('The service refused the conversation: %1$s', detail);
    default:
      return cloudLib.words(code, detail);
  }
}

/** Like refused(), for the message that another service has taken over: it already names the service, and there is nothing to resume. */
function left(code, detail) {
  if (code === 'key_refused') return tr("your key isn't accepted there");
  if (code === 'service_no_credit') return tr('your credit there is used up');
  return refused(code, detail);
}

/** microphone { reopen(call), close() }; problem({ id, title, text }); resolved(id). */
function hubParts(ctx, { audio, microphone, problem, resolved, stopScreen }) {
  const writer = require('../core/writer');
  const { Speaker } = require('../core/speaker');
  const soundFile = require('../core/sound-file');
  const tone = require('../core/tone');
  const { Voice } = require('../core/voice');
  const sonioxFile = require('../core/soniox-file');
  const access = bound(talkAccess, ctx);
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'dd-parts-'));
  app.on('quit', () => fs.rmSync(tmp, { recursive: true, force: true }));
  return {
    prefs: ctx.prefs,
    version: ctx.version,
    log: ctx.log,
    dir: ctx.files.recordings,
    tmp,
    systemLanguage: () => app.getPreferredSystemLanguages()[0] || app.getLocale(),
    writer: {
      ...writer.bound(ctx),
      delete: (id) => {
        // Every version of it; what it cost stays in the month's sum.
        for (const v of ctx.history.versions(id)) writer.delete(ctx, v.id());
        ctx.emit('notes', id);
      },
    },
    links: require('../core/link').bound(ctx),
    access: { ...access, title: talkAccess.title, words: refused, why: left, socket: undefined },
    openRouter: Object.assign(openrouter.forKind(ctx, 'chat'), { ready: () => openrouter.ready(ctx) }),
    soniox: { ready: () => sonioxFile.ready(ctx), transcribe: (wav, words, control) => sonioxFile.transcribe(ctx, wav, words, control), both: sonioxFile.both, MODEL: sonioxFile.MODEL },
    judge: (before, word) => jev.meant(ctx.openRouter, before, word),
    builtIn: (chat, request, aloud, names) => builtIn.ask(ctx, chat, request, aloud, names),
    generation: (id) => new Voice({ vault: ctx.vault, prefs: ctx.prefs, fetch: ctx.fetch }).generation(id),
    attachments: ctx.attachments,
    archive: ctx.archive,
    screens: ctx.screens,
    stopScreen,
    soundFile: { ...soundFile, length: (id) => soundFile.length(ctx, id), make: (id) => soundFile.make(ctx, id) },
    assistantName: (a) => assistants.name(ctx, a),
    offered: () => robots.offered(ctx),
    robot: (a) => ({ image: robots.image(ctx, a), color: robots.color(ctx, a) }),
    makeSpeaker: (parts) => new Speaker({ ctx, player: makePlayer(audio, ctx.prefs), ...parts }),
    playTone: (which) => audio.tone(tone.pcm(which), tone.RATE),
    microphone,
    problem,
    resolved,
  };
}

module.exports = { hubParts, bound, refused };
