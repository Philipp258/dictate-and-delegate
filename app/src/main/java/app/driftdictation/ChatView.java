package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.StaticLayout;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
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
 * the window over other apps and full screen; whole, or only the newest bubble in two lines.
 */
final class ChatView extends FrameLayout {
  interface Actions {
    /** A bubble was tapped or held. */
    void bubble(Chat.Item i, View at);

    /** A mark under it was tapped: what it says is tried again. */
    void again(Chat.Item i);
  }

  private final Ui ui;
  private final ChatLook look;
  private final Actions actions;
  private final ChatHub hub;
  private final ScrollView scroll;
  private final LinearLayout list;
  private final LinearLayout newest;
  private final Map<Integer, View> rows = new HashMap<>();
  private final Map<Integer, String> shown = new HashMap<>();
  private float size = 15;
  private boolean atEnd = true;
  /** The last row, when it is an answer. */
  private View answer;
  private String newestKey = "";

  ChatView(Context context, ChatLook look, Actions actions) {
    super(context);
    ui = new Ui(context);
    this.look = look;
    this.actions = actions;
    hub = ChatHub.get(context);
    list = ui.vertical();
    list.setPadding(0, ui.dp(4), 0, ui.dp(8));
    scroll = new ScrollView(context);
    scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
    scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> atEnd = y >= end() - ui.dp(48));
    // What's new stays in view, unless you scrolled up to read.
    list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      if (b != ob && atEnd) scroll.post(() -> scroll.scrollTo(0, end()));
    });
    addView(scroll, new LayoutParams(-1, -1));
    newest = ui.vertical();
    newest.setGravity(Gravity.CENTER_VERTICAL);
    addView(newest, new LayoutParams(-1, -1));
    newest.setVisibility(GONE);
  }

  void size(float sp) {
    if (sp == size) return;
    size = sp;
    shown.clear();
    newestKey = "";
  }

  // ------------------------------------------------------------------ the whole chat

  void show(ChatHub.Shown s) {
    newest.setVisibility(GONE);
    scroll.setVisibility(VISIBLE);
    ChatSession.Live live = s.view() == null ? null : s.view().live();
    List<Integer> order = new ArrayList<>();
    boolean labels = false;
    for (Chat.Item i : s.chat().items) labels |= i.who == Chat.Who.OTHER;
    for (Chat.Item i : s.chat().items) {
      order.add(i.id);
      String key = key(s, i) + labels;
      if (!key.equals(shown.get(i.id))) put(i.id, row(s, i, null, false), key);
      // Its answer isn't there yet: a bubble with three dots stands for it.
      if (i.person() && i.sent == Chat.Sent.THERE && lastOf(s.chat(), i)) {
        int id = -1000 - i.id;
        order.add(id);
        String waiting = "wait" + i.why + i.handedTo;
        if (!waiting.equals(shown.get(id))) put(id, waitingRow(i), waiting);
      }
    }
    if (live != null) {
      order.add(0);
      String key = "live" + live;
      if (!key.equals(shown.get(0))) put(0, row(s, item(live), live, false), key);
    }
    for (Integer id : new ArrayList<>(rows.keySet()))
      if (!order.contains(id)) {
        list.removeView(rows.remove(id));
        shown.remove(id);
      }
    Chat.Item last = s.chat().last();
    answer = live == null && last != null && last.who == Chat.Who.ASSISTANT ? rows.get(last.id) : null;
    for (int at = 0; at < order.size(); at++) {
      View v = rows.get(order.get(at));
      if (list.indexOfChild(v) == at) continue;
      list.removeView(v);
      list.addView(v, at);
    }
  }

  void toEnd() {
    atEnd = true;
    scroll.post(() -> scroll.scrollTo(0, end()));
  }

  /** How far down what's new is: the end, but a long answer from its start. */
  private int end() {
    int bottom = Math.max(0, list.getHeight() - scroll.getHeight());
    return answer != null && answer.getParent() == list ? Math.min(bottom, answer.getTop()) : bottom;
  }

  private void put(int id, View v, String key) {
    View old = rows.put(id, v);
    shown.put(id, key);
    if (old == null) return;
    int at = list.indexOfChild(old);
    if (at < 0) return;
    list.removeViewAt(at);
    list.addView(v, at);
  }

  private static boolean lastOf(Chat c, Chat.Item i) {
    Chat.Item last = null;
    for (Chat.Item x : c.items) if (x.request.equals(i.request)) last = x;
    return last == i;
  }

  private String key(ChatHub.Shown s, Chat.Item i) {
    return i.who + "|" + i.number + "|" + i.text + "|" + i.tr + "|" + i.trWaits + "|" + i.trFailed + "|" + i.sent + "|" + i.why + "|" + i.open + "|" + i.heard + "|" + i.insert + "|"
        + (i.who == Chat.Who.GAP && hub.filling(s.id(), i)) + "|" + (i.who == Chat.Who.ASSISTANT ? Robots.image(getContext(), i.number) + "." + Robots.color(getContext(), i.number) : "") + "|" + lastOf(s.chat(), i);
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

  // ------------------------------------------------------------------ only the newest

  /** One bubble in the space of two lines. item null: nothing yet, hint says what to do. fresh: so many answers you haven't seen. */
  void showNewest(ChatHub.Shown s, Chat.Item item, ChatSession.Live live, String hint, List<Chat.Item> fresh, int lines, Runnable seeFresh) {
    scroll.setVisibility(GONE);
    newest.setVisibility(VISIBLE);
    String key = (item == null ? "none" + hint : live != null ? "live" + live : key(s, item)) + "|" + fresh.size() + "|" + lines + "|" + getWidth();
    if (key.equals(newestKey)) return;
    newestKey = key;
    newest.removeAllViews();
    if (item == null) {
      TextView t = ui.text(hint, size - 1, look.muted());
      t.setMaxLines(lines);
      t.setEllipsize(TextUtils.TruncateAt.END);
      t.setPadding(ui.dp(4), 0, ui.dp(4), 0);
      newest.addView(t);
      return;
    }
    LinearLayout all = ui.horizontal();
    if (!fresh.isEmpty()) {
      int color = Robots.color(getContext(), fresh.get(0).number);
      LinearLayout pill = ui.horizontal();
      pill.setPadding(ui.dp(7), ui.dp(5), ui.dp(10), ui.dp(5));
      pill.setBackground(ui.shape(color, 0, 14));
      ImageView r = new ImageView(getContext());
      r.setImageDrawable(Robots.drawable(getContext(), fresh.get(0).number, ChatLook.ON));
      pill.addView(r, new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)));
      TextView t = ui.text(tr("%1$d new", fresh.size()), 12.5f, ChatLook.ON);
      t.setTypeface(Ui.BOLD);
      t.setPadding(ui.dp(4), 0, 0, 0);
      t.setSingleLine(true);
      pill.addView(t);
      pill.setContentDescription(tr("%1$s answered. Show it", hub.name(fresh.get(0))));
      pill.setOnClickListener(v -> seeFresh.run());
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
      l.rightMargin = ui.dp(8);
      all.addView(pill, l);
    }
    preview = lines;
    View row = row(s, item, live, true);
    preview = 0;
    all.addView(row, new LinearLayout.LayoutParams(0, -2, 1));
    newest.addView(all);
  }

  /** Lines a bubble may take now, 0 as many as it needs. */
  private int preview;

  // ------------------------------------------------------------------ one bubble

  private View row(ChatHub.Shown s, Chat.Item i, ChatSession.Live live, boolean one) {
    if (i.who == Chat.Who.GAP) return gap(s, i);
    boolean me = i.who == Chat.Who.ME, robot = i.who == Chat.Who.ASSISTANT;
    LinearLayout line = ui.horizontal();
    line.setGravity(me ? Gravity.END : Gravity.TOP);
    line.setPadding(0, one ? 0 : ui.dp(3), 0, one ? 0 : ui.dp(3));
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
    bubble.setPadding(ui.dp(11), ui.dp(one ? 5 : 7), ui.dp(11), ui.dp(one ? 5 : 7));
    boolean translated = !i.tr.isEmpty();
    if (translated) {
      TextView o = ui.text(fit(i.text, one, one ? 1 : 0, robot, size - 2.5f), size - 2.5f, look.muted());
      if (one) lines(o, 1);
      bubble.addView(o);
    }
    int lines = one ? translated ? 1 : preview : 0;
    TextView t = ui.text(live != null ? unfinished(fit(translated ? i.tr : i.text, one, lines, false, size), look) : fit(translated ? i.tr : i.text, one, lines, robot, size), size, look.text());
    t.setLineSpacing(0, one ? 1f : 1.12f);
    if (one) lines(t, lines);
    bubble.addView(t);
    if (i.trWaits && !translated && !one) bubble.addView(small(tr("Translating…"), look.dim()));
    column.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
    ((LinearLayout.LayoutParams) bubble.getLayoutParams()).gravity = me ? Gravity.END : Gravity.START;
    if (!one) marks(s, i, column, me);
    if (live == null) {
      bubble.setOnClickListener(v -> actions.bubble(i, v));
      bubble.setOnLongClickListener(v -> {
        actions.bubble(i, v);
        return true;
      });
    }
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
    if (me) l.leftMargin = ui.dp(one ? 0 : 44);
    else l.rightMargin = ui.dp(one ? 0 : 28);
    line.addView(column, l);
    return line;
  }

  private void lines(TextView t, int n) {
    t.setMaxLines(n);
    t.setEllipsize(TextUtils.TruncateAt.END);
  }

  /** What's said is shown by its end, a text by its beginning. */
  private CharSequence fit(String text, boolean one, int lines, boolean start, float sp) {
    if (!one || lines == 0) return text;
    String flat = text.replaceAll("\\s+", " ").trim();
    int width = getWidth() - ui.dp(22 + 34);
    if (start || width <= 0) return flat;
    TextView probe = ui.text("", sp, 0);
    String tail = flat;
    for (int cut = 0; cut < 400; cut++) {
      if (StaticLayout.Builder.obtain(tail, 0, tail.length(), probe.getPaint(), width).setAlignment(Layout.Alignment.ALIGN_NORMAL).build().getLineCount() <= lines) return tail;
      // Whole words, more at once while it's far too long.
      String bare = tail.startsWith("…") ? tail.substring(1) : tail;
      int from = Math.max(1, bare.length() > 240 ? bare.length() - 200 : 1), space = bare.indexOf(' ', from);
      if (space < 0) return tail;
      tail = "…" + bare.substring(space + 1);
    }
    return tail;
  }

  /** The words still being recognised: the last three stay pale, as they may change. */
  private static CharSequence unfinished(CharSequence text, ChatLook look) {
    SpannableStringBuilder b = new SpannableStringBuilder(text);
    int at = b.length();
    for (int n = 0; n < 3 && at > 0; n++) at = Math.max(0, TextUtils.lastIndexOf(b, ' ', at - 1));
    b.setSpan(new ForegroundColorSpan(look.dim()), at, b.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
    return b;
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

  /** What there is to say about it: on its way, not there, not heard. */
  private void marks(ChatHub.Shown s, Chat.Item i, LinearLayout column, boolean me) {
    String text = "";
    boolean bad = false;
    if (i.person() && lastOf(s.chat(), i)) {
      if (i.sent == Chat.Sent.SENDING) text = i.why.isEmpty() ? tr("On its way to %1$s…", hub.name(i.handedTo)) : tr("Goes to %1$s by itself: %2$s", hub.name(i.handedTo), i.why);
      if (i.sent == Chat.Sent.FAILED) {
        text = tr("%1$s: %2$s Tap to try again.", hub.name(i.handedTo), sentence(i.why));
        bad = true;
      }
    }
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

  /** Sound that isn't written down. */
  private View gap(ChatHub.Shown s, Chat.Item i) {
    boolean now = hub.filling(s.id(), i) || s.live();
    long seconds = Math.max(1, (i.to - i.from + 500) / 1000);
    String what =
        s.live() ? tr("%1$s recorded without a connection. It's written down once there is one.", AudioFiles.elapsed(seconds * 1000))
            : now || s.writing() ? tr("%1$s is being written down…", AudioFiles.elapsed(seconds * 1000))
                : tr("%1$s isn't written down yet. %2$s Tap to try again.", AudioFiles.elapsed(seconds * 1000), sentence(i.why));
    TextView t = ui.text(what, 13, now || s.writing() ? look.muted() : look.bad());
    t.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
    t.setGravity(Gravity.CENTER);
    t.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
    if (preview > 0) lines(t, preview);
    if (!now) t.setOnClickListener(v -> actions.again(i));
    t.setLayoutParams(new ViewGroup.LayoutParams(-1, -2));
    return t;
  }
}
