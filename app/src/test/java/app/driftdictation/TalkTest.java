package app.driftdictation;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The conversation: docs/translator-cases.json, which the Mac's tests run too, and a real answer of each service. */
public class TalkTest {
  static final class Recorder implements Talk.Out {
    long now;
    int changes;
    final List<Object[]> read = new ArrayList<>();
    final List<String> translate = new ArrayList<>(), log = new ArrayList<>();
    final List<Long> asked = new ArrayList<>(), finish = new ArrayList<>();
    Talk.Reading reading;
    long readingFrom;

    public void changed(boolean words) {
      changes++;
    }

    public void translate(int id, String text, String from, String to, List<String> before) {
      translate.add(text + "|" + from + "|" + to);
    }

    public void ask() {
      asked.add(now);
    }

    public void read(Talk.Reading r) {
      reading = r;
      readingFrom = now;
      read.add(new Object[] {r.text, r.lang, now, -1L});
    }

    public void stopReading() {
      read.get(read.size() - 1)[3] = now;
      reading = null;
    }

    public void finish() {
      finish.add(now);
    }

    public void log(String line) {
      log.add(line);
    }
  }

  @Test
  public void casesSharedWithTheMac() throws Exception {
    JSONArray cases = new JSONObject(new String(Files.readAllBytes(new File("../docs/translator-cases.json").toPath()), java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("cases");
    List<String> wrong = new ArrayList<>();
    for (int i = 0; i < cases.length(); i++) {
      JSONObject c = cases.getJSONObject(i);
      try {
        run(c);
      } catch (AssertionError | RuntimeException ex) {
        wrong.add(c.getString("name") + "\n    " + ex);
      }
    }
    assertTrue(String.join("\n", wrong), wrong.isEmpty());
    assertTrue(cases.length() > 20);
  }

  private static void run(JSONObject c) throws Exception {
    JSONObject k = c.has("config") ? c.getJSONObject("config") : new JSONObject();
    Recorder out = new Recorder();
    Talk talk =
        new Talk(
            new Talk.Config(k.optBoolean("listen"), k.optString("mine", "de"), k.optString("theirs", "es"), Talk.Role.valueOf(k.optString("role", "NONE")), k.optBoolean("aloud"), k.optLong("silenceMs", 2000)),
            out);
    long readMs = k.optLong("readMs", 1000);
    JSONArray events = c.getJSONArray("events");
    long loud = 0;
    int next = 0;
    for (long now = 0; now <= c.getLong("until"); now += 20) {
      out.now = now;
      for (; next < events.length() && events.getJSONObject(next).getLong("at") <= now; next++) {
        JSONObject e = events.getJSONObject(next);
        switch (e.getString("t")) {
          case "sound" -> loud = now + e.getLong("ms");
          case "partial" -> talk.partial(now, e.getString("text"), e.getString("lang"), e.getString("voice"), e.getString("tr"));
          case "line" -> talk.line(now, e.getString("text"), e.getString("lang"), e.getString("voice"), e.has("tr") ? e.getString("tr") : null, null, e.optLong("start", -1), e.optLong("end", -1));
          case "nothing" -> talk.nothing(now);
          case "moreTranslation" -> talk.moreTranslation(now, e.getString("text"), e.getString("voice"));
          case "translated" -> talk.translated(now, line(talk, e.getInt("line")), e.getString("text"));
          case "notTranslated" -> talk.notTranslated(now, line(talk, e.getInt("line")), e.optBoolean("missing"));
          case "note" -> talk.note(now, line(talk, e.getInt("after")), e.getString("mine"), e.getString("theirs"), e.getString("forWhom"));
          case "offline" -> talk.online(now, false);
          case "online" -> talk.online(now, true);
          case "pause" -> talk.paused(now, true);
          case "resume" -> talk.paused(now, false);
          case "mute" -> talk.muted(true);
          case "unmute" -> talk.muted(false);
          case "end" -> talk.end(now);
          default -> throw new IllegalArgumentException(e.getString("t"));
        }
      }
      talk.frame(now, now < loud);
      if (now % 100 == 0) talk.tick(now);
      if (out.reading != null && now - out.readingFrom >= readMs) {
        Talk.Reading r = out.reading;
        out.reading = null;
        talk.readingDone(now, r);
      }
    }
    check(c.getJSONObject("expect"), talk, out);
  }

  /** The id of the nth line, counted from 1. */
  private static int line(Talk talk, int n) {
    for (Talk.Item i : talk.items()) if (i.kind == Talk.Kind.LINE && --n == 0) return i.id;
    throw new IllegalArgumentException("no such line");
  }

  private static void check(JSONObject want, Talk talk, Recorder out) throws Exception {
    List<String> got = new ArrayList<>(), cuts = new ArrayList<>(), translations = new ArrayList<>();
    Map<Integer, Integer> at = new HashMap<>();
    for (Talk.Item i : talk.items()) {
      if (i.kind == Talk.Kind.NOTE) got.add("note: " + i.mine);
      if (i.kind != Talk.Kind.LINE) continue;
      if (i.cut != Talk.Cut.NONE) cuts.add(i.text + "|" + i.cut);
      if (i.tr != null && !i.tr.isEmpty()) translations.add(i.tr);
      String text = i.text + (i.reaction ? " (reaction)" : "") + (i.failed ? " (failed)" : "");
      Integer b = at.get(i.bubble);
      if (b == null) {
        at.put(i.bubble, got.size());
        got.add(i.who + ": " + text);
      } else got.set(b, got.get(b) + " / " + text);
    }
    if (want.has("bubbles")) {
      List<String> bubbles = new ArrayList<>();
      for (Object o : list(want.getJSONArray("bubbles"))) {
        JSONObject b = (JSONObject) o;
        if (b.has("note")) {
          bubbles.add("note: " + b.getString("note"));
          continue;
        }
        List<String> texts = new ArrayList<>();
        for (Object t : list(b.getJSONArray("texts")))
          texts.add(t + (b.has("reactions") && list(b.getJSONArray("reactions")).contains(t) ? " (reaction)" : "") + (b.has("failed") && list(b.getJSONArray("failed")).contains(t) ? " (failed)" : ""));
        bubbles.add(b.getString("who") + ": " + String.join(" / ", texts));
      }
      assertEquals(bubbles, got);
    }
    if (want.has("cuts")) assertEquals(pairs(want.getJSONArray("cuts")), cuts);
    if (want.has("translate")) assertEquals(pairs(want.getJSONArray("translate")), out.translate);
    if (want.has("translations")) assertEquals(list(want.getJSONArray("translations")), translations);
    if (want.has("open")) assertEquals("a turn is open", want.getBoolean("open"), talk.snapshot().open() != 0);
    if (want.has("asked")) times("asked", want.getJSONArray("asked"), out.asked);
    if (want.has("finish")) times("finish", want.getJSONArray("finish"), out.finish);
    if (want.has("read")) {
      JSONArray r = want.getJSONArray("read");
      List<String> a = new ArrayList<>(), b = new ArrayList<>();
      for (Object o : list(r)) a.add(((JSONObject) o).getString("text") + "|" + ((JSONObject) o).getString("lang"));
      for (Object[] o : out.read) b.add(o[0] + "|" + o[1]);
      assertEquals(a, b);
      for (int i = 0; i < r.length(); i++) {
        JSONObject o = r.getJSONObject(i);
        assertEquals("read at: " + o, o.getLong("at"), (long) out.read.get(i)[2], 200);
        assertEquals("stopped: " + o, o.optLong("stopped", -1), (long) out.read.get(i)[3], 200);
      }
    }
  }

  static List<Object> list(JSONArray a) throws org.json.JSONException {
    List<Object> out = new ArrayList<>();
    for (int i = 0; i < a.length(); i++) out.add(a.get(i));
    return out;
  }

  private static List<String> pairs(JSONArray a) throws Exception {
    List<String> out = new ArrayList<>();
    for (Object o : list(a)) {
      List<String> p = new ArrayList<>();
      for (Object x : list((JSONArray) o)) p.add(String.valueOf(x));
      out.add(String.join("|", p));
    }
    return out;
  }

  private static void times(String what, JSONArray want, List<Long> got) throws Exception {
    assertEquals(what + " " + got, want.length(), got.size());
    for (int i = 0; i < got.size(); i++) assertEquals(what, want.getLong(i), got.get(i), 200);
  }

  /** Soniox's real answer through the whole conversation: who said what, as bubbles. */
  @Test
  public void aRealConversation() throws Exception {
    Recorder out = new Recorder();
    Talk t = new Talk(new Talk.Config(false, "de", "es", Talk.Role.NONE, false, 2000), out);
    LiveSpeech s = new LiveSpeech.Soniox("de", "es", 2000);
    JSONArray a = LiveSpeechTest.answers("soniox");
    long[] at = {0};
    LiveSpeechTest.Heard heard =
        new LiveSpeechTest.Heard() {
          @Override
          public void partial(String text, String lang, String voice, String tr) {
            t.partial(at[0], text, lang, voice, tr);
          }

          @Override
          public void line(LiveSpeech.Line l) {
            t.line(at[0], l.text(), l.lang(), l.voice(), l.tr(), null, l.startMs(), l.endMs());
          }

          @Override
          public void moreTranslation(String text, String voice) {
            t.moreTranslation(at[0], text, voice);
          }

          @Override
          public void nothing() {
            t.nothing(at[0]);
          }
        };
    int next = 0;
    for (; at[0] < 40_000; at[0] += 20) {
      for (; next < a.length() && a.getJSONArray(next).getLong(0) <= at[0]; next++) s.message(a.getJSONArray(next).getJSONObject(1).toString(), heard);
      t.frame(at[0], at[0] > 500 && at[0] < 33_000);
      if (at[0] % 100 == 0) t.tick(at[0]);
    }
    List<String> got = new ArrayList<>();
    int bubble = -1;
    for (Talk.Item i : t.items()) {
      if (i.bubble != bubble) got.add(i.who + ":");
      bubble = i.bubble;
      got.set(got.size() - 1, got.get(got.size() - 1) + " " + i.text + (i.reaction ? "*" : ""));
      assertFalse(i.failed);
    }
    assertEquals(
        List.of(
            "ME: Guten Tag. Ich suche den Bahnhof. Können Sie mir sagen, wie ich dorthin komme?",
            "THEM: Sí, claro. Siga esta calle hasta el puente y después gire a la izquierda.",
            "ME: Wie lange dauert das zu Fuß?",
            "THEM: Unos 10 minutos, más o menos.",
            "ME: Und fährt heute noch ein Zug nach Valencia? Ich habe meinen Koffer schon dabei. Und eigentlich möchte ich noch heute ankommen. Okay.* Danke.",
            "THEM: El último tren sale a las 9 y media, así que tiene tiempo de sobra."),
        got);
  }

  @Test
  public void wordsAndReactions() {
    assertEquals(List.of("d'accord", "ça", "va"), Talk.words("D’accord, ça va!"));
    assertEquals(1, Talk.realWords("Y a la casa".substring(0, 6)));
    assertEquals(3, Talk.realWords("我想去车站"));
    assertTrue(Talk.isReaction("Sí, claro."));
    assertTrue(Talk.isReaction("Mhm."));
    assertFalse(Talk.isReaction("No."));
    assertFalse(Talk.isReaction("Sí, a las nueve."));
    assertFalse(Talk.isReaction(""));
  }

  @Test
  public void savedAndReadBack() throws Exception {
    Recorder out = new Recorder();
    Talk t = new Talk(new Talk.Config(false, "de", "es", Talk.Role.HELPER, false, 2000), out);
    t.greeting(1, "Hallo.", "Hola.");
    t.line(2, "Guten Tag.", "de", "1.1", "Buenos días.", null, 0, 900);
    t.line(3, "Hola, ¿qué tal?", "es", "1.2", null, null, 1000, 1900);
    t.gap(10, 20, 5);
    t.note(30, 3, "Sie duzt dich.", "Te tutea.", "mine");
    JSONObject o = new JSONObject(Talk.json(t.config(), t.items()).toString());
    List<Talk.Item> back = Talk.items(o);
    assertEquals(5, back.size());
    assertEquals(Talk.Kind.GREETING, back.get(0).kind);
    assertEquals("Buenos días.", back.get(1).tr);
    assertEquals(Talk.Who.THEM, back.get(2).who);
    assertTrue("a translation that never came is a failed one", back.get(2).failed);
    assertEquals(5, back.get(3).lostMs);
    assertEquals("Sie duzt dich.", back.get(4).mine);
    assertEquals("de", Talk.config(o).mine());
    assertEquals(Talk.Role.HELPER, Talk.config(o).role());
  }

  @Test
  public void theQuestionKnowsWhoWhatIsNewAndTheNotesThereAre() {
    Recorder out = new Recorder();
    Talk t = new Talk(new Talk.Config(false, "de", "es", Talk.Role.TEACHER, false, 2000), out);
    t.line(1, "Ayer yo cocino una sopa.", "es", "1", "x", null, 0, 1);
    assertTrue(t.question().recent().endsWith("NEW:\n[Person B, in Spanish] Ayer yo cocino una sopa."));
    t.partial(2, "Y mi hermano", "es", "1", "");
    t.note(3, 1, "gestern: Vergangenheit", "", "both", "cocino", "cociné", "es"); // Held back: someone is speaking.
    t.partial(4, "", "", "", "");
    t.line(5, "Und du?", "de", "2", "¿Y tú?", null, 1, 2);
    Talk.Question q = t.question();
    assertTrue(q.recent(), q.recent().contains("[Assistant] cocino → cociné gestern: Vergangenheit"));
    assertTrue(q.recent(), q.recent().endsWith("NEW:\n[Person A, in German] Und du?"));
    assertEquals("Und du?", q.fresh().trim());
    t.askAgain();
    assertEquals("unanswered, it's new again", q.fresh(), t.question().fresh());
    int n = t.items().size();
    t.note(6, 1, "", "", "both", "yo cocino", "yo cociné", "es");
    assertEquals("the same thing isn't said twice", n, t.items().size());
    assertEquals("cociné", Talk.items(json(t)).get(1).better);
  }

  private static JSONObject json(Talk t) {
    try {
      return new JSONObject(Talk.json(t.config(), t.items()).toString());
    } catch (org.json.JSONException ex) {
      throw new AssertionError(ex);
    }
  }
}
