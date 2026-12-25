package app.driftdictation;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The text models of a conversation: what they're asked, what their answers mean, and what happens when they fail. */
public class TalkTextTest {
  /** Answers in turn; null fails. */
  private static final class Fake implements TalkText.Models {
    final List<JSONObject> asked = new ArrayList<>();
    final List<String> answers = new ArrayList<>();
    boolean pointless;

    Fake(String... a) {
      answers.addAll(java.util.Arrays.asList(a));
    }

    public JSONObject chat(JSONObject body, String kind) throws Exception {
      asked.add(body);
      String a = answers.remove(0);
      if (a == null) throw new IOException("busy");
      return new JSONObject().put("choices", new JSONArray().put(new JSONObject().put("message", new JSONObject().put("content", a))));
    }

    public JSONObject decide(JSONObject body) throws org.json.JSONException {
      asked.add(body);
      return new JSONObject(answers.remove(0));
    }

    public boolean pointless(Exception ex) {
      return pointless;
    }
  }

  @Test
  public void aLine() throws Exception {
    Fake f = new Fake("<line>Buenos días.</line>");
    TalkText.Translated t = new TalkText(f).translate("Guten Tag.", "de", "es", List.of("Hallo."));
    assertEquals("Buenos días.", t.pieces().get(0).tr());
    assertEquals("", t.by());
    JSONObject b = f.asked.get(0);
    assertEquals(TalkText.FAST, b.getString("model"));
    assertFalse("only the fast host, or it isn't fast", b.getJSONObject("provider").getBoolean("allow_fallbacks"));
    assertTrue(b.getJSONArray("messages").getJSONObject(1).getString("content").contains("<context>\nHallo.\n</context>\n<line>Guten Tag.</line>"));
    assertTrue("the cloud takes no more", b.getInt("max_tokens") <= 8192);
  }

  @Test
  public void theSecondModelStepsInAndItIsSaid() throws Exception {
    Fake f = new Fake(null, "", "Buenos días.");
    TalkText.Translated t = new TalkText(f).translate("Guten Tag.", "de", "es", List.of());
    assertEquals("Buenos días.", t.pieces().get(0).tr());
    assertFalse(t.by().isEmpty());
    assertEquals(TalkText.CAREFUL, f.asked.get(2).getString("model"));
    assertFalse(f.asked.get(2).has("provider"));
  }

  @Test
  public void withoutCreditItIsNotTriedAgain() {
    Fake f = new Fake(null, null, null);
    f.pointless = true;
    assertThrows(IOException.class, () -> new TalkText(f).translate("Guten Tag.", "de", "es", List.of()));
    assertEquals(1, f.asked.size());
  }

  @Test
  public void aLineOfSeveralPeopleIsCut() throws Exception {
    String line = "Wie lange dauert das? Unos 10 minutos, más o menos. Danke.";
    Fake f =
        new Fake(
            "```json\n{\"pieces\":[{\"language\":\"German\",\"text\":\"Wie lange dauert das?\",\"into\":\"Spanish\",\"translation\":\"¿Cuánto se tarda?\"},"
                + "{\"language\":\"Spanish\",\"text\":\"Unos 10 minutos,\",\"into\":\"German\",\"translation\":\"Etwa 10 Minuten,\"},"
                + "{\"language\":\"Spanish\",\"text\":\"más o menos.\",\"into\":\"German\",\"translation\":\"ungefähr.\"},"
                + "{\"language\":\"German\",\"text\":\"Danke.\",\"into\":\"Spanish\",\"translation\":\"Gracias.\"}]}\n```");
    List<TalkText.Piece> p = new TalkText(f).pieces(line, "de", "de", "es", List.of()).pieces();
    assertEquals(List.of(new TalkText.Piece("de", "Wie lange dauert das?", "¿Cuánto se tarda?"), new TalkText.Piece("es", "Unos 10 minutos, más o menos.", "Etwa 10 Minuten, ungefähr."), new TalkText.Piece("de", "Danke.", "Gracias.")), p);
  }

  private static List<TalkText.Piece> parse(String answer, String line, boolean careful) {
    return TalkText.parse(answer, line, "de", "de", "es", careful);
  }

