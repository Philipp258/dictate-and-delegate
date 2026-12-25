package app.driftdictation;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** A whole conversation against a fake live service and fake text models. */
public class TalkSessionTest {
  private SpeechLineTest.Server server;
  private TalkSession session;
  private volatile String refuseText;
  private final List<String> log = new CopyOnWriteArrayList<>(), read = new CopyOnWriteArrayList<>();
  private volatile boolean ended;
  private final long[] retry = SpeechLine.RETRY_MS;

  @Before
  public void start() throws Exception {
    SpeechLine.RETRY_MS = new long[] {50, 100};
    server = new SpeechLineTest.Server();
  }

  @After
  public void stop() throws Exception {
    if (session != null) session.endNow();
    SpeechLine.RETRY_MS = retry;
    server.close();
  }

  private final TalkText.Models models =
      new TalkText.Models() {
        public JSONObject chat(JSONObject body, String kind) throws Exception {
          if (refuseText != null) throw new IOException(refuseText);
          String system = body.getJSONArray("messages").getJSONObject(0).getString("content"), user = body.getJSONArray("messages").getJSONObject(1).getString("content");
          String line = user.replaceAll("(?s).*<line>(.*)</line>.*", "$1");
          String a =
              kind.equals("notes")
                  ? "{\"worth_saying\":true,\"about\":\"\",\"mine\":\"Hinweis\",\"theirs\":\"Nota\"}"
                  : !system.contains("pieces")
                      ? "T:" + line
                      : line.contains(" / ")
                          ? "{\"pieces\":[{\"language\":\"German\",\"text\":\"" + line.split(" / ")[0] + " /\",\"translation\":\"uno\"},{\"language\":\"Spanish\",\"text\":\"" + line.split(" / ")[1] + "\",\"translation\":\"zwei\"}]}"
                          : "{\"pieces\":[{\"language\":\"German\",\"text\":\"" + line + "\",\"translation\":\"uno\"}]}";
          return new JSONObject().put("choices", new JSONArray().put(new JSONObject().put("message", new JSONObject().put("content", a))));
        }

        public JSONObject decide(JSONObject body) throws Exception {
          return new JSONObject("{\"answers\":{\"add\":{\"probabilities\":{\"yes\":0.95}}}}");
        }

        public boolean pointless(Exception ex) {
          return true;
        }
      };

  private TalkSession session(boolean soniox, boolean text, Talk.Config config) {
    session =
        new TalkSession(
            config,
            soniox,
            new TalkSession.Parts() {
              public SpeechLine.Service service() {
                return new SpeechLine.Service() {
                  public LiveSpeech speech() {
                    return soniox ? new LiveSpeech.Soniox("de", "es", 1000) : new LiveSpeech.Scribe();
                  }

                  public String url() {
                    return "ws://127.0.0.1:" + server.port() + "/";
                  }

                  public Map<String, String> headers() {
                    return Map.of();
                  }
                };
              }

              public LiveTranscript.Opener opener() {
                return WebSocket::open;
              }

              public TalkText.Models models() {
                return text ? models : null;
              }

              public void read(Talk.Reading r, Runnable done) {
                read.add(r.text);
                done.run();
              }

              public void stopReading() {}

              public void changed(boolean words) {}

              public void ended() {
                ended = true;
              }

              public void log(String line) {
                log.add(line);
              }
            });
    session.start();
    return session;
  }

  private static Talk.Config config(Talk.Role role, boolean aloud) {
    return new Talk.Config(false, "de", "es", role, aloud, 1000);
  }

  private static void until(String what, BooleanSupplier ok) throws Exception {
    SpeechLineTest.until(what, ok);
  }

  private List<String> lines() {
    List<String> out = new ArrayList<>();
    for (Talk.Item i : session.items())
      if (i.kind == Talk.Kind.LINE) out.add(i.who + " " + i.text + " = " + i.tr + (i.failed ? " (failed)" : ""));
      else if (i.kind != Talk.Kind.GREETING) out.add(i.kind + (i.kind == Talk.Kind.NOTE ? " " + i.mine : ""));
    return out;
  }

  /** Sound as fast as real time would bring it, ten times over: quiet, or a hum. */
  private void sound(int ms, boolean voice) {
    byte[] b = new byte[640];
    for (int i = 0; i < b.length; i += 2) {
      int v = (int) ((voice ? 6000 : 20) * Math.sin(i / 10.0));
      b[i] = (byte) v;
      b[i + 1] = (byte) (v >> 8);
    }
    for (int k = 0; k < ms; k += 20) session.audio(b, b.length);
  }

