package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Settings → Debugging → Send report: all the app knows about its problems, to whoever looks after it
 * behind the link of the assistant you choose, in one report. Only on your tap, and only what the switches
 * say: call logs hold what was said, recordings are your voice.
 *
 * <p>What goes is written to a folder first (as it was at the tap), then sent; without a network it
 * waits there and Outbox's job sends it. It keeps its request ID, so it never arrives twice.
 */
final class Everything {
  private Everything() {}

  static final String TECHNICAL = "dictate-and-delegate-technical.txt.gz";

  /** Longer recordings stay here, unread: too big for the memory to encode them. */
  static final long LONGEST = AudioFiles.BYTES_PER_SECOND * 300L;

  /** All recordings of one send together at most: they're in memory at once. */
  static final int TOTAL_MAX = 8_000_000;

  static boolean fits(File pcm) {
    return pcm.length() <= LONGEST;
  }

  /** A recording larger than this is named instead. */
  static final int RECORDING_MAX = 2_900_000;

  private static final String PREFS = "everything", REQUEST = "request", ERROR = "error", NEXT = "next", TRIES = "tries", SENT = "sent", ABOUT = "about", MISSING = "missing", LEFT = "left", ASKED = "asked", TO = "to", SENT_TO = "sentTo";

  /** The address the one that waits was made for: it never goes to another one, also when the link is replaced meanwhile. */
  private static final String AT = "at";

  private static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  private static File folder(Context c) {
    return new File(c.getFilesDir(), "everything");
  }

  /** One is on its way or waits for a network. */
  static boolean waiting(Context c) {
    return !prefs(c).getString(REQUEST, "").isEmpty();
  }

  /** Which assistant the one that waits goes to, or the last one went to. */
  static int to(Context c) {
    return prefs(c).getInt(waiting(c) ? TO : SENT_TO, 0);
  }

  /** The recordings not written down that hold something and aren't meant for another assistant, newest first. */
  static List<File> recordings(Context c, int to) {
    List<File> out = new ArrayList<>();
    for (String id : DictationService.unfinished(c)) {
      File f = DictationService.recording(c, id);
      HistoryEntry note = DictationService.load(c, id);
      if (note != null && !concerns(note.json, to)) continue;
      try {
        if (f.exists() && !DictationService.JOBS.containsKey(id) && !DictationService.nothingRecorded(f)) out.add(f);
      } catch (IOException ignored) {
        /* Unreadable: the technical part names it. */
      }
    }
    out.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    return out;
  }

  private static String id(File recording) {
    return recording.getName().replaceFirst("\\.pcm$", "");
  }

  /** When it was recorded and why it isn't written down: an old one still lying there isn't today's failure. */
  static String recorded(HistoryEntry e) {
    if (e == null) return "";
    String why = e.json.optString("transcribeFailed").replaceAll("\\s+", " ");
    return ", recorded " + java.time.Instant.ofEpochMilli(e.json.optLong("created")).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", java.util.Locale.ENGLISH))
        + (why.isEmpty() ? "" : ", last error: " + (why.length() > 200 ? why.substring(0, 200) + "…" : why));
  }

