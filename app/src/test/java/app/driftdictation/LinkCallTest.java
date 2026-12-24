package app.driftdictation;

import static app.driftdictation.HandsFreeTest.until;
import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Whole calls: the session over a real link to a server that is cut, refuses or is gone (invariants 1, 7 and 14). */
public class LinkCallTest {
  static final String CALL = "call-0001";

  private FakeLink server;
  private HandsFreeTest.Fake f;
  private LinkClient link;
  private volatile String disk = "";
  /** What became notes, and what arrived with nobody waiting for it any more. */
  private final List<String> notes = new CopyOnWriteArrayList<>(), late = new CopyOnWriteArrayList<>();

  @Before
  public void start() throws Exception {
    LinkClient.AGAIN_MS = new long[] {0, 20, 40, 40, 40};
    LinkClient.ANSWER_MS = new long[] {1_000, 2_000, 4_000};
    LinkClient.GONE_MS = 60;
    server = new FakeLink();
  }

  @After
  public void stop() throws Exception {
    if (link != null) link.stop();
    server.close();
    LinkClient.AGAIN_MS = new long[] {0, 1_000, 2_000, 5_000, 10_000};
    LinkClient.ANSWER_MS = new long[] {5_000, 10_000, 20_000};
    LinkClient.GONE_MS = 2_000;
    assertEquals(List.of(), server.wrong);
  }

  /** A call begins, wired as Link does it. */
  private void call(String... transcripts) throws Exception {
    disk = "";
    notes.clear();
    late.clear();
    f = new HandsFreeTest.Fake(transcripts);
    HandsFreeSession s = f.session;
    s.cues = c -> {
      f.cues.add(c);
      return false; // It makes no sound: the microphone needn't wait for it.
    };
    link =
        new LinkClient(
            LinkClient.Address.parse(server.link()), "android", "4.0.0", "Test phone",
            new LinkClient.Disk() {
              public String load() {
                return disk;
              }

              public void save(String state, boolean hard) {
                disk = state;
              }
            },
            new LinkClient.Listener() {
              public boolean key(String key) {
                return true;
              }

              public void welcome(String name, String open, List<String> accepts) {}

              public void connection(boolean up, String why) {
                s.reaching(false);
                s.connectionGone(up ? "" : why, true);
              }

              public void say(long n, String to, String call, String text, long at, boolean late) {
                if (call.equals(CALL)) s.reply(to, text, f.now.get(), n, to.isEmpty(), late);
              }

              public boolean insert(long n, String to, String title, String text, long at) {
                s.inserted(to);
                return true;
              }

              public void done(String to) {
                s.done(to);
              }

              public void failed(String to, String why, boolean again) {
                s.failed(to, why);
              }

              public void state(String to, String what, String why) {}

              public void arrived(JSONObject said, long made) {
                late.add(said.optString("text"));
                s.arrived(said.optString("id"));
              }

              public boolean stays(JSONObject said, long made, String why) {
                notes.add(said.optString("text") + ": " + why);
                s.stays(said.optString("id"), why);
                return true;
              }

              public void meeting(String id, String why) {}

              public void page(String meeting, String html, String open) {}
            },
            () -> System.nanoTime() / 1_000_000);
    f.link = link;
    link.callStarted(CALL, 1);
    f.quiet(1000);
  }

  private void hangUp() throws IOException {
    f.session.end();
    f.session.awaitDelivered(10_000);
    link.callEnded(CALL, 9, f.session.endMissed());
    link.release(LinkClient.CALL);
  }

  private static String missed(JSONObject frame) throws Exception {
    List<String> out = new ArrayList<>();
    JSONArray m = frame.optJSONArray("missed");
    for (int i = 0; m != null && i < m.length(); i++) out.add(m.getJSONObject(i).getLong("n") + (m.getJSONObject(i).isNull("upTo") ? " ?" : " '" + m.getJSONObject(i).getString("upTo") + "'"));
    return String.join(", ", out);
  }

  /** Answers in two sentences and is done, like an assistant that writes while it's read aloud. */
  private void answering() {
    server.onTaken = m -> {
      if (!m.optString("t").equals("said")) return;
      server.item("say", m.optString("id"), CALL, "First, " + m.optString("text"));
      server.item("say", m.optString("id"), CALL, "Second, " + m.optString("text"));
      server.item("done", m.optString("id"), null, null);
    };
  }

