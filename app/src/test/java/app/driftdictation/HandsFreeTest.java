package app.driftdictation;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;
import org.junit.Test;

public class HandsFreeTest {
  /** A test waiting on something that never comes fails instead of hanging the run. */
  @org.junit.Rule public org.junit.rules.Timeout timeout = org.junit.rules.Timeout.seconds(30);

  /**
   * The fake's pause ends a stretch after 1 s (the app's after 5 s). The quiet a send or end word
   * waits for is lowered here to stay under it; tests of that quiet use the app's values.
   */
  static final long APP_SEND_QUIET_MS = HandsFreeSession.sendQuietMs, APP_END_QUIET_MS = HandsFreeSession.endQuietMs;

  static {
    HandsFreeSession.sendQuietMs = 300;
    HandsFreeSession.endQuietMs = 700;
  }

  final List<String> send = HandsFree.list(HandsFree.DEFAULT_SEND), end = HandsFree.list(HandsFree.DEFAULT_END);

  @Test
  public void wordListsComeFromTheSetting() {
    // English, one word per action, by default: "over", which Jev confirms (see below).
    assertEquals(List.of("over"), send);
    assertEquals(List.of("end the call"), end);
    assertEquals(List.of("a", "b c"), HandsFree.list(" a ,, b c\n ,"));
    assertEquals(List.of(), HandsFree.list(""));
  }

  @Test
  public void aSendWordCountsOnlyAtTheEnd() {
    assertEquals("Book a table for Friday.", HandsFree.endsWith("Book a table for Friday. Over.", send));
    assertEquals("book a table", HandsFree.endsWith("book a table, over!", send));
    assertEquals("Buch einen Tisch.", HandsFree.endsWith("Buch einen Tisch. Schick ab.", HandsFree.list("over, schick ab")));
    assertEquals("", HandsFree.endsWith("Over.", send));
    assertEquals(2, HandsFree.endings("…of those options. Over. Over.", send));
    assertEquals(3, HandsFree.endings("…of those options. Over. Over. Over.", send));
    assertEquals(3, HandsFree.endings("Over over, over", send));
    assertEquals(1, HandsFree.endings("…since yesterday over. Well, over.", send));
    assertEquals(1, HandsFree.endings("Over.", send));
    assertEquals(0, HandsFree.endings("Over the weekend I want to rest.", send));
    // Not at the end, or only part of a word: keep listening.
    assertNull(HandsFree.endsWith("Over the weekend I want to rest.", send));
    assertNull(HandsFree.endsWith("We went to Hanover", send));
    assertNull(HandsFree.endsWith("I'll hand it over to her soon", send));
    // "over" ending a sentence matches too: whether it was the send word is Jev's to say.
    assertEquals("Let someone live there for 3 months until the period is", HandsFree.endsWith("Let someone live there for 3 months until the period is over.", send));
    // Apostrophes, accents and case don't matter.
    assertEquals("Thanks.", HandsFree.endsWith("Thanks. End the call.", end));
    assertEquals("Danke", HandsFree.endsWith("Danke, das war's!", HandsFree.list("das wars")));
    // "That's all" alone no longer ends hands-free.
    assertNull(HandsFree.endsWith("That's all.", end));

    assertNull(HandsFree.endsWith("", send));
  }

  // ------------------------------------------------------------------ voice activity

  static byte[] frame(int amplitude) {
    byte[] f = new byte[640];
    for (int i = 0; i < 320; i++) {
      int s = (int) (amplitude * Math.sin(i * 2 * Math.PI * 220 / 16000.0));
      f[2 * i] = (byte) s;
      f[2 * i + 1] = (byte) (s >> 8);
    }
    return f;
  }

  static void feed(HandsFree.Segmenter s, int amplitude, int ms) {
    for (int i = 0; i < ms / 20; i++) s.frame(frame(amplitude));
  }

  @Test
  public void speechBetweenPausesBecomesOneStretchWithoutTheSilence() {
    List<byte[]> out = new ArrayList<>();
    HandsFree.Segmenter s = new HandsFree.Segmenter(3000, out::add);
    feed(s, 50, 2000); // Room noise.
    feed(s, 6000, 1000); // Speech.
    feed(s, 50, 1500); // A short pause: still the same stretch.
    assertTrue(out.isEmpty());
    feed(s, 6000, 1000);
    feed(s, 50, 3100); // The pause that ends it.
    assertEquals(1, out.size());
    // 2 s of speech, the 1.5 s pause inside, and 0.3 s before and after; not the 3 s pause.
    double seconds = out.get(0).length / (double) AudioFiles.BYTES_PER_SECOND;
    assertEquals(4.1, seconds, 0.1);
    assertTrue(s.quietMs() >= 3000);
  }

  @Test
  public void aClickIsNotSpeechAndFlushEndsAStretch() {
    List<byte[]> out = new ArrayList<>();
    HandsFree.Segmenter s = new HandsFree.Segmenter(3000, out::add);
    feed(s, 50, 1000);
    feed(s, 9000, 20); // One loud frame.
    feed(s, 50, 4000);
    assertTrue(out.isEmpty());
    feed(s, 6000, 600);
    assertTrue(s.speaking());
    s.flush();
    assertEquals(1, out.size());
    assertFalse(s.speaking());
  }

  // ------------------------------------------------------------------ the session

  /** A session whose speech model returns queued texts, one per stretch. */
  static final class Fake {
    final List<String> transcripts = new CopyOnWriteArrayList<>(), sent = new CopyOnWriteArrayList<>(),
        spoken = new CopyOnWriteArrayList<>(), log = new CopyOnWriteArrayList<>();
    /** The prepared voices let go of (not played). */
    final List<Object> dropped = new CopyOnWriteArrayList<>();
    /** Ends the reply being read, played to the end. */
    volatile Runnable done, fail;
    /** The voice: its audio starts at once (as long as this is true), or never. */
    volatile boolean audioStarts = true, audioPlaying, stopped;
    volatile int heardChars;
    /** While set, the speech model waits for it (a slow transcription). */
    volatile java.util.concurrent.CountDownLatch slow;
    /** While set, delivering to bb waits for it (a slow bb). */
    volatile java.util.concurrent.CountDownLatch slowBb;
    /** How often the speech model was asked for a part, and for a whole turn of several. */
    final java.util.concurrent.atomic.AtomicInteger transcriptions = new java.util.concurrent.atomic.AtomicInteger(),
        wholes = new java.util.concurrent.atomic.AtomicInteger();
    /** What each part's audio was written down as: a whole turn is its parts' texts. */
    final java.util.Map<java.nio.ByteBuffer, String> heard = new java.util.concurrent.ConcurrentHashMap<>();
    /** Each stretch of speech a little louder than the last, so no two parts are the same audio. */
    int stretches;
    /** What a whole turn's pass makes of its parts' texts (it hears the words at their edges better). */
    volatile java.util.function.UnaryOperator<String> wholeAs = t -> t;
    /** The whole turn's pass fails. */
    volatile boolean wholeFails;
    /** While set, the whole turn's pass waits for it (a slow one). */
    volatile java.util.concurrent.CountDownLatch slowWhole;
    /** While set, bb can't be reached: nothing is delivered. */
    volatile boolean bbDown;
    /** While set, deliveries reach only one of the chief and the talker: "chief" or "talker" misses them. */
    volatile String missedBy;
    /** What preparing a reply does (fetching its audio); by default nothing. */
    volatile java.util.function.Function<String, Object> prepare = text -> text;
    final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
    final HandsFreeSession session;

    Fake(String... texts) {
      transcripts.addAll(List.of(texts));
      session =
          new HandsFreeSession(
              1000,
              8000,
              HandsFree.DEFAULT_TAKE_MS,
              HandsFree.DEFAULT_GATE,
              HandsFree.LEVEL,
              HandsFree.list(HandsFree.DEFAULT_SEND),
              HandsFree.list(HandsFree.DEFAULT_END),
              wav -> {
                java.util.concurrent.CountDownLatch l = slow;
                if (l != null) l.await();
                List<java.nio.ByteBuffer> parts = parts(wav);
                if (parts.size() > 1) {
                  // The whole turn in one pass: what its parts were written down as (once they are).
                  StringBuilder all = new StringBuilder();
                  boolean known = heard.containsKey(parts.get(0)); // Else none was written down yet.
                  for (int i = 0; known && i < 100 && !heard.keySet().containsAll(parts); i++) Thread.sleep(20);
                  known &= heard.keySet().containsAll(parts);
                  for (java.nio.ByteBuffer p : parts) {
                    String t = heard.getOrDefault(p, "");
                    if (!t.isEmpty()) all.append(all.length() == 0 ? "" : " ").append(t);
                  }
                  if (known) {
                    wholes.incrementAndGet();
                    java.util.concurrent.CountDownLatch w = slowWhole;
                    if (w != null) w.await();
                    if (wholeFails) throw new java.io.IOException("Fake provider error");
                    return wholeAs.apply(all.toString());
                  }
                }
                // Parts never written down on their own (after a failure): written down together,
                // once (the same audio again gets the same text).
                java.nio.ByteBuffer key = java.nio.ByteBuffer.wrap(wav);
                synchronized (heard) {
                  String again = heard.get(key);
                  if (again != null) return again;
                  transcriptions.incrementAndGet();
                  String t = transcripts.remove(0);
                  for (java.nio.ByteBuffer p : parts) heard.put(p, "");
                  heard.put(parts.get(parts.size() - 1), t);
                  heard.put(key, t);
                  return t;
                }
              },
              new HandsFreeSession.Sender() {
                final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger();

                public String newRequest() {
                  return "r" + ids.incrementAndGet();
                }

                public void send(String said, String request) throws Exception {
                  java.util.concurrent.CountDownLatch l = slowBb;
                  if (l != null) l.await();
                  if (bbDown) throw new java.io.IOException("bb isn't reachable");
                  sent.add(said);
                  String missed = missedBy;
                  if (missed != null) throw new HandsFreeSession.PartlySent(request, missed.equals("chief"), "thread not found");
                }
              },
              new HandsFreeSession.Speaker() {
                volatile HandsFreeSession.Playback playback;

                public Object prepare(String request, String text) {
                  return prepare.apply(text);
                }

                public void play(String request, String text, Object prepared, HandsFreeSession.Playback p) {
                  playback = p;
                  done = () -> p.ended(true);
                  fail = () -> p.ended(false);
                  spoken.add(text);
                  if (audioStarts) p.started(2000);
                }

                public boolean playing() {
                  return audioPlaying;
                }

                public int heardChars() {
                  return heardChars;
                }

                public void drop(Object prepared) {
                  if (prepared != null) dropped.add(prepared);
                }

                public void stop() {
                  stopped = true;
                  HandsFreeSession.Playback p = playback;
                  playback = null;
                  done = null;
                  if (p != null) p.ended(false);
                }
              },
              () -> {});
      session.onEvent(log::add);
      session.clock = now::get;
    }

    /** Quiet room for a second, so the background is measured. */
    void quiet(int ms) {
      for (int i = 0; i < ms / 20; i++) session.frame(frame(50));
    }

    /** 1.2 s of speech close to the phone: enough to take the turn. */
    void speak() {
      int level = 6000 + 10 * stretches++;
      for (int i = 0; i < 60; i++) session.frame(frame(level));
    }

    /** Speech, then the pause that ends the stretch. */
    void talk() throws Exception {
      speak();
      quiet(1200);
      Thread.sleep(150);
    }
  }

  /** A WAV's parts: the session joins them with 0.3 s of exact silence. */
  static List<java.nio.ByteBuffer> parts(byte[] wav) {
    List<java.nio.ByteBuffer> out = new ArrayList<>();
    int start = 44, zeros = 0, gap = AudioFiles.BYTES_PER_SECOND * 3 / 10 / 2;
    for (int i = 44; i + 1 < wav.length; i += 2) {
      zeros = wav[i] == 0 && wav[i + 1] == 0 ? zeros + 1 : 0;
      if (zeros == gap) {
        out.add(java.nio.ByteBuffer.wrap(java.util.Arrays.copyOfRange(wav, start, i + 2 - 2 * gap)));
        start = i + 2;
        zeros = 0;
      }
    }
    out.add(java.nio.ByteBuffer.wrap(java.util.Arrays.copyOfRange(wav, start, wav.length)));
    return out;
  }

  static void until(Fake f, java.util.function.BooleanSupplier c) throws Exception {
    for (int i = 0; i < 100 && !c.getAsBoolean(); i++) Thread.sleep(20);
    assertTrue(String.join("\n", f.log), c.getAsBoolean());
  }

  static void until(java.util.function.BooleanSupplier c) throws Exception {
    for (int i = 0; i < 100 && !c.getAsBoolean(); i++) Thread.sleep(20);
    assertTrue(c.getAsBoolean());
  }

  @Test
  public void partsAddUpAndGoOnTheSendWord() throws Exception {
    // Each check writes down only the part that's new; the turn is the parts' texts joined.
    Fake f = new Fake("I was thinking about the trip.", "Let's book the hotel. Over.");
    f.talk();
    until(() -> f.session.pending().equals("I was thinking about the trip."));
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("I was thinking about the trip. Let's book the hotel.", f.sent.get(0));
    assertEquals("", f.session.pending());
    assertTrue(f.session.ours("r1"));
    assertFalse(f.session.ours("other"));
    until(() -> f.session.floor() == HandsFreeSession.Floor.OPEN);
  }

  @Test
  public void theEndPhraseSendsWhatCameBeforeAndEnds() throws Exception {
    Fake f = new Fake("Cancel the meeting. End the call.");
    f.talk();
    until(() -> f.session.state() == HandsFreeSession.State.ENDED);
    assertEquals(List.of("Cancel the meeting."), f.sent);
  }

  @Test
  public void chiefFirstOnAnOpenFloorIsReadAndItsEchoIsNeverYourTurn() throws Exception {
    Fake f = new Fake("Next question. Over.");
    f.quiet(1000);
    f.session.reply("r1", "First answer from what I know.");
    f.session.reply("r1", "The final answer.");
    until(() -> f.session.floor() == HandsFreeSession.Floor.CHIEF);
    assertEquals(List.of("First answer from what I know."), f.spoken);
    // What's left of the voice in the microphone after echo cancellation: nothing is captured.
    for (int i = 0; i < 100; i++) f.session.frame(frame(i % 5 == 0 ? 750 : 350));
    f.quiet(1200);
    Thread.sleep(150);
    assertEquals(1, f.transcripts.size());
    assertFalse(f.stopped);
    f.done.run(); // The first finished; the floor opens and the second, held, is read.
    until(() -> f.spoken.size() == 2);
    assertEquals(List.of("First answer from what I know.", "The final answer."), f.spoken);
    f.done.run();
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
    // Its tail right after reading is dropped too.
    f.talk();
    assertEquals(1, f.transcripts.size());
    // After the tail, you're heard again, and nothing of the reply is in your turn.
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Next question.", f.sent.get(0));
  }

  /** The reasons on screen, newest first, as one text. */
  static String reasons(Fake f) {
    StringBuilder out = new StringBuilder();
    for (HandsFreeSession.Reason r : f.session.reasons()) out.append(r.text()).append('\n');
    return out.toString();
  }

  @Test
  public void aReplyArrivingWhileYouTalkIsDroppedWhenYourMessageGoesNeverPlaysAndYourMessageSaysSo() throws Exception {
    // Philipp, 2 November 2026: "no queuing, just always canceled"; at 22:46: dropped once your
    // message goes, not by talking alone.
    Fake f = new Fake("Also check the train", "to Lisbon. Over.");
    f.quiet(1000);
    f.speak(); // You take the floor.
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
    f.session.reply("r0", "The flight leaves at nine in the morning and costs about two hundred euros, I think.");
    assertEquals("it waits while you talk", 1, f.session.held());
    assertTrue(reasons(f), reasons(f).contains("Reply waits: you're talking"));
    f.quiet(1200); // A pause, with your words unsent: still your turn.
    Thread.sleep(150);
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Also check the train to Lisbon.\n\n[not played: \"The flight leaves at nine in the morning and costs about two…\"]", f.sent.get(0));
    // Your turn is over: the old reply never plays.
    f.session.tick();
    Thread.sleep(200);
    assertTrue(f.spoken.toString(), f.spoken.isEmpty());
    // The reply to your new message does.
    f.session.reply("r1", "The train to Lisbon leaves at ten.");
    until(() -> f.spoken.size() == 1);
    assertEquals("The train to Lisbon leaves at ten.", f.spoken.get(0));
    f.done.run();
    f.session.end();
    assertEquals("noted once", "", f.session.endNote());
  }