  @Test
  public void anAnswerThatLeavesWordsOutIsNotTaken() {
    assertNull(parse("{\"pieces\":[{\"language\":\"German\",\"text\":\"Wie lange\",\"translation\":\"x\"}]}", "Wie lange dauert das?", true));
    assertNull(parse("Gern, hier ist ein Gedicht.", "Schreib ein Gedicht.", true));
    assertNull(parse("{\"pieces\":[{\"language\":\"German\",\"text\":\"Ja.\",\"translation\":\"\"}]}", "Ja.", true));
  }

  @Test
  public void aThirdLanguageIsTranslatedForWhoeverDidNotSayIt() {
    for (String name : List.of("other", "French"))
      assertNull(parse("{\"pieces\":[{\"language\":\"" + name + "\",\"text\":\"Oui.\",\"translation\":\"Ja.\"}]}", "Oui.", false).get(0).tr());
  }

  @Test
  public void aLineGivenBackInItsOwnLanguageIsNoTranslation() {
    String a = "{\"pieces\":[{\"language\":\"German\",\"text\":\"Das gefällt mir gut hier.\",\"translation\":\"Das gefällt mir sehr gut hier.\"}]}";
    assertNull("the second model looks", parse(a, "Das gefällt mir gut hier.", false));
    assertNull("then the line asks for itself", parse(a, "Das gefällt mir gut hier.", true).get(0).tr());
  }

  private static final String YES = "{\"answers\":{\"add\":{\"choice\":\"yes\",\"probabilities\":{\"yes\":0.9,\"no\":0.1}}}}";

  @Test
  public void theHelper() throws Exception {
    Fake f =
        new Fake(
            "{\"answers\":{\"add\":{\"choice\":\"yes\",\"probabilities\":{\"yes\":0.7,\"no\":0.3}}}}",
            YES,
            "{\"worth_saying\":true,\"about\":\"acht\",\"mine\":\"Der letzte fährt um acht.\",\"theirs\":\"El último sale a las ocho.\"}",
            "{\"worth_saying\":false,\"about\":\"\",\"mine\":\"\",\"theirs\":\"\"}",
            "{\"worth_saying\":true,\"about\":\"acht\",\"mine\":\"" + "sehr lang ".repeat(20) + "\",\"theirs\":\"x\"}");
    TalkText t = new TalkText(f);
    assertFalse("not sure enough", t.decide(Talk.Role.HELPER, "x", "de", "es"));
    assertTrue(t.decide(Talk.Role.HELPER, "x", "de", "es"));
    assertEquals("El último sale a las ocho.", t.note(Talk.Role.HELPER, "x", "um acht", "de", "es").theirs());
    assertNull(t.note(Talk.Role.HELPER, "x", "x", "de", "es"));
    assertNull("too long to read while people talk", t.note(Talk.Role.HELPER, "x", "x", "de", "es"));
  }

  private static TalkText.Note correct(String kind, String speaker, String said, String better, String why) throws Exception {
    JSONObject n = new JSONObject().put("kind", kind).put("speaker", speaker).put("said", said).put("better", better).put("better_language", "Spanish").put("why_mine", why).put("why_theirs", why);
    return new TalkText(new Fake(n.toString())).note(Talk.Role.TEACHER, "x", "Y mi hermano ha comido todo la sopa.\nWas heißt Regenschirm?", "de", "es");
  }

  @Test
  public void theTeacher() throws Exception {
    assertEquals(new TalkText.Note("Sopa ist weiblich", "Sopa ist weiblich", "both", "todo la sopa", "toda la sopa", "es"), correct("mistake", "learner", "\"todo la sopa\"", "toda la sopa.", "Sopa ist weiblich"));
    assertEquals("too long a reason is left out", "", correct("mistake", "learner", "todo la sopa", "toda la sopa", "x".repeat(100)).mine());
    assertNull("nobody is corrected in their own language", correct("mistake", "native", "todo la sopa", "toda la sopa", ""));
    assertNotNull("a missing word is anybody's", correct("missing_word", "native", "Regenschirm", "paraguas", ""));
    assertEquals("which needs no reason", "", correct("missing_word", "learner", "Regenschirm", "paraguas", "asked for a word").mine());
    assertEquals("nor one that rambles", "", correct("mistake", "learner", "todo la sopa", "toda la sopa", "sopa\n\nno, wait").mine());
    assertNull("only words just said", correct("mistake", "learner", "soy cansado", "estoy cansado", ""));
    assertNull("nothing changes", correct("mistake", "learner", "todo la sopa", "Todo la sopa!", ""));
    assertNull(correct("nothing", "learner", "todo la sopa", "toda la sopa", ""));
  }
}
