package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

final class Telemetry {
  private Telemetry() {}

  static final int KEEP = 1000, BATCH = 200;
  static final long KEEP_MS = 14L * 24 * 3600_000;

  static final long ALIVE_MS = 20 * 3600_000L;

  /** After so many deliveries failed in a row the chief hears of failures in the chat again. */
  static final int FAILING = 3;

  /** A batch's JSON at most: with its escapes it stays under bb's limit for a snippet. */
  static final int BATCH_CHARS = 60_000;

  /** The wait before a delivery: after an ordinary event, after a problem, while the app is busy. */
  static final long SOON_MS = 10 * 60_000, PROBLEM_MS = 2 * 60_000, BUSY_MS = 2 * 60_000;

  /** After a failed delivery (doubling, up to the last), and when this bb's Desk can't take it. */
  static final long RETRY_MS = 15 * 60_000, RETRY_MAX_MS = 6 * 3600_000L, UNSUPPORTED_MS = 24 * 3600_000L;

  // ------------------------------------------------------------------ events (unit-tested)

  /** What a string may look like to go out. */
  private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("[A-Za-z0-9 ._:/~+-]{1,80}");

  /** A string as a code: punctuation of the app's own failure names smoothed, else "other". */
  static String code(String s) {
    if (s == null || s.isEmpty()) return "";
    String t = s.replaceAll("[(),]", " ").replaceAll(" +", " ").trim();
    return CODE.matcher(t).matches() ? t : "other";
  }

  static String net(String described) {
    String d = described == null ? "" : described;
    int arrow = d.lastIndexOf("→ ");
    if (arrow >= 0) d = d.substring(arrow + 2);
    for (String kind : new String[] {"wifi", "mobile", "ethernet", "vpn"}) if (d.startsWith(kind)) return kind;
    return d.startsWith("offline") ? "none" : "other";
  }

  /** A request's name here from the network log's ("OpenRouter transcribe x/y" → "transcribe"); null: left out. */
  static String what(String logged) {
    // Its own deliveries would never end; the second assistant's bb is nobody's business here.
    // Signing in and out isn't named by assistant, and he watches it anyway.
    if (logged.startsWith("bb telemetry") || logged.startsWith("bb2 ") || logged.startsWith("bb sign-")) return null;
    if (logged.startsWith("OpenRouter transcribe")) return "transcribe";
    if (logged.startsWith("OpenRouter chat") || logged.startsWith("Anthropic")) return "refine";
    if (logged.startsWith("Jev")) return "jev";
    if (logged.startsWith("TTS")) return "tts";
    if (logged.startsWith("live transcription")) return "live connect";
    if (logged.startsWith("bb tell")) return "bb tell";
    if (logged.startsWith("bb token")) return "bb token";
    if (logged.startsWith("bb ")) return "bb read";
    if (logged.startsWith("ntfy")) return "ntfy";
    if (logged.startsWith("update")) return "update";
    return "other";
  }

  /** The model at the end of a logged name; "" without one. */
  static String model(String logged) {
    String last = logged.substring(logged.lastIndexOf(' ') + 1);
    return last.contains("/") ? code(last) : "";
  }

