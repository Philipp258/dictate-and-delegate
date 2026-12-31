package app.driftdictation;

import static org.junit.Assert.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Speech written down in pieces, from the sound to the messages. */
public class PiecesTest {
  private static final int LOUD = 6000, QUIET = 20;

  private interface Answers {
    String of(int n) throws Exception;
  }

  private final List<byte[]> asked = Collections.synchronizedList(new ArrayList<>());
  private final List<JSONObject> said = Collections.synchronizedList(new ArrayList<>());
  private final List<String> ended = Collections.synchronizedList(new ArrayList<>());
  private volatile Answers answer = n -> "text " + n;
  private final WebSocket.Listener listener =
      new WebSocket.Listener() {
        public void message(String text) {
          said.add(json(text));
        }

        public void ended(int code, String why) {
          ended.add(why);
        }
      };
  private Pieces p;

  private static JSONObject json(String text) {
    try {
      return new JSONObject(text);
    } catch (org.json.JSONException ex) {
      throw new AssertionError(ex);
    }
  }

  @Before
  public void begin() {
    p = new Pieces(
        (pcm, control) -> {
          asked.add(pcm);
          return new Pieces.Answer(answer.of(asked.size()), new BigDecimal("0.001"));
        },
        listener,
        new long[] {300, 300},
        150);
  }

  @After
  public void end() {
    p.close();
  }

  /** 100 ms of a tone, a voice when it is loud. */
  private static byte[] frame(int loud) {
    return frame(loud, loud == LOUD);
  }

  private static byte[] frame(int loud, boolean voice) {
    byte[] b = new byte[Pieces.FRAME + 1];
    b[Pieces.FRAME] = (byte) (voice ? 1 : 0);
    for (int i = 0; i < Pieces.FRAME; i += 2) {
      int v = i / 2 % 16 < 8 ? loud : -loud;
      b[i] = (byte) v;
      b[i + 1] = (byte) (v >> 8);
    }
    return b;
  }

  private static void until(String what, BooleanSupplier ok) throws InterruptedException {
    long end = System.nanoTime() + 5_000_000_000L;
    while (!ok.getAsBoolean()) {
      if (System.nanoTime() > end) throw new AssertionError("waited in vain: " + what);
      Thread.sleep(1);
    }
  }

  private void hear(double seconds, int loud) throws Exception {
    hear(seconds, loud, loud == LOUD);
  }

  private void hear(double seconds, int loud, boolean voice) throws Exception {
    for (int i = 0; i < Math.round(seconds * 10); i++) {
      p.send(frame(loud, voice), 0, Pieces.FRAME + 1);
      until("all is done", () -> p.idle() || !p.open());
    }
  }

  private void tell(String what) throws Exception {
    p.send(what);
    until("all is done", p::idle);
  }

  private List<JSONObject> of(String type) {
    synchronized (said) {
      return said.stream().filter(m -> m.optString("type").equals(type)).toList();
    }
  }

  private static JSONObject last(List<JSONObject> all) {
    return all.get(all.size() - 1);
  }

  private double seconds(int request) {
    return asked.get(request).length / 32_000.0;
  }

  @Test
  public void eachPauseBringsTheTextOfAllSoFar() throws Exception {
    hear(1, QUIET);
    hear(2, LOUD);
    hear(0.6, QUIET);
    assertEquals("not a pause yet", 0, asked.size());
    hear(0.4, QUIET);
    assertEquals(1, asked.size());
    assertEquals("0.4 s before it and the pause behind it", 3.1, seconds(0), 0);
    hear(2, LOUD);
    hear(1, QUIET);
    assertEquals("with what came before", 6.1, seconds(1), 0);
    assertEquals(List.of("text 1", "text 2"), of("text").stream().map(m -> m.optString("text")).toList());
    assertEquals(0, of("line").size());
  }

