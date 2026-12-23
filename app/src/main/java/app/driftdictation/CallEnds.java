package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The end of a call always reaches the assistant. Without it the assistant takes the call for going
 * on, and what it writes for the user reaches nobody. So a call is written down before its start
 * goes, and crossed out once its end was told. What is left (the app was killed in the call, or
 * there was no network after hanging up) goes with the outbox, as soon as bb can be reached, and
 * says "[told late: …]", so that what came up in between isn't taken for heard.
 */
final class CallEnds {
  private CallEnds() {}

  private static final String OPEN = "callOpen";
  private static final long[] AGAIN_MS = {60_000, 5 * 60_000, 15 * 60_000, 30 * 60_000};
  /** Your last words are in a note of their own then (CallLeftovers): not twice. */
  private static final Pattern LAST_WORDS = Pattern.compile("\\n\\n\\[my last words, not sent before the end:.*?\"\\]", Pattern.DOTALL);

  private static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  private static JSONObject open(Context c, int assistant) {
    try {
      return new JSONObject(prefs(c).getString(Assistants.key(assistant, OPEN), ""));
    } catch (JSONException none) {
      return null;
    }
  }

  private static void save(Context c, int assistant, JSONObject o) {
    prefs(c).edit().putString(Assistants.key(assistant, OPEN), o == null ? "" : o.toString()).commit();
  }

  /** Before a call's start goes: an end still owed for an earlier one goes first. */
  static synchronized void starting(Context c, int assistant, String chat, String call) {
    JSONObject earlier = open(c, assistant);
    if (earlier != null && owes(earlier)) send(c, assistant);
    try {
      // Not told even now: it waits behind this call, since told during it, it would end this one.
      save(c, assistant, new JSONObject().put("chat", chat).put("call", call).put("at", System.currentTimeMillis()).putOpt("before", open(c, assistant)));
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** The end was told, or the start never arrived: nothing is owed for this call. */
  static synchronized void settled(Context c, int assistant, String call) {
    JSONObject o = open(c, assistant);
    if (o == null) return;
    if (o.optString("call").equals(call)) done(c, assistant, o);
    else if (o.has("before") && o.optJSONObject("before").optString("call").equals(call)) {
      o.remove("before"); // Told while the next call began.
      save(c, assistant, o);
    }
  }

  /** Nothing is owed for this call; an earlier one whose end still waits is next. */
  private static void done(Context c, int assistant, JSONObject o) {
    JSONObject before = o.optJSONObject("before");
    save(c, assistant, before);
    if (before != null) Outbox.schedule(c, 5_000);
  }

  /** The end couldn't be told now: the outbox goes on trying. */
  static synchronized void owed(Context c, int assistant, String call, String end, long hungUp) {
    JSONObject o = open(c, assistant);
    if (o == null) return;
    JSONObject of = o.optString("call").equals(call) ? o : o.optJSONObject("before"); // The next call may have started.
    if (of == null || !of.optString("call").equals(call)) return;
    try {
      of.put("end", withoutLastWords(end) + "\n\n[told late: the call ended at " + java.time.Instant.ofEpochSecond(hungUp / 1000) + "]").put("next", System.currentTimeMillis() + AGAIN_MS[0]);
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    save(c, assistant, o);
    Outbox.schedule(c, AGAIN_MS[0]);
  }

  static String withoutLastWords(String end) {
    return LAST_WORDS.matcher(end).replaceAll("").replaceAll("\\n\\n\\[request: end[0-9a-f]+\\]$", "");
  }

  /** Hanging up couldn't tell the end, or nothing of the app goes on with this call any more. */
  private static boolean owes(JSONObject o) {
    return o.has("end") || !CallLeftovers.live(o.optString("call"));
  }

  /** When the next end is due (unix ms), Long.MAX_VALUE without one. A call going on owes none yet. */
  static long next(Context c) {
    long next = Long.MAX_VALUE;
    for (int a = 0; a < Assistants.COUNT; a++) {
      JSONObject o = open(c, a);
      if (o != null && owes(o)) next = Math.min(next, o.optLong("next"));
    }
    return next;
  }

  /** Tells the ends that are due. */
  static synchronized void flush(Context c) {
    for (int a = 0; a < Assistants.COUNT; a++) {
      JSONObject o = open(c, a);
      if (o != null && owes(o) && o.optLong("next") <= System.currentTimeMillis()) send(c, a);
    }
  }

  private static void send(Context c, int assistant) {
    JSONObject o = open(c, assistant);
    String end = o.optString("end");
    if (end.isEmpty()) { // The app was killed in the call.
      List<String> unheard = new ArrayList<>(Answers.openSince(c, assistant, o.optLong("at")));
      end = HandsFree.CALL_ENDED + ChatAnswers.unanswered(unheard) + "\n\n[told late: the app was stopped during the call]";
    }
    try {
      new BbBridge(c, assistant).tell(o.getString("chat"), end, List.of());
      NetLog.event("a call's end, told late", "", "ok", "", "");
      done(c, assistant, o);
    } catch (Exception ex) {
      int tries = o.optInt("tries");
      NetLog.event("a call's end, told late", "", DictationService.friendly(ex), "", "");
      try {
        save(c, assistant, o.put("tries", tries + 1).put("next", System.currentTimeMillis() + AGAIN_MS[Math.min(tries, AGAIN_MS.length - 1)]));
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      }
    }
  }
}
