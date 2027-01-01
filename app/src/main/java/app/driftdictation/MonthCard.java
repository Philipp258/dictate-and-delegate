package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.SharedPreferences;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.math.BigDecimal;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * On the first page: what this month cost so far. With your own keys the money, and apart from it
 * what was used from the credit at Vercel; in the cloud the credits. A tap opens all of it.
 */
final class MonthCard {
  private static final int DAYS = 14;
  /** What a service said last, with when: shown at once, and still there when it can't be asked. */
  private static final String VERCEL = "vercelCreditLeft", VERCEL_AT = "vercelCreditAt", VERCEL_FAILED = "vercelCreditFailed", USED = "cloudUsed", USED_AT = "cloudUsedAt", USED_BY = "cloudUsedBy";
  private static final long FRESH_MS = 60_000;

  private final MainActivity a;
  private final Ui ui;
  private LinearLayout card;
  private Spending month;
  private boolean any;
  /** Why the history couldn't be read, "" when it could: a sum of a part of it would be wrong. */
  private String unread = "";
  /** Why the service didn't say it just now, "" when it did or wasn't asked. */
  private String failed = "";
  private boolean asking;

  MonthCard(MainActivity activity, Ui ui) {
    a = activity;
    this.ui = ui;
  }

  void forget() {
    card = null;
  }

  void add(LinearLayout c) {
    card = ui.add(c, ui.card(Ui.PANEL, 0), 14);
    card.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
    card.setOnClickListener(v -> {
      a.usageMonth = 0; // The month it shows, whichever was looked at last.
      a.open(Cloud.on() ? "cloud" : "usage");
    });
    render();
    ask();
  }

  /** The recordings are read; before: there are some, or costs of deleted ones, from any time. */
  void show(Spending read, String wrong, boolean before) {
    any = before;
    month = read;
    unread = wrong;
    render();
  }

  private void render() {
    if (card == null) return;
    boolean cloud = Cloud.on(), vercel = !cloud && !TalkAccess.vercelKey(a).isEmpty();
    // Before the first recording there's nothing to say. After it the card stays, also in a new month: it is the way to the costs.
    card.setVisibility(cloud ? Cloud.signedIn() ? View.VISIBLE : View.GONE : month == null || !unread.isEmpty() || any || month.recordings > 0 || month.paid.signum() > 0 || month.vercel.signum() > 0 || vercel ? View.VISIBLE : View.GONE);
    card.removeAllViews();
    LinearLayout head = ui.horizontal();
    head.addView(ui.text(tr("%1$s so far", MainActivity.monthName(0)), 13.5f, Ui.MUTED), new LinearLayout.LayoutParams(0, -2, 1));
    if (month != null && unread.isEmpty()) head.addView(ui.text(tr("%1$s recorded", MainActivity.duration(month.seconds)), 13, Ui.MUTED));
    card.addView(head);
    if (cloud) cloud();
    else own(vercel);
  }

  // ------------------------------------------------------------------ with your own keys

  private void own(boolean vercelKey) {
    if (month == null) {
      figure("…", "", new double[DAYS], new double[DAYS]);
      return;
    }
    if (!unread.isEmpty()) {
      figure("–", "", new double[DAYS], new double[DAYS]);
      line(unread, 0, Ui.WARN);
      return;
    }
    figure(paid(month), tr("paid"), month.paidByDay, month.creditByDay);
    if (vercelKey || month.vercel.signum() > 0) line(vercelLine(a, month.vercel), Ui.BAR2, TalkAccess.prefs(a).getString(VERCEL_FAILED, "").isEmpty() ? Ui.BODY : Ui.WARN);
    if (month.anthropic.signum() > 0) line(tr("Credit at Anthropic: %1$s used", about(month.anthropic)), Ui.BAR2, Ui.BODY);
    if (month.uncounted > 0) line(MISSING + "  " + uncounted(month.uncounted), 0, Ui.MUTED);
  }

  static String paid(Spending s) {
    if (!s.approximate()) return MainActivity.amount(s.paid);
    return s.paid.signum() == 0 ? "≈" + MainActivity.amount(s.paid) : about(s.paid);
  }

  /** Behind an amount in the history: it was more, but how much isn't known. */
  static final String MISSING = "+ ?";

