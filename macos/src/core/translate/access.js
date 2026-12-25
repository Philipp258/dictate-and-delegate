'use strict';
// Where a conversation's speech goes: Soniox with your own key, Scribe through OpenRouter with that
// key, or either through the cloud. And what their refusals mean in plain words.

const openrouter = require('../openrouter');
const { CloudError, codeOf } = require('../cloud');
const { Scribe } = require('./protocols');

/** The vault entry of the user's own Soniox key. */
const SONIOX_KEY = 'sonioxKey';
const SONIOX_URL = 'wss://stt-rt.soniox.com/transcribe-websocket';
const SCRIBE = 'elevenlabs/scribe-v3-live';

const has = (vault, name) => {
  try {
    return !!String(vault.get(name) || '').trim();
  } catch {
    return false;
  }
};

/** Which services a conversation can use now, the better one first. */
function services({ vault, cloud }) {
  if (cloud.on()) return cloud.signedIn() ? ['soniox', 'scribe'] : [];
  return [has(vault, SONIOX_KEY) && 'soniox', openrouter.hasKey(vault) && 'scribe'].filter(Boolean);
}

/** { url, headers } for a new live connection. kind: what it counts as in the cloud. */
function live({ vault, cloud, service, silenceMs = 1500, kind = 'translate' }) {
  if (service === 'soniox') {
    if (cloud.on()) return cloud.live('soniox', kind);
    if (!has(vault, SONIOX_KEY)) throw Object.assign(new Error('Add your Soniox key first.'), { fatal: true });
    return { url: process.env.DD_SONIOX_URL || SONIOX_URL, headers: { Authorization: 'Bearer ' + String(vault.get(SONIOX_KEY)).trim() } };
  }
  const q = new URLSearchParams({
    model: SCRIBE,
    audio_format: 'pcm_16000',
    commit_strategy: 'vad',
    vad_silence_threshold_secs: String(Scribe.pauseMs(silenceMs) / 1000),
    include_timestamps: 'true',
    include_language_detection: 'true',
  });
  if (cloud.on()) return cloud.live('openrouter', kind, '?' + q);
  if (!openrouter.hasKey(vault)) throw Object.assign(new Error('Add your OpenRouter key first.'), { fatal: true });
  return { url: openrouter.base().replace(/^http/, 'ws').replace(/\/api\/v1\/?$/, '') + '/api/alpha/realtime?' + q, headers: { Authorization: 'Bearer ' + openrouter.keyOf(vault) } };
}

/** A failed connection in plain words: { message, fatal (trying again changes nothing), code, said }. */
function explain(ex, { service, viaCloud }) {
  const said = String((ex && ex.message) || ex);
  const http = /^HTTP (\d+)[^:]*(?:: (.*))?$/s.exec(said);
  const code = (ex && ex.code && typeof ex.code === 'string' && !/^E[A-Z]/.test(ex.code) && ex.code) || (http && codeOf(http[2] || '')) || '';
  if (ex instanceof CloudError) return { message: ex.message, fatal: ex.fatal, code: ex.code, said: ex.said };
  if (viaCloud && code) {
    const e = new CloudError(code, said);
    return { message: e.message, fatal: e.fatal, code, said };
  }
  const status = (ex && ex.status) || (http ? Number(http[1]) : 0);
  const who = viaCloud ? 'The cloud' : service === 'soniox' ? 'Soniox' : 'OpenRouter';
  const out = (message, fatal) => ({ message, fatal, code: '', said });
  if (ex && ex.fatal && !status) return out(said, true);
  if (viaCloud && status === 401) return out(new CloudError('signed_out').message, true);
  if (status === 401 || status === 403) return out(`${who} doesn't accept your key. Check it in Settings → Models & providers.`, true);
  if (status === 402) return out(`Your ${who} credit is used up. Add credit there, then press Resume.`, true);
  if (status >= 400 && status < 500 && status !== 408 && status !== 429) return out(`${who} refused the connection (${said.slice(0, 160)}).`, true);
  if (status === 429) return out(`${who} is busy.`, false);
  if (status >= 500) return out(`${who} has a problem (HTTP ${status}).`, false);
  return out(`The connection to ${who === 'The cloud' ? 'the cloud' : who} was lost.`, false);
}

/** Asks Soniox whether a key works (free); throws a plain message when it doesn't. */
async function checkSoniox(key, fetchImpl = globalThis.fetch) {
  let r;
  try {
    r = await fetchImpl((process.env.DD_SONIOX_API || 'https://api.soniox.com') + '/v1/models', { headers: { Authorization: 'Bearer ' + key }, signal: AbortSignal.timeout(20_000) });
  } catch {
    throw new Error("Soniox can't be reached. Check your internet connection, then try again.");
  }
  if (r.status === 401 || r.status === 403) throw new Error("This key isn't valid. Check that you copied all of it.");
  if (!r.ok) throw new Error(`Soniox had a problem (HTTP ${r.status}). Try again.`);
}

module.exports = { services, live, explain, checkSoniox, SONIOX_KEY, SONIOX_URL };
