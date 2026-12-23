package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Meeting mode (the Mac's core/meeting.js): an assistant follows a live transcript. It gets what was
 * said every few minutes, or at once with Send now, and keeps one HTML page of the meeting, which the
 * transcript screen shows. Where a meeting goes on the other side is decided there.
 *
 * <p>The parts are frames the link keeps on disk until the other side has them, in order, across
 * cuts and restarts. Each frame's ID begins with the transcript's, so what comes back finds its
 * transcript.
 */
final class Meeting {
  private Meeting() {}

  /** How often what's new goes to the assistant while recording. */
  static final long EVERY_MS = 3 * 60_000;

  /** The connection stays this long after the last thing sent: the page follows it. */
  static final long AFTER_MS = 10 * 60_000;

  /** The largest page taken, in bytes. */
  static final int PAGE_MAX = 2 * 1024 * 1024;

  /** A part that went: the numbers of its turns; again: why it didn't get there, or the assistant stopped at it ("" for neither): its turns go with the next part. */
  record Part(String id, List<Integer> turns, boolean now, String again) {
    boolean lost() {
      return !again.isEmpty();
    }
  }

  /**
   * How a transcript's meeting stands. It is in the transcript itself, so it survives Pause, Resume
   * and a restart. Changed only by the Feed; read by anyone, at any time.
   */
  static final class Kept {
    /** The meeting's ID on the link ("" for one of an app before 4.0: its page still shows), and whose link it is. */
    final String id, host;
    final int assistant;
    /** Since when it's followed. */
    final long at;
    /** The number of the last part, the turns handed to the link so far, and when. */
    volatile int part, sent;
    volatile long sentAt, endedAt;
    volatile List<Part> parts = List.of();
    /** Where the page can be read outside the app, "" for nowhere. */
    volatile String open = "";
    /** Why its end isn't done with, "" when it is. */
    volatile String again = "";

    Kept(String id, String host, int assistant, long at) {
      this.id = id;
      this.host = host;
      this.assistant = assistant;
      this.at = at;
    }

    JSONObject json() throws JSONException {
      JSONArray p = new JSONArray();
      for (Part x : parts) p.put(new JSONObject().put("id", x.id()).put("turns", new JSONArray(x.turns())).put("now", x.now()).put("again", x.again()));
      return new JSONObject().put("id", id).put("host", host).put("assistant", assistant).put("at", at).put("part", part).put("sent", sent).put("sentAt", sentAt)
          .put("endedAt", endedAt).put("parts", p).put("open", open).put("again", again);
    }

    static Kept from(JSONObject o) {
      Kept k = new Kept(o.optString("id"), o.optString("host"), Assistants.clamp(o.optInt("assistant")), o.optLong("at"));
      k.part = o.optInt("part");
      k.sent = o.optInt("sent");
      k.sentAt = o.optLong("sentAt");
      k.endedAt = o.optLong("endedAt");
      k.open = o.optString("open", o.optString("artifact"));
      k.again = o.optString("again");
      List<Part> parts = new ArrayList<>();
      JSONArray p = o.optJSONArray("parts");
      for (int i = 0; p != null && i < p.length(); i++) {
        JSONObject x = p.optJSONObject(i);
        JSONArray t = x.optJSONArray("turns");
        List<Integer> turns = new ArrayList<>();
        for (int j = 0; t != null && j < t.length(); j++) turns.add(t.optInt(j));
        parts.add(new Part(x.optString("id"), turns, x.optBoolean("now"), x.optString("again")));
      }
      k.parts = parts;
      return k;
    }

    /** An assistant follows it right now. */
    boolean followed() {
      return !id.isEmpty() && endedAt == 0;
    }
  }

  static boolean followed(LiveTranscript.Transcript t) {
    return t != null && t.meeting != null && t.meeting.followed();
  }

  /** "Meeting, Wed 16 Dec, 14:05" (English, like everything the assistant gets from the app itself). */
  static String title(long startedAt) {
    java.time.LocalDateTime d = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(startedAt), java.time.ZoneId.systemDefault());
    return "Meeting, " + d.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH));
  }

  /** One paragraph per turn; partial: the words still being spoken. "" when nothing was said since the last part. */
  static String words(List<LiveTranscript.Turn> turns, LiveTranscript.Partial partial, long now) {
    List<String> lines = new ArrayList<>();
    for (LiveTranscript.Turn x : turns) lines.add(x.gap() ? "[" + x.text() + "]" : LiveTranscript.speakerName(x.speaker()) + ", " + LiveTranscript.clockTime(x.at()) + ": " + x.text());
    if (partial != null && !partial.text().isEmpty())
      lines.add(LiveTranscript.speakerName(partial.speaker()) + ", " + LiveTranscript.clockTime(now) + " (still speaking): " + partial.text());
    return String.join("\n\n", lines);
  }

  private static final Pattern OURS = Pattern.compile("(\\d{8}-\\d{6}(?:-\\d+)?)-m[\\w-]{16}");

  /** The transcript a frame's or a meeting's ID belongs to, "" for none. */
  static String transcriptOf(String id) {
    Matcher m = OURS.matcher(id == null ? "" : id);
    return m.matches() ? m.group(1) : "";
  }

  /** The numbers of the turns not handed over yet, and of those in parts that didn't get there. */
  private static List<Integer> pending(LiveTranscript.Transcript t) {
    Set<Integer> lost = new HashSet<>();
    for (Part p : t.meeting.parts) if (p.lost()) lost.addAll(p.turns());
    List<Integer> out = new ArrayList<>();
    for (int i = 0; i < t.count(); i++) if (i >= t.meeting.sent || lost.contains(i)) out.add(i);
    return out;
  }

  /** Why the first part that has to go again does, "" when none has to. */
  private static String missingWhy(Kept m) {
    for (Part p : m.parts) if (p.lost()) return p.again();
    return "";
  }

  private static boolean missing(Kept m) {
    return !missingWhy(m).isEmpty();
  }

  /** What the feed needs of the assistants' links (the real ones in the app, a small one in tests). */
  interface Ends {
    String name(int assistant);

    /** The host behind the link, "" without one. */
    String host(int assistant);

    boolean takesMeetings(int assistant);

    /** Kept until it's there; what becomes of it comes back by its ID (arrived, lost). */
    void send(int assistant, JSONObject frame) throws IOException;

    /** Something of this meeting is still on its way. */
    boolean going(int assistant, String meeting);

    /** Why there's no connection, "" while there is one. */
    String trouble(int assistant);
  }

  /** Where the transcripts are: the one recording as it is, or a saved one. */
  interface Store {
    LiveTranscript.Transcript load(String id) throws IOException;

    void save(LiveTranscript.Transcript t);

    void page(String id, String html) throws IOException;
  }

  /** Locks: its own first, then the transcripts' and the links'. */
  static final class Feed {
    private final Ends ends;
    private final Store store;
    private final Consumer<String> log, problem;
    private final LongSupplier clock;
    private final Runnable onChange;

    /** What went wrong last, by transcript: shown until something gets through again. */
    private final Map<String, String> errors = new ConcurrentHashMap<>();

    /** problem: something the user must hear of, with the app closed too. */
    Feed(Ends ends, Store store, Consumer<String> log, LongSupplier clock, Runnable onChange, Consumer<String> problem) {
      this.ends = ends;
      this.store = store;
      this.log = log;
      this.clock = clock;
      this.onChange = onChange;
      this.problem = problem;
    }

    String error(String id) {
      return errors.getOrDefault(id, "");
    }

    boolean sending(Kept m) {
      return m != null && !m.id.isEmpty() && ends.going(m.assistant, m.id);
    }

    String trouble(Kept m) {
      return ends.trouble(m.assistant);
    }

    /** From now on it's followed: what is said after this goes. */
    synchronized void follow(LiveTranscript.Transcript t, int assistant) throws IOException {
      if (followed(t)) return;
      if (!ends.takesMeetings(assistant)) throw new IOException(tr("%1$s doesn't take meetings.", ends.name(assistant)));
      Kept before = t.meeting, m = new Kept(t.id + "-" + LinkClient.newId(), ends.host(assistant), assistant, clock.getAsLong());
      m.sent = t.count();
      m.sentAt = m.at;
      t.meeting = m;
      try {
        frame(m, LinkClient.newId(), t.id, new JSONObject().put("t", "meeting").put("state", "started").put("at", m.at).put("title", title(t.startedAt)).put("user", JSONObject.NULL));
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      } catch (IOException ex) {
        t.meeting = before;
        throw ex;
      }
      errors.remove(t.id);
      log.accept("meeting: " + t.id + " is followed (" + m.id + ")");
      store.save(t);
      onChange.run();
    }

    /** Whether something should go now: there is something, and the last part went at least EVERY_MS ago. */
    synchronized boolean due(LiveTranscript.Transcript t) {
      return followed(t) && clock.getAsLong() - t.meeting.sentAt >= EVERY_MS && (missing(t.meeting) || !pending(t).isEmpty());
    }

    /** What hasn't gone yet goes to the link, which keeps it until it's there. */
    synchronized void send(String id, boolean now, LiveTranscript.Partial partial) throws IOException {
      LiveTranscript.Transcript t = store.load(id);
      if (!followed(t)) throw new IOException(tr("Nobody follows this transcript."));
      if (changed(t)) throw new IOException(error(id));
      part(t, now, partial);
    }

    private void part(LiveTranscript.Transcript t, boolean now, LiveTranscript.Partial partial) throws IOException {
      Kept m = t.meeting;
      long at = clock.getAsLong();
      List<Integer> numbers = pending(t);
      List<LiveTranscript.Turn> all = t.turns(), turns = new ArrayList<>();
      for (int i : numbers) turns.add(all.get(i));
      List<Part> parts = new ArrayList<>();
      boolean urgent = now;
      for (Part p : m.parts)
        if (!p.lost()) parts.add(p);
        else urgent |= p.now();
      String part = LinkClient.newId();
      try {
        frame(m, part, t.id, new JSONObject().put("t", "transcript").put("part", m.part + 1).put("text", words(turns, partial, at)).put("now", urgent).put("at", at));
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      } catch (IOException ex) {
        fault(t.id, tr("The last part couldn't be stored on this phone: %1$s", String.valueOf(ex.getMessage())));
        throw ex;
      }
      parts.add(new Part(t.id + "-" + part, numbers, urgent, ""));
      m.parts = parts;
      m.part++;
      m.sent = Math.max(m.sent, numbers.isEmpty() ? 0 : numbers.get(numbers.size() - 1) + 1);
      m.sentAt = at;
      log.accept("meeting: part " + m.part + " of " + t.id + ", " + numbers.size() + " turns" + (urgent ? " (now)" : ""));
      store.save(t);
      onChange.run();
    }

    /** It's over: the rest goes, then the end. */
    synchronized void end(String id) throws IOException {
      LiveTranscript.Transcript t = store.load(id);
      if (!followed(t) || changed(t)) return;
      Kept m = t.meeting;
      if (missing(m) || !pending(t).isEmpty()) part(t, false, null);
      long at = clock.getAsLong();
      try {
        frame(m, LinkClient.newId(), id, new JSONObject().put("t", "meeting").put("state", "ended").put("at", at));
      } catch (JSONException impossible) {
        throw new IllegalStateException(impossible);
      }
      m.endedAt = at;
      log.accept("meeting: " + id + " ended");
      store.save(t);
      onChange.run();
    }

    synchronized void again(String id) throws IOException {
      LiveTranscript.Transcript t = store.load(id);
      if (t.meeting == null || t.meeting.again.isEmpty()) return;
      t.meeting.endedAt = 0;
      t.meeting.again = "";
      errors.remove(id);
      store.save(t);
      end(id);
    }

    /** The link was changed: whoever followed is gone. */
    private boolean changed(LiveTranscript.Transcript t) {
      if (t.meeting.host.equals(ends.host(t.meeting.assistant))) return false;
      t.meeting.endedAt = clock.getAsLong();
      log.accept("meeting: " + t.id + ": the link was changed");
      fault(t.id, tr("The link was changed, so nobody follows this transcript any more."));
      store.save(t);
      return true;
    }

    private void frame(Kept m, String id, String transcript, JSONObject f) throws IOException, JSONException {
      ends.send(m.assistant, f.put("id", transcript + "-" + id).put("meeting", m.id));
    }

    /** One of our frames is there. */
    synchronized void arrived(String frame) {
      String id = transcriptOf(frame);
      LiveTranscript.Transcript t = of(id);
      if (t != null && t.meeting != null && t.meeting.again.isEmpty() && !missing(t.meeting)) errors.remove(id);
      onChange.run();
    }

    /** One of our frames didn't get to the assistant, or it stopped before it was through with it: a part's turns go with the next one. */
    synchronized void lost(String frame, String why) {
      String id = transcriptOf(frame), reason = why.isBlank() ? tr("no reason given") : why.trim().replaceAll("\\.$", "");
      LiveTranscript.Transcript t = of(id);
      log.accept("meeting: " + frame + " failed: " + reason + (t == null ? " (its transcript is deleted)" : ""));
      if (t == null || t.meeting == null || t.meeting.id.isEmpty()) return;
      Kept m = t.meeting;
      boolean part = false;
      List<Part> parts = new ArrayList<>();
      for (Part p : m.parts) {
        boolean it = p.id().equals(frame);
        part |= it;
        parts.add(it ? new Part(p.id(), p.turns(), p.now(), reason) : p);
      }
      m.parts = parts;
      String name = ends.name(m.assistant);
      boolean tell = false;
      if (m.followed())
        fault(id, part ? tr("Something went wrong with the last part for %1$s: %2$s. It goes again with the next one.", name, reason) : tr("Something went wrong with the start of the meeting for %1$s: %2$s.", name, reason));
      else {
        tell = !m.again.equals(reason); // A part and the end fail together: one notice.
        m.again = reason;
        fault(id, unfinished(m));
      }
      store.save(t);
      if (tell) problem.accept(error(id));
    }

    /** The assistant goes on after it stopped: the error is over, and with it what failed for the same reason. */
    synchronized void goesOn(String frame) {
      String id = transcriptOf(frame);
      LiveTranscript.Transcript t = of(id);
      if (t == null || t.meeting == null || error(id).isEmpty() && t.meeting.again.isEmpty()) return;
      Kept m = t.meeting;
      String why = m.again;
      for (Part p : m.parts) if (p.id().equals(frame)) why = p.again();
      if (why.isEmpty() && !m.again.isEmpty()) return; // A part that was fine anyway.
      List<Part> parts = new ArrayList<>();
      for (Part p : m.parts) parts.add(p.lost() && p.again().equals(why) ? new Part(p.id(), p.turns(), p.now(), "") : p);
      m.parts = parts;
      // Another one that never got there still has to go.
      if (!m.again.isEmpty()) m.again = missingWhy(m);
      if (!m.again.isEmpty()) fault(id, unfinished(m));
      else if (!missing(m)) errors.remove(id);
      store.save(t);
      onChange.run();
    }

    /** What the screen says of a meeting whose end isn't done with, also after a restart. */
    String unfinished(Kept m) {
      return tr("%1$s couldn't finish the meeting: %2$s.", ends.name(m.assistant), m.again);
    }

    /** The assistant's page of a meeting. Returns its transcript, "" when it isn't shown anywhere. */
    synchronized String page(String meeting, String html, String open) {
      String id = transcriptOf(meeting);
      LiveTranscript.Transcript t = of(id);
      if (t == null || t.meeting == null || !t.meeting.id.equals(meeting)) {
        log.accept("meeting: a page came for " + (id.isEmpty() ? "no meeting of this phone" : id + ", which is deleted or followed anew"));
        return "";
      }
      t.meeting.open = open.startsWith("https://") ? open : "";
      if (html.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PAGE_MAX) fault(id, tr("A new meeting page came, but it is larger than 2 MB, so the last one stays."));
      else
        try {
          store.page(id, html);
        } catch (IOException ex) {
          log.accept("meeting: " + ex.getMessage());
          fault(id, tr("A new meeting page came, but it couldn't be saved: %1$s", String.valueOf(ex.getMessage())));
        }
      store.save(t);
      onChange.run();
      return id;
    }

    void forget(String id) {
      errors.remove(id);
    }

    private LiveTranscript.Transcript of(String id) {
      if (id.isEmpty()) return null;
      try {
        return store.load(id);
      } catch (IOException deleted) {
        return null;
      }
    }

    private void fault(String id, String text) {
      errors.put(id, text);
      onChange.run();
    }
  }
}