  @Test
  public void afterALongPauseTheTextIsALineAndTheNextBeginsAnew() throws Exception {
    hear(1, QUIET);
    hear(2, LOUD);
    hear(9, QUIET);
    JSONObject line = last(of("line"));
    assertEquals("text 1", line.optString("text"));
    assertEquals(600, line.optInt("from"));
    assertEquals(3700, line.optInt("to"));
    hear(1, LOUD);
    hear(1, QUIET);
    assertEquals(2.1, seconds(1), 0);
  }

  @Test
  public void noRequestHoldsMoreThan25SecondsAndNothingIsLeftOut() throws Exception {
    hear(1, QUIET);
    for (int i = 0; i < 12; i++) {
      hear(4, LOUD);
      hear(1, QUIET);
    }
    tell("finish");
    for (int i = 0; i < asked.size(); i++) assertTrue(seconds(i) <= 25);
    List<JSONObject> lines = of("line");
    assertTrue(lines.size() >= 2);
    for (int i = 1; i < lines.size(); i++) assertTrue("only quiet lies between two lines", lines.get(i).optInt("from") - lines.get(i - 1).optInt("to") <= 300);
    assertTrue(last(lines).optInt("to") >= 60_000);
  }

  @Test
  public void whoTalksWithoutAPauseIsWrittenDownAllTheSame() throws Exception {
    hear(1, QUIET);
    hear(30, LOUD);
    assertTrue(asked.size() >= 2);
    tell("finish");
    assertEquals(31_000, last(of("line")).optInt("to"));
  }

  @Test
  public void askedForTheWordsItDoesntWaitForAPause() throws Exception {
    hear(1, QUIET);
    hear(1, LOUD);
    tell("finish");
    assertEquals(2000, last(of("line")).optInt("to"));
    assertEquals("it says that this was all", 2000, last(of("nothing")).optInt("to"));
    tell("finish");
    assertEquals("nothing was said since", 1, of("line").size());
    assertEquals(2, of("nothing").size());
  }

  /** Send is pressed as the window gets full: what goes out must hold the last words too. */
  @Test
  public void whatIsAskedForIsAllThereWhenItSaysSoAlsoOverTwoWindows() throws Exception {
    hear(1, QUIET);
    hear(11, LOUD);
    hear(1, QUIET);
    hear(11, LOUD);
    hear(1, QUIET);
    hear(3, LOUD);
    tell("finish");
    List<JSONObject> lines = of("line");
    assertEquals(600, lines.get(0).optInt("from"));
    assertEquals(28_000, last(lines).optInt("to"));
    assertEquals("nothing", last(said).optString("type"));
  }

  /** Loudness says nothing: a clatter is as loud as a voice, and a voice can be soft. */
  @Test
  public void onlyAVoiceIsSentHoweverLoudTheRestIs() throws Exception {
    hear(3, LOUD, false);
    assertEquals(0, asked.size());
    assertEquals(2900, last(of("quiet")).optInt("to"));
    hear(1, QUIET, true);
    hear(0.7, LOUD, false);
    assertEquals("the noise behind it is a pause", 1, asked.size());
  }

  @Test
  public void whoeverWaitsGetsTheWordsSooner() throws Exception {
    hear(1, QUIET);
    hear(0.5, LOUD);
    tell("hurry");
    hear(1.5, LOUD);
    assertEquals(1, asked.size());
    hear(3, LOUD);
    assertEquals("once", 1, asked.size());
  }

  @Test
  public void aRequestThatBreaksIsMadeAgainThenTheConnectionEndsAndWhatIsWrittenStays() throws Exception {
    hear(1, QUIET);
    hear(2, LOUD);
    hear(1, QUIET);
    answer = n -> {
      if (n == 2) throw new IOException("reset");
      return "text " + n;
    };
    hear(2, LOUD);
    hear(1, QUIET);
    assertEquals("the second try got through", "text 3", last(of("text")).optString("text"));
    answer = n -> {
      throw new IOException("reset");
    };
    int to = last(of("text")).optInt("to");
    hear(2, LOUD);
    hear(0.7, QUIET);
    until("the end", () -> !ended.isEmpty());
    assertEquals(to, last(of("line")).optInt("to"));
    assertEquals(List.of("reset"), ended);
    assertFalse(p.open());
  }