  private static String token(String text, String lang, String voice, String tr) {
    String t = "{\"text\":\"" + text + "\",\"speaker\":\"" + voice + "\",\"language\":\"" + lang + "\",\"is_final\":true,\"start_ms\":0,\"end_ms\":900}";
    return tr == null ? t : t + ",{\"text\":\"" + tr + "\",\"speaker\":\"" + voice + "\",\"language\":\"xx\",\"translation_status\":\"translation\",\"is_final\":true}";
  }

  private static final String END = ",{\"text\":\"<end>\",\"is_final\":true}";

  @Test
  public void withSoniox() throws Exception {
    session(true, true, config(Talk.Role.HELPER, true));
    SpeechLineTest.Got a = server.connection(1);
    until("listening", () -> session.view().state() == TalkSession.State.LISTENING);
    sound(1000, true);
    a.say("{\"tokens\":[" + token("Guten Tag zusammen.", "de", "1", "Buenos días.") + END + "]}");
    a.say("{\"tokens\":[" + token("Hm hm.", "de", "1", null) + END + "]}");
    until("a line it left out is translated", () -> lines().contains("ME Hm hm. = T:Hm hm."));
    sound(1200, false);
    until("read aloud, then the note", () -> read.size() >= 3);
    assertEquals(List.of("Buenos días. T:Hm hm.", "Hinweis", "Nota"), read.subList(0, 3));
    assertTrue(lines().contains("NOTE Hinweis"));
    session.end();
    until("the end is asked for", () -> a.texts.contains(""));
    a.say("{\"tokens\":[" + token("Tschüss dann.", "de", "1", "Adiós.") + "],\"finished\":true}");
    until("ended", () -> ended);
    assertEquals("the last words are in", "ME Tschüss dann. = Adiós.", lines().get(lines().size() - 1));
  }

  @Test
  public void oneMissedAnswerIsMadeUpForAndTwoAreSaidUntilOneComes() throws Exception {
    session(true, true, config(Talk.Role.HELPER, false));
    SpeechLineTest.Got a = server.connection(1);
    until("listening", () -> session.view().state() == TalkSession.State.LISTENING);
    refuseText = "HTTP 502";
    sound(500, true);
    a.say("{\"tokens\":[" + token("Guten Tag zusammen.", "de", "1", "Buenos días.") + END + "]}");
    Thread.sleep(50);
    sound(2500, false);
    until("said after the second", () -> !session.view().notice().isEmpty());
    refuseText = null;
    sound(500, true);
    a.say("{\"tokens\":[" + token("Wie geht es euch?", "de", "1", "¿Cómo estáis?") + END + "]}");
    Thread.sleep(50);
    sound(2500, false);
    until("the note", () -> lines().contains("NOTE Hinweis"));
    until("and it's gone", () -> session.view().notice().isEmpty());
  }

  @Test
  public void onlyASonioxKey() throws Exception {
    session(true, false, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1);
    a.say("{\"tokens\":[" + token("Hm hm.", "de", "1", null) + END + "]}");
    until("a filler is shown as it is", () -> lines().contains("ME Hm hm. = "));
    a.say("{\"tokens\":[" + token("Das ist aber schön hier.", "de", "1", null) + END + "]}");
    until("said so", () -> lines().contains("ME Das ist aber schön hier. = null (failed)"));
  }

  @Test
  public void withScribeALineIsCutIntoPeople() throws Exception {
    session(false, true, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1, false);
    until("listening", () -> session.view().state() == TalkSession.State.LISTENING);
    a.say("{\"message_type\":\"committed_transcript_with_timestamps\",\"text\":\"Wie geht es / Muy bien\",\"language_code\":\"de\"}");
    until("two people", () -> lines().equals(List.of("ME Wie geht es / = uno", "THEM Muy bien = zwei")));
    refuseText = "HTTP 500";
    a.say("{\"message_type\":\"committed_transcript_with_timestamps\",\"text\":\"Noch etwas dazu\",\"language_code\":\"de\"}");
    until("kept, and said", () -> lines().contains("ME Noch etwas dazu = null (failed)"));
    refuseText = null;
    for (Talk.Item i : session.items()) if (i.failed) session.retry(i.id);
    until("tried again", () -> lines().contains("ME Noch etwas dazu = T:Noch etwas dazu"));
  }

