package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import java.util.List;

/**
 * The row of buttons to a chat, the same in the window over other apps and full screen. While it's
 * recorded: stop, what is heard, translation, the assistants; with one chosen: reading aloud, sending
 * by itself, Send. After that: what you can do with the text.
 */
final class ChatRow extends LinearLayout {
  interface Host {
    /** Over other apps: Insert, bigger, close. */
    boolean over();

    boolean expanded();

    void expand();

    void close();

    void insert();

    /** Insert was tapped before the final text was there. */
    boolean inserting();

    void copy();

    void attach();

    /** Goes on recording in this chat. */
    void more();

    void phoneSound(boolean on);
  }

  /** Seconds. */
  private static final int[] EVERY = {10, 30, 60, 180};

  private final Ui ui;
  private final ChatLook look;
  private final Host host;
  private final ChatHub hub;
  private String built = "";
  private TextView timer;
  private View dot;
  /** Which of the texts is shown, counted from the newest. */
  private int earlier;
  /** The assistant used before was let go of: all of them are offered again. */
  private boolean letGo;
  private String of = "";

  ChatRow(Context context, ChatLook look, Host host) {
    super(context);
    ui = new Ui(context);
    this.look = look;
    this.host = host;
    hub = ChatHub.get(context);
    setGravity(Gravity.CENTER_VERTICAL);
  }

  /** The text Insert and Copy take (⇄ the one before): an assistant's, or your last message while it has no answer; null: all that was said. */
  Chat.Item text(ChatHub.Shown s) {
    List<Chat.Item> texts = texts(s.chat());
    if (texts.isEmpty()) return null;
    return texts.get(texts.size() - 1 - Math.floorMod(earlier, texts.size()));
  }

  /** What there is to insert, oldest first: the answers, and what you handed over since, until it's answered. */
  private static List<Chat.Item> texts(Chat c) {
    List<Chat.Item> texts = c.texts();
    Chat.Item awaited = texts.isEmpty() ? null : c.awaited();
    if (awaited != null) texts.add(awaited);
    return texts;
  }

  void newest() {
    earlier = 0;
  }

  /** The assistant a stopped chat is with: the one last asked. NOBODY without one. */
  static int with(Chat c) {
    int with = Chat.NOBODY;
    for (Chat.Item i : c.items) if (i.person() && i.handedTo != Chat.NOBODY) with = i.handedTo;
    return with;
  }

  void show(ChatHub.Shown s) {
    if (!s.id().equals(of)) {
      of = s.id();
      earlier = 0;
      letGo = false;
    }
    if (s.live()) {
      ChatSession.View v = s.view();
      ChatHub.Recording r = hub.now;
      boolean phone = r != null && r.phoneSound;
      int attached = new Attachments(getContext()).pending().size();
      String key = "live" + v.phase() + v.assistant() + v.aloud() + v.every() + v.into() + v.sending() + phone + host.expanded() + attached + Robots.offered(getContext());
      if (!key.equals(built)) {
        built = key;
        removeAllViews();
        if (v.phase() == ChatSession.Phase.RECORDING) recording(v, phone, attached);
        else ending();
      }
      if (timer != null) timer.setText(clock(s.recordedMs()));
      return;
    }
    List<Chat.Item> texts = texts(s.chat());
    int with = letGo ? Chat.NOBODY : with(s.chat());
    boolean any = s.chat().anyWords() || !texts.isEmpty();
    int attached = new Attachments(getContext()).pending().size() + new Attachments(getContext()).of(s.id()).size();
    String key = "over" + with + any + texts.size() + s.writing() + host.expanded() + host.inserting() + attached + Robots.offered(getContext()) + s.again();
    if (key.equals(built)) return;
    built = key;
    removeAllViews();
    timer = null;
    dot = null;
    stopped(with, any, texts.size(), attached);
  }

