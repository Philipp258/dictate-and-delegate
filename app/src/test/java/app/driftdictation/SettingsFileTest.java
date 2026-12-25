package app.driftdictation;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The settings file, the same on Android and the Mac. */
public class SettingsFileTest {
  private static JSONObject prefs(Map<String, ?> stored) throws Exception {
    return new JSONObject(SettingsFile.write(stored, "4.1.0", 0)).getJSONObject("prefs");
  }

  private static String file(JSONObject prefs) throws Exception {
    return new JSONObject().put("app", "dictate-and-delegate").put("format", 1).put("prefs", prefs).toString();
  }

  @Test
  public void itHoldsTheValueInEffectAndNothingThatBelongsToThisPhone() throws Exception {
    Map<String, Object> stored = new HashMap<>();
    stored.put("hfVoiceWaitMs", 5000);
    stored.put("retainAudio", false);
    stored.put("bubbleMode", "always"); // Of an older version.
    for (String own : new String[] {"onboarded", "linkHost", "linkName", "assistantName", "a2.assistantName", "openrouterKey", "sessionId", "bubbleX", "historyRevision"}) stored.put(own, "x");
    JSONObject root = new JSONObject(SettingsFile.write(stored, "4.1.0", 0)), p = root.getJSONObject("prefs");
    assertEquals("dictate-and-delegate", root.getString("app"));
    assertEquals(1, root.getInt("format"));
    assertEquals("1970-01-01T00:00:00Z", root.getString("exported"));
    assertFalse(root.has("keys"));
    assertEquals(5000, p.getInt("hfVoiceWaitMs"));
    assertFalse(p.getBoolean("retainAudio"));
    assertEquals("never changed", "over", p.getString("hfSendWords"));
    assertEquals("never changed", "", p.getString("talkService"));
    for (String own : stored.keySet()) if (!List.of("hfVoiceWaitMs", "retainAudio").contains(own)) assertFalse(own, p.has(own));
  }

  @Test
  public void whatIsExportedComesBackTheSame() throws Exception {
    Map<String, Object> stored = new HashMap<>(Map.of("hfVoiceWaitMs", 700, "keyChooses", true, "retainAudio", false, "profileWords", "[\"Kubernetes\"]", "volumeStart", "down", "templates", "[{\"id\":\"t1\",\"name\":\"Flat\",\"text\":\"Hello\"}]"));
    SettingsFile.Read r = SettingsFile.read(SettingsFile.write(stored, "4.1.0", 0));
    assertEquals(List.of(), r.skipped());
    for (String k : stored.keySet()) if (!k.equals("templates")) assertEquals(k, stored.get(k), r.values().get(k));
    assertEquals("Hello", SettingsFile.templates(r.values().get("templates")).get(0).text());
    assertEquals("every setting", prefs(stored).length(), r.values().size());
  }

  @Test
  public void aFileOfTheMacIsTakenItsOwnSettingsPassedOverAndKeysLeftOut() throws Exception {
    JSONObject p = new JSONObject().put("hotkey", "Alt+Space").put("micDevice", "abc").put("hfGate", 3).put("chatMinutes", 9).put("hfVoice", "android").put("onboarded", false).put("hfVoiceWaitMs", "fast").put("bubbleOpacity", 5).put("model", "gone/model");
    // As the Mac wrote them before the shared format: no format, with keys.
    String old = new JSONObject().put("app", "dictate-and-delegate").put("version", "1.0.0").put("prefs", p).put("keys", new JSONObject().put("openrouterKey", "secret")).toString();
    SettingsFile.Read r = SettingsFile.read(old);
    assertEquals("the clock's minutes, of an older version, are nothing any more", Map.of("hfVoice", "android"), r.values());
    assertTrue("you may expect your keys", r.keys());
    assertEquals("only those this app has", java.util.Set.of("model", "hfVoiceWaitMs"), java.util.Set.copyOf(r.skipped()));
  }

  @Test
  public void templatesAndWordsAreAddedAndNothingYouWroteIsLost() throws Exception {
    Map<String, Object> mine = Map.of("profileWords", "[\"Kubernetes\",\"Ljubljana\"]", "templates", "[{\"id\":\"a\",\"name\":\"A\",\"text\":\"mine\"},{\"id\":\"b\",\"name\":\"B\",\"text\":\"old\"}]");
    JSONObject p = new JSONObject().put("profileWords", "[\"kubernetes\",\"Postgres\"]").put("templates", "[{\"id\":\"b\",\"name\":\"B\",\"text\":\"new\"},{\"id\":\"c\",\"name\":\"C\",\"text\":\"c\"}]");
    Map<String, Object> out = SettingsFile.merged(mine, SettingsFile.read(file(p)).values());
    assertEquals(new JSONArray(List.of("Kubernetes", "Ljubljana", "Postgres")).toString(), out.get("profileWords"));
    StringBuilder t = new StringBuilder();
    for (Templates.Template x : SettingsFile.templates(out.get("templates"))) t.append(x.id()).append(":").append(x.text()).append(" ");
    assertEquals("a:mine b:new c:c ", t.toString());
  }