  @Test
  public void whileTheCreditIsSetAsideItIsAskedAgainAndTheConnectionStays() throws Exception {
    answer = n -> {
      if (n < 3) throw new OpenRouter.Busy(402, "in flight", 5000);
      return "text " + n;
    };
    hear(1, QUIET);
    hear(2, LOUD);
    hear(1, QUIET);
    until("the text", () -> !of("text").isEmpty());
    assertEquals("text 3", last(of("text")).optString("text"));
    assertTrue(p.open());
    assertEquals(List.of(), ended);
    assertEquals(0, of("error").size());
  }

  @Test
  public void aRequestWithoutAnAnswerIsGivenUp() throws Exception {
    answer = n -> {
      Thread.sleep(10_000);
      return "";
    };
    hear(1, QUIET);
    hear(2, LOUD);
    hear(0.7, QUIET);
    until("the end", () -> !of("error").isEmpty());
    assertEquals(2, asked.size());
    assertFalse("said before it is given up", of("late").isEmpty());
    assertEquals("provider_down", of("error").get(0).optString("code"));
    assertTrue(of("error").get(0).optBoolean("again"));
  }

  @Test
  public void aRefusalSaysWhyAndIsntTriedAgain() throws Exception {
    answer = n -> {
      throw new OpenRouter.Answered(402, "No credit");
    };
    hear(1, QUIET);
    hear(2, LOUD);
    hear(0.7, QUIET);
    until("the error", () -> !of("error").isEmpty());
    assertEquals(1, asked.size());
    assertEquals("service_no_credit", last(of("error")).optString("code"));
    assertFalse(last(of("error")).optBoolean("again", true));
    IOException no = assertThrows(IOException.class, () -> Pieces.open(null, () -> { throw new OpenRouter.KeyRefused(null); }, listener));
    assertEquals("key_refused", SpeechLine.refusal(no)[0]);
  }

  /** An error the service answered with is shown in its own words, not as a lost connection, which would send the user to check their network. */
  @Test
  public void whatAnAnswerSaysIsShownAsItIs() {
    assertEquals("No credit", DictationService.friendly(new OpenRouter.Answered(402, "No credit")));
    assertTrue(DictationService.friendly(new OpenRouter.KeyLimit()).contains("limit"));
    assertEquals("HTTP 402", Telemetry.error(new OpenRouter.Answered(402, "No credit")));
  }

  @Test
  public void itSaysHowLongItHasBeenQuietBehindTheWords() throws Exception {
    LiveSpeech speech = new LiveSpeech.InPieces();
    LiveSpeech.Out out = new Silent();
    answer = n -> "send it over";
    hear(1, QUIET);
    hear(2, LOUD);
    hear(0.7, QUIET);
    read(speech, out);
    assertEquals(700, speech.quietBehind());
    hear(1, QUIET);
    read(speech, out);
    assertTrue(speech.quietBehind() >= 1500);
    hear(1, LOUD);
    read(speech, out);
    long then = speech.quietBehind();
    hear(0.5, LOUD);
    read(speech, out);
    assertEquals("a sound: nobody knows yet", then, speech.quietBehind());
    hear(0.7, QUIET);
    read(speech, out);
    assertTrue("it was no word", speech.quietBehind() > then + 1500);
    assertEquals(0, new BigDecimal("0.002").compareTo(speech.price(0, 0)));
  }

  private void read(LiveSpeech speech, LiveSpeech.Out out) {
    synchronized (said) {
      for (JSONObject m : said) speech.message(m.toString(), out);
      said.clear();
    }
  }

