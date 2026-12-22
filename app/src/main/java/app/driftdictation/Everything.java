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

final class Everything {
  private Everything() {}

  static final String TECHNICAL = "dictate-and-delegate-technical.txt.gz", CALLS = "dictate-and-delegate-calls.txt.gz";

  /** A recording larger than this doesn't fit bb's text channel (BbBridge.BASE64_MAX): it's named instead. */
  static final int RECORDING_MAX = 2_900_000;

  private static final String PREFS = "everything", REQUEST = "request", ERROR = "error", NEXT = "next", TRIES = "tries", SENT = "sent", ABOUT = "about", MISSING = "missing";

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

  /** The recordings not written down that hold something, newest first. */
  static List<File> recordings(Context c) {
    List<File> out = new ArrayList<>();
    for (String id : DictationService.unfinished(c)) {
      File f = DictationService.recording(c, id);
      try {
        if (f.exists() && !DictationService.JOBS.containsKey(id) && !DictationService.nothingRecorded(f)) out.add(f);
      } catch (IOException ignored) {
        /* Unreadable: the technical part names it. */
      }
    }
    out.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    return out;
  }

  static byte[] gzip(String text) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream z = new GZIPOutputStream(out)) {
      z.write(text.getBytes(StandardCharsets.UTF_8));
    }
    return out.toByteArray();
  }

  /** Puts it together as it is now. Not on the main thread. */
  static void prepare(Context c, boolean calls, boolean audio) throws Exception {
    synchronized (Everything.class) {
      if (waiting(c)) throw new IOException(tr("One is still on its way."));
      File dir = folder(c);
      clear(dir);
      if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException(tr("Dictate & Delegate couldn't read or write its files. Check available storage, then retry."));
      List<String> about = new ArrayList<>();
      write(dir, TECHNICAL, gzip(technical(c)));
      about.add(TECHNICAL + ": network log, the recent notes' steps without their text, what Desk hasn't got yet, settings that matter");
      if (calls) {
        write(dir, CALLS, gzip(HandsFreeLog.lastCalls(HandsFreeService.log(c), Integer.MAX_VALUE)));
        about.add(CALLS + ": what the calls heard and did, with what was said");
      }
      if (audio)
        for (File f : recordings(c)) {
          String name = "recording-" + Telemetry.tag(f.getName()) + ".flac";
          byte[] pcm = Files.readAllBytes(f.toPath());
          byte[] flac = Flac.encode(pcm, 0, pcm.length);
          String length = AudioFiles.elapsed(pcm.length * 1000L / AudioFiles.BYTES_PER_SECOND);
          if (flac.length > RECORDING_MAX) {
            about.add(name + " (" + length + "): too big to go along, it's still in the app");
            continue;
          }
          write(dir, name, flac);
          about.add(name + " (" + length + "): couldn't be written down");
        }
      prefs(c).edit().putString(REQUEST, ChiefText.requestId()).putString(ABOUT, String.join("\n", about)).remove(ERROR).remove(TRIES).remove(NEXT).commit();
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

  private static void drop(Context c, String request) {
    synchronized (Everything.class) {
      if (!prefs(c).getString(REQUEST, "").equals(request)) return;
      prefs(c).edit().remove(REQUEST).remove(ERROR).remove(NEXT).remove(TRIES).remove(ABOUT).commit();
      clear(folder(c));
    }
  }

  /** The technical part: numbers, times and errors, never a note's text. */
  private static String technical(Context c) {
    StringBuilder s = new StringBuilder(Outbox.appName()).append('\n').append("Speech model: ").append(new Profile(c.getSharedPreferences("settings", Context.MODE_PRIVATE)).fixedModel())
        .append("\nTechnical data for Desk: ").append(Telemetry.line(c)).append("\n\n== Recent notes: steps ==\n");
    synchronized (DictationService.NOTES) {
      try (HistoryStore h = new HistoryStore(c)) {
        for (HistoryEntry e : h.list(100, 0)) s.append(steps(e.json)).append('\n');
      } catch (Exception ex) {
        s.append("(couldn't be read: ").append(ex.getClass().getSimpleName()).append(")\n");
      }
    }
    return s.append("\n== Not sent to Desk yet ==\n").append(Telemetry.read(c)).append("\n\n== Network log ==\n").append(NetLog.report(Outbox.appName(), NetLog.read())).toString();
  }

  /** The fields of a note that say how it went; a list, so no text slips in with a new field. */
  private static final String[] FIELDS = {
    "id", "created", "seconds", "model", "status", "offset", "cost", "processingMs", "transcribeFailed", "fallbackUsed", "speechTries", "interrupted", "stoppedAt", "handsFree",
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

  /** Sends what waits, if anything does and it's due (now: at once). Returns why it didn't go, null when it did or nothing waits. */
  static String send(Context c, boolean now) {
    synchronized (SENDING) {
      SharedPreferences p = prefs(c);
      String request = p.getString(REQUEST, "");
      if (request.isEmpty()) return null;
      if (!now && p.getLong(NEXT, 0) > System.currentTimeMillis()) return p.getString(ERROR, "");
      // Counted before the try: should the app be stopped in the middle, the next one knows it may have arrived.
      int tries = p.getInt(TRIES, 0) + 1;
      p.edit().putInt(TRIES, tries).commit();
      try {
        BbBridge bb = new BbBridge(c, 0);
        if (!bb.connected() || bb.chiefId().isEmpty()) throw new IOException(tr("No chief of staff is set up. Set one up in Settings → bb."));
        List<Attachments.Binary> files = new ArrayList<>();
        String said;
        synchronized (Everything.class) {
          if (!p.getString(REQUEST, "").equals(request)) return null; // Cancelled.
          File[] all = folder(c).listFiles((d, n) -> !n.endsWith(".tmp"));
          if (all != null) {
            java.util.Arrays.sort(all);
            for (File f : all) files.add(new Attachments.Binary("file", f.getName(), f.getName().endsWith(".flac") ? "audio/flac" : "application/gzip", Files.readAllBytes(f.toPath())));
          }
          said = "[app data] I tapped \"Send everything\" in Dictate & Delegate: what it knows about its problems. Look into what went wrong or was slow.\n\n" + p.getString(ABOUT, "");
        }
        BbBridge.Sent sent = bb.sendRequest(bb.chiefId(), said, List.of(), files, request, tries > 1);
        drop(c, request);
        p.edit().putLong(SENT, System.currentTimeMillis()).putString(MISSING, String.join("; ", sent.failed())).apply();
        return null;
      } catch (Exception ex) {
        String why = DictationService.friendly(ex);
        synchronized (Everything.class) {
          if (!p.getString(REQUEST, "").equals(request)) return null; // Cancelled meanwhile.
          p.edit().putString(ERROR, why).putLong(NEXT, System.currentTimeMillis() + Outbox.delayMs(tries)).commit();
        }
        Outbox.soon(c, Outbox.delayMs(tries));
        return why;
      }
    }
  }

  /** When the next try is due, Long.MAX_VALUE without one: for Outbox's job. */
  static long next(Context c) {
    return waiting(c) ? prefs(c).getLong(NEXT, System.currentTimeMillis()) : Long.MAX_VALUE;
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
    String missing = p.getString(MISSING, "");
    return tr("Sent %1$s.", android.text.format.DateUtils.getRelativeTimeSpanString(sent)) + (missing.isEmpty() ? "" : " " + tr("Couldn't go along: %1$s", missing));
  }
}
