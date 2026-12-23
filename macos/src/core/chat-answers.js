'use strict';
// Answers read from the assistant's own chat in bb, so nothing has to be installed for them: no skill, no ntfy. The same
// as ChatAnswers.java on Android. This file is the whole of what the app knows about how an answer comes back through bb;
// another agent system gets its own file with the same small surface:
//
//   dress(message, withNote, …)    how a message goes out, so its answer can be found again
//   locate(...) / read(...)       snippets for bb's MCP `read` tool: where to begin, what is new
//   new Answers(state, listener)  takes what was read; the listener gets say / insert / answered / broke
//
// The app reads the chat only while the user is with it: in a call, to speak the answers, and after a dictation, for text
// to insert while the app or its panel is there. It never notifies: that's up to the user's own agent, or bb.
// A message ends with "[request: <id>]", and in a call with "[request: <id>] [answer here]": the app reads the answer aloud
// itself, so nothing else has to. What the agent writes in a turn that took a message is its answer, each text spoken as
// soon as it's written. Turns that took none of the app's (another agent wrote to it) stay quiet, except, in a call, for
// what's between <tell> and </tell>. Text to insert stands between <insert> and </insert>.

const { crc32 } = require('zlib');

const MARK = '[answer here]';

/** What an agent without any rules of its own has to know; sent along now and then (NOTE_EVERY_MS), not every time. */
const NOTE =
  "(From Dictate & Delegate, the user's voice app: what's above was spoken and written down by a speech model. " +
  'If they ask for a text to use elsewhere, put exactly that text between <insert> and </insert>: the app offers to insert it.)';
const CALL_NOTE =
  "(Hands-free call through Dictate & Delegate: messages tagged [hands-free] were spoken, and the user can't look at the screen. What you write in answer to one that ends with [answer here] is read aloud by the app as soon as you've written it, so no other notification is needed while the call is on. " +
  'Write it the way you\'d say it: two or three short plain sentences, no markdown, lists, links or code. Before anything that takes longer, first write one sentence with what you can say already. ' +
  'If something for them comes up during the call when no message of theirs is waiting for an answer, put it between <tell> and </tell>. ' +
  '[heard up to: "…"] and [not played: "…"] say what didn\'t reach them; [no answer heard yet: …] at the end of the call names messages whose answers they may not have heard. This line needs no answer.)';
const NOTE_EVERY_MS = 2 * 3600_000;

const REQUEST = /\[request: ([\w-]+)\]\s*$/;

/**
 * The message as it goes to the chat. Anything without a request (a failure report) stays as it is. withCallNote: the
 * chat didn't get this call's start, so the call's message explains itself (Android ends such a call instead).
 */
function dress(message, withNote, withCallNote = false) {
  if (message.startsWith('[hands-free call started]')) return '[hands-free call started]\n\n' + CALL_NOTE;
  // Words of the user that only go with the end are a message like any other: it gets an ID, the same one when tried again.
  // Nobody reads aloud any more then, so it has no mark. The app gives the ID itself (two calls can end with the same words).
  if (message.startsWith('[hands-free call ended]'))
    return !REQUEST.test(message) && message.includes('[my last words, not sent before the end:') ? `${message}\n\n[request: end${(crc32(message) >>> 0).toString(16)}]` : message;
  const m = REQUEST.exec(message);
  if (!m) return message;
  const body = message.slice(0, m.index).trimEnd();
  if (/^\[hands-free\]$/m.test(body)) return `${body}\n\n${withCallNote ? CALL_NOTE + '\n\n' : ''}[request: ${m[1]}] ${MARK}`;
  return withNote ? `${body}\n\n${NOTE}\n\n[request: ${m[1]}]` : message;
}

/** For the line that ends a call: the messages of the call whose answers the app hasn't read to their end. */
const unanswered = (ids) => (ids.length ? `\n\n[no answer heard yet: ${ids.join(', ')}]` : '');

const js = JSON.stringify;

/**
 * Finds where the chat stood at a time (unix ms): bb's log can only be paged from the start, so it's searched, four
 * places at a time. lo: an earlier place in this chat, if one is known. Returns { lo, hi, done }: done, reading begins
 * after lo (at most 150 events too early); else call again with them (a busy bb is slow).
 */
const locate = (chat, since, lo = 0, hi = 0) => `
const until = Date.now() + 14000;
let lo = ${lo}, hi = ${hi};
const old = async (n) => {
  const r = await bb.cli(["thread","log",${js(chat)},"--format","json","--limit","1","--after-seq",String(n),"--json"]);
  if (r.exitCode !== 0 && !r.truncated) throw new Error(String((r.json && r.json.error && r.json.error.message) || r.stderr || r.stdout || "bb exited with " + r.exitCode).slice(0, 300));
  const at = /"createdAt": ?(\\d+)/.exec(r.stdout); // It stands before the data, so also in one that was cut off.
  return !!at && +at[1] < ${since};
};
while ((!hi || hi - lo > 150) && Date.now() < until) {
  const at = hi ? [...new Set([1,2,3,4].map(i => lo + Math.floor((hi - lo) * i / 5)))].filter(n => n > lo && n < hi) : [1000,10000,100000,1000000].map(n => lo + n);
  const is = await Promise.all(at.map(old));
  const k = is.indexOf(false);
  if (k < 0) lo = at[at.length - 1]; else { hi = at[k]; if (k) lo = at[k - 1]; }
}
return { lo, hi, done: !!hi && hi - lo <= 150 };`;

