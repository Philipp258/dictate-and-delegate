package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Layout;
import android.text.Spanned;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.URLSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A chat's bubbles: yours on the right, everybody else's on the left with their number or robot. In
 * the window over other apps, a few lines of it or more, and full screen. What is being said grows at
 * the end of its bubble; what stands there already doesn't move but to make room for a new line.
 */
final class ChatView extends FrameLayout {
  interface Actions {
    /** A bubble was tapped or held. */
    void bubble(Chat.Item i, View at);

    /** A mark under it was tapped: what it says is tried again. */
    void again(Chat.Item i);

    /** The copy button of a message: all of its text. */
    void copy(Chat.Item i, String text);
  }

  /** A bubble on the screen. It stays while its words grow, so nothing above or in it moves. */
  private static final class Row {
    View view;
    /** The words, and the original above a translation; null in what isn't a bubble. */
    TextView text, original;
    Pair pair;
    /** What it's built for, and the words in it now. */
    String key = "", said = "";
    Chat.Item item;
  }

  /** The row of words that have no bubble yet. */
  private static final int LIVE = 0;

  private final Ui ui;
  private final ChatLook look;
  private final Actions actions;
  private final ChatHub hub;
  private final ScrollView scroll;
  private final LinearLayout list;
  private final TextView empty;
  private final Map<Integer, Row> rows = new HashMap<>();
  /** What was sent along, by message. */
  private final Map<String, String> files = new HashMap<>();
  private float size = 15;
  private boolean atEnd = true, small;
  private final Still still = new Still();
  private Chat shown = new Chat();
  /** Shown from its beginning: the last row, when it is an answer, or the one asked for. */
  private View from;

