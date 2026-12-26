package app.driftdictation;

import static org.junit.Assert.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class SpendingTest {
  private static final long DAY = 86_400_000L, NOW = 100 * DAY + 5000;

  private static HistoryEntry entry(int daysAgo, String reported) throws Exception {
    HistoryEntry e = HistoryEntry.create("e" + daysAgo + reported, "model", 60);
    e.json.put("created", NOW - daysAgo * DAY).put("requests", 1);
    e.charge(new BigDecimal(reported));
    return e;
  }

  private static Spending of(List<HistoryEntry> all, JSONObject deleted) {
    return Spending.of(all, deleted, NOW - 10 * DAY, NOW + DAY, 14, NOW, t -> t / DAY * DAY);
  }

  @Test
  public void whatIsPaidAndWhatComesFromCreditStayApart() throws Exception {
    HistoryEntry e = entry(0, "0.10");
    e.json.put("chat", new JSONObject()).put("parts", 1).put("liveCounted", true);
    e.addLive(TalkAccess.MAI, new BigDecimal("0.004"));
    e.addLive(TalkAccess.MAI, new BigDecimal("0.005"));
    e.addLive(TalkAccess.SONIOX, new BigDecimal("0.02"));
    e.addLive(TalkAccess.SCRIBE, new BigDecimal("0.03"));
    e.charge(new BigDecimal("0.01")); // The live costs aren't taken into what was reported.
    assertEquals(0, new BigDecimal("0.16").compareTo(e.cost()));
    Spending s = of(List.of(e), new JSONObject());
    assertEquals(0, new BigDecimal("0.16").compareTo(s.paid));
    assertEquals(0, new BigDecimal("0.009").compareTo(s.vercel));
    assertTrue(s.approximate());
    assertEquals(0, s.uncounted);
    assertEquals(0.16, s.paidByDay[13], 1e-9);
    assertEquals(0.009, s.vercelByDay[13], 1e-9);
  }

  @Test
  public void onlyReportedCostsAreExact() throws Exception {
    Spending s = of(List.of(entry(1, "0.10"), entry(12, "5")), new JSONObject());
    assertEquals(0, new BigDecimal("0.10").compareTo(s.paid)); // The other one isn't of this time, but of the last 14 days.
    assertFalse(s.approximate());
    assertEquals(5, s.paidByDay[1], 1e-9);
    assertEquals(60, s.seconds, 0);
  }

  @Test
  public void whatIsNotKnownIsSaid() throws Exception {
    HistoryEntry e = HistoryEntry.create("id", "model", 60);
    e.json.put("created", NOW).put("chat", new JSONObject()).put("parts", 1); // As 5.0 to 5.4 left it.
    assertTrue(e.incompleteCost());
    Spending s = of(List.of(e), new JSONObject());
    assertEquals(1, s.uncounted);
    assertTrue(s.approximate());
    e.json.put("liveCounted", true);
    assertFalse(e.incompleteCost());
    assertEquals(0, of(List.of(e), new JSONObject()).uncounted);
  }

  @Test
  public void aVoiceIsEstimatedUntilItsCostIsKnown() throws Exception {
    HistoryEntry e = entry(0, "0.10");
    e.chargeVoice("voice", new BigDecimal("0.003"));
    e.chargeVoice("voice", new BigDecimal("0.002"));
    assertTrue(e.approximate());
    e.voiceIs(new BigDecimal("0.003"), new BigDecimal("0.001"));
    assertTrue(e.approximate());
    e.voiceIs(new BigDecimal("0.002"), new BigDecimal("0.002"));
    assertFalse(e.approximate());
    assertEquals(0, new BigDecimal("0.103").compareTo(e.cost()));
    assertEquals(0, new BigDecimal("0.003").compareTo(e.voiceCost()));
  }

  @Test
  public void aDeletedRecordingStaysInTheSum() throws Exception {
    List<HistoryEntry> all = new ArrayList<>(List.of(entry(1, "0.10"), entry(2, "0.20")));
    all.get(0).addLive(TalkAccess.MAI, new BigDecimal("0.01"));
    Spending before = of(all, new JSONObject());
    JSONObject deleted = new JSONObject();
    Spending.keep(deleted, all.remove(0));
    Spending after = of(all, new JSONObject(deleted.toString()));
    assertEquals(0, before.paid.compareTo(after.paid));
    assertEquals(0, before.vercel.compareTo(after.vercel));
    assertArrayEquals(before.paidByDay, after.paidByDay, 1e-9);
    assertEquals(1, after.recordings);
  }

  @Test
  public void aTextWithoutSoundCostsNothingAndIsNoRecording() throws Exception {
    HistoryEntry e = HistoryEntry.create("sent", "", 0); // An assistant sent it.
    e.json.put("created", NOW);
    Spending s = of(List.of(e), new JSONObject());
    assertFalse(s.approximate());
    assertEquals(0, s.recordings);
  }

  @Test
  public void anAmountThatCannotBeReadStopsNothing() throws Exception {
    HistoryEntry e = entry(0, "0.10");
    e.json.put("voiceCost", "null").put("live", new JSONObject().put(TalkAccess.MAI, ""));
    e.addLive(TalkAccess.MAI, new BigDecimal("0.01"));
    Spending s = of(List.of(e), new JSONObject().put("someday", new JSONObject().put("paid", "1")).put(String.valueOf(NOW), new JSONObject().put("paid", "x")));
    assertEquals(0, new BigDecimal("0.10").compareTo(s.paid));
    assertEquals(0, new BigDecimal("0.01").compareTo(s.vercel));
  }

  @Test
  public void whatDeletedOnesCostIsAlsoSaidApart() throws Exception {
    JSONObject deleted = new JSONObject();
    Spending.keep(deleted, entry(1, "0.25"));
    Spending s = of(List.of(entry(0, "0.10")), deleted);
    assertEquals(0, new BigDecimal("0.35").compareTo(s.paid));
    assertEquals(0, new BigDecimal("0.25").compareTo(s.ofDeleted));
  }
}
