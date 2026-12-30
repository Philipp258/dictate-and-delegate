package app.driftdictation;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The live services' protocols, with real answers to 36 s of made-up speech (German and Spanish, two voices); MAI's to 40 s of the AMI Meeting Corpus (CC BY 4.0). */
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
    JSONObject one = new JSONObject(new LiveSpeech.Soniox(null, null, List.of("de"), 1000, false).hello());
    assertFalse(one.getBoolean("enable_speaker_diarization"));
    assertEquals(List.of("de"), list(one.getJSONArray("language_hints")));
    for (JSONObject o : List.of(two, listen, same, written, one)) assertFalse("the key goes in the header, never in a message", o.has("api_key"));
  }

  private static List<Object> list(org.json.JSONArray a) throws org.json.JSONException {
    List<Object> out = new java.util.ArrayList<>();
    for (int i = 0; i < a.length(); i++) out.add(a.get(i));
    return out;
  }

  private final long[] clock = {0};

  private LiveSpeech.Mai mai() {
    return new LiveSpeech.Mai(() -> clock[0]);
  }

  private static String part(String type, String key, String text) {
    return new JSONObject(java.util.Map.of("type", type, key, text)).toString();
  }

  @Test
  public void maiRealAnswer() throws Exception {
    LiveSpeech.Mai s = mai();
    Heard h = new Heard();
    StringBuilder all = new StringBuilder();
    JSONArray a = answers("mai");
    long sent = 0;
    for (int i = 0; i < a.length(); i++) {
      JSONObject e = a.getJSONObject(i), m = e.getJSONObject("m");
      for (; sent < e.getLong("at"); sent += 100) {
        clock[0] = sent;
        s.audio(new byte[3200]);
        s.arrived(sent + 100);
      }
      clock[0] = e.getLong("at");
      all.append(m.optString("delta"));
      s.message(m.toString(), h);
    }
    int lines = h.lines.size();
    assertTrue("sentences are lines while it goes on: " + lines, lines >= 4);
    s.message(part("transcript-final", "text", all + " And its end."), h);
    assertFalse(s.finished());
    s.message("{\"type\":\"finish\"}", h);
    assertTrue(s.finished());
    StringBuilder said = new StringBuilder();
    long before = 0;
    for (LiveSpeech.Line l : h.lines) {
      said.append(' ').append(l.text());
      assertTrue(l.endMs() >= before && l.endMs() <= sent);
      before = l.endMs();
    }
    assertEquals("not a word lost or twice", (all + " And its end.").trim(), said.toString().trim());
    assertEquals(List.of(), h.problems);
  }

  @Test
  public void maiCutsAtSentencesAndPauses() {
    LiveSpeech.Mai s = mai();
    Heard h = new Heard();
    s.audio(new byte[3200]);
    s.message(part("transcript-delta", "delta", "It costs 3."), h);
    s.message(part("transcript-partial", "text", "50 euros. Is"), h);
    assertEquals("a number isn't an end", 0, h.lines.size());
    assertEquals("It costs 3.50 euros. Is", h.partials.get(0));
    s.message(part("transcript-delta", "delta", "50 euros."), h);
    s.message(part("transcript-partial", "text", " Is that much"), h);
    assertEquals("It costs 3.50 euros.", h.lines.get(0).text());
    assertEquals("Is that much", h.partials.get(1));
    s.message(part("transcript-delta", "delta", " Is that much"), h);
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals(1, h.lines.size());
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals("quiet ends a line without a full stop", "Is that much", h.lines.get(1).text());
  }

  @Test
  public void maiKnowsAboutHowFarItHasHeard() {
    LiveSpeech.Mai s = mai();
    Heard h = new Heard();
    // 20 s from before a break, sent at once: it hasn't heard them yet.
    for (int i = 0; i < 200; i++) s.audio(new byte[3200]);
    s.arrived(20_000);
    clock[0] = 1000;
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals(2000, h.done);
    clock[0] = 9000;
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals(19_000, h.done);
    // 5 s that are still on their way, however long that takes.
    for (int i = 0; i < 50; i++) s.audio(new byte[3200]);
    clock[0] = 60_000;
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals(19_000, h.done);
  }

  @Test
  public void maiSaysWhyItStops() {
    Heard h = new Heard();
    LiveSpeech.Mai s = mai();
    for (String e : new String[] {
      "{\"message\":\"Authentication failed. Check your credential.\",\"type\":\"authentication_error\"}",
      "{\"message\":\"No positive credit balance\",\"type\":\"whatever\"}",
      "{\"message\":\"Rate limit exceeded\",\"type\":\"rate_limit_exceeded\"}",
      "{\"message\":\"x\",\"type\":\"internal_server_error\"}",
      "{\"message\":\"x\",\"type\":\"invalid_request_error\"}",
      "\"just words\""
    }) s.message("{\"type\":\"error\",\"error\":" + e + "}", h);
    assertEquals(List.of("key_refused false", "vercel_no_credit false", "provider_down true", "provider_down true", "provider_refused false", "provider_down true"), h.problems);
    assertEquals("vercel_no_credit", s.refused(402, "HTTP 402"));
    assertEquals("vercel_budget", s.refused(402, "{\"type\":\"quota_for_entity_exceeded\"}"));
    assertEquals("vercel_unverified", s.refused(403, "{\"type\":\"customer_verification_required\"}"));
    assertNull(s.refused(401, ""));
    assertFalse("the key goes in the header, never in a message", s.hello().contains("auth"));
  }

  /** The first line after Send sends: the last words may not come in two. */
  @Test
  public void maisLastWordsAreOneLine() {
    LiveSpeech.Mai s = mai();
    Heard h = new Heard();
    s.message(part("transcript-partial", "text", "Yes. Do"), h);
    assertNull(s.finish());
    s.message(part("transcript-delta", "delta", "Yes."), h);
    s.message(part("transcript-partial", "text", " Do it."), h);
    s.message(part("transcript-delta", "delta", " Do it."), h);
    s.message(part("transcript-partial", "text", ""), h);
    assertEquals(0, h.lines.size());
    assertFalse("nothing looks finished yet", h.partials.contains(""));
    s.message(part("transcript-final", "text", "Yes. Do it."), h);
    assertEquals(1, h.lines.size());
    assertEquals("Yes. Do it.", h.lines.get(0).text());
  }

  @Test
  public void theLinkWithAKey() {
    assertEquals("vck_Ab1", CloudPages.vercelKey("dictate-delegate://key/vercel#vck_Ab1"));
    assertNull(CloudPages.vercelKey("dictate-delegate://key/vercel"));
    assertNull(CloudPages.vercelKey("dictate-delegate://host.example/#abc"));
  }

  // ------------------------------------------------------------------ Inworld: its documented messages

  private static String inworld(String transcript, boolean last, String times) {
    return "{\"result\":{\"transcription\":{\"transcript\":\"" + transcript + "\",\"isFinal\":" + last + ",\"wordTimestamps\":[" + times + "]}}}";
  }

  @Test
  public void inworldWritesLinesWithTheirTimes() throws Exception {
    LiveSpeech.Inworld s = new LiveSpeech.Inworld("de", List.of("over", "send it!", "so & so"));
    Heard h = new Heard();
    JSONObject asked = new JSONObject(s.hello()).getJSONObject("transcribeConfig");
    assertEquals("LINEAR16", asked.getString("audioEncoding"));
    assertEquals(16000, asked.getInt("sampleRateHertz"));
    assertEquals("de", asked.getString("language"));
    assertTrue(asked.getBoolean("includeWordTimestamps"));
    assertEquals("[\"over\",\"send it!\"]", asked.getJSONArray("prompts").toString());
    assertEquals("AQI=", new JSONObject(s.audio(new byte[] {1, 2})).getJSONObject("audioChunk").getString("content"));
    assertFalse(s.open());
    s.message("{\"result\":{\"speechStarted\":{\"startTimeMs\":0,\"confidence\":0}}}", h);
    assertTrue(s.open());
    s.message(inworld("Wir treffen", false, ""), h);
    s.message(inworld("Wir treffen uns", false, ""), h);
    assertEquals(List.of("Wir treffen", "Wir treffen uns"), h.partials);
    s.message(inworld("Wir treffen uns um acht.", true, "{\"word\":\"Wir\",\"startTimeMs\":120,\"endTimeMs\":300},{\"word\":\"acht.\",\"startTimeMs\":1500,\"endTimeMs\":1900}"), h);
    assertFalse(s.open());
    assertEquals(new LiveSpeech.Line("Wir treffen uns um acht.", "", "", null, 120, 1900), h.lines.get(0));
    assertEquals("", h.partials.get(2));
    s.message(inworld("", true, ""), h);
    assertEquals("asked to finish, there was nothing", 1, h.nothing);
    assertFalse(s.finished());
    s.message(inworld("Bis dann.", true, ""), h);
    assertFalse("its last words can still come", s.finished());
    s.message("{\"result\":{\"usage\":{\"transcribedAudioMs\":2400}}}", h);
    assertTrue(s.finished());
    assertEquals(-1, h.lines.get(1).endMs());
    assertEquals(List.of(), h.problems);
  }

  @Test
  public void inworldSaysWhyItStops() {
    Heard h = new Heard();
    for (String e : new String[] {"3,\"message\":\"invalid transcribe config\"", "16,\"message\":\"x\"", "8,\"message\":\"Too many streams\"", "8,\"message\":\"Out of credits\"", "14,\"message\":\"unavailable\"", "402,\"message\":\"x\"", "502,\"message\":\"x\""})
      new LiveSpeech.Inworld("de", List.of()).message("{\"error\":{\"code\":" + e + "}}", h);
    assertEquals(List.of("provider_refused false", "key_refused false", "provider_down true", "service_no_credit false", "provider_down true", "service_no_credit false", "provider_down true"), h.problems);
  }
}
