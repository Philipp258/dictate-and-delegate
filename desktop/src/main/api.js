'use strict';
// What the app's own window may ask for: one channel, "api", with a table of methods (the window calls
// dd.invoke('api', method, ...args)). Answers go back as { ok: true, value } or { ok: false, error } with
// a sentence for you, so the window shows what went wrong instead of Electron's wrapping of it.
// Changes are pushed as ('event', name, payload): history, settings, update, now, toast.
//
// Keys go in and never come out again.

const fs = require('fs');
const path = require('path');
const { tr, appName } = require('../core/util');
const decimal = require('../core/decimal');
const openrouter = require('../core/openrouter');
const anthropic = require('../core/anthropic');
const textModel = require('../core/text-model');
const { money } = require('../core/money');
const costs = require('../core/costs');
const jev = require('../core/jev');
const profileLib = require('../core/profile');
const { ModelCatalog } = require('../core/model-catalog');
const ModelRanking = require('../core/model-ranking');
const feedback = require('../core/feedback');
const NoteList = require('../core/note-list');
const voiceLib = require('../core/voice');
const talkAccess = require('../core/talk-access');
const cloudLib = require('../core/cloud');
const netLog = require('../core/net-log');
const telemetry = require('../core/telemetry');
const flow = require('../core/note-flow');
const templatesLib = require('../core/templates');
const settingsFile = require('../core/settings-file');
const assistants = require('../core/assistants');
const robots = require('../core/robots');
const languages = require('../core/languages');
const sendWord = require('../core/send-word');
const { Hub } = require('../core/hub');
const { title: chatTitle } = require('../core/board');
const { clock } = require('../core/chat-row');
const { BUILT_IN } = require('../core/chat');

const SOURCE_URL = 'https://github.com/Philipp258/dictate-and-delegate';
const MAC_VOICE = 'macVoice', MIC = 'micDevice', MIC_LABEL = 'micLabel';

/** Settings that say how the app runs rather than what you chose: the window isn't told of each change. */
const RUNTIME_PREFS = new Set([
  'state', 'detail', 'sessionId', 'recordingId', 'sessionModel', 'sessionCreated', 'panelX', 'panelY', 'hfPanelX', 'hfPanelY', 'chatX', 'chatY', 'chatHeight', 'chatWidth', 'chatFromBelow', 'chatBar', 'windowBounds', 'permissionsRequested', 'closingSaid', 'updateLastCheck', 'updateNotified', 'costsOfDeleted',
  ...[...profileLib.OFFERED.keys()].map((m) => openrouter.WAV_ONLY + m), // Which models refused FLAC, for this version.
]);

const has = (o, k) => o != null && Object.prototype.hasOwnProperty.call(o, k);
const str = (v) => (v === undefined || v === null ? '' : String(v));
const time = (at) => new Date(at).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
const short = (t) => {
  const s = str(t).replace(/\s+/g, ' ').trim();
  return s.length > 200 ? s.slice(0, 200) + '…' : s;
};

