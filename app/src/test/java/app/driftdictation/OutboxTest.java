package app.driftdictation;

import static org.junit.Assert.*;

import java.time.ZoneId;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class OutboxTest {
  private static final long T = 1_793_460_000_000L; // 2026-10-31 16:20:00 in Berlin

  @Test
  public void whatWentAsDataLeavesTheReport() throws Exception {
    org.json.JSONArray list = new org.json.JSONArray();
    Outbox.addFailure(list, "recording:a", "recording", "x", "y", Outbox.NONE, 100);
    Outbox.addFailure(list, "chief:b", "chief", "x", "y", 0, 100);
    Outbox.addFailure(list, "chief:c", "chief", "x", "y", 1, 100); // The second assistant's: never part of the data.
    Outbox.addFailure(list, "asked:d", "asked", "x", "y", 0, 100); // You tapped Send report.
    Outbox.addFailure(list, "chief:e", "chief", "x", "y", 0, 300); // After the delivery.
    Outbox.addFailure(list, "recording:f", "recording", "x", "y", Outbox.NONE, 100); // Couldn't be written down as data.
    for (int i = 0; i < 5; i++) list.getJSONObject(i).put(Outbox.DATA, true);
    org.json.JSONArray left = Outbox.withoutDelivered(list, 200);
    java.util.List<String> keys = new java.util.ArrayList<>();
    for (int i = 0; i < left.length(); i++) keys.add(left.getJSONObject(i).getString("key"));
    assertEquals(java.util.List.of("chief:c", "asked:d", "chief:e", "recording:f"), keys);
  }

  @Test
  public void whatCantGoAsDataIsReported() throws Exception {
    org.json.JSONArray list = new org.json.JSONArray();
    Outbox.addFailure(list, "chief:a", "chief", "x", "y", 0, 100);
    list.getJSONObject(0).put(Outbox.DATA, true);
    assertEquals(0, Outbox.toReport(list, true).length());
    assertEquals(1, Outbox.toReport(list, false).length()); // Data isn't taken any more.
    Outbox.addFailure(list, "recording:b", "recording", "x", "y", Outbox.NONE, 100); // Full disk: not written down as data.
    org.json.JSONArray rest = Outbox.toReport(list, true);
    assertEquals(1, rest.length());
    assertEquals("recording:b", rest.getJSONObject(0).getString("key"));
    Outbox.addFailure(list, "asked:c", "asked", "x", "y", 0, 100);
    assertEquals(3, Outbox.toReport(list, true).length()); // You tapped Send report: all of it.
  }

  @Test
  public void triesComeFurtherApartUpToAQuarterHour() {
    assertEquals(0, Outbox.delayMs(0));
    assertEquals(15_000, Outbox.delayMs(1));
    assertEquals(30_000, Outbox.delayMs(2));
    assertEquals(60_000, Outbox.delayMs(3));
    assertEquals(600_000, Outbox.delayMs(6));
    assertEquals(900_000, Outbox.delayMs(7));
    assertEquals(900_000, Outbox.delayMs(50));
  }

  @Test
  public void failuresOfOneRequestBecomeOneEntry() throws Exception {
    JSONArray list = new JSONArray();
    Outbox.addFailure(list, "chief:abc", "chief", "Message, request abc", "HTTP 502", T);
    Outbox.addFailure(list, "chief:abc", "chief", "Message, request abc", "connect timeout", T + 30_000);
    Outbox.addFailure(list, "recording:s1", "recording", "Recording", "no connection", T + 40_000);
    assertEquals(2, list.length());
    JSONObject f = list.getJSONObject(0);
    assertEquals(2, f.getInt("count"));
    assertEquals(T, f.getLong("first"));
    assertEquals(T + 30_000, f.getLong("last"));
    assertEquals("connect timeout", f.getString("why"));
    Outbox.resolve(list, "chief:abc", T + 60_000);
    assertEquals(T + 60_000, list.getJSONObject(0).getLong("resolved"));
    // A new failure of a resolved request starts a new entry.
    Outbox.addFailure(list, "chief:abc", "chief", "Message, request abc", "HTTP 503", T + 70_000);
    assertEquals(3, list.length());
  }

  @Test
  public void atMostTwentyFailuresAreKept() throws Exception {
    JSONArray list = new JSONArray();
    for (int i = 0; i < 25; i++) Outbox.addFailure(list, "k" + i, "chief", "n", "w", T + i);
    assertEquals(Outbox.FAILURES_MAX, list.length());
    assertEquals("k5", list.getJSONObject(0).getString("key"));
  }

  @Test
  public void theReportSaysWhatFailedWithTheLogAroundIt() throws Exception {
    ZoneId berlin = ZoneId.of("Europe/Berlin");
    NetLog.zone = berlin;
    JSONArray list = new JSONArray();
    Outbox.addFailure(list, "chief:k3x9qa", "chief", "Message, request k3x9qa", "No connection.", T);
    Outbox.addFailure(list, "chief:k3x9qa", "chief", "Message, request k3x9qa", "No connection.", T + 45_000);
    Outbox.resolve(list, "chief:k3x9qa", T + 90_000);
    String old = NetLog.stamp(T - 10 * 60_000) + " | link said | HTTP 200";
    String near = NetLog.stamp(T - 60_000) + " | network now | mobile, v4+v6";
    String bad = NetLog.stamp(T) + " | link said | req k3x9qa | GET assistant.example/v1/ws | HTTP 502 bad gateway | 120 ms";
    String text = Outbox.report("Dictate & Delegate 3.3.6 (Android 16)", list, old + "\n" + near + "\n" + bad + "\n", T + 90_000, berlin);
    assertTrue(text, text.startsWith("Dictate & Delegate 3.3.6 (Android 16): something went wrong, and this report got through now."));
    assertTrue(text, text.contains("• Message, request k3x9qa: failed 2× from 16:20:00 to 16:20:45, went through at 16:21:30. Last error: No connection."));
    assertTrue(text, text.contains("(2 lines;"));
    assertTrue(text, text.contains(near));
    assertTrue(text, text.contains(bad));
    assertFalse(text, text.contains(old));
  }

  @Test
  public void aSendReportTapIsSaidAsSuch() throws Exception {
    ZoneId berlin = ZoneId.of("Europe/Berlin");
    JSONArray list = new JSONArray();
    Outbox.addFailure(list, "asked:1", "asked", "Recording (writing it down)", "it didn't finish: No connection to OpenRouter.", T);
    String text = Outbox.report("D&D", list, "", T, berlin);
    assertTrue(text, text.contains("• Recording (writing it down): Send report was tapped at 16:20:00: it didn't finish: No connection to OpenRouter."));
    assertTrue(text, text.contains("(no entries)"));
  }

  @Test
  public void theExcerptKeepsTheLastLinesFromItsStart() {
    StringBuilder log = new StringBuilder("not a line\n");
    for (int i = 0; i < 10; i++) log.append(NetLog.stamp(T + i * 1000)).append(" | x").append(i).append("\n");
    List<String> lines = Outbox.excerpt(log.toString(), T + 2000, 5);
    assertEquals(5, lines.size());
    assertTrue(lines.get(0).endsWith("x5"));
    assertTrue(lines.get(4).endsWith("x9"));
  }

  @Test
  public void aRequestStillRunningWhenTheExcerptStartsIsIn() {
    java.time.ZoneId berlin = java.time.ZoneId.of("Europe/Berlin");
    java.time.ZoneId zone = NetLog.zone;
    NetLog.zone = berlin;
    try {
      long t = 1_700_000_000_000L;
      // Started 15 minutes before the failure, and hung until it.
      String hung = NetLog.line(t, "OpenRouter transcribe m", "", "POST", "openrouter.ai/api/v1/audio/transcriptions", "connection reset", 900_000, 0, "mobile", 1000, -1, "");
      String done = NetLog.line(t + 1000, "Jev j", "", "POST", "openrouter.ai/api/alpha/decisions", "HTTP 200", 300, 0, "mobile", 10, 10, "");
      String event = NetLog.stamp(t + 2000) + NetLog.SEP + "network now" + NetLog.SEP + "mobile";
      java.util.List<String> lines = Outbox.excerpt(hung + "\n" + done + "\n" + event + "\n", t + 900_000 - 120_000, 10);
      assertEquals(java.util.List.of(hung), lines);
      assertEquals(900_000, NetLog.duration(hung));
      assertEquals(-1, NetLog.duration(event));
    } finally {
      NetLog.zone = zone;
    }
  }
}
