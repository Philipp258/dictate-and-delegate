package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What hasn't reached its assistant yet, and what went wrong on the way. The notes' own state
 * (NoteFlow) says what's due: a note whose send failed is sent again by itself, further apart each
 * time (delayMs), also after the app restarts or the phone had no network (a job that needs a
 * network does it), but only while it's fresh (NoteFlow.AUTO_MS); after that it waits for the
 * user, who gets a notification. The same request ID goes each time, so it never arrives twice.
 *
 * <p>Failures (a note not sent, a call's message not sent, a recording not transcribed) are kept,
 * and once messages go again they go as one report, with the network log around them, to whoever
 * looks after it, so they can find out why. Send report does that at once.
 *
 * <p>Each note and failure remembers its assistant (Assistants): a queued note goes to the one it
 * was meant for, also days later, and its failure is reported there. A failure that belongs to none
 * (a recording) goes to the first assistant that is set up. One that can't be reached never holds
 * up the other's notes.
 */
final class Outbox {
  private Outbox() {}

  /** The failures kept for the next report, at most. */
  static final int FAILURES_MAX = 20;

  /** Network log lines in a report, at most, and how far before the first failure they start. */
  static final int LOG_LINES = 80;

  static final long LOG_BEFORE_MS = 2 * 60_000L;

  /** The wait before try number tries + 1: 15 s, 30 s, 1, 2, 5, 10 min, then every 15 min. */
  static long delayMs(int tries) {
    long[] steps = {15_000, 30_000, 60_000, 120_000, 300_000, 600_000};
    return tries <= 0 ? 0 : tries <= steps.length ? steps[tries - 1] : 900_000;
  }

  // ------------------------------------------------------------------ failures

  /**
   * Keeps a failure for the next report: one entry per key (a request, or "recording"), with when
   * it first and last failed, how often and the last reason. At most FAILURES_MAX, oldest out.
   */
  static JSONArray addFailure(JSONArray list, String key, String kind, String what, String why, long now) throws Exception {
    return addFailure(list, key, kind, what, why, NONE, now);
  }

  /** The same, for an assistant's note or call (NONE: it belongs to no assistant, like a recording). */
  static JSONArray addFailure(JSONArray list, String key, String kind, String what, String why, int assistant, long now) throws Exception {
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.getJSONObject(i);
      if (f.optString("key").equals(key) && !f.has("resolved")) {
        f.put("last", now).put("count", f.optInt("count", 1) + 1).put("why", why);
        return list;
      }
    }
    JSONObject f = new JSONObject().put("key", key).put("kind", kind).put("what", what).put("why", why).put("first", now).put("last", now).put("count", 1);
    if (assistant != NONE) f.put("assistant", assistant);
    list.put(f);
    while (list.length() > FAILURES_MAX) list.remove(0);
    return list;
  }

  /** The failure with this key worked in the end, at now (the report says so). */
  static void resolve(JSONArray list, String key, long now) throws Exception {
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.getJSONObject(i);
      if (f.optString("key").equals(key) && !f.has("resolved")) f.put("resolved", now);
    }
  }

  /** A failure that belongs to no assistant (a recording): it goes to the first that takes messages. */
  static final int NONE = -1;

  /**
   * The failures an assistant is told about: its own, and, when it's the first that can
   * get messages (first), those that belong to none.
   */
  static JSONArray forAssistant(JSONArray list, int assistant, int first) {
    JSONArray out = new JSONArray();
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.optJSONObject(i);
      int owner = f.has("assistant") ? f.optInt("assistant") : NONE;
      if (owner == assistant || owner == NONE && assistant == first) out.put(f);
    }
    return out;
  }

  /** The first failure's time in the list; now without one. */
  static long firstFailure(JSONArray list, long now) {
    long first = now;
    for (int i = 0; i < list.length(); i++) first = Math.min(first, list.optJSONObject(i).optLong("first", now));
    return first;
  }

  /**
   * The report: what failed and when, and the network log from shortly before the first failure
   * until now. Never keys, tokens or what was said.
   */
  static String report(String app, JSONArray failures, String log, long now, ZoneId zone) {
    DateTimeFormatter time = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(zone);
    DateTimeFormatter offset = DateTimeFormatter.ofPattern("xxx", Locale.ROOT).withZone(zone);
    StringBuilder s =
        new StringBuilder(app)
            .append(failures.length() == 1 ? ": something went wrong" : ": " + failures.length() + " things went wrong")
            .append(", and this report got through now.\n\nWhat failed (times ")
            .append(zone.getId())
            .append(", UTC")
            .append(offset.format(Instant.ofEpochMilli(now)))
            .append("):");
    for (int i = 0; i < failures.length(); i++) {
      JSONObject f = failures.optJSONObject(i);
      long first = f.optLong("first"), last = f.optLong("last", first);
      int count = f.optInt("count", 1);
      s.append("\n• ").append(f.optString("what")).append(": ");
      if (f.optString("kind").equals("asked")) s.append("Send report was tapped at ").append(time.format(Instant.ofEpochMilli(first)));
      else {
        s.append(count == 1 ? "failed at " : "failed " + count + "× from ").append(time.format(Instant.ofEpochMilli(first)));
        if (count > 1) s.append(" to ").append(time.format(Instant.ofEpochMilli(last)));
        if (f.has("resolved")) s.append(", went through at ").append(time.format(Instant.ofEpochMilli(f.optLong("resolved"))));
        else if (f.optString("kind").equals("chief")) s.append(", still queued");
      }
      String why = f.optString("why");
      if (!why.isEmpty()) s.append(f.optString("kind").equals("asked") ? ": " : ". Last error: ").append(why);
    }
    List<String> lines = excerpt(log, firstFailure(failures, now) - LOG_BEFORE_MS, LOG_LINES);
    s.append("\n\nNetwork log from ")
        .append(time.format(Instant.ofEpochMilli(firstFailure(failures, now) - LOG_BEFORE_MS)))
        .append(" (")
        .append(lines.size())
        .append(lines.size() == 1 ? " line" : " lines")
        .append("; when each request started, what, request, target, result, duration, retry, sizes, network):\n");
    s.append(lines.isEmpty() ? "(no entries)" : String.join("\n", lines));
    return s.toString();
  }

  /**
   * The log's lines from the time from on, the last max of them (each at most 1200 characters). A
   * line is stamped when its request started, so one still running at from counts too: a request
   * that hung for minutes before it failed was left out of the report.
   */
  static List<String> excerpt(String log, long from, int max) {
    List<String> out = new ArrayList<>();
    for (String line : log.split("\n")) {
      long t = NetLog.time(line);
      if (t < 0) continue;
      if (t < from && t + Math.max(0, NetLog.duration(line)) < from) continue;
      out.add(line.length() > 1200 ? line.substring(0, 1200) + "…" : line);
    }
    return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
  }

  // ------------------------------------------------------------------ on the phone

  private static final String PREFS = "outbox", FAILURES = "failures", REPORT_TRIES = "reportTries", REPORT_NEXT = "reportNext";

  private static final Object LOCK = new Object();

  private static SharedPreferences prefs(Context context) {
    return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  private static JSONArray failures(Context context) {
    try {
      return new JSONArray(prefs(context).getString(FAILURES, "[]"));
    } catch (Exception ex) {
      return new JSONArray();
    }
  }

  /** Keeps a failure for the next report (see addFailure), and makes sure a try is scheduled. */
  static void failure(Context context, String key, String kind, String what, String why) {
    failure(context, key, kind, what, why, null, NONE);
  }

  /**
   * The same, for an assistant's note or call: reported there. Where the app's technical data is
   * taken (Telemetry.delivers), the first assistant's failures and those of none show up in it: the
   * report waits (held) and is dropped once they arrived (delivered). When it isn't taken any more,
   * the report goes as before.
   */
  static void failure(Context context, String key, String kind, String what, String why, Throwable cause, int assistant) {
    boolean data = assistant <= 0 && Telemetry.problem(key, kind.equals("chief") ? "message" : kind, Telemetry.error(cause));
    synchronized (LOCK) {
      try {
        JSONArray list = addFailure(failures(context), key, kind, what, why, assistant, System.currentTimeMillis());
        for (int i = 0; i < list.length(); i++) {
          JSONObject f = list.getJSONObject(i);
          if (f.optString("key").equals(key) && !f.has("resolved")) f.put(DATA, data);
        }
        prefs(context).edit().putString(FAILURES, list.toString()).apply();
      } catch (Exception ignored) {
        /* The report is a help, not a must. */
      }
    }
    schedule(context, delayMs(1));
  }

  /** The failure with this key went through in the end. */
  static void resolved(Context context, String key) {
    Telemetry.settled(key, key.startsWith("chief:") ? "message" : key.startsWith("call:") ? "call" : "recording");
    synchronized (LOCK) {
      try {
        JSONArray list = failures(context);
        resolve(list, key, System.currentTimeMillis());
        prefs(context).edit().putString(FAILURES, list.toString()).apply();
      } catch (Exception ignored) {
        /* As above. */
      }
    }
  }

  /**
   * An assistant was removed: its notes still waiting aren't tried any more (they stay, not sent)
   * and its failures go.
   */
  static void forget(Context context, int assistant) {
    for (HistoryEntry e : queued(context)) {
      if (NoteFlow.assistant(e.json) != assistant) continue;
      try {
        DictationService.update(context, e.id(), n -> {
          long now = System.currentTimeMillis();
          NoteFlow.dropSend(n.json, now);
          NoteFlow.event(n.json, now, "its assistant was removed; not sent");
        });
      } catch (Exception ignored) {
        /* Deleted meanwhile. */
      }
    }
    synchronized (LOCK) {
      JSONArray list = failures(context), left = new JSONArray();
      for (int i = 0; i < list.length(); i++) {
        JSONObject f = list.optJSONObject(i);
        if (!f.has("assistant") || f.optInt("assistant") != assistant) left.put(f);
      }
      prefs(context).edit().putString(FAILURES, left.toString()).remove(Assistants.key(assistant, REPORT_TRIES)).remove(Assistants.key(assistant, REPORT_NEXT)).remove(Assistants.key(assistant, "reportId")).apply();
    }
  }

  /**
   * What is reported of an assistant's failures: all of them, or, while the first assistant's go as
   * technical data, only those that can't (they couldn't be written down for it). Empty: the report
   * waits. When you tapped Send report, all of them go.
   */
  static JSONArray toReport(JSONArray list, boolean asData) {
    if (!asData) return list;
    JSONArray out = new JSONArray();
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.optJSONObject(i);
      if (f.optString("kind").equals("asked")) return list;
      if (!f.optBoolean(DATA)) out.put(f);
    }
    return out;
  }

  private static JSONArray toReport(Context context, int assistant, JSONArray list) {
    return toReport(list, assistant == 0 && Telemetry.delivers(context));
  }

  /** On a failure: it was written down to go as technical data too (not with a full disk). */
  static final String DATA = "asData";

  /** What arrived as technical data of a list of failures (all up to then) leaves it: not the second assistant's, not what you asked to report. */
  static JSONArray withoutDelivered(JSONArray list, long upTo) {
    JSONArray left = new JSONArray();
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.optJSONObject(i);
      if (!f.optBoolean(DATA) || f.optInt("assistant", NONE) > 0 || f.optString("kind").equals("asked") || Math.max(f.optLong("last"), f.optLong("resolved")) > upTo) left.put(f);
    }
    return left;
  }

  static void delivered(Context context, long upTo) {
    synchronized (LOCK) {
      JSONArray list = failures(context), left = withoutDelivered(list, upTo);
      if (left.length() < list.length()) prefs(context).edit().putString(FAILURES, left.toString()).apply();
    }
  }

  /** You let a note go (Don't send, discarded, deleted): what failed with it is no problem any more. */
  static void letGo(Context context, String id, JSONObject note) {
    String recording = "recording:" + id, send = "chief:" + note.optString("chiefRequest");
    Telemetry.settled(recording, "recording", true);
    Telemetry.settled(send, "message", true);
    Link.take(context, NoteFlow.assistant(note), note.optString("chiefRequest"));
    synchronized (LOCK) {
      JSONArray list = failures(context), left = new JSONArray();
      for (int i = 0; i < list.length(); i++) {
        String key = list.optJSONObject(i).optString("key");
        if (!key.equals(recording) && !key.equals(send)) left.put(list.optJSONObject(i));
      }
      if (left.length() < list.length()) prefs(context).edit().putString(FAILURES, left.toString()).apply();
    }
  }

  /** A call message got through: earlier ones that failed went with it. */
  static void callsArrive(Context context, int assistant) {
    java.util.List<String> keys = new ArrayList<>();
    synchronized (LOCK) {
      JSONArray list = failures(context);
      for (int i = 0; i < list.length(); i++) {
        JSONObject f = list.optJSONObject(i);
        if (f.optString("key").startsWith("call:") && !f.has("resolved") && f.optInt("assistant", NONE) == assistant) keys.add(f.optString("key"));
      }
    }
    for (String key : keys) resolved(context, key);
    if (assistant == 0) for (String key : Telemetry.open("call:")) Telemetry.settled(key, "call"); // Those that went as data already.
  }

  /** What you asked to report still waits. */
  static boolean asked(Context context) {
    JSONArray list = failures(context);
    for (int i = 0; i < list.length(); i++) if (list.optJSONObject(i).optString("kind").equals("asked")) return true;
    return false;
  }

  /** Failures waiting for the next report. */
  static int failuresWaiting(Context context) {
    return failures(context).length();
  }

  /** Send report: the note's failure goes to its assistant's side now, or as soon as it takes it. */
  static void askReport(Context context, String what, String why, int assistant) {
    String key = "asked:" + System.currentTimeMillis();
    synchronized (LOCK) {
      try {
        JSONArray list = addFailure(failures(context), key, "asked", what, why, assistant, System.currentTimeMillis());
        SharedPreferences.Editor edit = prefs(context).edit().putString(FAILURES, list.toString());
        for (int a = 0; a < Assistants.COUNT; a++) edit.putInt(Assistants.key(a, REPORT_TRIES), 0).putLong(Assistants.key(a, REPORT_NEXT), 0);
        edit.apply();
      } catch (Exception ignored) {
        /* As above. */
      }
    }
  }

  /**
   * Something reached an assistant: what's waiting for it goes now (in the background). The other
   * assistant's notes keep their own times: it may still be out of reach.
   */
  static void worked(Context context, int assistant) {
    Context app = context.getApplicationContext();
    new Thread(() -> flush(app, assistant), "outbox").start();
  }

  /** flush's force: every assistant's notes and reports now (Send report), or none (by their times). */
  static final int ALL = -2, DUE = -1;

  /**
   * The app started: what's waiting gets a try soon (when there's a network). Not when a try is
   * scheduled already: scheduling it again would stop it if it's running (the app may have
   * started for it).
   */
  static void kick(Context context) {
    JobScheduler js = context.getSystemService(JobScheduler.class);
    if (js != null && js.getPendingJob(JOB) != null) return;
    // Also for notes that wait for the transcript or the user: one may need its notification.
    if (waiting(context) || failuresWaiting(context) > 0 || !queuedRecordings(context).isEmpty() || Everything.waiting(context) || Link.pending(context)) schedule(context, 0);
  }

  static int waitingCount(Context context) {
    return queued(context).size();
  }

  /** Notes queued for an assistant. */
  static boolean waiting(Context context) {
    return !queued(context).isEmpty();
  }

  /** The recordings of the queued notes: their attachments are kept until they're sent. */
  static java.util.Set<String> queuedRecordings(Context context) {
    java.util.Set<String> out = new java.util.HashSet<>();
    long now = System.currentTimeMillis();
    // Also those that wait for the transcript or for the user's Send: they may still go.
    for (HistoryEntry e : recent(context)) {
      NoteFlow.Delivery d = NoteFlow.delivery(e.json, now);
      if (d != NoteFlow.Delivery.NONE && d != NoteFlow.Delivery.SENT) out.add(e.recordingId());
    }
    return out;
  }

  /** A note meant for an assistant whose writing down nothing does any more (the app was stopped mid-way), not told yet. */
  private static boolean cutOff(Context context, HistoryEntry e, long now) {
    return NoteFlow.meantForAssistant(e.json)
        && e.json.optString("status").equals("pending")
        && !e.json.has("speechAskedAt")
        && !DictationService.transcribing(e.id())
        && DictationService.recording(context, e.id()).exists()
        && now - e.created() < 2 * 24 * 3600_000L;
  }

  /** Notes on their way to an assistant that the outbox may send: due now, or waiting for their next try. */
  private static List<HistoryEntry> queued(Context context) {
    List<HistoryEntry> out = new ArrayList<>();
    long now = System.currentTimeMillis();
    for (HistoryEntry e : recent(context)) {
      NoteFlow.Delivery d = NoteFlow.delivery(e.json, now);
      if (e.json.has("chiefWaits")) continue; // A call's message: the link itself sends it.
      if (d == NoteFlow.Delivery.DUE || d == NoteFlow.Delivery.WAITING) out.add(e);
    }
    return out;
  }

  /**
   * Notes that stopped going by themselves (too old, or the window ran out while it failed): told
   * once, as a notification. Old queued ones from before 3.8.0 stop here too.
   */
  private static void settle(Context context) {
    long now = System.currentTimeMillis();
    for (HistoryEntry e : recent(context)) {
      if (cutOff(context, e, now)) {
        // Meant for an assistant, being written down when Android stopped the app: say so.
        try {
          DictationService.update(context, e.id(), n -> {
            n.json.put("speechAskedAt", now);
            NoteFlow.event(n.json, now, "writing it down was cut off (the app was stopped); told you");
          });
          Problems.notWritten(context, e, tr("The app was stopped while it was being written down."));
        } catch (Exception ignored) {
          /* Deleted meanwhile. */
        }
        continue;
      }
      if (e.json.optBoolean("handsFree") || e.json.has("chiefAskedAt") || !NoteFlow.meantForAssistant(e.json) || NoteFlow.sent(e.json)) continue;
      boolean settled = e.json.optBoolean("chiefQueued") && !NoteFlow.fresh(e.json, now);
      if (!settled && NoteFlow.delivery(e.json, now) != NoteFlow.Delivery.NEEDS_OK) continue;
      // Notes from long ago (before 3.8.0) stay quiet: the notes list shows them as not sent.
      long last = Math.max(NoteFlow.anchor(e.json), Math.max(e.json.optLong("chiefLastTry"), e.json.optLong("chiefFailedAt")));
      if (now - last > 2 * 24 * 3600_000L) continue;
      try {
        DictationService.update(context, e.id(), n -> {
          NoteFlow.settle(n.json, now);
          n.json.put("chiefAskedAt", now);
          NoteFlow.event(n.json, now, "stopped going by itself; waits for you");
        });
        HistoryEntry fresh = DictationService.load(context, e.id());
        if (fresh != null && NoteFlow.transcribed(fresh.json)) {
          if (fresh.json.has("chiefFailed")) Problems.notSent(context, fresh, fresh.json.optString("chiefFailed") + " " + tr("It doesn't go by itself any more."));
          else Problems.waitsForYou(context, fresh);
        }
      } catch (Exception ignored) {
        /* Deleted meanwhile. */
      }
    }
  }

  static List<HistoryEntry> recent(Context context) {
    synchronized (DictationService.NOTES) {
      try (HistoryStore h = new HistoryStore(context)) {
        return h.list(300, 0);
      } catch (Exception ex) {
        return List.of();
      }
    }
  }

  private static volatile boolean flushing;

  /** A flush is under way: another one asked for now leaves everything to it. */
  static boolean busy() {
    return flushing;
  }

  /**
   * Sends the queued notes that are due (all: every queued one, as something just got through), each
   * to its own assistant, then, for each assistant none of whose notes failed, its failure report.
   * Schedules the next try. Returns whether all went.
   */
  static boolean flush(Context context, boolean all) {
    return flush(context, all ? ALL : DUE);
  }

  /** The same, forcing one assistant's (something just reached it), ALL or DUE. */
  static boolean flush(Context context, int force) {
    synchronized (LOCK) {
      if (flushing) return false;
      flushing = true;
    }
    try {
      long now = System.currentTimeMillis();
      boolean[] failed = new boolean[Assistants.COUNT], went = new boolean[Assistants.COUNT];
      for (int a = 0; a < Assistants.COUNT; a++) went[a] = force == ALL || force == a;
      // Once one went, messages get through again: the rest for it go too, also those not due
      // yet. One that can't be reached holds up only its own notes.
      settle(context);
      Link.settle(context);
      Link.flush(context); // What a call left: its messages, that it's over.
      for (int pass = 0; pass < 2; pass++)
        for (HistoryEntry e : queued(context)) {
          int a = NoteFlow.assistant(e.json);
          boolean due = NoteFlow.delivery(e.json, now) == NoteFlow.Delivery.DUE;
          if (failed[a] || !went[a] && !due) continue;
          String why = DictationService.sendNote(context, e.id(), -1, went[a] ? DictationService.Send.NOW : DictationService.Send.AUTO);
          if (why != null) failed[a] = true; // The others for it wait for the next try.
          else went[a] = true;
        }
      boolean ok = true;
      for (int a = 0; a < Assistants.COUNT; a++) {
        if (failed[a]) ok = false;
        else if (!sendReport(context, a, went[a])) ok = false;
      }
      Everything.send(context, false); // Says itself how it stands.
      return ok;
    } finally {
      flushing = false;
      scheduleNext(context);
    }
  }

  /** Sends each assistant's failure report that is there and due. False when one couldn't be sent. */
  static boolean sendReport(Context context, boolean force) {
    boolean ok = true;
    for (int a = 0; a < Assistants.COUNT; a++) ok &= sendReport(context, a, force);
    return ok;
  }

  /** The first assistant that is set up; failures of none go to it. */
  private static int firstReady(Context context) {
    List<Integer> ready = Assistants.ready(context);
    return ready.isEmpty() ? 0 : ready.get(0);
  }

  /** Sends an assistant's failure report, if there's one and it's due. False when it couldn't be sent. */
  static boolean sendReport(Context context, int assistant, boolean force) {
    JSONArray list;
    String next = Assistants.key(assistant, REPORT_NEXT), triesKey = Assistants.key(assistant, REPORT_TRIES), idKey = Assistants.key(assistant, "reportId");
    synchronized (LOCK) {
      list = toReport(context, assistant, forAssistant(failures(context), assistant, firstReady(context)));
      if (list.length() == 0) return true;
      if (!force && prefs(context).getLong(next, 0) > System.currentTimeMillis()) return true;
    }
    // Nobody to tell yet: kept for later.
    if (!Link.ready(context, assistant) || !Link.accepts(context, assistant, "report")) {
      prefs(context).edit().putLong(next, System.currentTimeMillis() + 15 * 60_000L).apply();
      return true;
    }
    String id = prefs(context).getString(idKey, "");
    if (id.length() < 8) {
      id = LinkClient.newId();
      prefs(context).edit().putString(idKey, id).apply();
    }
    // Only this assistant's part of the network log: lines with the other's address aren't its business.
    String text = report(appName(), list, ownLog(context, assistant), System.currentTimeMillis(), ZoneId.systemDefault());
    try {
      Link.need(context, assistant).report(id, text, List.of());
    } catch (Exception ex) {
      synchronized (LOCK) {
        int tries = prefs(context).getInt(triesKey, 0) + 1;
        prefs(context).edit().putInt(triesKey, tries).putLong(next, System.currentTimeMillis() + delayMs(tries)).apply();
      }
      return false;
    }
    synchronized (LOCK) {
      // Only what the report held goes; a failure kept meanwhile waits for the next.
      JSONArray now = failures(context), left = new JSONArray();
      java.util.Set<String> reported = new java.util.HashSet<>();
      for (int i = 0; i < list.length(); i++) reported.add(list.optJSONObject(i).optString("key") + "@" + list.optJSONObject(i).optLong("last"));
      for (int i = 0; i < now.length(); i++) {
        JSONObject f = now.optJSONObject(i);
        if (!reported.contains(f.optString("key") + "@" + f.optLong("last"))) left.put(f);
      }
      prefs(context).edit().putString(FAILURES, left.toString()).remove(triesKey).remove(next).remove(idKey).apply();
    }
    return true;
  }

  /** The network log without the other assistant's lines. */
  static String ownLog(Context context, int assistant) {
    return ownLines(NetLog.read(), otherHosts(context, assistant));
  }

  static String appName() {
    return "Dictate & Delegate " + BuildConfig.VERSION_NAME + " (Android " + android.os.Build.VERSION.RELEASE + ")";
  }

  /** The next try: the earliest queued note's, or the report's. */
  private static void scheduleNext(Context context) {
    long now = System.currentTimeMillis(), next = Long.MAX_VALUE;
    boolean[] waiting = new boolean[Assistants.COUNT];
    for (HistoryEntry e : queued(context)) {
      next = Math.min(next, NoteFlow.delivery(e.json, now) == NoteFlow.Delivery.DUE ? now + 5_000 : e.json.optLong("chiefNextTry", now));
      waiting[NoteFlow.assistant(e.json)] = true;
    }
    for (HistoryEntry e : recent(context)) {
      // A note meant for an assistant is being written down: a look in a few minutes, in case the app is stopped.
      if (NoteFlow.meantForAssistant(e.json) && e.json.optString("status").equals("pending") && !e.json.has("speechAskedAt") && DictationService.recording(context, e.id()).exists())
        next = Math.min(next, now + 5 * 60_000L);
      // A try under way: should the app be stopped mid-way, it's due again once it counts as cut off.
      if (NoteFlow.delivery(e.json, now) == NoteFlow.Delivery.SENDING) next = Math.min(next, e.json.optLong("chiefSending") + NoteFlow.SENDING_STALE_MS + 1_000);
    }
    // An assistant's report goes after its notes, when one of them got through; alone, at its own time.
    if (failuresWaiting(context) > 0) {
      JSONArray list = failures(context);
      int first = firstReady(context);
      for (int a = 0; a < Assistants.COUNT; a++)
        if (!waiting[a] && forAssistant(list, a, first).length() > 0)
          next = Math.min(next, toReport(context, a, forAssistant(list, a, first)).length() == 0 ? now + 3600_000L : Math.max(now, prefs(context).getLong(Assistants.key(a, REPORT_NEXT), now)));
    }
    next = Math.min(next, Everything.next(context));
    // The longer the newest of it waits, the rarer: an assistant that's off overnight costs no battery all night.
    if (Link.pending(context)) next = Math.min(next, now + Math.max(60_000, Math.min(3600_000, Link.waiting(context) / 4)));
    if (Link.visits(context)) next = Math.min(next, now + 15 * 60_000L);
    if (next != Long.MAX_VALUE) schedule(context, Math.max(0, next - now));
  }

  /** The lines of the network log a report may hold: none with another assistant's address (otherHosts). */
  static String ownLines(String log, List<String> otherHosts) {
    StringBuilder out = new StringBuilder();
    for (String line : log.split("\n")) {
      boolean other = false;
      for (String host : otherHosts) if (!host.isEmpty() && line.contains(host)) other = true;
      if (!other) out.append(line).append('\n');
    }
    return out.toString();
  }

  /** The other assistants' hosts, when they differ from this one's. */
  private static List<String> otherHosts(Context context, int assistant) {
    List<String> hosts = new ArrayList<>();
    String own = Link.host(context, assistant);
    for (int a = 0; a < Assistants.COUNT; a++) {
      String h = Link.host(context, a);
      if (a != assistant && !h.isEmpty() && !h.equalsIgnoreCase(own)) hosts.add(h);
    }
    return hosts;
  }

  static final int JOB = 4711;

  /** A try within delay ms, unless one is scheduled already (it may be sooner). */
  static void soon(Context context, long delay) {
    JobScheduler js = context.getSystemService(JobScheduler.class);
    long at = System.currentTimeMillis() + delay;
    if (js != null && js.getPendingJob(JOB) != null && prefs(context).getLong(SCHEDULED, Long.MAX_VALUE) <= at) return;
    schedule(context, delay);
  }

  /** When the scheduled try is due (wall clock), for soon(). */
  private static final String SCHEDULED = "scheduledAt";

  /** A try in delay ms, once there's a network; survives restarts. Replaces the one scheduled. */
  static void schedule(Context context, long delay) {
    try {
      JobScheduler js = context.getSystemService(JobScheduler.class);
      if (js == null) return;
      prefs(context).edit().putLong(SCHEDULED, System.currentTimeMillis() + delay).apply();
      js.schedule(
          new JobInfo.Builder(JOB, new ComponentName(context, Job.class))
              .setMinimumLatency(delay)
              .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
              .setPersisted(true)
              .build());
    } catch (RuntimeException ignored) {
      /* The next start of the app tries again. */
    }
  }

  /** The job: flushes in the background; scheduleNext sets the next one. */
  public static final class Job extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
      new Thread(
              () -> {
                try {
                  Link.visit(getApplicationContext()); // First: flush sets the next time, and Android stops the running job then.
                  flush(getApplicationContext(), false);
                } finally {
                  jobFinished(params, false);
                }
              },
              "outbox-job")
          .start();
      return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
      return true;
    }
  }

}