  @Test
  public void repliesWaitingWhenYouStartTalkingAreDroppedOnceYourMessageGoesAndOneForAnOldTurnArrivingLaterToo() throws Exception {
    Fake f = new Fake("Book the hotel. Over.", "And the car. Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    // Two replies to it whose voice is still being fetched: waiting.
    java.util.concurrent.CountDownLatch fetching = new java.util.concurrent.CountDownLatch(1);
    f.prepare = text -> {
      try {
        fetching.await();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
      }
      return text;
    };
    f.session.reply("r1", "Let me look at hotels.");
    f.session.reply("r1", "The Ritz has a room.");
    assertEquals(2, f.session.held());
    f.speak(); // You start talking: they wait.
    assertEquals(2, f.session.held());
    // A third answer to the old message while you talk waits too; your message drops all three.
    f.session.reply("r1", "It costs two hundred a night.");
    assertEquals(3, f.session.held());
    fetching.countDown();
    f.quiet(1200);
    until(() -> f.sent.size() == 2);
    assertEquals("And the car.\n\n[not played: \"Let me look at hotels.\"]\n[not played: \"The Ritz has a room.\"]\n[not played: \"It costs two hundred a night.\"]", f.sent.get(1));
    // Dropped once your words were written down, or with the message itself if it went at once.
    assertTrue(reasons(f), reasons(f).contains("3 replies weren't played: you were saying something. Your next message tells the chief")
        || reasons(f).contains("3 replies weren't played: your new message went. It tells the chief"));
    f.session.reply("r1", "Breakfast is included.");
    f.session.tick();
    Thread.sleep(200);
    assertTrue(f.spoken.toString(), f.spoken.isEmpty());
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("chief message r1 dropped unplayed (22 characters): it answers an older message than your latest"));
    until(() -> f.dropped.size() == 3); // Their voices let go once fetched.
    f.session.reply("r2", "Which car?");
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("Which car?"), f.spoken);
  }

  @Test
  public void aReplyPlaysAtOnceInSilenceAndRightAfterYourMessageWent() throws Exception {
    Fake f = new Fake("Is the table booked? Over.");
    f.quiet(1000);
    // Silence: it plays as soon as its voice is ready.
    f.session.reply("r0", "Good morning.");
    until(() -> f.spoken.size() == 1);
    assertFalse(reasons(f), reasons(f).contains("Reply waits"));
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    sendTurn(f, 1);
    until(() -> f.session.yourTurn(f.now.get()) == null);
    // Right after your message went: silence again, no pause needed.
    f.session.reply("r1", "Yes, for eight.");
    until(() -> f.spoken.size() == 2);
  }

  @Test
  public void aReplyToYourMessageOnItsWayWaitsUntilItsGoneButAnOlderOneIsDropped() throws Exception {
    Fake f = new Fake("Hello. Over.", "Is the table booked? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.session.reply("r1", "Hello there."); // For your first message: you've said more since.
    f.session.reply("r2", "Checking the booking.");
    until(() -> reasons(f).contains("Reply waits: your message is being sent"));
    f.session.tick();
    assertTrue(f.spoken.isEmpty());
    f.slowBb.countDown();
    until(() -> f.sent.size() == 2);
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("Checking the booking."), f.spoken);
  }


  static int count(String text, String what) {
    return text.split(java.util.regex.Pattern.quote(what), -1).length - 1;
  }

  /** Talks, then waits for the message to go out. */
  private static void sendTurn(Fake f, int n) throws Exception {
    f.talk();
    until(() -> f.sent.size() == n);
  }

  /** A reply played to the end, and the microphone open again after it. */
  private static void hear(Fake f, int spoken) throws Exception {
    until(() -> f.spoken.size() == spoken);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
  }

  @Test
  public void aReplyToAnOlderMessageIsntPlayedAndTheNextMessageSaysSo() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    // The answer to the first message comes after the second went: it no longer fits.
    f.session.reply("r1", "Yes, it's booked for eight.");
    f.session.reply("r2", "The train leaves at nine.");
    hear(f, 1);
    assertEquals(List.of("The train leaves at nine."), f.spoken);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("chief message r1 dropped unplayed (27 characters): it answers an older message than your latest"));
    sendTurn(f, 3);
    assertEquals("Anything else?\n\n[not played: \"Yes, it's booked for eight.\"]", f.sent.get(2));
    // Noted once.
    f.session.end();
    assertEquals("", f.session.endNote());
  }

  @Test
  public void repliesArrivingWhileYouTalkOnArentPlayedAndTheNextMessageSaysSo() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    // You talk on; three answers to the first message (one an update without a request) come.
    f.speak();
    f.session.reply("r1", "One moment, I'm checking the booking for you now.");
    f.session.reply("r1", "It's booked for eight.");
    f.session.reply(f.session.lastRequest(), "The chief says the window table is free.", 0, true);
    assertEquals("they wait while you talk", 3, f.session.held());
    f.quiet(1200);
    until(() -> f.sent.size() == 2);
    assertEquals("And the train?\n\n[not played: \"One moment, I'm checking the booking for you now.\"]\n[not played: \"It's booked for eight.\"]\n[not played: \"The chief says the window table is free.\"]", f.sent.get(1));
    Thread.sleep(200);
    assertTrue(f.spoken.toString(), f.spoken.isEmpty());
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("chief message r1 dropped unplayed (22 characters): you're saying something")
        || log.contains("chief message r1 dropped unplayed (22 characters): your new message went"));
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    sendTurn(f, 3);
    assertEquals("Anything else?", f.sent.get(2));
    f.session.end();
    assertEquals("", f.session.endNote());
  }

  @Test
  public void aCallEndingWithDroppedRepliesNotYetNotedSaysSoAtItsEnd() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    f.session.reply("r1", "Yes, it's booked for eight.");
    f.session.reply("r1", "The window table, as you asked.");
    f.session.end();
    assertEquals("\n\n[not played: \"Yes, it's booked for eight.\"]\n[not played: \"The window table, as you asked.\"]", f.session.endNote());
    assertTrue(f.spoken.isEmpty());
  }

  @Test
  public void aReplyForYourOldTurnArrivingWhileYouTalkIsNeverPlayedOnlyTheNewTurnsIs() throws Exception {
    // Philipp's call, 31 October 2026: "Hi, can you hear me?" asked again before the first answer
    // played; the answer played after his second message. Now it's dropped, and the chief told.
    Fake f = new Fake("Hi, can you hear me? Over.", "Hi, can you hear me? Over.", "Book the table. Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.speak(); // You ask again; the answer to the first comes meanwhile.
    f.session.reply("r1", "Yes, I hear you. Go ahead.");
    assertEquals("it waits while you talk", 1, f.session.held());
    f.quiet(1200);
    until(() -> f.sent.size() == 2);
    assertEquals("Hi, can you hear me?\n\n[not played: \"Yes, I hear you. Go ahead.\"]", f.sent.get(1));
    f.session.tick();
    Thread.sleep(200);
    assertTrue("never played after your turn", f.spoken.isEmpty());
    f.session.reply("r2", "Yes, I hear you.");
    hear(f, 1);
    assertEquals(List.of("Yes, I hear you."), f.spoken);
    sendTurn(f, 3);
    assertEquals("played: nothing noted", "Book the table.", f.sent.get(2));
  }

  @Test
  public void eachReplyThatDidntPlayIsNotedByItsFirstWords() {
    assertEquals("[not played: \"One moment, I'm checking the booking for you now, it takes a…\"]\n[not played: \"It's booked.\"]",
        HandsFreeSession.missed(List.of("One moment, I'm checking the booking for you now, it takes a minute.", "It's booked.")));
  }

  @Test
  public void aReplyToAnOlderMessageArrivingWhileYourNewOneIsOnItsWayIsDroppedTheNewOnesWaits() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.session.reply("r1", "Yes, it's booked for eight."); // Tagged: an answer to the first message.
    // An update without a request, while your message is on its way: it answers that one.
    f.session.reply(f.session.lastRequest(), "Let me check the trains.", 0, true);
    assertEquals(1, f.session.held());
    Thread.sleep(100);
    assertTrue(f.spoken.isEmpty());
    f.slowBb.countDown();
    until(() -> f.sent.size() == 2);
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("Let me check the trains."), f.spoken);
    assertTrue(String.join("\n", f.log).contains("chief message r1 dropped unplayed (27 characters): it answers an older message than your latest"));
  }

  @Test
  public void aReplyToTheMessageOnItsWayIsOursAndPlaysOnceItsDelivered() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.");
    f.quiet(1000);
    // The first message of the call: the talker answers before bb is done with the chief.
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    assertTrue("ours while on its way", f.session.ours("r1"));
    assertEquals("an update without a request answers it", "r1", f.session.lastRequest());
    f.session.reply("r1", "Let me check.");
    f.slowBb.countDown();
    until(() -> f.sent.size() == 1);
    until(() -> f.spoken.size() == 1);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    // The second: a tagged answer to it before it's delivered isn't outdated either.
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.session.reply("r2", "Checking the trains.");
    f.slowBb.countDown();
    until(() -> f.sent.size() == 2);
    until(() -> f.spoken.size() == 2);
    assertEquals(List.of("Let me check.", "Checking the trains."), f.spoken);
    assertFalse(String.join("\n", f.log).contains("dropped"));
  }

  @Test
  public void notesOfAMessageTheChiefMissedGoAgainButNotWhenOnlyTheTalkerMissedIt() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.", "Thanks. Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    f.session.reply("r1", "Yes, it's booked for eight.");
    f.missedBy = "chief";
    sendTurn(f, 3);
    String note = "[not played: \"Yes, it's booked for eight.\"]";
    assertTrue(f.sent.get(2), f.sent.get(2).endsWith(note));
    // The chief didn't get it: the note goes with the next message.
    f.missedBy = "talker";
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    sendTurn(f, 4);
    assertEquals("Thanks.\n\n" + note, f.sent.get(3));
    // The chief got that one (the talker didn't): the note is done.
    f.session.end();
    assertEquals("", f.session.endNote());
  }

  @Test
  public void aMessageThatFailsAfterTheEndLeavesItsWordsAndNotesForTheEnd() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    f.session.reply("r1", "Yes, it's booked for eight.");
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk(); // Carries the note; on its way when the call ends.
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.session.end();
    f.bbDown = true;
    f.slowBb.countDown();
    assertTrue(f.session.awaitDelivered(5000));
    assertEquals(2, f.sent.size());
    String note = "[not played: \"Yes, it's booked for eight.\"]";
    assertTrue("its note is free again", f.session.endNote().contains(note));
    // Settled: its words go now, with the note; the end then has nothing left to say.
    f.bbDown = false;
    f.slowBb = null;
    assertTrue(f.session.sendLeftover(f.now.get() + 30_000));
    assertEquals("Anything else?\n\n" + note, f.sent.get(2));
    assertEquals("", f.session.endNote());
  }

  @Test
  public void aMessageThatFailsAfterTheEndSettledSendsItsWordsItselfTryingAgain() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.");
    long retry = HandsFreeSession.leftoverRetryMs;
    HandsFreeSession.leftoverRetryMs = 300;
    try {
      f.quiet(1000);
      sendTurn(f, 1);
      sendTurn(f, 2);
      f.session.reply("r1", "Yes, it's booked for eight.");
      f.slowBb = new java.util.concurrent.CountDownLatch(1);
      f.talk(); // Still in bb when the end has waited long enough.
      until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
      f.session.end();
      assertFalse(f.session.awaitDelivered(100));
      assertTrue("nothing left yet", f.session.sendLeftover(f.now.get() + 30_000));
      String end = f.session.endNote(); // The end goes now, without the message's note: it still carries it.
      assertFalse(end, end.contains("not played"));
      // Then it fails: its words and note go by themselves, tried again until bb takes them.
      f.bbDown = true;
      f.slowBb.countDown();
      until(() -> String.join("\n", f.log).contains("a message failed after the call's end: its words are sent now"));
      Thread.sleep(100);
      f.bbDown = false;
      for (int i = 0; i < 100 && f.sent.size() < 3; i++) Thread.sleep(20);
      assertEquals(String.join("\n", f.log), "Anything else?\n\n[not played: \"Yes, it's booked for eight.\"]", f.sent.get(2));
    } finally {
      HandsFreeSession.leftoverRetryMs = retry;
    }
  }

  @Test
  public void wordsLeftAtTheEndAreTriedAFewTimesThenGivenUp() throws Exception {
    Fake f = new Fake("Is the table booked? Over.");
    long retry = HandsFreeSession.leftoverRetryMs;
    HandsFreeSession.leftoverRetryMs = 50;
    try {
      f.quiet(1000);
      f.bbDown = true;
      f.talk();
      for (int i = 0; i < 100 && !f.session.error().startsWith("Not sent"); i++) Thread.sleep(20);
      f.session.end(); // Your kept words go as your last words, and fail too.
      assertTrue(f.session.awaitDelivered(5000));
      assertFalse(f.session.sendLeftover(f.now.get() + 30_000));
      String log = String.join("\n", f.log);
      assertEquals(log, HandsFreeSession.LEFTOVER_TRIES, count(log, "words a message couldn't take before the end: sending them now"));
      assertTrue(log, log.contains("words left at the call's end couldn't be sent: they go with the end of the call"));
      // In the end line for both, so they aren't lost.
      assertEquals("\n\n[my last words, not sent before the end: \"Is the table booked?\"]", f.session.endNote());
    } finally {
      HandsFreeSession.leftoverRetryMs = retry;
    }
  }

  @Test
  public void lastWordsOnlyTheTalkerGotGoWithTheChiefsEndLineOnly() throws Exception {
    Fake f = new Fake("Is the table booked? Over.");
    f.quiet(1000);
    f.bbDown = true;
    f.talk();
    for (int i = 0; i < 100 && !f.session.error().startsWith("Not sent"); i++) Thread.sleep(20);
    f.session.end(); // Kept words go as last words, and fail.
    assertTrue(f.session.awaitDelivered(5000));
    f.bbDown = false;
    f.missedBy = "chief"; // Now only the talker gets them.
    assertTrue(f.session.sendLeftover(f.now.get() + 30_000));
    assertEquals("the talker's end line: nothing doubled", "", f.session.endNote());
    assertEquals("\n\n[my last words, not sent before the end: \"Is the table booked?\"]", f.session.endNoteForChief());
  }

  @Test
  public void aReplyAfterTheEndIsNotedWithTheEndWhileItsStillToGo() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    f.session.end();
    f.session.reply("r1", "The table is booked.");
    assertEquals("\n\n[not played: \"The table is booked.\"]", f.session.endNote());
    f.session.reply("r1", "And the train too.");
    assertTrue(String.join("\n", f.log).contains("chief message r1 after the call's end (18 characters): not played, and the end was already sent"));
    assertTrue(f.spoken.isEmpty());
  }

  @Test
  public void anUpdateWithoutARequestWhenNothingIsOnItsWayPlays() throws Exception {
    Fake f = new Fake("Is the table booked? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    until(() -> f.session.yourTurn(f.now.get()) == null);
    f.session.reply(f.session.lastRequest(), "Booked for eight.", 0, true);
    until(() -> f.spoken.size() == 1);
  }

  @Test
  public void aReplyDroppedWhileYourMessageFailsIsNotedWhenYourWordsGo() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.speak();
    f.session.reply("r1", "Yes, it's booked for eight.");
    assertEquals("waits: you're talking", 1, f.session.held());
    f.bbDown = true;
    f.quiet(1200);
    for (int i = 0; i < 100 && !f.session.error().startsWith("Not sent"); i++) Thread.sleep(20);
    assertTrue(String.join("\n", f.log), f.session.error().startsWith("Not sent"));
    // Your words are kept; the note goes with them.
    f.bbDown = false;
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    until(() -> f.sent.size() == 2);
    assertEquals("And the train?\n\n[not played: \"Yes, it's booked for eight.\"]", f.sent.get(1));
    assertTrue(f.spoken.isEmpty());
  }

  @Test
  public void notesOfAMessageThatCouldntBeSentGoWithTheCallsEnd() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    f.session.reply("r1", "Yes, it's booked for eight."); // Outdated: dropped, to be noted.
    f.bbDown = true;
    f.talk(); // Carries the note, and fails.
    for (int i = 0; i < 100 && !f.session.error().startsWith("Not sent"); i++) Thread.sleep(20);
    assertTrue(f.session.error().startsWith("Not sent"));
    f.session.end(); // Your kept words go as your last words, and fail too.
    assertTrue(f.session.awaitDelivered(5000));
    assertTrue(f.session.endNote(), f.session.endNote().contains("[not played: \"Yes, it's booked for eight.\"]"));
  }

  @Test
  public void aNoteGoesWithOneMessageOnlyWhenTheNextGoesBeforeItsDelivered() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.", "Anything else? Over.", "Thanks. Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    sendTurn(f, 2);
    f.session.reply("r1", "Yes, it's booked for eight.");
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk(); // A: carries the note, on its way.
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.talk(); // B: handed over before A is delivered.
    Thread.sleep(300);
    f.slowBb.countDown();
    until(() -> f.sent.size() == 4);
    assertEquals("Anything else?\n\n[not played: \"Yes, it's booked for eight.\"]", f.sent.get(2));
    assertEquals("Thanks.", f.sent.get(3));
  }

  @Test
  public void withLiveTranscriptionYourTurnStartsWithTwoWordsAndHoldsThroughPauses() throws Exception {
    // Philipp, 6 December 2026: "If it's my turn, it should wait. If it's not my turn, you can play
    // and the turn detection should use 2 words for cutoff."
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    assertEquals("a sound just started: waits for live text to catch up", "speaking", f.session.yourTurn(f.now.get()));
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS);
    assertNull("a sound without words: not your turn", f.session.yourTurn(f.now.get()));
    live.say("So I");
    assertEquals("unsent words", f.session.yourTurn(f.now.get()));
    f.now.addAndGet(60_000); // A long thinking pause: still your turn.
    assertEquals("unsent words", f.session.yourTurn(f.now.get()));
  }

  @Test
  public void aReplyToAnOlderMessageIsDroppedAlsoWhenYourNewerOneCouldntBeSent() throws Exception {
    Fake f = new Fake("Is the table booked? Over.", "And the train? Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.bbDown = true;
    f.talk();
    for (int i = 0; i < 100 && !f.session.error().startsWith("Not sent"); i++) Thread.sleep(20);
    assertTrue(String.join("\n", f.log), f.session.error().startsWith("Not sent"));
    // You've said more since it: it's for before your turn.
    f.session.reply("r1", "Yes, it's booked for eight.");
    assertEquals(0, f.session.held());
    f.session.end();
    assertTrue(f.session.awaitDelivered(3000));
    assertTrue(f.session.endNote(), f.session.endNote().contains("[not played: \"Yes, it's booked for eight.\"]"));
  }

  @Test
  public void aCallEndingWithRepliesStillWaitingTellsTheChiefOnce() throws Exception {
    Fake f = new Fake("Hold on");
    f.quiet(1000);
    f.speak();
    f.session.reply("r0", "The meeting moved to three.");
    f.session.end();
    // Your last words go before the end, and carry the note: the end doesn't repeat it.
    assertTrue(f.session.awaitDelivered(3000));
    assertEquals(List.of("Hold on\n\n[not played: \"The meeting moved to three.\"]"), f.sent);
    assertEquals("", f.session.endNote());
  }

  @Test
  public void aTurnThatComesToNothingLetsTheWaitingReplyPlay() throws Exception {
    // Philipp, 2 November 2026, 22:46: noise started a turn that dropped the reply, and then he
    // never heard anything. A reply is dropped only once your message goes.
    Fake f = new Fake("");
    f.quiet(1000);
    f.speak();
    f.session.reply("r0", "Here's what I found.");
    Thread.sleep(100);
    assertTrue("not while you talk", f.spoken.isEmpty());
    f.quiet(1200);
    until(() -> f.transcriptions.get() == 1);
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("Here's what I found."), f.spoken);
    assertTrue(f.sent.isEmpty());
    f.done.run();
    f.session.end();
    assertEquals("", f.session.endNote());
  }

  @Test
  public void aLoudSoundWithoutWordsOverAReplyNeverStopsIt() throws Exception {
    // Philipp, 27 November 2026: a pan in the kitchen interrupted the reply. Loud as a voice, two
    // seconds long, but written down it has no words: the reply plays on.
    Fake f = playingReply("", "", "", "");
    f.heardChars = LONG_REPLY.indexOf("Lisbon");
    assertEquals(-1, talkOverUntilStopped(f, 8000, 100));
    f.quiet(1200);
    until(() -> f.transcriptions.get() >= 2); // While it went on, and once it ended.
    Thread.sleep(100);
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    assertFalse(f.stopped);
    assertTrue(reasons(f), reasons(f).contains("A sound over the reply had no words of yours: it plays on"));
    f.done.run();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    f.session.end();
    assertEquals("heard to its end: nothing to note", "", f.session.endNote());
    assertTrue(f.sent.isEmpty());
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
  }

  @Test
  public void oneWordOverAReplyDoesntStopItTwoDo() throws Exception {
    Fake f = playingReply("Hmm, yes", "", "Wait, stop");
    f.heardChars = LONG_REPLY.indexOf("Lisbon");
    // "Hmm, yes": a filler and one word.
    for (int i = 0; i < 60; i++) f.session.frame(frame(8000));
    f.quiet(1200);
    until(() -> f.transcriptions.get() >= 1);
    Thread.sleep(100);
    assertFalse(f.stopped);
    // "Wait, stop": two words of yours.
    assertTrue(talkOverUntilStopped(f, 8000, 200) > 0);
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    until(() -> reasons(f).contains("Reply stopped"));
    assertTrue(String.join("\n", f.log).contains("barge-in: 2 word(s) of yours heard over the reply (\"Wait, stop\")"));
  }

  @Test
  public void wordsOfTheReplyItselfAreItsEchoNotYours() {
    String reply = LONG_REPLY;
    int at = reply.indexOf("Lisbon");
    assertEquals(0, HandsFreeSession.ownWords("The train to Lisbon", reply, at));
    assertEquals(0, HandsFreeSession.ownWords("um, uh, hmm.", reply, at));
    assertEquals(1, HandsFreeSession.ownWords("Okay.", reply, at));
    assertEquals(2, HandsFreeSession.ownWords("Wait, stop.", reply, at));
    assertEquals(2, HandsFreeSession.ownWords("Hold on, the train", reply, at));
    String longer = "The flight is booked. " + "Nothing else is planned for that day. ".repeat(10);
    assertEquals("far from where it plays, a word of it is yours", 1, HandsFreeSession.ownWords("flight", longer, longer.length()));
    assertEquals(0, HandsFreeSession.ownWords("", reply, at));
    assertEquals("short words are yours", 2, HandsFreeSession.ownWords("Stop it", reply, at));
    assertEquals(0, HandsFreeSession.ownWords("Thanks for watching!", reply, at));
    assertEquals(2, HandsFreeSession.ownWords("don't go", "", 0));
  }

  @Test
  public void aReplyThatWouldPlayIntoYourWordsIsDroppedAndYourNextMessageSaysSo() throws Exception {
    // Philipp, 6 December 2026: "it should be dropped and you should know it was dropped and if
    // needed tell me again like a natural conversation where STH was interrupted."
    Fake f = new Fake("I'm still thinking about", "the hotel. Over.");
    f.session.judge = (said, ending) -> said.endsWith("Over.") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.1, 0);
    f.quiet(1000);
    f.speak();
    f.session.reply("r0", "Your table is booked.");
    Thread.sleep(100);
    assertTrue("not while you talk", f.spoken.isEmpty());
    f.quiet(1200); // Jev: not done. Your words are there: the reply is dropped, not kept.
    until(() -> f.session.held() == 0);
    for (int i = 0; i < 5; i++) {
      f.session.tick();
      f.quiet(500);
    }
    Thread.sleep(150);
    assertTrue("never into your pause, nor after it", f.spoken.isEmpty());
    assertTrue(reasons(f), reasons(f).contains("A reply wasn't played: you were saying something. Your next message tells the chief"));
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("chief message r0 dropped unplayed (21 characters): you're saying something (unsent words)"));
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("I'm still thinking about the hotel.\n\n[not played: \"Your table is booked.\"]", f.sent.get(0));
    Thread.sleep(150);
    assertTrue(f.spoken.isEmpty());
  }

  @Test
  public void aReplyDroppedForYourWordsIsToldWithTheCallsEndIfNoMessageGoes() throws Exception {
    Fake f = new Fake("I'm still thinking about");
    f.session.judge = (said, ending) -> verdict("unfinished", 0.1, 0);
    f.quiet(1000);
    f.speak();
    f.quiet(1200);
    until(() -> "unsent words".equals(f.session.yourTurn(f.now.get())));
    f.session.reply("r0", "Your table is booked.");
    assertEquals(0, f.session.held());
    f.session.end(false);
    assertTrue(f.spoken.isEmpty());
    assertTrue(f.session.endNote(), f.session.endNote().contains("[not played: \"Your table is booked.\"]"));
  }

  @Test
  public void overAloneJustAfterYourMessageWentDoesntDropItsReply() throws Exception {
    // Failure review, 6 December 2026: "over" said after Jev already sent the message dropped
    // the reply to it, and then came to nothing.
    Fake f = new Fake("Book the table for Friday. Over.", "Over.");
    f.quiet(1000);
    sendTurn(f, 1);
    f.speak(); // "Over." out of habit.
    f.session.reply("r1", "Booked for Friday.");
    f.quiet(1200);
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("Booked for Friday."), f.spoken);
    assertEquals(1, f.sent.size());
  }

  @Test
  public void fillersAndNoiseTextsDontCountAsWordsThatDropAReply() throws Exception {
    Fake f = new Fake("Thank you.", "Um, uh.");
    f.quiet(1000);
    f.speak();
    f.session.reply("r0", "Your table is booked.");
    f.quiet(1200);
    until(() -> "unsent words".equals(f.session.yourTurn(f.now.get())));
    f.session.tick();
    Thread.sleep(100);
    // Not words of yours that drop it: it's still there (it waits for your turn to end).
    assertEquals(String.join("\n", f.log), 1, f.session.held());
    assertFalse(String.join("\n", f.log).contains("dropped unplayed"));
  }

  @Test
  public void noiseBelowTheThresholdsNeverTakesTheFloor() throws Exception {
    Fake f = new Fake("should not be transcribed");
    f.quiet(2000);
    // Distant voices: not much louder than the background.
    for (int i = 0; i < 100; i++) f.session.frame(frame(120));
    // A click-like loud sound: under the 0.1 s a loud burst needs, far under the voice to take the turn.
    for (int i = 0; i < 4; i++) f.session.frame(frame(6000));
    f.quiet(1000);
    Thread.sleep(150);
    assertEquals(1, f.transcripts.size());
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
    // So a chief message is read right away.
    f.session.reply("r0", "An answer.");
    until(() -> f.spoken.size() == 1);
    assertEquals(List.of("An answer."), f.spoken);
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("noise ignored"));
  }

  @Test
  public void onceYouHaveTheFloorAShortOverStillCounts() throws Exception {
    Fake f = new Fake("Book the hotel", "over");
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel"));
    for (int i = 0; i < 20; i++) f.session.frame(frame(6000)); // 0.4 s: "Over."
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel", f.sent.get(0));
  }

  @Test
  public void aDictationSwitchedToHandsFreeStartsTheFirstTurn() throws Exception {
    Fake f = new Fake("I was dictating about the trip", "and the budget. Over.");
    java.io.ByteArrayOutputStream dictated = new java.io.ByteArrayOutputStream();
    for (int i = 0; i < 50; i++) dictated.writeBytes(frame(3000)); // A second of what was dictated.
    f.session.seed(dictated.toByteArray());
    until(() -> f.session.pending().equals("I was dictating about the trip"));
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("I was dictating about the trip and the budget.", f.sent.get(0));
  }

  @Test
  public void thePhaseIsListeningWorkingOrReading() throws Exception {
    Fake f = new Fake("Book the hotel. Over.");
    assertEquals(HandsFreeSession.Phase.LISTENING, f.session.phase());
    f.talk();
    until(() -> f.sent.size() == 1);
    until(() -> f.session.phase() == HandsFreeSession.Phase.WORKING);
    f.session.reply("r1", "On it, first thoughts.");
    until(() -> f.spoken.size() == 1);
    assertEquals(HandsFreeSession.Phase.READING, f.session.phase());
    f.done.run();
    assertEquals(HandsFreeSession.Phase.WORKING, f.session.phase());
    f.session.reply("r1", "The hotel is booked.");
    until(() -> f.spoken.size() == 2);
    f.done.run();
    assertEquals(HandsFreeSession.Phase.LISTENING, f.session.phase());
    assertEquals("", f.session.error());
  }

  @Test
  public void theButtonSendsButALongSilenceEndsTheCallSendingNothing() throws Exception {
    Fake f = new Fake("Remind me to call Jana", "and buy milk");
    f.session.tick(); // The call's first second: the silence counts from here.
    f.talk();
    until(() -> !f.session.pending().isEmpty());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Remind me to call Jana", f.sent.get(0));
    f.talk();
    until(() -> !f.session.pending().isEmpty());
    // No send after 15 s any more: your words wait for Jev, Send, or more words.
    f.now.addAndGet(f.session.silenceEndMs - 1000);
    f.session.tick();
    Thread.sleep(200);
    assertEquals(1, f.sent.size());
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    // The long silence (8 s here, 2 minutes by default): the call ends, nothing is sent.
    f.now.addAndGet(1000);
    f.session.tick();
    assertEquals(HandsFreeSession.State.ENDED, f.session.state());
    assertTrue(f.session.awaitDelivered(3000));
    assertTrue(f.session.sendLeftover(f.now.get() + 5000));
    assertEquals(List.of("Remind me to call Jana"), f.sent);
    assertTrue(reasons(f), reasons(f).contains("Call ended after 8 s of silence; nothing was sent"));
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("8 s of silence: ending the call, sending nothing (your unsent words \"and buy milk\" are let go)"));
    assertEquals(120_000, HandsFree.DEFAULT_SILENCE_END_MS);
  }

  @Test
  public void theSilenceCountsFromYourSpeechAndTheRepliesNotWhileTheChiefsReplyPlays() throws Exception {
    Fake f = new Fake("Book the hotel. Over.");
    f.session.tick();
    f.now.addAndGet(5000);
    f.talk(); // You talk: the silence starts again.
    until(() -> f.sent.size() == 1);
    f.now.addAndGet(5000);
    f.session.tick();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    f.session.reply("r1", "Booked.");
    until(() -> f.spoken.size() == 1);
    f.audioPlaying = true;
    for (int i = 0; i < 20; i++) { // A long reply plays: no silence.
      f.now.addAndGet(1000);
      f.session.tick();
    }
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    f.done.run();
    f.now.addAndGet(7000);
    f.session.tick();
    assertEquals("7 s since the reply ended", HandsFreeSession.State.LISTENING, f.session.state());
    f.now.addAndGet(1000);
    f.session.tick();
    assertEquals(HandsFreeSession.State.ENDED, f.session.state());
    assertEquals(List.of("Book the hotel."), f.sent);
  }

  @Test
  public void theButtonPressedWhileTheLastPartIsBeingWrittenDownSendsIt() throws Exception {
    // The part ended (short pause) and the speech model is still working when the button is
    // pressed: it must go once written down, not be dropped as an empty turn.
    Fake f = new Fake("Book a table for four, tonight at eight");
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    assertEquals("", f.session.pending());
    f.session.sendNow();
    f.slow.countDown();
    until(() -> f.sent.size() == 1);
    assertEquals("Book a table for four, tonight at eight", f.sent.get(0));
    assertEquals("", f.session.pending());
  }

  @Test
  public void theButtonWaitsForEveryPartStillBeingWrittenDown() throws Exception {
    Fake f = new Fake("First part.", "Second part.");
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    f.talk();
    f.session.sendNow();
    f.slow.countDown();
    until(() -> f.sent.size() == 1);
    Thread.sleep(200);
    assertEquals(1, f.sent.size());
    assertEquals("First part. Second part.", f.sent.get(0));
  }

  @Test
  public void aPressShowsSendingAtOnceAndASecondPressDoesNothing() throws Exception {
    Fake f = new Fake("Book the table");
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    f.session.sendNow();
    assertEquals(HandsFreeSession.Phase.SENDING, f.session.phase());
    f.session.sendNow();
    f.slow.countDown();
    until(() -> f.sent.size() == 1);
    Thread.sleep(200);
    assertEquals(1, f.sent.size());
    assertTrue(f.log.stream().anyMatch(l -> l.contains("send pressed again")));
  }

  @Test
  public void aPressRightAfterAMessageWentDoesntSendTheNextWordsOnTheirOwn() throws Exception {
    // Philipp's "don't see the": a second press for the same message sent the next fragment.
    Fake f = new Fake("That was the whole thing.", "don't see the");
    f.talk();
    until(() -> !f.session.pending().isEmpty());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    f.talk();
    until(() -> f.session.pending().equals("don't see the"));
    f.session.sendNow(); // Same instant on the fake clock: a repeated press.
    Thread.sleep(200);
    assertEquals(1, f.sent.size());
    assertEquals("don't see the", f.session.pending());
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    until(() -> f.sent.size() == 2);
    assertEquals("don't see the", f.sent.get(1));
  }

  @Test
  public void whatYouSayNextIsWrittenDownWhileBbIsSlow() throws Exception {
    // Delivering a message must not hold up writing down the next turn, and messages keep their order.
    Fake f = new Fake("First message. Over.", "Second message. Over.");
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.phase() == HandsFreeSession.Phase.SENDING);
    f.talk();
    until(() -> f.log.stream().anyMatch(l -> l.contains("Second message")));
    assertEquals(0, f.sent.size());
    f.slowBb.countDown();
    until(() -> f.sent.size() == 2);
    assertEquals("First message.", f.sent.get(0));
    assertEquals("Second message.", f.sent.get(1));
  }

  @Test
  public void theLastMessageStillGoesWhenTheCallEndsWithIt() throws Exception {
    Fake f = new Fake("Order the parts, end the call");
    f.slowBb = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.state() == HandsFreeSession.State.ENDED);
    f.slowBb.countDown();
    assertTrue(f.session.awaitDelivered(2000));
    assertEquals(1, f.sent.size());
    assertEquals("Order the parts", f.sent.get(0));
  }

  // ------------------------------------------------------------------ the chief's side

  @Test
  public void spokenRepliesAreFoundByTagAndRequest() throws Exception {
    JSONObject m = new JSONObject().put("event", "message").put("tags", new org.json.JSONArray().put("talkrouter-speak").put("req-abc234"));
    assertEquals("abc234", ChiefText.spokenRequest(m));
    JSONObject paste = new JSONObject().put("tags", new org.json.JSONArray().put("talkrouter-paste").put("req-abc234"));
    assertEquals("", ChiefText.spokenRequest(paste));
    assertEquals("", ChiefText.spokenRequest(new JSONObject().put("event", "keepalive")));
    // The talker's updates from the chief: spoken, without a request.
    JSONObject untagged = new JSONObject().put("event", "message").put("tags", new org.json.JSONArray().put("talkrouter-speak"));
    assertEquals("", ChiefText.spokenRequest(untagged));
    assertTrue(ChiefText.spoken(untagged));
    assertTrue(ChiefText.spoken(m));
    assertFalse(ChiefText.spoken(paste));
    assertFalse(ChiefText.spoken(new JSONObject().put("event", "keepalive")));
  }

  @Test
  public void handsFreeMessagesAreTaggedAndTheSkillExplainsThem() throws Exception {
    String m = BbBridge.message("Book a table", List.of(), HandsFree.TAG, "k3x9qa");
    assertEquals("Book a table\n\n[hands-free]\n\n[request: k3x9qa]", m);
    String skill =
        new String(
            java.nio.file.Files.readAllBytes(java.nio.file.Path.of("src/main/assets/skills/dictate-and-delegate/SKILL.md")),
            java.nio.charset.StandardCharsets.UTF_8);
    assertTrue(skill.contains("[hands-free]"));
    assertTrue(skill.contains("Tags: talkrouter-speak,req-<id>"));
    assertTrue(skill.contains("send one spoken reply, soon"));
    assertFalse("no queue (3.4.0)", skill.contains("[your reply hasn't played yet"));
    assertTrue(skill.contains("A discarded reply counts as unsaid"));
    assertTrue(skill.contains("tag every spoken reply with the request ID of {{NAME}}'s latest message"));
    assertTrue(skill.contains("[hands-free call started]") && skill.contains("[hands-free call ended]"));
    assertTrue(skill.contains("[not played: \"…\"]") && skill.contains("[not played from there: \"…\"]"));
    assertFalse(skill.contains("quick spoken reaction"));
  }

  @Test
  public void theVoiceRequestNamesModelAndVoice() throws Exception {
    JSONObject b = Voice.body(Voice.KOKORO, "Hello");
    assertEquals("hexgrad/kokoro-82m", b.getString("model"));
    assertEquals("af_heart", b.getString("voice"));
    assertEquals("mp3", b.getString("response_format"));
    assertEquals(Voice.KOKORO, Voice.choice("nonsense"));
    assertEquals(Voice.ELEVEN, Voice.choice("eleven"));
  }

  // ------------------------------------------------------------------ the voice never leaves you stuck

  @Test
  public void whileAReplysAudioIsFetchedTheFloorStaysOpenAndYouCanTalk() throws Exception {
    Fake f = new Fake("Wait, one more thing. Over.");
    java.util.concurrent.CountDownLatch fetched = new java.util.concurrent.CountDownLatch(1);
    f.prepare =
        text -> {
          try {
            fetched.await();
          } catch (InterruptedException ignored) {
            /* Go on. */
          }
          return text;
        };
    f.quiet(1000);
    f.session.reply("r0", "Here's the answer.");
    Thread.sleep(100);
    // Not read yet: the microphone is on and the floor open.
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
    f.speak(); // You take it meanwhile: the reply waits.
    fetched.countDown();
    Thread.sleep(100);
    assertTrue(f.spoken.isEmpty());
    f.quiet(1200);
    until(() -> f.sent.size() == 1); // Your message went: dropped, its voice let go.
    until(() -> f.dropped.size() == 1);
    assertEquals("Wait, one more thing.\n\n[not played: \"Here's the answer.\"]", f.sent.get(0));
    f.session.tick();
    Thread.sleep(200);
    assertTrue(f.spoken.isEmpty());
  }

  @Test
  public void audioThatNeverStartsIsGivenUpSoonAndNotedAsNotHeard() throws Exception {
    Fake f = new Fake("What did you say? Over.");
    f.audioStarts = false;
    f.quiet(1000);
    f.session.reply("r0", "The meeting moved to three.");
    until(() -> f.spoken.size() == 1);
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    f.session.tick();
    assertEquals(HandsFreeSession.State.READING, f.session.state()); // Not yet.
    // Tried once more (its voice fetched afresh), then it counts as not heard.
    for (int i = 1; i <= 1 + HandsFreeSession.RETRIES; i++) {
      int tries = i;
      until(() -> f.spoken.size() == tries);
      f.now.addAndGet(HandsFreeSession.START_MS + 1);
      f.session.tick();
    }
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(1, f.session.unheard());
    assertEquals(1 + HandsFreeSession.RETRIES, f.spoken.size());
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("What did you say?\n\n[not played: \"The meeting moved to three.\"]", f.sent.get(0));
    assertEquals(0, f.session.unheard());
  }

  @Test
  public void audioThatPlaysFarTooLongIsLetGo() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    f.session.reply("r0", "A reply of two seconds.");
    until(() -> f.spoken.size() == 1);
    f.now.addAndGet(2000 + HandsFreeSession.OVERRUN_MS - 100);
    f.session.tick();
    assertEquals(HandsFreeSession.State.READING, f.session.state()); // Still within its length.
    f.now.addAndGet(200);
    f.session.tick();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("played too long"));
  }

  @Test
  public void aVoiceThatFailsReturnsToListeningAtOnce() throws Exception {
    Fake f = new Fake();
    f.audioStarts = false;
    f.quiet(1000);
    f.session.reply("r0", "Can't be played.");
    for (int i = 1; i <= 1 + HandsFreeSession.RETRIES; i++) {
      int tries = i;
      until(() -> f.spoken.size() == tries);
      f.fail.run(); // The player reports an error before any audio.
    }
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(1, f.session.unheard());
  }

  @Test
  public void aReplyWhoseVoiceFailsIsTriedAgainAndHeard() throws Exception {
    Fake f = new Fake();
    f.audioStarts = false;
    f.quiet(1000);
    f.session.reply("r0", "The table is booked.");
    until(() -> f.spoken.size() == 1);
    f.audioStarts = true; // Played the second time.
    f.fail.run(); // Android's voice couldn't play it.
    until(() -> f.spoken.size() == 2); // Its voice fetched again, and played.
    f.done.run();
    assertEquals(0, f.session.unheard());
    assertTrue(reasons(f), reasons(f).contains("Reply couldn't be played (the voice stopped): trying again"));
  }

  @Test
  public void writingDownThatHangsIsGivenUpTriedOnceMoreAndShown() throws Exception {
    long was = HandsFreeSession.writeTimeoutMs;
    HandsFreeSession.writeTimeoutMs = 300;
    try {
      Fake f = new Fake("Book the table", "Book the table");
      f.slow = new java.util.concurrent.CountDownLatch(1); // Both tries hang.
      f.talk();
      until(() -> f.session.checkStep().equals("writing"));
      assertEquals(HandsFreeSession.Live.WRITING, f.session.live());
      until(() -> reasons(f).contains("Writing down took over ") && reasons(f).contains(": trying once more"));
      until(() -> reasons(f).contains("Couldn't write down"));
      f.slow.countDown();
      // Kept: Send writes it down and sends it.
      f.session.sendNow();
      until(() -> f.sent.size() == 1);
    } finally {
      HandsFreeSession.writeTimeoutMs = was;
    }
  }

  @Test
  public void wordsNotSentWhenTheCallEndsAreSentBeforeItsEnd() throws Exception {
    Fake f = new Fake("And also look at the latency");
    f.session.judge = (said, ending) -> verdict("more", 0.1, 0);
    f.talk();
    until(() -> f.session.pending().equals("And also look at the latency"));
    f.session.end();
    assertTrue(f.session.awaitDelivered(2000));
    assertEquals(List.of("And also look at the latency"), f.sent);
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("they're sent before the call's end"));
  }

  @Test
  public void wordsNotYetWrittenDownWhenTheCallEndsAreWrittenDownAndSent() throws Exception {
    Fake f = new Fake("Order the parts");
    f.quiet(1000);
    f.speak(); // Still talking when the call ends: the part ends with it.
    f.session.end();
    assertTrue(f.session.awaitDelivered(3000));
    assertEquals(List.of("Order the parts"), f.sent);
  }

  @Test
  public void aTranscriptionThatFailsKeepsYourWordsAndTheNextCheckTriesAgain() throws Exception {
    Fake f = new Fake(); // No transcripts queued: the speech model fails.
    f.quiet(1000);
    f.talk();
    until(() -> !f.session.error().isEmpty());
    // Your turn is kept: a reply waits for it.
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
    f.session.reply("r0", "Read now.");
    f.quiet(400);
    Thread.sleep(100);
    assertTrue(f.spoken.isEmpty());
    f.transcripts.add("Book the hotel. Over.");
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel.\n\n[not played: \"Read now.\"]", f.sent.get(0));
    f.session.tick();
    Thread.sleep(200);
    assertTrue("dropped: it was for before your turn", f.spoken.isEmpty());
  }

  @Test
  public void aReplyLongerThanItsEstimateIsNeverCutWhileItsAudioPlays() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    f.session.reply("r0", "A long reply that takes longer than the voice said.");
    until(() -> f.spoken.size() == 1);
    f.audioPlaying = true;
    for (int i = 0; i < 30; i++) { // A minute past its two seconds, still playing.
      f.now.addAndGet(2000);
      f.session.tick();
    }
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    f.done.run(); // Played to the end: heard.
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(0, f.session.unheard());
  }

  // ------------------------------------------------------------------ talking over a reply

  static final String LONG_REPLY =
      "The flight leaves at nine in the morning from gate twelve. The train to Lisbon costs about forty euros if you book today.";

  /** A reply playing, what's left of its echo after the phone's echo cancellation in the mic. */
  static Fake playingReply(String... transcripts) throws Exception {
    Fake f = new Fake(transcripts);
    f.quiet(1000);
    f.session.reply("r1", LONG_REPLY);
    until(() -> f.spoken.size() == 1);
    for (int i = 0; i < 100; i++) f.session.frame(frame(i % 7 == 0 ? 700 : 300)); // Its leftover echo.
    assertFalse("its own echo doesn't stop it", f.stopped);
    f.heardChars = LONG_REPLY.indexOf("from gate");
    return f;
  }

  /**
   * Feeds your speech over the reply (a frame each 5 ms: what's heard is written down meanwhile)
   * until it stops, at most limit frames: how many it took, -1 if it didn't.
   */
  static int talkOverUntilStopped(Fake f, int amplitude, int limit) throws Exception {
    for (int i = 1; i <= limit; i++) {
      f.session.frame(frame(amplitude));
      Thread.sleep(5);
      if (f.stopped) return i;
    }
    return -1;
  }

  @Test
  public void talkingOverAReplyPausesItAndYourMessageDropsTheRestAndSaysHowFarYouHeard() throws Exception {
    // Without live transcription: what you say over it is written down to check for words.
    Fake f = playingReply("Hold on, book", "Hold on, book the train instead.", "Over.");
    f.heardChars = LONG_REPLY.indexOf("Lisbon");
    int frames = talkOverUntilStopped(f, 8000, 200); // You, over the reply.
    assertTrue("stopped once your words were heard: " + frames, frames > 0);
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals("written down to check", 1, f.transcriptions.get());
    until(() -> reasons(f).contains("Reply stopped")); // Logged on the checking thread, after the stop.
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("barge-in: 2 word(s) of yours heard over the reply (\"Hold on, book\")"));
    assertTrue(reasons(f), reasons(f).contains("Reply stopped: you talked over it. Your next message tells the chief how far you heard"));
    assertEquals("the rest isn't played again", 0, f.session.held());
    // You go on: all of it is your turn.
    for (int i = 0; i < 30; i++) f.session.frame(frame(8000));
    f.quiet(1200);
    until(() -> f.session.pending().equals("Hold on, book the train instead."));
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Hold on, book the train instead.\n\n[heard up to: \"…the morning from gate twelve. The train to\"] [not played from there: \"Lisbon costs about forty euros if you book today.\"]", f.sent.get(0));
    // Nothing of it plays again.
    f.quiet(3000);
    f.now.addAndGet(30_000);
    f.session.tick();
    Thread.sleep(200);
    assertEquals(List.of(LONG_REPLY), f.spoken);
    assertEquals(0, f.session.unheard());
  }

  @Test
  public void aReplyTalkedOverWithNoMessageAfterItIsNotedWithTheCallsEnd() throws Exception {
    Fake f = playingReply("Hold on", "");
    f.heardChars = LONG_REPLY.indexOf("twelve");
    assertTrue(talkOverUntilStopped(f, 8000, 200) > 0);
    f.quiet(1200); // Your turn's words: none in the end, nothing to send.
    until(() -> f.transcriptions.get() == 2);
    Thread.sleep(100);
    f.session.end();
    assertEquals("\n\n[heard up to: \"…leaves at nine in the morning from gate\"] [not played from there: \"twelve. The train to Lisbon costs about forty euros if you book…\"]", f.session.endNote());
    assertTrue(f.sent.isEmpty());
  }

  @Test
  public void aReplyArrivingWhileYouTalkIsDroppedAlsoWhenYouSendWithTheButton() throws Exception {
    Fake f = new Fake("I was thinking about the trip");
    f.quiet(1000);
    f.speak();
    f.session.reply("r1", "Your table is booked.");
    Thread.sleep(150);
    assertTrue("not while you talk", f.spoken.isEmpty());
    f.quiet(1600); // Your pause: your words unsent, still your turn.
    Thread.sleep(150);
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("I was thinking about the trip\n\n[not played: \"Your table is booked.\"]", f.sent.get(0));
    f.session.tick();
    Thread.sleep(200);
    assertTrue("never after your turn either", f.spoken.isEmpty());
  }

  @Test
  public void clattersAndItsOwnEchoNeverStopAReply() throws Exception {
    Fake f = playingReply();
    for (int i = 0; i < 6; i++) {
      for (int k = 0; k < 10; k++) f.session.frame(frame(9000)); // 200 ms, far louder than the room.
      for (int k = 0; k < 80; k++) f.session.frame(frame(300)); // 1.6 s of its leftover echo.
    }
    assertFalse(f.stopped);
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    assertEquals(HandsFreeSession.Live.PLAYING, f.session.live());
    assertEquals(0, f.transcriptions.get());
    f.done.run();
    assertEquals(0, f.session.unheard());
    assertEquals("", f.session.pending());
  }

  @Test
  public void theNotesSayHowMuchOfAReplyWasHeard() {
    // What was heard, and from where it was cut what didn't play: the chief says again what still matters.
    assertEquals("[heard up to: \"…leaves at nine in the morning from gate\"] [not played from there: \"twelve. The train to Lisbon costs about forty euros if you book…\"]",
        HandsFreeSession.heardUpTo(LONG_REPLY, LONG_REPLY.indexOf("twelve")));
    // A word cut in the middle isn't counted as heard.
    assertTrue(HandsFreeSession.heardUpTo(LONG_REPLY, LONG_REPLY.indexOf("leaves") + 3).startsWith("[heard up to: \"The flight\"] [not played from there: \"leaves at nine"));
    // All of it heard: nothing more to say.
    assertEquals("[heard up to: \"…costs about forty euros if you book today.\"]", HandsFreeSession.heardUpTo(LONG_REPLY, LONG_REPLY.length()));
    // Hardly anything heard: as if not played at all.
    assertTrue(HandsFreeSession.heardUpTo(LONG_REPLY, 3).startsWith("[not played: \"The flight leaves"));
  }

  // ------------------------------------------------------------------ taking the turn, and the send word

  @Test
  public void speechWithLittleGapsTakesTheTurn() throws Exception {
    // Real dead calls: "Hi, can you hear me" in short loud bits, never a second without a gap.
    Fake f = new Fake("Hi, can you hear me?");
    for (int i = 0; i < 100; i++) f.session.frame(frame(212)); // A room: background about 150.
    for (int b = 0; b < 3; b++) { // 0.2 s bits at about 5× the background, 0.2 s gaps.
      for (int i = 0; i < 10; i++) f.session.frame(frame(1100));
      for (int i = 0; i < 10; i++) f.session.frame(frame(212));
    }
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
    for (int i = 0; i < 60; i++) f.session.frame(frame(212));
    until(() -> f.session.pending().equals("Hi, can you hear me?"));
  }

  @Test
  public void aShortClearlyLoudBurstTakesTheTurn() throws Exception {
    Fake f = new Fake("Hello?");
    f.quiet(1000);
    for (int i = 0; i < 6; i++) f.session.frame(frame(6000)); // 0.12 s, far louder than the room.
    f.quiet(1200);
    until(() -> f.session.pending().equals("Hello?"));
  }

  @Test
  public void theBackgroundIsLearnedFastAtTheStart() {
    HandsFree.Segmenter s = new HandsFree.Segmenter(800, pcm -> {});
    feed(s, 50, 600);
    assertTrue("background " + s.background(), s.background() < 60);
  }

  @Test
  public void sendWritesDownSoundsThatDidntCountAsSpeech() throws Exception {
    Fake f = new Fake("Hi, can you hear me?");
    for (int i = 0; i < 100; i++) f.session.frame(frame(212));
    for (int b = 0; b < 2; b++) { // Two bits too short to take the turn.
      for (int i = 0; i < 4; i++) f.session.frame(frame(1100));
      for (int i = 0; i < 60; i++) f.session.frame(frame(212));
    }
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Hi, can you hear me?", f.sent.get(0));
    assertTrue(reasons(f), reasons(f).contains("Send: writing down what didn't count as speech"));
  }

  @Test
  public void theSendWordOnItsOwnAfterSendIsntAnEmptyTurn() throws Exception {
    // 22:37: Send pressed while the part was written down, then "over." came as a part of its own.
    Fake f = new Fake("Maybe it's also not needed", "over.");
    f.talk();
    until(() -> !f.session.pending().isEmpty());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    f.talk();
    until(() -> reasons(f).contains("Send word heard: your message had already gone"));
    assertEquals(1, f.sent.size());
    assertFalse(String.join("\n", f.log), String.join("\n", f.log).contains("your turn ended without a message"));
  }

  @Test
  public void eachCheckWritesDownOnlyTheNewPartAndSendRightAfterWritesNothing() throws Exception {
    Fake f = new Fake("Book the", "hotel for Friday");
    f.talk();
    until(() -> f.session.pending().equals("Book the"));
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel for Friday"));
    assertEquals(2, f.transcriptions.get());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel for Friday", f.sent.get(0));
    assertEquals("Send after a check: nothing written down again", 2, f.transcriptions.get());
  }

  @Test
  public void onlyTheNewPartIsWrittenDownAtAPauseButTheWholeTurnInOnePassIsWhatGoes() throws Exception {
    // On its own, a part's first word came out wrong; in one pass with the rest it's right.
    Fake f = new Fake("Book that", "hotel for Friday. Over.");
    f.wholeAs = t -> t.replace("Book that", "Book the");
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return said.endsWith("Over.") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.1, 0);
    };
    f.talk();
    until(() -> f.session.pending().equals("Book that"));
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel for Friday.", f.sent.get(0));
    assertEquals("each part written down once, on its own", 2, f.transcriptions.get());
    assertEquals("Jev judges the parts' text, whole, once there's a send word", List.of("Book that hotel for Friday. Over."), asked);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("check (pause): 2 part(s), "));
    assertTrue(log, log.contains("1 new (1.") && log.contains(" s) written down in "));
    assertTrue(log, log.contains("whole turn (2 parts) written down in "));
    assertTrue(log, log.contains("it changed 1 of 6 words of the parts' text"));
  }

  @Test
  public void whenTheWholeTurnsPassFailsThePartsTextGoes() throws Exception {
    Fake f = new Fake("Book the hotel", "for Friday. Over.");
    f.wholeFails = true;
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel"));
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel for Friday.", f.sent.get(0));
    assertTrue(String.join("\n", f.log).contains("the whole turn couldn't be written down (Fake provider error): the parts' text goes"));
  }

  @Test
  public void endingTheCallWhileTheWholePassIsWaitedForSendsYourWordsOnce() throws Exception {
    Fake f = new Fake("Book the hotel", "for Friday. Over.");
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel"));
    f.slowWhole = new java.util.concurrent.CountDownLatch(1);
    f.talk(); // Jev (none: the send word) says done; sending waits for the whole pass.
    until(() -> f.wholes.get() >= 1);
    f.session.end();
    f.slowWhole.countDown();
    Thread.sleep(500);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertTrue(f.sent.get(0), f.sent.get(0).startsWith("Book the hotel for Friday"));
  }

  @Test
  public void talkingOnWhileTheWholePassIsWaitedForMeansNoSendYet() throws Exception {
    Fake f = new Fake("Book the hotel", "for Friday. Over.", "and the car. Over.");
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel"));
    f.slowWhole = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.wholes.get() >= 1);
    f.speak(); // On you go, mid-sentence.
    f.slowWhole.countDown();
    Thread.sleep(300);
    assertEquals(0, f.sent.size());
    f.slowWhole = null;
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel for Friday. Over. and the car.", f.sent.get(0));
  }

  @Test
  public void whenThePartsHaveNoWordsButTheWholePassHasThemTheyGo() throws Exception {
    // Each part alone came out empty (the first kept: you talked on while it was checked); in one
    // pass the words are there.
    Fake f = new Fake("", "");
    f.wholeAs = t -> "Book the table. Over.";
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    until(() -> f.session.checkStep().equals("writing"));
    f.speak(); // On you go while it's written down.
    f.slow.countDown();
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void yourLastWordsGoAsFarAsTheyWereWrittenDownWhenThRestFails() throws Exception {
    Fake f = new Fake("Book the hotel"); // The next part's transcription fails.
    f.session.judge = (said, ending) -> verdict("more", 0.1, 0);
    f.talk();
    until(() -> f.session.pending().equals("Book the hotel"));
    f.speak();
    f.session.end();
    for (int i = 0; i < 250 && f.sent.isEmpty(); i++) Thread.sleep(20); // The fake waits 2 s for the part's text.
    assertEquals(String.join("\n", f.log), List.of("Book the hotel"), f.sent);
    assertTrue(String.join("\n", f.log).contains("some of your last words couldn't be written down"));
  }

  @Test
  public void aReplyThatStopsPartWayIsNotPlayedAgainAndYourNextMessageSaysHowFar() throws Exception {
    Fake f = new Fake("Thanks. Over.");
    f.quiet(1000);
    f.session.reply("r1", LONG_REPLY);
    until(() -> f.spoken.size() == 1);
    f.heardChars = LONG_REPLY.indexOf("Lisbon");
    f.fail.run(); // Its audio stopped coming part-way.
    Thread.sleep(300);
    assertEquals("not played again", 1, f.spoken.size());
    assertTrue(reasons(f), reasons(f).contains("Reply stopped part-way"));
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("Thanks.\n\n[heard up to: \"…the morning from gate twelve. The train to\"] [not played from there: \"Lisbon costs about forty euros if you book today.\"]", f.sent.get(0));
  }

  @Test
  public void wordsChangedCountsWordsAddedDroppedOrChanged() {
    assertEquals(0, HandsFreeSession.wordsChanged("Book the hotel.", "book the  hotel"));
    assertEquals(1, HandsFreeSession.wordsChanged("Book that hotel", "Book the hotel"));
    assertEquals(2, HandsFreeSession.wordsChanged("Book the hotel", "Book the hotel for Friday"));
    assertEquals(3, HandsFreeSession.wordsChanged("", "one two three"));
  }

  // ------------------------------------------------------------------ live transcription

  /** Live transcription that says what the test tells it to, and counts what it heard. */
  static final class FakeLive implements HandsFreeSession.LiveText {
    final HandsFreeSession session;
    volatile String text = "";
    /** What the model's final text of it will be (null: the live text as it is). */
    volatile String finalText;
    volatile boolean failed;
    final List<String> taken = new CopyOnWriteArrayList<>();
    /** The silence before the last word, as the provider's word times would say (null: unknown). */
    volatile Double gap;
    final java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger(),
        loud = new java.util.concurrent.atomic.AtomicInteger(), discards = new java.util.concurrent.atomic.AtomicInteger();

    FakeLive(Fake f) {
      session = f.session;
      session.live = this;
    }

    /** The model's live text is now this. */
    void say(String t) {
      text = t;
      session.liveText(t);
    }

    void fail(String why) {
      failed = true;
      session.liveFailed(why);
    }

    public void audio(byte[] frame) {
      frames.incrementAndGet();
      if (HandsFree.Segmenter.level(frame, frame.length) > 250) loud.incrementAndGet();
    }

    public void speech() {}

    public Double gapBeforeLastWord() {
      return gap;
    }

    public String text() {
      return text;
    }

    public String take(long waitMs) throws Exception {
      if (failed) throw new java.io.IOException("connection lost");
      String t = finalText != null ? finalText : text;
      finalText = null;
      text = "";
      taken.add(t);
      return t;
    }

    public void discard() {
      text = "";
      discards.incrementAndGet();
    }

    /** What the session asked of the next connection (cleanStart), in order. */
    final List<Boolean> cleans = new CopyOnWriteArrayList<>();

    public void cleanStart(boolean on) {
      cleans.add(on);
    }

    /** A clean connection is open: nothing of before in its text, the session is told. */
    void opened() {
      text = "";
      session.liveOpened();
    }

    public boolean working() {
      return !failed;
    }

    public String failure() {
      return failed ? "connection lost" : "";
    }

    public void close() {}
  }

  @Test
  public void aSendWordAtTheEndOfTheLiveTextSendsAtOnceWithoutAPauseOnceJevAgrees() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak(); // Still talking: no pause yet.
    live.say("Book the table for Friday");
    assertEquals("Book the table for Friday", f.session.pending());
    live.finalText = "Book the table for Friday. Over.";
    live.say("Book the table for Friday over");
    Thread.sleep(100);
    assertEquals("not before you're quiet a moment after it", 0, f.sent.size());
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for Friday.", f.sent.get(0));
    assertEquals("nothing written down from audio", 0, f.transcriptions.get());
    assertEquals("Jev asked once, about the live text", List.of("Book the table for Friday over"), asked);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("live text ends with the send phrase: \"Book the table for Friday over\""));
    assertTrue(log, log.contains("Jev on the send phrase in "));
    assertTrue(log, log.contains("send phrase: quiet "));
    assertTrue(log, log.contains("ms after the phrase was heard)"));
    // The stretch it was said in ends at the pause: it went with the message, nothing more is checked.
    f.quiet(1200);
    Thread.sleep(150);
    assertTrue(String.join("\n", f.log).contains("the rest of the stretch with the phrase"));
    assertEquals(1, f.sent.size());
    assertFalse(reasons(f), reasons(f).contains("heard no words"));
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
  }

  @Test
  public void withoutJevTheSendWordSendsAndEndTheCallEndsIt() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    live.say("Remind me to call Jana. Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Remind me to call Jana.", f.sent.get(0));
    f.quiet(1200);
    Thread.sleep(150);
    f.speak();
    live.say("Thanks, that was everything. End the call.");
    f.quiet(800);
    Thread.sleep(200);
    // No Jev to confirm the goodbye: not at once; at the pause the end words still end it.
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertTrue(String.join("\n", f.log).contains("Jev couldn't confirm the goodbye (no judge): not ended"));
    f.quiet(600);
    until(() -> f.session.state() == HandsFreeSession.State.ENDED);
    until(() -> f.sent.size() == 2); // The last words go after the end.
    assertEquals("Thanks, that was everything.", f.sent.get(1));
  }

  @Test
  public void aSendWordWhoseFinalTextGoesOnSendsNothing() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.9, 0); // Jev took it for the end: the final text says otherwise.
    f.quiet(1000);
    f.speak();
    // The live text ended with "over" for a moment; the final text goes on.
    live.finalText = "The game is over and then we left";
    live.say("The game is over");
    f.quiet(400);
    until(() -> String.join("\n", f.log).contains("doesn't end with the phrase"));
    assertEquals(0, f.sent.size());
    live.say("and the train was late. Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("The game is over and then we left and the train was late.", f.sent.get(0));
  }

  @Test
  public void endTheCallWithoutAPauseAfterItIsAHesitationNotAGoodbye() throws Exception {
    // "Should we end the call … tomorrow": a hesitation after "call" doesn't hang up.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    live.say("Should we end the call");
    f.quiet(300); // A hesitation, shorter than hanging up waits for.
    f.speak();
    live.say("Should we end the call tomorrow");
    f.quiet(800);
    Thread.sleep(200);
    String log = String.join("\n", f.log);
    assertEquals(log, HandsFreeSession.State.LISTENING, f.session.state());
    assertTrue(log, log.contains("you went on after the phrase: not an ending"));
    assertEquals(log, 0, f.sent.size());
  }

  @Test
  public void jevConfirmsAGoodbyeBeforeTheCallEnds() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return said.contains("Thanks") ? verdict("end", 0.9, 0.95) : verdict("request", 0.2, 0.1);
    };
    f.quiet(1000);
    f.speak();
    live.say("Ask Jana how to end the call"); // Then quiet: but it's not a goodbye.
    f.quiet(800);
    until(() -> String.join("\n", f.log).contains("Jev: not a goodbye"));
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    f.speak();
    live.say("Ask Jana how to end the call and tell her. Thanks, end the call.");
    f.quiet(800);
    until(() -> f.session.state() == HandsFreeSession.State.ENDED);
    assertEquals("Ask Jana how to end the call and tell her. Thanks", f.sent.get(0));
  }

  @Test
  public void aReplyAfterASendPhraseDoesntCostTheNextStretch() throws Exception {
    Fake f = new Fake("Second.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> overIsDone(said);
    f.quiet(1000);
    f.speak();
    live.say("Book the table. Over.");
    f.quiet(400); // Sent while the stretch goes on: its rest went with the message.
    until(() -> f.sent.size() == 1);
    f.session.reply("r1", "Done.");
    f.quiet(1200);
    until(() -> f.spoken.size() == 1);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    live.fail("connection lost");
    f.talk(); // The next stretch is yours, written down.
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    for (int i = 0; i < 100 && f.sent.size() < 2; i++) Thread.sleep(20);
    assertEquals(String.join("\n", f.log), List.of("Book the table.", "Second."), f.sent);
  }

  @Test
  public void theCallBarSaysConnectingUntilTheChiefIsReachedAndACancelledCallSendsNothing() throws Exception {
    Fake f = new Fake("Book the table.");
    assertFalse(f.session.sentAny());
    f.session.reaching(true);
    assertEquals("Connecting…", HandsFreeService.shortLabel(f.session));
    assertEquals("Connecting to your chief…", HandsFreeService.liveLabel(f.session));
    f.session.reaching(false);
    assertEquals("Listening", HandsFreeService.shortLabel(f.session));
    // Words said, then the call cancelled (unreachable, or ended right away): none of them go.
    f.quiet(1000);
    f.talk();
    f.session.end(false);
    Thread.sleep(300);
    assertEquals(List.of(), f.sent);
    assertFalse(f.session.sentAny());
  }

  @Test
  public void anEndedCallHasSentWhatWasHandedOver() throws Exception {
    Fake f = new Fake("Book the table.");
    f.quiet(1000);
    f.talk();
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertTrue(f.session.sentAny());
  }

  @Test
  public void audioWithoutLiveTextIsWrittenDownNotDropped() throws Exception {
    // Send pressed before the first live words came (or a short turn they never came for).
    Fake f = new Fake("Book the table.");
    new FakeLive(f);
    List<HandsFreeSession.Cue> cues = new CopyOnWriteArrayList<>();
    f.session.cues = cues::add;
    f.quiet(1000);
    f.talk();
    until(() -> f.session.pending().equals("Book the table."));
    assertTrue(String.join("\n", f.log).contains("no live text for 1."));
    // Not silent: no preview this turn, so it's on screen and heard.
    assertTrue(reasons(f), reasons(f).contains("Live transcription brought no words for 1."));
    assertTrue(cues.toString(), cues.contains(HandsFreeSession.Cue.FAILED));
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void wordsTakenForAPhraseMidSentenceAreNotWrittenDownAgainAfterAFailure() throws Exception {
    Fake f = new Fake("and the train was late. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    live.finalText = "The game is over and then we left";
    live.say("The game is over");
    f.quiet(400);
    until(() -> String.join("\n", f.log).contains("doesn't end with the phrase"));
    f.quiet(1200); // That stretch ends: its words are in the turn already.
    live.fail("connection lost");
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals("The game is over and then we left and the train was late.", f.sent.get(0));
    assertEquals("only the new part written down", 1, f.transcriptions.get());
  }

  @Test
  public void aClickAfterASendPhraseDoesntCostTheNextStretch() throws Exception {
    Fake f = new Fake("Book the table.", "Second.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> overIsDone(said);
    f.quiet(1000);
    f.talk(); // No live words came: written down from its audio, not done yet.
    until(() -> f.session.pending().equals("Book the table."));
    // A click going on (too short to count) as "Over." comes and is acted on. (Live words of the
    // part written down still coming late are dropped: they'd be there twice.)
    for (int i = 0; i < 3; i++) f.session.frame(frame(7000));
    live.say("Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
    f.quiet(1200); // The click ends as noise: the next stretch is yours again.
    live.fail("connection lost");
    f.talk();
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    for (int i = 0; i < 100 && f.sent.size() < 2; i++) Thread.sleep(20);
    assertEquals(String.join("\n", f.log), 2, f.sent.size());
    assertEquals("Second.", f.sent.get(1));
  }

  @Test
  public void aPauseWithoutASendWordDoesntAskJevOrSendTheSendWordDoes() throws Exception {
    // Philipp, 10 December 2026: "make over or a likely mistranscription the only way"; 16 December
    // 2026: "A pause should never end."
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say("can you check when the next train leaves");
    f.quiet(1200);
    until(() -> String.join("\n", f.log).contains("pause without a send word: your turn goes on"));
    assertEquals(List.of(), asked);
    assertEquals(0, f.sent.size());
    f.speak();
    live.say("can you check when the next train leaves over");
    live.finalText = "Can you check when the next train leaves? Over.";
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("the model's final text goes", "Can you check when the next train leaves?", f.sent.get(0));
    assertEquals(0, f.transcriptions.get());
  }

  @Test
  public void whenLiveTranscriptionFailsItSaysSoAndYourWordsAreWrittenDownFromTheirAudio() throws Exception {
    Fake f = new Fake("Book the table. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    live.say("Book the");
    live.fail("connection lost");
    until(() -> reasons(f).contains("Live transcription failed (connection lost): your words are written down instead"));
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
    assertEquals(1, f.transcriptions.get());
  }

  @Test
  public void aTurnWhoseLiveTextLooksStuckIsWrittenDownFromItsAudio() throws Exception {
    // ElevenLabs once stayed on "Mm." for 30 s while Philipp talked.
    Fake f = new Fake("Book the table for four tonight at eight. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    for (int i = 0; i < 4; i++) f.speak(); // 4.8 s of speech.
    live.say("Mm.");
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for four tonight at eight.", f.sent.get(0));
    assertTrue(String.join("\n", f.log).contains("live text looks stuck (1 words for 5."));
    assertTrue(reasons(f), reasons(f).contains("Live transcription looks stuck"));
  }

  @Test
  public void aPauseTakenForStuckLiveTextGoesBackToItWhenTheAudioSaysNoMore() throws Exception {
    // Philipp's Mac call, 6 December 2026, 12:03: "No. Um." and a thinking pause made the live
    // text look stuck; "over", said again and again, then did nothing for 35 s.
    Fake f = new Fake("No. Um.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.endsWith("Over.") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.06, 0);
    f.quiet(1000);
    for (int i = 0; i < 8; i++) f.speak(); // 9.6 s, 2 words: looks stuck.
    live.say("No. Um.");
    f.quiet(1200);
    for (int i = 0; i < 40 && !reasons(f).contains("Not sent"); i++) Thread.sleep(50);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("live text looks stuck"));
    assertTrue(log, log.contains("the audio has 2 word(s), the live text 2: live transcription wasn't stuck, back to it"));
    Thread.sleep(100);
    f.speak(); // Still talking, no long pause.
    live.say("No. Um. Drop them. Over.");
    f.quiet(500); // The short quiet after "over".
    for (int i = 0; i < 40 && f.sent.isEmpty(); i++) Thread.sleep(50);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertEquals("No. Um. Drop them.", f.sent.get(0));
  }

  @Test
  public void aHesitantTurnIsntTakenForStuckAgainAtItsNextPause() throws Exception {
    Fake f = new Fake("No. Um.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("unfinished", 0.06, 0);
    f.quiet(1000);
    for (int i = 0; i < 8; i++) f.speak();
    live.say("No. Um.");
    f.quiet(1200);
    for (int i = 0; i < 40 && !reasons(f).contains("Not sent"); i++) Thread.sleep(50);
    for (int i = 0; i < 8; i++) f.speak(); // Another slow stretch: "So."
    live.say("No. Um. So.");
    f.quiet(1200);
    Thread.sleep(400);
    String log = String.join("\n", f.log);
    assertEquals(log, 1, log.split("live text looks stuck", -1).length - 1);
  }

  @Test
  public void liveTextThatReallyIsStuckStaysWrittenDownFromItsAudio() throws Exception {
    Fake f = new Fake("Book the table for four tonight at eight.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("unfinished", 0.06, 0);
    f.quiet(1000);
    for (int i = 0; i < 4; i++) f.speak();
    live.say("Mm.");
    f.quiet(1200);
    for (int i = 0; i < 40 && !reasons(f).contains("Not sent"); i++) Thread.sleep(50);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("live text looks stuck"));
    assertFalse(log, log.contains("wasn't stuck"));
  }

  @Test
  public void wordsLiveTranscriptionHearsWhileNobodyHasTheFloorAreDropped() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    live.say("and now the weather"); // A radio: nobody took the floor.
    assertEquals("", f.session.pending());
    f.quiet(3200);
    f.session.tick();
    assertEquals(1, live.discards.get());
    assertTrue(String.join("\n", f.log).contains("live text heard words while nobody had the floor: dropped (\"and now the weather\")"));
  }

  @Test
  public void aSendPhraseThatDoesntActAlwaysSaysWhyInTheLog() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    // Nobody took the floor: the phrase is only noise's words.
    live.say("game over");
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("live text ends with the send phrase, not acted on: nobody had the floor (no speech heard) (\"game over\")"));
    live.say("game over"); // Repeats aren't logged again.
    assertEquals(1, count(String.join("\n", f.log), "not acted on: nobody had the floor"));
    // A reply playing.
    f.session.reply("r0", "Here's what I found.");
    until(() -> f.spoken.size() == 1);
    live.say("thanks over");
    assertTrue(String.join("\n", f.log).contains("not acted on: a reply is playing (\"thanks over\")"));
    f.done.run();
    // Live transcription failed: written down from audio, and the log says so.
    live.fail("connection lost");
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.speak();
    live.say("book it over");
    assertTrue(String.join("\n", f.log).contains("not acted on: live transcription isn't working (\"book it over\")"));
  }

  @Test
  public void tenSecondsIntoACallTheLogSaysWhetherLiveTranscriptionWorks() throws Exception {
    Fake f = new Fake();
    new FakeLive(f);
    f.session.tick();
    f.now.addAndGet(HandsFreeSession.LIVE_CHECK_MS);
    f.session.tick();
    f.session.tick();
    assertEquals(1, count(String.join("\n", f.log), "live transcription 10 s into the call: working"));
    Fake off = new Fake();
    off.session.tick();
    off.now.addAndGet(HandsFreeSession.LIVE_CHECK_MS);
    off.session.tick();
    assertTrue(String.join("\n", off.log).contains("live transcription 10 s into the call: not used (off, or no key)"));
  }

  @Test
  public void wordsLiveTranscriptionHearsWhileNobodyHasTheFloorDontHoldAReply() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    live.say("and now the weather"); // A radio.
    f.session.reply("r1", "Your table is booked.");
    until(() -> f.spoken.size() == 1);
    assertEquals("", f.session.pending());
  }

  @Test
  public void withLiveTranscriptionYourTurnIsYourUnsentWordsNotLoudness() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    // Philipp, 6 December 2026: "If it's my turn, it should wait. If it's not my turn, you can play
    // and the turn detection should use 2 words for cutoff." A sound without words, or one word,
    // isn't your turn: a reply plays.
    f.speak();
    assertEquals("a sound just started: its words may not be in the live text yet", "speaking", f.session.yourTurn(f.now.get()));
    live.say("Hmm. Okay.");
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS);
    assertNull("one word of yours, and the live text had time: not your turn", f.session.yourTurn(f.now.get()));
    f.session.reply("r1", "Your table is booked.");
    until(() -> f.spoken.size() == 1);
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1200);
    Thread.sleep(150);
    // Words: your turn, however quiet you are.
    f.speak();
    live.say("Book the hotel"); // Your words: a new turn, a reply for before it won't play.
    f.quiet(1500);
    until(() -> "unsent words".equals(f.session.yourTurn(f.now.get()))); // Once its check is done.
    f.session.reply("r1", "Anything else?");
    f.quiet(5000);
    f.session.tick();
    Thread.sleep(100);
    assertEquals(1, f.spoken.size());
    assertEquals("dropped, not kept for after your words", 0, f.session.held());
    // Dropped on arrival, its voice never fetched (as on the Mac).
    assertTrue(reasons(f), reasons(f).contains("A reply wasn't played: you've said more since. Your next message tells the chief"));
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("dropped unplayed (14 characters): it came during your turn"));
    assertTrue(String.join("\n", f.log).contains("new turn (you went on talking)"));
  }

  @Test
  public void aReplyArrivingAsYouStartTalkingWaitsForYourLiveWordsAndYourMessageGoesOnceWhole() throws Exception {
    // Review of the 2-word rule: a reply that came just as you started talking played (live text
    // hadn't your words yet) and cut your speech into a part of its own: two messages, or half.
    Fake f = new Fake("Book the table for Friday over");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.toLowerCase().endsWith("over") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.2, 0);
    f.quiet(1000);
    f.speak();
    f.session.reply("r1", "Your reservation is confirmed, see you there.");
    f.session.tick();
    Thread.sleep(300);
    assertEquals("it waits while live text catches up with your voice", 0, f.spoken.size());
    live.say("Book the table");
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS + 1);
    f.session.tick();
    Thread.sleep(200);
    assertEquals("your words: your turn, it waits", 0, f.spoken.size());
    f.speak();
    live.say("Book the table for Friday over");
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1500);
    f.session.tick();
    Thread.sleep(500);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertTrue(f.sent.get(0), f.sent.get(0).contains("Book the table for Friday"));
    assertTrue("not played into your words", f.spoken.isEmpty());
  }

  @Test
  public void aSoundWithoutWordsHoldsAReplyOnlyWhileLiveTextMayLagAndIsntSent() throws Exception {
    Fake f = new Fake("");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak(); // A TV: loud, no words.
    f.session.reply("r1", "Your table is booked.");
    f.session.tick();
    Thread.sleep(200);
    assertEquals(0, f.spoken.size());
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS + 1);
    f.session.tick();
    until(() -> f.spoken.size() == 1);
    f.speak(); // The TV goes on over it: no words, it plays on.
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1500);
    Thread.sleep(300);
    assertTrue("the sound isn't sent as a message: " + f.sent, f.sent.isEmpty());
  }

  @Test
  public void liveTextSlowerThanTheGraceLetsAReplyStartButYourSpeechIsntCutIntoAMessage() throws Exception {
    // Failure review of 3.8.9: the reply started and its flush made his speech a message of its
    // own; his live words then went again (a double send, or half of it).
    Fake f = new Fake("Book the table for Friday over", "x", "y");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.toLowerCase().endsWith("over") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.2, 0);
    f.quiet(1000);
    f.speak();
    f.session.reply("r1", "Your reservation is confirmed, see you there.");
    f.session.tick();
    Thread.sleep(200);
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS + 200);
    f.session.tick();
    Thread.sleep(300);
    assertEquals("nothing of his written down to send", 0, f.transcriptions.get());
    f.speak();
    live.say("Book the table");
    Thread.sleep(200);
    f.speak();
    live.say("Book the table for Friday over");
    f.quiet(1200);
    Thread.sleep(1500);
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1500);
    f.session.tick();
    Thread.sleep(800);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertTrue(f.sent.get(0), f.sent.get(0).contains("Book the table for Friday"));
  }

  @Test
  public void oneWordInTheFirstSecondsHoldsAReplyAndNeverGoesAloneWhenItPlays() throws Exception {
    Fake f = new Fake("Book the table for Friday over", "the table for Friday over", "y");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.toLowerCase().endsWith("over") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.2, 0);
    f.quiet(1000);
    f.speak();
    live.say("Book");
    f.session.reply("r1", "Your reservation is confirmed, see you there.");
    f.session.tick();
    Thread.sleep(200);
    assertEquals("one word: held, not dropped", 1, f.session.held());
    assertTrue(f.spoken.isEmpty());
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS + 100);
    f.session.tick();
    until(() -> f.spoken.size() == 1); // One word isn't his turn: it plays.
    f.speak();
    live.say("Book the table for Friday over");
    f.quiet(1200);
    Thread.sleep(1500);
    f.now.addAndGet(HandsFreeSession.TAIL_MS + 1);
    f.quiet(1500);
    f.session.tick();
    Thread.sleep(800);
    assertTrue("his words stopped the reply", f.stopped);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertTrue(f.sent.get(0), f.sent.get(0).contains("the table for Friday"));
  }

  @Test
  public void aReplyPlayingOverASoundWithoutYourWordsOpensTheFloorSoTvWordsArentSent() throws Exception {
    // Re-review of 3.8.9: the sound kept the floor as yours after the reply started into it; a
    // TV's "… is over" was then sent as your message.
    Fake f = new Fake("x", "y");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.toLowerCase().endsWith("over") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.2, 0);
    f.quiet(1000);
    f.speak();
    f.session.reply("r1", "Your reservation is confirmed.");
    f.session.tick();
    Thread.sleep(100);
    f.now.addAndGet(HandsFreeSession.LIVE_LAG_MS + 100);
    f.speak();
    f.session.tick();
    until(() -> f.spoken.size() == 1);
    assertTrue(String.join("\n", f.log).contains("floor: open (that sound brought fewer than 2 words of yours)"));
    f.quiet(1500);
    f.done.run();
    Thread.sleep(200);
    f.now.addAndGet(3_000);
    f.quiet(3000);
    f.session.tick();
    Thread.sleep(200);
    live.say("and the game is over");
    f.quiet(1500);
    f.now.addAndGet(2000);
    f.session.tick();
    Thread.sleep(1000);
    f.session.tick();
    Thread.sleep(300);
    assertTrue("TV words sent: " + f.sent + "\n" + String.join("\n", f.log), f.sent.isEmpty());
  }

  @Test
  public void overAReplyLiveTranscriptionHearsOnlySoundsAndTwoWordsOfYoursStopIt() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.session.reply("r1", LONG_REPLY);
    until(() -> f.spoken.size() == 1);
    f.heardChars = LONG_REPLY.indexOf("Lisbon");
    int before = live.loud.get();
    for (int i = 0; i < 100; i++) f.session.frame(frame(i % 7 == 0 ? 700 : 300)); // Its leftover echo.
    assertEquals("its echo isn't sent", before, live.loud.get());
    // A sound over it: all of it goes to live transcription, from its start.
    int loud = 0;
    for (int i = 0; i < 80; i++) {
      boolean voiced = i % 4 < 2;
      if (voiced) loud++;
      f.session.frame(frame(voiced ? 8000 : 50));
    }
    assertTrue(loud + " loud frames, " + (live.loud.get() - before) + " sent", live.loud.get() - before >= loud);
    assertEquals("a sound alone doesn't stop it", HandsFreeSession.State.READING, f.session.state());
    live.say("Okay"); // One word.
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    live.say("Lisbon costs"); // Its own echo.
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    live.say("Okay, wait");
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertTrue(f.stopped);
    assertEquals("Okay, wait", f.session.pending());
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
  }

  @Test
  public void wordlessSoundsOverAReplyAreForgottenByLiveTranscriptionWhenItEnds() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.session.reply("r1", LONG_REPLY);
    until(() -> f.spoken.size() == 1);
    for (int i = 0; i < 60; i++) f.session.frame(frame(8000)); // A clatter.
    f.quiet(1200);
    live.say("uh");
    assertEquals(HandsFreeSession.State.READING, f.session.state());
    f.done.run();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(1, live.discards.get());
    assertEquals("", live.text());
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
    assertTrue(reasons(f), reasons(f).contains("A sound over the reply had no words of yours: it plays on"));
  }

  // ------------------------------------------------------------------ the send word, checked by Jev

  /** Jev as it should answer: done once "over" is a sentence of its own at the end, else more to come. */
  static HandsFreeSession.Verdict overIsDone(String said) {
    return said.matches("(?is)(.*[.!?,]\\s*)?over[.!?]?") ? verdict("over", 0.95, 0) : verdict("more", 0.1, 0);
  }

  @Test
  public void overThatsAWordOfTheSentenceIsHeldBackByJevAndTheTurnGoesOn() throws Exception {
    // The sentence from Philipp's call that "over" alone used to send in the middle of.
    String sentence = "Let someone live there for 3 months until the period is over.";
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return said.equals(sentence) ? verdict("unfinished", 0.2, 0) : overIsDone(said);
    };
    f.quiet(1000);
    f.speak();
    live.say(sentence);
    f.quiet(400);
    until(() -> reasons(f).contains("Not sent: you seem mid-sentence (20% done)"));
    Thread.sleep(100);
    assertEquals(0, f.sent.size());
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
    assertEquals("the live text wasn't taken: it goes on", sentence, live.text());
    assertTrue(String.join("\n", f.log).contains("send phrase: Jev says you're not done (done 0.20): not sent, the turn goes on"));
    // The live text repeats it (its final): not asked again.
    live.say(sentence);
    Thread.sleep(100);
    assertEquals(List.of(sentence), asked);
    // You go on, and end with "over" as the send word.
    f.speak();
    live.say(sentence + " Then we sell it. Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals(sentence + " Then we sell it.", f.sent.get(0));
    assertEquals(List.of(sentence, sentence + " Then we sell it. Over."), asked);
  }

  @Test
  public void jevIsAskedAtOnceOnTheSendWordWhileTheQuietAfterItIsWaitedFor() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
    f.session.judge = (said, ending) -> {
      asked.add(said);
      answer.await();
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say("Book the table for Friday. Over.");
    until(() -> asked.size() == 1); // Before you were quiet after it.
    f.quiet(400);
    Thread.sleep(100);
    assertEquals("it waits for Jev", 0, f.sent.size());
    answer.countDown();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for Friday.", f.sent.get(0));
    assertTrue(reasons(f), reasons(f).contains("Sent: you said \"over\""));
  }

  @Test
  public void overSaidAgainWhileJevIsAskedAboutTheFirstIsCheckedAfterIt() throws Exception {
    // Philipp's call, 2 November 2026, 22:36 (3.4.0): "…let's see what happens. Over. Over. Oh,
    // it's just stuck." The second "over" came while Jev was still asked about the first and was
    // never checked: only the next 5 s pause could send.
    String first = "So I will say something else and then let's see what happens. Over.";
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
    f.session.judge = (said, ending) -> {
      asked.add(said);
      if (said.equals(first)) {
        answer.await();
        return verdict("more", 0.1, 0);
      }
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say(first);
    until(() -> asked.size() == 1);
    f.speak();
    live.say(first + " Over.");
    f.quiet(400);
    // Said again: the first check stops (you went on), and the second goes without Jev's answer.
    until(() -> f.sent.size() == 1);
    answer.countDown();
    assertEquals(first, f.sent.get(0));
    assertEquals("said twice, Jev isn't asked again", List.of(first), asked);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("a phrase is being checked already; checked again after it"));
    assertTrue(log, log.contains("the send word said again and again: sent without asking Jev"));
  }

  @Test
  public void overSaidAgainWhileJevFailsIsAskedAgain() throws Exception {
    String first = "Book the table. Over.";
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
    f.session.judge = (said, ending) -> {
      asked.add(said);
      if (said.equals(first)) {
        answer.await();
        throw new java.io.IOException("HTTP 502");
      }
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say(first);
    until(() -> asked.size() == 1);
    f.speak();
    live.say(first + " Over.");
    f.quiet(400);
    answer.countDown();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table. Over.", f.sent.get(0));
  }

  // Philipp's call, 6 November 2026, 08:49 (3.6.0): Jev's answers on the send word, as logged.
  static final String OPTIONS =
      "Oh, because there's more options. And we should explore all the options. Like another good option would be to have a kind of mode."
          + " So maybe not buttons, but like one switch on the overlay between, or like even allowing hand assistants. Like end BBs."
          + " And just have a kind of a switch between them. End the robot. Overlay. Oh, we have the 2 apps, right, with 2 hotkeys."
          + " Oh, nice. Allowing you to have multiple times. With different hotkeys, such as having configurable hotkeys. And I don't"
          + " know, like, first of all, maybe there are even more options, and then you should weigh the disadvantages and the"
          + " advantages of those options.";

  /** Says text as the live text, ending a turn with Jev answering v; what was sent ("" none). */
  static String phraseSends(String text, HandsFreeSession.Verdict v, List<String> asked) throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return v;
    };
    f.quiet(1000);
    f.speak();
    live.say(text);
    f.quiet(400);
    until(() -> f.sent.size() == 1 || reasons(f).contains("Not sent"));
    Thread.sleep(100);
    return f.sent.isEmpty() ? "" : f.sent.get(0);
  }

  @Test
  public void overSendsWhenJevIsSureEnoughItWasMeantToSend() throws Exception {
    List<String> asked = new CopyOnWriteArrayList<>();
    // 08:52:31: "over (done 0.68)": sent (PHRASE_SEND_AT 0.6).
    assertEquals(OPTIONS, phraseSends(OPTIONS + " Over.", verdict("over", 0.68, 0), asked));
    // Under 0.6 it waits: Jev, told about the word and its pauses, decides (3 December 2026).
    assertEquals("", phraseSends("From, uh, since yesterday over.", verdict("unfinished", 0.48, 0), asked));
    assertEquals("", phraseSends("From, uh, since yesterday over. Well, over.", verdict("unfinished", 0.37, 0), asked));
    assertEquals(3, asked.size());
    // 08:51:59: "…switch between them. End the over." was mid-sentence (he went on "End the robot.
    // Overlay."), Jev "unfinished (done 0.26)": held back, as it was.
    assertEquals("", phraseSends("And just have a kind of a switch between them. End the over.", verdict("unfinished", 0.26, 0), asked));
  }

  @Test
  public void overSaidTwiceOrMoreSendsWithoutAskingJev() throws Exception {
    // 08:52:35 and 08:52:38: "Over. Over." got done 0.66, "Over. Over. Over." 0.50; he pressed Send.
    for (String repeats : List.of(" Over. Over.", " Over. Over. Over.")) {
      List<String> asked = new CopyOnWriteArrayList<>();
      String sent = phraseSends(OPTIONS + repeats, verdict("over", 0.1, 0), asked);
      assertEquals(repeats, (OPTIONS + repeats).substring(0, (OPTIONS + repeats).length() - " Over.".length()), sent);
      assertEquals(repeats, List.of(), asked);
    }
  }

  @Test
  public void overSaidAgainAfterJevHeldItBackSendsWithoutAskingAgain() throws Exception {
    // "End the over." held back (08:51:59); you say "over" once more: it goes.
    String first = "And just have a kind of a switch between them. End the over.";
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("unfinished", 0.26, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say(first);
    f.quiet(400);
    until(() -> reasons(f).contains("Not sent: you seem mid-sentence (26% done)"));
    f.speak();
    live.say(first + " Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals(first, f.sent.get(0));
    assertEquals(List.of(first), asked);
    assertTrue(reasons(f), reasons(f).contains("Sent: you said \"over\""));
  }

  @Test
  public void atAPauseOnlyATurnEndingWithOverIsJudgedOneWithoutItNeverSends() throws Exception {
    // 08:52:43, the pause after "Over. Over. Over.": Jev "over (done 0.59)", not sent. Now it goes
    // without asking.
    Fake f = new Fake(OPTIONS + " Over. Over. Over.");
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("over", 0.59, 0);
    };
    f.talk();
    until(() -> f.sent.size() == 1);
    assertEquals(OPTIONS + " Over. Over.", f.sent.get(0));
    assertEquals(List.of(), asked);
    // Once: Jev's 0.65 is enough (PHRASE_SEND_AT 0.6).
    Fake g = new Fake(OPTIONS + " Over.");
    g.session.judge = (said, ending) -> verdict("over", 0.65, 0);
    g.talk();
    until(() -> g.sent.size() == 1);
    assertEquals(OPTIONS, g.sent.get(0));
    // Jev sure you're mid-sentence: not sent.
    Fake m = new Fake("And just have a kind of a switch between them. End the over.");
    m.session.judge = (said, ending) -> verdict("unfinished", 0.26, 0);
    m.talk();
    until(() -> reasons(m).contains("Not sent: you seem mid-sentence (26% done)"));
    assertEquals(0, m.sent.size());
    // Without the send word a pause never sends, however done it sounds.
    Fake p = new Fake("It's like a 3-room apartment, I think.");
    p.session.judge = (said, ending) -> verdict("request", 0.99, 0);
    p.talk();
    until(() -> reasons(p).contains("Not sent: no \"over\" yet"));
    assertEquals(0, p.sent.size());
  }

  @Test
  public void aSendWordYouTalkOnAfterWithinTheQuietIsntSentHoweverSureJevIs() throws Exception {
    // Philipp's calls, 10 December 2026: "…give an instruction to hand over" got "over (done 0.65)"
    // and went, cut off; "once a certain step is reached or something like that. Over." came as the
    // next message. Jev was as sure as 0.96 on send words he went on after.
    String first = "Or like to just give part of it and give an instruction to hand over";
    long sendWas = HandsFreeSession.sendQuietMs, endWas = HandsFreeSession.endQuietMs;
    HandsFreeSession.sendQuietMs = APP_SEND_QUIET_MS;
    HandsFreeSession.endQuietMs = APP_END_QUIET_MS;
    try {
      for (double sure : new double[] {0.65, 0.96}) {
        Fake f = new Fake();
        FakeLive live = new FakeLive(f);
        List<String> asked = new CopyOnWriteArrayList<>();
        f.session.judge = (said, ending) -> {
          asked.add(said);
          return said.equals(first) ? verdict("over", sure, 0) : verdict("over", 0.95, 0);
        };
        f.quiet(1000);
        f.speak();
        live.say(first);
        f.quiet(800); // Under a second, as mid-sentence.
        until(() -> asked.size() == 1);
        Thread.sleep(100);
        assertEquals("not sent before the quiet after it", 0, f.sent.size());
        f.speak();
        live.say(first + " once a certain step is reached or something like that. Over.");
        f.quiet(1200);
        until(() -> f.sent.size() == 1);
        assertEquals(String.valueOf(sure), first + " once a certain step is reached or something like that.", f.sent.get(0));
        assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("you went on after the phrase: not an ending, the turn goes on"));
      }
    } finally {
      HandsFreeSession.sendQuietMs = sendWas;
      HandsFreeSession.endQuietMs = endWas;
    }
  }

  @Test
  public void overHeardAsOrAtTheEndAsksJevWithWhatsKnownAboutItAndGoesWhenItSaysSo() throws Exception {
    // 27 November 2026: "…the PR is ready, I would say, or." was "over" (Jev then got no hint).
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    live.gap = 640.0; // From AssemblyAI's word times: a pause before the last word.
    List<HandsFreeSession.Ending> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(ending);
      return verdict("over", 0.8, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say("Then the PR is ready, I would say, or.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Then the PR is ready, I would say", f.sent.get(0));
    assertEquals("or", asked.get(0).candidate());
    assertEquals(640.0, asked.get(0).pauseBeforeMs(), 0.01);
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("asking Jev about \"or\" at the end (640 ms silence before it)"));
    // An "or" Jev doesn't take for the send word: not sent.
    assertEquals("", phraseSends("We could do it today or", verdict("unfinished", 0.1, 0), new CopyOnWriteArrayList<>()));
  }

  @Test
  public void nothingButSendWordsIsNeverAMessage() throws Exception {
    // 3 December 2026, 19:22:41: "Over, over, over, over." went to the chief on its own.
    Fake e = new Fake();
    FakeLive live = new FakeLive(e);
    e.session.judge = (said, ending) -> verdict("over", 1, 0);
    e.quiet(1000);
    e.speak();
    live.say("Over, over, over.");
    e.quiet(400);
    until(() -> reasons(e).contains("Only the send word was heard: nothing to send"));
    assertEquals(0, e.sent.size());
    Fake f = new Fake("Over, or, over.");
    f.session.judge = (said, ending) -> verdict("over", 1, 0);
    f.talk();
    until(() -> reasons(f).contains("Only the send word was heard: nothing to send"));
    assertEquals(0, f.sent.size());
  }

  @Test
  public void withoutInternetItSaysSoKeepsWhatYouSayAndSendsItOnceItsBack() throws Exception {
    // Philipp's call, 1 December 2026: offline, all he got was "No live text".
    Fake f = new Fake("Book the table for four tonight. Over.");
    new FakeLive(f);
    List<String> said = new CopyOnWriteArrayList<>();
    f.session.say = said::add;
    f.quiet(1000);
    f.session.connection(false);
    assertEquals(List.of("No internet connection."), said);
    assertEquals("No internet connection", f.session.troubleShort());
    assertTrue(reasons(f), reasons(f).contains("No internet connection"));
    f.now.addAndGet(HandsFreeSession.NOTICE_MS);
    for (int i = 0; i < 4; i++) f.speak(); // 4.8 s without live words: there's no connection.
    f.quiet(1200);
    until(() -> String.join("\n", f.log).contains("kept, not written down: no internet connection"));
    assertEquals("not tried offline", 0, f.transcriptions.get());
    f.session.connection(true);
    // Words of yours wait to be sent: not said aloud, it mustn't talk into your turn (P1); on screen.
    assertEquals(List.of("No internet connection."), said);
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("not said aloud, you're talking: Connection is back."));
    assertTrue(reasons(f), reasons(f).contains("Internet connection back"));
    // Written down once live transcription is connected again (a clean connection).
    Thread.sleep(100);
    assertEquals(0, f.sent.size());
    ((FakeLive) f.session.live).opened();
    f.quiet(100);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for four tonight.", f.sent.get(0));
    assertEquals("", f.session.troubleShort());
    f.quiet(1000);
    f.session.connection(false); // Nothing of yours waits now: said aloud.
    f.now.addAndGet(HandsFreeSession.NOTICE_MS);
    f.session.connection(true);
    assertEquals(List.of("No internet connection.", "No internet connection.", "Connection is back."), said);
  }

  @Test
  public void aLostConnectionKeepsTheTurnDecidesNothingAndWritesItDownOnceLiveTranscriptionIsBack() throws Exception {
    // Philipp, 18 December 2026: "when the connection is gone, then just reassemble like the
    // missing part with a non-streaming model and start streaming and add both together. And
    // still never cancel on a pause." and "only decide once the connection is back".
    Fake f = new Fake("Book the table for four tonight. Over.");
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("over", 0.95, 0);
    };
    f.quiet(1000);
    f.speak();
    live.say("Book the table");
    f.session.liveDropped("connection lost");
    until(() -> live.cleans.equals(List.of(true)));
    f.speak(); // Said while it's away: live transcription hears nothing of it.
    f.quiet(1200);
    Thread.sleep(150);
    until(() -> String.join("\n", f.log).contains("kept, not written down yet: live transcription is connecting again"));
    assertEquals("a pause decides nothing", 0, f.sent.size());
    assertEquals("nothing written down before it's back", 0, f.transcriptions.get());
    assertEquals("Live text away · words kept", f.session.troubleShort());
    // No end by silence while the turn is kept for it ("Either I hang up by hand or I reconnect").
    f.now.addAndGet(60_000);
    f.session.tick();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    live.opened();
    f.quiet(100); // The next frame cuts the turn; what came before is written down.
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for four tonight.", f.sent.get(0));
    assertEquals("written down once, from its audio", 1, f.transcriptions.get());
    assertEquals("the send word said while it was away is judged once it's written down", 1, asked.size());
    assertEquals(List.of(true, false), live.cleans);
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("catch-up: "));
    assertTrue(reasons(f), reasons(f).contains("Live transcription is back: "));
    assertEquals("", f.session.troubleShort());
  }

  @Test
  public void afterTheCatchUpLiveTextGoesOnAndItsSendWordSendsBoth() throws Exception {
    Fake f = new Fake("Book the table for four");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.quiet(1000);
    f.speak();
    live.say("Book the");
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true))); // A clean connection was asked for first.
    f.speak();
    live.opened(); // Open while you're talking: the stretch is cut at the next gap between words.
    f.speak();
    assertEquals("no cut inside a word", 0, f.transcriptions.get());
    f.session.frame(new byte[640]);
    f.session.frame(new byte[640]); // 40 ms: a dip inside a word, no cut yet.
    f.speak();
    assertEquals("no cut at a dip inside a word", 0, f.transcriptions.get());
    f.quiet(80); // A gap between two words.
    f.speak();
    until(f, () -> f.session.pending().equals("Book the table for four"));
    assertEquals(0, f.sent.size());
    live.finalText = "and a window seat. Over.";
    live.say("and a window seat over");
    f.quiet(400);
    until(f, () -> f.sent.size() == 1);
    assertEquals("Book the table for four and a window seat.", f.sent.get(0));
    assertEquals(1, f.transcriptions.get());
  }

  @Test
  public void withoutAGapBetweenYourWordsTheCutComesAfterTwoSecondsAllTheSame() throws Exception {
    Fake f = new Fake("Book the table for four");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true)));
    f.speak();
    live.opened();
    f.speak();
    Thread.sleep(100);
    assertEquals(0, f.transcriptions.get());
    f.now.addAndGet(HandsFreeSession.CUT_WAIT_MS);
    f.speak();
    until(f, () -> f.session.pending().equals("Book the table for four"));
    assertTrue(String.join("\n", f.log).contains("cut in mid-word"));
  }

  @Test
  public void aSendWordInTheLiveTextWhileItsCatchingUpWaitsForIt() throws Exception {
    // Its live text lacks what was said while it was away: acting on it would lose that part.
    Fake f = new Fake("Book the table for four");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    f.speak();
    live.say("tonight over"); // A connection that isn't the clean one yet.
    f.quiet(400);
    Thread.sleep(100);
    assertEquals(0, f.sent.size());
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("live transcription missed part of this turn"));
  }

  @Test
  public void lostAgainWhileTheCatchUpIsWrittenDownKeepsCatchingUp() throws Exception {
    // Found porting it to the Mac: the catch-up ended while live transcription was away again.
    Fake f = new Fake("Book the table", "for four. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    f.slow = new java.util.concurrent.CountDownLatch(1);
    live.opened();
    f.quiet(100);
    until(f, () -> String.join("\n", f.log).contains("your turn is cut here"));
    Thread.sleep(200); // The cut's part is being written down (held by the slow model).
    f.session.liveDropped("connection lost"); // Again, while the first part is written down.
    f.slow.countDown();
    f.slow = null;
    // However it lands (during the write-down or queued after it), the turn is kept for the next
    // connection.
    until(f, () -> f.session.catchingUp() && String.join("\n", f.log).contains("again during the catch-up"));
    Thread.sleep(100);
    assertFalse("never said it's back while it isn't", String.join("\n", f.log).contains("→ Live transcription is back"));
    assertEquals(0, f.sent.size());
    f.speak(); // Said while it's away again.
    f.quiet(1200);
    Thread.sleep(150);
    live.opened();
    f.quiet(100);
    for (int i = 0; i < 100 && f.sent.size() != 1; i++) Thread.sleep(20);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
    assertEquals("Book the table for four.", f.sent.get(0));
  }

  @Test
  public void aCheckStuckBeyondItsLimitsIsSaidWithWhereItWaits() throws Exception {
    // Philipp's call, 18 December 2026: Send sat in "writing down" for 3 minutes, nothing logged.
    Fake f = new Fake("Book the hotel for Friday. Over.");
    java.util.concurrent.CountDownLatch stuck = new java.util.concurrent.CountDownLatch(1);
    f.session.judge = (said, ending) -> {
      stuck.await();
      return verdict("over", 0.95, 0);
    };
    f.talk();
    until(f, () -> String.join("\n", f.log).contains("check (pause)"));
    Thread.sleep(100);
    f.session.tick();
    assertFalse(String.join("\n", f.log).contains("is stuck"));
    f.now.addAndGet(10 * 60_000);
    f.session.tick();
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("the check (pause) is stuck") && log.contains("HandsFreeSession.decide"));
    assertTrue(log, log.contains("Writing down is stuck"));
    f.session.tick();
    assertEquals("said once", log.split("is stuck:").length, String.join("\n", f.log).split("is stuck:").length);
    stuck.countDown();
    until(f, () -> String.join("\n", f.log).contains("that was stuck went on"));
  }

  @Test
  public void aLongOutageDoesntLetTheCallsSilenceEndDropWhatWasJustWrittenDown() throws Exception {
    // Review finding: the silence counted while the turn was kept, so the call ended right after.
    Fake f = new Fake("Book the table for four");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(() -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    f.now.addAndGet(5 * 60_000); // Five minutes in a tunnel.
    f.session.tick();
    live.opened();
    f.quiet(100);
    until(() -> f.session.pending().equals("Book the table for four"));
    f.session.tick();
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    assertEquals(0, f.sent.size());
  }

  @Test
  public void refusedForGoodWhileKeptItsWrittenDownAndJudgedAtOnce() throws Exception {
    // Review finding: after the refusal nothing looked at the kept turn again, and the silence end
    // let it go.
    Fake f = new Fake("Book the table. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(() -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    until(() -> String.join("\n", f.log).contains("kept, not written down yet"));
    live.fail("HTTP 401: invalid key");
    until(() -> f.sent.size() == 1); // Without any further sound of yours.
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void aCatchUpThatCouldntBeWrittenDownKeepsItAndTriesAgainWhileYoureQuiet() throws Exception {
    Fake f = new Fake(); // The speech model fails at first (nothing to give).
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(() -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    live.opened();
    f.quiet(100);
    until(() -> String.join("\n", f.log).contains("couldn't be written down"));
    assertTrue(reasons(f), reasons(f).contains("Couldn't write down what you said while live transcription was away"));
    assertEquals(0, f.sent.size());
    f.transcripts.add("Book the table. Over.");
    f.now.addAndGet(HandsFreeSession.CATCH_UP_RETRY_MS);
    f.session.tick();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void sendWhileItsCatchingUpSendsAllOfItFromItsAudio() throws Exception {
    Fake f = new Fake("Book the table for four.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    f.quiet(1200);
    Thread.sleep(150);
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table for four.", f.sent.get(0));
    assertEquals(String.join("\n", f.log), List.of(true, false), live.cleans);
  }

  @Test
  public void talkingOnWhileSendWritesItDownWhileItsAwayKeepsThoseWordsToo() throws Exception {
    // Review finding: the next stretch, begun while Send was written down, lost its first words.
    Fake f = new Fake("Book the table for four.", "And a window seat. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.session.sendNow();
    Thread.sleep(100);
    f.speak(); // On you go while it's written down.
    f.slow.countDown();
    f.slow = null;
    until(f, () -> f.sent.size() == 1);
    assertEquals("Book the table for four.", f.sent.get(0));
    until(f, () -> f.session.catchingUp());
    live.opened();
    f.quiet(1200);
    until(f, () -> f.sent.size() == 2);
    assertEquals("And a window seat.", f.sent.get(1));
  }

  @Test
  public void connectedAgainWhileSendIsWrittenDownWritesDownWhatYouSaidAfterIt() throws Exception {
    // Re-review finding A: the cut came during the Send; the words before it were in no live text.
    Fake f = new Fake("Book the table for four.", "And a");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.session.sendNow();
    Thread.sleep(100);
    f.speak(); // On you go while it's written down...
    live.opened(); // ...and live transcription is back meanwhile.
    f.quiet(80);
    f.speak();
    live.say("window seat"); // Live text after the cut, before the Send's write-down is done.
    int discards = live.discards.get();
    f.slow.countDown();
    f.slow = null;
    until(f, () -> f.sent.size() == 1);
    assertEquals("Book the table for four.", f.sent.get(0));
    assertEquals("the live text after the cut is kept", discards, live.discards.get());
    until(f, () -> f.session.pending().startsWith("And a"));
    f.speak();
    live.finalText = "window seat for two. Over.";
    live.say("window seat for two over");
    f.quiet(400);
    until(f, () -> f.sent.size() == 2);
    assertEquals("And a window seat for two.", f.sent.get(1));
  }

  @Test
  public void anOverFromTheOutageIsJudgedWhenTheStretchAtTheCatchUpsEndWasNoise() throws Exception {
    // Re-review finding D: the judgement put off for a stretch that turned out noise never came.
    Fake f = new Fake("Book the table. Over.");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    until(f, () -> live.cleans.equals(List.of(true)));
    f.quiet(1200);
    Thread.sleep(150);
    f.slow = new java.util.concurrent.CountDownLatch(1);
    live.opened();
    f.quiet(80); // Cut; written down (held).
    byte[] loud = new byte[640];
    for (int i = 0; i < loud.length; i += 2) loud[i + 1] = (byte) (i % 4 == 0 ? 0x30 : 0xD0);
    for (int i = 0; i < 4; i++) f.session.frame(loud); // A click as it ends.
    f.slow.countDown();
    f.slow = null;
    until(f, () -> String.join("\n", f.log).contains("judged at your next pause"));
    f.quiet(1200);
    until(f, () -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void liveTranscriptionRefusedForGoodWritesTheKeptTurnDownFromItsAudio() throws Exception {
    Fake f = new Fake("Book the table. Over.");
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    f.session.liveDropped("connection lost");
    live.fail("HTTP 401: invalid key");
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void sendPressedWithoutInternetGoesOnceItsBack() throws Exception {
    Fake f = new Fake("Book the table.");
    new FakeLive(f);
    f.quiet(1000);
    f.session.connection(false);
    f.now.addAndGet(HandsFreeSession.NOTICE_MS);
    f.speak();
    f.session.sendNow();
    until(() -> String.join("\n", f.log).contains("check (button)") && String.join("\n", f.log).contains("kept, not written down"));
    assertEquals(0, f.sent.size());
    f.session.connection(true);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table.", f.sent.get(0));
  }

  @Test
  public void whenJevCantTellOnASendWordNothingIsSent() throws Exception {
    // Only a clear "done" from Jev ends your turn: the send word only asks.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> {
      throw new java.io.IOException("HTTP 502");
    };
    f.quiet(1000);
    f.speak();
    live.say("Book the table. Over.");
    f.quiet(400);
    until(() -> String.join("\n", f.log).contains("Jev couldn't tell whether you're done (HTTP 502): not sent, your pause asks again"));
    assertTrue(reasons(f), reasons(f).contains("Couldn't ask whether you're done (HTTP 502): not sent; say \"over\" again or press Send"));
    Thread.sleep(200);
    assertEquals(0, f.sent.size());
    // Too slow: given up after phraseJudgeMs, and not sent either.
    long was = HandsFreeSession.phraseJudgeMs;
    HandsFreeSession.phraseJudgeMs = 200;
    try {
      Fake g = new Fake();
      FakeLive l = new FakeLive(g);
      g.session.judge = (said, ending) -> {
        Thread.sleep(5000);
        return verdict("over", 0.99, 0);
      };
      g.quiet(1000);
      g.speak();
      l.say("Book the train. Over.");
      g.quiet(400);
      until(() -> String.join("\n", g.log).contains("Jev couldn't tell whether you're done (no answer in 200 ms)"));
      assertEquals(0, g.sent.size());
    } finally {
      HandsFreeSession.phraseJudgeMs = was;
    }
  }

  @Test
  public void aSendWordAfterAPauseSendsTheWordsBeforeItWhenLiveTranscriptionReconnected() throws Exception {
    // Philipp's call, 27 October 2026, 09:17:53–09:18:03, with AssemblyAI as it answered: the
    // connection had closed after a minute without speech and opened again. "Okay.", a pause
    // (Jev: more), then "Over." alone, and "Build it." in the same breath. It sent nothing: "Only
    // the send word was heard", and "Build it." was dropped as heard "while nobody had the floor".
    String was = StreamingSpeech.assemblyAiUrl;
    try (StreamingSpeechTest.Provider p = new StreamingSpeechTest.Provider()) {
      StreamingSpeech.assemblyAiUrl = p.url();
      Fake f = new Fake();
      StreamingSpeech s = StreamingSpeech.create(StreamingSpeech.AAI_PRO, "k", List.of("over"));
      long t0 = System.currentTimeMillis();
      s.clock = () -> f.now.get() + System.currentTimeMillis() - t0; // The session's time, running (take waits by it).
      s.events = f.log::add;
      List<String> asked = new CopyOnWriteArrayList<>();
      f.session.judge = (said, ending) -> {
        asked.add(said);
        return said.equals("Okay. Over.") ? verdict("over", 0.9, 0) : verdict("more", 0.1, 0);
      };
      // The call so far: a first connection with turns 0 to 3, then it closes and opens again.
      s.speech();
      StreamingSpeechTest.until(() -> p.connections.get() == 1);
      for (int i = 0; i <= 3; i++) {
        p.send(StreamingSpeechTest.turn(i, true, "Earlier " + i + "."));
        int n = i;
        StreamingSpeechTest.until(() -> s.text().equals("Earlier " + n + "."));
        s.take(100);
      }
      StreamingSpeechTest.reconnect(s, f.now, p);
      s.changed = f.session::liveText;
      f.session.live = s;
      f.quiet(1000);
      f.speak();
      p.send(StreamingSpeechTest.turn(0, false, "Okay"));
      p.send(StreamingSpeechTest.turn(0, true, "Okay."));
      until(() -> f.session.pending().equals("Okay."));
      f.quiet(1200); // The pause: no send word, nothing sent.
      until(() -> reasons(f).contains("Not sent: no \"over\" yet"));
      f.speak();
      p.send(StreamingSpeechTest.turn(1, false, "Over."));
      until(() -> f.session.pending().equals("Okay. Over."));
      f.quiet(400);
      // Its final doesn't come (as in the log): after 1.5 s its live text is taken.
      for (int i = 0; i < 200 && f.sent.isEmpty(); i++) Thread.sleep(20);
      assertEquals(String.join("\n", f.log), List.of("Okay."), f.sent);
      // "Build it.", in the same stretch: the next turn's, not dropped.
      f.speak();
      p.send(StreamingSpeechTest.turn(2, false, "Build it."));
      until(() -> f.session.pending().equals("Build it."));
      f.quiet(3200);
      f.session.tick();
      until(() -> String.join("\n", f.log).contains("words after the phrase, in the same stretch"));
      Thread.sleep(200);
      String log = String.join("\n", f.log);
      assertEquals(log, List.of("Okay."), f.sent);
      assertEquals("kept as your turn, waiting for its send word", "Build it.", f.session.pending());
      assertFalse(log, log.contains("Only the send word"));
      assertFalse(log, log.contains("nobody had the floor"));
      assertTrue(log, log.contains("words after the phrase, in the same stretch: they're your turn's (\"Build it.\")"));
      assertEquals(List.of("Okay. Over."), asked);
      s.close();
    } finally {
      StreamingSpeech.assemblyAiUrl = was;
    }
  }

  @Test
  public void aSendWordAfterAPauseSendsWordsWrittenDownFromAudioThatLiveTranscriptionMissed() throws Exception {
    // Philipp's call, 27 October 2026, 09:19:24–09:19:33: live transcription took 2.7 s to open,
    // so it missed the turn's first words; they were written down from their audio (Jev:
    // unfinished), then "Over." alone came as the live text and sent nothing.
    Fake f = new Fake("So it seems to be stuck right over");
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return said.equals("So it seems to be stuck right over") ? verdict("unfinished", 0.07, 0) : verdict("over", 0.9, 0);
    };
    f.quiet(1000);
    f.talk(); // No live text for it.
    until(() -> reasons(f).contains("Not sent: you seem mid-sentence (7% done)"));
    String log = String.join("\n", f.log);
    assertTrue(log, log.contains("no live text for 1."));
    assertTrue(log, log.contains("these words start your turn: live transcription didn't hear them"));
    assertEquals("nothing came of it late: nothing dropped (a drop would guess at your next words)", 0, live.discards.get());
    f.speak();
    live.say("Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("So it seems to be stuck right over", f.sent.get(0));
    assertEquals("\"…right over Over.\" is the send word twice: Jev isn't asked", List.of("So it seems to be stuck right over"), asked);
    assertEquals("written down once", 1, f.transcriptions.get());
    assertFalse(reasons(f), reasons(f).contains("Only the send word"));
  }

  @Test
  public void liveWordsOfAPartWrittenDownFromAudioThatComeLateAreDroppedNotSentTwice() throws Exception {
    Fake f = new Fake("So it seems to be stuck right over");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.equals("So it seems to be stuck right over") ? verdict("unfinished", 0.07, 0) : verdict("over", 0.9, 0);
    java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
    f.slow = slow;
    f.quiet(1000);
    f.talk(); // No live text yet: written down from its audio (slowly).
    until(() -> String.join("\n", f.log).contains("no live text for 1."));
    live.say("to be stuck right over"); // Its words, late, while it's written down.
    slow.countDown();
    until(() -> reasons(f).contains("Not sent: you seem mid-sentence (7% done)"));
    assertEquals(1, live.discards.get());
    f.speak();
    live.say("Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("So it seems to be stuck right over", f.sent.get(0));
  }

  @Test
  public void wordsSaidWhileAPartIsWrittenDownFromAudioAreJudgedWithItAndSentOnce() throws Exception {
    // You went on while live transcription's missing part was written down: the next check, with
    // your new words, decides, not the one about the part alone.
    Fake f = new Fake("So it seems to be stuck");
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("request", 0.9, 0);
    };
    java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
    f.slow = slow;
    f.quiet(1000);
    f.talk();
    until(() -> String.join("\n", f.log).contains("no live text for 1."));
    f.speak();
    live.say("Okay.");
    f.quiet(1200); // That stretch ends too: its check waits behind the first.
    Thread.sleep(100);
    slow.countDown();
    until(() -> String.join("\n", f.log).contains("\"So it seems to be stuck Okay.\""));
    assertEquals("no send word: nothing to judge", List.of(), asked);
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("So it seems to be stuck Okay.", f.sent.get(0));
    f.quiet(1200);
    f.now.addAndGet(9000);
    f.session.tick();
    Thread.sleep(200);
    assertEquals(String.join("\n", f.log), 1, f.sent.size());
  }

  @Test
  public void aSendWordJevHeldBackDoesntSendWhenJevFailsAtThePause() throws Exception {
    String sentence = "Let someone live there for 3 months until the period is over.";
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    f.session.judge = (said, ending) -> {
      if (calls.incrementAndGet() == 1) return verdict("unfinished", 0.2, 0);
      throw new java.io.IOException("HTTP 502");
    };
    f.quiet(1000);
    f.speak();
    live.say(sentence);
    f.quiet(400);
    until(() -> reasons(f).contains("Not sent: you seem mid-sentence (20% done)"));
    f.quiet(1200); // The pause: Jev fails.
    until(() -> calls.get() == 2);
    Thread.sleep(200);
    assertEquals(String.join("\n", f.log), 0, f.sent.size());
  }

  @Test
  public void sendPressedRightAfterASendWordWhileYouGoOnSendsWhatYouSaidSince() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.endsWith("Over.") ? verdict("over", 0.95, 0) : verdict("more", 0.1, 0);
    f.quiet(1000);
    f.speak();
    live.say("Book the table. Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    f.speak(); // The same stretch goes on.
    live.say("And the car");
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow(); // Send goes, without asking Jev.
    until(() -> f.sent.size() == 2);
    assertEquals("And the car", f.sent.get(1));
    until(() -> f.session.live() != HandsFreeSession.Live.SENDING);
  }

  @Test
  public void wordsWrittenDownFromAudioComeBeforeTheLiveTextAfterThem() throws Exception {
    Fake f = new Fake("So it seems to be stuck");
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.endsWith("Over.") ? verdict("over", 0.95, 0) : verdict("unfinished", 0.1, 0);
    f.quiet(1000);
    f.talk();
    until(() -> reasons(f).contains("Not sent: no \"over\" yet"));
    f.speak();
    live.say("right after the reply.");
    f.quiet(1200); // A pause: all of it is your turn.
    until(() -> String.join("\n", f.log).contains("\"So it seems to be stuck right after the reply.\""));
    f.speak();
    live.say("right after the reply. Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("So it seems to be stuck right after the reply.", f.sent.get(0));
  }

  @Test
  public void onlyTheSendWordThenMoreWordsInTheSameBreathAreTheTurn() throws Exception {
    // "Over." on its own gives the turn up; what you say right after it isn't lost.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> said.equals("Build it.") ? verdict("request", 0.9, 0) : overIsDone(said);
    f.quiet(1000);
    f.speak();
    live.say("Over.");
    f.quiet(400);
    until(() -> reasons(f).contains("Only the send word was heard: nothing to send"));
    assertEquals("the live text was taken: nothing of it is dropped (what comes next would be)", 0, live.discards.get());
    f.speak();
    live.say("Build it.");
    f.quiet(1200);
    until(() -> f.session.pending().equals("Build it.") && String.join("\n", f.log).contains("pause without a send word"));
    f.speak();
    live.say("Over."); // Its words were taken into your turn: the live text has only what's new.
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Build it.", f.sent.get(0));
  }

  @Test
  public void aSendWordThatWasntTheEndThenMoreInTheSameStretchIsCheckedAtItsPause() throws Exception {
    // 09:15:56: "Mac, over." came out as "Mac, oh, this shit." and the stretch went on for 30 s;
    // its pause asked nothing, so only a later pause or the long silence could send it.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return said.endsWith("?") ? verdict("question", 0.95, 0) : overIsDone(said);
    };
    f.quiet(1000);
    f.speak();
    live.finalText = "Mac, oh, this shit.";
    live.say("Mac, over.");
    f.quiet(400);
    until(() -> String.join("\n", f.log).contains("doesn't end with the phrase"));
    f.speak();
    live.say("So is it still not fully ported or what? Over.");
    f.quiet(400);
    until(() -> f.sent.size() == 1);
    assertEquals("Mac, oh, this shit. So is it still not fully ported or what?", f.sent.get(0));
    assertEquals(List.of("Mac, over.", "Mac, oh, this shit. So is it still not fully ported or what? Over."), asked);
  }

  // ------------------------------------------------------------------ Jev: is the turn done?

  static HandsFreeSession.Verdict verdict(String choice, double send, double end) {
    return new HandsFreeSession.Verdict(choice, send, end, new java.math.BigDecimal("0.00002"));
  }

  @Test
  public void atAPauseJevIsAskedOnlyAboutASendWordAndDecides() throws Exception {
    Fake f = new Fake("Can you check", "when the next train to Lisbon leaves? Over.");
    List<String> asked = new CopyOnWriteArrayList<>();
    f.session.judge = (said, ending) -> {
      asked.add(said);
      return verdict("over", 0.98, 0.0);
    };
    f.talk();
    until(() -> reasons(f).contains("Not sent: no \"over\" yet"));
    assertEquals(0, f.sent.size());
    assertEquals(HandsFreeSession.Live.WAITING_SEND, f.session.live());
    f.talk(); // On: the next pause has the send word, about the whole turn.
    until(() -> f.sent.size() == 1);
    assertEquals("Can you check when the next train to Lisbon leaves?", f.sent.get(0));
    assertEquals(List.of("Can you check when the next train to Lisbon leaves? Over."), asked);
    assertTrue(reasons(f), reasons(f).contains("Sent: you said \"over\""));
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("Jev in "));
  }


  @Test
  public void jevHearingYouWantToEndTheCallSendsWhatCameBeforeAndEnds() throws Exception {
    Fake f = new Fake("Thanks, that's all. End the call.");
    f.session.judge = (said, ending) -> verdict("end", 0.5, 0.99);
    f.talk();
    until(() -> f.session.state() == HandsFreeSession.State.ENDED);
    assertEquals(List.of("Thanks, that's all."), f.sent);
    assertTrue(reasons(f), reasons(f).contains("Ending the call: you said goodbye"));
  }

  @Test
  public void sendAlwaysSendsAtOnceWithoutAskingJev() throws Exception {
    Fake f = new Fake("I was thinking about the trip and");
    java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
    f.session.judge = (said, ending) -> {
      asked.incrementAndGet();
      return verdict("unfinished", 0.01, 0);
    };
    f.speak(); // Still talking: Send ends the part and sends it.
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("I was thinking about the trip and", f.sent.get(0));
    assertEquals(0, asked.get());
  }

  @Test
  public void talkingOnWhileJevIsAskedMeansNoDecision() throws Exception {
    Fake f = new Fake("Book the hotel. Over.", "and the car. Over.");
    java.util.concurrent.CountDownLatch asking = new java.util.concurrent.CountDownLatch(1), answer = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
    f.session.judge = (said, ending) -> {
      if (asked.incrementAndGet() == 1) {
        asking.countDown();
        answer.await();
      }
      return verdict("over", 0.95, 0);
    };
    f.talk();
    asking.await();
    f.speak(); // You go on while Jev thinks.
    answer.countDown();
    Thread.sleep(150);
    assertEquals(0, f.sent.size());
    f.quiet(1200);
    until(() -> f.sent.size() == 1);
    assertEquals("Book the hotel. Over. and the car.", f.sent.get(0));
  }


  @Test
  public void whenJevCantBeAskedAtThePauseNothingIsSentButSendStillWorks() throws Exception {
    Fake f = new Fake("Book the table.", "Over.");
    f.session.judge = (said, ending) -> {
      throw new java.io.IOException("timeout");
    };
    f.talk();
    until(() -> reasons(f).contains("Not sent: no \"over\" yet"));
    assertEquals(0, f.sent.size());
    f.talk();
    until(() -> reasons(f).contains("Couldn't ask whether you're done (timeout): not sent; say \"over\" or press Send"));
    assertEquals(1, count(String.join("\n", f.log), "Jev failed after"));
    Thread.sleep(100);
    assertEquals("the send word only asks Jev", 0, f.sent.size());
    f.session.sendNow();
    until(() -> f.sent.size() == 1);
    assertEquals("Book the table. Over.", f.sent.get(0));
  }


  @Test
  public void jevsAnswerIsReadAsDoneAndEnd() throws Exception {
    JSONObject r =
        new JSONObject(
            "{\"answers\":{\"turn\":{\"type\":\"choice\",\"choice\":\"question\",\"probabilities\":{\"over\":0.02,\"question\":0.9,\"request\":0.05,\"end\":0.01,\"unfinished\":0.01,\"more\":0.01}}},\"usage\":{\"cost\":0.00002}}");
    HandsFreeSession.Verdict v = Jev.turnVerdict(r);
    assertEquals("question", v.choice());
    assertEquals(0.97, v.send(), 1e-9);
    assertEquals(0.01, v.end(), 1e-9);
    JSONObject body = Jev.turnBody("Hi", List.of("over"), List.of("end the call"));
    JSONObject criteria = body.getJSONObject("questions").getJSONObject("turn").getJSONObject("criteria");
    assertEquals("over", criteria.keys().next()); // First: a fake without a script says done.
    assertTrue(criteria.getString("over").contains("\"over\""));
    assertTrue(criteria.getString("end").contains("\"end the call\""));
    // A final "over" is a wish to send, also after a loose sentence; said again it's emphasis.
    assertTrue(criteria.getString("over").contains("on purpose to send"));
    assertTrue(criteria.getString("over").contains("Said twice or more (\"Over. Over.\") it's emphasis"));
  }

  @Test
  public void aSendWordAtTheEndComesWithWhatsKnownAboutItAndOnlyThen() throws Exception {
    // Without a candidate Jev gets what it always got: given empty, the fields made it say "over".
    JSONObject plain = Jev.turnBody("That is an easy problem.", List.of("over"), List.of("end the call"));
    assertEquals("{\"said\":\"That is an easy problem.\"}", plain.getJSONObject("state").toString());
    assertEquals(Jev.TURN, plain.getJSONObject("questions").getJSONObject("turn").getString("instructions"));
    JSONObject b = Jev.turnBody("Then it is ready, I would say, or.", List.of("over"), List.of("end the call"), new HandsFreeSession.Ending("or", 640.4, null));
    JSONObject st = b.getJSONObject("state");
    assertEquals("Then it is ready, I would say, or.", st.getString("said"));
    assertEquals("[\"over\"]", st.getJSONArray("send_words").toString());
    assertEquals("or", st.getString("send_word_at_end"));
    assertEquals(640, st.getLong("pause_before_ms"));
    assertTrue(st.isNull("quiet_after_ms"));
    assertEquals(Jev.TURN_WITH_WORD, b.getJSONObject("questions").getJSONObject("turn").getString("instructions"));
    // A long turn: its end is enough.
    JSONObject longer = Jev.turnBody("x".repeat(3000) + " over", List.of("over"), List.of(), new HandsFreeSession.Ending("over", null, null));
    assertEquals(1501, longer.getJSONObject("state").getString("said").length());
    assertTrue(longer.getJSONObject("state").getString("said").endsWith(" over"));
  }

  @Test
  public void twoMishearingsOfOverArentARepeatedSendWordJevJudgesThem() throws Exception {
    // Review, 16 December 2026: "…accept the offer or" counted as "over" twice went without Jev.
    List<String> asked = new java.util.ArrayList<>();
    assertEquals("", phraseSends("Then we accept the offer or", verdict("unfinished", 0.2, 0), asked));
    assertEquals(1, asked.size());
  }

  @Test
  public void overMisheardIsACandidateAndOnlySendWordsAreNoMessage() {
    assertEquals(List.of("Over", "or", "ova", "ober", "offer"), HandsFree.sendCandidates(List.of("Over")));
    assertEquals(List.of("send it"), HandsFree.sendCandidates(List.of("send it")));
    assertTrue(HandsFree.onlySendWords("Over, or, over.", List.of("over")));
    assertTrue(HandsFree.onlySendWords("", List.of("over")));
    assertFalse(HandsFree.onlySendWords("Book it. Over.", List.of("over")));
    // Mishearings alone are words of his ("offer or"), not send words.
    assertFalse(HandsFree.onlySendWords("Offer or.", List.of("over")));
    // Without a talker the call start names the skill (a compacted chief may have lost it).
    assertEquals(HandsFree.CALL_STARTED + " " + HandsFree.SPEAK_YOURSELF, HandsFree.callStarted(""));
    assertEquals(HandsFree.CALL_STARTED + " [talker: thr_t]", HandsFree.callStarted("thr_t"));
  }

  @Test
  public void theBackgroundComesDownOnceTheStartsNoiseHasPassed() {
    HandsFree.Segmenter s = new HandsFree.Segmenter(800, pcm -> {});
    feed(s, 900, 2000); // Handling noise at the start: about 640.
    feed(s, 50, 1000); // Then the quiet car.
    assertTrue("background " + s.background(), s.background() < 100); // Was about 600 a second later.
  }

  // ------------------------------------------------------------------ every decision has a visible reason

  @Test
  public void everyEarlyReturnOfSendShowsItsReason() throws Exception {
    Fake f = new Fake("Book the table", "Next words");
    f.session.sendNow();
    assertEquals("Send ignored: nothing heard yet", f.session.reasons().get(0).text());
    // Already sending: the first press waits for the speech model.
    f.slow = new java.util.concurrent.CountDownLatch(1);
    f.talk();
    f.session.sendNow();
    f.session.sendNow();
    assertEquals("Send ignored: already sending", f.session.reasons().get(0).text());
    f.slow.countDown();
    until(() -> f.sent.size() == 1);
    // Right after the message went: the same press.
    f.slow = null;
    f.talk();
    until(() -> f.session.pending().equals("Next words"));
    f.session.sendNow();
    assertTrue(f.session.reasons().get(0).text(), f.session.reasons().get(0).text().startsWith("Send ignored: just sent ("));
    assertEquals("Next words", f.session.pending());
    // A reply playing and nothing of yours to send.
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    until(() -> f.sent.size() == 2);
    f.session.reply("r2", "An answer.");
    until(() -> f.spoken.size() == 1);
    f.now.addAndGet(HandsFreeSession.REPRESS_MS + 1);
    f.session.sendNow();
    assertEquals("Send ignored: a reply is playing and you have nothing unsent", f.session.reasons().get(0).text());
    // The same reason again counts up instead of filling the list.
    f.session.sendNow();
    assertEquals(2, f.session.reasons().get(0).times());
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("→ Send ignored: nothing heard yet"));
  }

  @Test
  public void soundsMarkTheMomentsAndNeverStartYourSpeech() throws Exception {
    Fake f = new Fake("Book the table. Over.");
    List<HandsFreeSession.Cue> cues = new CopyOnWriteArrayList<>();
    f.session.cues = cues::add; // Each plays.
    f.quiet(1000);
    f.talk();
    until(() -> f.sent.size() == 1);
    until(() -> cues.size() == 2);
    assertEquals(List.of(HandsFreeSession.Cue.HEARD, HandsFreeSession.Cue.SENT), cues);
    // The sent sound coming back through the microphone: no speech.
    for (int i = 0; i < 15; i++) f.session.frame(frame(8000));
    assertFalse(f.session.speaking());
    assertEquals(HandsFreeSession.Live.SENT, f.session.live());
    f.audioStarts = false; // Its voice fails before any audio.
    f.session.reply("r1", "Done.");
    until(() -> cues.size() == 3);
    assertEquals(HandsFreeSession.Cue.REPLY, cues.get(2));
    for (int i = 1; i <= 1 + HandsFreeSession.RETRIES; i++) { // Tried again, then given up.
      int tries = i;
      until(() -> f.spoken.size() == tries);
      f.fail.run();
    }
    assertTrue(cues.toString(), cues.contains(HandsFreeSession.Cue.FAILED));
  }

  @Test
  public void soundTooQuietToCountIsShownWithItsLevels() throws Exception {
    Fake f = new Fake();
    for (int i = 0; i < 400; i++) f.session.frame(frame(560)); // A loud room: background about 400.
    for (int i = 0; i < 50; i++) f.session.frame(frame(1270)); // A voice not 3× louder.
    for (int i = 0; i < 40; i++) f.session.frame(frame(560));
    String r = reasons(f);
    assertTrue(r, r.contains("Didn't count as speech: too quiet (level 9"));
    assertTrue(r, r.contains(" < 3.0× background 4"));
    assertEquals(HandsFreeSession.Floor.OPEN, f.session.floor());
  }

  @Test
  public void aTranscriptionThatFailsShowsWhy() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    f.talk();
    until(() -> !f.session.error().isEmpty());
    assertTrue(reasons(f), reasons(f).startsWith("Couldn't write down 1."));
  }

  // ------------------------------------------------------------------ 3.2.9: replies reach you

  /** A household sound: n frames at the given amplitude. */
  static void clatter(HandsFreeSession session, int amplitude, int frames) {
    for (int i = 0; i < frames; i++) session.frame(frame(amplitude));
  }

  @Test
  public void householdBurstsInAQuietRoomNeverOpenATurnButYourVoiceDoes() {
    List<String> started = new ArrayList<>();
    List<byte[]> out = new ArrayList<>();
    HandsFree.Segmenter s =
        new HandsFree.Segmenter(
            HandsFree.DEFAULT_PAUSE_MS,
            () -> HandsFree.DEFAULT_TAKE_MS,
            HandsFree.DEFAULT_GATE,
            HandsFree.LEVEL,
            new HandsFree.Segmenter.Listener() {
              public void segment(byte[] pcm) {
                out.add(pcm);
              }

              public void started(double level, double background) {
                started.add(String.format(java.util.Locale.ROOT, "level %.0f, background %.0f", level, background));
              }
            });
    java.util.Random random = new java.util.Random(7);
    feed(s, 140, 3000); // A quiet room: background about 100.
    for (int i = 0; i < 40; i++) { // A minute and a half: a cup, a door, a drawer every few seconds.
      int amplitude = 1400 + random.nextInt(2000); // Levels 1000 to 2400: ten to twenty-four times the room.
      feed(s, amplitude, 60 + random.nextInt(5) * 20); // 60 to 140 ms.
      feed(s, 140, 1800 + random.nextInt(1500));
    }
    assertEquals("noise took the turn", List.of(), started);
    assertTrue(out.isEmpty());
    assertTrue("background " + s.background(), s.background() < 150);
    feed(s, 6000, 600); // You, close to the phone.
    assertEquals(1, started.size());
    feed(s, 6000, 120);
    feed(s, 140, HandsFree.DEFAULT_PAUSE_MS + 200);
    assertEquals(1, out.size());
  }

  @Test
  public void aSoundThatNeverCountsAsSpeechDoesntHoldAReply() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    clatter(f.session, 2100, 3); // A sound that never counts as speech.
    f.session.reply("r1", "Your table is booked.");
    for (int i = 0; i < 5 && f.spoken.isEmpty(); i++) {
      clatter(f.session, 50, 22);
      clatter(f.session, 2100, 3);
      f.session.tick();
      Thread.sleep(50);
    }
    assertEquals(List.of("Your table is booked."), f.spoken);
    assertFalse(reasons(f), reasons(f).contains("Reply waits"));
    assertEquals("the noise never took the turn", "", f.session.pending());
    assertEquals(0, f.transcriptions.get());
  }

  @Test
  public void waitingForTheVoiceIsShownAndCountsUp() throws Exception {
    Fake f = new Fake();
    java.util.concurrent.CountDownLatch fetched = new java.util.concurrent.CountDownLatch(1);
    f.prepare =
        text -> {
          try {
            fetched.await();
          } catch (InterruptedException ignored) {
            /* Go on. */
          }
          return text;
        };
    f.quiet(1000);
    f.session.reply("r1", "Your table is booked.");
    f.session.tick();
    assertFalse("not in the first second", reasons(f).contains("its voice"));
    f.now.addAndGet(1000);
    f.session.tick();
    assertTrue(reasons(f), reasons(f).startsWith("Reply waits: its voice is being fetched (1 s)"));
    f.now.addAndGet(2000);
    f.session.tick();
    String r = reasons(f);
    assertTrue(r, r.startsWith("Reply waits: its voice is being fetched (3 s)"));
    assertFalse("counted up in place", r.contains("(1 s)"));
    assertEquals(1, f.log.stream().filter(l -> l.contains("its voice is being fetched")).count());
    fetched.countDown();
    until(() -> f.spoken.size() == 1);
  }

  @Test
  public void wordsYouStartAsAReplyEndsAreKept() throws Exception {
    Fake f = playingReply("Wait, one more thing");
    for (int i = 0; i < 8; i++) f.session.frame(frame(8000)); // You, over its last words.
    f.done.run(); // It ends before that's enough to stop it.
    assertEquals(HandsFreeSession.State.LISTENING, f.session.state());
    for (int i = 0; i < 30; i++) f.session.frame(frame(8000)); // The microphone stayed on.
    f.quiet(1200);
    until(() -> f.session.pending().equals("Wait, one more thing"));
    assertEquals(HandsFreeSession.Floor.YOU, f.session.floor());
  }

  // ------------------------------------------------------------------ 3.2.10: voices

  @Test
  public void rawSamplesBecomeAWavWithTheirRate() throws Exception {
    assertArrayEquals(new int[] {44100, 1}, Voice.pcmFormat("audio/pcm;rate=44100;channels=1"));
    assertArrayEquals(new int[] {24000, 1}, Voice.pcmFormat("audio/pcm; rate=24000"));
    assertNull(Voice.pcmFormat("audio/mpeg"));
    assertNull(Voice.pcmFormat("audio/pcm"));
    assertNull(Voice.pcmFormat(null));
    byte[] h = Voice.wavHeader(24000, 1, 48000);
    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    assertEquals(44, h.length);
    assertEquals("RIFF", new String(h, 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(36 + 48000, b.getInt(4));
    assertEquals("WAVEfmt ", new String(h, 8, 8, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(1, b.getShort(20)); // PCM
    assertEquals(1, b.getShort(22)); // mono
    assertEquals(24000, b.getInt(24));
    assertEquals(48000, b.getInt(28)); // bytes a second
    assertEquals(2, b.getShort(32));
    assertEquals(16, b.getShort(34));
    assertEquals("data", new String(h, 36, 4, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals(48000, b.getInt(40));
    // The same header as the app's own WAV files for 16 kHz mono.
    byte[] own = AudioFiles.wav(new byte[320]);
    assertArrayEquals(java.util.Arrays.copyOf(own, 44), Voice.wavHeader(AudioFiles.RATE, 1, 320));
  }

  @Test
  public void theNewVoicesAskForWhatTheySend() throws Exception {
    Voice.Choice gemini = Voice.choice("gemini-kore"), fish = Voice.choice("fish-drama"), mai = Voice.choice("mai-harper");
    JSONObject g = Voice.body(gemini, "Hi");
    assertEquals("google/gemini-3.8-flash-lite-tts", g.getString("model"));
    assertEquals("Kore", g.getString("voice"));
    assertEquals("pcm", g.getString("response_format"));
    assertEquals("pcm", Voice.body(Voice.choice("heygen-bram"), "Hi").getString("response_format"));
    JSONObject d = Voice.body(fish, "Hi");
    // Without a voice Fish picked another speaker for each reply: always one of its voice IDs.
    assertEquals("933563129e564b19a115bedd57b7406a", d.getString("voice"));
    assertEquals("mp3", d.getString("response_format"));
    for (Voice.Choice c : Voice.CHOICES) assertTrue("a fixed voice: " + c.id(), c.model().isEmpty() || !c.voice().isEmpty());
    assertEquals("fish-audio/drama-3 (933563129e564b19a115bedd57b7406a)", fish.tag());
    assertEquals("Android's voice", Voice.ANDROID.tag());
    assertEquals("en-US-Harper:MAI-Voice-2.1-Flash", Voice.body(mai, "Hi").getString("voice"));
    java.util.Set<String> ids = new java.util.HashSet<>();
    for (Voice.Choice c : Voice.CHOICES) assertTrue("twice: " + c.id(), ids.add(c.id()));
    assertTrue(ids.containsAll(List.of("kokoro", "eleven", "android"))); // Chosen before: still there.
  }

  @Test
  public void aVoiceThatFailsSaysWhy() throws Exception {
    assertEquals("HTTP 503: No provider available", Voice.httpError(503, "{\"error\":{\"message\":\"No provider available\",\"code\":503}}"));
    assertEquals("HTTP 502: Bad gateway", Voice.httpError(502, "Bad\n  gateway"));
    assertEquals("HTTP 500", Voice.httpError(500, ""));
    assertTrue(Voice.httpError(400, "x".repeat(500)).endsWith("…"));
    Fake f = new Fake();
    f.session.voiceFailed("Kokoro: no answer in 30.0 s", false);
    assertTrue(reasons(f), reasons(f).startsWith("Voice failed (Kokoro: no answer in 30.0 s): this phone has no other voice"));
    assertEquals("Kokoro: no answer in 30.0 s", f.session.voiceError());
    assertTrue(String.join("\n", f.log).contains("Voice failed (Kokoro: no answer in 30.0 s)"));
    f.now.addAndGet(HandsFreeSession.VOICE_ERROR_MS);
    assertEquals("shown a while, then gone", "", f.session.voiceError());
    f.session.voiceFailed("Kokoro: HTTP 503: No provider available", true);
    assertTrue(reasons(f), reasons(f).startsWith("Voice failed (Kokoro: HTTP 503: No provider available): Android's voice reads the reply"));
  }

  @Test
  public void liveTranscriptionWithoutItsKeySaysSoAllCallOnTheCallBarWithASound() throws Exception {
    Fake f = new Fake();
    List<HandsFreeSession.Cue> cues = new CopyOnWriteArrayList<>();
    f.session.cues = cues::add;
    assertEquals("", f.session.liveKeyMissing());
    assertFalse(HandsFreeService.liveOffShown(f.session));
    f.session.liveKeyMissing("AssemblyAI");
    assertEquals("heard, not only shown", List.of(HandsFreeSession.Cue.FAILED), cues);
    String off = "Live transcription is off: no AssemblyAI key (Settings → Hands-free)";
    assertTrue(reasons(f), reasons(f).startsWith(off));
    assertTrue(String.join("\n", f.log), String.join("\n", f.log).contains("→ " + off));
    assertEquals(off, HandsFreeService.liveOffText(f.session));
    assertEquals("Live off · no AssemblyAI key", HandsFreeService.shortLabel(f.session));
    // A voice failure goes first.
    f.session.voiceFailed("Kokoro: HTTP 503: No provider available", true);
    assertEquals("Voice failed · Kokoro: HTTP 503", HandsFreeService.shortLabel(f.session));
    f.now.addAndGet(HandsFreeSession.VOICE_ERROR_MS);
    assertEquals("Live off · no AssemblyAI key", HandsFreeService.shortLabel(f.session));
    // On the call bar the whole call (not only its first minute), and on the screen.
    f.now.addAndGet(HandsFreeSession.LIVE_OFF_MS - HandsFreeSession.VOICE_ERROR_MS);
    assertEquals("Live off · no AssemblyAI key", HandsFreeService.shortLabel(f.session));
    assertEquals("AssemblyAI", f.session.liveKeyMissing());
  }

  @Test
  public void aMessageToTheTalkerAndTheChiefNamesTheTalkerFirst() {
    assertEquals(
        List.of("thr_talker", "thr_chief"),
        List.copyOf(HandsFreeService.bothTo("thr_chief", "thr_talker", "to the chief", "to the talker").keySet()));
    assertEquals("to the talker", HandsFreeService.bothTo("thr_chief", "thr_talker", "to the chief", "to the talker").get("thr_talker"));
    assertEquals(java.util.Map.of("thr_chief", "to the chief"), HandsFreeService.bothTo("thr_chief", "", "to the chief", "to the talker"));
  }

  @Test
  public void aHangingVoiceNeverHoldsUpTheNextReply() throws Exception {
    Fake f = new Fake();
    java.util.concurrent.CountDownLatch hang = new java.util.concurrent.CountDownLatch(1);
    f.prepare =
        text -> {
          if (text.startsWith("First")) {
            try {
              hang.await();
            } catch (InterruptedException ignored) {
              /* Go on. */
            }
          }
          return text;
        };
    f.quiet(1000);
    f.session.reply("r1", "First reply.");
    f.session.reply("r2", "Second reply.");
    until(() -> f.log.stream().anyMatch(l -> l.startsWith("voice ready for r2")));
    hang.countDown();
    until(() -> f.spoken.size() == 1);
    assertEquals("First reply.", f.spoken.get(0));
    f.done.run();
    f.now.addAndGet(HandsFreeSession.TAIL_MS);
    f.session.tick();
    until(() -> f.spoken.size() == 2);
  }

  @Test
  public void callAudioUsesAHeadsetElseTheSpeakerNeverTheEarpiece() {
    int earpiece = android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, speaker = android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        sco = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, wired = android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET;
    assertEquals(speaker, CallAudio.pick(List.of(earpiece, speaker)));
    assertEquals(sco, CallAudio.pick(List.of(earpiece, speaker, wired, sco)));
    assertEquals(wired, CallAudio.pick(List.of(speaker, wired)));
    assertEquals(-1, CallAudio.pick(List.of(earpiece)));
  }

  // ------------------------------------------------------------------ the log

  @Test
  public void theLogLosesNoLineFromManyThreadsAndKeepsTheLastThousand() throws Exception {
    java.io.File file = java.io.File.createTempFile("handsfree", ".log");
    try {
      StringBuilder old = new StringBuilder();
      for (int i = 0; i < 1000; i++) old.append("old ").append(i).append('\n');
      java.nio.file.Files.write(file.toPath(), old.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      HandsFreeLog.append(file, HandsFreeLog.callStarted("14:05"));
      List<Thread> threads = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        int n = t;
        threads.add(new Thread(() -> {
          for (int i = 0; i < 100; i++) HandsFreeLog.append(file, "thread " + n + " event " + i);
        }));
      }
      for (Thread t : threads) t.start();
      HandsFreeLog.append(file, "call ended"); // While the others write.
      for (Thread t : threads) t.join();
      HandsFreeLog.append(file, "told the chief: [hands-free call ended]");
      List<String> lines = java.nio.file.Files.readAllLines(file.toPath());
      for (int t = 0; t < 8; t++) for (int i = 0; i < 100; i++) assertTrue("lost: thread " + t + " event " + i, lines.contains("thread " + t + " event " + i));
      assertTrue(lines.contains("call ended"));
      assertTrue(lines.contains("── call started 14:05 ──"));
      assertEquals("told the chief: [hands-free call ended]", lines.get(lines.size() - 1));
      assertTrue("old lines dropped: " + lines.size(), lines.size() <= HandsFreeLog.KEEP + 100);
      assertFalse("the oldest go first", lines.contains("old 0"));
      assertEquals(lines.size(), new java.util.HashSet<>(lines).size());
    } finally {
      file.delete();
    }
  }

  @Test
  public void copyingTakesWholeCallsNewestIncluded() {
    String log =
        "old line\n"
            + HandsFreeLog.callStarted("22:10") + "\nfirst a\n"
            + HandsFreeLog.callStarted("23:29") + "\nsecond a\nsecond b\n"
            + HandsFreeLog.callStarted("23:41") + "\nthird a\nthird b\n";
    assertEquals("── call started 23:41 ──\nthird a\nthird b\n", HandsFreeLog.lastCalls(log, 1));
    assertEquals(
        "── call started 23:29 ──\nsecond a\nsecond b\n── call started 23:41 ──\nthird a\nthird b\n",
        HandsFreeLog.lastCalls(log, 2));
    assertEquals(log.substring(log.indexOf("── call started 22:10")), HandsFreeLog.lastCalls(log, 3));
    assertEquals("fewer calls than asked: all of it", log, HandsFreeLog.lastCalls(log, 4));
    assertEquals("no call yet: all of it", "a\nb\n", HandsFreeLog.lastCalls("a\nb\n", 1));
    assertEquals("", HandsFreeLog.lastCalls("", 1));
  }

  @Test
  public void aMessageOnlyTheTalkerOrOnlyTheChiefGotCountsAsSentAndSaysWhoMissedIt() throws Exception {
    Fake f = new Fake("Book the hotel. Over.", "And the train. Over.");
    f.missedBy = "talker";
    f.talk();
    until(() -> f.session.sent() == 1);
    assertTrue(f.session.ours("r1"));
    assertEquals("", f.session.pending()); // Not kept: the chief has it.
    until(() -> reasons(f).contains("Sent ✓ to the chief. The talker didn't get it: thread not found"));
    f.missedBy = "chief";
    f.now.addAndGet(5000);
    f.talk();
    until(() -> f.session.sent() == 2);
    assertEquals("", f.session.pending()); // Not sent again: the talker would hear it twice.
    until(() -> reasons(f).contains("Sent to the talker only. The chief didn't get it: thread not found"));
    assertEquals(2, f.sent.size());
  }

  // ------------------------------------------------------------------ the live state on screen

  @Test
  public void theMeterSaysQuietASoundOrYourVoice() throws Exception {
    Fake f = new Fake();
    f.quiet(1000);
    assertEquals(HandsFreeSession.Hearing.QUIET, f.session.hearing());
    assertEquals(0, f.session.meter(), 0.01);
    // Clearly there, but not loud enough against the background to count as speech.
    for (int i = 0; i < 10; i++) f.session.frame(frame(900));
    assertEquals(HandsFreeSession.Hearing.SOUND, f.session.hearing());
    f.quiet(1000);
    f.speak();
    assertEquals(HandsFreeSession.Hearing.VOICE, f.session.hearing());
    assertTrue(f.session.meter() > 0.5);
  }

  @Test
  public void theLastWordsHeardShowAndWordsThatDontCountAreMarked() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    // Live text while nobody has the floor (the radio): shown, as not counted.
    live.say("traffic news for the A3");
    HandsFreeSession.Heard h = f.session.heard();
    assertNotNull(h);
    assertFalse(h.counted());
    assertEquals("traffic news for the A3", h.words());
    live.discard();
    f.speak();
    live.say("one two three four five six seven eight nine ten");
    h = f.session.heard();
    assertTrue(h.counted());
    assertEquals("…three four five six seven eight nine ten", h.words());
    assertEquals(HandsFreeSession.Live.HEARING, f.session.live());
  }

  @Test
  public void speechWithoutLiveWordsSaysSoUntilWordsCome() throws Exception {
    Fake f = new Fake("");
    FakeLive live = new FakeLive(f);
    List<HandsFreeSession.Cue> cues = new CopyOnWriteArrayList<>();
    f.session.cues = cues::add;
    f.quiet(1000);
    // Speech counts from when it took the turn (0.4 s in): 0.8 s, then 1.2 s each.
    for (int i = 0; i < 4; i++) f.speak();
    assertEquals("", f.session.trouble());
    assertFalse(cues.contains(HandsFreeSession.Cue.FAILED));
    f.speak();
    assertEquals("heard once, not only shown", 1, java.util.Collections.frequency(cues, HandsFreeSession.Cue.FAILED));
    assertTrue(f.session.trouble(), f.session.trouble().startsWith("No words for 5 s of sound"));
    assertEquals("No words for 5 s", f.session.troubleShort());
    assertTrue(reasons(f), reasons(f).contains("No words came for 5 s of sound"));
    live.say("Can you hear me");
    assertEquals("", f.session.trouble());
    assertTrue(String.join("\n", f.log).contains("live transcription: words again, after 5 s of speech without"));
  }

  @Test
  public void failedLiveTranscriptionIsShownForTheWholeCall() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    live.fail("connection lost");
    assertEquals("Live transcription failed: connection lost", f.session.trouble());
    assertEquals("No live text · words at pauses", f.session.troubleShort());
    assertFalse(f.session.liveWords());
  }

  @Test
  public void aSendWordWithoutAPauseAfterItSaysWhyNothingWent() throws Exception {
    // In the car: "over", but sound goes on (noise counted as speech) and the live text stays.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.session.judge = (said, ending) -> verdict("over", 0.95, 0);
    f.quiet(1000);
    f.speak();
    live.say("Read me the message, over");
    until(() -> "pause".equals(f.session.checkStep()));
    assertEquals(HandsFreeSession.Live.WRITING, f.session.live());
    assertEquals("over", f.session.phraseWaiting());
    long until = System.currentTimeMillis() + HandsFreeSession.PHRASE_WAIT_MS + 1000;
    while (System.currentTimeMillis() < until && !reasons(f).contains("sound went on after it")) {
      f.speak();
      Thread.sleep(50);
    }
    assertTrue(reasons(f), reasons(f).contains("Heard \"over\", but sound went on after it (noise?): not sent"));
    assertTrue(String.join("\n", f.log).contains("no pause after the phrase in 3000 ms (sound went on: level"));
    assertEquals(0, f.sent.size());
  }

  @Test
  public void aSendWordWhileYourVoiceDoesntCountIsOnScreen() throws Exception {
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    live.say("Read me the message. Over.");
    assertTrue(reasons(f), reasons(f).contains("Heard \"over\", but your voice didn't count as speech"));
    assertEquals(0, f.sent.size());
  }

  @Test
  public void thePauseThatEndsAStretchIsntYourVoiceNorSoundWithoutWords() throws Exception {
    // A stretch goes on through the pause that ends it (here 1 s; 5 s by default): that silence
    // mustn't show as your voice or count as sound without words.
    Fake f = new Fake();
    FakeLive live = new FakeLive(f);
    f.quiet(1000);
    f.speak();
    live.say("Hello there");
    f.quiet(900); // Still the same stretch.
    assertTrue(f.session.speaking());
    assertNotEquals(HandsFreeSession.Hearing.VOICE, f.session.hearing());
    assertNotEquals(HandsFreeSession.Live.HEARING, f.session.live());
    // More stretches, each with a pause just short of ending it, and the same words: only the
    // voice counts, 1.2 s each.
    for (int i = 0; i < 4; i++) {
      f.speak();
      live.say("Hello there"); // A repeat isn't new words.
      f.quiet(900);
    }
    assertEquals("", f.session.trouble());
    f.speak();
    assertTrue(f.session.trouble(), f.session.trouble().startsWith("No words for 6 s of sound"));
  }
}
