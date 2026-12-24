package app.driftdictation;

import static org.junit.Assert.*;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Two assistants: their settings, failures and reports kept apart. */
public class AssistantsTest {
  @Test
  public void theFirstKeepsItsSettingsAndTheSecondHasItsOwn() throws Exception {
    assertEquals("linkAddress", Assistants.key(0, Link.ADDRESS));
    assertEquals("a2.linkAddress", Assistants.key(1, Link.ADDRESS));
    assertEquals(0, Assistants.clamp(-3));
    assertEquals(1, Assistants.clamp(7));
    assertNotEquals(Assistants.color(0), Assistants.color(1));
    assertNotEquals(Assistants.bright(0), Assistants.bright(1));
    // Notes from before 3.7.0 went to the first.
    assertEquals(0, Assistants.of(new JSONObject()));
    assertEquals(1, Assistants.of(new JSONObject().put("assistant", 1)));
  }

  /** Each assistant's mark on the panel: never the same for both, whatever they're called. */
  @Test
  public void theTwoAssistantsNeverShareAMark() {
    assertArrayEquals(new String[] {"P", "W"}, Assistants.initials(new String[] {"Personal", "Work"}));
    assertArrayEquals(new String[] {"H", "U"}, Assistants.initials(new String[] {" home", "uptown"}));
    // Both start alike: two letters, then numbers.
    assertArrayEquals(new String[] {"Pe", "Pr"}, Assistants.initials(new String[] {"Personal", "Private"}));
    assertArrayEquals(new String[] {"1", "2"}, Assistants.initials(new String[] {"Work", "Workshop"}));
    assertArrayEquals(new String[] {"1", "2"}, Assistants.initials(new String[] {"", "Work"}));
    // A letter made of several characters stays whole.
    String[] emoji = Assistants.initials(new String[] {"🏠 Home", "💼 Work"});
    assertEquals("🏠", emoji[0]);
    assertEquals("💼", emoji[1]);
  }

  @Test
  public void aReportHoldsNoLineWithTheOtherAssistantsAddress() {
    String log =
        "2026-11-06T09:00:00.000+01:00 | link said | req abc123 | GET one.example/v1/ws | 101 | 900 ms\n"
            + "2026-11-06T09:00:01.000+01:00 | link file | req wrk001 | PUT two.example/v1/files/f1 | 502 | 300 ms\n"
            + "2026-11-06T09:00:03.000+01:00 | transcribe | POST openrouter.ai/api/v1/audio/transcriptions | 200 | 2100 ms\n";
    String first = Outbox.ownLines(log, List.of("two.example"));
    assertTrue(first.contains("req abc123"));
    assertTrue(first.contains("transcribe"));
    assertFalse(first.contains("two.example"));
    String second = Outbox.ownLines(log, List.of("one.example"));
    assertTrue(second.contains("req wrk001"));
    assertTrue(second.contains("transcribe"));
    assertFalse(second.contains("req abc123"));
  }

  @Test
  public void failuresGoToTheirAssistantAndTheRestToTheFirstThatTakesMessages() throws Exception {
    JSONArray list = new JSONArray();
    Outbox.addFailure(list, "chief:abc123", "chief", "Message, request abc123", "HTTP 502", 0, 1000);
    Outbox.addFailure(list, "chief:wrk001", "chief", "Message, request wrk001", "HTTP 502", 1, 1000);
    Outbox.addFailure(list, "recording:n1", "recording", "Recording", "timeout", Outbox.NONE, 1000);
    // Both take messages: each its own; the recording to the first.
    assertEquals(2, Outbox.forAssistant(list, 0, 0).length());
    assertEquals(1, Outbox.forAssistant(list, 1, 0).length());
    assertEquals("chief:wrk001", Outbox.forAssistant(list, 1, 0).getJSONObject(0).getString("key"));
    // Only the second takes messages: the recording goes there.
    assertEquals(1, Outbox.forAssistant(list, 0, 1).length());
    assertEquals(2, Outbox.forAssistant(list, 1, 1).length());
  }

  @org.junit.Test
  public void onlyWhoHadAnAssistantBeforeLinksIsToldItNeedsOne() {
    java.util.Map<String, String> saved = new java.util.HashMap<>();
    android.content.SharedPreferences prefs =
        (android.content.SharedPreferences)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {android.content.SharedPreferences.class},
                (proxy, m, args) -> m.getName().equals("getString") ? saved.getOrDefault((String) args[0], (String) args[1]) : null);
    org.junit.Assert.assertFalse("a new installation", Assistants.needsLink(prefs, 0));
    saved.put("chiefId", "chat");
    org.junit.Assert.assertTrue(Assistants.needsLink(prefs, 0));
    org.junit.Assert.assertFalse("it had only one", Assistants.needsLink(prefs, 1));
    saved.put(Assistants.key(1, "chiefId"), "chat2");
    org.junit.Assert.assertTrue(Assistants.needsLink(prefs, 1));
    saved.put(Assistants.key(0, Link.HOST), "example.org");
    org.junit.Assert.assertFalse("connected", Assistants.needsLink(prefs, 0));
  }
}
