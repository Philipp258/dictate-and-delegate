package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Answers {
  private Answers() {}

  /** Prefs, per assistant: its place in the chat; which chat got the note when; what was sent and isn't answered yet. */
  static final String STATE = "answersState", NOTED = "answersNoted", AWAITED = "answersAwaited";

  /** What was sent longer ago isn't looked for any more: its answer is in the chat. */
  static final long AWAIT_MS = 2 * 3600_000;

  /** An answer is looked for closely this long after sending. */
  private static final long CLOSELY_MS = 10 * 60_000;

  /** Reading begins this much before now, for clocks that differ. */
  private static final long BACK_MS = 5 * 60_000;

  /** bb's read tool stops after 25 s, starting its commands included. */
  private static final int HOLD_MS = 17_000;

  /** A look that takes longer than this (it holds at most HOLD_MS): the call says that bb doesn't answer. */
  private static final int SLOW_MS = 35_000;
  private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
  private static final long[] AGAIN_MS = {2_000, 5_000, 10_000};

  /** A call's ear. */
  interface Ear {
    void say(String request, String text, long at);

    /** Answers can't be read right now, and why; "" once they can again. */
    void trouble(String why);

    /** Is it a message of this call? */
    boolean ours(String request);
  }

  /** The open panel, waiting for text to insert. */
  record Wanting(int assistant, String request, Consumer<String> found) {}

  private static final Reader[] readers = new Reader[Assistants.COUNT];
  private static final Ear[] ears = new Ear[Assistants.COUNT];
  private static volatile boolean visible;
  private static volatile Wanting panel;

  private static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  static boolean noteDue(SharedPreferences prefs, String key, String chat) {
    String[] last = prefs.getString(key, "").split(" ");
    return last.length < 2 || !last[0].equals(chat) || System.currentTimeMillis() - Long.parseLong(last[1]) > ChatAnswers.NOTE_EVERY_MS;
  }

  private static boolean on(Context c, int a) {
    BbBridge bb = new BbBridge(c, a);
    return bb.fromChat() && bb.connected() && !bb.chiefId().isEmpty();
  }

  // ------------------------------------------------------------------ what was sent (under this class's lock)

  private static JSONObject json(String s) {
    try {
      return new JSONObject(s);
    } catch (JSONException empty) {
      return new JSONObject();
    }
  }

  /** What was sent and isn't answered, request → when (unix ms), without what's too old. */
  private static synchronized JSONObject awaited(Context c, int a) {
    JSONObject all = json(prefs(c).getString(Assistants.key(a, AWAITED), "{}"));
    for (String id : ids(all)) if (System.currentTimeMillis() - all.optLong(id) > AWAIT_MS) all.remove(id);
    return all;
  }

  private static List<String> ids(JSONObject o) {
    List<String> out = new ArrayList<>();
    o.keys().forEachRemaining(out::add);
    return out;
  }

  /** The requests of this assistant that aren't answered to their end as far as the app has read. */
  static List<String> open(Context c, int assistant) {
    return ids(awaited(c, assistant));
  }

  /** Of those, the ones sent since then (unix ms). */
  static List<String> openSince(Context c, int assistant, long since) {
    JSONObject all = awaited(c, assistant);
    List<String> out = ids(all);
    out.removeIf(id -> all.optLong(id) < since);
    return out;
  }

  /** A message is about to go to the chat (asked before it goes: its answer can be quicker than bb's reply to the sending). */
  static synchronized void sending(Context c, int assistant, String request) {
    JSONObject all = awaited(c, assistant);
    if (all.length() == 0 && ears[assistant] == null) begin(c, assistant);
    try {
      prefs(c).edit().putString(Assistants.key(assistant, AWAITED), all.put(request, System.currentTimeMillis()).toString()).commit();
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
    reader(c, assistant).hurry();
  }

  private static synchronized void answered(Context c, int assistant, List<String> requests) {
    JSONObject all = awaited(c, assistant);
    requests.forEach(all::remove);
    prefs(c).edit().putString(Assistants.key(assistant, AWAITED), all.toString()).commit();
  }

  /** Reading starts at about now, searched from the last known place on. */
  private static synchronized void begin(Context c, int assistant) {
    String key = Assistants.key(assistant, STATE), chat = new BbBridge(c, assistant).chiefId();
    JSONObject old = json(prefs(c).getString(key, "{}"));
    prefs(c).edit().putString(key, fresh(chat, old.optString("chat").equals(chat) ? old.optLong("seq", old.optLong("lo")) : 0).toString()).commit();
  }

  private static JSONObject fresh(String chat, long lo) {
    try {
      return new JSONObject().put("chat", chat).put("since", System.currentTimeMillis() - BACK_MS).put("lo", lo);
    } catch (JSONException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  // ------------------------------------------------------------------ who listens

  /** A call of this assistant takes its answers (null: it's over). */
  static synchronized void ear(Context c, int assistant, Ear ear) {
    if (ear != null && awaited(c, assistant).length() == 0) begin(c, assistant);
    ears[assistant] = ear;
    if (ear != null) reader(c, assistant).hurry();
  }

  static boolean inCall(int assistant) {
    return ears[assistant] != null;
  }

  /** Is it a message of the call going on? One left from an earlier call isn't read aloud any more. */
  static boolean inCall(int assistant, String request) {
    Ear e = ears[assistant];
    return e != null && e.ours(request);
  }

  static void wanting(Context c, Wanting w) {
    panel = w;
    if (w != null) reader(c, w.assistant).hurry();
  }

  /** The app is on screen: a note still waiting for its text gets it. */
  static void visible(Context c, boolean yes) {
    visible = yes;
    if (yes) for (int a = 0; a < Assistants.COUNT; a++) if (on(c, a) && awaited(c, a).length() > 0) reader(c, a).hurry();
  }

  /** For Settings: "" when all is well, else why the last look failed. */
  static String problem(int assistant) {
    Reader r = readers[assistant];
    return r == null ? "" : r.problem;
  }

  // ------------------------------------------------------------------ reading

  private static synchronized Reader reader(Context c, int assistant) {
    Reader r = readers[assistant];
    if (r == null || !r.isAlive()) {
      r = readers[assistant] = new Reader(c.getApplicationContext(), assistant);
      r.start();
    }
    return r;
  }

  private static final class Reader extends Thread implements ChatAnswers.Listener {
    private final Context c;
    private final int assistant;
    private final String key;
    volatile String problem = "";
    private final Object lock = new Object();
    private boolean hurry;
    private int failures;

    Reader(Context c, int assistant) {
      super("answers-" + assistant);
      setDaemon(true);
      this.c = c;
      this.assistant = assistant;
      key = Assistants.key(assistant, STATE);
    }

    void hurry() {
      synchronized (lock) {
        hurry = true;
        lock.notifyAll();
      }
    }

    /** Waits (0: until hurried). */
    private void pause(long ms) throws InterruptedException {
      long until = SystemClock.elapsedRealtime() + ms;
      synchronized (lock) {
        for (long left = ms; !hurry && (ms == 0 || left > 0); left = until - SystemClock.elapsedRealtime()) lock.wait(ms == 0 ? 0 : left);
        hurry = false;
      }
    }

    @Override
    public void run() {
      NetLog.ONLY_FAILURES.set(true);
      try {
        while (true) {
          JSONObject open = awaited(c, assistant);
          long newest = 0;
          for (String id : ids(open)) newest = Math.max(newest, open.optLong(id));
          boolean call = ears[assistant] != null, closely = System.currentTimeMillis() - newest < CLOSELY_MS;
          Wanting w = panel;
          if (call && signedOut()) {
            problem = I18n.tr("bb no longer accepts this sign-in. Sign in again in Settings → bb.");
            trouble(problem);
            pause(5_000);
            continue;
          }
          if (!on(c, assistant) || !call && (open.length() == 0 || !visible && (w == null || w.assistant != assistant))) {
            problem = "";
            failures = 0;
            pause(0);
            continue;
          }
          Runnable slow = () -> {
            problem = I18n.tr("no answer in %1$d s", SLOW_MS / 1000);
            trouble(problem);
          };
          if (call) MAIN.postDelayed(slow, SLOW_MS);
          try {
            // In a call an awaited answer is looked for all the time, else every few seconds.
            boolean more = read(new BbBridge(c, assistant), call && closely);
            trouble("");
            failures = 0;
            problem = "";
            MAIN.removeCallbacks(slow);
            if (!more && !(call && closely)) pause(call ? 4_000 : closely ? 5_000 : 30_000);
          } catch (Exception ex) {
            MAIN.removeCallbacks(slow);
            if (ex instanceof InterruptedException stop) throw stop;
            problem = DictationService.friendly(ex);
            // Each time, not only once: a call may have started meanwhile. One failed look alone says nothing.
            if (++failures == 2) NetLog.event("answers: can't be read", "", problem, "", "");
            if (failures >= 2) trouble(problem);
            pause(AGAIN_MS[Math.min(failures, AGAIN_MS.length) - 1]);
          }
        }
      } catch (InterruptedException stop) {
        /* The process ends. */
      }
    }

    /** The sign-in is gone (bb refused to renew it): nothing can be read till there's a new one. */
    private boolean signedOut() {
      BbBridge bb = new BbBridge(c, assistant);
      return bb.fromChat() && !bb.chiefId().isEmpty() && !bb.connected();
    }

    private void trouble(String why) {
      Ear e = ears[assistant];
      if (e != null) e.trouble(why);
    }

    /** One look; true when there is more to read at once. */
    private boolean read(BbBridge bb, boolean eager) throws Exception {
      String chat = bb.chiefId();
      JSONObject state = json(prefs(c).getString(key, "{}"));
      if (!state.optString("chat").equals(chat) || !state.has("since")) {
        begin(c, assistant); // Another chat was picked.
        return true;
      }
      if (!state.has("seq")) {
        JSONObject r = bb.read(ChatAnswers.locate(chat, state.getLong("since"), state.optLong("lo"), state.optLong("hi")));
        state.put("lo", r.getLong("lo")).put("hi", r.getLong("hi"));
        if (r.optBoolean("done")) state.put("seq", r.getLong("lo"));
        save(state);
        return true;
      }
      JSONObject r = bb.read(ChatAnswers.read(chat, state.getLong("seq"), eager ? HOLD_MS : 0, eager));
      JSONArray out = r.getJSONArray("out");
      long last = r.getLong("last");
      if (last == state.getLong("seq")) return false;
      ChatAnswers answers = new ChatAnswers(state, this);
      for (int i = 0; i < out.length(); i++) {
        if (!current(state)) return true;
        answers.take(out.getJSONObject(i));
        if (!save(state)) return true;
      }
      state.put("seq", last);
      save(state);
      return r.optBoolean("more");
    }

    /** False: reading began anew, the chat was changed or the way switched meanwhile, so this state is void. */
    private boolean current(JSONObject state) {
      JSONObject now = json(prefs(c).getString(key, "{}"));
      return on(c, assistant) && now.optLong("since") == state.optLong("since") && new BbBridge(c, assistant).chiefId().equals(state.optString("chat"));
    }

    private boolean save(JSONObject state) {
      synchronized (Answers.class) {
        return current(state) && prefs(c).edit().putString(key, state.toString()).commit();
      }
    }

    @Override
    public boolean mine(String request) {
      return awaited(c, assistant).has(request);
    }

    @Override
    public void say(String request, String text, long at) {
      if (!request.isEmpty()) Telemetry.answered(request, at);
      Ear e = ears[assistant];
      if (e != null) e.say(request, ChatAnswers.plain(text), at);
    }

    @Override
    public void insert(String request, String text, boolean alone) {
      DictationService.keepReply(c, request, text);
      Ear e = ears[assistant];
      if (alone && e != null) e.say(request, I18n.tr("The text is ready, in your notes."), 0);
      Wanting w = panel;
      if (w != null && w.request.equals(request)) w.found.accept(text);
    }

    @Override
    public void broke(String request, String why) {
      Ear e = ears[assistant];
      if (e != null) e.say(request, I18n.tr("Your message isn't answered yet: the assistant was cut off.") + (why.isEmpty() ? "" : " " + why), 0);
    }

    @Override
    public void done(List<String> requests) {
      Answers.answered(c, assistant, requests);
    }
  }
}
