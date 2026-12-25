package app.driftdictation;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The live services' protocols, with real answers to 36 s of made-up speech (German and Spanish, two voices). */
public class LiveSpeechTest {
  static class Heard implements LiveSpeech.Out {
    final List<LiveSpeech.Line> lines = new ArrayList<>();
    final List<String> partials = new ArrayList<>(), problems = new ArrayList<>(), more = new ArrayList<>();
    int nothing;
    long done = -2, credits = -1;

    public void partial(String text, String lang, String voice, String tr) {
      partials.add(text);
    }

    public void line(LiveSpeech.Line line) {
      lines.add(line);
    }

    public void moreTranslation(String text, String voice) {
      more.add(text);
    }

    public void nothing() {
      nothing++;
    }

    public void done(long ms) {
      done = ms;
    }

    public void problem(String code, String detail, boolean again) {
      problems.add(code + " " + again);
    }

    public void credits(long left, boolean low) {
      credits = left;
    }
  }

  static JSONArray answers(String service) throws Exception {
    try (var in = LiveSpeechTest.class.getResourceAsStream("/live/" + service + ".json")) {
      return new JSONArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  public void scribeIsToldTheLanguageUnlessEachLinesIsWanted() {
    assertTrue(new LiveSpeech.Scribe("de").query().endsWith("&language_code=de"));
    assertFalse(new LiveSpeech.Scribe("").query().contains("language_code"));
  }

  @Test
  public void sonioxRealAnswer() throws Exception {
    LiveSpeech s = new LiveSpeech.Soniox("de", "es", 2000);
    Heard h = new Heard();
    JSONArray a = answers("soniox");
    for (int i = 0; i < a.length(); i++) s.message(a.getJSONArray(i).getJSONObject(1).toString(), h);
    assertTrue(s.finished());
    assertEquals(List.of(), h.problems);
    String all = "";
    long end = -1;
    for (LiveSpeech.Line l : h.lines) {
      all += l.text() + " ";
      assertTrue("in order", l.startMs() >= end && l.endMs() > l.startMs());
      end = l.endMs();
      assertNotNull(l.text(), l.tr());
    }
    for (String part : new String[] {"Bahnhof", "puente", "zu Fuß", "10 minutos", "Koffer", "ankommen", "Okay", "Danke", "último tren"}) assertTrue(part, all.contains(part));
    // Each piece has one voice, though the people follow quickly on each other.
    assertEquals("1", h.lines.get(0).voice());
    assertEquals("de", h.lines.get(0).lang());
    assertEquals("2", h.lines.get(2).voice());
    assertEquals("es", h.lines.get(2).lang());
    assertEquals("", h.partials.get(h.partials.size() - 1));
  }

  @Test
  public void scribeRealAnswer() throws Exception {
    LiveSpeech s = new LiveSpeech.Scribe("");
    Heard h = new Heard();
    JSONArray a = answers("scribe");
    for (int i = 0; i < a.length(); i++) s.message(a.getJSONArray(i).getJSONObject(1).toString(), h);
    assertEquals(List.of(), h.problems);
    String all = "";
    for (LiveSpeech.Line l : h.lines) {
      all += l.text() + " ";
      assertNull(l.tr());
      assertEquals("", l.voice());
    }
    for (String part : new String[] {"Bahnhof", "puente", "Koffer", "Danke", "último tren"}) assertTrue(part, all.contains(part));
  }

  private static String token(String text, String voice, boolean fin) {
    return "{\"text\":\"" + text + "\",\"speaker\":\"" + voice + "\",\"language\":\"de\",\"is_final\":" + fin + ",\"start_ms\":1,\"end_ms\":2}";
  }

  @Test
  public void sonioxCutsWhereTheVoiceChanges() {
    LiveSpeech s = new LiveSpeech.Soniox("de", "es", 2000);
    Heard h = new Heard();
    s.message("{\"tokens\":[" + token("Ich", "1", true) + "," + token(" gehe", "1", true) + "," + token(" jetzt", "2", true) + "," + token(" nach", "1", true) + "," + token(" Hause.", "1", true) + "]}", h);
    assertEquals("a stray word isn't a change", 0, h.lines.size());
    s.message("{\"tokens\":[" + token(" Warte", "2", true) + "," + token(" noch", "2", true) + "]}", h);
    assertEquals("finished without waiting for a pause", 1, h.lines.size());
    assertEquals("Ich gehe jetzt nach Hause.", h.lines.get(0).text());
    s.message("{\"tokens\":[" + token("<end>", "", true) + "]}", h);
    assertEquals("Warte noch", h.lines.get(1).text());
    s.message("{\"tokens\":[" + token("<fin>", "", true) + "]}", h);
    assertEquals(1, h.nothing);
  }

  @Test
  public void whatIsWorthAnotherTry() {
    LiveSpeech s = new LiveSpeech.Soniox("de", null, 2000);
    Heard h = new Heard();
    s.message("{\"error_code\":401,\"error_type\":\"unauthenticated\",\"error_message\":\"no\"}", h);
    s.message("{\"error_code\":402,\"error_message\":\"no\"}", h);
    s.message("{\"error_code\":408,\"error_message\":\"no\"}", h);
    s.message("{\"error_code\":503,\"error_message\":\"no\"}", h);
    s.message("{\"error_code\":400,\"error_message\":\"no\"}", h);
    s.message("{\"dd\":\"error\",\"code\":\"no_credit\",\"message\":\"Used up\"}", h);
    s.message("{\"dd\":\"error\",\"code\":\"idle\",\"message\":\"Quiet\"}", h);
    s.message("{\"dd\":\"credits\",\"left\":120,\"low\":true}", h);
    s.message("{\"dd\":\"something new\"}", h);
    s.message("no json", h);
    LiveSpeech.Scribe e = new LiveSpeech.Scribe("");
    e.message("{\"message_type\":\"error\",\"error\":{\"code\":401,\"message\":\"no\"}}", h);
    e.message("{\"message_type\":\"quota_exceeded\",\"error\":\"no\"}", h);
    e.message("{\"message_type\":\"transcriber_error\",\"error\":\"no\"}", h);
    assertEquals(
        List.of("key_refused false", "service_no_credit false", "provider_down true", "provider_down true", "provider_refused false", "no_credit false", "idle true", "not_understood true", "key_refused false", "service_no_credit false", "provider_down true"),
        h.problems);
    assertEquals(120, h.credits);
  }

  @Test
  public void whatSonioxIsAsked() throws Exception {
    JSONObject two = new JSONObject(new LiveSpeech.Soniox("de", "es", 2000).hello());
    assertEquals("two_way", two.getJSONObject("translation").getString("type"));
    assertTrue(two.getBoolean("enable_speaker_diarization"));
    assertEquals(List.of("de", "es"), list(two.getJSONArray("language_hints")));
    JSONObject listen = new JSONObject(new LiveSpeech.Soniox("de", null, 1000).hello());
    assertEquals("de", listen.getJSONObject("translation").getString("target_language"));
    assertFalse(listen.has("language_hints"));
    JSONObject same = new JSONObject(new LiveSpeech.Soniox("de", "de", 1000).hello());
    assertFalse(same.has("translation"));
    JSONObject written = new JSONObject(new LiveSpeech.Soniox(null, null, 1000).hello());
    assertFalse(written.has("translation"));
    assertTrue(written.getBoolean("enable_speaker_diarization"));
    for (JSONObject o : List.of(two, listen, same, written)) assertFalse("the key goes in the header, never in a message", o.has("api_key"));
  }

  private static List<Object> list(org.json.JSONArray a) throws org.json.JSONException {
    List<Object> out = new java.util.ArrayList<>();
    for (int i = 0; i < a.length(); i++) out.add(a.get(i));
    return out;
  }
}
