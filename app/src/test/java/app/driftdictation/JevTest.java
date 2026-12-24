package app.driftdictation;

import static org.junit.Assert.*;

import java.math.BigDecimal;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class JevTest {
  final List<String> templates = List.of("Apartment application", "Weekly update");

  @Test
  public void theRequestOnlyAsksForTheTemplate() throws Exception {
    JSONObject all = Jev.body("Ada, use my weekly update", templates);
    assertEquals(Jev.MODEL, all.getString("model"));
    assertEquals("Ada, use my weekly update", all.getJSONObject("state").getString("dictation"));
    JSONObject q = all.getJSONObject("questions");
    // Nothing about refining by itself or who gets it: only which template it names.
    assertEquals(1, q.length());
    JSONObject options = q.getJSONObject("template").getJSONObject("criteria");
    assertEquals("choice", q.getJSONObject("template").getString("type"));
    assertEquals(3, options.length());
    assertEquals(Jev.TEMPLATE_NONE, options.getString("none"));
    assertTrue(options.getString("Weekly update").contains("\"Weekly update\""));
    // No templates: nothing to ask.
    assertEquals(0, Jev.body("x", List.of()).getJSONObject("questions").length());
  }

  @Test
  public void aWordThatOnlySoundsLikeOverIsAskedAbout() throws Exception {
    List<String> over = List.of("over");
    JSONObject or = Jev.turnBody("Did it work? Or", over, List.of(), new HandsFreeSession.Ending("Or", 300.0, null)).getJSONObject("questions");
    assertEquals(Jev.LAST_WORD, or.getJSONObject("last_word").getString("instructions"));
    // "over" itself: as before.
    assertFalse(Jev.turnBody("Did it work? Over", over, List.of(), new HandsFreeSession.Ending("Over", 300.0, null)).getJSONObject("questions").has("last_word"));
    assertTrue(Jev.misheard("Did it work? Or", over));
    assertFalse(Jev.misheard("Did it work? Over", over));
    assertFalse(Jev.misheard("Did it work?", over));
  }

  private static JSONObject turn(String choice, String lastWord) throws Exception {
    return new JSONObject("{\"answers\": {\"turn\": {\"type\": \"choice\", \"choice\": \"" + choice + "\", \"probabilities\": {\"" + choice + "\": 0.95}}" + lastWord + "}}");
  }

  @Test
  public void aFinishedQuestionWithTheirOwnOrIsNotSent() throws Exception {
    String own = ", \"last_word\": {\"choice\": \"own_word\", \"probabilities\": {\"send_word\": 0.2, \"own_word\": 0.8}}";
    String send = ", \"last_word\": {\"choice\": \"send_word\", \"probabilities\": {\"send_word\": 0.9, \"own_word\": 0.1}}";
    String unsure = ", \"last_word\": {\"choice\": \"send_word\", \"probabilities\": {\"send_word\": 0.6, \"own_word\": 0.4}}";
    double before = Jev.turnVerdict(turn("question", own)).send();
    assertTrue("the turn question alone would send it: " + before, before >= 0.6);
    assertEquals(0.2, Jev.misheardVerdict(turn("question", own)).send(), 1e-9);
    assertEquals("unfinished", Jev.misheardVerdict(turn("question", own)).choice());
    assertTrue(Jev.misheardVerdict(turn("question", send)).send() >= 0.6);
    assertEquals("question", Jev.misheardVerdict(turn("question", send)).choice());
    // Not sure, or no answer to it: not sent.
    assertEquals("unfinished", Jev.misheardVerdict(turn("question", unsure)).choice());
    for (double p : new double[] {0.6, 0.65, 0.69})
      assertTrue(Jev.misheardVerdict(turn("question", unsure.replace("0.6", String.valueOf(p)))).send() < HandsFreeSession.PHRASE_SEND_AT);
    assertEquals(0, Jev.misheardVerdict(turn("question", "")).send(), 1e-9);
  }

  @Test
  public void theTemplateIsReadAndUnknownsIgnored() throws Exception {
    JSONObject r =
        new JSONObject(
            "{\"answers\": {\"template\": {\"type\": \"choice\", \"choice\": \"Weekly update\", \"confidence\": 0.9},"
                + " \"chief\": {\"type\": \"noul\", \"noul\": 0.99}}, \"usage\": {\"cost\": 1.9404e-05}}");
    Jev.Answers a = Jev.parse(r, templates);
    assertEquals("Weekly update", a.template());
    assertEquals(0, new BigDecimal("0.000019404").compareTo(a.cost()));
    assertEquals("Weekly update", Jev.detail(a));

    // "none", a name the user doesn't have, a missing answer: no template.
    Jev.Answers b = Jev.parse(new JSONObject("{\"answers\": {\"template\": {\"choice\": \"Invoice\"}}}"), templates);
    assertEquals("", b.template());
    assertNull(b.cost());
    assertEquals("", Jev.detail(b));
    assertEquals("", Jev.parse(new JSONObject("{}"), templates).template());
  }
}
