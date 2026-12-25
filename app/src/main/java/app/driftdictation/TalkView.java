package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * A conversation on screen, in the app and in the floating window (translator-behaviour.md, "On
 * screen"). Text stays still: the view moves only when a new bubble begins or the room under the
 * current one gets small, and never while the user has scrolled up.
 */
final class TalkView extends FrameLayout {
  private final Ui ui;
  /** The floating window: its own dark colours whatever the phone's are, less room. */
  private final boolean floating;
  private final ScrollView scroll;
  private final LinearLayout column;
  private final View room;
  private final TextView speaking;
  private final Button newest;
  private final IntConsumer retry;
  private float size = 21;

  private Talk.Snapshot shown;
  private boolean live;
  private int width;
  private final List<String> keys = new ArrayList<>(), looks = new ArrayList<>();
  /** The user looks at something further up. */
  private boolean away;
  private boolean touching;
  private int wanted = -1;

  private final int ink, body, muted, mine, theirs, bubbleMine, bubbleTheirs, line, warn;

  TalkView(Context context, boolean floating, IntConsumer retry) {
    super(context);
    this.floating = floating;
    this.retry = retry;
    ui = new Ui(context);
    boolean dark = floating && context instanceof android.app.Service || Ui.dark;
    ink = dark ? 0xffecf2ef : Ui.INK;
    body = dark ? 0xffcbd5d1 : Ui.BODY;
    muted = dark ? 0xff98a5a0 : Ui.MUTED;
    mine = dark ? 0xff7fe0bf : 0xff0b6b53;
    theirs = dark ? 0xffffc074 : 0xff8f4a00;
    bubbleMine = dark ? 0xff15302a : 0xfff0f9f5;
    bubbleTheirs = dark ? 0xff30271a : 0xfffff5e6;
    line = dark ? 0xff4a5650 : 0xffb9c6c1;
    warn = dark ? 0xffffb59f : 0xff8a2a16;
    scroll = new ScrollView(context);
    scroll.setFillViewport(true);
    scroll.setVerticalScrollBarEnabled(!floating);
    LinearLayout all = ui.vertical();
    int pad = ui.dp(floating ? 10 : 14);
    all.setPadding(pad, ui.dp(4), pad, 0);
    column = ui.vertical();
    all.addView(column);
    speaking = ui.text(tr("Someone is speaking…"), floating ? 13 : 15, muted);
    speaking.setPadding(ui.dp(4), ui.dp(10), 0, 0);
    speaking.setVisibility(GONE);
    all.addView(speaking);
    room = new View(context);
    all.addView(room, new LinearLayout.LayoutParams(-1, 0));
    scroll.addView(all, new ScrollView.LayoutParams(-1, -2));
    addView(scroll, new LayoutParams(-1, -1));
    newest = ui.button(tr("↓ Newest"), Ui.Kind.DARK, v -> {
      away = false;
      v.setVisibility(GONE);
      follow(true);
    });
    newest.setMinHeight(ui.dp(48));
    LayoutParams at = new LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    at.bottomMargin = ui.dp(10);
    newest.setVisibility(GONE);
    addView(newest, at);
    scroll.setOnScrollChangeListener(
        (v, x, y, ox, oy) -> {
          if (!live || y == wanted) return;
          // Moved by the user: up means reading there; back at the end means following again.
          if (touching && y < oy) away = bottom() > y + scroll.getHeight() || y < wanted - ui.dp(48);
          else if (y >= Math.max(0, wanted) - ui.dp(24)) away = false;
          newest.setVisibility(away ? VISIBLE : GONE);
        });
  }

  @Override
  public boolean onInterceptTouchEvent(MotionEvent e) {
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) touching = true;
    return super.onInterceptTouchEvent(e);
  }

  /** The text's size in sp: the translation's; the original is smaller. */
  void size(float sp) {
    if (size == sp) return;
    size = sp;
    again();
  }

  private void again() {
    looks.clear();
    keys.clear();
    column.removeAllViews();
    if (shown != null) show(shown, live);
  }

  @Override
  protected void onSizeChanged(int w, int h, int ow, int oh) {
    super.onSizeChanged(w, h, ow, oh);
    if (w == 0) return;
    post(
        () -> {
          if (width != w) {
            width = w;
            again();
          } else roomFor();
        });
  }

  /** Characters that fit across: a guess from the font's usual letters. */
  private int fits(float sp, float px) {
    Paint p = new Paint();
    p.setTypeface(Ui.MEDIUM);
    p.setTextSize(sp * getResources().getDisplayMetrics().scaledDensity);
    String letters = "the quick conversation und noch einmal más despacio por favor";
    return Math.max(12, (int) (px / (p.measureText(letters) / letters.length())));
  }

  private float small() {
    return Math.max(floating ? 12 : 13, size * 0.66f);
  }

  void show(Talk.Snapshot s, boolean running) {
    shown = s;
    live = running;
    if (width == 0) return;
    boolean listen = s.config().listen();
    float px = width - ui.dp(listen ? 32 : floating ? 52 : 76);
    int o = fits(listen ? size : small(), px), t = fits(size, px) * 2;
    List<TalkPieces.Block> blocks = TalkPieces.blocks(s, o, t);
    boolean begun = false;
    int n = blocks.size();
    while (column.getChildCount() > n) {
      column.removeViewAt(column.getChildCount() - 1);
      keys.remove(keys.size() - 1);
      looks.remove(looks.size() - 1);
    }
    for (int i = 0; i < n; i++) {
      TalkPieces.Block b = blocks.get(i);
      String look = look(b);
      if (i < looks.size() && looks.get(i).equals(look)) continue;
      View v = b.item != null ? item(b.item, s.config()) : listen ? subtitles(b) : bubble(b);
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-1, -2);
      l.topMargin = ui.dp(listen ? 12 : 10);
      if (i < looks.size()) {
        if (!keys.get(i).equals(b.key)) begun = true;
        column.removeViewAt(i);
        column.addView(v, i, l);
        keys.set(i, b.key);
        looks.set(i, look);
      } else {
        begun = true;
        column.addView(v, l);
        keys.add(b.key);
        looks.add(look);
      }
    }
    speaking.setVisibility(running && s.speaking() ? VISIBLE : GONE);
    roomFor();
    if (!running) return;
    boolean fresh = begun;
    if (away) newest.setVisibility(VISIBLE);
    else post(() -> follow(fresh));
  }

  /** Free space under the last bubble while it goes on: where the next one will begin. */
  private void roomFor() {
    int h = live ? Math.round(getHeight() * (floating ? 0.3f : 0.5f)) : ui.dp(24);
    if (room.getLayoutParams().height == h) return;
    room.getLayoutParams().height = h;
    room.requestLayout();
  }

  private int bottom() {
    int b = speaking.getVisibility() == VISIBLE ? speaking.getBottom() : column.getBottom();
    return b;
  }

  /** begun: a new bubble. Else it only moves when the words run out of the view. */
  private void follow(boolean begun) {
    if (away || !live || column.getChildCount() == 0) return;
    int h = scroll.getHeight(), y = scroll.getScrollY(), end = bottom();
    View last = column.getChildAt(column.getChildCount() - 1);
    float half = floating ? 0.7f : 0.5f;
    int to = y;
    if (begun && last.getTop() - y > h * half) to = last.getTop() - Math.round(h * half);
    // The words come before where the bubble begins.
    if (end - to > h - ui.dp(floating ? 6 : 36)) to = end - Math.round(h * (floating ? 0.95f : 0.7f));
    if (to <= y) return;
    wanted = Math.max(0, Math.min(to, scroll.getChildAt(0).getHeight() - h));
    touching = false;
    scroll.smoothScrollTo(0, wanted);
  }

  // ------------------------------------------------------------------ the parts

  /** Everything that's visible of a block, to know when it has to be drawn anew. */
  private static String look(TalkPieces.Block b) {
    if (b.item != null) return b.key + b.item.said + "|" + b.item.better + "|" + b.item.mine + "|" + b.item.theirs + "|" + b.item.to + "|" + b.item.lostMs;
    return b.key + b.who + b.unsure + b.live + b.cut + b.rows;
  }

  private TextView words(String s, float sp, int color, boolean strong) {
    TextView t = ui.text(s, sp, color);
    t.setTypeface(strong ? Ui.MEDIUM : Typeface.DEFAULT);
    t.setTextDirection(TEXT_DIRECTION_FIRST_STRONG);
    if (!floating) t.setTextIsSelectable(!live);
    return t;
  }

  private int color(String lang) {
    return shown.config().listen() || lang.equals(shown.config().mine()) ? mine : theirs;
  }

  private View bubble(TalkPieces.Block b) {
    boolean me = b.who == Talk.Who.ME;
    LinearLayout w = ui.vertical();
    w.setGravity(me ? Gravity.END : Gravity.START);
    LinearLayout card = ui.vertical();
    int pad = ui.dp(floating ? 10 : 14);
    card.setPadding(pad, ui.dp(floating ? 6 : 10), pad, ui.dp(floating ? 7 : 11));
    GradientDrawable bg = ui.shape(me ? bubbleMine : bubbleTheirs, 0, 18);
    float r = ui.dp(18), c = ui.dp(5);
    bg.setCornerRadii(me ? new float[] {r, r, r, r, c, c, r, r} : new float[] {r, r, r, r, r, r, c, c});
    if (b.unsure) bg.setStroke(ui.dp(1), line, ui.dp(5), ui.dp(4)); // Whose voice it is isn't known yet.
    card.setBackground(bg);
    int rows = 0;
    for (TalkPieces.Row row : b.rows) {
      if (row.reaction()) {
        TalkPieces.Pair p = row.pairs().get(0);
        TextView t = words("↳ " + p.text() + (p.tr() == null || p.tr().isEmpty() || p.tr().equalsIgnoreCase(p.text()) ? "" : " · " + p.tr()), small(), row.who() == Talk.Who.ME ? mine : theirs, false);
        ui.add(card, t, rows++ == 0 ? 0 : 5);
        continue;
      }
      for (TalkPieces.Pair p : row.pairs()) {
        LinearLayout pair = ui.vertical();
        boolean none = p.tr() != null && p.tr().isEmpty();
        if (none) pair.addView(words(p.text(), size, color(p.lang()), true));
        else {
          String other = !p.trLang().isEmpty() ? p.trLang() : p.lang().equals(shown.config().mine()) ? shown.config().theirs() : shown.config().mine();
          TextView big = words(p.tr() == null ? "…" : p.tr(), size, color(other), true);
          big.setLineSpacing(0, 1.05f);
          pair.addView(big);
          pair.addView(words(p.text(), small(), muted, false));
        }
        ui.add(card, pair, rows++ == 0 ? 0 : floating ? 5 : 9);
      }
      if (row.failed() != 0) {
        TextView again = ui.text(tr("Couldn't be translated. Try again"), 14, warn);
        again.setTypeface(Ui.MEDIUM);
        again.setMinHeight(ui.dp(44));
        again.setGravity(Gravity.CENTER_VERTICAL);
        if (live) again.setOnClickListener(v -> retry.accept(row.failed()));
        else again.setText(tr("Couldn't be translated"));
        card.addView(again);
      }
    }
    String cut = cut(b.cut);
    if (!cut.isEmpty()) ui.add(card, ui.text(cut, 12, muted), 5);
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
    if (me) l.leftMargin = ui.dp(floating ? 14 : 28);
    else l.rightMargin = ui.dp(floating ? 14 : 28);
    w.addView(card, l);
    return w;
  }

  private static String cut(Talk.Cut c) {
    return switch (c) {
      case SPEECH -> tr("Reading stopped: someone started speaking");
      case OTHER -> tr("Not read aloud: the other person had begun");
      case PAUSED -> tr("Not read aloud: paused");
      case CONNECTION -> tr("Not read aloud: the connection was away");
      default -> "";
    };
  }

  private View subtitles(TalkPieces.Block b) {
    LinearLayout w = ui.vertical();
    int rows = 0;
    for (TalkPieces.Row row : b.rows)
      for (TalkPieces.Pair p : row.pairs()) {
        LinearLayout pair = ui.vertical();
        boolean none = p.tr() != null && p.tr().isEmpty();
        pair.addView(words(p.text(), none ? size : floating ? small() : size, none ? ink : body, false));
        if (!none) pair.addView(words(p.tr() == null ? "…" : p.tr(), size, mine, true));
        ui.add(w, pair, rows++ == 0 ? 0 : 8);
        if (row.failed() != 0) {
          TextView again = ui.text(live ? tr("Couldn't be translated. Try again") : tr("Couldn't be translated"), 14, warn);
          again.setMinHeight(ui.dp(44));
          again.setGravity(Gravity.CENTER_VERTICAL);
          if (live) again.setOnClickListener(v -> retry.accept(row.failed()));
          w.addView(again);
        }
      }
    return w;
  }

  private View item(Talk.Item i, Talk.Config c) {
    if (i.kind == Talk.Kind.GAP) {
      String from = LiveTranscript.clockTime(i.from), to = LiveTranscript.clockTime(i.to);
      long lost = Math.max(1, Math.round(i.lostMs / 1000.0));
      TextView t =
          ui.text(
              i.why.equals(Talk.MICROPHONE) ? tr("%1$s: the microphone stopped for a moment, %2$d seconds are missing", from, lost)
                  : i.why.equals(Talk.ENDED) ? tr("Ended without a connection: the last %1$d seconds aren't written down", lost)
                  : i.lostMs > 0 ? tr("Connection lost %1$s to %2$s: %3$d seconds are missing", from, to, lost) : tr("Connection lost %1$s to %2$s, nothing missed", from, to),
              13,
              i.lostMs > 0 ? warn : muted);
      t.setGravity(Gravity.CENTER);
      return t;
    }
    boolean note = i.kind == Talk.Kind.NOTE;
    LinearLayout card = ui.vertical();
    card.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(11));
    card.setBackground(note ? ui.shape(0, line, 14) : null);
    if (note) card.addView(ui.text(c.role() == Talk.Role.TEACHER ? tr("💡 Teacher") : tr("💡 Helper"), 12, muted));
    if (note && !i.better.isEmpty()) {
      // What was said, and what's better: once for both, it's the same words.
      android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder(i.said).append(" → ");
      s.setSpan(new android.text.style.ForegroundColorSpan(muted), 0, s.length(), 0);
      int from = s.length();
      s.append(i.better);
      s.setSpan(new android.text.style.ForegroundColorSpan(color(i.betterLang)), from, s.length(), 0);
      s.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), from, s.length(), 0);
      TextView t = words("", Math.max(16, size * 0.9f), muted, false);
      t.setText(s);
      ui.add(card, t, 3);
      String why = i.theirs.isEmpty() || i.theirs.equals(i.mine) ? i.mine : i.mine.isEmpty() ? i.theirs : i.mine + " · " + i.theirs;
      if (!why.isEmpty()) ui.add(card, words(why, small(), muted, false), 3);
    } else if (note) {
      if (!i.mine.isEmpty()) ui.add(card, words(i.mine, Math.max(15, size * 0.8f), mine, false), 3);
      if (!i.theirs.isEmpty() && !i.theirs.equals(i.mine)) ui.add(card, words(i.theirs, Math.max(15, size * 0.8f), theirs, false), 3);
    } else {
      // For whoever hasn't seen the app: big, in their language.
      TextView big = words(i.theirs, size, theirs, true), below = words(i.mine, small(), muted, false);
      big.setGravity(Gravity.CENTER);
      below.setGravity(Gravity.CENTER);
      card.addView(big);
      ui.add(card, below, 4);
    }
    return card;
  }
}