  /** The connection is cut at every frame of the call, before it's taken and after: nothing is lost, said or played twice. */
  @Test
  public void aCallCutBeforeEveryFrame() throws Exception {
    cutAtEveryFrame(true);
  }

  @Test
  public void aCallCutAfterEveryFrame() throws Exception {
    cutAtEveryFrame(false);
  }

  private void cutAtEveryFrame(boolean before) throws Exception {
    LinkClient.GONE_MS = 60_000; // Back before it's worth a word (a spoken one pauses the microphone).
    for (int at = 0; at < 9; at++) {
        String when = "cut at " + at;
        server.close();
        server = new FakeLink();
        answering();
        AtomicInteger seen = new AtomicInteger();
        int cut = at;
        java.util.function.Predicate<JSONObject> now = m -> seen.getAndIncrement() == cut;
        if (before) server.cutBefore = now;
        else server.cutAfter = now;
        call("Hello. Over.", "And now? Over.");
        f.talk();
        until(f, () -> f.plays.get() == 1);
        f.done.run();
        until(f, () -> f.plays.get() == 2);
        f.done.run();
        assertEquals(when + ": one answer, one sound", 1, f.cues.stream().filter(c -> c == HandsFreeSession.Cue.REPLY).count());
        f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
        f.talk();
        until(f, () -> f.plays.get() == 3);
        f.done.run();
        until(f, () -> f.plays.get() == 4);
        f.done.run();
        hangUp();
        server.until("call ended");
        assertEquals(when, List.of("First, Hello.", "Second, Hello.", "First, And now?", "Second, And now?"), f.spoken);
        assertEquals(when, List.of("call started", "said Hello.", "said And now?", "call ended"), server.story().stream().filter(l -> !l.startsWith("heard")).toList());
        assertEquals(when + ": all of it was heard", "", missed(server.taken("said").get(1)) + missed(server.taken("call").get(1)));
        assertEquals(when, List.of(), notes);
        link.stop();
        assertEquals(when, List.of(), server.wrong);
    }
  }

  @Test
  public void whatYouSayWithoutAConnectionGoesByItselfInTheSameCall() throws Exception {
    call("Hello. Over.", "Are you there? Over.");
    answering();
    until(link::connected);
    server.down = true;
    server.cut();
    f.talk();
    until(f, () -> HandsFreeTest.reasons(f).contains("Not sent yet"));
    f.talk();
    Thread.sleep(500);
    assertNotEquals("it's on the call's screen", "", f.session.trouble());
    assertNotEquals("the call goes on", HandsFreeSession.State.ENDED, f.session.state());
    assertTrue("kept: " + disk, disk.contains("Hello.") && disk.contains("Are you there?"));
    server.down = false;
    server.until("said Are you there?");
    assertEquals(List.of("call started", "said Hello.", "said Are you there?"), server.story().subList(0, 3));
    until(f, () -> f.session.trouble().isEmpty());
    until(f, () -> f.plays.get() == 1);
    assertEquals("the older answer is outdated: you have said more since", "First, Are you there?", f.spoken.get(0));
    assertEquals(List.of(), notes);
  }

  @Test
  public void aRefusedMessageIsInYourTurnAgainAndGoesOnceWithTheNext() throws Exception {
    call("Hello. Over.", "Try again. Over.");
    server.refuse = m -> m.optString("t").equals("said") ? "the disk is full" : null;
    f.talk();
    until(f, () -> f.session.pending().equals("Hello."));
    assertTrue(HandsFreeTest.reasons(f), HandsFreeTest.reasons(f).contains("the disk is full"));
    server.refuse = m -> null;
    f.talk();
    server.until("said Hello. Try again.");
    hangUp();
    server.until("call ended");
    assertEquals(List.of("call started", "said Hello. Try again.", "call ended"), server.story());
    assertEquals(List.of(), notes);
  }

