package app.driftdictation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Answers read from the assistant's own chat in bb, so nothing has to be installed for them: no
 * skill, no ntfy. The same as macos/src/core/chat-answers.js. This file is the whole of what the app
 * knows about how an answer comes back through bb; another agent system gets its own with the same
 * small surface: dress (how a message goes out, so its answer can be found again), locate and read
 * (snippets for bb's MCP read tool), take (what was read, to the listener).
 *
 * <p>The app reads the chat only while the user is with it: in a call, to speak the answers, and after a
 * dictation, for text to insert while the app or its panel is there. It never notifies: that's up to
 * the user's own agent, or bb. A message ends with "[request: ID]", and in a call with "[request: ID]
 * [answer here]": the app reads the answer aloud itself, so nothing else has to. What the agent
 * writes in a turn that took a message is its answer, each text spoken as soon as it's written. Turns
 * that took none of the app's (another agent wrote to it) stay quiet, except, in a call, for what's
 * between &lt;tell&gt; and &lt;/tell&gt;. Text to insert stands between &lt;insert&gt; and &lt;/insert&gt;.
 */
final class ChatAnswers {
  static final String MARK = "[answer here]";

  /** What an agent without any rules of its own has to know; sent along now and then (NOTE_EVERY_MS), not every time. */
  static final String NOTE =
      "(From Dictate & Delegate, the user's voice app: what's above was spoken and written down by a speech model. "
          + "If they ask for a text to use elsewhere, put exactly that text between <insert> and </insert>: the app offers to insert it.)";

  static final String CALL_NOTE =
      "(Hands-free call through Dictate & Delegate: messages tagged [hands-free] were spoken, and the user can't look at the screen. What you write in answer to one that ends with [answer here] is read aloud by the app as soon as you've written it, so no other notification is needed while the call is on. "
          + "Write it the way you'd say it: two or three short plain sentences, no markdown, lists, links or code. Before anything that takes longer, first write one sentence with what you can say already. "
          + "If something for them comes up during the call when no message of theirs is waiting for an answer, put it between <tell> and </tell>. "
          + "[heard up to: \"…\"] and [not played: \"…\"] say what didn't reach them; [no answer heard yet: …] at the end of the call names messages whose answers they may not have heard. This line needs no answer.)";

  static final long NOTE_EVERY_MS = 2 * 3600_000L;

  private static final Pattern REQUEST = Pattern.compile("\\[request: ([\\w-]+)\\]\\s*$");

  /** The message as it goes to the chat. Anything without a request (a failure report) stays as it is. */
  static String dress(String message, boolean withNote) {
    if (message.startsWith(HandsFree.CALL_STARTED)) return HandsFree.CALL_STARTED + "\n\n" + CALL_NOTE;
    // Words of the user that only go with the end are a message like any other: it gets an ID, the same one when tried again.
    // Nobody reads aloud any more then, so it has no mark. The app gives the ID itself (two calls can end with the same words).
    if (message.startsWith(HandsFree.CALL_ENDED))
      return !REQUEST.matcher(message).find() && message.contains("[my last words, not sent before the end:")
          ? message + "\n\n[request: end" + Integer.toHexString(message.hashCode()) + "]"
          : message;
    Matcher m = REQUEST.matcher(message);
    if (!m.find()) return message;
    String body = message.substring(0, m.start()).stripTrailing();
    if (body.lines().anyMatch(HandsFree.TAG::equals)) return body + "\n\n[request: " + m.group(1) + "] " + MARK;
    return withNote ? body + "\n\n" + NOTE + "\n\n[request: " + m.group(1) + "]" : message;
  }

  /** The end of an ID for a call's last words. */
  static String fresh() {
    return Long.toHexString(System.nanoTime() ^ new java.util.Random().nextLong()).substring(0, 8);
  }

  /** For the line that ends a call: the messages of the call whose answers the app hasn't read to their end. */
  static String unanswered(java.util.Collection<String> ids) {
    return ids.isEmpty() ? "" : "\n\n[no answer heard yet: " + String.join(", ", ids) + "]";
  }

  /**
   * Finds where the chat stood at a time (unix ms): bb's log can only be paged from the start, so
   * it's searched, four places at a time. lo: an earlier place in this chat, if one is known. Returns
   * {lo, hi, done}: done, reading begins after lo (at most 150 events too early); else call again
   * with them (a busy bb is slow).
   */
  static String locate(String chat, long since, long lo, long hi) {
    return "const until = Date.now() + 14000;\n"
        + "let lo = " + lo + ", hi = " + hi + ";\n"
        + "const old = async (n) => {\n"
        + "  const r = await bb.cli([\"thread\",\"log\"," + BbBridge.js(chat) + ",\"--format\",\"json\",\"--limit\",\"1\",\"--after-seq\",String(n),\"--json\"]);\n"
        + "  if (r.exitCode !== 0 && !r.truncated) throw new Error(String((r.json && r.json.error && r.json.error.message) || r.stderr || r.stdout || \"bb exited with \" + r.exitCode).slice(0, 300));\n"
        + "  const at = /\"createdAt\": ?(\\d+)/.exec(r.stdout); // It stands before the data, so also in one that was cut off.\n"
        + "  return !!at && +at[1] < " + since + ";\n"
        + "};\n"
        + "while ((!hi || hi - lo > 150) && Date.now() < until) {\n"
        + "  const at = hi ? [...new Set([1,2,3,4].map(i => lo + Math.floor((hi - lo) * i / 5)))].filter(n => n > lo && n < hi) : [1000,10000,100000,1000000].map(n => lo + n);\n"
        + "  const is = await Promise.all(at.map(old));\n"
        + "  const k = is.indexOf(false);\n"
        + "  if (k < 0) lo = at[at.length - 1]; else { hi = at[k]; if (k) lo = at[k - 1]; }\n"
        + "}\n"
        + "return { lo, hi, done: !!hi && hi - lo <= 150 };";
  }

  /**
   * What's new after a place in the chat. eager: an answer is awaited, so it looks every 1.5 s for
   * waitMs and returns with the first text; else it waits waitMs first and looks once. bb cuts what
   * a command prints at 512 KB and what a snippet returns at 60,000 characters, and stops it after
   * 25 s: so pages get smaller when one is too big (an event too big by itself is skipped), and a
   * long backlog comes in parts (more).
   */
  static String read(String chat, long after, int waitMs, boolean eager) {
    return "const start = Date.now(), until = start + " + waitMs + ", out = [];\n"
        + "let last = " + after + ", size = 0, more = false, limit = 200;\n"
        + (eager || waitMs <= 0 ? "" : "await bb.sleep(" + waitMs + ");\n") + "const add = (o) => {\n"
        + "  while (o.text && JSON.stringify(o).length > 40000) o.text = o.text.slice(0, Math.floor(o.text.length * 0.8));\n"
        + "  const n = JSON.stringify(o).length + 200;\n"
        + "  if (out.length && size + n > 45000) return false;\n"
        + "  size += n;\n"
        + "  return out.push(o);\n"
        + "};\n"
        + "for (;;) {\n"
        + "  const r = await bb.cli([\"thread\",\"log\"," + BbBridge.js(chat) + ",\"--format\",\"json\",\"--limit\",String(limit),\"--after-seq\",String(last),\"--json\"]), all = r.json;\n"
        + "  if (r.truncated) {\n"
        + "    if (limit === 1) last++; else limit = Math.max(1, Math.floor(limit / 5));\n"
        + "    if (Date.now() - start - " + (eager ? 0 : waitMs) + " > 12000) { more = true; break; }\n"
        + "    continue;\n"
        + "  }\n"
        + "  if (!Array.isArray(all)) throw new Error(String((all && all.error && all.error.message) || r.stderr || r.stdout || \"bb exited with \" + r.exitCode).slice(0, 300));\n"
        + "  let stop = false;\n"
        + "  for (const e of all) {\n"
        + "    const d = e.data || {}, turn = (e.scope || {}).turnId, o = { seq: e.seq, at: e.createdAt, turn };\n"
        + "    let ok = true;\n"
        + "    if (e.type === \"client/turn/requested\") {\n"
        + "      const m = /\\[request: ([\\w-]+)\\](?: \\[answer here\\])?\\s*$/.exec((d.input || []).map(i => i.text || \"\").filter(Boolean).join(\"\\n\"));\n"
        + "      if (m) ok = add({ ...o, t: \"asked\", req: d.requestId, id: m[1] });\n"
        + "    } else if (e.type === \"turn/started\") ok = add({ ...o, t: \"start\" });\n"
        + "    else if (e.type === \"turn/input/accepted\") ok = add({ ...o, t: \"took\", req: d.clientRequestId });\n"
        + "    else if (e.type === \"item/completed\" && (d.item || {}).type === \"agentMessage\" && (d.item.text || \"\").trim()) { ok = add({ ...o, t: \"text\", text: d.item.text }); stop = true; }\n"
        + "    else if (e.type === \"turn/completed\") { ok = add({ ...o, t: \"end\", status: d.status, why: String((d.error || {}).message || \"\").slice(0, 300) }); stop = true; }\n"
        + "    if (!ok) { more = true; break; }\n"
        + "    last = e.seq;\n"
        + "  }\n"
        + "  if (more) break;\n"
        + "  if (all.length === limit) { if (Date.now() - start - " + (eager ? 0 : waitMs) + " < 12000) continue; more = true; break; }\n"
        + "  if (stop || " + !eager + " || Date.now() > until) break;\n"
        + "  await bb.sleep(1500);\n"
        + "}\n"
        + "return { last, more, out };";
  }

  /** An answer taken apart: the text without its marks, the texts to insert, and what's meant for the user in any case. */
  record Parts(String text, List<String> inserts, List<String> tells) {}

  static Parts parse(String text) {
    List<String> inserts = new ArrayList<>(), tells = new ArrayList<>();
    String rest = without(text, "insert", inserts, (all, inner) -> "");
    rest = without(rest, "tell", tells, (all, inner) -> inner);
    return new Parts(rest.replaceAll("\n{3,}", "\n\n").trim(), inserts, tells);
  }

  private static String without(String text, String tag, List<String> found, BiFunction<String, String, String> stays) {
    Matcher m = Pattern.compile("<" + tag + ">(.*?)</" + tag + ">", Pattern.DOTALL).matcher(text);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      if (!m.group(1).isBlank()) found.add(m.group(1).trim());
      m.appendReplacement(out, Matcher.quoteReplacement(stays.apply(m.group(), m.group(1))));
    }
    return m.appendTail(out).toString();
  }

  /** Markdown out, for the voice. */
  static String plain(String t) {
    String s = t.replaceAll("(?s)```.*?(```|$)", " ")
        .replaceAll("!?\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
        .replaceAll("(?m)^\\s*(?:[-*+]|#+|>)\\s+", "")
        .replaceAll("\\*\\*(\\S.*?)\\*\\*", "$1")
        .replaceAll("(?<![\\w*])\\*(\\S[^*\\n]*?)\\*(?![\\w*])", "$1")
        .replace("`", "")
        .trim();
    return s.isEmpty() ? t.trim() : s;
  }

  interface Listener {
    /** Was it sent by this app? */
    boolean mine(String request);

    /** A text just written, "" for one nobody asked for: a call speaks it, else it's let go. */
    void say(String request, String text, long at);

    /** Text to insert (several in one text come as one). alone: nothing to say came with it. */
    void insert(String request, String text, boolean alone);

    /** The turn broke off; the answer may still come when it goes on. Said once per message. */
    void broke(String request, String why);

    /** Nothing is awaited for these any more. */
    void done(List<String> requests);
  }

  /** {chat, seq, asked, turns, carry}: plain JSON, kept by the app across restarts. */
  final JSONObject state;
  private final Listener on;

  ChatAnswers(JSONObject state, Listener listener) throws JSONException {
    this.state = state;
    this.on = listener;
    for (String k : new String[] {"asked", "turns"}) if (state.optJSONObject(k) == null) state.put(k, new JSONObject());
    if (state.optJSONArray("carry") == null) state.put("carry", new JSONArray());
  }

  void take(JSONObject e) throws JSONException {
    if (e.getLong("seq") <= state.optLong("seq")) return;
    state.put("seq", e.getLong("seq"));
    JSONObject asked = state.getJSONObject("asked");
    String kind = e.getString("t"), turn = e.optString("turn");
    switch (kind) {
      case "asked" -> {
        if (on.mine(e.getString("id"))) asked.put(e.getString("req"), e.getString("id"));
      }
      case "start" -> turn(turn);
      case "took" -> {
        String id = asked.optString(e.optString("req"));
        if (id.isEmpty()) return;
        asked.remove(e.getString("req"));
        turn(turn).getJSONArray("ids").put(id);
      }
      case "text" -> {
        String to = last(turn(turn).getJSONArray("ids"));
        Parts p = parse(e.getString("text"));
        if (!to.isEmpty() && !p.inserts.isEmpty()) on.insert(to, String.join("\n\n", p.inserts), p.text.isEmpty());
        for (String text : to.isEmpty() ? p.tells : List.of(p.text))
          if (!text.isEmpty()) on.say(to, text, e.optLong("at"));
      }
      case "end" -> {
        JSONArray ids = turn(turn).getJSONArray("ids");
        state.getJSONObject("turns").remove(turn);
        if (ids.length() == 0) return;
        if (e.optString("status").equals("failed")) {
          state.put("carry", ids); // bb goes on with it in a new turn, which takes no message of its own.
          if (!state.optString("broke").equals(last(ids))) {
            state.put("broke", last(ids));
            on.broke(last(ids), e.optString("why"));
          }
        } else on.done(list(ids));
      }
      default -> {}
    }
  }

  private JSONObject turn(String id) throws JSONException {
    JSONObject turns = state.getJSONObject("turns");
    if (turns.optJSONObject(id) == null) {
      turns.put(id, new JSONObject().put("ids", state.getJSONArray("carry")));
      state.put("carry", new JSONArray());
    }
    return turns.getJSONObject(id);
  }

  private static String last(JSONArray a) {
    return a.length() == 0 ? "" : a.optString(a.length() - 1);
  }

  private static List<String> list(JSONArray a) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
    return out;
  }
}
