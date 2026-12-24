package app.driftdictation;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import org.junit.Test;

/**
 * Drums played while an answer is read aloud: the answer comes
 * in pieces, and each hit that still rang as a piece ended held the next one for up to 3 s. A sound
 * between two pieces is what it is over one: only words of yours stop the answer.
 */
public class HandsFreeDrumsTest {
  private static final List<String> PIECES = List.of("The first shed costs about two thousand euros.", "The second one comes in two weeks.",
      "Jonas brings the gravel for its base.", "You decide on Friday.");

  /** A drum pattern: hits every beatMs, each a loud burst of noise and a low tone dying away within about 0.2 s. */
  private static Supplier<byte[]> drums(int beatMs) {
    java.util.Random random = new java.util.Random(7);
    int[] i = {0};
    return () -> {
      byte[] f = new byte[640];
      for (int k = 0; k < 320; k++, i[0]++) {
        int t = i[0] % (16 * beatMs);
        double noise = random.nextDouble() * 2 - 1;
        int v = (int) (14000 * Math.exp(-t / 900.0) * (0.6 * noise + 0.4 * Math.sin(2 * Math.PI * 90 * t / 16000)) + 60 * noise);
        f[2 * k] = (byte) v;
        f[2 * k + 1] = (byte) (v >> 8);
      }
      return f;
    };
  }

  /** The microphone hears this for ms; the clock goes with it. */
  private static void hears(HandsFreeTest.Fake f, Supplier<byte[]> source, int ms) {
    for (int i = 0; i < ms / 20; i++) {
      f.now.addAndGet(20);
      f.session.frame(source.get());
    }
  }

  private static void until(java.util.function.BooleanSupplier c, HandsFreeTest.Fake f) throws Exception {
    for (int i = 0; i < 250 && !c.getAsBoolean(); i++) Thread.sleep(20);
    assertTrue(String.join("\n", f.log), c.getAsBoolean());
  }

  /** A message of yours went, and these pieces answer it; the first plays. */
  private static HandsFreeTest.Fake answering(String... written) throws Exception {
    return answering(PIECES, written);
  }