  private static class Silent implements LiveSpeech.Out {
    public void partial(String text, String lang, String voice, String tr) {}

    public void line(LiveSpeech.Line line) {}

    public void moreTranslation(String text, String voice) {}

    public void nothing() {}

    public void late(String detail) {}

    public void done(long ms) {}

    public void problem(String code, String detail, boolean again) {
      throw new AssertionError(code + " " + detail);
    }

    public void credits(long left, boolean low) {}
  }

  @Test
  public void wordsItHadStayWhenALongerRequestBringsNone() throws Exception {
    answer = n -> List.of("hello there", "", "and more").get(n - 1);
    hear(1, QUIET);
    hear(2, LOUD);
    hear(1, QUIET);
    hear(2, LOUD);
    hear(1, QUIET);
    JSONObject line = last(of("line"));
    assertEquals("hello there", line.getString("text"));
    assertEquals(600, line.getInt("from"));
    assertEquals(3700, line.getInt("to"));
    assertEquals("the rest is asked for alone", "and more", last(of("text")).getString("text"));
    assertEquals(3, seconds(2), 0);
    assertEquals("each request is paid", 3, of("text").size() + of("cost").size());
  }

  // ------------------------------------------------------------------ through the line of a recording

  @Test
  public void aBreakInTheMiddleLosesNothingAndRepeatsNothing() throws Exception {
    long[] retry = SpeechLine.RETRY_MS;
    SpeechLine.RETRY_MS = new long[] {10};
    List<Object> events = Collections.synchronizedList(new ArrayList<>());
    boolean[] broken = {false};
    int[] requests = {0};
    BigDecimal[] used = {BigDecimal.ZERO};
    Pieces[] now = {null};
    SpeechLine line =
        new SpeechLine(
            new SpeechLine.Service() {
              public LiveSpeech speech() {
                return new LiveSpeech.InPieces();
              }

              public String url() {
                return "";
              }

              public Map<String, String> headers() {
                return Map.of();
              }

              @Override
              public void used(String service, BigDecimal dollars) {
                used[0] = used[0].add(dollars);
              }
            },
            new SpeechLine.Events() {
              public void partial(String text, String lang, String voice, String tr) {}

              public void line(LiveSpeech.Line l) {
                events.add(l);
              }

              public void moreTranslation(String text, String voice) {}

              public void nothing() {}

              public void state(SpeechLine.State state, String code, String detail) {}

              public void late(String code, String detail) {}

              public void back(boolean again) {}

              public void lost(long fromMs, long toMs) {
                events.add("lost");
              }

              public void credits(long left, boolean low) {}

              public void drained(boolean complete) {
                events.add("drained " + complete);
              }

              public void log(String l) {}
            },
            (u, h, l, ms) ->
                now[0] =
                    Pieces.open(
                        (pcm, control) -> {
                          if (broken[0]) throw new IOException("no network");
                          return new Pieces.Answer("" + ++requests[0], new BigDecimal("0.001"));
                        },
                        () -> {
                          if (broken[0]) throw new IOException("no network");
                        },
                        l));
    try {
      line.start();
      until("open", () -> line.state() == SpeechLine.State.OPEN);
      speak(line, 1, QUIET);
      speak(line, 3, LOUD);
      speak(line, 9, QUIET);
      until("the first line", () -> !events.isEmpty());
      LiveSpeech.Line first = (LiveSpeech.Line) events.get(0);
      broken[0] = true;
      speak(line, 3, LOUD);
      speak(line, 1, QUIET);
      until("broken", () -> line.state() == SpeechLine.State.RETRYING);
      speak(line, 2, LOUD);
      broken[0] = false;
      until("open again", () -> line.state() == SpeechLine.State.OPEN);
      speak(line, 1, QUIET);
      line.drain();
      until("the end", () -> events.contains("drained true"));
      List<LiveSpeech.Line> lines = events.stream().filter(e -> e instanceof LiveSpeech.Line).map(e -> (LiveSpeech.Line) e).toList();
      assertEquals(2, lines.size());
      LiveSpeech.Line second = lines.get(1);
      assertTrue(second.toString(), second.startMs() > first.endMs() && second.startMs() <= 13_000 && second.endMs() >= 19_000);
      assertFalse(events.contains("lost"));
      assertEquals("what the requests cost", 0, new BigDecimal("0.001").multiply(BigDecimal.valueOf(requests[0])).compareTo(used[0]));
    } finally {
      line.close();
      SpeechLine.RETRY_MS = retry;
    }
  }