/**
 * What's new after a place in the chat. eager: an answer is awaited, so it looks every 1.5 s for waitS and returns with
 * the first text; else it waits waitS first and looks once. bb cuts what a command prints at 512 KB and what a snippet
 * returns at 60,000 characters, and stops it after 25 s: so pages get smaller when one is too big (an event too big by
 * itself is skipped), and a long backlog comes in parts (more).
 */
const read = (chat, after, waitS, eager, wait = Math.round(waitS * 1000)) => `
const start = Date.now(), until = start + ${wait}, out = [];
let last = ${after}, size = 0, more = false, limit = 200;
${eager || !wait ? '' : `await bb.sleep(${wait});\n`}const add = (o) => {
  while (o.text && JSON.stringify(o).length > 40000) o.text = o.text.slice(0, Math.floor(o.text.length * 0.8));
  const n = JSON.stringify(o).length + 200;
  if (out.length && size + n > 45000) return false;
  size += n;
  return out.push(o);
};
for (;;) {
  const r = await bb.cli(["thread","log",${js(chat)},"--format","json","--limit",String(limit),"--after-seq",String(last),"--json"]), all = r.json;
  if (r.truncated) {
    if (limit === 1) last++; else limit = Math.max(1, Math.floor(limit / 5));
    if (Date.now() - start - ${eager ? 0 : wait} > 12000) { more = true; break; }
    continue;
  }
  if (!Array.isArray(all)) throw new Error(String((all && all.error && all.error.message) || r.stderr || r.stdout || "bb exited with " + r.exitCode).slice(0, 300));
  let stop = false;
  for (const e of all) {
    const d = e.data || {}, turn = (e.scope || {}).turnId, o = { seq: e.seq, at: e.createdAt, turn };
    let ok = true;
    if (e.type === "client/turn/requested") {
      const m = /\\[request: ([\\w-]+)\\](?: \\[answer here\\])?\\s*$/.exec((d.input || []).map(i => i.text || "").filter(Boolean).join("\\n"));
      if (m) ok = add({ ...o, t: "asked", req: d.requestId, id: m[1] });
    } else if (e.type === "turn/started") ok = add({ ...o, t: "start" });
    else if (e.type === "turn/input/accepted") ok = add({ ...o, t: "took", req: d.clientRequestId });
    else if (e.type === "item/completed" && (d.item || {}).type === "agentMessage" && (d.item.text || "").trim()) { ok = add({ ...o, t: "text", text: d.item.text }); stop = true; }
    else if (e.type === "turn/completed") { ok = add({ ...o, t: "end", status: d.status, why: String((d.error || {}).message || "").slice(0, 300) }); stop = true; }
    if (!ok) { more = true; break; }
    last = e.seq;
  }
  if (more) break;
  if (all.length === limit) { if (Date.now() - start - ${eager ? 0 : wait} < 12000) continue; more = true; break; }
  if (stop || ${!eager} || Date.now() > until) break;
  await bb.sleep(1500);
}
return { last, more, out };`;

/** An answer taken apart: the text without its marks, the texts to insert, and what's meant for the user in any case. */
function parse(text) {
  const inserts = [];
  const tells = [];
  const rest = text
    .replace(/<insert>([\s\S]*?)<\/insert>/g, (_, t) => (t.trim() && inserts.push(t.trim()), ''))
    .replace(/<tell>([\s\S]*?)<\/tell>/g, (_, t) => (t.trim() && tells.push(t.trim()), t))
    .replace(/\n{3,}/g, '\n\n')
    .trim();
  return { text: rest, inserts, tells };
}

/**
 * state: { chat, seq, asked, turns, carry }, plain JSON, kept by the app across restarts. listener:
 *   mine(request)              was it sent by this app? (left out: every one is)
 *   say(request, text, at)     a text just written ("" for one nobody asked for): a call speaks it, else it's let go
 *   insert(request, text, alone)  text to insert (several in one text come as one); alone: nothing to say came with it
 *   broke(request, why)        the turn broke off; the answer may still come when it goes on (said once per message)
 *   done(requests)             nothing is awaited for these any more
 */
class Answers {
  constructor(state, listener) {
    this.state = { asked: {}, turns: {}, carry: [], ...state };
    this.on = listener;
  }
  take(e) {
    const s = this.state;
    if (e.seq <= s.seq) return;
    s.seq = e.seq; // first, so that nothing is said twice after a crash
    if (e.t === 'asked') {
      if (!this.on.mine || this.on.mine(e.id)) s.asked[e.req] = e.id;
      return;
    }
    if (e.t === 'start') return void this.turn(e.turn);
    if (e.t === 'took') {
      const id = s.asked[e.req];
      if (!id) return;
      delete s.asked[e.req];
      return void this.turn(e.turn).ids.push(id);
    }
    const { ids } = this.turn(e.turn);
    const to = ids[ids.length - 1] || '';
    if (e.t === 'text') {
      const p = parse(e.text);
      if (to && p.inserts.length) this.on.insert(to, p.inserts.join('\n\n'), !p.text);
      for (const text of to ? [p.text] : p.tells) if (text) this.on.say(to, text, e.at);
      return;
    }
    if (e.t !== 'end') return;
    delete s.turns[e.turn];
    if (!ids.length) return;
    if (e.status === 'failed') {
      s.carry = ids; // bb goes on with it in a new turn, which takes no message of its own
      if (s.broke !== to) {
        s.broke = to;
        this.on.broke(to, e.why || '');
      }
    } else this.on.done(ids);
  }
  turn(id) {
    const s = this.state;
    if (!s.turns[id]) {
      s.turns[id] = { ids: s.carry };
      s.carry = [];
    }
    return s.turns[id];
  }
}

module.exports = { MARK, NOTE, CALL_NOTE, NOTE_EVERY_MS, dress, unanswered, locate, read, parse, Answers };