  ChatView(Context context, ChatLook look, Actions actions) {
    super(context);
    ui = new Ui(context);
    this.look = look;
    this.actions = actions;
    hub = ChatHub.get(context);
    list = ui.vertical();
    scroll = new ScrollView(context) {
      @Override
      protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        still.place();
      }

      @Override
      public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN || e.getActionMasked() == MotionEvent.ACTION_MOVE) still.touched = true;
        return super.dispatchTouchEvent(e);
      }
    };
    scroll.setVerticalFadingEdgeEnabled(true);
    scroll.setFadingEdgeLength(ui.dp(10));
    scroll.setOverScrollMode(OVER_SCROLL_NEVER);
    scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
    // Following, until you scroll up to read; at the end again it follows again.
    scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> {
      if (still.on) still.moved(y);
      else atEnd = y >= end() - ui.dp(48) || atEnd && y >= oy;
    });
    list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      if (b != ob && atEnd && !still.on) scroll.post(this::follow);
    });
    addView(scroll, new LayoutParams(-1, -1));
    empty = ui.text("", 14, look.muted());
    empty.setPadding(ui.dp(look.sheet() ? 0 : 4), ui.dp(look.sheet() ? 1 : 6), ui.dp(4), 0);
    addView(empty, new LayoutParams(-1, -1));
    empty.setVisibility(GONE);
  }

  void size(float sp) {
    if (sp == size) return;
    size = sp;
    for (Row r : rows.values()) r.key = "";
  }

  // ------------------------------------------------------------------ the whole chat

  void show(ChatHub.Shown s) {
    show(s, false, null, "");
  }

  /** few: only a few lines of it are seen. first: this one from its beginning, null what's new. hint: said while there is nothing. */
  void show(ChatHub.Shown s, boolean few, Chat.Item first, String hint) {
    if (few != small) atEnd = still.anew = true;
    small = few;
    shown = s.chat();
    still.on(!look.sheet() && s.live() && (!s.view().into().isEmpty() || s.chat().translated()));
    list.setPadding(0, ui.dp(few ? 1 : 4), 0, ui.dp(few ? 1 : 8));
    ChatSession.Live live = s.view() == null ? null : s.view().live();
    List<Integer> order = new ArrayList<>();
    for (Chat.Item i : s.chat().items) {
      if (i.number == Chat.YOU) continue; // Only a version of the text.
      order.add(i.id);
      // The words that were still being recognised are this bubble now.
      if (rows.containsKey(LIVE) && !rows.containsKey(i.id) && i == s.chat().last() && i.person() && (live == null || live.on() == i.id)) rows.put(i.id, rows.remove(LIVE));
      put(s, i.id, i, live != null && live.on() == i.id ? live : null);
      // Its answer isn't there yet: a bubble with three dots stands for it.
      if (i.person() && i.sent == Chat.Sent.THERE && lastOf(s.chat(), i)) {
        int id = -1000 - i.id;
        order.add(id);
        String waiting = "wait" + i.why + i.handedTo;
        Row r = rows.get(id);
        if (r == null || !r.key.equals(waiting)) {
          r = new Row();
          r.view = waitingRow(i);
          r.key = waiting;
          place(id, r);
        }
      }
    }
    if (live != null && !order.contains(live.on())) {
      order.add(LIVE);
      put(s, LIVE, item(live), live);
    }
    later(s, order);
    for (Integer id : new ArrayList<>(rows.keySet())) if (!order.contains(id)) list.removeView(rows.remove(id).view);
    for (int at = 0; at < order.size(); at++) {
      View v = rows.get(order.get(at)).view;
      if (list.indexOfChild(v) == at) continue;
      list.removeView(v);
      list.addView(v, at);
    }
    Chat.Item last = first != null ? first : live == null ? answer(s.chat()) : null;
    Row begin = last == null || first == null && last.who != Chat.Who.ASSISTANT ? null : rows.get(last.id);
    View was = from;
    from = begin == null ? null : begin.view;
    if (from != was && (few || atEnd && !still.on)) toEnd(); // While somebody reads along, Still knows when to move.
    if (still.on) scroll.requestLayout(); // A word that fits its line changes no height, but may be the one to move on for.
    empty.setText(hint);
    empty.setVisibility(order.isEmpty() && !hint.isEmpty() ? VISIBLE : GONE);
  }

  /** The last bubble; of an answer in several the first of them. */
  private static Chat.Item answer(Chat c) {
    Chat.Item last = null;
    for (Chat.Item i : c.items) if (i.number != Chat.YOU && (last == null || !sameAnswer(last, i))) last = i;
    return last;
  }

  private static boolean sameAnswer(Chat.Item a, Chat.Item b) {
    return a.who == Chat.Who.ASSISTANT && b.who == Chat.Who.ASSISTANT && a.number == b.number && a.request.equals(b.request);
  }

  void toEnd() {
    atEnd = true;
    still.anew = true;
    if (still.on) {
      scroll.requestLayout();
      return;
    }
    scroll.post(this::follow);
  }

  /** A line more moves up gently; more than that is there at once. */
  private void follow() {
    if (!atEnd || still.on) return;
    int to = end(), by = to - scroll.getScrollY();
    if (by > 0 && by <= size * 4 * getResources().getDisplayMetrics().density && isShown()) scroll.smoothScrollTo(0, to);
    else scroll.scrollTo(0, to);
  }

  /** How far down what's new is: the end, but a long answer from its start. */
  private int end() {
    int bottom = Math.max(0, list.getHeight() - scroll.getHeight());
    return from != null && from.getParent() == list ? Math.min(bottom, Math.max(0, from.getTop() - ui.dp(2))) : bottom;
  }

  private void put(ChatHub.Shown s, int id, Chat.Item i, ChatSession.Live live) {
    String key = key(s, i);
    Row r = rows.get(id);
    if (r == null || !r.key.equals(key)) {
      Row old = r;
      r = row(s, i);
      r.key = key;
      if (old != null) r.item = i;
      if (old != null && old.pair != null && r.pair != null) {
        r.pair.most = old.pair.most;
        r.pair.wide = old.pair.wide;
      }
      place(id, r);
    }
    r.item = i;
    if (r.text != null) words(r, i, live);
  }

  private void place(int id, Row r) {
    Row old = rows.put(id, r);
    int at = old == null ? -1 : list.indexOfChild(old.view);
    if (at < 0) return;
    list.removeViewAt(at);
    list.addView(r.view, at);
  }

  /** What stands in the bubble: its text, and the words still being recognised at its end, the last three pale, as they may change. */
  private void words(Row r, Chat.Item i, ChatSession.Live live) {
    boolean own = live != null && live.on() == 0;
    String more = live == null || own ? "" : live.text(), moreTr = live == null || own ? "" : live.tr();
    String text = more.isEmpty() ? i.text : i.text + " " + more, tr = moreTr.isEmpty() ? i.tr : i.tr + " " + moreTr;
    String said = text + "\n|" + tr + "|" + (live != null) + size + still.on + i.trWaits + (i == waitsFor);
    if (said.equals(r.said)) return;
    r.said = said;
    if (r.pair != null) r.pair.still = still.on;
    if (r.original != null) r.original.setText(text);
    String main = r.original != null ? tr : text;
    if (r.pair != null) {
      boolean none = main.isEmpty(); // Its place is there already.
      r.pair.waits = none;
      r.original.setTextColor(none ? look.text() : look.muted()); // Nothing else to read there yet.
      r.text.setMaxLines(none ? 1 : Integer.MAX_VALUE);
      r.text.setEllipsize(none ? TextUtils.TruncateAt.END : null);
      if (none) {
        SpannableStringBuilder b = new SpannableStringBuilder(i.trWaits ? "…" : r.item == waitsFor ? tr("Translated once another language is heard") : "");
        b.setSpan(new ForegroundColorSpan(look.muted()), 0, b.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        r.text.setText(b);
        return;
      }
    }
    if (i.who == Chat.Who.ASSISTANT && !i.insert) r.text.setText(Markdown.shown(main, r.text.getTextSize(), look.muted(), look.soft()));
    else if (live == null) r.text.setText(main.strip());
    else {
      SpannableStringBuilder b = new SpannableStringBuilder(main);
      int at = b.length(), begin = Math.max(0, b.length() - (r.original != null ? live.tr() : live.text()).length());
      for (int n = 0; n < 3 && at > begin; n++) at = Math.max(begin, TextUtils.lastIndexOf(b, ' ', at - 1));
      b.setSpan(new ForegroundColorSpan(look.dim()), at, b.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
      r.text.setText(b);
    }
  }

  private static boolean lastOf(Chat c, Chat.Item i) {
    Chat.Item last = null;
    for (Chat.Item x : c.items) if (x.request.equals(i.request)) last = x;
    return last == i;
  }

  /** The last of those that were said during the same recording of the screen. */
  private static boolean keptLast(Chat c, Chat.Item i) {
    Chat.Item last = null;
    for (Chat.Item x : c.items) if (x.kept && x.video.equals(i.video) && x.who != Chat.Who.GAP) last = x;
    return last == i;
  }

  /** Everything about it but its words. */
  private String key(ChatHub.Shown s, Chat.Item i) {
    boolean last = lastOf(s.chat(), i);
    return i.who + "|" + i.number + "|" + (pairs(i) ? "pair" + still.on : "") + "|" + i.trFailed + "|" + i.request + i.sent + "|" + (i.kept ? keptLast(s.chat(), i) + "." + (ScreenVideo.get(getContext(), i.video) == null) : "") + "|" + i.why + "|" + i.heard + "|" + i.insert + (i.insert ? i.title + follows(s.chat(), i) : "") + "|" + small + s.live() + "|" + last + "|" + (last ? along(i) : "") + "|" + copies(s, i) + "|"
        + (i.who == Chat.Who.GAP ? hub.filling(s.id(), i) + "." + s.writing() + "." + i.from + "." + i.to : "") + "|" + (i.who == Chat.Who.ASSISTANT ? Robots.image(getContext(), i.number) + "." + Robots.color(getContext(), i.number) : "");
  }

  /** It goes on an answer: the robot stands beside the first of it only. */
  private static boolean follows(Chat c, Chat.Item i) {
    int at = c.index(i.id);
    return at > 0 && sameAnswer(c.items.get(at - 1), i);
  }

  /** A text an assistant made isn't in the chat: only a sign that it's there, and a tap shows it. */
  private View chip(ChatHub.Shown s, Chat.Item i) {
    LinearLayout line = ui.horizontal();
    line.setGravity(Gravity.TOP);
    line.setPadding(0, ui.dp(2), 0, ui.dp(small ? 2 : 4));
    if (!follows(s.chat(), i)) line.addView(robot(i.number), badge());
    ChatLook paper = ChatLook.paper();
    TextView t = ui.text(i.title.isEmpty() ? tr("Text") : i.title, size - 1.5f, paper.text());
    t.setTypeface(Ui.BOLD);
    t.setSingleLine(true);
    t.setEllipsize(TextUtils.TruncateAt.END);
    t.setGravity(Gravity.CENTER_VERTICAL);
    t.setPadding(ui.dp(9), 0, ui.dp(12), 0);
    t.setMinHeight(ui.dp(small ? 28 : 36));
    t.setBackground(ui.shape(paper.back(), paper.line(), 9));
    android.graphics.drawable.Drawable d = getContext().getDrawable(R.drawable.i_text).mutate();
    d.setTint(paper.muted());
    d.setBounds(0, 0, ui.dp(16), ui.dp(16));
    t.setCompoundDrawables(d, null, null, null);
    t.setCompoundDrawablePadding(ui.dp(6));
    t.setContentDescription(tr("Show the text: %1$s", i.title.isEmpty() ? tr("Text") : i.title));
    t.setOnClickListener(v -> actions.bubble(i, v));
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
    if (follows(s.chat(), i)) l.leftMargin = ui.dp(31);
    line.addView(t, l);
    return line;
  }

  /** The text on its sheet: only words, from edge to edge. */
  private Row page(Row w) {
    w.text = still(ui.text("", size, look.text()));
    w.text.setLineSpacing(0, small ? 1.05f : 1.15f);
    w.text.setPadding(0, 0, 0, ui.dp(2));
    w.text.setOnClickListener(v -> actions.bubble(w.item, v));
    w.view = w.text;
    w.view.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
    return w;
  }

  /** The names of what went along with this message. */
  private String along(Chat.Item i) {
    if (!i.person() || i.request.isEmpty()) return "";
    return files.computeIfAbsent(
        i.request + i.sent,
        k -> {
          StringBuilder b = new StringBuilder();
          if (i.videoMs > 0 && !i.sound) b.append(tr("Screen recording · %1$s", ChatRow.clock(i.videoMs)));
          for (Attachments.Item f : new Attachments(getContext()).of(i.request)) b.append(b.length() == 0 ? "" : ", ").append(f.lost() ? tr("%1$s (didn't get through)", f.name()) : f.name());
          return b.toString();
        });
  }

  private static Chat.Item item(ChatSession.Live l) {
    Chat.Item i = new Chat.Item();
    i.who = l.who();
    i.number = l.number();
    i.text = l.text();
    i.lang = l.lang();
    i.tr = l.tr();
    return i;
  }

  // ------------------------------------------------------------------ one bubble

  private Row row(ChatHub.Shown s, Chat.Item i) {
    Row w = new Row();
    w.item = i;
    if (i.who == Chat.Who.GAP) {
      w.view = gap(s, i);
      return w;
    }
    if (look.sheet()) return page(w);
    if (i.insert) {
      w.view = chip(s, i);
      return w;
    }
    boolean me = i.who == Chat.Who.ME, robot = i.who == Chat.Who.ASSISTANT;
    LinearLayout line = ui.horizontal();
    line.setGravity(me ? Gravity.END : Gravity.TOP);
    line.setPadding(0, ui.dp(small ? 2 : 3), 0, ui.dp(small ? 2 : 3));
    if (robot) line.addView(robot(i.number), badge());
    else if (!me) {
      TextView n = ui.text(String.valueOf(i.number), 11.5f, look.muted());
      n.setTypeface(Ui.BOLD);
      n.setGravity(Gravity.CENTER);
      n.setBackground(ui.shape(look.soft(), look.line(), 12));
      n.setContentDescription(tr("Person %1$d", i.number));
      line.addView(n, badge());
    }
    LinearLayout column = ui.vertical();
    LinearLayout bubble = ui.vertical();
    GradientDrawable back = ui.shape(me ? look.me() : robot ? look.bubble(Robots.color(getContext(), i.number)) : look.other(), 0, 12);
    float r = ui.dp(12), c = ui.dp(3);
    back.setCornerRadii(me ? new float[] {r, r, r, r, c, c, r, r} : new float[] {r, r, r, r, r, r, c, c});
    bubble.setBackground(back);
    bubble.setPadding(ui.dp(11), ui.dp(small ? 5 : 7), ui.dp(11), ui.dp(small ? 5 : 7));
    w.text = still(ui.text("", size, look.text()));
    if (pairs(i)) {
      w.original = still(ui.text("", size - 2.5f, look.muted()));
      bubble.addView(w.pair = new Pair(getContext(), w.original, w.text, ui.dp(small ? 3 : 5)), new LinearLayout.LayoutParams(-1, -2));
    } else {
      bubble.addView(w.text);
      w.text.setLineSpacing(0, small ? 1.05f : 1.12f);
    }
    // While it's recorded yours has its whole width at once: its words begin where they'll stay.
    boolean whole = me && (small || s.live()) || w.pair != null && still.on;
    // Beside a message its copy button; its place is free beside the others, so all are as wide.
    int side = small && s.live() ? 0 : ui.dp(small ? 34 : 40);
    boolean copies = copies(s, i);
    LinearLayout beside = ui.horizontal();
    beside.setGravity(Gravity.BOTTOM);
    LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(whole ? 0 : -2, -2, 1);
    if (me) {
      if (copies) beside.addView(copy(w, true), new LinearLayout.LayoutParams(side, side));
      else b.leftMargin = side;
    } else if (!copies) b.rightMargin = side;
    beside.addView(bubble, b);
    if (!me && copies) beside.addView(copy(w, false), new LinearLayout.LayoutParams(side, side));
    column.addView(beside, new LinearLayout.LayoutParams(whole ? -1 : -2, -2));
    ((LinearLayout.LayoutParams) beside.getLayoutParams()).gravity = me ? Gravity.END : Gravity.START;
    marks(s, i, column, me);
    bubble.setOnClickListener(v -> tapped(w, v));
    bubble.setOnLongClickListener(v -> tapped(w, v));
    if (robot && !small) links(w.text);
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
    line.addView(column, l);
    w.view = line;
    return w;
  }

  /** Original and translation in lines that take turns, so neither moves the other as they grow. While somebody reads along the place for a translation is there from the start. */
  private boolean pairs(Chat.Item i) {
    return !look.sheet() && i.person() && (!i.tr.isEmpty() || i.trWaits || still.on);
  }

  /** The bubble that says why it isn't translated yet. */
  private Chat.Item waitsFor;

  /** Nobody can say yet what yours goes into: told in the last bubble, where its translation will stand. */
  private void later(ChatHub.Shown s, List<Integer> order) {
    Row last = order.isEmpty() ? null : rows.get(order.get(order.size() - 1));
    Chat.Item was = waitsFor;
    waitsFor = last != null && last.pair != null && s.live() && !s.view().into().isEmpty() && s.view().theirs().isEmpty() && last.item.tr.isEmpty() && !last.item.trWaits && last.item.trFailed.isEmpty() ? last.item : null;
    if (was == waitsFor) return;
    for (Row r : rows.values()) if (r.pair != null && (r.item == was || r.item == waitsFor)) words(r, r.item, s.view() != null && s.view().live() != null && s.view().live().on() == (r == rows.get(LIVE) ? 0 : r.item.id) ? s.view().live() : null);
  }

  /**
   * The original, small, and its translation, each in its own lines, which take turns: as one gets
   * longer it fills its next line, and nothing of the other moves. While somebody reads along it never
   * gets lower, since the last words come and go.
   */
  private static final class Pair extends FrameLayout {
    private final TextView original, translation;
    private final int above, pitch, gap;
    boolean still, waits;
    /** How many lines it had when it was laid out this wide. */
    int most, wide;

    Pair(Context c, TextView original, TextView translation, int gap) {
      super(c);
      this.original = original;
      this.translation = translation;
      this.gap = gap;
      for (TextView t : new TextView[] {original, translation}) {
        t.setIncludeFontPadding(false);
        t.setFallbackLineSpacing(false); // Every line is as high, whatever letters are in it.
      }
      above = original.getPaint().getFontMetricsInt(null) + Math.round(gap / 3f);
      pitch = above + translation.getPaint().getFontMetricsInt(null) + gap;
      original.setLineHeight(pitch);
      translation.setLineHeight(pitch);
      addView(original, new LayoutParams(-1, -2));
      LayoutParams l = new LayoutParams(-1, -2);
      l.topMargin = above;
      addView(translation, l);
    }

    @Override
    protected void onMeasure(int width, int height) {
      super.onMeasure(width, height);
      setMeasuredDimension(getMeasuredWidth(), lines() * pitch - gap);
    }

    private int lines() {
      int lines = Math.max(1, Math.max(lines(original), translation.length() == 0 ? 0 : lines(translation)));
      return still && getMeasuredWidth() == wide ? Math.max(most, lines) : lines;
    }

    /** By its height: while it's measured, getLineCount can still be that of a narrower try, since Android remembers sizes and skips the measuring. */
    private int lines(TextView t) {
      return (t.getMeasuredHeight() - 2 + pitch - 1) / pitch;
    }

    /** Only now it's certain how wide it is: it can have been measured narrower on the way. */
    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
      super.onLayout(changed, l, t, r, b);
      most = lines();
      wide = getMeasuredWidth();
    }

    int pitch() {
      return pitch;
    }
  }

  /**
   * While somebody reads a translation along, what stands there keeps its place. The view moves on only
   * when a new bubble begins too far down for it, or when the words would run out of it; then so far
   * that there is room for the next ones. Folded there is room for a line or two: there it goes with
   * the line the translation is at, which comes behind the original. What changes further up, a translation that came late, moves
   * nothing below it. Scrolled up, it stays until you are back at the end.
   */
  private final class Still {
    boolean on, away, touched, anew;
    private int y, top, width;
    private View cur;

    void on(boolean is) {
      if (is == on) return;
      on = is;
      boolean reading = away;
      scroll.setVerticalFadingEdgeEnabled(!is); // It moves by whole lines, and the first one is read.
      away = touched = false;
      cur = null;
      anew = true;
      if (!is) {
        list.setMinimumHeight(0);
        atEnd = !reading;
      }
    }

    /** By your finger: up means reading there, back at the end means going along again. */
    void moved(int to) {
      if (touched) away = to < y - ui.dp(24);
    }

    /** The view of the row that is last; its bubble may have been built anew. */
    void place() {
      int H = scroll.getHeight();
      if (!on || H == 0 || list.getChildCount() == 0) return;
      View last = list.getChildAt(list.getChildCount() - 1);
      Row r = null;
      for (Row x : rows.values()) if (x.view == last) r = x;
      if (width != list.getWidth()) {
        boolean again = width != 0;
        width = list.getWidth();
        if (again) for (Row x : rows.values()) if (x.pair != null) x.pair.most = 0; // Its lines are others now.
      }
      boolean begins = cur == null || cur != last && list.indexOfChild(cur) >= 0;
      if (cur != null && cur != last && !begins) begins = last.getTop() > top + ui.dp(8); // Built anew, or gone.
      if (anew) away = false;
      int bottom = last.getBottom(), begin = last.getTop();
      if (!begins && begin != top && !away) go(y + begin - top, false);
      cur = last;
      top = begin;
      boolean low = H < ui.dp(150); // Folded: a pair or two.
      int room = r != null && r.pair != null ? 3 * r.pair.pitch() + ui.dp(24) : 0; // What a bubble usually takes.
      int line = Math.min(H, r != null && r.pair != null ? r.pair.pitch() + ui.dp(16) : last.getHeight()), to = y;
      int read = low && r != null && r.pair != null ? reads() : -1;
      if (read >= 0) to = read;
      else if (anew) to = Math.max(0, bottom - Math.round(H * (low ? 1 : 0.6f)));
      else if (begins && !low && begin + room > to + H) to = Math.max(0, Math.min(begin - ui.dp(3), begin + Math.max(room, H / 2) - H));
      if (read < 0 && bottom - to > H) to = low ? Math.max(begins ? begin : 0, bottom - line) : Math.max(to, bottom - Math.max(Math.round(H * 0.55f), line));
      if (r == null || r.pair == null) to = Math.min(to, Math.max(0, begin - ui.dp(3))); // An answer is read from its beginning.
      if (bottom < to + ui.dp(20)) to = Math.max(0, bottom - Math.round(H * 0.55f)); // What stood there is gone.
      if (read < 0 && to != y) to = Math.min(whole(to, (begins ? Math.max(begin + room, bottom) : bottom + room / 3) - H), Math.max(to, begin - ui.dp(3)));
      boolean first = anew;
      anew = false;
      if (away) room(Math.max(to, scroll.getScrollY()));
      else if (to != y) go(to, !first);
      else room(y);
    }

    /** So far that the line the translation is at is the last one that fits, and those before it can still be read; -1 without any. A new bubble counts from its first translated word on, or once it has more than one line without. */
    private int reads() {
      int at = -1;
      for (int n = 0; n < list.getChildCount(); n++)
        for (Row r : rows.values()) {
          if (r.pair == null || r.view != list.getChildAt(n)) continue;
          boolean later = r.pair.waits;
          int lines = Math.max(1, later ? r.pair.original.getLineCount() : r.pair.translation.getLineCount());
          if (at < 0 || !later || r.item == waitsFor || lines > 1) at = Math.max(0, top(r.pair) + Math.max(0, lines - Math.max(1, (scroll.getHeight() - ui.dp(1) + r.pair.gap) / r.pair.pitch)) * r.pair.pitch - ui.dp(1));
        }
      return at;
    }

    /** Not through the middle of a line: from its beginning, as long as that leaves the room it was moved for. */
    private int whole(int to, int least) {
      for (Row r : rows.values()) {
        if (r.pair == null || r.view.getParent() != list) continue;
        int top = top(r.pair), into = to - top + ui.dp(2);
        if (into <= 0 || into >= r.pair.getHeight()) continue;
        int line = top + into / r.pair.pitch * r.pair.pitch - ui.dp(2);
        return line >= least ? line : line + r.pair.pitch;
      }
      return to;
    }

    private int top(View v) {
      int y = 0;
      for (View x = v; x != list; x = (View) x.getParent()) y += x.getTop();
      return y;
    }

    /** Just so much room under it that it can stand there. */
    private void room(int at) {
      int need = at + scroll.getHeight();
      if (list.getMinimumHeight() == need) return;
      list.setMinimumHeight(need);
      // At once, not with the next pass: it is scrolled to before it's drawn.
      list.measure(MeasureSpec.makeMeasureSpec(list.getWidth(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
      list.layout(0, 0, list.getWidth(), list.getMeasuredHeight());
    }

    private void go(int to, boolean gently) {
      touched = false;
      y = Math.max(0, to);
      room(y);
      if (gently && isShown()) scroll.smoothScrollTo(0, y);
      else {
        scroll.scrollTo(0, y);
        scroll.smoothScrollBy(0, 0); // Ends one that was still under way.
      }
    }
  }

  /** While you talk, the few lines are for the words alone. */
  private boolean copies(ChatHub.Shown s, Chat.Item i) {
    return !(small && s.live()) && !s.chat().message(i, hub::name).isEmpty();
  }

  /** Yours is quieter: you rarely want your own message back. */
  private ImageView copy(Row w, boolean me) {
    ImageView v = new ImageView(getContext());
    v.setImageResource(R.drawable.i_copy);
    v.setColorFilter(me ? look.dim() : look.muted());
    int in = ui.dp((small ? 9 : 11) + (me ? 2 : 0));
    v.setPadding(in, in, in, in);
    v.setContentDescription(tr("Copy"));
    v.setTooltipText(tr("Copy"));
    v.setOnClickListener(x -> actions.copy(w.item, shown.message(w.item, hub::name)));
    return v;
  }

  private boolean tapped(Row w, View v) {
    if (small || w.item.id != 0) actions.bubble(w.item, v);
    return true;
  }

  /** A line that is full stays as it is, whatever comes after it. */
  private static TextView still(TextView t) {
    t.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE);
    t.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
    return t;
  }

  /** A tap on a link opens it; everywhere else it's a tap on the bubble. */
  private void links(TextView t) {
    t.setLinkTextColor(look.over(ChatLook.TRANSLATION));
    t.setOnTouchListener(
        (v, e) -> {
          Layout l = t.getLayout();
          if (l == null || !(t.getText() instanceof Spanned s) || e.getActionMasked() != MotionEvent.ACTION_DOWN && e.getActionMasked() != MotionEvent.ACTION_UP) return false;
          float x = e.getX() - t.getTotalPaddingLeft();
          int row = l.getLineForVertical(Math.round(e.getY() - t.getTotalPaddingTop()));
          if (x > l.getLineRight(row)) return false;
          int at = l.getOffsetForHorizontal(row, x);
          URLSpan[] link = s.getSpans(at, at, URLSpan.class);
          if (link.length == 0) return false;
          if (e.getActionMasked() == MotionEvent.ACTION_UP)
            try {
              getContext().startActivity(Link.view(link[0].getURL()));
            } catch (RuntimeException ex) {
              android.widget.Toast.makeText(getContext(), tr("No app opens web pages here."), android.widget.Toast.LENGTH_LONG).show();
            }
          return true;
        });
  }

  private LinearLayout.LayoutParams badge() {
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24));
    l.rightMargin = ui.dp(7);
    l.topMargin = ui.dp(3);
    return l;
  }

  private ImageView robot(int assistant) {
    ImageView v = new ImageView(getContext());
    v.setImageDrawable(Robots.drawable(getContext(), assistant, ChatLook.ON));
    v.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
    v.setBackground(ui.shape(Robots.color(getContext(), assistant), 0, 12));
    v.setContentDescription(hub.name(assistant));
    return v;
  }

  /** The small window says how this message stands in its line at the top (ChatPanel.fill): once is enough. */
  private static boolean above(ChatHub.Shown s, Chat.Item i) {
    if (s.live() || !s.problem().isEmpty()) return false;
    for (Chat.Item x : s.chat().items) if (x.insert && x.fresh) return false; // That line has other news.
    Chat.Item awaited = s.chat().awaited();
    return awaited != null && awaited.request.equals(i.request);
  }

  /** What there is to say about it: on its way, not there, not heard. */
  private void marks(ChatHub.Shown s, Chat.Item i, LinearLayout column, boolean me) {
    String text = "";
    boolean bad = false;
    if (i.person() && lastOf(s.chat(), i)) {
      String along = along(i);
      if (!along.isEmpty()) {
        TextView f = small("📎 " + along, look.muted());
        f.setSingleLine(true);
        f.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
        l.gravity = me ? Gravity.END : Gravity.START;
        column.addView(f, l);
      }
      if ((i.sent == Chat.Sent.SENDING || i.sent == Chat.Sent.THERE) && i.videoMs > 0 && !i.why.isEmpty()) text = sentence(i.why); // How far its video is, and what became of it there.
      else if (i.sent == Chat.Sent.SENDING) text = i.why.isEmpty() ? tr("On its way to %1$s…", hub.name(i.handedTo)) : tr("Goes to %1$s by itself: %2$s", hub.name(i.handedTo), i.why);
      if (i.sent == Chat.Sent.FAILED) {
        text = tr("%1$s: %2$s Tap to try again.", hub.name(i.handedTo), sentence(i.why));
        bad = true;
      }
      if (small && above(s, i)) text = "";
    }
    if (i.kept && (!small || !above(s, i))) text = !keptLast(s.chat(), i) ? "" : ScreenVideo.get(getContext(), i.video) == null ? tr("Not sent: the screen recording was deleted") : tr("Goes with the screen recording");
    if (!i.trFailed.isEmpty()) {
      text = tr("Not translated: %1$s Tap to try again.", sentence(i.trFailed));
      bad = true;
    }
    if (i.who == Chat.Who.ASSISTANT) text = i.heard.equals(Chat.MISSED) ? tr("Not read aloud") : i.heard.equals(Chat.PART) ? tr("Read aloud in part") : "";
    if (text.isEmpty()) return;
    TextView t = small(text, bad ? look.bad() : look.dim());
    if (bad) {
      t.setOnClickListener(v -> actions.again(i));
      t.setMinHeight(ui.dp(36));
      t.setGravity(Gravity.CENTER_VERTICAL);
    }
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
    l.gravity = me ? Gravity.END : Gravity.START;
    column.addView(t, l);
  }

  static String sentence(String why) {
    String w = why.trim();
    if (w.isEmpty()) return "";
    w = w.substring(0, 1).toUpperCase(java.util.Locale.getDefault()) + w.substring(1);
    return w.matches("(?s).*[.!?…]$") ? w : w + ".";
  }

  private TextView small(String text, int color) {
    TextView t = ui.text(text, 12, color);
    t.setPadding(ui.dp(4), ui.dp(3), ui.dp(4), 0);
    return t;
  }

  private View waitingRow(Chat.Item i) {
    LinearLayout line = ui.horizontal();
    line.setPadding(0, ui.dp(3), 0, ui.dp(3));
    line.addView(robot(i.handedTo), badge());
    TextView t = ui.text(i.why.isEmpty() ? "● ● ●" : tr("Waits: %1$s", i.why), i.why.isEmpty() ? 9 : 13, look.muted());
    t.setBackground(ui.shape(look.bubble(Robots.color(getContext(), i.handedTo)), 0, 12));
    t.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9));
    t.setContentDescription(tr("%1$s is answering", hub.name(i.handedTo)));
    line.addView(t);
    return line;
  }

  /** What a stretch says that isn't written down. now: it is being written down. */
  static String missing(ChatHub.Shown s, Chat.Item i, boolean now) {
    String length = AudioFiles.elapsed(Math.max(1, (i.to - i.from + 500) / 1000) * 1000);
    return s.live() ? tr("%1$s recorded without a connection. It's written down once there is one.", length)
        : now ? tr("%1$s is being written down…", length)
            : tr("%1$s isn't written down yet. %2$s Tap to try again.", length, sentence(i.why));
  }

  private View gap(ChatHub.Shown s, Chat.Item i) {
    boolean now = hub.filling(s.id(), i) || s.live();
    TextView t = ui.text(missing(s, i, now || s.writing()), 13, now || s.writing() ? look.muted() : look.bad());
    t.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
    t.setGravity(Gravity.CENTER);
    t.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
    if (!now) t.setOnClickListener(v -> actions.again(i));
    t.setLayoutParams(new ViewGroup.LayoutParams(-1, -2));
    return t;
  }
}