  /** What it cost, for its line in the history: "≈$0.02", "$0.0012 + ?", "≈18 credits", and behind a yellow dot what came from credit. "" for what costs nothing. */
  static CharSequence price(List<HistoryEntry> entries) {
    Spending.Price p = Spending.Price.of(entries);
    if (p.nothing() && !p.missing() && !p.unreported() && entries.stream().noneMatch(e -> e.duration() > 0)) return "";
    SpannableStringBuilder s = new SpannableStringBuilder(paid(p));
    if (p.credit().signum() > 0) {
      if (s.length() > 0) s.append("  ");
      int at = s.length();
      s.append("●").setSpan(new ForegroundColorSpan(Ui.BAR2), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      s.append(" ").append(about(p.credit()));
    }
    return s;
  }

  /** What was paid for it, in dollars, in credits of the cloud, or both; "" when all of it came from credit. */
  static String paid(Spending.Price p) {
    String own = "", cloud = "";
    if (p.own().signum() != 0) {
      // Versions before 5.5 didn't note what went through the cloud: there it's shown as credits as long as the cloud is on.
      if (Cloud.on() && p.missing()) own = (p.about() ? "≈" : "") + MainActivity.credits(p.own());
      else own = p.about() ? about(p.own()) : MainActivity.dollars(p.own(), p.own().compareTo(BigDecimal.ONE) >= 0 ? 2 : tiny(p.own()) ? 6 : 4);
    }
    if (p.cloud().signum() != 0) cloud = (p.about() ? "≈" : "") + MainActivity.credits(p.cloud());
    String all = own.isEmpty() || cloud.isEmpty() ? own + cloud : own + " + " + cloud;
    if (all.isEmpty() && p.credit().signum() > 0 && !p.missing() && !p.unreported()) return "";
    if (all.isEmpty()) {
      String zero = Cloud.on() ? MainActivity.credits(BigDecimal.ZERO) : MainActivity.dollars(BigDecimal.ZERO, 2);
      return p.missing() || p.unreported() ? zero.replaceAll("\\d+([.,]\\d+)?", "?") : zero;
    }
    return p.missing() ? all + " " + MISSING : all;
  }

  /** A part of what this one cost, in what it was paid with, whichever is on now. */
  static String part(HistoryEntry e, BigDecimal value) {
    return e.byCloud() || Cloud.on() && e.liveUncounted() ? MainActivity.credits(value) : MainActivity.dollarsExact(value);
  }

  static String uncounted(int n) {
    return I18n.plural(n, "Without the live text of %1$d recording from before version 5.5", "Without the live text of %1$d recordings from before version 5.5");
  }

  /** An estimate, in cents; four decimals only for less than one. */
  static String about(BigDecimal value) {
    return value.signum() == 0 ? MainActivity.dollars(value, 2) : "≈" + MainActivity.dollars(value, tiny(value) ? 6 : value.compareTo(new BigDecimal("0.01")) < 0 ? 4 : 2);
  }

  /** Would read as $0.0000. */
  private static boolean tiny(BigDecimal value) {
    return value.abs().compareTo(new BigDecimal("0.0001")) < 0;
  }

  /** "Credit at Vercel (MAI): ≈$0.31 used, $3.38 left". */
  static String vercelLine(MainActivity a, BigDecimal used) {
    SharedPreferences prefs = TalkAccess.prefs(a);
    String failed = prefs.getString(VERCEL_FAILED, ""), spent = about(used), left = prefs.getString(VERCEL, "");
    if (left.isEmpty()) return tr("Credit at Vercel (MAI): %1$s used", spent) + (failed.isEmpty() ? "" : ". " + tr("What is left isn't known: %1$s", failed));
    String l = tr("Credit at Vercel (MAI): %1$s used, %2$s left", spent, MainActivity.dollars(new BigDecimal(left), 2));
    return failed.isEmpty() ? l : l + " " + tr("(as of %1$s: %2$s)", when(prefs.getLong(VERCEL_AT, 0)), failed);
  }

  /** What Vercel said is left, for wherever it was asked. */
  static void vercelLeft(MainActivity a, double left) {
    TalkAccess.prefs(a).edit().putString(VERCEL, BigDecimal.valueOf(left).toPlainString()).putLong(VERCEL_AT, System.currentTimeMillis()).remove(VERCEL_FAILED).apply();
  }

  /** Another key, or none: what the one before had left says nothing any more. */
  static void forgetVercel(MainActivity a) {
    TalkAccess.prefs(a).edit().remove(VERCEL).remove(VERCEL_AT).remove(VERCEL_FAILED).apply();
  }

  private static String when(long at) {
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(at));
  }

  // ------------------------------------------------------------------ in the cloud

