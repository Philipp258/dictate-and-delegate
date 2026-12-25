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
    String t = new TalkText(f).translate("Guten Tag.", "de", "es", List.of("Hallo."));
    assertEquals("Buenos días.", t);
    JSONObject b = f.asked.get(0);
    assertEquals(TalkText.FAST, b.getString("model"));
    assertFalse("only the fast host, or it isn't fast", b.getJSONObject("provider").getBoolean("allow_fallbacks"));
    assertTrue(b.getJSONArray("messages").getJSONObject(1).getString("content").contains("<context>\nHallo.\n</context>\n<line>Guten Tag.</line>"));
    assertTrue("the cloud takes no more", b.getInt("max_tokens") <= 8192);
  }

  @Test
  public void theSecondModelStepsIn() throws Exception {
    Fake f = new Fake(null, "", "Buenos días.");
    String t = new TalkText(f).translate("Guten Tag.", "de", "es", List.of());
    assertEquals("Buenos días.", t);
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
}