  private static HandsFreeTest.Fake answering(List<String> pieces, String... written) throws Exception {
    HandsFreeTest.Fake f = new HandsFreeTest.Fake("Tell me about the sheds over");
    f.quiet(1000);
    f.talk();
    until(() -> f.sent.size() == 1, f);
    f.transcripts.addAll(List.of(written));
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1500);
    for (String p : pieces) f.say("r1", p);
    if (pieces.isEmpty()) return f;
    until(() -> f.plays.get() == 1, f);
    until(() -> f.log.stream().filter(l -> l.contains("voice ready")).count() == pieces.size(), f);
    return f;
  }

  /** The pieces play one after the other while the drums go on: how long each next one was kept waiting. */
  private static List<Integer> gaps(HandsFreeTest.Fake f, Supplier<byte[]> source) {
    List<Integer> out = new ArrayList<>();
    for (int n = 1; n < PIECES.size(); n++) {
      hears(f, source, 2000);
      f.done.run();
      int ms = 0;
      for (; f.spoken.size() == n && ms < 8000; ms += 20) hears(f, source, 20);
      out.add(ms);
    }
    return out;
  }

  private static void dontHoldTheNextPiece(int beatMs) throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    Supplier<byte[]> d = drums(beatMs);
    f.done.run(); // The first began before live transcription was there.
    hears(f, d, 20);
    f.log.clear();
    List<Integer> gaps = new ArrayList<>();
    for (int n = 2; n < PIECES.size(); n++) {
      hears(f, d, 2000);
      f.done.run();
      int ms = 0;
      for (; f.spoken.size() == n && ms < 8000; ms += 20) hears(f, d, 20);
      gaps.add(ms);
    }
    assertEquals(String.join("\n", f.log), List.of(0, 0), gaps);
    assertFalse(f.stopped);
    assertFalse(f.log.stream().anyMatch(l -> l.contains("Reply waits")));
    assertEquals(PIECES, f.spoken);
    assertTrue(live.loud.get() > 0);
  }

  @Test
  public void fastDrumsDontHoldTheNextPiece() throws Exception {
    dontHoldTheNextPiece(200);
  }

  @Test
  public void steadyDrumsDontHoldTheNextPiece() throws Exception {
    dontHoldTheNextPiece(500);
  }

  @Test
  public void sparseDrumsDontHoldTheNextPiece() throws Exception {
    dontHoldTheNextPiece(1900);
  }

  @Test
  public void withoutLiveTranscriptionDrumsDontHoldTheNextPieceEitherAndWordsWrittenDownStopIt() throws Exception {
    HandsFreeTest.Fake f = answering(Collections.nCopies(12, "").toArray(new String[0]));
    assertEquals(String.join("\n", f.log), List.of(0, 0, 0), gaps(f, drums(400)));
    f.transcripts.clear();
    f.transcripts.addAll(Collections.nCopies(5, "Wait, stop it."));
    for (int i = 0; i < 60 && !f.stopped; i++) {
      hears(f, drums(300), 100);
      Thread.sleep(10);
    }
    assertTrue(String.join("\n", f.log), f.stopped);
  }

  /** Live transcription is there and the second piece plays, its sounds going to it. */
  private static HandsFreeTest.FakeLive second(HandsFreeTest.Fake f) throws Exception {
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    f.done.run();
    until(() -> f.plays.get() == 2, f);
    return live;
  }

  @Test
  public void wordsBetweenTheHitsStopTheAnswerAtOnceInAnyPiece() throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 2000);
    f.done.run();
    assertEquals(3, f.spoken.size());
    hears(f, d, 600);
    f.heardChars = 12;
    live.say("Hold on, which");
    assertTrue(String.join("\n", f.log), f.stopped);
    hears(f, d, 5000);
    f.session.tick();
    Thread.sleep(50);
    assertEquals("your turn: nothing plays through the drums", 3, f.spoken.size());
  }

  @Test
  public void wordsBegunAsOnePieceEndsStopTheNext() throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 2000);
    live.say("Wait");
    assertFalse(f.stopped);
    hears(f, d, 200);
    int discards = live.discards.get();
    f.done.run();
    assertEquals(3, f.spoken.size());
    assertEquals("its beginning stays", discards, live.discards.get());
    f.heardChars = 0;
    live.say("Wait, stop");
    assertTrue(String.join("\n", f.log), f.stopped);
    assertEquals("Wait, stop", f.session.pending());
  }

  @Test
  public void aWordMisheardInTheDrumsLongBeforeDoesntAddUpWithTheNextOne() throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 500);
    live.say("Boom.");
    hears(f, d, 4000);
    f.done.run();
    assertEquals(3, f.spoken.size());
    live.say("Boom. Tick.");
    assertFalse(String.join("\n", f.log), f.stopped);
    live.say("Boom. Tick. Stop.");
    assertTrue(f.stopped);
  }

  @Test
  public void theEchoOfThePieceBeforeHeardLateIsntYou() throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = second(f);
    hears(f, drums(400), 2000);
    f.done.run();
    f.heardChars = 0;
    live.say("comes in two weeks");
    assertFalse(String.join("\n", f.log), f.stopped);
  }

  @Test
  public void aPieceThatComesLatePlaysAtOnceTooWhenTheDrumsHaveGoneOnForLong() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 2));
    second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 4000);
    f.done.run();
    hears(f, d, 1200);
    f.say("r1", PIECES.get(2));
    Thread.sleep(100);
    hears(f, d, 300);
    assertEquals(String.join("\n", f.log), 3, f.spoken.size());
  }

  @Test
  public void newsStillLeavesASoundIts3SecondsToBecomeWords() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 2));
    second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 1000);
    f.done.run();
    f.news("Something else.");
    Thread.sleep(100);
    hears(f, d, 1000);
    assertEquals("it may still be your first words", 2, f.spoken.size());
    hears(f, d, (int) HandsFreeSession.LIVE_LAG_MS - 500);
    assertEquals(String.join("\n", f.log), 3, f.spoken.size());
  }

  @Test
  public void aFirstWordBeforeALatePieceAndTheSecondOverItStopTheAnswer() throws Exception {
    for (int before : new int[] {1000, 5000}) {
      HandsFreeTest.Fake f = answering(PIECES.subList(0, 2));
      HandsFreeTest.FakeLive live = second(f);
      Supplier<byte[]> d = drums(400);
      hears(f, d, before);
      f.done.run();
      hears(f, d, 600);
      live.say("Wait");
      f.say("r1", PIECES.get(2));
      Thread.sleep(100);
      hears(f, d, 400);
      live.say("Wait, stop");
      hears(f, d, 200);
      assertTrue(String.join("\n", f.log), f.stopped || f.spoken.size() == 2);
      assertEquals("Wait, stop", f.session.pending());
    }
  }

  @Test
  public void aLatePieceDoesntStartOverWordsBegunInTheSilenceBeforeIt() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 2));
    second(f);
    f.quiet(500);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1000);
    hears(f, drums(150), 1200);
    f.say("r1", PIECES.get(2));
    Thread.sleep(100);
    hears(f, drums(150), 300);
    assertEquals(String.join("\n", f.log), 2, f.spoken.size());
  }

  @Test
  public void theEchoOfThePieceBeforeDoesntStopALateOne() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 2));
    HandsFreeTest.FakeLive live = second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 4000);
    f.done.run();
    hears(f, d, 300);
    f.say("r1", PIECES.get(2));
    Thread.sleep(100);
    hears(f, d, 300);
    assertEquals(String.join("\n", f.log), 3, f.spoken.size());
    live.say("comes in two weeks");
    assertFalse(String.join("\n", f.log), f.stopped);
  }

  @Test
  public void wordsWrittenDownSlowerThanAPieceLastsStillStopTheAnswer() throws Exception {
    HandsFreeTest.Fake f = answering(Collections.nCopies(30, "Wait, stop it.").toArray(new String[0]));
    java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
    f.slow = slow;
    hears(f, drums(300), 2000); // A check of it is on its way.
    f.done.run();
    assertEquals(2, f.spoken.size());
    f.heardChars = PIECES.get(1).indexOf("in two"); // It has played a while as the words come.
    f.slow = null;
    slow.countDown();
    until(() -> f.stopped, f);
    until(() -> f.log.stream().anyMatch(l -> l.contains("Reply stopped")), f);
    String note = f.endNote();
    assertTrue(note, note.contains("[heard: \"The second one comes\"]"));
  }

  @Test
  public void theSameFirstWordHeardAgainAfterItWasForgottenIsANewOne() throws Exception {
    HandsFreeTest.Fake f = answering();
    HandsFreeTest.FakeLive live = second(f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 500);
    live.say("Wait");
    f.quiet(1500);
    f.now.addAndGet(5000);
    int before = live.discards.get();
    hears(f, d, 1000); // A new sound: the first "Wait" is forgotten.
    assertEquals(before + 1, live.discards.get());
    live.say("Wait");
    hears(f, d, 200);
    f.done.run();
    assertEquals(3, f.spoken.size());
    live.say("Wait, stop");
    assertTrue(String.join("\n", f.log), f.stopped);
  }

  @Test
  public void aWordOfYoursFromBeforeTheAnswerStaysInYourTurnThoughDrumsGoOnIntoALatePiece() throws Exception {
    HandsFreeTest.Fake f = answering(List.of());
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    f.talk();
    live.say("Tomorrow");
    f.quiet(1500);
    Thread.sleep(100);
    f.now.addAndGet(5000);
    f.say("r1", PIECES.get(0));
    until(() -> {
      f.session.tick();
      return f.plays.get() == 1;
    }, f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 4000);
    f.done.run();
    hears(f, d, 1200);
    f.say("r1", PIECES.get(1));
    Thread.sleep(100);
    hears(f, d, 300);
    assertEquals(String.join("\n", f.log), 2, f.spoken.size());
    f.quiet(2000);
    f.done.run();
    Thread.sleep(50);
    assertEquals(String.join("\n", f.log), "Tomorrow", live.text());
    assertEquals(0, live.discards.get());
  }

  @Test
  public void wordsStillBeingWrittenDownAsAHitCarriesTheAnswerOnAreInYourTurnWhenTheyStopIt() throws Exception {
    HandsFreeTest.Fake f = answering(Collections.nCopies(30, "Wait, stop it.").toArray(new String[0]));
    java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
    f.slow = slow;
    f.talk();
    f.quiet(1500);
    int said = f.session.overBytes();
    assertTrue(said > 0);
    hears(f, drums(400), 300);
    f.done.run();
    assertEquals(2, f.spoken.size());
    assertEquals(String.join("\n", f.log), said, f.session.overBytes()); // Still there, to go into your turn.
    f.slow = null;
    slow.countDown();
    until(() -> f.stopped, f);
  }

  @Test
  public void aWordNearTheEndOfAPieceThatBecameYourTurnStaysInItThoughAHitGoesOnIntoALateOne() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 2), "", "", "", "");
    HandsFreeTest.FakeLive live = second(f);
    f.speak();
    live.say("Tomorrow");
    hears(f, () -> new byte[640], 600);
    f.done.run();
    hears(f, () -> new byte[640], 700); // Its pause is over: it's your turn's.
    Thread.sleep(100);
    int before = live.discards.get();
    hears(f, drums(1900), 80);
    f.say("r1", PIECES.get(2));
    Thread.sleep(100);
    hears(f, drums(1900), 300);
    Thread.sleep(50);
    hears(f, () -> new byte[640], 3000);
    until(() -> {
      f.session.tick();
      return f.spoken.size() == 3;
    }, f);
    hears(f, () -> new byte[640], 1500);
    f.done.run();
    Thread.sleep(50);
    assertEquals(String.join("\n", f.log), "Tomorrow", live.text());
    assertEquals(before, live.discards.get());
  }

  /** News of many pieces, with this in the room: how often a reply's sound came, and that no piece waited. */
  private static void newsHasOneSound(Supplier<byte[]> room) throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 1));
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    f.quiet(500);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.GOES_ON_MS + 1000);
    f.quiet(1500);
    List<HandsFreeSession.Cue> cues = new java.util.concurrent.CopyOnWriteArrayList<>();
    f.session.cues = cues::add;
    int pieces = 8;
    for (int i = 0; i < pieces; i++) f.news("Piece " + i + " of what the assistant tells you.");
    until(() -> f.log.stream().filter(l -> l.contains("voice ready")).count() == pieces + 1, f);
    for (int n = 2; n <= pieces + 1; n++) {
      int now = n;
      until(() -> f.spoken.size() == now, f);
      hears(f, room, 2000);
      if (n > pieces) break; // As the last one ends, a sound still going on is yours, and says so.
      f.done.run();
      assertEquals(String.join("\n", f.log), n + 1, f.spoken.size());
    }
    assertEquals(List.of(HandsFreeSession.Cue.REPLY), cues);
    assertFalse(f.stopped);
    assertEquals(0, live.taken.size());
  }

  @Test
  public void newsOfManyPiecesHasOneSoundInAQuietRoom() throws Exception {
    newsHasOneSound(() -> new byte[640]);
  }

  @Test
  public void newsOfManyPiecesHasOneSoundAndPlaysOnOverDrums() throws Exception {
    newsHasOneSound(drums(400));
  }

  @Test
  public void anAnswerHasOneSoundAndNewsAfterItItsOwn() throws Exception {
    for (Supplier<byte[]> room : List.<Supplier<byte[]>>of(() -> new byte[640], drums(400))) {
      HandsFreeTest.Fake f = new HandsFreeTest.Fake("Tell me about the sheds over");
      List<HandsFreeSession.Cue> cues = new java.util.concurrent.CopyOnWriteArrayList<>();
      f.session.cues = cues::add;
      f.quiet(1000);
      f.talk();
      until(() -> f.sent.size() == 1, f);
      new HandsFreeTest.FakeLive(f);
      f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
      f.quiet(1500);
      for (String p : PIECES) f.say("r1", p);
      until(() -> f.log.stream().filter(l -> l.contains("voice ready")).count() == PIECES.size(), f);
      for (int n = 1; n <= PIECES.size(); n++) {
        int now = n;
        until(() -> f.spoken.size() == now, f);
        hears(f, room, 2000);
        if (n == PIECES.size()) f.quiet(3000); // Else the sound still going on is yours, and says so.
        f.done.run();
      }
      assertEquals(List.of(HandsFreeSession.Cue.HEARD, HandsFreeSession.Cue.SENT, HandsFreeSession.Cue.REPLY), cues);
      f.quiet(3000);
      f.news("The gravel is there.");
      f.news("It lies beside the door.");
      until(() -> {
        f.session.tick();
        return f.spoken.size() == PIECES.size() + 1;
      }, f);
      until(() -> f.log.stream().filter(l -> l.contains("voice ready")).count() == PIECES.size() + 2, f);
      f.done.run();
      until(() -> f.spoken.size() == PIECES.size() + 2, f);
      assertEquals(List.of(HandsFreeSession.Cue.HEARD, HandsFreeSession.Cue.SENT, HandsFreeSession.Cue.REPLY, HandsFreeSession.Cue.REPLY), cues);
    }
  }

  @Test
  public void twoWordsStopNewsToo() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 1));
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    f.done.run();
    f.news("The gravel is there.");
    f.news("It lies beside the door.");
    f.quiet(2000);
    until(() -> {
      f.session.tick();
      return f.spoken.size() == 2;
    }, f);
    until(() -> f.log.stream().filter(l -> l.contains("voice ready")).count() == 3, f);
    Supplier<byte[]> d = drums(400);
    hears(f, d, 2000);
    f.done.run();
    assertEquals(3, f.spoken.size());
    hears(f, d, 200);
    live.say("Wait, stop");
    assertTrue(String.join("\n", f.log), f.stopped);
  }

  @Test
  public void newsRightAfterAMessageOfYoursHasItsOwnSound() throws Exception {
    HandsFreeTest.Fake f = answering(PIECES.subList(0, 1));
    HandsFreeTest.FakeLive live = new HandsFreeTest.FakeLive(f);
    f.quiet(500);
    f.done.run();
    f.now.addAndGet(7000);
    f.quiet(1500);
    f.news("The gravel is there.");
    until(() -> {
      f.session.tick();
      return f.spoken.size() == 2;
    }, f);
    f.quiet(500);
    f.done.run();
    long end = f.now.get();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    List<HandsFreeSession.Cue> cues = new java.util.concurrent.CopyOnWriteArrayList<>();
    f.session.cues = cues::add;
    hears(f, drums(150), 500);
    live.say("Thank you over");
    for (int i = 0; i < 60 && f.sent.size() < 2; i++) {
      f.now.addAndGet(20);
      f.quiet(20);
      f.session.tick();
      Thread.sleep(20);
    }
    assertEquals(String.join("\n", f.log), 2, f.sent.size());
    f.quiet(1500);
    f.news("The post has come.");
    until(() -> {
      f.session.tick();
      return f.spoken.size() == 3;
    }, f);
    assertTrue("so soon that it could be taken for a piece of the last", f.now.get() - end < HandsFreeSession.GOES_ON_MS);
    assertEquals(String.join("\n", f.log), HandsFreeSession.Cue.REPLY, cues.get(cues.size() - 1));
  }
}