  private void cloud() {
    double used = 0;
    double[] days = new double[DAYS];
    SharedPreferences prefs = TalkAccess.prefs(a);
    boolean known = prefs.getString(USED_BY, "").equals(Cloud.name()) && prefs.contains(USED);
    if (known)
      try {
        java.time.LocalDate today = java.time.LocalDate.now(); // The days are the server's, in UTC: one can be a day ahead of the phone.
        JSONArray list = new JSONArray(prefs.getString(USED, "[]"));
        for (int i = 0; i < list.length(); i++) {
          JSONObject d = list.getJSONObject(i);
          java.time.LocalDate day = java.time.LocalDate.parse(d.getString("day"));
          if (day.getYear() == today.getYear() && day.getMonth() == today.getMonth()) used += d.optDouble("credits", 0);
          long ago = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(day, today));
          if (ago < DAYS) days[DAYS - 1 - (int) ago] += d.optDouble("credits", 0);
        }
      } catch (JSONException | java.time.DateTimeException ex) {
        known = false;
      }
    figure(known ? used > 0 && used < 1 ? "<1" : CloudPages.number(used) : failed.isEmpty() ? "…" : "–", tr("credits used"), days, new double[DAYS]);
    line(CloudPages.line() + (Cloud.hoursLeft >= 0 ? " · " + CloudPages.hours(Cloud.hoursLeft) : ""), 0, Cloud.low ? Ui.WARN : Ui.BODY);
    if (!failed.isEmpty()) line(known ? tr("As of %1$s: %2$s", when(prefs.getLong(USED_AT, 0)), failed) : failed, 0, Ui.WARN);
  }

  // ------------------------------------------------------------------ asking

  /** What only the service knows: the credit left at Vercel, or the cloud's account. */
  private void ask() {
    boolean cloud = Cloud.on();
    String key = cloud ? "" : TalkAccess.vercelKey(a);
    if (asking || (cloud ? !Cloud.signedIn() : key.isEmpty())) {
      if (!asking) failed = "";
      return;
    }
    long age = System.currentTimeMillis() - TalkAccess.prefs(a).getLong(cloud ? USED_AT : VERCEL_AT, 0);
    if (failed.isEmpty() && age >= 0 && age < FRESH_MS) return;
    asking = true;
    String name = Cloud.name();
    new Thread(
            () -> {
              String why = "";
              try {
                if (cloud) {
                  Cloud.account();
                  JSONArray days = Cloud.usage(31).optJSONArray("days");
                  TalkAccess.prefs(a).edit().putString(USED, days == null ? "[]" : days.toString()).putString(USED_BY, name).putLong(USED_AT, System.currentTimeMillis()).apply();
                } else {
                  double left = TalkAccess.vercelCredit(key);
                  if (key.equals(TalkAccess.vercelKey(a))) vercelLeft(a, left);
                }
              } catch (Exception ex) {
                why = String.valueOf(ex.getMessage());
                if (!cloud && key.equals(TalkAccess.vercelKey(a))) TalkAccess.prefs(a).edit().putString(VERCEL_FAILED, why).apply();
              }
              String w = why;
              a.main.post(
                  () -> {
                    asking = false;
                    if (a.isDestroyed()) return;
                    boolean same = cloud == Cloud.on();
                    failed = same ? w : "";
                    render();
                    if (!same && card != null) ask(); // Switched meanwhile: the other one is asked.
                  });
            },
            "month-credit")
        .start();
  }

  // ------------------------------------------------------------------ drawing

  /** The amount, and the last two weeks beside it. */
  private void figure(String amount, String what, double[] below, double[] above) {
    LinearLayout row = ui.horizontal();
    row.setGravity(Gravity.BOTTOM);
    LinearLayout left = ui.vertical();
    TextView t = ui.title(amount, 28);
    t.setMaxLines(1);
    left.addView(t);
    left.addView(ui.text(what, 12, Ui.MUTED));
    row.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout right = ui.vertical();
    right.addView(bars(below, above), new LinearLayout.LayoutParams(-1, ui.dp(36)));
    TextView days = ui.text(tr("The last 14 days"), 11, Ui.MUTED);
    days.setGravity(Gravity.CENTER_HORIZONTAL);
    right.addView(days, new LinearLayout.LayoutParams(-1, -2));
    row.addView(right, new LinearLayout.LayoutParams(ui.dp(126), -2));
    ui.add(card, row, 2);
  }

  private LinearLayout bars(double[] below, double[] above) {
    LinearLayout bars = ui.horizontal();
    bars.setGravity(Gravity.BOTTOM);
    double max = 0;
    for (int i = 0; i < below.length; i++) max = Math.max(max, below[i] + above[i]);
    int high = ui.dp(36);
    for (int i = 0; i < below.length; i++) {
      LinearLayout bar = ui.vertical();
      bar.setGravity(Gravity.BOTTOM);
      int up = max <= 0 ? 0 : (int) Math.round(high * above[i] / max), down = max <= 0 ? 0 : (int) Math.round(high * below[i] / max);
      if (above[i] > 0) up = Math.max(up, ui.dp(2));
      if (below[i] > 0 || above[i] <= 0) down = Math.max(down, ui.dp(2));
      if (up + down > high) down = Math.max(0, high - up);
      piece(bar, up, Ui.BAR2);
      piece(bar, down, i == below.length - 1 ? Ui.TEAL : Ui.BAR);
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -1, 1);
      l.leftMargin = ui.dp(3);
      bars.addView(bar, l);
    }
    return bars;
  }

  private void piece(LinearLayout bar, int height, int color) {
    if (height <= 0) return;
    View v = new View(a);
    v.setBackground(ui.shape(color, 0, 2));
    bar.addView(v, new LinearLayout.LayoutParams(-1, height));
  }

  /** dot: the colour this has in the bars, 0 none. */
  private void line(String text, int dot, int color) {
    LinearLayout row = ui.horizontal();
    if (dot != 0) {
      View d = new View(a);
      d.setBackground(ui.shape(dot, 0, 3));
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(9), ui.dp(9));
      l.rightMargin = ui.dp(7);
      row.addView(d, l);
    }
    row.addView(ui.text(text, 13, color), new LinearLayout.LayoutParams(0, -2, 1));
    ui.add(card, row, card.getChildCount() == 2 ? 8 : 4);
  }
}
