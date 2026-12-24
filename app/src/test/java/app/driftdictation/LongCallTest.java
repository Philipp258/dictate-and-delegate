package app.driftdictation;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A call that hears a TV for half an hour: what it keeps in memory (measured), and that no word is
 * lost, doubled or out of order, also after a kill. Each second of the sound has its number in it,
 * and the fake speech model reads those numbers back ("w0 w1 w2").
 */
public final class LongCallTest {
  static final int LOUD = 3000, MINUTES = Integer.getInteger("longCallMinutes", 30);

  final AtomicLong now = new AtomicLong(1_000_000);
  final List<String> sent = new CopyOnWriteArrayList<>(), log = new CopyOnWriteArrayList<>();
  volatile boolean modelDown, linkDown, diskFull;
  final java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
  /** Writing a file hangs until then, once set. */
  volatile java.util.concurrent.CountDownLatch diskHangs;
  /** The model fails on sound with this word in it. */
  volatile String downFor;
  /** With a full disk: what is no longer than this still fits. */
  volatile int room;
  /** Writing down waits for this, once set. */
  volatile java.util.concurrent.CountDownLatch writing;
  /** It arrives only then, once set. */
  volatile java.util.concurrent.CountDownLatch onItsWay;
  volatile long biggest;
  /** The app's own; a test may set it, for all sessions. */
  final long sendQuietMs = HandsFreeSession.sendQuietMs, endQuietMs = HandsFreeSession.endQuietMs;
  long second;
  long frames;
  File dir;
  CallSounds sounds;
  HandsFreeSession s;

  @Before
  public void start() throws Exception {
    dir = Files.createTempDirectory("call").toFile();
    s =
        new HandsFreeSession(
            1000, 400, 3.0, HandsFree.LEVEL, List.of("over"), List.of("goodbye"),
            wav -> {
              java.util.concurrent.CountDownLatch wait = writing;
              if (wait != null) wait.await();
              if (modelDown) {
                refused.incrementAndGet();
                throw new IOException("the model is down");
              }
              if (downFor != null && words(java.util.Arrays.copyOfRange(wav, 44, wav.length)).contains(downFor)) throw new IOException("the model is down");
              biggest = Math.max(biggest, wav.length);
              return words(java.util.Arrays.copyOfRange(wav, 44, wav.length));
            },
            new HandsFreeSession.Sender() {
              public void send(HandsFreeSession.Message m) throws Exception {
                if (onItsWay != null) onItsWay.await();
                if (linkDown) throw new IOException("no connection");
                sent.add(m.text());
              }
            },
            new HandsFreeSession.Speaker() {
              public Object prepare(String r, String t) {
                return t;
              }

              public void play(String r, String t, Object p, HandsFreeSession.Playback b) {
                playback = b;
                b.started(3_600_000);
              }

              public boolean playing() {
                return true;
              }

              public int heardChars() {
                return 0;
              }

              public void stop() {}
            },
            () -> {});
    s.clock = now::get;
    s.onEvent(log::add);
    sounds =
        new CallSounds(dir) {
          @Override
          void write(OutputStream out, byte[] pcm) throws IOException {
            java.util.concurrent.CountDownLatch hangs = diskHangs;
            if (hangs != null)
              try {
                hangs.await();
              } catch (InterruptedException ex) {
                throw new IOException(ex);
              }
            if (diskFull && pcm.length > room) {
              if (room >= 0) out.write(pcm, 0, pcm.length / 2);
              throw new IOException("No space left on device");
            }
            super.write(out, pcm);
          }
        };
    s.keepIn(sounds);
    for (int i = 0; i < 50; i++) s.frame(frame(50, -1));
  }

  /** The reply being read. */
  volatile HandsFreeSession.Playback playback;

  @After
  public void end() {
    HandsFreeSession.sendQuietMs = sendQuietMs;
    HandsFreeSession.endQuietMs = endQuietMs;
    if (s != null) s.end(false);
    CallSounds.delete(dir);
  }

  /** 20 ms of a tone; with a number: it's in there (between two samples that say so). */
  static byte[] frame(int amp, long number) {
    byte[] f = new byte[640];
    for (int i = 0; i < 320; i++) put(f, i, (int) (amp * Math.sin(i * 0.0864)));
    if (number >= 0) {
      put(f, 0, 12345);
      put(f, 1, (int) (number % 10000));
      put(f, 2, -12345);
    }
    return f;
  }

  static void put(byte[] f, int i, int v) {
    f[2 * i] = (byte) v;
    f[2 * i + 1] = (byte) (v >> 8);
  }

  static int at(byte[] pcm, int i) {
    return (short) (pcm[2 * i] & 0xff | pcm[2 * i + 1] << 8);
  }