  /** What went wrong, from the exception alone: the HTTP status, the kind of break, or where the app said no. */
  static String error(Throwable ex) {
    if (ex == null) return "";
    for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof OpenRouter.Busy b) return "HTTP " + b.status;
      if (t instanceof OpenRouter.Refused r) return "HTTP " + r.status;
      if (t instanceof Mcp.McpException m && m.status > 0) return "HTTP " + m.status;
    }
    String kind = NetLog.classify(ex);
    if (!kind.startsWith("app error")) return code(kind);
    return code(ex.getClass().getSimpleName() + at(ex));
  }

  /** " at DictationService:1842": the app's own line it came from, "" for none. */
  private static String at(Throwable ex) {
    for (StackTraceElement e : ex.getStackTrace())
      if (e.getClassName().startsWith("app.driftdictation.")) {
        String c = e.getClassName().substring("app.driftdictation.".length()).replaceAll("\\$.*", "");
        return " at " + c + ":" + e.getLineNumber();
      }
    return "";
  }

  /** An event's fields; strings pass code(), and nulls and empty ones are left out. */
  static final class Event {
    final JSONObject json = new JSONObject();

    Event(String kind) {
      put("kind", kind);
    }

    Event put(String name, Object value) {
      if (value == null || value.equals("")) return this;
      try {
        json.put(name, value instanceof String s ? code(s) : value);
      } catch (org.json.JSONException ignored) {
        /* Never for these names and values. */
      }
      return this;
    }
  }

  /** The envelope for a batch, as a string. */
  static String envelope(JSONObject head, List<String> lines) throws Exception {
    String h = head.toString();
    return h.substring(0, h.length() - 1) + ",\"events\":[" + String.join(",", lines) + "]}";
  }

  /** The first lines that fit one delivery. */
  static List<String> batch(List<String> lines) {
    List<String> out = new ArrayList<>();
    int chars = 0;
    for (String l : lines) {
      if (out.size() == BATCH || !out.isEmpty() && chars + l.length() > BATCH_CHARS) break;
      out.add(l);
      chars += l.length() + 1;
    }
    return out;
  }

  /** Within the bounds at now: the newest KEEP, none older than KEEP_MS; one from "tomorrow" (a clock set back) stays. */
  static List<String> bounded(List<String> lines, long now) {
    List<String> out = new ArrayList<>();
    for (String l : lines) {
      try {
        if (now - new JSONObject(l).getLong("at") <= KEEP_MS) out.add(l);
      } catch (org.json.JSONException ignored) {
        /* A line cut off when the app was killed. */
      }
    }
    return out.size() <= KEEP ? out : new ArrayList<>(out.subList(out.size() - KEEP, out.size()));
  }

  // ------------------------------------------------------------------ on the phone

  private static final String PREFS = "telemetry", ON = "telemetryOn", DEVICE = "device", DROPPED = "dropped", LAST_OK = "lastOk", LAST_TRY = "lastTry",
      LAST_ERROR = "lastError", TRIES = "tries", UNSUPPORTED = "unsupported", DUE = "due", ALIVE = "alive", OPEN = "open", VERSION = "version";

  private static final Object LOCK = new Object();
  private static volatile Context app;
  private static int counter, appended;

  /** From App.onCreate: collects from now on, also a crash. */
  static void install(Context context) {
    app = context.getApplicationContext();
    if (prefs(app).getInt(VERSION, BuildConfig.VERSION_CODE) != BuildConfig.VERSION_CODE) settled("update", "update");
    prefs(app).edit().putInt(VERSION, BuildConfig.VERSION_CODE).apply();
    Thread.UncaughtExceptionHandler system = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, ex) -> {
          try {
            Throwable root = ex;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            problem("crash:" + System.currentTimeMillis(), "crash", code(root.getClass().getSimpleName() + at(root)));
          } catch (Throwable ignored) {
            /* The system's report comes in any case. */
          }
          if (system != null) system.uncaughtException(thread, ex);
        });
  }

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  static boolean on(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(ON, true);
  }

  static void turn(Context c, boolean on) {
    c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(ON, on).apply();
    if (!on) clear(c);
    else schedule(c, 5_000);
  }

  private static File file(Context c) {
    return new File(c.getFilesDir(), "telemetry.jsonl");
  }

  /** Delete local data, or switched off: nothing waits any more. */
  static void clear(Context c) {
    synchronized (LOCK) {
      file(c).delete();
      prefs(c).edit().remove(DROPPED).remove(LAST_ERROR).remove(TRIES).remove(OPEN).apply();
    }
    JobScheduler js = c.getSystemService(JobScheduler.class);
    if (js != null) js.cancel(JOB);
  }

  /** This installation's random name for Desk; not derived from the phone. */
  private static String device(Context c) {
    synchronized (LOCK) {
      String id = prefs(c).getString(DEVICE, "");
      if (id.isEmpty()) {
        id = java.util.UUID.randomUUID().toString();
        prefs(c).edit().putString(DEVICE, id).commit();
      }
      return id;
    }
  }

  /** Keeps an event (at: when it happened, unix ms) and makes sure it's delivered within waitMs. */
  static boolean add(Event e, long at, String network, long waitMs) {
    Context c = app;
    if (c == null || !on(c)) return false;
    boolean written = false;
    synchronized (LOCK) {
      e.put("id", device(c).substring(0, 8) + "-" + Long.toString(System.currentTimeMillis(), 36) + "-" + Integer.toString(++counter, 36) + Integer.toString((int) (Math.random() * 1296), 36));
      e.put("at", at).put("net", net(network));
      try {
        File f = file(c);
        // A line cut off by a kill mustn't swallow this one: each starts on a line of its own.
        Files.write(f.toPath(), ("\n" + e.json).getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        written = true;
        if (++appended % 50 == 0) {
          List<String> all = lines(f), kept = bounded(all, System.currentTimeMillis());
          if (kept.size() < all.size()) {
            prefs(c).edit().putInt(DROPPED, prefs(c).getInt(DROPPED, 0) + all.size() - kept.size()).apply();
            write(f, kept);
          }
        }
      } catch (IOException ignored) {
        /* No space: the app itself says so where it matters. */
      }
    }
    soon(c, waitMs);
    return written;
  }

  /** The events that wait, as they are: for Send everything. */
  static String read(Context c) {
    synchronized (LOCK) {
      try {
        return String.join("\n", lines(file(c)));
      } catch (IOException ex) {
        return "(couldn't be read: " + ex.getClass().getSimpleName() + ")";
      }
    }
  }

  private static List<String> lines(File f) throws IOException {
    List<String> out = new ArrayList<>();
    if (!f.exists()) return out;
    for (String l : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) if (!l.isBlank()) out.add(l);
    return out;
  }

  private static void write(File f, List<String> lines) throws IOException {
    File temp = new File(f.getPath() + ".tmp");
    Files.write(temp.toPath(), String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    Files.move(temp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /** Every request the network log writes comes here too (NetLog.Call.end), as numbers and codes. */
  static void request(
      String logged, String result, int status, boolean failed, long started, long ms, int retry, long up, long down, String network, String noteId, String request) {
    if (app == null) return;
    String what = what(logged);
    if (what == null) return;
    boolean ok = !failed && status >= 100 && status < 300;
    if (ok && (what.equals("ntfy") || what.equals("update") || what.equals("bb read"))) return; // noise
    if (what.equals("ntfy") && Assistants.connected(app).contains(1)) return; // Whose topic it was isn't known here.
    if (result.endsWith("closed by the app") || result.equals("cancelled")) return; // what he stopped is no failure
    Event e = new Event("request").put("what", what).put("model", model(logged)).put("result", ok ? "ok" : result).put("ms", ms);
    if (status > 0) e.put("status", status);
    if (retry > 0) e.put("retry", retry);
    if (up >= 0) e.put("up", up);
    if (down >= 0) e.put("down", down);
    e.put("flow", tag(noteId)).put("request", request);
    add(e, started, network, SOON_MS);
  }

  /** How a note is named here: the start of its random ID, as in the network log. */
  static String tag(String noteId) {
    return noteId == null ? "" : noteId.length() > 8 ? noteId.substring(0, 8) : noteId;
  }

  private static String network() {
    return app == null ? "" : NetState.describe(app);
  }

  /** A recording's way to text: ms from stop (or from Retry: again) to the text or the end. */
  static void dictation(String noteId, String model, String format, long audioMs, long ms, int parts, int tries, boolean again, String result, Throwable why) {
    if (app == null) return;
    Event e = new Event("dictation").put("flow", tag(noteId)).put("model", model).put("format", format).put("audioMs", audioMs).put("ms", ms)
        .put("parts", parts).put("tries", tries).put("result", result).put("error", error(why));
    if (again) e.put("again", true);
    add(e, System.currentTimeMillis(), network(), SOON_MS);
  }

  /** When bb took each request, for how long the answer takes; the last ones, of this process. */
  private static final Map<String, Long> ACCEPTED =
      java.util.Collections.synchronizedMap(
          new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
              return size() > 50;
            }
          });

  /**
   * A message to the chief: ms of this try (from the send to bb's yes or no), and waitMs, the wait
   * as the user felt it, from Stop to now across all tries. Only the first assistant's.
   */
  static void message(int assistant, String noteId, String request, long ms, long waitMs, int tries, boolean handsFree, Throwable why) {
    if (app == null || assistant != 0) return;
    if (why == null) ACCEPTED.put(request, System.currentTimeMillis());
    Event e = new Event("message").put("flow", tag(noteId)).put("request", request).put("ms", ms).put("tries", tries)
        .put("result", why == null ? "ok" : "failed").put("error", error(why));
    if (waitMs >= 0) e.put("waitMs", waitMs); // Below 0: the clock was set back.
    if (handsFree) e.put("handsFree", true);
    add(e, System.currentTimeMillis(), network(), SOON_MS);
  }

  /** The first message for a request came from ntfy (published there at, unix ms, whole seconds; 0 unknown). */
  static void answered(String request, long at) {
    Long since = request.isEmpty() ? null : ACCEPTED.remove(request);
    if (app == null || since == null) return;
    long now = System.currentTimeMillis();
    // Read late (a reconnect fetches what was missed): when it was sent counts, not when it got here.
    long came = at > 0 && now - at > 2_000 ? Math.max(since, at) : now;
    add(new Event("answer").put("request", request).put("ms", came - since), now, network(), SOON_MS);
  }

  static void call(int assistant, long ms, int turns, String ended, int reconnects, String liveModel) {
    if (app == null || assistant != 0) return;
    add(new Event("call").put("ms", ms).put("turns", turns).put("ended", ended).put("reconnects", reconnects).put("liveModel", liveModel), System.currentTimeMillis(), network(), SOON_MS);
  }

  static final Set<String> PROBLEMS = Set.of("recording", "message", "call", "live text", "voice", "skills", "update", "crash");

  /** Something went wrong that he'd want known; key names it (a random ID, never text) until settled(key). Whether it was kept for Desk. */
  static boolean problem(String key, String what, String error) {
    Context c = app;
    if (c == null || !on(c)) return false;
    long now = System.currentTimeMillis(), first = now;
    int count = 1;
    if (!what.equals("crash")) synchronized (LOCK) { // A crash is over once it happened: nothing settles it.
      try {
        // Kept across a restart: a retry tomorrow still closes the same problem.
        JSONObject open = new JSONObject(prefs(c).getString(OPEN, "{}"));
        JSONObject o = open.optJSONObject(key);
        if (o != null) {
          first = o.optLong("first", now);
          count = o.optInt("count") + 1;
        }
        open.put(key, new JSONObject().put("first", first).put("count", count));
        while (open.length() > 50) open.remove(oldest(open));
        prefs(c).edit().putString(OPEN, open.toString()).commit();
      } catch (org.json.JSONException ignored) {
        /* Then it counts from here. */
      }
    }
    return add(new Event("problem").put("key", key).put("what", PROBLEMS.contains(what) ? what : "other").put("error", error.isEmpty() ? "other" : error)
            .put("count", count).put("first", first).put("last", now), now, network(), PROBLEM_MS);
  }

  private static String oldest(JSONObject open) {
    String out = "";
    long least = Long.MAX_VALUE;
    for (java.util.Iterator<String> i = open.keys(); i.hasNext(); ) {
      String k = i.next();
      long first = open.optJSONObject(k) == null ? 0 : open.optJSONObject(k).optLong("first");
      if (first < least) {
        least = first;
        out = k;
      }
    }
    return out;
  }

  /** The problem with this key, if there was one, went through in the end. */
  static void settled(String key, String what) {
    settled(key, what, false);
  }

  /** The same; letGo: he threw it away instead (Don't send, discarded, deleted). */
  static void settled(String key, String what, boolean letGo) {
    Context c = app;
    if (c == null || !on(c)) return;
    long now = System.currentTimeMillis(), first;
    synchronized (LOCK) {
      try {
        JSONObject open = new JSONObject(prefs(c).getString(OPEN, "{}"));
        JSONObject o = open.optJSONObject(key);
        if (o == null) return;
        first = o.optLong("first");
        open.remove(key);
        prefs(c).edit().putString(OPEN, open.toString()).apply();
      } catch (org.json.JSONException ex) {
        return;
      }
    }
    add(new Event("problem").put("key", key).put("what", PROBLEMS.contains(what) ? what : "other").put("first", first).put("last", now).put("resolved", now).put("letGo", letGo ? Boolean.TRUE : null), now, network(), PROBLEM_MS);
  }

  /** The open problems whose key starts so. */
  static List<String> open(String prefix) {
    List<String> out = new ArrayList<>();
    if (app == null) return out;
    synchronized (LOCK) {
      try {
        for (java.util.Iterator<String> i = new JSONObject(prefs(app).getString(OPEN, "{}")).keys(); i.hasNext(); ) {
          String k = i.next();
          if (k.startsWith(prefix)) out.add(k);
        }
      } catch (org.json.JSONException ignored) {
        /* None known. */
      }
    }
    return out;
  }

  /**
   * Desk gets the problems, so the chief needn't be told in the chat as well: monitoring is on, a
   * delivery worked in the last days, Desk didn't say since that it can't, and no FAILING
   * deliveries in a row failed.
   */
  static boolean delivers(Context c) {
    SharedPreferences p = prefs(c);
    return on(c) && p.getLong(UNSUPPORTED, 0) == 0 && p.getInt(TRIES, 0) < FAILING && !p.getString(LAST_ERROR, "").equals("not connected") && System.currentTimeMillis() - p.getLong(LAST_OK, 0) < 3 * 24 * 3600_000L;
  }

  // ------------------------------------------------------------------ delivery

  /** What a delivery asks bb: Desk's intake, with what it answered or why it couldn't. */
  static String snippet(String envelope) {
    return "const r = await bb.cli([\"desk\",\"voice\",\"ingest\",\"--events\", "
        + BbBridge.js(envelope)
        + "]);\nreturn {code: r.exitCode, answer: r.json || null, error: r.exitCode === 0 ? \"\" : String(r.stderr || r.stdout || \"\").slice(0, 300)};";
  }

  /** This bb has no Desk, or one without the command. */
  static boolean unknownCommand(String error) {
    String e = error.toLowerCase(Locale.ROOT);
    return e.contains("unknown command") || e.contains("unknown option") || e.contains("no such command") || e.contains("not a bb command") || e.contains("is disabled") || e.contains("not enabled");
  }

  private static final Object DELIVERING = new Object();

  /** Delivers what waits, a batch at a time. Returns ms until the next try, or -1 when nothing waits. */
  static long deliver(Context c) {
    synchronized (DELIVERING) {
      if (!on(c)) return -1;
      if (DictationService.busy() || !DictationService.JOBS.isEmpty()) return BUSY_MS;
      long wait = callWait(c);
      if (wait > 0) return wait;
      alive(c);
      BbBridge bb = new BbBridge(c, 0);
      SharedPreferences p = prefs(c);
      if (!bb.connected()) {
        p.edit().putString(LAST_ERROR, "not connected").apply();
        return UNSUPPORTED_MS;
      }
      for (int round = 0; round < 10; round++) {
        List<String> lines;
        long read = System.currentTimeMillis();
        int dropped = p.getInt(DROPPED, 0);
        synchronized (LOCK) {
          try {
            lines = batch(bounded(lines(file(c)), System.currentTimeMillis()));
          } catch (IOException ex) {
            return RETRY_MS;
          }
        }
        if (lines.isEmpty()) {
          if (round > 0) Outbox.deskHas(c, read);
          return ALIVE_MS; // Once a day also when nothing happens: a silent app looks like a broken one.
        }
        p.edit().putLong(LAST_TRY, System.currentTimeMillis()).apply();
        String error;
        try {
          JSONObject head = new JSONObject().put("v", 1).put("device", device(c)).put("label", code(android.os.Build.MODEL)).put("platform", "android")
              .put("os", code(android.os.Build.VERSION.RELEASE)).put("app", code(BuildConfig.VERSION_NAME)).put("sentAt", System.currentTimeMillis()).put("dropped", dropped);
          JSONObject r = bb.telemetry(snippet(envelope(head, lines)));
          JSONObject answer = r.optJSONObject("answer");
          if (r.optInt("code", 1) == 0 && answer != null && answer.optBoolean("ok")) {
            delivered(c, lines, dropped);
            continue;
          }
          String said = r.optString("error");
          if (unknownCommand(said)) {
            p.edit().putLong(UNSUPPORTED, System.currentTimeMillis()).putString(LAST_ERROR, "unsupported").apply();
            return UNSUPPORTED_MS;
          }
          error = said.isEmpty() ? "bb gave no answer" : said;
        } catch (Exception ex) {
          error = DictationService.friendly(ex);
        }
        int tries = p.getInt(TRIES, 0) + 1;
        p.edit().putInt(TRIES, tries).putString(LAST_ERROR, error).apply();
        return Math.min(RETRY_MAX_MS, RETRY_MS << Math.min(tries - 1, 6));
      }
      return BUSY_MS; // A lot had piled up: on in a moment.
    }
  }

  /** Until the call going on is quiet, or a problem in what waits has waited long enough (CallWait); 0 without a call. */
  private static long callWait(Context c) {
    if (HandsFreeService.callWith() < 0) return 0;
    long problem = 0;
    synchronized (LOCK) {
      try {
        problem = oldestProblem(lines(file(c)));
      } catch (IOException ex) {
        /* Delivering finds out. */
      }
    }
    return HandsFreeService.wait(-1, problem, problem > 0 ? CallWait.PROBLEM_MS : Long.MAX_VALUE);
  }

  /** When the oldest problem in these events happened; 0 when there's none. */
  static long oldestProblem(List<String> lines) {
    long oldest = 0;
    for (String l : lines) {
      if (!l.contains("\"problem\"")) continue;
      try {
        JSONObject e = new JSONObject(l);
        long at = e.optLong("at");
        if (e.optString("kind").equals("problem") && at > 0 && (oldest == 0 || at < oldest)) oldest = at;
      } catch (org.json.JSONException ex) {
        /* A line cut off by a kill. */
      }
    }
    return oldest;
  }

  private static void delivered(Context c, List<String> gone, int dropped) throws IOException {
    synchronized (LOCK) {
      Set<String> out = new java.util.HashSet<>(gone);
      List<String> left = new ArrayList<>();
      for (String l : lines(file(c))) if (!out.contains(l)) left.add(l);
      write(file(c), left);
      SharedPreferences p = prefs(c);
      p.edit().putInt(DROPPED, Math.max(0, p.getInt(DROPPED, 0) - dropped)).putLong(LAST_OK, System.currentTimeMillis()).remove(LAST_ERROR).remove(TRIES).remove(UNSUPPORTED).apply();
    }
  }

  /** Once a day: the app is there, with what waits in it. A silent app would look like a healthy one. */
  private static void alive(Context c) {
    long now = System.currentTimeMillis();
    if (Math.abs(now - prefs(c).getLong(ALIVE, 0)) < ALIVE_MS) return;
    prefs(c).edit().putLong(ALIVE, now).apply();
    add(new Event("alive").put("waiting", DictationService.unfinished(c).size()).put("queued", Outbox.waitingCount(c)), now, network(), SOON_MS);
  }

  /** Settings → Data: how many events wait, when they last went, and why not. */
  static String line(Context c) {
    if (!on(c)) return tr("Off. Nothing technical is sent by itself.");
    int waiting;
    synchronized (LOCK) {
      try {
        waiting = lines(file(c)).size();
      } catch (IOException ex) {
        waiting = 0;
      }
    }
    SharedPreferences p = prefs(c);
    long ok = p.getLong(LAST_OK, 0);
    String last = ok == 0 ? tr("Nothing sent yet.") : tr("Last sent %1$s.", android.text.format.DateUtils.getRelativeTimeSpanString(ok));
    String error = p.getString(LAST_ERROR, "");
    String why =
        error.isEmpty() ? ""
            : error.equals("unsupported") ? tr("This bb has no Desk that takes it; tried again once a day.")
                : error.equals("not connected") ? tr("bb isn't connected.") : tr("The last try failed: %1$s", error);
    return (last + " " + tr("%1$d waiting.", waiting) + " " + why).trim();
  }

  static final int JOB = 4712;

  /** A delivery within wait ms, unless one is due sooner already. */
  static void soon(Context c, long wait) {
    JobScheduler js = c.getSystemService(JobScheduler.class);
    long now = System.currentTimeMillis(), due = prefs(c).getLong(DUE, 0);
    SharedPreferences p = prefs(c);
    // While deliveries fail or can't be taken, new events don't bring the next try forward.
    if (js != null && js.getPendingJob(JOB) != null && (due <= now + wait || p.contains(LAST_ERROR) && !p.getString(LAST_ERROR, "").equals("not connected"))) return;
    schedule(c, wait);
  }

  /** bb is connected again: what waited for that goes now. */
  static void connected(Context c) {
    String error = prefs(c).getString(LAST_ERROR, "");
    if (on(c) && (error.equals("not connected") || error.equals("unsupported"))) { // Maybe another bb, or a newer Desk.
      prefs(c).edit().remove(LAST_ERROR).remove(UNSUPPORTED).apply();
      schedule(c, 5_000);
    }
  }

  /** Once there's a network; survives restarts. */
  static void schedule(Context c, long wait) {
    try {
      JobScheduler js = c.getSystemService(JobScheduler.class);
      if (js == null) return;
      prefs(c).edit().putLong(DUE, System.currentTimeMillis() + wait).apply();
      js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, Job.class)).setMinimumLatency(wait).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build());
    } catch (RuntimeException ignored) {
      /* The next event tries again. */
    }
  }

  public static final class Job extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
      new Thread(
              () -> {
                long next = RETRY_MS;
                try {
                  next = deliver(getApplicationContext());
                } finally {
                  jobFinished(params, false);
                  if (next >= 0) schedule(getApplicationContext(), next);
                }
              },
              "telemetry")
          .start();
      return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
      return true; // The network went: again later. What Desk took already it knows by its IDs.
    }
  }
}
