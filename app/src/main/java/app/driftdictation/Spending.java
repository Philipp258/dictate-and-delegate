package app.driftdictation;

import java.math.BigDecimal;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the recordings of a stretch of time cost with your own keys, added up from their notes. No
 * Android in here. What a deleted recording cost stays in the sums (kept).
 */
final class Spending {
  /** Paid to OpenRouter and Soniox; used from the credit at Vercel; from the credits at Anthropic. In dollars. */
  BigDecimal paid = BigDecimal.ZERO, vercel = BigDecimal.ZERO, anthropic = BigDecimal.ZERO;
  /** The parts of paid and vercel that recordings deleted since had cost. */
  BigDecimal ofDeleted = BigDecimal.ZERO, vercelOfDeleted = BigDecimal.ZERO;
  boolean deletedAbout;
  /** A part of paid is only estimated from list prices. */
  boolean about;
  /** Some request didn't say what it cost. */
  boolean unpriced;
  /** Recordings whose live text wasn't counted (before 5.5). */
  int uncounted;
  int recordings;
  double seconds;
  /** By day, the last one today. */
  final double[] paidByDay, creditByDay;

  private Spending(int days) {
    paidByDay = new double[days];
    creditByDay = new double[days];
  }

  /** The real sum differs a little: say so. */
  boolean approximate() {
    return about || unpriced || uncounted > 0;
  }

  /** dayStart: where a moment's day begins, in the phone's time zone. */
  interface Days {
    long start(long at);
  }

  static Spending of(List<HistoryEntry> entries, JSONObject deleted, long from, long to, int days, long now, Days dayStart) {
    Spending s = new Spending(days);
    long today = dayStart.start(now);
    for (HistoryEntry e : entries) {
      BigDecimal paid = paid(e), vercel = e.vercelCost();
      s.day(dayStart.start(e.created()), today, paid, vercel.add(e.anthropicCost()));
      if (e.created() < from || e.created() >= to) continue;
      s.add(paid, vercel, e.anthropicCost(), e.approximate() && paid.signum() > 0, e.incompleteCost() && !e.liveUncounted() && !(e.byCloud() && paid.signum() == 0));
      if (!e.recordingId().equals(e.id()) || e.duration() <= 0) continue; // Another version of it, or a text without sound.
      s.seconds += e.duration();
      s.recordings++;
      if (e.liveUncounted() && !(e.byCloud() && paid.signum() == 0)) s.uncounted++;
    }
    for (java.util.Iterator<String> i = deleted.keys(); i.hasNext(); ) {
      String day = i.next();
      JSONObject d = deleted.optJSONObject(day);
      if (d == null) continue;
      long at;
      try {
        at = Long.parseLong(day);
      } catch (NumberFormatException ex) {
        continue;
      }
      BigDecimal paid = number(d, "paid"), vercel = number(d, "vercel");
      s.day(dayStart.start(at), today, paid, vercel.add(number(d, "anthropic")));
      if (at < from || at >= to) continue;
      s.add(paid, vercel, number(d, "anthropic"), d.optBoolean("about"), d.optBoolean("unpriced"));
      s.ofDeleted = s.ofDeleted.add(paid);
      s.vercelOfDeleted = s.vercelOfDeleted.add(vercel);
      s.deletedAbout |= d.optBoolean("about");
    }
    return s;
  }

  /** Without what was paid with the cloud's credits, which aren't your money. */
  static BigDecimal paid(HistoryEntry e) {
    return e.cost().subtract(e.cloudCost());
  }

  private void add(BigDecimal p, BigDecimal v, BigDecimal a, boolean estimated, boolean incomplete) {
    paid = paid.add(p);
    vercel = vercel.add(v);
    anthropic = anthropic.add(a);
    about |= estimated;
    unpriced |= incomplete;
  }

  private void day(long day, long today, BigDecimal p, BigDecimal v) {
    int ago = (int) Math.round((today - day) / 86_400_000.0); // A day can have 23 or 25 hours.
    if (ago < 0 || ago >= paidByDay.length) return;
    paidByDay[paidByDay.length - 1 - ago] += p.doubleValue();
    creditByDay[creditByDay.length - 1 - ago] += v.doubleValue();
  }

  private static BigDecimal number(JSONObject o, String key) {
    return HistoryEntry.number(o, key);
  }

  /**
   * What one recording cost, or the messages of a call: paid with your own keys, with the cloud's
   * credits (as dollars), and from credit elsewhere (Vercel, Anthropic). about: a part is
   * estimated or, unreported, nobody said what it cost. missing: a version before 5.5 didn't count all of it, so it was more.
   */
  record Price(BigDecimal own, BigDecimal cloud, BigDecimal credit, boolean about, boolean unreported, boolean missing) {
    static Price of(List<HistoryEntry> entries) {
      BigDecimal own = BigDecimal.ZERO, cloud = BigDecimal.ZERO, credit = BigDecimal.ZERO;
      boolean about = false, unreported = false, missing = false;
      for (HistoryEntry e : entries) {
        own = own.add(paid(e));
        cloud = cloud.add(e.cloudCost());
        credit = credit.add(e.vercelCost()).add(e.anthropicCost());
        about |= e.approximate();
        unreported |= e.incompleteCost() && !e.liveUncounted();
        missing |= e.liveUncounted();
      }
      return new Price(own, cloud, credit, about || unreported, unreported, missing);
    }

    boolean nothing() {
      return own.signum() == 0 && cloud.signum() == 0 && credit.signum() == 0;
    }
  }

  /** A recording is deleted: what it cost stays, by the time it was made. Nothing else of it. */
  static void keep(JSONObject deleted, HistoryEntry e) throws JSONException {
    BigDecimal paid = paid(e), vercel = e.vercelCost(), anthropic = e.anthropicCost();
    if (paid.signum() == 0 && vercel.signum() == 0 && anthropic.signum() == 0) return;
    String at = String.valueOf(e.created());
    JSONObject d = deleted.optJSONObject(at);
    if (d == null) deleted.put(at, d = new JSONObject());
    d.put("paid", number(d, "paid").add(paid).toPlainString());
    d.put("vercel", number(d, "vercel").add(vercel).toPlainString());
    d.put("anthropic", number(d, "anthropic").add(anthropic).toPlainString());
    d.put("about", d.optBoolean("about") || e.approximate() && paid.signum() > 0);
    d.put("unpriced", d.optBoolean("unpriced") || e.incompleteCost());
  }
}