  static byte[] gzip(String text) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream z = new GZIPOutputStream(out)) {
      z.write(text.getBytes(StandardCharsets.UTF_8));
    }
    return out.toByteArray();
  }

  /** Puts it together as it is now. Not on the main thread. */
  static void prepare(Context c, int to, boolean audio) throws Exception {
    String at = Link.need(c, to).at();
    synchronized (Everything.class) {
      if (waiting(c)) throw new IOException(tr("One is still on its way."));
      File dir = folder(c);
      clear(dir);
      if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException(tr("Dictate & Delegate couldn't read or write its files. Check available storage, then retry."));
      List<String> about = new ArrayList<>(), left = new ArrayList<>();
      write(dir, TECHNICAL, gzip(technical(c, to)));
      about.add(TECHNICAL + ": network log, the recent recordings' steps without their text, technical data that hasn't gone yet, settings that matter");
      int total = 0;
      if (audio)
        for (File f : recordings(c, to)) {
          String name = "recording-" + Telemetry.tag(f.getName()) + ".flac";
          String when = recorded(DictationService.load(c, id(f)));
          String length = AudioFiles.elapsed(f.length() * 1000L / AudioFiles.BYTES_PER_SECOND);
          byte[] flac = null;
          if (fits(f) && total < TOTAL_MAX) {
            byte[] pcm = Files.readAllBytes(f.toPath());
            flac = Flac.encode(pcm, 0, pcm.length);
          }
          if (flac == null || flac.length > RECORDING_MAX) {
            about.add(name + " (" + length + when + "): too big to go along, it's still in the app");
            left.add(tr("a recording of %1$s", length));
            continue;
          }
          write(dir, name, flac);
          total += flac.length;
          about.add(name + " (" + length + when + "): couldn't be written down");
        }
      prefs(c).edit().putInt(TO, to).putString(AT, at).putString(REQUEST, LinkClient.newId()).putLong(ASKED, System.currentTimeMillis()).putString(ABOUT, String.join("\n", about)).putString(LEFT, String.join("; ", left)).remove(ERROR).remove(TRIES).remove(NEXT).commit();
    }
  }

  private static void write(File dir, String name, byte[] data) throws IOException {
    File temp = new File(dir, name + ".tmp");
    Files.write(temp.toPath(), data);
    Files.move(temp.toPath(), new File(dir, name).toPath(), StandardCopyOption.REPLACE_EXISTING);
  }

  private static void clear(File dir) {
    File[] files = dir.listFiles();
    if (files != null) for (File f : files) f.delete();
  }

  /** Cancel, Delete local data: nothing waits. What is being sent right now may still arrive. */
  static void drop(Context c) {
    drop(c, prefs(c).getString(REQUEST, ""));
  }

  /** An assistant's link was removed, or another service took its place: what waits for the old one never goes to a new one. */
  static void forget(Context c, int assistant) {
    synchronized (Everything.class) {
      SharedPreferences p = prefs(c);
      if (waiting(c) && p.getInt(TO, 0) == assistant) drop(c);
      if (p.getInt(SENT_TO, 0) == assistant) p.edit().remove(SENT).remove(SENT_TO).remove(MISSING).commit();
    }
  }

  private static void drop(Context c, String request) {
    synchronized (Everything.class) {
      if (!prefs(c).getString(REQUEST, "").equals(request)) return;
      prefs(c).edit().remove(REQUEST).remove(ERROR).remove(NEXT).remove(TRIES).remove(ABOUT).remove(LEFT).remove(AT).commit();
      clear(folder(c));
    }
  }

  /** All notes but those meant for another assistant, also in part: they aren't this one's business. */
  static boolean concerns(JSONObject note, int to) {
    boolean with = false;
    // A chat says for each part whom it was handed to, or is to be once it's written down.
    List<Integer> handed = new ArrayList<>();
    for (Chat.Item i : Chat.from(note.optJSONObject("chat")).items) handed.add(i.handedTo);
    if (note.optJSONObject("chatAsk") != null) handed.add(note.optJSONObject("chatAsk").optInt("to", Chat.NOBODY));
    for (int a : handed) {
      if (a >= 0 && a != to) return false;
      with |= a == to;
    }
    if (with) return true;
    return !note.has("assistant") && !NoteFlow.meantForAssistant(note) || NoteFlow.assistant(note) == to;
  }

  /** The technical part: numbers, times and errors, never a note's text. */
  private static String technical(Context c, int to) {
    StringBuilder s = new StringBuilder(Outbox.appName()).append('\n').append("Speech model: ").append(new Profile(c.getSharedPreferences("settings", Context.MODE_PRIVATE)).fixedModel())
        .append("\nTechnical data: ").append(Telemetry.line(c)).append("\n\n== Recent notes: steps ==\n");
    synchronized (DictationService.NOTES) {
      try (HistoryStore h = new HistoryStore(c)) {
        for (HistoryEntry e : h.list(100, 0)) if (concerns(e.json, to)) s.append(steps(e.json)).append('\n');
      } catch (Exception ex) {
        s.append("(couldn't be read: ").append(ex.getClass().getSimpleName()).append(")\n");
      }
    }
    return s.append("\n== Technical data not sent yet ==\n").append(Telemetry.read(c)).append("\n\n== Network log ==\n").append(NetLog.report(Outbox.appName(), Outbox.ownLog(c, to))).toString();
  }

  /** The fields of a note that say how it went; a list, so no text slips in with a new field. */
  private static final String[] FIELDS = {
    "id", "created", "duration", "endedAt", "model", "status", "offset", "cost", "processingMs", "transcribeFailed", "fallbackUsed", "speechTries", "interrupted", "stoppedAt", "handsFree",
    "assistant", "chiefRequest", "chiefTries", "chiefFailed", "chiefFailedAt", "chiefNextTry", "chiefQueued", "silent"
  };

  static String steps(JSONObject note) {
    JSONObject out = new JSONObject();
    try {
      for (String f : FIELDS) if (note.has(f)) out.put(f, note.get(f));
      JSONArray log = note.optJSONArray("log");
      if (log != null) out.put("log", log);
    } catch (org.json.JSONException ignored) {
      /* Never for these. */
    }
    return out.toString();
  }

  /** One try at a time. Not the lock Cancel takes: that must not wait for the network. */
  private static final Object SENDING = new Object();

  /** A try is under way right now: what's taken back may still arrive. */
  static volatile boolean sending;

  /** The next try, never further away than the longest wait: a clock set back doesn't hold it up. */
  private static long due(SharedPreferences p) {
    return Math.min(p.getLong(NEXT, 0), System.currentTimeMillis() + Outbox.delayMs(50));
  }

  private static String taken() {
    return tr("You took it back. If it was just being sent, it may still arrive.");
  }

  /** Sends what waits, if anything does and it's due (now: at once). Returns why it didn't go, null when it did or nothing waits. */
  static String send(Context c, boolean now) {
    synchronized (SENDING) {
      SharedPreferences p = prefs(c);
      String request = p.getString(REQUEST, "");
      if (request.isEmpty()) return null;
      if (!now && due(p) > System.currentTimeMillis()) {
        p.edit().putLong(NEXT, due(p)).apply();
        return p.getString(ERROR, "");
      }
      sending = true;
      // Counted before the try: should the app be stopped in the middle, the next one knows it may have arrived.
      int tries = p.getInt(TRIES, 0) + 1;
      p.edit().putInt(TRIES, tries).commit();
      try {
        int to = to(c);
        Link link = Link.need(c, to);
        String at = p.getString(AT, ""); // "": made by a version before 5.7.7.
        if (!at.isEmpty() && !at.equals(link.at())) {
          NetLog.event("report: not sent, its assistant has another link now", "", "", request, "");
          forget(c, to);
          return taken();
        }
        String host = Link.host(c, to);
        if (!Link.accepts(c, to, "report")) throw new IOException(tr("%1$s doesn't take reports.", Assistants.name(c, to)));
        List<Attachments.Binary> files = new ArrayList<>();
        String said;
        synchronized (Everything.class) {
          if (!p.getString(REQUEST, "").equals(request)) return taken();
          File[] all = folder(c).listFiles((d, n) -> !n.endsWith(".tmp"));
          if (all != null) {
            java.util.Arrays.sort(all);
            for (File f : all) files.add(new Attachments.Binary("file", f.getName(), f.getName().endsWith(".flac") ? "audio/flac" : "application/gzip", Files.readAllBytes(f.toPath())));
          }
          said = "Send everything was tapped in " + Outbox.appName() + ": what the app knows about its problems.\n\n" + p.getString(ABOUT, "");
        }
        String left = p.getString(LEFT, "");
        Link.Sent sent = link.report(request, said, files);
        drop(c, request);
        if (!Link.host(c, to).equals(host)) return null; // Removed meanwhile: its row is gone.
        p.edit().putInt(SENT_TO, to).putLong(SENT, System.currentTimeMillis()).putString(MISSING, String.join("; ", sent.failed()) + (left.isEmpty() || sent.failed().isEmpty() ? "" : "; ") + left).apply();
        return null;
      } catch (Exception ex) {
        String why = DictationService.friendly(ex);
        synchronized (Everything.class) {
          if (!p.getString(REQUEST, "").equals(request)) return taken();
          p.edit().putString(ERROR, why).putLong(NEXT, System.currentTimeMillis() + Outbox.delayMs(tries)).commit();
        }
        Outbox.soon(c, Outbox.delayMs(tries));
        return why;
      } finally {
        sending = false;
      }
    }
  }

  /** When the next try is due, Long.MAX_VALUE without one: for Outbox's job. */
  static long next(Context c) {
    return waiting(c) ? due(prefs(c)) : Long.MAX_VALUE;
  }

  /** The line below the button: on its way, when it went, or why not. */
  static String line(Context c) {
    SharedPreferences p = prefs(c);
    if (waiting(c)) {
      String error = p.getString(ERROR, "");
      return error.isEmpty() ? tr("Sending…") : tr("Not sent yet: %1$s It goes by itself when it can.", error);
    }
    long sent = p.getLong(SENT, 0);
    if (sent == 0) return "";
    return tr("Sent %1$s.", android.text.format.DateUtils.getRelativeTimeSpanString(sent)) + missing(c);
  }

  /** " Couldn't go along: …" for the last one sent, "" when all of it went. */
  static String missing(Context c) {
    String missing = prefs(c).getString(MISSING, "");
    return missing.isEmpty() ? "" : " " + tr("Couldn't go along: %1$s", missing);
  }
}