  /** A line at a service in pieces that answers after ms. log: the lines it brings. */
  private static SpeechLine line(List<String> log, long ms) {
    return new SpeechLine(
        new SpeechLine.Service() {
          public LiveSpeech speech() {
            return new LiveSpeech.InPieces();
          }

          public String url() {
            return "";
          }

          public Map<String, String> headers() {
            return Map.of();
          }
        },
        new SpeechLine.Events() {
          public void partial(String text, String lang, String voice, String tr) {}

          public void line(LiveSpeech.Line l) {
            log.add(l.text());
          }

          public void moreTranslation(String text, String voice) {}

          public void nothing() {}

          public void state(SpeechLine.State state, String code, String detail) {}

          public void late(String code, String detail) {}

          public void back(boolean again) {}

          public void lost(long fromMs, long toMs) {}

          public void credits(long left, boolean low) {}

          public void drained(boolean complete) {}

          public void log(String l) {}
        },
        (u, h, l, wait) ->
            Pieces.open(
                (pcm, control) -> {
                  Thread.sleep(ms);
                  return new Pieces.Answer("words", BigDecimal.ZERO);
                },
                () -> {},
                l));
  }

  @Test
  public void whenTheSoundStopsInAPieceItIsWrittenDownBeforeTheLineRests() throws Exception {
    long quiet = SpeechLine.QUIET_MS, idle = SpeechLine.IDLE_MS;
    SpeechLine.QUIET_MS = 400;
    SpeechLine.IDLE_MS = 100;
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    SpeechLine line = line(log, 1500);
    try {
      line.start();
      until("open", () -> line.state() == SpeechLine.State.OPEN);
      for (int i = 0; i < 30; i++) line.audio(frame(LOUD), Pieces.FRAME, true);
      until("the words", () -> log.contains("words"));
    } finally {
      line.close();
      SpeechLine.QUIET_MS = quiet;
      SpeechLine.IDLE_MS = idle;
    }
  }

  @Test
  public void aSoftVoiceKeepsTheLineFromRestingAndWakesIt() throws Exception {
    long quiet = SpeechLine.QUIET_MS;
    SpeechLine.QUIET_MS = 1000;
    SpeechLine line = line(new ArrayList<>(), 0);
    try {
      line.start();
      until("open", () -> line.state() == SpeechLine.State.OPEN);
      soft(line, 3, true);
      assertEquals(SpeechLine.State.OPEN, line.state());
      soft(line, 12, false);
      until("it rests", () -> line.state() == SpeechLine.State.CLOSED);
      soft(line, 0.3, true);
      until("awake", () -> line.state() == SpeechLine.State.OPEN);
    } finally {
      line.close();
      SpeechLine.QUIET_MS = quiet;
    }
  }

  private static void soft(SpeechLine line, double seconds, boolean voice) throws InterruptedException {
    for (int i = 0; i < seconds * 10; i++) {
      line.audio(frame(QUIET), Pieces.FRAME, voice);
      Thread.sleep(2);
    }
  }

  private static void speak(SpeechLine line, int seconds, int loud) throws InterruptedException {
    for (int i = 0; i < seconds * 10; i++) {
      line.audio(frame(loud), Pieces.FRAME, loud == LOUD);
      Thread.sleep(2);
    }
  }
}
