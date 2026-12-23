'use strict';
// Answers read from the assistant's own chat in bb, so nothing has to be installed for them: no skill, no ntfy. The same
// as ChatAnswers.java on Android. This file is the whole of what the app knows about how an answer comes back through bb;
// another agent system gets its own file with the same small surface:
//
//   dress(message, withNote)      how a message goes out, so its answer can be found again
//   locate(...) / read(...)       snippets for bb's MCP `read` tool: where to begin, what is new
//   new Answers(state, listener)  takes what was read; the listener gets say / insert / answered / broke
//
// A message of ours ends with "[request: <id>] [answer here]". What the agent writes in a turn that took such a message
// is its answer: in a call each text is spoken as soon as it's written, else the turn's texts become one notification
// when it ends. Turns that took none (another agent wrote to it) stay quiet, except for what's between <tell> and </tell>.
// Text to paste stands between <insert> and </insert>.

const MARK = '[answer here]';

/** What an agent without any rules of its own has to know; sent along now and then (NOTE_EVERY_MS), not every time. */
const NOTE =
  "(From Dictate & Delegate, the user's voice app: what's above was spoken and written down by a speech model. What you write in this chat is shown to them, so no other notification is needed. " +
  'If they ask for a text to use elsewhere, put exactly that text between <insert> and </insert>. If they should hear of something later, when no message of theirs is waiting for an answer, put it between <tell> and </tell>.)';
const CALL_NOTE =
  "(Hands-free call through Dictate & Delegate: messages tagged [hands-free] were spoken, and the user can't look at the screen. Everything you write in answer to them is read aloud as soon as you've written it, so no other notification is needed. " +
  'Write it the way you\'d say it: two or three short plain sentences, no markdown, lists, links or code. Before anything that takes longer, first write one sentence with what you can say already. ' +
  'If something for them comes up later, when no message of theirs is waiting for an answer, put it between <tell> and </tell>. ' +
  '[heard up to: "…"] and [not played: "…"] say what didn\'t reach them. This line needs no answer.)';
const NOTE_EVERY_MS = 2 * 3600_000;

const REQUEST = /\[request: ([\w-]+)\]\s*$/;

/** The message as it goes to the chat. A failure report or anything else without a request stays as it is. */
function dress(message, withNote) {
  if (message.startsWith('[hands-free call started]')) return '[hands-free call started]\n\n' + CALL_NOTE;
  const m = REQUEST.exec(message);
  if (!m) return message;
  const body = message.slice(0, m.index).trimEnd();
  return body + (withNote && !/\[hands-free\]$/.test(body) ? '\n\n' + NOTE : '') + `\n\n[request: ${m[1]}] ${MARK}`;
}

const js = JSON.stringify;

/**
 * Finds where the chat stood at a time (unix ms): bb's log can only be paged from the start, so it's searched, four
 * places at a time. Returns { lo, hi, done }: done, reading begins after hi; else call again with them (a busy bb is slow).
 */
const locate = (chat, since, lo = 0, hi = 0) => `
const until = Date.now() + 14000;
let lo = ${lo}, hi = ${hi};
const old = async (n) => { const e = (await bb.json(["thread","log",${js(chat)},"--format","json","--limit","1","--after-seq",String(n)]))[0]; return !!e && e.createdAt < ${since}; };
while ((!hi || hi - lo > 1) && Date.now() < until) {
  const at = hi ? [...new Set([1,2,3,4].map(i => lo + Math.floor((hi - lo) * i / 5)))].filter(n => n > lo && n < hi) : [1000,10000,100000,1000000].map(n => lo + n);
  if (!at.length) at.push(lo + 1);
  const is = await Promise.all(at.map(old));
  const k = is.indexOf(false);
  if (k < 0) lo = at[at.length - 1]; else { hi = at[k]; if (k) lo = at[k - 1]; }
}
return { lo, hi, done: !!hi && hi - lo <= 1 };`;

/**
 * What's new after a place in the chat. eager: an answer is awaited, so it looks every 1.5 s for waitS and returns with
 * the first text; else it waits waitS first and looks once.
 */