  @Test
  public void aNameIsNeverThereTwiceAndTheSameFileAgainChangesNothing() throws Exception {
    Map<String, Object> mine = new HashMap<>(Map.of("templates", "[{\"id\":\"a\",\"name\":\"Flat\",\"text\":\"one\"}]", "profileAbout", "About me"));
    JSONObject p = new JSONObject().put("profileAbout", "").put("templates", "[{\"id\":\"x\",\"name\":\"Flat\",\"text\":\"one\"},{\"id\":\"y\",\"name\":\"flat\",\"text\":\"two\"},{\"id\":\"z\",\"name\":\"Flat\",\"text\":\"three\"},{\"name\":\"no id\"}]").put("someday", 1);
    SettingsFile.Read r = SettingsFile.read(file(p));
    assertEquals(List.of("templates"), r.skipped());
    assertEquals(List.of("someday"), r.unknown());
    for (int i = 0; i < 2; i++) {
      Map<String, Object> out = SettingsFile.merged(mine, r.values());
      assertFalse("your own text stays", out.containsKey("profileAbout"));
      StringBuilder t = new StringBuilder();
      for (Templates.Template x : SettingsFile.templates(out.get("templates"))) t.append(x.id()).append(":").append(x.name()).append(" ");
      assertEquals("a:Flat y:flat (2) z:Flat (3) ", t.toString());
      mine.putAll(out);
    }
  }

  /** The names go by the file, wherever it has been before. */
  @Test
  public void aNumberedNameThatComesBackDoesNotGetAnother() throws Exception {
    JSONObject p = new JSONObject().put("templates", "[{\"id\":\"b\",\"name\":\"X\",\"text\":\"1\"},{\"id\":\"a\",\"name\":\"X (2)\",\"text\":\"2\"},{\"id\":\"a\",\"name\":\"Y\",\"text\":\"3\"}]");
    Map<String, Object> out = SettingsFile.merged(Map.of("templates", "[{\"id\":\"a\",\"name\":\"X\",\"text\":\"0\"}]"), SettingsFile.read(file(p)).values());
    StringBuilder t = new StringBuilder();
    for (Templates.Template x : SettingsFile.templates(out.get("templates"))) t.append(x.id()).append(":").append(x.name()).append(":").append(x.text()).append(" ");
    assertEquals("a:X (2):2 b:X:1 ", t.toString());
    JSONObject types = new JSONObject().put("keyChooses", "true").put("hfVoiceWaitMs", "700").put("hfSendWords", 5).put("profileWords", new JSONArray());
    assertEquals(4, SettingsFile.read(file(types)).skipped().size());
  }

  /** Files the two apps really wrote, swapped (made-up values). */
  @Test
  public void aFileTheMacWroteIsTakenWhole() throws Exception {
    java.io.InputStream in = getClass().getResourceAsStream("/settings/mac.json");
    org.junit.Assume.assumeNotNull(in);
    SettingsFile.Read r = SettingsFile.read(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    assertEquals(List.of(), r.skipped());
    assertEquals("every name is known", List.of(), r.unknown());
    assertFalse(r.keys());
    assertTrue("all that both have", r.values().size() >= 14);
  }

  @Test
  public void anotherFileOrANewerOneIsRefused() throws Exception {
    for (String bad : new String[] {"", "hello", "[]", "{}", "{\"app\":\"other\",\"prefs\":{}}"})
      assertTrue(bad, assertThrows(IOException.class, () -> SettingsFile.read(bad)).getMessage().startsWith("This file isn't"));
    assertTrue(assertThrows(IOException.class, () -> SettingsFile.read("{\"app\":\"dictate-and-delegate\",\"format\":2,\"prefs\":{}}")).getMessage().contains("newer version"));
    assertTrue(assertThrows(IOException.class, () -> SettingsFile.read("{\"app\":\"dictate-and-delegate\",\"prefs\":5}")).getMessage().contains("damaged"));
    for (Object format : new Object[] {0, 1.5, "1", JSONObject.NULL}) assertTrue(assertThrows(IOException.class, () -> SettingsFile.read(new JSONObject().put("app", "dictate-and-delegate").put("format", format).put("prefs", new JSONObject()).toString())).getMessage().contains("damaged"));
    assertEquals("a broken list doesn't stop the rest", List.of("profileWords", "templates"), SettingsFile.read(file(new JSONObject().put("templates", "{}").put("profileWords", "no").put("chatMinutes", 4))).skipped());
  }
}