  @Test
  public void scribesLastLineIsTheOneBeforeTheEmptyOne() throws Exception {
    session(false, true, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1, false);
    until("listening", () -> session.view().state() == TalkSession.State.LISTENING);
    session.end();
    until("asked twice, with quiet each time", () -> a.texts.stream().filter(t -> t.contains("\"commit\":true") && t.length() > 20_000).count() == 2);
    a.say("{\"message_type\":\"committed_transcript_with_timestamps\",\"text\":\"Erster Satz hier.\",\"language_code\":\"de\"}");
    Thread.sleep(200);
    assertFalse("more may come", ended);
    a.say("{\"message_type\":\"committed_transcript_with_timestamps\",\"text\":\"Zweiter Satz hier.\",\"language_code\":\"de\"}");
    a.say("{\"message_type\":\"committed_transcript_with_timestamps\",\"text\":\"\",\"language_code\":null}");
    until("ended", () -> ended);
    assertEquals(List.of("ME Erster Satz hier. = uno", "ME Zweiter Satz hier. = uno"), lines());
  }

  @Test
  public void aBreakAndAPause() throws Exception {
    session(true, true, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1);
    until("listening", () -> session.view().state() == TalkSession.State.LISTENING);
    sound(1000, true);
    a.socket.close();
    until("said so", () -> server.connections.size() == 2 || session.view().state() == TalkSession.State.RETRYING);
    SpeechLineTest.Got b = server.connection(2);
    until("heard again", () -> b.pieces.size() == 10);
    b.say("{\"tokens\":[" + token("Hallo zusammen hier.", "de", "1", "Hola.") + "]}");
    until("live", () -> session.view().talk().live() != null);
    session.pause();
    until("asked for the last words", () -> b.texts.contains(""));
    b.say("{\"tokens\":[],\"finished\":true}");
    until("the last words are in", () -> lines().contains("ME Hallo zusammen hier. = Hola."));
    assertEquals(TalkSession.State.PAUSED, session.view().state());
    session.resume();
    server.connection(3);
    until("listening again", () -> session.view().state() == TalkSession.State.LISTENING);
    assertFalse("a pause isn't a break", lines().contains("GAP"));
  }

  @Test
  public void refusedPausesAndSaysWhatToDo() throws Exception {
    String body = "{\"error\":{\"code\":\"no_credit\",\"message\":\"x\"}}";
    server.refuse = "HTTP/1.1 402 Payment Required\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
    session(true, true, config(Talk.Role.NONE, false));
    until("refused", () -> session.view().state() == TalkSession.State.REFUSED);
    assertEquals("no_credit", session.view().code());
    assertTrue(session.view().problem(), session.view().problem().contains("credits"));
    session.end();
    until("it can still be ended", () -> ended);
  }

  @Test
  public void hangingUpWithoutAConnection() throws Exception {
    session(true, true, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1);
    sound(500, true);
    until("sent", () -> a.pieces.size() == 5);
    server.refuse = "HTTP/1.1 503 Down\r\nContent-Length: 0\r\n\r\n";
    a.socket.close();
    until("away", () -> session.view().state() == TalkSession.State.RETRYING);
    session.end();
    Thread.sleep(300);
    assertFalse("it waits for the last words", ended);
    assertEquals(TalkSession.State.ENDING, session.view().state());
    session.endNow();
    until("unless told not to", () -> ended);
    assertFalse("nothing was lost", lines().contains("GAP"));
  }

  @Test
  public void endedWhilePausedWithoutAConnection() throws Exception {
    session(true, true, config(Talk.Role.NONE, false));
    SpeechLineTest.Got a = server.connection(1);
    sound(500, true);
    until("sent", () -> a.pieces.size() == 5);
    server.refuse = "HTTP/1.1 503 Down\r\nContent-Length: 0\r\n\r\n";
    a.socket.close();
    until("away", () -> session.view().state() == TalkSession.State.RETRYING);
    sound(3000, true);
    session.pause();
    until("paused", () -> session.view().state() == TalkSession.State.PAUSED);
    session.end();
    Thread.sleep(300);
    assertFalse("what was said before the pause isn't dropped", ended);
    assertEquals(TalkSession.State.ENDING, session.view().state());
    session.endNow();
    until("unless told not to", () -> ended);
    Talk.Item last = session.items().get(session.items().size() - 1);
    assertEquals(Talk.Kind.GAP, last.kind);
    assertEquals("and then it says what is missing", Talk.ENDED, last.why);
    assertTrue("about 3 s: " + last.lostMs, last.lostMs >= 2500 && last.lostMs <= 3500);
  }
}