  @Test
  public void refusedOnceTheCallIsOverItBecomesANote() throws Exception {
    call("Hello. Over.");
    until(link::connected);
    server.until("call started");
    server.down = true;
    server.cut();
    f.talk();
    until(f, () -> HandsFreeTest.reasons(f).contains("Not sent yet"));
    hangUp();
    assertTrue("the bar says so instead of Ended", f.session.notThereYet());
    server.refuse = m -> m.optString("t").equals("said") ? "no" : null;
    link.hold("job", 0);
    server.down = false;
    FakeLink.until("a note, once", () -> notes.equals(List.of("Hello.: no")));
    server.until("call ended");
    assertFalse(f.session.notThereYet());
    until(() -> !disk.contains("Hello.")); // It doesn't go again.
    assertEquals(0, server.taken("said").size());
  }

  /** To you it's one answer: talking over it drops the rest, also what of it comes after; the message tells how far you heard. */
  @Test
  public void talkingOverAnAnswerDropsTheRestOfItAndTellsWhatPlayed() throws Exception {
    call("Hello. Over.", "Wait, stop that", "Wait, stop that. Over.", "");
    f.talk();
    server.until("said Hello.");
    String id = server.taken("said").get(0).getString("id");
    long one = server.item("say", id, CALL, "The flight leaves at nine."), two = server.item("say", id, CALL, "The train costs forty euros in all."), three = server.item("say", id, CALL, "The bus is cheaper.");
    until(f, () -> f.plays.get() == 1);
    f.done.run();
    until(f, () -> f.plays.get() == 2);
    f.heardChars = "The train costs".length();
    for (int i = 0; i < 100; i++) f.session.frame(HandsFreeTest.frame(i % 7 == 0 ? 700 : 300));
    assertTrue(HandsFreeTest.talkOverUntilStopped(f, 8000, 200) > 0);
    long four = server.item("say", id, CALL, "Shall I book it?");
    server.item("done", id, null, null);
    until(f, () -> f.session.endMissed().stream().anyMatch(m -> m.n() == four)); // It came before your message goes, which tells of it.
    f.quiet(1200);
    until(f, () -> server.taken("said").size() == 2);
    hangUp();
    server.until("call ended");
    assertEquals("nothing after it played", 2, f.spoken.size());
    assertTrue(server.story().toString(), server.story().contains("heard [" + one + "]"));
    assertEquals(two + " 'The train costs', " + three + " '', " + four + " ''", missed(server.taken("said").get(1)));
    assertEquals("told once", "", missed(server.taken("call").get(1)));
  }

  @Test
  public void anAnswerThatCannotComeIsSaidAndTheCallGoesOn() throws Exception {
    call("Hello. Over.", "Again. Over.");
    f.talk();
    server.until("said Hello.");
    server.item(new JSONObject().put("t", "failed").put("to", server.taken("said").get(0).getString("id")).put("why", "the usage limit is reached").put("again", false));
    until(f, () -> HandsFreeTest.reasons(f).contains("the usage limit is reached"));
    f.now.addAndGet(60_000); // It was said aloud: the microphone was off meanwhile.
    answering();
    f.talk();
    until(f, () -> f.plays.get() == 1);
    assertEquals("First, Again.", f.spoken.get(0));
  }

  @Test
  public void hangingUpBeforeTheAnswerTellsOfWhatCameAndWasntHeard() throws Exception {
    call("Hello. Over.");
    f.talk();
    server.until("said Hello.");
    f.session.end();
    long n = server.item("say", server.taken("said").get(0).getString("id"), CALL, "Too late.");
    Thread.sleep(200);
    hangUp();
    server.until("call ended");
    assertEquals(n + " ''", missed(server.taken("call").get(1)));
    assertEquals("never read after the end", List.of(), f.spoken);
  }

  @Test
  public void newsFromBeforeYourMessageIsntPlayedAfterAnOutage() throws Exception {
    call("Hello. Over.");
    until(link::connected);
    server.until("call started");
    server.down = true;
    server.cut();
    long n = server.item("say", null, CALL, "Old news from before.");
    f.talk();
    until(f, () -> HandsFreeTest.reasons(f).contains("Not sent yet"));
    server.down = false;
    server.until("said Hello.");
    for (int i = 0; i < 40 && f.plays.get() == 0; i++) {
      f.quiet(100);
      Thread.sleep(50);
    }
    assertEquals(List.of(), new ArrayList<>(f.spoken));
    assertEquals("the next message says it didn't play", List.of(n), f.session.endMissed().stream().map(LinkClient.Missed::n).toList());
  }
}