  static String words(byte[] pcm) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i + 2 < pcm.length / 2; i++)
      if (at(pcm, i) == 12345 && at(pcm, i + 2) == -12345) out.append(out.length() == 0 ? "w" : " w").append(at(pcm, i + 1));
    return out.toString();
  }

  static String upTo(long n) {
    StringBuilder out = new StringBuilder();
    for (long i = 0; i < n; i++) out.append(i == 0 ? "w" : " w").append(i);
    return out.toString();
  }

  static final byte[] LOUD_FRAME = frame(LOUD, -1), QUIET_FRAME = frame(50, -1);

  /** A TV: with pauses, 1.2 s after every 20 s; endless, only little gaps of 100 ms. */
  void tv(int seconds, boolean pauses) throws Exception {
    for (int i = 0; i < seconds * 50; i++, frames++) {
      boolean quiet = pauses ? frames % 1060 >= 1000 : frames % 100 >= 95;
      s.frame(frames % 50 == 0 && !quiet ? frame(LOUD, second++) : quiet ? QUIET_FRAME : LOUD_FRAME);
      now.addAndGet(20);
      if (i % 50 == 0) s.tick();
      // The speech model keeps up, as it does with a real clock.
      if (pauses ? frames % 1060 == 1059 : i % 3000 == 2999) settle();
    }
  }

  void quiet(int ms) {
    for (int i = 0; i < ms / 20; i++) {
      s.frame(QUIET_FRAME);
      now.addAndGet(20);
      if (i % 50 == 0) s.tick();
    }
  }

  void settle() throws Exception {
    for (int i = 0; i < 5000 && s.live() == HandsFreeSession.Live.WRITING; i++) Thread.sleep(2);
  }

  void until(java.util.function.BooleanSupplier c) throws Exception {
    for (int i = 0; i < 1000 && !c.getAsBoolean(); i++) Thread.sleep(10);
    if (c.getAsBoolean()) return;
    List<String> last = new java.util.ArrayList<>(log); // It may go on changing.
    fail(String.join("\n", last.subList(Math.max(0, last.size() - 30), last.size())));
  }

  static long usedMb() {
    for (int i = 0; i < 3; i++) System.gc();
    Runtime r = Runtime.getRuntime();
    return (r.totalMemory() - r.freeMemory()) >> 20;
  }

  /** Live transcription that hears the numbers. */
  class Live implements HandsFreeSession.LiveText {
    final StringBuilder text = new StringBuilder();
    volatile boolean away, failed, deaf;

    public synchronized void audio(byte[] f) {
      if (away || deaf) return;
      String w = words(f);
      if (w.isEmpty()) return;
      text.append(text.length() == 0 ? "" : " ").append(w);
    }

    public void speech() {}

    public synchronized String text() {
      return text.toString();
    }

    public synchronized String take(long ms) {
      String t = text.toString();
      text.setLength(0);
      return t;
    }

    public synchronized void discard() {
      text.setLength(0);
    }

    public boolean working() {
      return !failed;
    }

    public String failure() {
      return failed ? "gone" : "";
    }

    public boolean reconnecting() {
      return away;
    }

    public void close() {}
  }

  /** Half an hour of it; then Send: one message with every word once, in order, and nothing kept. */
  void hears(boolean pauses, Runnable before, Runnable back) throws Exception {
    long was = usedMb();
    before.run();
    tv(MINUTES * 60, pauses);
    settle();
    sounds.settle();
    long more = usedMb() - was;
    String how = (pauses ? "with pauses" : "endless") + ": +" + more + " MB after " + MINUTES + " min, biggest request " + (biggest >> 20) + " MB";
    System.out.println("MEASURE " + how);
    assertTrue(how, more < 20);
    assertTrue("in memory: " + sounds.inMemory(), sounds.inMemory() <= 2L * CallSounds.RECENT_BYTES);
    assertTrue("a request of " + biggest, biggest <= 301L * AudioFiles.BYTES_PER_SECOND);
    back.run();
    settle();
    s.sendNow();
    until(() -> sent.size() == 1);
    assertEquals(upTo(second), sent.get(0));
    sounds.settle();
    until(() -> soundFiles() == 0);
  }

  /** The app says so aloud; what that sounds like isn't taken for you. */
  void noInternet() {
    s.connection(false);
    quiet(5000);
  }

  /** Sound still kept in files. */
  long soundFiles() {
    File[] all = dir.listFiles();
    return all == null ? 0 : java.util.Arrays.stream(all).filter(f -> !f.getName().startsWith("state")).count();
  }

  @Test
  public void withoutLiveTranscription() throws Exception {
    hears(true, () -> {}, () -> {});
  }

  @Test
  public void withoutLiveTranscriptionAndWithoutAPause() throws Exception {
    hears(false, () -> {}, () -> {});
  }

  @Test
  public void withLiveTranscription() throws Exception {
    hears(true, () -> s.live = new Live(), () -> {});
  }

  @Test
  public void withLiveTranscriptionAndWithoutAPause() throws Exception {
    hears(false, () -> s.live = new Live(), () -> {});
  }

  @Test
  public void withLiveTranscriptionAway() throws Exception {
    Live l = new Live();
    l.away = true;
    hears(true, () -> s.live = l, () -> {
      l.away = false;
      s.liveOpened();
    });
  }

  @Test
  public void withLiveTranscriptionAwayAndWithoutAPause() throws Exception {
    Live l = new Live();
    l.away = true;
    hears(false, () -> s.live = l, () -> {
      l.away = false;
      s.liveOpened();
    });
  }

  @Test
  public void withoutInternet() throws Exception {
    hears(true, this::noInternet, () -> s.connection(true));
  }

  @Test
  public void withoutInternetAndWithoutAPause() throws Exception {
    hears(false, this::noInternet, () -> s.connection(true));
  }

  @Test
  public void hangingUpSendsAllOfALongTurn() throws Exception {
    tv(8 * 60, false);
    s.end();
    until(() -> sent.size() == 1);
    assertEquals(upTo(second), sent.get(0));
    assertTrue(s.awaitSettled(5000));
    assertFalse("nothing left", sounds.close());
    assertFalse(dir.exists());
  }

  @Test
  public void aSendWordInTheMiddleOfALongStretchSplitsItOnce() throws Exception {
    Live l = new Live();
    s.live = l;
    tv(100, false); // Cut once by now, in one stretch.
    long before = second;
    quiet(400); // Within the stretch.
    String said = l.text() + " over";
    l.text.setLength(0);
    l.text.append(said);
    s.liveText(said);
    for (int i = 0; i < 400 && sent.isEmpty(); i++) {
      quiet(20);
      Thread.sleep(5);
    }
    until(() -> sent.size() == 1);
    assertEquals(upTo(before), sent.get(0));
    // It goes on in the same breath; live transcription is gone from here, so its sound counts.
    tv(200, false);
    l.failed = true;
    s.liveFailed("gone");
    settle();
    s.sendNow();
    until(() -> sent.size() == 2);
    assertEquals(upTo(second), sent.get(0) + " " + sent.get(1));
  }

  @Test
  public void talkingOverAReplyForMinutesKeepsAllOfIt() throws Exception {
    Live l = new Live();
    l.deaf = true;
    s.live = l;
    s.reply("r1", "A long reply about the weather in Lisbon.", now.get(), 1, false, false);
    until(() -> s.state() == HandsFreeSession.State.READING);
    tv(200, false);
    assertEquals(HandsFreeSession.State.READING, s.state());
    l.text.append("stop please now");
    s.liveText("stop please now");
    until(() -> s.state() == HandsFreeSession.State.LISTENING);
    tv(10, false);
    l.failed = true;
    s.liveFailed("gone");
    settle();
    s.sendNow();
    until(() -> sent.size() == 1);
    assertTrue(sent.get(0), sent.get(0).startsWith(upTo(second)));
  }

  // ------------------------------------------------------------------ a kill, a full disk, words not written down

  @Test
  public void aKillInTheMiddleLeavesAllButTheLastSecond() throws Exception {
    tv(7 * 60, false); // Some of it is written down, some isn't, a stretch is going on.
    settle();
    sounds.settle();
    s.keepIn(new CallSounds(null)); // The app is gone: nothing is tidied up.
    CallSounds.Left left = CallSounds.gather(dir);
    String all = (left.words() + " " + words(Files.readAllBytes(left.sound().toPath()))).trim();
    assertTrue(all.length() + " of " + upTo(second).length(), upTo(second).startsWith(all));
    assertTrue(all, all.endsWith("w" + (second - 1)) || all.endsWith("w" + (second - 2)));
    assertEquals("one recording", 1, soundFiles());
    // Asked again (a kill before its note was saved): the same.
    CallSounds.Left again = CallSounds.gather(dir);
    assertEquals(left.words(), again.words());
    assertEquals(left.sound().length(), again.sound().length());
  }

  @Test
  public void aKillAfterWordsWereWrittenDownDoublesNothing() throws Exception {
    // Taken from live transcription into the turn's words, and more sound since.
    linkDown = true;
    tv(60, false);
    s.sendNow();
    until(() -> log.stream().anyMatch(e -> e.startsWith("not sent")));
    long first = second;
    frames = 0;
    tv(30, false);
    sounds.settle();
    s.keepIn(new CallSounds(null));
    CallSounds.Left left = CallSounds.gather(dir);
    assertEquals(upTo(first), left.words());
    String rest = words(Files.readAllBytes(left.sound().toPath()));
    assertTrue(rest, rest.startsWith("w" + first + " "));
    assertTrue(upTo(second).startsWith(left.words() + " " + rest));
  }

  @Test
  public void gatheringCutOffAnywhereGoesOnWhereItWas() throws Exception {
    byte[][] parts = {bytes(1, 400), bytes(2, 600), bytes(3, 200)};
    Files.write(new File(dir, "00000001.pcm.at-400").toPath(), parts[1]);
    Files.write(new File(dir, "00000002.going").toPath(), parts[2]);
    // Part 0 is in it, and the first half of part 1.
    byte[] note = java.util.Arrays.copyOf(parts[0], 700);
    System.arraycopy(parts[1], 0, note, 400, 300);
    Files.write(new File(dir, CallSounds.NOTE).toPath(), note);
    byte[] all = Files.readAllBytes(CallSounds.gather(dir).sound().toPath());
    assertEquals(1200, all.length);
    assertArrayEquals(parts[1], java.util.Arrays.copyOfRange(all, 400, 1000));
    assertArrayEquals(parts[2], java.util.Arrays.copyOfRange(all, 1000, 1200));
  }

  static byte[] bytes(int value, int n) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  @Test
  public void aFullDiskIsSaidKeepsEveryWordAndIsMadeUpForOnceThereIsRoom() throws Exception {
    noInternet(); // What you say stays.
    tv(30, true);
    diskFull = true;
    tv(200, true);
    sounds.settle();
    assertTrue(s.trouble(), s.trouble().contains("can't be stored"));
    assertEquals("said once", 1, log.stream().filter(e -> e.startsWith("what you say can't be stored (No space left on device)")).count());
    diskFull = false;
    tv(30, true);
    sounds.settle();
    assertFalse(s.trouble(), s.trouble().contains("can't be stored"));
    assertTrue(log.contains("what you say is stored again"));
    assertTrue(sounds.inMemory() <= 2L * CallSounds.RECENT_BYTES);
    s.connection(true);
    settle();
    s.sendNow();
    until(() -> sent.size() == 1);
    assertEquals(upTo(second), sent.get(0));
  }

  @Test
  public void lastWordsThatCouldNotBeWrittenDownStayForANote() throws Exception {
    modelDown = true;
    tv(90, false);
    s.end();
    until(() -> log.stream().anyMatch(e -> e.contains("couldn't be written down: not sent")));
    assertTrue(s.reasons().get(0).text(), s.reasons().stream().anyMatch(r -> r.text().contains("Their recording is in your notes, to retry")));
    assertTrue(s.awaitSettled(5000));
    assertTrue(sounds.close());
    CallSounds.Left left = CallSounds.gather(dir);
    assertEquals("", left.words());
    assertEquals(upTo(second), words(Files.readAllBytes(left.sound().toPath())));
  }

  // ------------------------------------------------------------------ what the independent review found

  /** The words of the sound and the words before it, as the call's note has them. */
  String note() throws Exception {
    CallSounds.Left left = CallSounds.gather(dir);
    return (left.words() + " " + (left.sound() == null ? "" : words(Files.readAllBytes(left.sound().toPath())))).trim();
  }

  void hangUp() throws Exception {
    s.end();
    until(() -> log.stream().anyMatch(e -> e.contains("couldn't be written down: not sent")));
    assertTrue(s.awaitSettled(5000));
  }

  boolean said(String what) {
    return s.reasons().stream().anyMatch(r -> r.text().contains(what));
  }

  @Test
  public void aFullDiskAtHangUpIsTriedOnceMoreSoItIsInTheNote() throws Exception {
    modelDown = true;
    tv(125, false);
    settle();
    sounds.settle();
    diskFull = true;
    tv(130, false);
    sounds.settle();
    hangUp();
    diskFull = false; // Room again, and nothing has been written since.
    assertTrue(sounds.close());
    assertEquals(0, sounds.lost());
    assertEquals(upTo(second), note());
  }

  @Test
  public void aDiskStillFullAtHangUpSaysWhatIsInTheNotesAndWhatIsNot() throws Exception {
    modelDown = true;
    tv(125, false);
    settle();
    sounds.settle();
    diskFull = true;
    tv(130, false);
    hangUp();
    assertFalse("not all of it is", said("Their recording is in your notes, to retry"));
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("Storage is full: (\\d+) s of their recording are in your notes, to retry; (\\d+) s couldn't be stored").matcher(String.join("\n", s.reasons().stream().map(r -> r.text()).toList()));
    assertTrue(s.reasons().toString(), m.find());
    assertTrue(sounds.close());
    assertEquals(255, Integer.parseInt(m.group(1)) + Integer.parseInt(m.group(2)), 2);
    assertEquals(Integer.parseInt(m.group(2)), sounds.lost() / (double) AudioFiles.BYTES_PER_SECOND, 1);
    assertEquals(Integer.parseInt(m.group(1)), note().split(" ").length, 2);
  }

  @Test
  public void aDiskFullFromTheStartSaysNothingIsInTheNotes() throws Exception {
    modelDown = true;
    diskFull = true;
    room = -1; // Not a byte.
    tv(90, false);
    hangUp();
    assertFalse(said("is in your notes, to retry"));
    assertTrue(said("Storage is full: their recording (90 s) couldn't be stored, it isn't in your notes"));
    assertFalse("no note", sounds.close());
    assertEquals(90, sounds.lost() / (double) AudioFiles.BYTES_PER_SECOND, 1);
  }

  /** Lets the pause end while the turn is being copied for a send word: the stretch must not come back as a new part. */
  void pauseEndsWhileTheTurnIsTaken(String last) throws Exception {
    HandsFreeSession.sendQuietMs = 0;
    java.util.concurrent.CountDownLatch copying = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.function.Supplier<Boolean> first = () -> armed.compareAndSet(true, false);
    Runnable meanwhile = () -> {
      copying.countDown();
      try {
        Thread.sleep(200);
      } catch (InterruptedException ignored) {
        /* Goes on. */
      }
    };
    java.lang.reflect.Field parts = HandsFreeSession.class.getDeclaredField("turnAudio");
    parts.setAccessible(true);
    parts.set(
        s,
        new java.util.ArrayList<CallSounds.Sound>() {
          @Override
          public Object[] toArray() {
            Object[] all = super.toArray();
            if (first.get()) meanwhile.run();
            return all;
          }

          @Override
          public void clear() {
            super.clear();
            if (first.get()) meanwhile.run();
          }
        });
    java.lang.reflect.Field cutter = HandsFreeSession.class.getDeclaredField("segmenter");
    cutter.setAccessible(true);
    HandsFree.Segmenter segmenter = (HandsFree.Segmenter) cutter.get(s);
    Live l =
        new Live() {
          @Override
          public synchronized String take(long ms) {
            String t = super.take(ms) + last;
            armed.set(true);
            return t;
          }
        };
    s.live = l;
    tv(3, false);
    quiet(800); // With the TV's own 100 ms: just short of the pause (1000 ms).
    l.text.append(" over");
    Thread mic =
        new Thread(
            () -> {
              try {
                // Straight to the segmenter: it's held at the turn's lock with the stretch just ended.
                if (copying.await(5, java.util.concurrent.TimeUnit.SECONDS)) for (int i = 0; i < 20; i++) segmenter.frame(QUIET_FRAME);
              } catch (InterruptedException ignored) {
                /* The test failed. */
              }
            });
    mic.start();
    s.liveText(l.text());
    mic.join();
    settle();
    Thread.sleep(100);
    settle();
    s.live = null; // What of it is still yours is written down from its sound now.
    now.addAndGet(20_000); // A Send of its own.
    s.sendNow();
    until(() -> !sent.isEmpty()); // On a busy computer later than the 100 ms, which are for one too many.
    Thread.sleep(100);
    settle();
  }

  @Test
  public void aPauseEndingAsASendWordTakesTheTurnSendsItOnce() throws Exception {
    pauseEndsWhileTheTurnIsTaken("");
    assertEquals(List.of("w0 w1 w2"), sent);
  }

  @Test
  public void aPauseEndingAsAPhraseThatWasNoEndingIsTakenKeepsItOnce() throws Exception {
    pauseEndsWhileTheTurnIsTaken(" and then");
    assertEquals(List.of("w0 w1 w2 over and then"), sent);
  }

  @Test
  public void aKillRightAfterASendWordLeavesNoneOfTheWordsSent() throws Exception {
    HandsFreeSession.sendQuietMs = 0;
    Live l = new Live();
    s.live = l;
    tv(6, false);
    quiet(400);
    l.text.append(" over");
    s.liveText(l.text());
    until(() -> sent.size() == 1);
    until(() -> log.stream().anyMatch(e -> e.startsWith("sent ")));
    Thread.sleep(50);
    long gone = second;
    sounds.settle();
    assertEquals("", CallSounds.gather(copy()).words());
    assertNull("still the same stretch, and all of it went", CallSounds.gather(copy()).sound());
    // More in the same breath, then the kill: only that is left.
    frames = 0;
    tv(5, false);
    sounds.settle();
    s.keepIn(new CallSounds(null));
    String rest = note();
    assertTrue(rest, rest.startsWith("w" + gone + " ") && !rest.contains("w" + (gone - 1) + " "));
  }

  /** What the call has in files now, copied: gathering changes it. */
  File copy() throws IOException {
    File to = Files.createTempDirectory("copy").toFile();
    for (File f : dir.listFiles()) Files.copy(f.toPath(), new File(to, f.getName()).toPath());
    return to;
  }

  @Test
  public void aStoredPartThatCannotBeReadHoldsNothingUpAndIsKept() throws Exception {
    modelDown = true;
    tv(400, false);
    settle();
    sounds.settle();
    // No try is under way any more that has read the part already.
    for (int last = -1; last != refused.get(); Thread.sleep(300)) last = refused.get();
    File first = java.util.Arrays.stream(dir.listFiles()).filter(f -> f.getName().endsWith(".pcm")).sorted().findFirst().get();
    int lost = words(Files.readAllBytes(first.toPath())).split(" ").length;
    try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(first, "rw")) {
      f.setLength(5 * AudioFiles.BYTES_PER_SECOND);
    }
    modelDown = false;
    s.sendNow();
    until(() -> sent.size() == 1);
    assertEquals(upTo(second).substring(upTo(lost).length() + 1), sent.get(0));
    assertTrue(said("of what you said can't be read from storage: the rest goes without it. Its recording comes to your notes after the call"));
    // The next message goes as ever, and says nothing of it again.
    frames = 0;
    long before = second;
    tv(20, false);
    s.sendNow();
    until(() -> sent.size() == 2);
    assertTrue(sent.get(1), sent.get(1).startsWith("w" + before + " "));
    assertEquals(1, s.reasons().stream().filter(r -> r.text().contains("can't be read from storage")).count());
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertTrue(sounds.close());
    assertEquals("what can be read of it", upTo(5), note());
  }

  @Test
  public void afterAFullDiskTheWordsAndTheStretchGoingOnAreMadeUpFor() throws Exception {
    CallSounds c = sounds;
    byte[] a = bytes(1, 6400), b = bytes(2, 6400), d = bytes(3, 6400);
    c.going(a);
    c.settle();
    diskFull = true;
    c.going(b); // Half of it is written.
    c.keep(List.of(), "words that wait");
    c.settle();
    diskFull = false;
    c.going(d);
    c.settle();
    // A kill now: no gap, nothing twice, and the words are there.
    CallSounds.Left left = CallSounds.gather(dir);
    assertEquals("words that wait", left.words());
    byte[] all = Files.readAllBytes(left.sound().toPath());
    assertEquals(3 * 6400, all.length);
    assertArrayEquals(b, java.util.Arrays.copyOfRange(all, 6400, 12800));
    assertArrayEquals(d, java.util.Arrays.copyOfRange(all, 12800, 19200));
  }

  @Test
  public void aKillWhilePartsFromTheMiddleAreRemovedBringsNoneBack() throws Exception {
    CallSounds.Sound one = sounds.add(bytes(1, 400), false, false), two = sounds.add(bytes(2, 400), false, false), three = sounds.add(bytes(3, 400), false, false);
    sounds.settle();
    File second = new File(dir, "00000001.pcm");
    byte[] was = Files.readAllBytes(second.toPath());
    sounds.keep(List.of(one, three), "two");
    sounds.settle();
    Files.write(second.toPath(), was); // The kill came before its file was deleted.
    CallSounds.Left left = CallSounds.gather(dir);
    assertEquals("two", left.words());
    byte[] all = Files.readAllBytes(left.sound().toPath());
    assertEquals(800, all.length);
    assertEquals(3, all[400]);
  }

  @Test
  public void roomForALittleIsNotSaidAsRoomForAll() throws Exception {
    diskFull = true;
    sounds.add(bytes(1, 64000), false, false);
    sounds.settle();
    room = 3200;
    for (int i = 0; i < 5; i++) sounds.going(bytes(2, 3200));
    sounds.settle();
    assertTrue(sounds.failing());
    assertEquals("said once", 1, log.stream().filter(e -> e.startsWith("what you say can't be stored")).count());
    assertFalse(log.contains("what you say is stored again"));
  }

  // ------------------------------------------------------------------ hanging up while a check is at it

  /** Its final text comes only once it's let go; asked again meanwhile, it has nothing (as the real ones). */
  class SlowLive extends Live {
    final java.util.concurrent.CountDownLatch asked = new java.util.concurrent.CountDownLatch(1), comes = new java.util.concurrent.CountDownLatch(1);
    String more = "";
    /** It has what was said until it came, not only until it was asked for. */
    volatile boolean toTheEnd;

    @Override
    public String take(long ms) {
      String t = super.take(ms);
      if (asked.getCount() == 0) return t;
      asked.countDown();
      try {
        comes.await(10, java.util.concurrent.TimeUnit.SECONDS);
      } catch (InterruptedException ignored) {
        /* Now. */
      }
      return t + more + (toTheEnd ? " " + super.take(ms) : "");
    }
  }

  /** Three seconds of words ending with last, and then what makes a check take the final text; back while it's still coming. */
  SlowLive takes(String last, Runnable then) throws Exception {
    HandsFreeSession.sendQuietMs = HandsFreeSession.endQuietMs = 0;
    s.judge = (said, ending) -> said.endsWith("goodbye") ? new HandsFreeSession.Verdict("end", 0, 0.99, null) : new HandsFreeSession.Verdict("over", 0.99, 0, null);
    SlowLive l = new SlowLive();
    s.live = l;
    tv(3, false);
    quiet(400);
    l.text.append(last);
    then.run();
    assertTrue("asked for the final text", l.asked.await(5, java.util.concurrent.TimeUnit.SECONDS));
    return l;
  }

  boolean saidSent() {
    return s.reasons().stream().anyMatch(r -> r.text().startsWith("Sent"));
  }

  /** You hang up now, the final text comes after it: all of it goes, once, and only then is it said. */
  void hangsUp(SlowLive l, String expected) throws Exception {
    s.end();
    Thread.sleep(100);
    assertFalse(s.reasons().toString(), saidSent());
    l.comes.countDown();
    assertTrue(s.awaitSettled(5000));
    settle();
    assertEquals(String.join("\n", log), List.of(expected), sent);
    assertTrue(said("Sent ✓ before the call ended"));
    assertFalse("nothing left", sounds.close());
  }

  @Test
  public void overThenHangingUpSendsItOnce() throws Exception {
    hangsUp(takes(" over", () -> s.liveText(s.live.text())), "w0 w1 w2");
  }

  @Test
  public void anEndWordThenHangingUpSendsItOnce() throws Exception {
    hangsUp(takes(" goodbye", () -> s.liveText(s.live.text())), "w0 w1 w2");
  }

  @Test
  public void aPhraseThatWasNoEndingThenHangingUpSendsItOnce() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    l.more = " and then";
    hangsUp(l, "w0 w1 w2 over and then");
  }

  @Test
  public void sendThenHangingUpSendsItOnce() throws Exception {
    hangsUp(takes("", () -> s.sendNow()), "w0 w1 w2");
  }

  @Test
  public void aSendWordFoundAtAPauseThenHangingUpSendsItOnce() throws Exception {
    hangsUp(takes(" over", () -> quiet(1500)), "w0 w1 w2");
  }

  @Test
  public void whatWasSaidBeforeGoesWithIt() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    l.more = " and then";
    l.comes.countDown();
    until(() -> said("the final words went on after it: not sent"));
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertEquals(List.of("w0 w1 w2 over and then"), sent);
  }

  @Test
  public void onlyOverThenHangingUpSendsNothing() throws Exception {
    HandsFreeSession.sendQuietMs = 0;
    SlowLive l = new SlowLive();
    s.live = l;
    for (int i = 0; i < 50; i++) {
      s.frame(LOUD_FRAME);
      now.addAndGet(20);
    }
    quiet(400);
    l.text.append("over");
    s.liveText("over");
    assertTrue(l.asked.await(5, java.util.concurrent.TimeUnit.SECONDS));
    s.end();
    l.comes.countDown();
    assertTrue(s.awaitSettled(5000));
    assertEquals(List.of(), sent);
  }

  @Test
  public void overThenACancelledCallSendsAndKeepsNothing() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    s.end(false);
    l.comes.countDown();
    assertTrue(s.awaitSettled(5000));
    Thread.sleep(100);
    assertEquals(List.of(), sent);
    assertFalse(sounds.close());
  }

  @Test
  public void overThenHangingUpWithoutAConnectionIsANote() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    linkDown = true;
    s.end();
    l.comes.countDown();
    assertTrue(s.awaitSettled(5000));
    assertFalse(s.reasons().toString(), saidSent());
    assertTrue(sounds.close());
    assertEquals("w0 w1 w2", note());
  }

  @Test
  public void aKillWhileTheFinalTextComesAfterHangingUpKeepsItOnce() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    s.end();
    sounds.settle();
    CallSounds.Left before = CallSounds.gather(copy());
    assertEquals("its sound", "w0 w1 w2", (before.words() + " " + words(Files.readAllBytes(before.sound().toPath()))).trim());
    onItsWay = new java.util.concurrent.CountDownLatch(1);
    l.comes.countDown();
    until(() -> log.stream().anyMatch(e -> e.contains("it goes with the call's end")));
    Thread.sleep(100);
    sounds.settle();
    CallSounds.Left after = CallSounds.gather(copy());
    onItsWay.countDown();
    assertEquals("its words", "w0 w1 w2", after.words());
    assertNull(after.sound());
  }

  /** Live transcription brings no words, so Send writes it down from its sound: you hang up during that. */
  @Test
  public void hangingUpWhileWhatLiveTranscriptionMissedIsWrittenDownSendsItOnce() throws Exception {
    Live l = new Live();
    l.deaf = true;
    s.live = l;
    java.util.concurrent.CountDownLatch goOn = new java.util.concurrent.CountDownLatch(1);
    writing = goOn;
    tv(3, false);
    s.sendNow();
    until(() -> log.stream().anyMatch(e -> e.startsWith("no live text for")));
    s.end();
    Thread.sleep(50);
    writing = null;
    goOn.countDown();
    assertTrue(s.awaitSettled(5000));
    settle();
    assertEquals(List.of("w0 w1 w2"), sent);
  }

  @Test
  public void hangingUpDuringACatchUpSendsItOnce() throws Exception {
    Live l = new Live();
    l.away = true;
    s.live = l;
    tv(5, false);
    quiet(1200);
    settle();
    java.util.concurrent.CountDownLatch goOn = new java.util.concurrent.CountDownLatch(1);
    writing = goOn;
    l.away = false;
    s.liveOpened();
    quiet(200); // The turn is cut at a frame.
    until(() -> log.stream().anyMatch(e -> e.contains("your turn is cut here")));
    Thread.sleep(50);
    s.end();
    Thread.sleep(50);
    writing = null;
    goOn.countDown();
    assertTrue(s.awaitSettled(5000));
    settle();
    assertEquals(List.of(upTo(second)), sent);
  }

  // ------------------------------------------------------------------ one lock order (docs/DEVELOPMENT.md)

  Object field(String name) throws Exception {
    java.lang.reflect.Field f = HandsFreeSession.class.getDeclaredField(name);
    f.setAccessible(true);
    return f.get(s);
  }

  /** Holds a lock while something is done on another thread: whoever waits for it holds none that comes after it. */
  void waitsWithNothingLater(String what, Object lock, List<Object> later, Runnable run) throws Exception {
    Thread t = new Thread(run, what);
    synchronized (lock) {
      t.start();
      waitsWithNothingLater(t, lock, later);
    }
    t.join(5000);
    assertFalse(what + " got through", t.isAlive());
  }

  static void waitsWithNothingLater(Thread t, Object lock, List<Object> later) throws Exception {
    // java.lang.management isn't in Android's classes, only in the tests' Java.
    Object beans = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null);
    java.lang.reflect.Method infos = Class.forName("java.lang.management.ThreadMXBean").getMethod("getThreadInfo", long[].class, boolean.class, boolean.class);
    for (int i = 0; i < 100 && t.isAlive(); i++, Thread.sleep(3)) {
      Object info = ((Object[]) infos.invoke(beans, new long[] {t.getId()}, true, false))[0];
      if (info == null || call(info, "getThreadState") != Thread.State.BLOCKED || !same(call(info, "getLockInfo"), lock)) continue;
      for (Object m : (Object[]) call(info, "getLockedMonitors"))
        for (Object o : later)
          if (same(m, o)) fail(t.getName() + " holds " + m + " (" + call(m, "getLockedStackFrame") + ") and waits for " + lock.getClass().getSimpleName());
      return;
    }
  }

  static Object call(Object on, String method) throws Exception {
    return on.getClass().getMethod(method).invoke(on);
  }

  static boolean same(Object info, Object lock) throws Exception {
    return (int) call(info, "getIdentityHashCode") == System.identityHashCode(lock);
  }

  @Test
  public void nobodyWaitsForTheMicrophonesLockHoldingALaterOne() throws Exception {
    Object cutter = field("segmenter");
    List<Object> later = List.of(s, field("overParts"), field("turnAudio"), field("reasons"));
    waitsWithNothingLater("a reply arrives", cutter, later, () -> s.reply("r1", "An answer to read.", now.get(), 101, false, false));
    until(() -> s.state() == HandsFreeSession.State.READING);
    waitsWithNothingLater("the reply ends", cutter, later, () -> playback.ended(true));
    s.reply("r2", "Another one.", now.get(), 102, false, false);
    until(() -> s.state() == HandsFreeSession.State.READING);
    for (int i = 0; i < 10; i++) s.frame(LOUD_FRAME); // You start as it ends.
    waitsWithNothingLater("the reply ends as you talk", cutter, later, () -> playback.ended(true));
    tv(3, false);
    waitsWithNothingLater("a reply arrives as you talk", cutter, later, () -> s.reply("r3", "One more.", now.get(), 103, false, false));
    waitsWithNothingLater("a tick", cutter, later, s::tick);
    waitsWithNothingLater("Send", cutter, later, s::sendNow);
    until(() -> sent.size() == 1);
    tv(3, false);
    waitsWithNothingLater("End", cutter, later, s::end);
  }

  /** The reply ends while a sound over it goes on: its parts are looked at only with the microphone's lock. */
  @Test
  public void theSoundsOverAReplyAreTakenInTheMicrophonesOrder() throws Exception {
    Object cutter = field("segmenter");
    java.util.concurrent.atomic.AtomicReference<Throwable> wrong = new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
    List<byte[]> parts =
        new java.util.ArrayList<>() {
          @Override
          public int size() {
            Thread me = Thread.currentThread();
            if (me.getName().equals("reply ends") && !Thread.holdsLock(cutter) && once.compareAndSet(false, true)) {
              // The microphone's thread has its lock now; does this one go on to wait for it?
              Object mine = this;
              java.util.concurrent.CountDownLatch has = new java.util.concurrent.CountDownLatch(1);
              new Thread(() -> {
                synchronized (cutter) {
                  has.countDown();
                  try {
                    waitsWithNothingLater(me, cutter, List.of(mine));
                  } catch (Throwable ex) {
                    wrong.set(ex);
                  }
                }
              }).start();
              try {
                has.await();
              } catch (InterruptedException ignored) {
                /* Goes on. */
              }
            }
            return super.size();
          }
        };
    java.lang.reflect.Field f = HandsFreeSession.class.getDeclaredField("overParts");
    f.setAccessible(true);
    f.set(s, parts);
    s.reply("r1", "An answer to read.", now.get(), 1, false, false);
    until(() -> s.state() == HandsFreeSession.State.READING);
    for (int i = 0; i < 40; i++) s.frame(LOUD_FRAME);
    Thread t = new Thread(() -> playback.ended(true), "reply ends");
    t.start();
    t.join(5000);
    assertFalse(t.isAlive());
    if (wrong.get() != null) throw new AssertionError(wrong.get());
  }

  // ------------------------------------------------------------------ the note says what is true

  @Test
  public void roomAgainAfterHangingUpIsSaid() throws Exception {
    modelDown = true;
    diskFull = true;
    room = -1;
    tv(90, false);
    hangUp();
    assertTrue(said("it isn't in your notes"));
    diskFull = false;
    assertTrue(sounds.close());
    s.soundsClosed();
    assertTrue(said("It could be stored after all: the recording of your last words is in your notes, to retry"));
    assertEquals(upTo(second), note());
  }

  @Test
  public void aDamagedPartSaysHowMuchIsMissing() throws Exception {
    CallSounds.Sound a = sounds.add(bytes(1, 10 * AudioFiles.BYTES_PER_SECOND), false, false), b = sounds.add(bytes(2, 4 * AudioFiles.BYTES_PER_SECOND), false, false);
    sounds.settle();
    try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(new File(dir, "00000000.pcm"), "rw")) {
      f.setLength(3 * AudioFiles.BYTES_PER_SECOND);
    }
    assertTrue(sounds.setAside(a));
    sounds.settle();
    CallSounds.Left left = CallSounds.gather(dir);
    assertEquals("7 s of it can't be read from storage and are missing.", left.damage());
    assertEquals(7 * AudioFiles.BYTES_PER_SECOND, left.sound().length());
  }

  // ------------------------------------------------------------------ a part without live words that couldn't be written down

  /** Three seconds live transcription has no words for and the model fails on, then three it hears. */
  Live missesAPart(String last) throws Exception {
    HandsFreeSession.sendQuietMs = HandsFreeSession.endQuietMs = 0;
    s.judge = (said, ending) -> said.endsWith("goodbye") ? new HandsFreeSession.Verdict("end", 0, 0.99, null) : new HandsFreeSession.Verdict("over", 0.99, 0, null);
    Live l = new Live();
    l.deaf = true;
    s.live = l;
    downFor = "w0";
    tv(3, false);
    quiet(1500);
    until(() -> said("Couldn't write down"));
    settle();
    l.deaf = false;
    frames = 0;
    tv(3, false);
    quiet(400);
    l.text.append(last);
    return l;
  }

  void missedGoesInItsPlace(String last, Runnable then) throws Exception {
    missesAPart(last);
    downFor = null; // The model is back.
    then.run();
    until(() -> !sent.isEmpty());
    settle();
    assertEquals(List.of("w0 w1 w2 w3 w4 w5"), sent);
    if (s.state() != HandsFreeSession.State.ENDED) s.end();
    assertTrue(s.awaitSettled(5000));
    assertFalse("nothing left", sounds.close());
    assertEquals(1, sent.size());
  }

  void missedIsANote(String last, Runnable then) throws Exception {
    missesAPart(last);
    then.run();
    until(() -> !sent.isEmpty());
    settle();
    assertEquals("the rest goes", List.of("w3 w4 w5"), sent);
    assertTrue(s.reasons().toString(), said(" s of what you said couldn't be written down: the rest goes without it. Its recording comes to your notes after the call"));
    if (s.state() != HandsFreeSession.State.ENDED) s.end();
    assertTrue(s.awaitSettled(5000));
    assertTrue("a note", sounds.close());
    assertEquals("w0 w1 w2", note());
  }

  @Test
  public void overSendsAPartThatCouldNotBeWrittenDownInItsPlace() throws Exception {
    missedGoesInItsPlace(" over", () -> s.liveText(s.live.text()));
  }

  @Test
  public void sendSendsAPartThatCouldNotBeWrittenDownInItsPlace() throws Exception {
    missedGoesInItsPlace("", () -> s.sendNow());
  }

  @Test
  public void overFoundAtAPauseSendsAPartThatCouldNotBeWrittenDownInItsPlace() throws Exception {
    missedGoesInItsPlace(" over", () -> quiet(1500));
  }

  @Test
  public void anEndWordSendsAPartThatCouldNotBeWrittenDownInItsPlace() throws Exception {
    missedGoesInItsPlace(" goodbye", () -> s.liveText(s.live.text()));
  }

  @Test
  public void overWithAPartThatStillCannotBeWrittenDownSendsTheRest() throws Exception {
    missedIsANote(" over", () -> s.liveText(s.live.text()));
  }

  @Test
  public void sendWithAPartThatStillCannotBeWrittenDownSendsTheRest() throws Exception {
    missedIsANote("", () -> s.sendNow());
  }

  @Test
  public void overFoundAtAPauseWithAPartThatStillCannotBeWrittenDownSendsTheRest() throws Exception {
    missedIsANote(" over", () -> quiet(1500));
  }

  @Test
  public void hangingUpWhileTheMissedPartIsTriedOnceMoreSendsAllOnceInOrder() throws Exception {
    missesAPart(" over");
    downFor = null;
    java.util.concurrent.CountDownLatch goOn = new java.util.concurrent.CountDownLatch(1);
    writing = goOn;
    s.liveText(s.live.text());
    until(() -> s.live.text().isEmpty()); // Its final text was taken.
    Thread.sleep(50);
    s.end();
    Thread.sleep(50);
    writing = null;
    goOn.countDown();
    assertTrue(s.awaitSettled(5000));
    settle();
    assertEquals(List.of("w0 w1 w2 w3 w4 w5"), sent);
  }

  /** The end waits its 60 s for a disk that hangs, then says it doesn't respond, not that it's full. */
  @Test
  public void aDiskThatHangsIsNotSaidToBeFull() throws Exception {
    long was = CallSounds.settleMs;
    CallSounds.settleMs = 200;
    try {
      modelDown = true;
      tv(3, false);
      sounds.settle();
      diskHangs = new java.util.concurrent.CountDownLatch(1);
      tv(3, false);
      hangUp();
      assertTrue(s.reasons().toString(), said("Storage doesn't respond: ") && !said("Storage is full"));
      sounds.close();
      assertTrue(sounds.hung() && sounds.lost() > 0);
    } finally {
      CallSounds.settleMs = was;
      if (diskHangs != null) diskHangs.countDown();
    }
  }

  @Test
  public void hangingUpWithAPartThatStillCannotBeWrittenDownSendsTheRest() throws Exception {
    missesAPart("");
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertEquals(List.of("w3 w4 w5"), sent);
    assertTrue(said("Some of your last words couldn't be written down: their recording is in your notes, to retry"));
    assertTrue(sounds.close());
    assertEquals("w0 w1 w2", note());
  }

  // ------------------------------------------------------------------ hanging up: only what you said, once

  void ends() throws Exception {
    s.end();
    assertTrue(s.awaitSettled(5000));
    settle();
  }

  void noise(int ms) {
    for (int i = 0; i < ms / 20; i++) {
      s.frame(LOUD_FRAME);
      now.addAndGet(20);
    }
  }

  /** A tap or a cough before End: too short to count as speech, so no model is asked what it "says". */
  @Test
  public void aNoiseBeforeHangingUpIsNotWrittenDown() throws Exception {
    s.live = new Live();
    noise(100);
    quiet(60);
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertEquals("no request", 0, biggest);
    assertEquals(List.of(), sent);
    assertTrue(said("Didn't count as speech: too short"));
  }

  /** Without live transcription nothing else heard it: a very short last word is written down. */
  @Test
  public void aShortLastWordWithoutLiveTranscriptionIsWrittenDown() throws Exception {
    shortWord();
    ends();
    assertEquals(List.of("w0"), sent);
  }

  @Test
  public void aShortLastWordGoesWhenLiveTranscriptionIsAwayOrFailsAtTheEnd() throws Exception {
    for (boolean away : new boolean[] {true, false}) {
      Live l =
          new Live() {
            @Override
            public String take(long ms) {
              failed = true;
              throw new IllegalStateException("the connection is gone");
            }
          };
      l.deaf = true;
      l.away = away;
      s.live = l;
      shortWord();
      ends();
      assertEquals(String.join("\n", log), List.of("w0"), sent);
      end();
      sent.clear();
      second = 0;
      start();
    }
  }

  /** 100 ms with a word in it. */
  void shortWord() {
    s.frame(frame(LOUD, second++));
    now.addAndGet(20);
    noise(80);
    quiet(60);
  }

  /** Too short to count, but live transcription heard a word in it: that goes. */
  @Test
  public void aShortWordLiveTranscriptionHeardGoesWhenHangingUp() throws Exception {
    Live l = new Live();
    s.live = l;
    noise(100);
    l.text.append("yes");
    quiet(60);
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertEquals(List.of("yes"), sent);
    assertEquals("no request", 0, biggest);
  }

  @Test
  public void speechLiveTranscriptionMissedIsWrittenDownWhenHangingUp() throws Exception {
    Live l = new Live();
    l.deaf = true;
    s.live = l;
    tv(2, false);
    s.end();
    assertTrue(s.awaitSettled(5000));
    assertEquals(List.of("w0 w1"), sent);
  }

  /** Send, and you talk on while its final text comes: that text has those words too. */
  SlowLive talksOn(String last, Runnable then) throws Exception {
    SlowLive l = takes(last, then);
    l.toTheEnd = true;
    frames = 0;
    tv(2, false);
    l.comes.countDown();
    return l;
  }

  @Test
  public void sendWhileTalkingOnThenHangingUpSendsItOnce() throws Exception {
    talksOn("", () -> s.sendNow());
    until(() -> !sent.isEmpty());
    settle();
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4"), sent);
  }

  @Test
  public void aPauseWhileTheFinalTextComesDoesNotSendItTwice() throws Exception {
    SlowLive l = takes("", () -> s.sendNow());
    l.toTheEnd = true;
    frames = 0;
    tv(2, false);
    quiet(1500); // That stretch ends before the final text is there.
    l.comes.countDown();
    until(() -> !sent.isEmpty());
    settle();
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4"), sent);
  }

  /** You hang up while it's still coming. */
  @Test
  public void sendWhileTalkingOnAndHangingUpBeforeTheFinalTextSendsItOnce() throws Exception {
    SlowLive l = takes("", () -> s.sendNow());
    l.toTheEnd = true;
    frames = 0;
    tv(2, false);
    hangsUp(l, "w0 w1 w2 w3 w4");
  }

  @Test
  public void overAtAPauseAndTalkingOnThenHangingUpSendsItOnce() throws Exception {
    talksOn(" over", () -> quiet(1500));
    until(() -> log.stream().anyMatch(e -> e.startsWith("you went on talking")));
    settle();
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 over w3 w4"), sent);
  }

  @Test
  public void whatIsSaidAfterSendGoesOnceWhenHangingUp() throws Exception {
    talksOn("", () -> s.sendNow());
    until(() -> !sent.isEmpty());
    settle();
    tv(2, false);
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4", "w5 w6"), sent);
  }

  @Test
  public void whatIsSaidAfterSendGoesOnceWithTheNextSend() throws Exception {
    talksOn("", () -> s.sendNow());
    until(() -> !sent.isEmpty());
    settle();
    tv(2, false);
    quiet(1500);
    settle();
    s.sendNow();
    until(() -> sent.size() == 2);
    settle();
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4", "w5 w6"), sent);
  }

  /** The words after Send are in no live text: they're in the sound after it, and only that is written down. */
  @Test
  public void whatIsSaidAfterSendAndMissedByLiveTranscriptionGoesOnce() throws Exception {
    for (boolean pause : new boolean[] {true, false}) {
      SlowLive l = talksOn("", () -> s.sendNow());
      until(() -> !sent.isEmpty());
      settle();
      l.deaf = true;
      tv(2, false);
      if (pause) quiet(1500);
      settle();
      ends();
      assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4", "w5 w6"), sent);
      end();
      sent.clear();
      log.clear();
      second = 0;
      frames = 0;
      start();
    }
  }

  /** The model failed on a part without live words, and then its live words came after all. */
  @Test
  public void liveWordsThatComeAfterTheFailureStandForThePart() throws Exception {
    HandsFreeSession.sendQuietMs = 0;
    Live l = new Live();
    l.deaf = true;
    s.live = l;
    downFor = "w0";
    tv(3, false);
    quiet(1500);
    until(() -> said("Couldn't write down"));
    settle();
    l.deaf = false;
    l.text.append("w0 w1 w2");
    s.liveText("w0 w1 w2");
    downFor = null;
    frames = 0;
    tv(3, false);
    s.sendNow();
    until(() -> !sent.isEmpty());
    settle();
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2 w3 w4 w5"), sent);
  }

  /** What live transcription hears over a reply and that doesn't stop it (its echo, an "okay") isn't your message. */
  @Test
  public void hangingUpDuringAReplySendsNothingHeardOverIt() throws Exception {
    SlowLive l = takes(" over", () -> s.liveText(s.live.text()));
    l.comes.countDown();
    until(() -> !sent.isEmpty());
    quiet(1500); // The stretch with "over" ends.
    settle();
    s.reply(s.lastRequest(), "The answer is long.", now.get(), 200, false, false);
    // Begun, not just about to (state() says so a moment before): words from before it are yours, and go.
    until(() -> log.stream().anyMatch(x -> x.contains("floor: the assistant, reading")));
    l.text.append("the answer");
    s.liveText("the answer");
    ends();
    assertEquals(String.join("\n", log), List.of("w0 w1 w2"), sent);
  }
}
