package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.json.JSONObject;

/**
 * Meeting mode (a port of the Mac's core/meeting.js): a live transcript linked to a bb thread. Its
 * agent gets what was said every few minutes (or at once, when the user presses Send now), and
 * keeps one HTML page of the meeting, meeting.html in its thread storage, which the transcript
 * screen shows. The agent also publishes that page as a claude.ai artifact and leaves its link in
 * meeting-artifact.txt, so the screen can open it in the browser.
 *
 * <p>The thread is one he already has (Link), or one made for the meeting (New thread, Android's
 * addition: the thread starts with the briefing). The link lives in the transcript itself
 * (Transcript.meeting), so it survives Pause, Resume and a restart.
 */
final class Meeting {
  private Meeting() {}

  /** How often what's new goes to the agent while recording. */
  static final long EVERY_MS = 3 * 60_000;

  /** The page the agent keeps, in its thread storage. */
  static final String PAGE = "meeting.html";

  /** The file in its thread storage where the agent leaves the claude.ai link of the page's artifact. */
  static final String ARTIFACT_LINK = "meeting-artifact.txt";

  /**
   * A transcript's meeting: its thread (on which assistant's bb), the turns sent so far and when
   * they went, whether the agent got the briefing, the page last shown, the page's claude.ai link
   * ("" before there is one), and whether Dictate & Delegate made the thread.
   */
  static final class Link {
    final String threadId, title;
    final int assistant;
    final boolean created;
    volatile int sent;
    volatile long sentAt;
    volatile boolean briefed;
    volatile String pageSha = "", artifact = "";
    /** "[meeting ended]" reached the agent: nothing more goes. */
    volatile boolean ended;

    Link(String threadId, String title, int assistant, boolean created, int sent, long sentAt, boolean briefed) {
      this.threadId = threadId;
      this.title = title;
      this.assistant = assistant;
      this.created = created;
      this.sent = sent;
      this.sentAt = sentAt;
      this.briefed = briefed;
    }

    JSONObject json() throws org.json.JSONException {
      return new JSONObject()
          .put("threadId", threadId)
          .put("title", title)
          .put("assistant", assistant)
          .put("created", created)
          .put("sent", sent)
          .put("sentAt", sentAt)
          .put("briefed", briefed)
          .put("pageSha", pageSha)
          .put("artifact", artifact)
          .put("ended", ended);
    }

    static Link from(JSONObject o) {
      Link l = new Link(o.optString("threadId"), o.optString("title"), o.optInt("assistant"), o.optBoolean("created"), o.optInt("sent"), o.optLong("sentAt"), o.optBoolean("briefed"));
      l.pageSha = o.optString("pageSha");
      l.artifact = o.optString("artifact");
      l.ended = o.optBoolean("ended");
      return l;
    }

    /** What the screen calls it: its title, else its ID. */
    String name() {
      return title.isEmpty() ? threadId : title;
    }
  }

  /** The first message to the agent: what it gets and what it's for. */
  static String briefing(String name) {
    String who = name == null || name.isBlank() ? "the user" : name.trim();
    return String.join(
        "\n",
        "[meeting started] Dictate & Delegate records a meeting on " + who + "'s phone and writes it down live. You get the transcript as it goes: what's new every three minutes, and at once when " + who + " presses Send now. Those messages say \"[sent now]\": " + who + " wants you to act on what was just said, often in the last lines.",
        "",
        "The speakers are told apart by voice only (\"Speaker A\", \"Speaker B\"). Who they are is for you to infer from what they say, and words may be misheard.",
        "",
        "Keep one HTML page that shows the meeting, and rewrite it after each transcript message: `$BB_THREAD_STORAGE/" + PAGE + "`. " + who + " sees it on the phone next to the transcript or full screen, and it reloads when the file changes. Show what helps follow and steer the meeting: the topics so far, decisions, action items with owners, open questions, and what you found out or prepared. Visualise where it helps (a timeline, a diagram, a table). One self-contained file: inline CSS and JS, no outside resources. It must read well in light and dark mode and on a narrow phone screen.",
        "",
        "Also publish the page as a claude.ai artifact, so " + who + " can open and share it outside the app: after each rewrite, publish that same file from disk to the artifact (create the artifact when you first write the page in this meeting, then republish it after each rewrite), and write its claude.ai link to `$BB_THREAD_STORAGE/" + ARTIFACT_LINK + "`. The page has to work both as a plain file and as an artifact, so use nothing that needs the artifact runtime (connectors, stored data, asking Claude).",
        "",
        "Beyond the page, do what the meeting needs: look things up, check facts, prepare drafts. Hand longer work to child threads so you are ready for the next message. Send nothing to anyone in the meeting.",
        "",
        "When \"[meeting ended]\" comes, finish the page: a short summary, the decisions and the action items.");
  }

