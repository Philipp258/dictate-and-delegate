package app.driftdictation;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Meeting mode (ported from the Mac's meeting.test.js): linking a transcript to a bb thread, what
 * goes to its agent and when, and reading the page the agent keeps; and Android's own: a new
 * thread for the meeting, two assistants, a send already on its way.
 */
public class MeetingTest {
  /** A bb that knows its threads, keeps what was told and spawned, and answers the snippets the feed runs. */
  static class FakeBb implements Meeting.Bb {
    final List<String[]> told = new ArrayList<>();
    final List<String[]> spawned = new ArrayList<>();
    final Map<String, String> files = new HashMap<>();
    boolean failTell, failRun, archived;
    String name = "bb";

    public JSONObject run(String code) throws Exception {
      if (failRun) throw new java.io.IOException("bb isn't reachable right now (HTTP 502). Is your computer on and bb running?");
      if (code.contains("[\"thread\",\"show\",")) {
        String id = find("\\[\"thread\",\"show\",\"([^\"]+)\"", code);
        return new JSONObject().put("id", id).put("title", "Weekly sync").put("status", "idle").put("archived", archived);
      }
      if (code.contains("[\"thread\",\"spawn\"")) {
        String title = new JSONObject("{\"t\":" + find("\"--title\",(\"(?:[^\"\\\\]++|\\\\.)*+\")", code) + "}").getString("t");
        String prompt = new JSONObject("{\"t\":" + find("\\{stdin: (\"(?:[^\"\\\\]++|\\\\.)*+\")\\}", code) + "}").getString("t");
        spawned.add(new String[] {title, prompt});
        return new JSONObject().put("id", "thr_new" + spawned.size()).put("title", title).put("status", "running");
      }
      if (code.contains("[\"status\"]")) {
        String id = find("\"/thread-storage/\" \\+ \"([^\"]+)\"", code);
        String sha = find("f\\.sha256 === \"([^\"]*)\"", code);
        String page = files.get("/data/thread-storage/" + id + "/meeting.html");
        if (page == null) return new JSONObject().put("missing", true);
        String link = files.get("/data/thread-storage/" + id + "/meeting-artifact.txt");
        String artifact = link == null ? "" : link.trim();
        String now = "sha-" + page.length();
        if (now.equals(sha)) return new JSONObject().put("same", true).put("artifact", artifact);
        return new JSONObject().put("sha", now).put("html", page).put("artifact", artifact);
      }
      throw new IllegalStateException("unexpected snippet " + code);
    }

    public void tell(String threadId, String message) throws Exception {
      if (failTell) throw new java.io.IOException("bb is unreachable");
      told.add(new String[] {threadId, message});
    }

    private static String find(String regex, String in) {
      Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(in);
      assertTrue("no " + regex + " in " + in, m.find());
      return m.group(1);
    }
  }

  private static LiveTranscript.Transcript transcript() {
    return new LiveTranscript.Transcript("20261208-140000", at(0));
  }

  static long at(int min) {
    return java.time.LocalDateTime.of(2026, 12, 8, 14, min).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
  }

  private final AtomicLong clock = new AtomicLong(at(0));
  private final List<LiveTranscript.Transcript> saves = new ArrayList<>();

  private Meeting.Feed feed(FakeBb... bbs) {
    return new Meeting.Feed(a -> bbs[a], saves::add, line -> {}, clock::get, () -> "Philipp", () -> {}, Meeting.EVERY_MS);
  }

  private static void say(LiveTranscript.Transcript t, String speaker, String text, int min) {
    t.add(new LiveTranscript.Turn(speaker, text, at(min)));
  }

  @Test
  public void linkingChecksTheThreadAndSendsOnlyWhatIsSaidAfterIt() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    say(t, "A", "Before the link.", 0);
    feed.link(t, "https://x.getbb.app/threads/thr_abc123", 0);
    assertEquals("thr_abc123", t.meeting.threadId);
    assertEquals("Weekly sync", t.meeting.title);
    assertEquals(1, t.meeting.sent);
    assertFalse(t.meeting.created);
    assertEquals(1, saves.size());
    Exception e = assertThrows(Exception.class, () -> feed.link(transcript(), "hello", 0));
    assertTrue(e.getMessage(), e.getMessage().contains("isn't a bb thread link or id"));
  }

  @Test
  public void anArchivedThreadIsRefused() {
    FakeBb bb = new FakeBb();
    bb.archived = true;
    LiveTranscript.Transcript t = transcript();
    Exception e = assertThrows(Exception.class, () -> feed(bb).link(t, "thr_old1", 0));
    assertTrue(e.getMessage().contains("archived"));
    assertNull(t.meeting);
  }

  @Test
  public void whatIsNewGoesEveryThreeMinutesWithTheBriefingFirst() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "Let us plan the release.", 1);
    clock.set(at(2));
    assertFalse(feed.due(t));
    clock.set(at(3));
    assertTrue(feed.due(t));
    feed.send(t, false, false, null);
    assertEquals(1, bb.told.size());
    String first = bb.told.get(0)[1];
    assertTrue(first, first.startsWith("[meeting started] Dictate & Delegate records a meeting on Philipp's phone"));
    assertTrue(first.contains("$BB_THREAD_STORAGE/meeting.html"));
    assertTrue(first.matches("(?s).*claude\\.ai artifact.*\\$BB_THREAD_STORAGE/meeting-artifact\\.txt.*"));
    assertTrue(first, first.endsWith("[meeting 20261208-140000] [transcript 14:01–14:01]\n\n**Speaker A** (14:01)\n\nLet us plan the release."));

    // Three minutes after the last send, and only with something new.
    say(t, "B", "Friday works.", 4);
    clock.set(at(5));
    assertFalse(feed.due(t));
    clock.set(at(6));
    assertTrue(feed.due(t));
    feed.send(t, false, false, null);
    assertEquals("[meeting 20261208-140000] [transcript 14:04–14:04]\n\n**Speaker B** (14:04)\n\nFriday works.", bb.told.get(1)[1]);
    clock.set(at(20));
    assertFalse(feed.due(t));
  }

  @Test
  public void sendNowGoesAtOnceWithTheWordsStillBeingSpoken() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    feed.send(t, true, false, new LiveTranscript.Partial("1:3", "B", "can you look up the"));
    assertTrue(bb.told.get(0)[1].endsWith("[meeting 20261208-140000] [sent now]\n\nNothing new was said since the last message.\n\nStill speaking: **Speaker B**: can you look up the"));
  }

  @Test
  public void aFailedSendIsShownAndItsTurnsGoWithTheNext() throws Exception {
    FakeBb bb = new FakeBb();
    bb.failTell = true;
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "One.", 1);
    Exception e = assertThrows(Exception.class, () -> feed.send(t, false, false, null));
    assertEquals("bb is unreachable", e.getMessage());
    assertEquals("The transcript didn't reach the meeting agent: bb is unreachable", feed.error);
    assertEquals(0, t.meeting.sent);
    assertFalse(feed.sending());
    clock.set(at(4));
    assertTrue("due again at the next tick", feed.due(t));
    bb.failTell = false;
    say(t, "A", "Two.", 2);
    feed.send(t, false, true, null);
    assertTrue(bb.told.get(0)[1], bb.told.get(0)[1].endsWith("[transcript 14:01–14:02] [meeting ended]\n\n**Speaker A** (14:01)\n\nOne.\n\nTwo."));
    assertTrue("the briefing still goes first", bb.told.get(0)[1].startsWith("[meeting started]"));
    assertEquals("", feed.error);
    assertEquals(2, t.meeting.sent);
  }

  @Test
  public void thePageAndItsArtifactLinkAreReadFromTheThreadStorageOnlyWhenTheyChanged() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    assertNull(feed.page(t)); // Not written yet.
    bb.files.put("/data/thread-storage/thr_abc123/meeting.html", "<h1>Release</h1>");
    assertEquals(new Meeting.Page("<h1>Release</h1>", ""), feed.page(t));
    assertNull(feed.page(t)); // The same page.
    bb.files.put("/data/thread-storage/thr_abc123/meeting-artifact.txt", "https://claude.ai/artifact/abc\n");
    assertEquals(new Meeting.Page(null, "https://claude.ai/artifact/abc"), feed.page(t)); // Only the link is new.
    assertEquals("https://claude.ai/artifact/abc", t.meeting.artifact);
    assertNull(feed.page(t));
  }

  @Test
  public void aPageThatDoesNotLoadSaysWhy() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    bb.failRun = true;
    assertThrows(Exception.class, () -> feed.page(t));
    assertTrue(feed.pageError, feed.pageError.startsWith("The agent's page didn't load: bb isn't reachable right now (HTTP 502)"));
    bb.failRun = false;
    assertNull(feed.page(t));
    assertEquals("", feed.pageError);
  }

  @Test
  public void aNewThreadStartsWithTheBriefingAndGetsWhatIsSaidFromThenOn() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    say(t, "A", "Before the thread.", 0);
    clock.set(at(1));
    feed.startNew(t, 0);
    assertEquals(1, bb.spawned.size());
    assertEquals("Meeting, Tue 8 Dec, 14:00", bb.spawned.get(0)[0]);
    String prompt = bb.spawned.get(0)[1];
    assertTrue(prompt, prompt.startsWith("[meeting started] Dictate & Delegate records a meeting on Philipp's phone"));
    assertTrue(prompt, prompt.endsWith("\n\n[meeting 20261208-140000]"));
    assertFalse("nothing said before goes", prompt.contains("Before the thread."));
    assertEquals("thr_new1", t.meeting.threadId);
    assertTrue(t.meeting.created);
    assertTrue("the briefing went with the thread", t.meeting.briefed);
    assertEquals(1, t.meeting.sent);
    say(t, "B", "Let's begin.", 2);
    clock.set(at(4));
    feed.send(t, false, false, null);
    assertEquals("thr_new1", bb.told.get(0)[0]);
    assertEquals("[meeting 20261208-140000] [transcript 14:02–14:02]\n\n**Speaker B** (14:02)\n\nLet's begin.", bb.told.get(0)[1]);
  }

  @Test
  public void aNewThreadBbCouldNotMakeLeavesNoLink() {
    FakeBb bb = new FakeBb();
    bb.failRun = true;
    LiveTranscript.Transcript t = transcript();
    Exception e = assertThrows(Exception.class, () -> feed(bb).startNew(t, 0));
    assertTrue(e.getMessage().contains("HTTP 502"));
    assertNull(t.meeting);
    assertTrue(saves.isEmpty());
  }

  @Test
  public void theMeetingGoesToTheBbOfTheAssistantItWasStartedWith() throws Exception {
    FakeBb personal = new FakeBb(), work = new FakeBb();
    Meeting.Feed feed = feed(personal, work);
    LiveTranscript.Transcript t = transcript();
    feed.startNew(t, 1);
    say(t, "A", "Work talk.", 1);
    feed.send(t, true, false, null);
    assertTrue(personal.spawned.isEmpty());
    assertTrue(personal.told.isEmpty());
    assertEquals(1, work.spawned.size());
    assertEquals(1, work.told.size());
    // Kept with the transcript: after a restart it still goes to Work.
    LiveTranscript.Transcript back = LiveTranscript.Transcript.from(t.json());
    assertEquals(1, back.meeting.assistant);
    assertEquals("thr_new1", back.meeting.threadId);
    assertTrue(back.meeting.created);
    assertTrue(back.meeting.briefed);
    assertEquals(1, back.meeting.sent);
    assertEquals(1, back.turns().size());
  }

  @Test
  public void aSecondSendWhileOneIsOnItsWayIsRefusedAndSaysSo() throws Exception {
    java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
    FakeBb bb =
        new FakeBb() {
          @Override
          public void tell(String threadId, String message) throws Exception {
            inside.countDown();
            release.await();
            super.tell(threadId, message);
          }
        };
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "One.", 1);
    Thread first = new Thread(() -> {
      try {
        feed.send(t, true, false, null);
      } catch (Exception ignored) {
        /* Checked below. */
      }
    });
    first.start();
    inside.await();
    assertTrue(feed.sending());
    clock.set(at(10));
    assertFalse("not due while one is on its way", feed.due(t));
    Exception e = assertThrows(Exception.class, () -> feed.send(t, true, false, null));
    assertEquals("The last part is still on its way to the agent.", e.getMessage());
    release.countDown();
    first.join();
    assertEquals(1, bb.told.size());
    assertFalse(feed.sending());
  }

  @Test
  public void unlinkingStopsTheFeedAndKeepsTheTranscript() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "One.", 1);
    feed.unlink(t);
    assertNull(t.meeting);
    clock.set(at(10));
    assertFalse(feed.due(t));
    assertEquals(1, t.turns().size());
    assertThrows(Exception.class, () -> feed.send(t, true, false, null));
  }

  @Test
  public void afterMeetingEndedNothingMoreGoes() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "Bye.", 1);
    feed.send(t, false, true, null);
    assertTrue(t.meeting.ended);
    say(t, "A", "Late words.", 2);
    clock.set(at(30));
    assertFalse(feed.due(t));
    assertThrows(Exception.class, () -> feed.send(t, false, false, null));
    assertEquals(1, bb.told.size());
    assertTrue(LiveTranscript.Transcript.from(t.json()).meeting.ended);
  }

  @Test
  public void theEndWaitsForASendOnItsWay() throws Exception {
    java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
    FakeBb bb =
        new FakeBb() {
          @Override
          public void tell(String threadId, String message) throws Exception {
            if (told.isEmpty()) {
              inside.countDown();
              release.await();
            }
            super.tell(threadId, message);
          }
        };
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    say(t, "A", "One.", 1);
    Thread first = new Thread(() -> {
      try {
        feed.send(t, false, false, null);
      } catch (Exception ignored) {
        /* Checked below. */
      }
    });
    first.start();
    inside.await();
    say(t, "A", "Two.", 2);
    Thread end = new Thread(() -> {
      try {
        feed.send(t, false, true, null);
      } catch (Exception ignored) {
        /* Checked below. */
      }
    });
    end.start();
    Thread.sleep(100);
    release.countDown();
    first.join();
    end.join();
    assertEquals(2, bb.told.size());
    assertTrue(bb.told.get(1)[1], bb.told.get(1)[1].endsWith("[transcript 14:02–14:02] [meeting ended]\n\n**Speaker A** (14:02)\n\nTwo."));
  }

  @Test
  public void aLongBacklogGoesInPartsTheEndWithTheLast() throws Exception {
    FakeBb bb = new FakeBb();
    Meeting.Feed feed = feed(bb);
    LiveTranscript.Transcript t = transcript();
    feed.link(t, "thr_abc123", 0);
    String words = "word ".repeat(2000);
    for (int i = 0; i < 40; i++) say(t, i % 2 == 0 ? "A" : "B", words + i, 1);
    feed.send(t, false, true, null);
    assertTrue(bb.told.size() > 1);
    for (String[] m : bb.told) assertTrue(m[1].length() <= Meeting.Feed.MAX_CHARS);
    for (int i = 0; i < bb.told.size() - 1; i++) assertFalse(bb.told.get(i)[1].contains("] [meeting ended]"));
    assertTrue(bb.told.get(bb.told.size() - 1)[1].contains("] [meeting ended]"));
    assertTrue(bb.told.get(bb.told.size() - 1)[1].endsWith(words.trim() + " 39") || bb.told.get(bb.told.size() - 1)[1].endsWith(words + "39"));
    assertEquals(40, t.meeting.sent);
    assertTrue(t.meeting.ended);
  }
}
