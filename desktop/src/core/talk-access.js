'use strict';
// Port of TalkAccess.java. What a recording's live text comes from: Soniox, Inworld,
// ElevenLabs Scribe or MAI (live, or in pieces at each pause), with own keys or through the cloud, which one takes over when the chosen
// one doesn't work, and the text models that translate beside it.
//
// ctx is what main/context.js builds; used here: prefs, vault, cloud (none counts as off), fetch.

const { tr } = require('./util');
const netLog = require('./net-log');
const openrouter = require('./openrouter');
const cloudLib = require('./cloud');
const { Takeover } = require('./takeover');
const { SONIOX, SCRIBE, MAI, INWORLD, PIECES } = require('./live-speech');

/** The vault entry with the user's own Soniox key. */
const SONIOX_KEY = 'sonioxKey';
/** The vault entry with the user's own key for Vercel's AI Gateway, which MAI runs over. */
const VERCEL_KEY = 'vercelKey';
/** Setting: which live service; "" chooses by itself. */
const SERVICE = 'talkService',
  AUTO = '';
/**
 * Setting: which ones take over when that one doesn't work, in which order: "scribe,-inworld". A "-" is
 * switched off. What isn't named comes after them, in the order below, switched on.
 */
const BACKUP = 'talkBackup';

/**
 * The live services, in the order they are offered and take over; MAI last, as it costs the most. key: the vault entry it runs with; tells: it tells languages apart, which translating needs; cloud: the cloud has it too;
 * hour: about what an hour costs, in dollars, at the list prices of December 2026.
 */
const SERVICES = {
  [SONIOX]: { title: 'Soniox', key: SONIOX_KEY, tells: true, cloud: true, hour: '0.15' },
  [INWORLD]: { title: 'Inworld', key: openrouter.KEY, tells: false, cloud: false, hour: '0.10' },
  [SCRIBE]: { title: 'ElevenLabs Scribe', key: openrouter.KEY, tells: true, cloud: true, hour: '0.22' },
  // Not a live service: a request at each pause (pieces.js). Each holds the sound before it too, so an hour of speech is more than an hour of sound.
  [PIECES]: { title: 'MAI at pauses', key: openrouter.KEY, tells: false, cloud: false, hour: '0.30' },
  [MAI]: { title: 'MAI', key: VERCEL_KEY, tells: false, cloud: false, hour: '0.54' },
};
const ALL = Object.keys(SERVICES);

// The environment points tests at fakes; read anew each time, so a test can start its own.
const sonioxUrl = () => process.env.DD_SONIOX_URL || 'wss://stt-rt.soniox.com/transcribe-websocket';
const maiUrl = () => process.env.DD_MAI_URL || 'wss://ai-gateway.vercel.sh/v4/ai/transcription-model';
const realtimeUrl = () => process.env.DD_SCRIBE_URL || 'wss://openrouter.ai/api/alpha/realtime';
const sonioxApi = () => process.env.DD_SONIOX_API || 'https://api.soniox.com';

const cloudOn = (ctx) => !!ctx.cloud && ctx.cloud.on();

function keyOf(ctx, name) {
  try {
    return String(ctx.vault.get(name) || '').trim();
  } catch (ex) {
    if (ctx.log) ctx.log(name + " can't be read: " + ex.message);
    return '';
  }
}

const sonioxKey = (ctx) => keyOf(ctx, SONIOX_KEY);
const vercelKey = (ctx) => keyOf(ctx, VERCEL_KEY);
const hasKey = (ctx, service) => !!keyOf(ctx, SERVICES[service].key);

/**
 * The one used now. By itself: Soniox in the cloud or with a key for it, else Scribe. The others only
 * when chosen and with an own key; those that don't tell languages leave translating to one that does.
 */
function which(ctx, translating) {
  const s = SERVICES[ctx.prefs.get(SERVICE, AUTO)];
  if (s && (s.cloud || !cloudOn(ctx)) && (s.tells || !translating)) return ctx.prefs.get(SERVICE, AUTO);
  return cloudOn(ctx) || sonioxKey(ctx) ? SONIOX : SCRIBE;
}