  /** The title of a thread made for a meeting: "Meeting, Wed 16 Dec, 14:05" (bb shows it; English like the chief's). */
  static String threadTitle(long startedAt) {
    java.time.LocalDateTime d = java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(startedAt), java.time.ZoneId.systemDefault());
    return "Meeting, " + d.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH));
  }

  /** Creates the meeting's thread in the project the chief is in, starting with the prompt. */
  static String spawnSnippet(String title, String prompt) {
    return "const t = await bb.json([\"thread\",\"spawn\",\"--project\","
        + BbBridge.js(BbBridge.PROJECT)
        + ",\"--title\","
        + BbBridge.js(title)
        + ",\"--prompt-file\",\"-\"], {stdin: "
        + BbBridge.js(prompt)
        + "});\nreturn {id: t.id, title: t.title, status: t.status};";
  }

  /**
   * Looks at the agent's page: {missing} before it wrote one, else {same: true, artifact} if
   * unchanged since sha, or {sha, html, artifact}. artifact: the link it left, "" before it
   * published one.
   */
  static String pageSnippet(String threadId, String sha) {
    return "const s = await bb.json([\"status\"]);\n"
        + "const dir = s.dataDir + \"/thread-storage/\" + " + BbBridge.js(threadId) + ";\n"
        + "const read = async (name) => {\n"
        + "  try { return await bb.json([\"file\",\"read\",dir + \"/\" + name]); }\n"
        + "  catch (e) { if (/Path does not exist|ENOENT/.test(String(e && e.message || e))) return null; throw e; }\n"
        + "};\n"
        + "const f = await read(\"" + PAGE + "\");\n"
        + "if (!f) return {missing: true};\n"
        + "const link = await read(\"" + ARTIFACT_LINK + "\");\n"
        + "const artifact = link ? link.content.trim() : \"\";\n"
        + "if (f.sha256 === " + BbBridge.js(sha == null ? "" : sha) + ") return {same: true, artifact};\n"
        + "return {sha: f.sha256, html: f.content, artifact};";
  }

  /** The message with these turns (the ones not sent yet); partial: the words still being spoken (Send now). */
  static String update(LiveTranscript.Transcript t, List<LiveTranscript.Turn> turns, boolean now, boolean ended, LiveTranscript.Partial partial, String name) {
    StringBuilder b = new StringBuilder();
    if (!t.meeting.briefed) b.append(briefing(name)).append("\n\n");
    b.append("[meeting ").append(t.id).append("]");
    List<LiveTranscript.Turn> said = new java.util.ArrayList<>();
    for (LiveTranscript.Turn x : turns) if (!x.gap()) said.add(x);
    if (!said.isEmpty())
      b.append(" [transcript ").append(LiveTranscript.clockTime(said.get(0).at())).append("–").append(LiveTranscript.clockTime(said.get(said.size() - 1).at())).append("]");
    if (now) b.append(" [sent now]");
    if (ended) b.append(" [meeting ended]");
    b.append("\n\n").append(turns.isEmpty() ? "Nothing new was said since the last message." : LiveTranscript.turnsMarkdown(turns));
    if (partial != null && !partial.text().isEmpty())
      b.append("\n\nStill speaking: **Speaker ").append(partial.speaker().isEmpty() ? "?" : partial.speaker()).append("**: ").append(partial.text());
    return b.toString();
  }

  /** What the feed needs of bb (BbBridge in the app, a fake in tests). */
  interface Bb {
    JSONObject run(String code) throws Exception;

    void tell(String threadId, String message) throws Exception;
  }

  /** The agent's page as it changed: html null when only its claude.ai link is new. */
  record Page(String html, String artifact) {}

  static final class Feed {
    private final IntFunction<Bb> bb;
    private final Consumer<LiveTranscript.Transcript> save;
    private final Consumer<String> log;
    private final LongSupplier clock;
    private final Supplier<String> name;
    private final Runnable onChange;
    final long everyMs;
    private boolean sending;
    /** Why the last send failed ("" when it went); the page's last failure. */
    volatile String error = "", pageError = "";

    /** bb: the bb of an assistant (0 the first, 1 the second). save(t): keeps the transcript. */
    Feed(IntFunction<Bb> bb, Consumer<LiveTranscript.Transcript> save, Consumer<String> log, LongSupplier clock, Supplier<String> name, Runnable onChange, long everyMs) {
      this.bb = bb;
      this.save = save;
      this.log = log;
      this.clock = clock;
      this.name = name;
      this.onChange = onChange;
      this.everyMs = everyMs;
    }

    synchronized boolean sending() {
      return sending;
    }

    /** Links the transcript to a thread he has, after bb confirmed it exists. */
    void link(LiveTranscript.Transcript t, String idOrLink, int assistant) throws Exception {
      String id = BbBridge.threadId(idOrLink);
      if (id.isEmpty()) throw new IOException(tr("That isn't a bb thread link or id (it starts with thr_)."));
      JSONObject s = bb.apply(assistant).run(BbBridge.showSnippet(id));
      if (s.optBoolean("archived")) throw new IOException(tr("That thread is archived in bb. Unarchive it or pick another."));
      t.meeting = new Link(s.optString("id", id), s.optString("title"), assistant, false, t.count(), clock.getAsLong(), false);
      save.accept(t);
      error = pageError = "";
      log.accept("meeting: " + t.id + " linked to " + id);
      onChange.run();
    }

    /**
     * Makes a new thread for the meeting: it starts with the briefing, and gets what's said from
     * now on, like a linked one.
     */
    void startNew(LiveTranscript.Transcript t, int assistant) throws Exception {
      String title = threadTitle(t.startedAt);
      String prompt = briefing(name.get()) + "\n\n[meeting " + t.id + "]";
      JSONObject r = bb.apply(assistant).run(spawnSnippet(title, prompt));
      String id = r.optString("id");
      if (id.isEmpty()) throw new IOException(tr("bb didn't say which thread it created."));
      t.meeting = new Link(id, r.optString("title", title), assistant, true, t.count(), clock.getAsLong(), true);
      save.accept(t);
      error = pageError = "";
      log.accept("meeting: " + t.id + " has a new thread " + id);
      onChange.run();
    }

    void unlink(LiveTranscript.Transcript t) {
      if (t.meeting == null) return;
      log.accept("meeting: " + t.id + " unlinked from " + t.meeting.threadId);
      t.meeting = null;
      save.accept(t);
      error = pageError = "";
      onChange.run();
    }

    /** Whether what's new should go now: there is something new, and the last send was at least everyMs ago. */
    synchronized boolean due(LiveTranscript.Transcript t) {
      Link m = t.meeting;
      return m != null && !m.ended && !sending && t.count() > m.sent && clock.getAsLong() - m.sentAt >= everyMs;
    }

    /** At most this long a message to the agent (bb's run tool takes 100,000 characters of code). */
    static final int MAX_CHARS = 90_000;

    /**
     * Sends the turns not sent yet. A failure is shown, and they go with the next send. A long
     * backlog goes in parts. The end ("[meeting ended]") waits for a send on its way; any other
     * send then is refused, saying so.
     */
    void send(LiveTranscript.Transcript t, boolean now, boolean ended, LiveTranscript.Partial partial) throws Exception {
      Link m = t.meeting;
      if (m == null) throw new IOException(tr("This transcript has no meeting agent."));
      synchronized (this) {
        if (ended) {
          long until = System.currentTimeMillis() + 120_000;
          while (sending && System.currentTimeMillis() < until) wait(1000);
        }
        if (sending) throw new IOException(tr("The last part is still on its way to the agent."));
        if (m.ended && !ended) throw new IOException(tr("This meeting has ended: its agent got everything."));
        sending = true;
      }
      onChange.run();
      try {
        while (true) {
          List<LiveTranscript.Turn> all = t.turns();
          int from = Math.min(m.sent, all.size()), upTo = all.size();
          String msg = update(t, all.subList(from, upTo), now, ended, partial, name.get());
          // Too long for bb: the oldest part first, the rest right after.
          while (msg.length() > MAX_CHARS && upTo - from > 1) {
            upTo = from + (upTo - from) / 2;
            msg = update(t, all.subList(from, upTo), false, false, null, name.get());
          }
          boolean last = upTo == all.size();
          bb.apply(m.assistant).tell(m.threadId, msg);
          log.accept("meeting: sent " + (upTo - from) + " turns of " + t.id + " to " + m.threadId + (last && now ? " (now)" : "") + (last && ended ? " (ended)" : ""));
          m.sent = upTo;
          m.sentAt = clock.getAsLong();
          m.briefed = true;
          if (last && ended) m.ended = true;
          error = "";
          save.accept(t);
          if (last) break;
        }
      } catch (Exception ex) {
        error = tr("The transcript didn't reach the meeting agent: %1$s", String.valueOf(ex.getMessage()));
        log.accept("meeting: " + error);
        throw ex;
      } finally {
        synchronized (this) {
          sending = false;
          notifyAll();
        }
        onChange.run();
      }
    }

    /** The agent's page, if it or its artifact link changed since the ones shown; null otherwise. */
    Page page(LiveTranscript.Transcript t) throws Exception {
      Link m = t.meeting;
      if (m == null) return null;
      JSONObject r;
      try {
        r = bb.apply(m.assistant).run(pageSnippet(m.threadId, m.pageSha));
        pageError = "";
      } catch (Exception ex) {
        pageError = tr("The agent's page didn't load: %1$s", String.valueOf(ex.getMessage()));
        log.accept("meeting: " + pageError);
        throw ex;
      }
      boolean same = r.optBoolean("same");
      String artifact = r.optString("artifact");
      if (r.optBoolean("missing") || same && artifact.equals(m.artifact)) return null;
      if (!same) m.pageSha = r.optString("sha");
      m.artifact = artifact;
      save.accept(t);
      return new Page(same ? null : r.optString("html"), artifact);
    }
  }
}