/** ctx: the services (context.js); shell: what main.js offers. */
function createMethods(ctx, shell) {
  const { prefs, vault, profile, templates, history, attachments, archive, hub, platform } = ctx;
  const link = () => require('../core/link');
  const writer = () => require('../core/writer');
  const updater = () => shell.updater() || null;
  const call = (name, ...args) => (typeof shell[name] === 'function' ? shell[name](...args) : undefined);
  let catalog = null, refineCatalog = null, refineCatalogOf = null;
  try {
    catalog = new ModelCatalog();
  } catch (e) {
    ctx.log(`api: models.json not read (${e.message})`);
  }
  const hasKey = (name) => {
    try {
      return str(vault.get(name)).trim() !== '';
    } catch {
      return false;
    }
  };
  const friendly = (ex) => writer().friendly(ex);
  /** What is saved is on the disk before the window hears "saved". */
  const flush = async () => {
    if (typeof vault.flush === 'function') await vault.flush();
  };
  const app = () => `${ctx.flavor.name} ${ctx.version} (${platform.system})`;
  const notRecording = () => {
    if (hub.now) throw new Error(tr('A recording is going on. Stop it first.'));
  };

  // ---------------------------------------------------------------- what things are called

  const textModelName = (id) => {
    if (!id || id === textModel.MODEL) return textModel.NAME;
    if (jev.MODEL === id) return 'Jev';
    if (textModel.model(prefs) === id) return textModel.modelName(prefs);
    const c = anthropic.claude(id);
    return c ? c.name + ' · Anthropic' : id;
  };
  const modelName = (id) => {
    const m = catalog && catalog.find(id);
    return m ? ModelRanking.name(m) : textModelName(str(id));
  };
  const voiceName = (model) => {
    const c = voiceLib.CHOICES.find((v) => v.model === model && model !== '');
    return c ? c.name : model;
  };
  const names = { speech: modelName, text: textModelName, voice: voiceName };
  const perMinute = (id) => {
    const m = catalog && catalog.find(id), p = m ? ModelRanking.minuteCost(m) : NaN;
    return Number.isFinite(p) ? tr('%1$s/min', money(p, 4)) : '';
  };
  const estimate = (m, seconds) => {
    const p = ModelRanking.minuteCost(m);
    return Number.isFinite(p) ? tr('about %1$s', money((p * seconds) / 60, 4)) : tr('price shown afterwards');
  };
  /** When the chosen speech model is busy: the fallback (pref fallbackModel; "" default, "none" off) and the choices. */
  const fallbackInfo = () => {
    const chosen = profile.fixedModel();
    const standard = chosen === 'openai/gpt-transcribe' ? 'microsoft/mai-transcribe-2.5' : 'openai/gpt-transcribe';
    const saved = str(prefs.get('fallbackModel', ''));
    const used = saved === 'none' ? '' : saved && profileLib.offered().has(saved) && saved !== chosen ? saved : standard;
    const choices = ['', 'openai/gpt-transcribe', 'microsoft/mai-transcribe-2.5', 'assemblyai/universal-3-5-pro', 'none']
      .filter((id) => id !== chosen && (!id || id === 'none' || profileLib.offered().has(id)))
      .map((id) => ({ id, label: id === '' ? tr('Default (%1$s)', modelName(standard)) : id === 'none' ? tr('None') : modelName(id), on: saved === id }));
    return {
      line: used
        ? tr('Tried twice, then %1$s (%2$s), then both once more, over about a minute. Your OpenRouter key pays as usual; the note says which model wrote it down.', modelName(used), perMinute(used))
        : tr('No fallback: a busy model is tried 5 times over about a minute, then the recording waits for Retry.'),
      choices,
    };
  };
  const voiceNote = (c) => {
    const notes = {
      'best voice': tr('best voice'),
      'offline, free': tr('offline, free'),
      fastest: tr('fastest'),
      fast: tr('fast'),
      'fast, cheap': tr('fast, cheap'),
      cheap: tr('cheap'),
    };
    const note = notes[c.note] || tr('cheapest');
    if (!c.model) return note;
    // OpenRouter's price; Gemini's is per token, so about.
    const perMillion = decimal.plain(decimal.strip(decimal.shift(decimal.of(c.pricePerCharacter), 6)));
    const price = ctx.cloud && ctx.cloud.on() ? money(perMillion, 2) : '$' + perMillion;
    return note + ' · ' + (c.model === voiceLib.GEMINI ? tr('about %1$s per million characters', price) : tr('%1$s per million characters', price));
  };
  const currentVoice = () => voiceLib.choice(prefs.get(sendWord.VOICE, hub.mine() === 'en' ? voiceLib.DEFAULT.id : 'fish-drama'));

  /** "Refine · Claude Sonnet 5.5 · 2.1 s · $0.0003", and whether it failed. */
  const stepLine = (step) => {
    const kind = str(step.kind), model = str(step.model), detail = str(step.detail);
    const label = { speech: tr('Writing it down'), jev: 'Jev', check: tr('Request check'), voice: tr('Read aloud'), link: tr('Sent on'), bb: tr('Sent on') }[kind] || (['refine', 'text', 'simple', 'smart'].includes(kind) ? tr('Built-in assistant') : kind);
    const name = kind === 'speech' ? modelName(model) : kind === 'voice' ? voiceName(model) : ['jev', 'check', 'link', 'bb'].includes(kind) ? '' : textModelName(model);
    const failed = detail !== '' && kind !== 'check';
    let line = label + (name ? ' · ' + name : '') + ' · ' + ((Number(step.ms) || 0) / 1000).toFixed(1) + ' s';
    if (has(step, 'cost')) line += ' · ' + (step.approx ? '≈' : '') + costs.exact(Number(step.cost)) + (step.approx ? ' ' + tr('(Anthropic credits)') : '');
    line += failed ? ' · ' + detail : has(step, 'answer') ? ' → ' + str(step.answer) : '';
    if (has(step, 'fallback')) line += ' · ' + tr('via OpenRouter: %1$s', str(step.fallback));
    if (has(step, 'files')) line += ' · ' + (Number(step.files) === 1 ? tr('1 file') : tr('%1$d files', Number(step.files)));
    if (has(step, 'filesFailed')) line += ' · ' + tr('not passed on: %1$s', str(step.filesFailed));
    return { line, failed };
  };

  // ---------------------------------------------------------------- the history

  const noteOf = (id) => NoteList.group(history.versions(String(id)))[0] || null;
  const missing = () => new Error(tr('This was deleted.'));
  const first = (n) => n.versions.find((v) => v.id() === v.recordingId()) || n.shown;

  /** What isn't as it should be with a recording, or is still going on: { text, bad }. */
  function stateOf(n) {
    const e = first(n), status = str(e.json.status), chat = Hub.kept(e);
    if (writer().transcribing(ctx, e.id()) || status === 'pending') return { text: tr('Writing it down…'), bad: false };
    if (status === 'needs attention') return { text: tr('Not written down yet'), bad: true };
    if (status === 'no speech') return { text: tr('No speech recognized'), bad: false };
    if (chat) {
      if (chat.items.some((i) => i.sent === 'FAILED')) return { text: tr('Not sent or not answered'), bad: true };
      if (ctx.screens.of(e.id()) && !chat.items.some((i) => i.screen && i.sent !== 'FAILED')) return { text: tr('Screen recording not sent'), bad: false };
      if (chat.items.some((i) => i.who === 'GAP')) return { text: tr("Part of it isn't written down"), bad: true };
      return { text: chat.items.some((i) => i.sent === 'SENDING') ? tr('On its way') : '', bad: false };
    }
    const st = flow.status(e.json, Date.now(), false, false, assistants.name(ctx, assistants.of(e.json)));
    return st.problem ? { text: st.line, bad: true } : { text: '', bad: false };
  }

  const face = (a) => ({ image: robots.image(ctx, a), color: robots.color(ctx, a), name: hub.name(a) });

  function item(n, turn = false) {
    const e = n.shown, chat = Hub.kept(e), state = stateOf(n), j = e.json;
    const kind = chat ? chat.kind() : flow.meantForAssistant(j) || flow.sent(j) || 'received' in j || 'processed' in j ? 'CHAT' : 'DICTATION';
    const recording = hub.now && hub.now.id === n.id();
    const with_ = new Set();
    let fresh = false;
    if (chat)
      for (const i of chat.items) {
        if (i.who === 'ASSISTANT' && i.number >= BUILT_IN) with_.add(i.number);
        if (i.handedTo >= BUILT_IN && i.request) with_.add(i.handedTo);
        fresh = fresh || !!i.fresh;
      }
    else if (flow.meantForAssistant(j) || flow.sent(j)) with_.add(assistants.of(j));
    return {
      type: 'note',
      id: n.id(),
      at: n.created(),
      text: recording ? tr('Recording…') : short(j.received || j.title || (chat ? chatTitle(chat, null) && e.text() : '') || e.text() || (chat ? chatTitle(chat, null) : '')),
      under: [turn || kind !== 'CONVERSATION' ? '' : Hub.kindName(kind), time(n.created()), e.duration() > 0 ? clock(Math.round(e.duration() * 1000)) : ''].filter(Boolean).join(' · '),
      state: recording ? '' : state.text,
      bad: !recording && state.bad,
      cost: recording || state.text === tr('Writing it down…') ? null : costs.price(ctx, n.versions), // Until then it isn't known.
      robots: [...with_].sort((a, b) => a - b).map(face),
      fresh,
    };
  }

  function callItem(c) {
    const turns = c.turns.slice().reverse(), n = turns.length;
    return {
      type: 'call',
      id: 'call:' + c.id,
      at: c.latest(),
      title: tr('Call with %1$s', assistants.name(ctx, 0)) + ' · ' + (n === 1 ? tr('1 message') : tr('%1$d messages', n)),
      under: time(c.created()) + ' · ' + short(turns[0].shown.text()),
      cost: costs.price(ctx, c.turns.flatMap((t) => t.versions)),
      turns: turns.map((t) => item(t, true)),
    };
  }

  /** What is said anywhere in it is found, answers and translations too. */
  function finds(n, q) {
    return n.versions.some((v) => {
      const chat = Hub.kept(v);
      return [v.text(), v.json.title, v.json.received, v.json.original, v.json.processed, v.json.chiefReply, ...(chat ? chat.items.flatMap((i) => [i.text, i.tr, i.title]) : [])].some((t) => str(t).toLowerCase().includes(q));
    });
  }

  const smarterModel = (n) => (catalog ? feedback.alternative(catalog.models, catalog.find(n.shown.model()), feedback.ACCURACY, new Set(n.versions.map((v) => v.model()))) : null);
  const reportLabel = () => (assistants.ready(ctx).length ? tr('Send a report to %1$s', assistants.name(ctx, assistants.ready(ctx)[0])) : '');

  // ---------------------------------------------------------------- the whole picture

  /** By the vault entry a live service runs with: the page for that key, and whose it is. */
  const KEYS = { [talkAccess.SONIOX_KEY]: ['soniox', 'Soniox'], [talkAccess.VERCEL_KEY]: ['vercel', 'Vercel'], [openrouter.KEY]: ['key', 'OpenRouter'] };

  /** The live services to choose from: which one is used (on), and whether it may take over (backup). */
  function services() {
    const cloud = ctx.cloud.on(), chosen = talkAccess.which(ctx, false), order = talkAccess.order(prefs);
    return talkAccess.ALL.filter((s) => !cloud || talkAccess.SERVICES[s].cloud).map((s) => {
      const { key, hour } = talkAccess.SERVICES[s], [page] = KEYS[key], has = cloud || talkAccess.hasKey(ctx, s);
      return {
        id: s,
        title: talkAccess.title(s),
        on: chosen === s,
        backup: order.find((x) => x.id === s).on,
        place: order.findIndex((x) => x.id === s),
        cost: cloud ? '' : '$' + hour + '/h',
        needs: has ? '' : page,
      };
    });
  }

  function assistant(a) {
    const robot = { image: robots.image(ctx, a), color: robots.color(ctx, a), number: robots.colorNumber(ctx, a) };
    if (a === BUILT_IN) {
      const ready = openrouter.ready(ctx) || (!ctx.cloud.on() && anthropic.hasKey(vault));
      return { a, name: hub.name(a), line: ready ? tr('Turns what you said into the text you need, or answers a question') : tr('Needs an OpenRouter key or the cloud'), bad: !ready, there: true, ready, needsLink: false, robot };
    }
    const ready = link().ready(ctx, a), needsLink = assistants.needsLink(ctx, a), line = ready ? link().line(ctx, a) : needsLink ? tr('Needs a new link') : '';
    return {
      a, robot, ready, needsLink, there: ready || needsLink, line,
      bad: needsLink || (ready && !!link().quietly(ctx, a) && !!link().quietly(ctx, a).trouble()),
      name: assistants.name(ctx, a),
      ownName: str(prefs.get(assistants.key(a, assistants.NAME), '')),
      givenName: link().named(ctx, a),
      host: ready ? link().host(ctx, a) : '',
      open: ready ? link().open(ctx, a) : '',
      files: ready && link().accepts(ctx, a, 'files'),
      unsent: ready && link().unsent(ctx, a),
    };
  }

  /** What stands in the way of a recording: { page, text }. */
  function blocked() {
    const why = hub.blocked();
    if (why) return { page: 'access', text: why };
    if (platform.permissions().microphone === 'denied') return { page: 'permissions', text: tr("The microphone isn't allowed: nothing can be recorded.") };
    if (!ctx.cloud.on() && !openrouter.savedKey(vault)) return { page: 'key', text: tr("Without an OpenRouter key, what the live text misses isn't written down, and the built-in assistant, translating and reading aloud are off.") };
    return null;
  }

  /** What leaves the computer, and where it goes: as it is set now. */
  function facts() {
    const live = talkAccess.which(ctx, false), on = ctx.cloud.on(), out = [];
    out.push(tr('Nothing is recorded or sent until you start. While you record, your voice goes to %1$s, which writes it down.', on ? tr('the cloud you signed in to (%1$s) and on to %2$s', ctx.cloud.host(), talkAccess.title(live)) : live === talkAccess.MAI ? tr("Microsoft's MAI, through your account at Vercel") : live === talkAccess.SONIOX ? tr('Soniox, with your key') : tr('%1$s, through your account at OpenRouter', live === talkAccess.INWORLD ? 'Inworld' : live === talkAccess.PIECES ? "Microsoft's MAI" : 'ElevenLabs')));
    const then = talkAccess.backups(ctx, false).map((s) => tr('%1$s with your %2$s key', talkAccess.title(s), KEYS[talkAccess.SERVICES[s].key][1]));
    if (then.length) out.push(tr("When that doesn't work, it goes to the next one instead, in this order: %1$s.", then.join(', ')));
    // With the computer's sound on, the service is picked as it is while translating (hub.js).
    if (talkAccess.leavesVoices(ctx)) out.push(tr('With the sound of the computer switched on, your voice and what it plays go to %1$s instead.', talkAccess.title(talkAccess.which(ctx, true))));
    else out.push(tr('With the sound of the computer switched on, what it plays goes the same way.'));
    out.push(tr("Translating, the built-in assistant, reading aloud and what's written down afterwards go to the models you chose, %1$s.", on ? tr('through the cloud') : hasKey(anthropic.KEY) ? tr('through OpenRouter, the built-in assistant to Anthropic') : tr('through OpenRouter')));
    for (const a of assistants.ready(ctx)) out.push(tr('What you give %1$s goes to %2$s, over one encrypted connection.', assistants.name(ctx, a), link().host(ctx, a)));
    out.push(tr('Your recordings, texts and settings are kept on %1$s, %3$s. Your keys: %2$s.', platform.computer, platform.caps().keys.how, prefs.get('retainAudio', true) === false ? tr('the sound only until it is written down') : tr('the sound for 7 days')));
    if (ctx.screens.all.size || assistants.ready(ctx).some((x) => link().accepts(ctx, x, 'recording'))) out.push(tr('The screen is recorded only while the button beside the camera shows a red dot. The video stays here until you send or delete it, and is deleted once it was answered.'));
    return out;
  }

  function caps() {
    const out = {};
    for (const [k, c] of Object.entries(platform.caps())) out[k] = { ok: c.ok, how: c.how, why: c.why, fix: c.fix ? c.fix.label : '' };
    return out;
  }
  let machine = null;

  const methods = {
    state() {
      machine = caps();
      const words = profile.words(), topics = profile.topics(), t = templates.all().length, up = updater() ? updater().state() : null;
      const all = [BUILT_IN, 0, 1].map(assistant), ready = all.find((a) => a.a >= 0 && a.ready), { cloud } = ctx;
      return {
        version: ctx.version,
        appName: ctx.flavor.name,
        beta: ctx.flavor.beta,
        mac: platform.platform === 'darwin',
        computer: platform.computer,
        system: platform.system,
        systemVoice: platform.platform === 'darwin' ? tr("The Mac's voice") : tr("The computer's voice"),
        sourceUrl: SOURCE_URL,
        update: up,
        previous: up && up.previous ? up.previous.version : '',
        onboarded: prefs.get('onboarded', false) === true,
        tray: call('tray') === true,
        keys: { own: hasKey(openrouter.KEY), openrouter: openrouter.ready(ctx), soniox: !!talkAccess.sonioxKey(ctx), vercel: !!talkAccess.vercelKey(ctx), anthropic: hasKey(anthropic.KEY) },
        cloud: { on: cloud.on(), signedIn: cloud.signedIn(), name: prefs.get('cloudName', ''), host: cloud.host(), credits: cloud.credits },
        blocked: blocked(),
        facts: facts(),
        caps: machine,
        permissions: platform.permissions(),
        shortcuts: shell.shortcuts(),
        labels: {
          live: talkAccess.title(talkAccess.which(ctx, false)),
          liveMissing: !cloud.on() && !talkAccess.hasKey(ctx, talkAccess.which(ctx, false)),
          backups: cloud.on() ? 0 : talkAccess.backups(ctx, false).length,
          speech: modelName(profile.fixedModel()),
          voice: currentVoice().name,
          refineModel: textModel.direct(vault) ? textModel.claude(prefs).name : textModel.modelName(prefs),
          refinePrompt: profile.refinePrompt() === textModel.DEFAULT_PROMPT ? tr('Default') : tr('Your own'),
          templates: t ? String(t) : '',
          words: words.length ? String(words.length) : '',
          about: topics.join(', '),
        },
        assistants: all,
        first: ready ? ready.name : '',
        robotImages: Array.from({ length: robots.IMAGES }, (_, i) => i),
        robotColors: robots.COLORS,
        languages: languages.ALL.map((l) => ({ code: l.code, name: l.name, english: l.english })),
        services: services(),
        sonioxAfter: require('../core/soniox-file').ready(ctx),
        sendWord: hub.sendWords()[0] || '',
        settings: {
          mine: hub.mine(),
          micDevice: prefs.get(MIC, ''),
          micLabel: prefs.get(MIC, '') ? prefs.get(MIC_LABEL, '') || tr('The one you chose') : '',
          sendWords: prefs.get(sendWord.SEND_WORDS, sendWord.DEFAULT_SEND),
          defaultSend: sendWord.DEFAULT_SEND,
          insertMethod: prefs.get('insertMethod', 'paste'),
          autoInsert: prefs.get('autoInsert', false) === true,
          retainAudio: prefs.get('retainAudio', true) !== false,
          windowLog: prefs.get('windowLog', false) === true,
          autostart: machine.autostart.ok && platform.autostart.get() === true,
        },
        telemetry: { on: ctx.telemetry.on(), line: ctx.telemetry.line() },
        everything: { waiting: ctx.everything.waiting(), line: ctx.everything.line(), to: ctx.everything.to() },
      };
    },

    // ---------------------------------------------------------------- recordings

    history(query = '', limit = 200) {
      const entries = history.all(), all = NoteList.group(entries), q = String(query || '').trim().toLowerCase();
      const found = NoteList.withCalls(q ? all.filter((n) => finds(n, q)) : all);
      const items = found.slice(0, Math.max(1, Number(limit) || 200)).map((x) => (x instanceof NoteList.Call ? callItem(x) : item(x)));
      costs.ask(ctx).then((news) => news && shell.push('history')).catch((e) => ctx.log('costs: ' + e.message));
      return { total: all.length, more: found.length - items.length, items, month: costs.month(ctx, entries) };
    },
    start: () => shell.start(),
    stop: () => shell.stop(),

    /** What the menu of an opened recording offers. */
    chatMenu(id) {
      const e = history.get(String(id));
      if (!e) return null;
      const chat = Hub.kept(e), page = chat ? [...chat.items].reverse().find((i) => i.handedTo >= 0 || (i.who === 'ASSISTANT' && i.number >= 0)) : null;
      const who = page ? (page.handedTo >= 0 ? page.handedTo : page.number) : -1, ready = assistants.ready(ctx);
      return {
        page: who >= 0 && ready.includes(who) ? link().open(ctx, who) || '' : '',
        who: who >= 0 ? assistants.name(ctx, who) : '',
        meeting: !!pageOf(e),
        sound: archive.get(String(id)) !== null,
        takesSound: ready.filter((a) => link().accepts(ctx, a, 'files')).map((a) => ({ a, name: assistants.name(ctx, a) })),
      };
    },
    async saveSound(id) {
      const soundFile = require('../core/sound-file'), made = await soundFile.make(ctx, String(id));
      try {
        const file = await shell.saveFile({ title: tr('Save the sound'), defaultPath: path.basename(made), filters: [{ name: 'FLAC', extensions: ['flac'] }] });
        if (!file) return null;
        await fs.promises.copyFile(made, file);
        return tr('Saved as %1$s', path.basename(file));
      } finally {
        soundFile.done(made);
      }
    },
    giveSound: (id, a) => hub.giveSound(String(id), Number(a)),
    /** The page an assistant kept for a meeting, before 2.0: opened with the network shut, as it was. */
    async openMeeting(id) {
      const file = pageOf(history.get(String(id)));
      if (!file) throw missing();
      const { closedOff } = require('../core/meeting-page');
      const out = path.join(ctx.files.meetingPages, '.open-' + path.basename(file));
      fs.writeFileSync(out, closedOff(fs.readFileSync(file, 'utf8')));
      const why = await require('electron').shell.openPath(out);
      if (why) throw new Error(why);
      return true;
    },
    deleteChat(id) {
      hub.delete(String(id));
      return true;
    },
    details(id) {
      const n = noteOf(id);
      if (!n) return null;
      const e = n.shown, own = first(n), kept = archive.get(n.id()) !== null, writing = writer().transcribing(ctx, n.id()), smarter = smarterModel(n);
      const no = !kept || writing ? '' : !smarter ? tr('This recording already used the most accurate model.') : hub.redoable(n.id()) ? '' : tr("It can't be written down as a whole again: it holds more than one part, person or message.");
      return {
        created: n.created(),
        recorded: e.duration() > 0 ? tr('%1$s recorded', clock(Math.round(e.duration() * 1000))) : '',
        input: str(e.json.input),
        ...costs.behind(ctx, n.versions, names, stepLine),
        versions: n.versions.slice().sort((a, b) => a.created() - b.created()).map((v) => ({ id: v.id(), model: modelName(v.model()), created: v.created(), shown: v.id() === e.id() })),
        sound: { kept: kept && !writing, line: writing ? tr('Writing it down…') : kept ? tr('Kept for 7 days.') : e.json.soundLeft ? tr("Not kept: there wasn't enough room for it.") : tr('Not kept any more.') },
        again: { ok: kept && !writing && !no, line: no || (kept && !writing ? modelName(str(smarter.id)) + ' · ' + estimate(smarter, e.duration()) + '. ' + tr('It replaces the text.') : '') },
        log: flow.details(own.json, stateOf(n).text, netLog.forNoteLines(netLog.read(), own.id()), app()),
        report: reportLabel(),
      };
    },
    writeAgain(id) {
      const n = noteOf(id);
      if (!n) throw missing();
      const smarter = smarterModel(n);
      if (!smarter) throw new Error(tr('This recording already used the most accurate model.'));
      hub.finalAgain(n.id(), str(smarter.id));
      return tr('Writing it down…');
    },
    /** Another version of a recording from before 2.0 is shown. */
    preferVersion(versionId) {
      const v = history.get(String(versionId));
      if (!v) throw missing();
      history.prefer(v);
      ctx.emit('notes', v.recordingId());
      return true;
    },
    deleteNoteAudio(id) {
      archive.delete(String(id));
      ctx.emit('notes', String(id));
      return true;
    },
    async sendReport(id) {
      const n = noteOf(id);
      if (!n) throw missing();
      const ready = assistants.ready(ctx), j = first(n).json, its = assistants.of(j), to = ready.includes(its) || !ready.length ? its : ready[0];
      if (!link().accepts(ctx, to, 'report')) throw new Error(tr("%1$s doesn't take reports.", assistants.name(ctx, to)));
      const why = str(j.transcribeFailed || j.finalFailed) || stateOf(n).text || tr('nothing the app noticed');
      // Kept until it is taken: without a network it goes later, by itself.
      const outbox = require('../core/outbox');
      outbox.askReport(ctx, tr('Recording %1$s', n.id().slice(0, 8)), why, to);
      await outbox.flush(ctx, outbox.ALL);
      return outbox.asked(ctx) ? tr("It can't be reached right now. The report goes by itself once it can.") : tr('Sent to %1$s.', assistants.name(ctx, to));
    },

    // ---------------------------------------------------------------- what the app did

    usage: (monthsAgo = 0) => {
      let entries;
      try {
        entries = history.all();
      } catch (e) {
        return { wrong: tr("Your history couldn't be read completely: %1$s", e.message) };
      }
      return { wrong: '', ...costs.usage(ctx, entries, Math.max(0, Math.trunc(Number(monthsAgo) || 0)), names) };
    },
    /** The latest 100, each with its steps. */
    activity() {
      return history.list(100, 0).map((e) => {
        const p = costs.price(ctx, [e]), steps = Array.isArray(e.json.steps) ? e.json.steps.filter((x) => x && typeof x === 'object') : [];
        const events = Array.isArray(e.json.log) ? e.json.log : [];
        return {
          id: e.id(),
          recordingId: e.recordingId(),
          created: e.created(),
          cost: p ? [p.paid, p.credit].filter(Boolean).join(' + ') : '',
          preview: short(e.text()) || tr('No text yet'),
          steps: [...steps.map(stepLine), ...(steps.length || events.length ? [] : [{ line: modelName(e.model()), failed: false }])],
        };
      });
    },
    networkLog: () => netLog.report(app(), netLog.read()).trim(),
    copyNetworkLog() {
      shell.copy(methods.networkLog());
      return tr('Copied. Paste it where you report the problem.');
    },
    copyAppLog() {
      let log = '';
      try {
        log = fs.readFileSync(ctx.files.log, 'utf8');
      } catch {
        /* Nothing noted yet. */
      }
      shell.copy(app() + '\n\n' + log.trim());
      return tr('Copied. Paste it where you report the problem.');
    },
    copyWindowLog() {
      shell.copy('Window log · ' + app() + '\n' + (ctx.windowLog.read().trim() || tr('(nothing noted yet)')));
      return tr('Copied. Paste it where you report the problem.');
    },

    // ---------------------------------------------------------------- services and keys

    /** Asked with it first: a key that isn't taken is never saved. picked: what is chosen with it, { method, id } of setLiveService or setLiveBackup. */
    async saveKey(service, key, picked) {
      const k = String(key || '').trim();
      if (!k) throw new Error(tr('Paste your key first'));
      let said = tr('Key saved');
      if (service === 'openrouter' || service === 'anthropic')
        try {
          await (service === 'openrouter' ? openrouter : anthropic).check(k);
        } catch (ex) {
          throw new Error(friendly(ex));
        }
      else if (service === 'soniox') await talkAccess.checkSoniox(k);
      else if (service === 'vercel') costs.vercelLeft(ctx, await talkAccess.vercelCredit(k));
      else throw new Error('not allowed');
      const main = talkAccess.which(ctx, false);
      vault.set({ openrouter: openrouter.KEY, anthropic: anthropic.KEY, soniox: talkAccess.SONIOX_KEY, vercel: talkAccess.VERCEL_KEY }[service], k);
      await flush();
      if (picked && picked.method === 'setLiveBackup') {
        this.setLiveService(main); // Without a choice it follows the keys: the one that writes now stays it.
        this.setLiveBackup(picked.id, true);
      } else if (picked) this.setLiveService(picked.id);
      if (service === 'vercel' && !(picked && picked.method === 'setLiveBackup')) {
        prefs.set(talkAccess.SERVICE, talkAccess.MAI);
        said = tr('Key saved. MAI writes down from your next recording on.');
      }
      ctx.emit('settings', service);
      return said;
    },
    async removeKey(service) {
      const name = { openrouter: openrouter.KEY, anthropic: anthropic.KEY, soniox: talkAccess.SONIOX_KEY, vercel: talkAccess.VERCEL_KEY }[service];
      if (!name) throw new Error('not allowed');
      vault.remove(name);
      await flush();
      if (service === 'vercel') {
        costs.forgetVercel(ctx);
        if (prefs.get(talkAccess.SERVICE, '') === talkAccess.MAI) prefs.remove(talkAccess.SERVICE);
      }
      ctx.emit('settings', service);
      return true;
    },
    async vercelCredit() {
      const left = await talkAccess.vercelCredit(talkAccess.vercelKey(ctx));
      costs.vercelLeft(ctx, left);
      return tr('Credit left at Vercel: %1$s', '$' + left.toFixed(2));
    },
    setLiveService(id) {
      if (!talkAccess.ALL.includes(id)) throw new Error('not allowed');
      prefs.set(talkAccess.SERVICE, id);
      return true;
    },
    /** Whether it takes over when the ones before it don't work. */
    setLiveBackup(id, on) {
      if (!talkAccess.ALL.includes(id)) throw new Error('not allowed');
      talkAccess.turn(prefs, id, on === true);
      return true;
    },
    /** It is tried one place earlier. */
    liveBackupUp(id) {
      if (!talkAccess.ALL.includes(id)) throw new Error('not allowed');
      talkAccess.up(ctx, id);
      return true;
    },

    /** how: "signup" { invite, name, password }, "login" { name, password } or "link" { code }; host: from a link. */
    async cloudIn(how, what) {
      if (!['signup', 'login', 'link'].includes(how)) throw new Error('not allowed');
      const { invite, code, name, password, host } = what || {};
      if (how !== 'link' && !String(name || '').trim()) throw new Error(tr('Enter a name.'));
      if (how !== 'link' && !password) throw new Error(tr('Enter a password.'));
      await ctx.cloud[how]({ invite, code, name, password, host });
      return tr('Signed in');
    },
    cloudAccount: () => ctx.cloud.account(),
    cloudUsage: (days) => ctx.cloud.usage(Math.min(366, Math.max(1, Math.trunc(Number(days) || 30)))),
    cloudDevices: () => ctx.cloud.devices(),
    cloudRemoveDevice: (id) => ctx.cloud.removeDevice(id),
    cloudLinkCode: () => ctx.cloud.linkCode(),
    async cloudOut() {
      const problem = await ctx.cloud.logout(), own = hasKey(openrouter.KEY);
      if (own) ctx.cloud.useKeys(); // It goes on with those, instead of standing still.
      await flush();
      return [problem ? tr("Signed out on %1$s. The cloud wasn't told: %2$s", platform.computer, problem) : tr('Signed out.'), own ? tr('Your own keys are used now.') : ''].filter(Boolean).join(' ');
    },
    async cloudDelete(password) {
      await ctx.cloud.deleteAccount(String(password || ''));
      ctx.cloud.useKeys();
      await flush();
      return tr('Your cloud account is deleted');
    },
    useCloud: () => ctx.cloud.useCloud(),
    useKeys: () => ctx.cloud.useKeys(),

    // ---------------------------------------------------------------- the assistants

    connectLink: (n, text) => said(async () => {
      notInCall(n);
      const before = link().host(ctx, Number(n));
      const name = await link().connect(ctx, Number(n), String(text || ''));
      if (before && before !== link().host(ctx, Number(n))) ctx.everything.forgetAssistant(Number(n));
      return tr('✓  Connected to %1$s.', name || assistants.name(ctx, Number(n)));
    }),
    /** Is it there, and does it take the key? */
    testLink: (n) => said(async () => {
      await link().test(ctx, Number(n));
      return tr('✓  Connected to %1$s.', assistants.name(ctx, Number(n)));
    }),
    forgetLink: (n) => said(async () => {
      notInCall(n);
      await link().forget(ctx, Number(n));
      ctx.everything.forgetAssistant(Number(n));
      await flush();
      ctx.telemetry.linkChanged();
      ctx.emit('settings', 'link');
      return tr('Forgotten.');
    }),
    withoutAssistant(n) {
      assistants.linkSettled(ctx, Number(n));
      ctx.emit('settings', 'link');
    },
    setAssistantName: (n, v) => assistants.setName(ctx, Number(n), String(v || '').slice(0, 40)),
    setRobot(a, image, color) {
      robots.set(ctx, Number(a), Math.trunc(Number(image)) || 0, Math.trunc(Number(color)) || 0);
      hub.changed();
      shell.push('history');
    },

    // ---------------------------------------------------------------- this computer

    /** One setting from the allowed list, checked. */
    setPref(key, value) {
      const settable = settingsFile.validators();
      if (key === 'talkMine') {
        if (!languages.known(value)) throw new Error('not allowed');
        prefs.set(key, value);
      } else if (!has(settable, key)) throw new Error('This setting cannot be changed here: ' + key);
      else prefs.set(key, settable[key](value));
      if (key === 'retainAudio') archive.prune();
      return true;
    },
    setShortcut(kind, accelerator) {
      return shell.setShortcut(String(kind), String(accelerator || ''));
    },
    suspendHotkeys: (on) => shell.suspendShortcuts(on === true),
    setMic(id, label) {
      prefs.set(MIC, String(id || ''));
      prefs.set(MIC_LABEL, String(label || ''));
      shell.useMicrophone(String(id || ''));
    },
    async micDevices() {
      const list = (await shell.microphones()) || [];
      return list.filter((d) => d && d.id !== undefined).map((d) => ({ id: String(d.id), label: str(d.label) }));
    },
    async systemVoices() {
      const list = (await shell.voices()) || [];
      return list.filter((v) => v && v.name).map((v) => ({ name: String(v.name), lang: str(v.lang) }));
    },
    setAutostart(on) {
      const r = platform.autostart.set(on === true);
      if (r && !r.ok) throw new Error(r.error);
      return true;
    },
    async fix(what) {
      const c = platform.caps()[what];
      if (!c || !c.fix) return false;
      const r = await c.fix.run();
      if (r && r.ok === false) throw new Error(r.error);
      return true;
    },
    async requestMicrophone() {
      await platform.askMicrophone();
      return platform.permissions();
    },
    async openPrivacySettings(kind) {
      const r = await platform.openSettings(['microphone', 'accessibility', 'notifications', 'shortcut', 'systemSound'].includes(kind) ? kind : 'microphone');
      if (r && r.ok === false) throw new Error(r.error);
      return true;
    },
    testInsert: (value) => shell.testInsert(String(value || '')),
    openExternal(url) {
      if (!/^(https?:|mailto:)/.test(String(url))) throw new Error('not a web address');
      shell.openExternal(String(url));
      return true;
    },
    copy(value) {
      shell.copy(str(value));
      return tr('Copied');
    },

    async checkUpdates() {
      if (!updater()) throw new Error(tr('Updates are not available in this build.'));
      return updater().check({ manual: true });
    },
    /** Downloads, checks and installs the new version, then the app restarts. */
    async installUpdate() {
      notRecording();
      if (!updater()) throw new Error(tr('Updates are not available in this build.'));
      return updater().install().catch((e) => {
        telemetry.problem('update', 'update', telemetry.error(e));
        throw e;
      });
    },
    async goBack() {
      notRecording();
      if (!updater() || !updater().goBack) throw new Error(tr('Updates are not available in this build.'));
      await updater().goBack();
      return tr('Going back…');
    },

    // ---------------------------------------------------------------- what you dictate

    templates() {
      return templates.all().map((t) => {
        const p = t.text.replace(/\n/g, ' ');
        return { id: t.id, name: t.name, preview: p.length > 80 ? p.substring(0, 80) + '…' : p };
      });
    },
    template(id) {
      return templates.get(String(id)) || null;
    },
    saveTemplate(id, name, value) {
      if (!String(name || '').trim() || !String(value || '').trim()) throw new Error(tr('Give the template a name and a text'));
      try {
        return templates.save(id ? String(id) : null, String(name), String(value));
      } catch {
        throw new Error(tr('Could not save the template'));
      }
    },
    deleteTemplate(id) {
      try {
        templates.delete(String(id));
      } catch {
        throw new Error(tr('Could not delete the template'));
      }
      return true;
    },
    templateMax() {
      return templatesLib.MAX_TEXT;
    },

    words() {
      return profile.words();
    },
    addWord(word) {
      profile.addWord(String(word || ''));
      return profile.words();
    },
    removeWord(word) {
      profile.removeWord(String(word || ''));
      return profile.words();
    },

    aboutYou() {
      return { topics: profileLib.TOPICS, selected: profile.topics(), about: profile.about() };
    },
    setTopics(list) {
      const allowed = Array.isArray(list) ? list.filter((t) => profileLib.TOPICS.includes(t)) : [];
      profile.setTopics(allowed);
      return profile.topics();
    },
    setAbout(value) {
      profile.setAbout(String(value || '').substring(0, 2000));
      return true;
    },

    refinePrompt() {
      return { prompt: profile.refinePrompt(), isDefault: profile.refinePrompt() === textModel.DEFAULT_PROMPT };
    },
    setRefinePrompt(value) {
      const t = String(value || '').substring(0, 4000);
      prefs.set('processingPrompt', t.trim() === textModel.DEFAULT_PROMPT ? '' : t);
      return true;
    },
    resetRefinePrompt() {
      prefs.remove('processingPrompt');
      return profile.refinePrompt();
    },

    // ---------------------------------------------------------------- models

    /** Speech models from models.json, searched and sorted ("recommended", "accuracy", "cost", "speed"). */
    speechModels(query = '', sort = 'recommended') {
      if (!catalog) return { priceDate: '—', selected: profile.fixedModel(), models: [], fallback: fallbackInfo() };
      const selected = profile.fixedModel();
      return {
        fallback: fallbackInfo(),
        priceDate: catalog.priceDate,
        selected,
        models: ModelRanking.filter(catalog.models.filter((m) => profileLib.offered().has(str(m.id))), String(query || ''), String(sort || 'recommended')).map((m) => ({
          id: str(m.id),
          name: ModelRanking.name(m),
          perMinute: perMinute(str(m.id)),
          meta:
            str(m.id).split('/')[0] +
            ' · ' +
            ModelRanking.languages(m) +
            '   ' +
            tr('words %1$s  speed %2$s', ModelRanking.dots(ModelRanking.accuracy(m)), ModelRanking.dots(ModelRanking.speed(m))),
        })),
      };
    },
    setSpeechModel(id) {
      if (!profileLib.offered().has(id)) throw new Error('not offered');
      prefs.set(profileLib.modelPref(), id);
      const m = catalog && catalog.find(id);
      return tr(appName() + ' now always uses %1$s', m ? ModelRanking.name(m) : id);
    },

    /** Text-to-speech choices (Voice.CHOICES) with their notes and prices. */
    voices() {
      const current = currentVoice().id;
      return {
        current,
        choices: voiceLib.CHOICES.map((c) => ({
          id: c.id,
          name: c.name,
          note: voiceNote(c) + (c.model ? ' · ' + c.model : ''),
          system: !c.model,
        })),
        macVoice: prefs.get(MAC_VOICE, ''),
      };
    },

    /** Refine's models: the Claude models on the Anthropic key, and OpenRouter's text models (loaded once). */
    async refineModels({ reload = false } = {}) {
      const direct = textModel.direct(vault);
      const inCloud = openrouter.inCloud();
      if (refineCatalogOf !== inCloud) refineCatalog = null; // The other one's list.
      refineCatalogOf = inCloud;
      const claudeSelected = textModel.claude(prefs).id;
      const out = {
        direct,
        claudeName: textModel.claude(prefs).name,
        openRouterName: textModel.modelName(prefs),
        selected: textModel.model(prefs),
        claude: anthropic.MODELS.map((c, i) => ({
          id: c.id,
          name: c.name,
          price: textModel.dollars(c.input) + ' / ' + textModel.dollars(c.output),
          meta: c.id + (i === 0 ? ' · ' + tr('default') : ''),
          selected: c.id === claudeSelected,
        })),
        openRouter: null,
        error: '',
      };
      if (!refineCatalog || reload) {
        try {
          refineCatalog = textModel.catalog(await openrouter.models());
        } catch (ex) {
          out.error = friendly(ex);
        }
      }
      if (refineCatalog)
        out.openRouter = refineCatalog.map((m) => ({
          id: str(m.id),
          name: str(m.name) || str(m.id),
          price: textModel.price(m),
          meta: str(m.id) + (str(m.id) === textModel.MODEL ? ' · ' + tr('default') : ''),
        }));
      return out;
    },
    setRefineModel(id, name) {
      const i = String(id || '').trim();
      if (!i || i.length > 200) throw new Error('no model');
      const inCloud = openrouter.inCloud();
      prefs.set(inCloud ? textModel.CLOUD_MODEL : textModel.PREF_MODEL, i);
      prefs.set(inCloud ? textModel.CLOUD_NAME : textModel.PREF_NAME, String(name || i).substring(0, 200));
      return tr('The built-in assistant now uses %1$s', String(name || i));
    },
    setClaudeModel(id) {
      const c = anthropic.claude(id);
      if (!c) throw new Error('no model');
      prefs.set(textModel.PREF_CLAUDE, c.id);
      return tr('The built-in assistant now uses %1$s', c.name);
    },

    // ---------------------------------------------------------------- data

    /** What isn't written down yet isn't in there: it stays. */
    deleteSavedAudio() {
      archive.deleteAll();
      ctx.emit('notes', '');
      return tr('The kept audio is deleted');
    },
    setTelemetry(on) {
      ctx.telemetry.turn(on === true);
      return ctx.telemetry.line();
    },
    everythingOffer: (to) => ctx.everything.offer(assistants.clamp(to)),
    /** Puts it together as it is now and sends it; without a network it waits and goes by itself. */
    async sendEverything({ to, calls = false, audio = false } = {}) {
      await ctx.everything.prepare({ to: assistants.clamp(to), calls: calls === true, audio: audio === true });
      return methods.retryEverything();
    },
    async retryEverything() {
      return (await ctx.everything.send(true)) === null ? tr('Sent to %1$s.', assistants.name(ctx, ctx.everything.to())) + ctx.everything.missing() : ctx.everything.line();
    },
    dropEverything() {
      ctx.everything.drop();
      return true;
    },

    /** Everything the app keeps lives on this computer; this removes all of it. */
    async deleteLocalData() {
      notRecording();
      if (hub.working()) throw new Error(tr('Something is still being written down or sent. Wait until it is done.'));
      const left = [];
      const go = (what, fn) => {
        try {
          fn();
        } catch (e) {
          left.push(what);
          ctx.log(`delete everything: ${what}: ${e.message}`);
        }
      };
      const empty = (dir) => fs.existsSync(dir) && fs.readdirSync(dir).forEach((n) => fs.rmSync(path.join(dir, n), { force: true, recursive: true }));
      const { files } = ctx;
      for (const a of [0, 1]) await Promise.resolve(link().forget(ctx, a)).catch((e) => ctx.log('delete everything: link: ' + e.message));
      go(tr('the sound'), () => archive.deleteAll());
      for (const f of [files.recording]) go(tr('the sound'), () => fs.rmSync(f, { force: true }));
      for (const d of [files.recordings, writer().recordings(ctx), files.callSounds, files.callRecordings]) go(tr('the sound'), () => empty(d));
      for (const d of [files.notes, files.transcripts, files.meetingPages]) go(tr('the history'), () => empty(d));
      go(tr('attachments'), () => attachments.deleteAll());
      go(tr('screen recordings'), () => [...ctx.screens.all.keys()].forEach((id) => ctx.screens.remove(id)));
      go(tr('screen recordings'), () => empty(files.screens));
      go(tr('keys'), () => (vault.names ? vault.names() : [openrouter.KEY, anthropic.KEY, talkAccess.SONIOX_KEY, talkAccess.VERCEL_KEY, cloudLib.TOKEN, 'assemblyaiKey', 'elevenlabsKey', 'templates', 'transcript', 'progress', 'linkKey', 'a2.linkKey']).forEach((k) => vault.remove(k)));
      for (const f of [files.handsFreeLog, files.netLog, files.windowLog, files.log, files.link, path.join(files.data, 'vault.json'), path.join(files.data, 'typing-consent.json'), path.join(files.data, 'vault-keychain-unmoved.json')]) go(tr('logs'), () => fs.rmSync(f, { force: true }));
      go(tr('technical data'), () => ctx.telemetry.clear(true));
      go(tr('technical data'), () => ctx.everything.forget());
      go(tr('settings'), () => fs.readdirSync(files.data).filter((n) => /\.json\.(last|broken)|-unreadable-\d+\.json$/.test(n)).forEach((n) => fs.rmSync(path.join(files.data, n), { force: true })));
      go(tr('settings'), () => Object.keys(prefs.all()).forEach((k) => prefs.remove(k)));
      hub.shown = '';
      hub.changed();
      await flush(); // Says so when they couldn't be deleted, never "deleted".
      ctx.emit('notes', '');
      if (left.length) throw new Error(tr("Not everything could be deleted. Left: %1$s", [...new Set(left)].join(', ')));
      return tr('Everything is deleted');
    },

    /** Every setting as a file (core/settings-file.js), for another Mac or a phone: no keys, link, notes or recordings. */
    async exportSettings() {
      const file = await shell.saveFile({
        title: tr('Export settings'),
        defaultPath: 'Dictate & Delegate settings.json',
        filters: [{ name: 'JSON', extensions: ['json'] }],
      });
      if (!file) return null;
      const data = settingsFile.build(prefs, ctx.version);
      // The beta's shortcuts (or none) say nothing about the app beside it.
      if (ctx.flavor && ctx.flavor.beta) for (const k of ['hotkey', 'callHotkey', 'insertHotkey']) delete data.prefs[k];
      // Only the user reads it: it holds templates and About you.
      fs.writeFileSync(file, JSON.stringify(data, null, 2) + '\n', { mode: 0o600 });
      fs.chmodSync(file, 0o600); // mode only applies to a new file, not one written over.
      ctx.log(`api: settings exported (${Object.keys(data.prefs).length} settings)`);
      return tr('Exported to %1$s', path.basename(file));
    },
    async importSettings() {
      const file = await shell.chooseFile({ title: tr('Import settings'), filters: [{ name: 'JSON', extensions: ['json'] }] });
      if (!file) return null;
      let raw;
      try {
        // Characters take up to four bytes; read() counts them.
        if (fs.statSync(file).size > 4 * settingsFile.MAX_LENGTH) throw new Error('too big');
        raw = fs.readFileSync(file, 'utf8');
      } catch (e) {
        ctx.log(`api: settings file not read (${(e && e.code) || (e && e.message)})`);
        if (e && e.code) throw new Error(tr("The file couldn't be read (%1$s).", e.code));
        throw new Error(tr("This file isn't a Dictate & Delegate settings file."));
      }
      const r = settingsFile.read(raw, prefs);
      // The beta leaves the shortcuts to the app beside it.
      if (ctx.flavor && ctx.flavor.beta) for (const k of ['hotkey', 'callHotkey', 'insertHotkey']) delete r.prefs[k];
      for (const [k, v] of Object.entries(r.prefs)) prefs.set(k, v);
      await flush();
      ctx.emit('settings', 'import');
      ctx.log(
        `api: settings imported (${r.count} settings, from ${r.from || 'an older version'})` +
          (r.skipped.length ? `; unexpected values: ${r.skipped.join(', ')}` : '') +
          (r.unknown.length ? `; not known here: ${r.unknown.join(', ')}` : '') +
          (r.hadKeys ? '; its keys were left out' : ''),
      );
      return [
        tr('Imported %1$d settings.', r.count),
        r.hadKeys ? tr('The keys in the file were left out: enter them by hand.') : '',
        r.skipped.length ? tr('Skipped, as they had unexpected values: %1$s.', r.skipped.join(', ')) : '',
      ]
        .filter(Boolean)
        .join(' ');
    },
  };

  /** What a click on an assistant's page came to: { ok, message }. */
  async function said(work) {
    try {
      return { ok: true, message: await work() };
    } catch (ex) {
      return { ok: false, message: (ex && ex.message) || String(ex) };
    }
  }

  function notInCall(n) {
    if (hub.now && !hub.now.stopped && hub.now.session.view().assistant === Number(n)) throw new Error(tr('You are recording for it right now. Stop first.'));
  }

  /** The page an assistant kept with a meeting (before 2.0), null without one. */
  function pageOf(e) {
    const of = e ? str(e.json.page) : '', file = path.join(ctx.files.meetingPages, of + '.html');
    return /^[\w-]+$/.test(of) && fs.existsSync(file) ? file : null;
  }

  return methods;
}