  static String clock(long ms) {
    long s = ms / 1000;
    return s >= 3600 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60);
  }

  // ------------------------------------------------------------------ while it's recorded

  private void recording(ChatSession.View v, boolean phone, int attached) {
    boolean chosen = v.assistant() != Chat.NOBODY;
    dot = new View(getContext());
    dot.setBackground(ui.shape(ChatLook.REC, 0, 5));
    dot.setTag(SPARE);
    LayoutParams d = new LayoutParams(ui.dp(9), ui.dp(9));
    d.leftMargin = ui.dp(3);
    d.rightMargin = ui.dp(5);
    addView(dot, d);
    timer = null;
    if (!chosen || !host.over()) {
      timer = ui.text("0:00", 13.5f, look.text());
      timer.setTypeface(Ui.BOLD);
      timer.setFontFeatureSettings("tnum");
      timer.setSingleLine(true);
      LayoutParams t = new LayoutParams(-2, -2);
      t.rightMargin = ui.dp(5);
      addView(timer, t);
    }
    round(R.drawable.i_stop, tr("Stop"), ChatLook.ON, ChatLook.REC, x -> hub.stop(""));
    if (!chosen) {
      sources(phone);
      boolean on = !v.into().isEmpty();
      round(R.drawable.i_globe, on ? tr("Translation is on. Switch it off") : tr("Translate"), on ? ChatLook.ON : look.muted(), on ? ChatLook.TRANSLATION : 0, x -> {
        ChatHub.Recording r = hub.now;
        if (r != null) r.session.translate(!on);
      });
    }
    if (!host.over()) attach(attached);
    space();
    if (!chosen) robots(a -> hub.choose(a));
    else {
      int color = Robots.color(getContext(), v.assistant());
      robot(v.assistant(), true, tr("%1$s is in the chat. Tap to let go", hub.name(v.assistant())), x -> hub.choose(Chat.NOBODY));
      if (v.aloud()) pill(R.drawable.i_aloud, tr("Aloud"), tr("Answers are read aloud. Switch it off"), color, x -> hub.aloud(false));
      else round(R.drawable.i_aloud, tr("Read answers aloud"), color, 0, x -> hub.aloud(true));
      if (v.every() > 0) pill(R.drawable.i_clock, every(v.every()), tr("Sent by itself every %1$s. Change it or switch it off", every(v.every())), color, x -> often(x, v.every()));
      else round(R.drawable.i_clock, tr("Send by itself again and again"), color, 0, x -> often(x, 0));
      round(R.drawable.i_send, v.sending() ? tr("Sending…") : tr("Send to %1$s", hub.name(v.assistant())), v.sending() ? look.dim() : look.text(), 0, x -> {
        ChatHub.Recording r = hub.now;
        if (r != null) r.session.send();
      });
    }
    window();
  }

  private void ending() {
    timer = null;
    dot = null;
    TextView t = ui.text(tr("Writing down the last words…"), 13, look.muted());
    t.setPadding(ui.dp(6), 0, 0, 0);
    addView(t, new LayoutParams(0, -2, 1));
    window();
  }

  /** How what you say gets to the assistant that is chosen, while something is there to send; "" else. */
  static String how(ChatHub hub, ChatHub.Shown s) {
    ChatSession.View v = s.view();
    if (v == null || v.assistant() == Chat.NOBODY || v.phase() != ChatSession.Phase.RECORDING) return "";
    if (v.sending()) return tr("Sending…");
    if (v.live() == null && s.chat().unsent().isEmpty()) return "";
    java.util.List<String> words = SendWord.words(hub.prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND);
    String who = hub.name(v.assistant());
    return words.isEmpty() ? tr("Tap Send and it goes to %1$s", who) : tr("Say “%1$s” or tap Send: it goes to %2$s", words.get(0), who);
  }

  /** What it hears is one thing with two sides: the microphone, always, and the phone's own sound. */
  private void sources(boolean phone) {
    LinearLayout pill = ui.horizontal();
    pill.setBackground(ui.shape(look.soft(), look.line(), 17));
    pill.setClipToOutline(true);
    ImageView mic = icon(R.drawable.i_mic, ChatLook.ON), sound = icon(R.drawable.i_sound, phone ? ChatLook.ON : look.muted());
    mic.setBackgroundColor(ChatLook.YOU);
    mic.setContentDescription(tr("The microphone is heard"));
    if (phone) sound.setBackgroundColor(ChatLook.YOU);
    sound.setContentDescription(phone ? tr("The phone's sound is heard too. Switch it off") : tr("Hear what the phone plays, too"));
    sound.setOnClickListener(v -> host.phoneSound(!phone));
    pill.addView(mic, new LayoutParams(ui.dp(29), ui.dp(34)));
    pill.addView(sound, new LayoutParams(ui.dp(31), ui.dp(34)));
    addView(pill, gap(new LayoutParams(-2, ui.dp(34))));
  }

  private static String every(int seconds) {
    return seconds % 60 == 0 ? tr("%1$d min", seconds / 60) : tr("%1$d s", seconds);
  }

  /** How often it goes by itself; the ✕ switches it off. */
  private void often(View at, int now) {
    LinearLayout list = ui.horizontal();
    list.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
    list.setBackground(ui.shape(0xff000000 | look.card(), look.line(), 20));
    PopupWindow w = new PopupWindow(list, -2, -2, true);
    for (int m : EVERY) {
      TextView t = ui.text(every(m), 14, m == now ? ChatLook.ON : look.text());
      t.setTypeface(Ui.MEDIUM);
      t.setGravity(Gravity.CENTER);
      t.setMinHeight(ui.dp(40));
      t.setPadding(ui.dp(11), 0, ui.dp(11), 0);
      if (m == now) t.setBackground(ui.shape(ChatLook.YOU, 0, 15));
      t.setOnClickListener(
          v -> {
            w.dismiss();
            hub.every(m);
          });
      list.addView(t);
    }
    if (now > 0) {
      ImageView off = icon(R.drawable.i_close, look.text());
      off.setContentDescription(tr("Don't send by itself any more"));
      off.setOnClickListener(
          v -> {
            w.dismiss();
            hub.every(0);
          });
      list.addView(off, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(40)));
    }
    w.setOutsideTouchable(true);
    try {
      list.measure(0, 0);
      // The window over other apps is small and a popup can't leave it on some phones: above the row when there's room.
      w.showAsDropDown(at, at.getWidth() - list.getMeasuredWidth(), ui.dp(4));
    } catch (RuntimeException ex) {
      // No popup there: the next one instead, and off after the last.
      int next = EVERY[0];
      for (int i = 0; i < EVERY.length; i++) if (EVERY[i] == now) next = i + 1 < EVERY.length ? EVERY[i + 1] : 0;
      hub.every(next);
    }
  }

  // ------------------------------------------------------------------ after Stop

  private void stopped(int with, boolean any, int texts, int attached) {
    if (any) {
      if (host.over()) pill(R.drawable.i_insert, host.inserting() ? tr("One moment…") : tr("Insert"), tr("Insert the text where the cursor is"), ChatLook.YOU, x -> host.insert());
      if (host.over()) round(R.drawable.i_copy, tr("Copy"), look.text(), 0, x -> host.copy());
      else pill(R.drawable.i_copy, tr("Copy"), tr("Copy the text"), ChatLook.YOU, x -> host.copy());
      if (texts > 1) round(R.drawable.i_swap, tr("Show the text before"), look.text(), 0, x -> {
        earlier++;
        hub.changed();
      });
    }
    if (!host.over()) attach(attached);
    space();
    if (any)
      if (with == Chat.NOBODY) robots(a -> {
        letGo = false;
        earlier = 0;
        hub.give(of, a);
      });
      else robot(with, true, tr("%1$s is in the chat. Tap to choose another", hub.name(with)), x -> {
        letGo = true;
        hub.changed();
      });
    if (with != Chat.NOBODY || !any || !host.over()) round(R.drawable.i_mic, tr("Say more"), with == Chat.NOBODY ? look.text() : Robots.color(getContext(), with), 0, x -> host.more());
    window();
  }

  // ------------------------------------------------------------------ parts

  private interface Pick {
    void chosen(int assistant);
  }

  private void robots(Pick then) {
    for (int a : Robots.offered(getContext())) robot(a, false, tr("Hand it to %1$s", hub.name(a)), v -> then.chosen(a));
  }

  private void robot(int a, boolean on, String description, View.OnClickListener click) {
    int color = Robots.color(getContext(), a);
    ImageView v = new ImageView(getContext());
    v.setImageDrawable(Robots.drawable(getContext(), a, on ? ChatLook.ON : look.over(color)));
    v.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
    v.setBackground(ui.shape(on ? color : look.soft(), on ? 0 : Robots.mix(color, look.soft(), 0.6f), 17));
    button(v, description, click);
  }

  private void attach(int attached) {
    if (attached == 0) round(R.drawable.i_clip, tr("Attach something"), look.muted(), 0, v -> host.attach());
    else pill(R.drawable.i_clip, String.valueOf(attached), tr("%1$d attached. Change it", attached), ChatLook.YOU, v -> host.attach());
  }

  private void window() {
    if (!host.over()) return;
    round(host.expanded() ? R.drawable.i_fold : R.drawable.i_expand, host.expanded() ? tr("Smaller") : tr("Show the whole chat"), look.muted(), 0, v -> host.expand());
    round(R.drawable.i_close, tr("Close"), look.muted(), 0, v -> host.close());
  }

  /** What goes first when the row is too narrow for all of it: the dot, the word beside a picture. */
  private static final Object SPARE = new Object();

  @Override
  protected void onMeasure(int width, int height) {
    int room = MeasureSpec.getSize(width) - getPaddingLeft() - getPaddingRight();
    for (int i = 0; i < getChildCount(); i++) {
      View spare = getChildAt(i).getTag() == SPARE ? getChildAt(i) : getChildAt(i).findViewWithTag(SPARE);
      if (spare == null || spare.getVisibility() == GONE) continue;
      if (MeasureSpec.getMode(width) == MeasureSpec.UNSPECIFIED || needed() <= room) break;
      spare.setVisibility(GONE);
    }
    super.onMeasure(width, height);
  }

  private int needed() {
    int sum = 0;
    for (int i = 0; i < getChildCount(); i++) {
      View v = getChildAt(i);
      LayoutParams l = (LayoutParams) v.getLayoutParams();
      if (v.getVisibility() == GONE || l.weight > 0) continue;
      int w = l.width;
      if (w < 0) {
        v.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
        w = v.getMeasuredWidth();
      }
      sum += w + l.leftMargin + l.rightMargin;
    }
    return sum;
  }

  private void space() {
    addView(new View(getContext()), new LayoutParams(0, 1, 1));
  }

  private ImageView icon(int image, int color) {
    ImageView v = new ImageView(getContext());
    v.setImageResource(image);
    v.setColorFilter(color);
    v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    v.setPadding(ui.dp(5), ui.dp(8), ui.dp(5), ui.dp(8));
    return v;
  }

  private void round(int image, String description, int color, int fill, View.OnClickListener click) {
    ImageView v = icon(image, color);
    v.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
    v.setBackground(ui.shape(fill == 0 ? look.soft() : fill, fill == 0 ? look.line() : 0, 17));
    button(v, description, click);
  }

  private void button(ImageView v, String description, View.OnClickListener click) {
    v.setContentDescription(description);
    v.setTooltipText(description);
    v.setOnClickListener(click);
    addView(v, gap(new LayoutParams(ui.dp(34), ui.dp(34))));
  }

  private void pill(int image, String text, String description, int fill, View.OnClickListener click) {
    LinearLayout l = ui.horizontal();
    l.setBackground(ui.shape(fill, 0, 17));
    l.setPadding(ui.dp(9), 0, ui.dp(11), 0);
    ImageView v = new ImageView(getContext());
    v.setImageResource(image);
    v.setColorFilter(ChatLook.ON);
    l.addView(v, new LayoutParams(ui.dp(17), ui.dp(17)));
    TextView t = ui.text(text, 13.5f, ChatLook.ON);
    t.setTypeface(Ui.BOLD);
    t.setSingleLine(true);
    t.setPadding(ui.dp(5), 0, 0, 0);
    if (image == R.drawable.i_aloud) t.setTag(SPARE);
    l.addView(t);
    l.setContentDescription(description);
    l.setTooltipText(description);
    l.setOnClickListener(click);
    addView(l, gap(new LayoutParams(-2, ui.dp(34))));
  }

  private LayoutParams gap(LayoutParams l) {
    l.leftMargin = l.rightMargin = ui.dp(host.over() ? 2 : 3);
    return l;
  }
}