const read = (chat, after, waitS, eager) => `
const until = Date.now() + ${Math.round(waitS * 1000)}, out = [];
let last = ${after}, size = 0, more = false;
${eager ? '' : `if (${waitS} > 0) await bb.sleep(${Math.round(waitS * 1000)});`}
for (let pages = 0;;) {
  const all = await bb.json(["thread","log",${js(chat)},"--format","json","--limit","200","--after-seq",String(last)]);
  let stop = false;
  for (const e of all) {
    const d = e.data || {}, turn = (e.scope || {}).turnId, o = { seq: e.seq, at: e.createdAt, turn };
    if (e.type === "client/turn/requested") {
      const m = /\\[request: ([\\w-]+)\\] \\[answer here\\]\\s*$/.exec((d.input || []).map(i => i.text || "").filter(Boolean).join("\\n"));
      if (m) out.push({ ...o, t: "asked", req: d.requestId, id: m[1] });
    } else if (e.type === "turn/started") out.push({ ...o, t: "start" });
    else if (e.type === "turn/input/accepted") out.push({ ...o, t: "took", req: d.clientRequestId });
    else if (e.type === "item/completed" && (d.item || {}).type === "agentMessage" && (d.item.text || "").trim()) {
      const text = d.item.text.slice(0, 20000);
      out.push({ ...o, t: "text", text });
      size += text.length;
      stop = true;
    } else if (e.type === "turn/completed") { out.push({ ...o, t: "end", status: d.status, why: String((d.error || {}).message || "").slice(0, 300) }); stop = true; }
    last = e.seq;
    if (size > 25000) { more = true; break; }
  }
  if (more) break;
  if (all.length === 200) { if (++pages < 5) continue; more = true; break; }
  if (stop || ${!eager} || Date.now() > until) break;
  await bb.sleep(1500);
}
return { last, more, out };`;

/** An answer taken apart: the text without its marks, the texts to paste, and what's meant for later. */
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
 *   say(request, text, at)     a text just written ("" for one nobody asked for); true when a call took it
 *   insert(request, text)      text to paste
 *   answered(request, text)    the turn is over; what no call took, in one piece
 *   broke(request, why)        the turn broke off; the answer may still come when it goes on
 *   done(requests)             nothing is awaited for these any more
 */
class Answers {
  constructor(state, listener) {
    this.state = { asked: {}, turns: {}, carry: [], ...state };
    this.on = listener;
  }
  /** A turn of ours is running. */
  busy() {
    return Object.values(this.state.turns).some((t) => t.ids.length);
  }
  take(e) {
    const s = this.state;
    if (e.seq <= s.seq) return;
    s.seq = e.seq; // first, so that nothing is said twice after a crash
    if (e.t === 'asked') return void (s.asked[e.req] = e.id);
    if (e.t === 'start') return void this.turn(e.turn);
    if (e.t === 'took') {
      const id = s.asked[e.req];
      if (!id) return;
      delete s.asked[e.req];
      return void this.turn(e.turn).ids.push(id);
    }
    const t = this.turn(e.turn);
    const to = t.ids[t.ids.length - 1] || '';
    if (e.t === 'text') {
      const p = parse(e.text);
      for (const i of p.inserts) this.on.insert(to, i);
      for (const text of to ? [p.text] : p.tells) if (text && !this.on.say(to, text, e.at)) t.left.push(text);
      return;
    }
    if (e.t !== 'end') return;
    delete s.turns[e.turn];
    if (t.left.length) this.on.answered(to, t.left.join('\n\n'));
    if (e.status === 'failed' && t.ids.length) {
      s.carry = t.ids; // bb goes on with it in a new turn, which takes no message of its own
      this.on.broke(to, e.why || '');
    } else if (t.ids.length) this.on.done(t.ids);
  }
  turn(id) {
    const s = this.state;
    if (!s.turns[id]) {
      s.turns[id] = { ids: s.carry, left: [] };
      s.carry = [];
    }
    return s.turns[id];
  }
}

module.exports = { MARK, NOTE, CALL_NOTE, NOTE_EVERY_MS, dress, locate, read, parse, Answers };