/** Wires the table to the window, and tells it what changes. */
function registerApi(ctx, shell) {
  const { ipcMain } = require('electron');
  const { PAGE } = require('./main-window');
  const bare = (url) => String(url || '').replace(/[?#].*$/, '');
  const methods = createMethods(ctx, shell);

  ipcMain.handle('api', async (event, method, ...args) => {
    // Only the app's own window: the small one and the sound's have their own channels.
    if (bare(event.senderFrame && event.senderFrame.url) !== PAGE) return { ok: false, error: 'not allowed' };
    if (typeof method !== 'string' || !has(methods, method)) return { ok: false, error: 'Unknown method: ' + method };
    try {
      return { ok: true, value: await methods[method](...args) };
    } catch (ex) {
      ctx.log(`api: ${method}: ${(ex && ex.stack) || ex}`);
      return { ok: false, error: (ex && ex.message) || String(ex) };
    }
  });

  // A burst of settings (an import, a cleared app) becomes one event.
  let timer = null;
  const changed = new Set();
  ctx.on('settings', (key) => {
    if (RUNTIME_PREFS.has(String(key))) return;
    changed.add(String(key));
    if (timer) return;
    timer = setTimeout(() => {
      timer = null;
      shell.push('settings', [...changed]);
      changed.clear();
    }, 80);
  });
  const updater = shell.updater();
  if (updater) updater.on('change', (s) => shell.push('update', s));
  return methods;
}

module.exports = { registerApi, createMethods, RUNTIME_PREFS };