/** The setting, complete: [{ id, on }]. */
function order(prefs) {
  const out = [];
  for (const t of String(prefs.get(BACKUP, AUTO) || '').split(',')) {
    const id = t.replace(/^-/, '');
    if (ALL.includes(id) && !out.some((x) => x.id === id)) out.push({ id, on: t === id });
  }
  for (const id of ALL) if (!out.some((x) => x.id === id)) out.push({ id, on: true });
  return out;
}

const save = (prefs, all) => prefs.set(BACKUP, all.map((x) => (x.on ? '' : '-') + x.id).join(','));

/** Takes over from now on, or not. */
function turn(prefs, id, on) {
  save(prefs, order(prefs).map((x) => (x.id === id ? { id, on } : x)));
}

/** Tried before the one that is above it on the page: the chosen one and those without a key aren't in that list. */
function up(ctx, id) {
  const all = order(ctx.prefs),
    shown = all.filter((x) => x.id !== which(ctx, false) && hasKey(ctx, x.id)),
    at = shown.findIndex((x) => x.id === id);
  if (at < 1) return;
  all.splice(all.indexOf(shown[at]), 1);
  all.splice(all.indexOf(shown[at - 1]), 0, shown[at]);
  save(ctx.prefs, all);
}

/** The ones that take over when the chosen one doesn't work, in their order: all with a key that aren't switched off. Not in the cloud: it's all one account. */
function backups(ctx, translating) {
  if (cloudOn(ctx)) return [];
  const main = which(ctx, translating);
  return order(ctx.prefs)
    .filter((x) => x.on && x.id !== main && hasKey(ctx, x.id) && (SERVICES[x.id].tells || !translating))
    .map((x) => x.id);
}

const title = (service) => (service === PIECES ? tr('MAI at pauses') : SERVICES[service].title);

/** The chosen one leaves a recording in which other voices are expected (the computer's sound) to one that tells them apart. In pieces a line can hold half a minute of a conversation. */
const leavesVoices = (ctx) => which(ctx, false) === PIECES;

/** A service, and through what it runs. */
function name(ctx, s) {
  return title(s) + ' · ' + (cloudOn(ctx) ? tr('cloud') : s === MAI ? tr('your Vercel key') : tr('your key'));
}

/** The same, and the one that takes over. */
function names(ctx) {
  const b = backups(ctx, false).map(title).join(', ');
  const s = which(ctx, false);
  return (cloudOn(ctx) || hasKey(ctx, s) ? name(ctx, s) : title(s) + ' · ' + tr('needs a key for %1$s', { [SONIOX_KEY]: 'Soniox', [VERCEL_KEY]: 'Vercel', [openrouter.KEY]: 'OpenRouter' }[SERVICES[s].key])) + (b ? ' · ' + tr('otherwise %1$s', b) : '');
}

/** Why nothing can listen, "" when something can. */
function missing(ctx) {
  if (cloudOn(ctx)) return ctx.cloud.signedIn() ? '' : cloudLib.words('signed_out');
  const s = which(ctx, false);
  if (s === MAI) return vercelKey(ctx) ? '' : tr('MAI is chosen, but there is no key for Vercel. Add it in Settings → Models and keys.');
  if (s === SONIOX) return sonioxKey(ctx) ? '' : tr('Soniox is chosen, but there is no key for it. Add it in Settings → Models and keys.');
  if (openrouter.savedKey(ctx.vault)) return '';
  return sonioxKey(ctx) ? tr('%1$s is chosen, but there is no key for OpenRouter. Add it in Settings → Models and keys.', title(s)) : tr('Add a key for OpenRouter or Soniox first, or use the cloud (Settings → Models and keys).');
}

/** Text models are there: translating, the built-in assistant, reading aloud. */
const text = (ctx) => openrouter.ready(ctx);

/**
 * SpeechLine's service. kind: what it's for in the cloud's usage list; translating(): whether this recording is being
 * translated;
 * speech(service): made anew for each connection; used(service, dollars): what it costs, told as it
 * goes. When the chosen one doesn't work, the next one takes over (Takeover).
 */
function service(ctx, kind, translating, speech, used) {
  let now = null,
    cloud = cloudOn(ctx);
  const who = new Takeover((t) => [which(ctx, t), ...backups(ctx, t)], translating, (s) => SERVICES[s].key);
  return {
    speech() {
      if (cloud !== cloudOn(ctx)) {
        cloud = !cloud;
        who.fresh(); // It has other services and other keys.
      }
      return (now = speech(who.next()));
    },
    used,
    fresh: () => who.fresh(),
    instead: (code, detail, final, tries) => who.instead(code, detail, final, tries),
    writes: () => who.writes(),
    standIn: () => who.standIn(),
    refusals: () => who.refusals(),
    url() {
      const s = now.service(),
        query = now.query();
      if (s === PIECES) return ''; // Its opener makes the requests (hub.js).
      if (cloudOn(ctx)) return ctx.cloud.live(s === SONIOX ? 'soniox' : 'openrouter', kind, query).url;
      return s === SONIOX ? sonioxUrl() : (s === MAI ? maiUrl() : realtimeUrl()) + query;
    },
    headers() {
      if (cloudOn(ctx)) return ctx.cloud.headers(kind);
      const s = now.service();
      if (s === PIECES) return {};
      return { Authorization: 'Bearer ' + String(ctx.vault.get(SERVICES[s].key) || '').trim() };
    },
  };
}

/** TalkText's models, null without any. cost(dollars): told what each request cost, null when that wasn't said. */
function models(ctx, cost) {
  if (!text(ctx)) return null;
  const translate = openrouter.forKind(ctx, 'translate');
  return {
    async chat(body) {
      const r = await translate.once(body, 12_000);
      cost(openrouter.cost(r));
      return r;
    },
    pointless: (ex) => !!ex && (ex.keyRefused === true || (ex instanceof cloudLib.CloudError && ex.fatal)),
  };
}

/** Does Soniox take this key? Asked before it's saved. */
async function checkSoniox(key, options) {
  await ask('soniox key', 'Soniox', sonioxApi() + '/v1/models', key, options);
}

/** The credit left at Vercel in dollars; throws in words when it doesn't take this key or doesn't answer. */
async function vercelCredit(key, options) {
  const answer = await ask('vercel credit', 'Vercel', maiUrl().replace(/^ws/, 'http').replace(/(\/\/[^/]+)\/.*/, '$1') + '/v1/credits', key, options);
  let left = NaN;
  try {
    const { balance } = JSON.parse(answer);
    if (balance !== null && balance !== '') left = Number(balance);
  } catch {
    /* Said below. */
  }
  if (Number.isNaN(left)) throw new Error(tr("%1$s gave an answer the app doesn't understand.", 'Vercel'));
  return left;
}

async function ask(what, who, url, key, { fetch: f = globalThis.fetch } = {}) {
  let status, body;
  try {
    await netLog.request(what, 'GET', url, async (net) => {
      const r = await f(url, { headers: { Authorization: 'Bearer ' + key.trim() }, signal: AbortSignal.timeout(15_000) });
      net.status(r.status);
      status = r.status;
      body = await r.text();
    });
  } catch (ex) {
    throw new Error(tr("%1$s can't be reached. Check your internet connection, then try again.", who), { cause: ex });
  }
  if (status === 401 || status === 403) throw new Error(tr("This key isn't valid. Check that you copied all of it."));
  if (status >= 300) throw new Error(tr('%1$s answered with an error (HTTP %2$d). Try again in a moment.', who, status));
  return body;
}

module.exports = {
  SONIOX_KEY,
  VERCEL_KEY,
  SERVICE,
  AUTO,
  BACKUP,
  SERVICES,
  ALL,
  SONIOX,
  SCRIBE,
  MAI,
  INWORLD,
  PIECES,
  hasKey,
  sonioxKey,
  sonioxApi,
  vercelKey,
  which,
  order,
  backups,
  turn,
  up,
  title,
  leavesVoices,
  name,
  names,
  missing,
  text,
  service,
  models,
  checkSoniox,
  vercelCredit,
};
