package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * The row of buttons to a chat, the same in the window over other apps and full screen. While it's
 * recorded: stop, what is heard, translation, the assistants; with one chosen: translation, reading
 * aloud, sending by itself, Send. After that: what you can do with the text. As a bar it has how it
 * stands instead of the text, and only what is needed without it.
 */
final class ChatRow extends LinearLayout {
  interface Host {
    /** Over other apps: Insert, bigger, close. */
    boolean over();

    boolean expanded();

    void expand();

    /** Nothing but this row, without the text. */
    boolean bar();

    void bar(boolean want);

    /** How it stands, for the bar. */
    ChatPlaces.Line state(ChatHub.Shown s);

    void choose(int assistant);

    void close();

    void insert();

    /** The text is in view: what Insert takes can be read. */
    boolean text();

    /** Insert was tapped before the final text was there. */
    boolean inserting();

    void copy();

    void attach();

    /** A picture of what is on the screen, for what you send next. */
    void screenshot();

    /** The screen is recorded, or no more. */
    void screen(boolean on);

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
  private TextView timer, state, screenTimer;
  private View dot;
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

  /** The assistant a stopped chat is with: the one last asked. NOBODY without one. */
  static int with(Chat c) {
    int with = Chat.NOBODY;
    for (Chat.Item i : c.items) if (i.person() && i.handedTo != Chat.NOBODY) with = i.handedTo;
    return with;
  }

  void show(ChatHub.Shown s) {
    if (!s.id().equals(of)) {
      of = s.id();
      letGo = false;
    }
    if (host.bar()) {
      bar(s);
      return;
    }
    if (s.live()) {
      ChatSession.View v = s.view();
      ChatHub.Recording r = hub.now;
      boolean phone = r != null && r.phoneSound;
      int attached = new Attachments(getContext()).pending().size();
      String key = "live" + v.phase() + v.assistant() + v.aloud() + v.every() + v.into() + v.sending() + phone + host.expanded() + attached + Robots.offered(getContext()) + filming() + hub.screenOffered(s);
      if (!key.equals(built)) {
        built = key;
        removeAllViews();
        if (v.phase() == ChatSession.Phase.RECORDING) recording(s, v, phone, attached);
        else ending();
      }
      if (timer != null) timer.setText(clock(s.recordedMs()));
      screenTime();
      return;
    }
    int with = letGo ? Chat.NOBODY : with(s.chat());
    boolean any = s.chat().anyWords() || !s.chat().texts().isEmpty(), text = any && host.text();
    int attached = new Attachments(getContext()).pending().size() + new Attachments(getContext()).of(s.id()).size();
    String key = "over" + with + any + text + s.writing() + host.expanded() + host.inserting() + attached + Robots.offered(getContext()) + s.again();
    if (key.equals(built)) return;
    built = key;
    removeAllViews();
    timer = null;
    screenTimer = null;
    dot = null;
    stopped(with, any, text, attached);
  }

  static String clock(long ms) {
    long s = ms / 1000;
    return s >= 3600 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60);
  }

  // ------------------------------------------------------------------ the bar

  private void bar(ChatHub.Shown s) {
    ChatSession.View v = s.view();
    boolean recording = v != null && v.phase() == ChatSession.Phase.RECORDING;
    int with = s.live() ? v.assistant() : with(s.chat());
    int every = recording ? v.every() : 0;
    boolean phone = recording && hub.now != null && hub.now.phoneSound;
    int attached = recording ? new Attachments(getContext()).pending().size() : 0;
    String key = "bar" + s.live() + recording + with + (recording && v.sending()) + every + phone + attached + (recording && filming()) + (recording && hub.screenOffered(s));
    if (!key.equals(built)) {
      built = key;
      removeAllViews();
      screenTimer = null;
      if (recording) round(R.drawable.i_stop, tr("Stop"), ChatLook.ON, ChatLook.REC, x -> hub.stop(""));
      if (with != Chat.NOBODY) {
        View who = new View(getContext());
        who.setBackground(Robots.drawable(getContext(), with, look.over(Robots.color(getContext(), with))));
        who.setContentDescription(hub.name(with));
        LayoutParams l = new LayoutParams(ui.dp(24), ui.dp(24));
        l.leftMargin = ui.dp(6);
        addView(who, l);
      }
      LinearLayout about = ui.vertical();
      about.setGravity(Gravity.CENTER_VERTICAL);
      about.setPadding(ui.dp(8), 0, ui.dp(4), 0);
      timer = ui.text("", 13.5f, look.text());
      timer.setTypeface(Ui.BOLD);
      timer.setFontFeatureSettings("tnum");
      timer.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f); // The bar's height is fixed: a larger font would be cut off.
      LinearLayout time = ui.horizontal();
      time.addView(timer);
      if (every > 0) {
        TextView often = ui.text(every(every), 12.5f, look.muted());
        often.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        often.setContentDescription(tr("Sent by itself every %1$s. Change it or switch it off", every(every)));
        android.graphics.drawable.Drawable clock = getContext().getDrawable(R.drawable.i_clock).mutate();
        clock.setTint(look.muted());
        clock.setBounds(0, 0, ui.dp(13), ui.dp(13));
        often.setCompoundDrawables(clock, null, null, null);
        often.setCompoundDrawablePadding(ui.dp(3));
        often.setPadding(ui.dp(9), 0, 0, 0);
        time.addView(often);
      }
      if (phone) {
        ImageView sound = icon(R.drawable.i_sound, look.muted());
        sound.setContentDescription(tr("The phone's sound is heard too"));
        sound.setPadding(0, 0, 0, 0);
        LayoutParams l = new LayoutParams(ui.dp(14), ui.dp(14));
        l.leftMargin = ui.dp(9);
        l.gravity = Gravity.CENTER_VERTICAL;
        time.addView(sound, l);
      }
      about.addView(time);
      state = ui.text("", 12.5f, look.muted());
      state.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
      state.setIncludeFontPadding(false);
      about.addView(state);
      addView(about, new LayoutParams(0, -1, 1));
      if (recording) {
        camera(attached);
        screen(s);
        send(v);
      } else if (!s.live()) {
        round(R.drawable.i_mic, tr("Say more"), with == Chat.NOBODY ? look.text() : Robots.color(getContext(), with), 0, x -> host.more());
      }
      round(R.drawable.i_expand, tr("Show the text"), look.muted(), 0, x -> host.bar(false));
      if (!s.live()) round(R.drawable.i_close, tr("Close"), look.muted(), 0, x -> host.close());
    }
    ChatPlaces.Line l = host.state(s);
    timer.setText(clock(s.recordedMs()));
    screenTime();
    fit(l, recording);
    state.setEllipsize(l.end() ? android.text.TextUtils.TruncateAt.START : android.text.TextUtils.TruncateAt.END);
    state.setText(l.end() ? l.text() : ChatPanel.capital(l.text()));
    state.setTextColor(l.color());
    ((View) state.getParent()).setOnClickListener(x -> {
      if (l.tap() == null) host.bar(false);
      else l.tap().run();
    });
  }

  /** What goes wrong takes the time's line too, and so does an offer that needs it; what is longer still gets smaller letters. */
  private void fit(ChatPlaces.Line l, boolean recording) {
    View about = (View) state.getParent();
    int room = about.getWidth() - about.getPaddingLeft() - about.getPaddingRight();
    TextView of = state;
    if (room <= 0) post(() -> {
      if (of == state && host.bar() && about.getWidth() > 0) fit(l, recording);
    });
    android.text.TextPaint paint = new android.text.TextPaint(state.getPaint());
    paint.setTextSize(12.5f * getResources().getDisplayMetrics().density);
    String text = l.end() ? l.text() : ChatPanel.capital(l.text());
    boolean offer = !l.end() && l.tap() != null, bad = l.color() == look.bad();
    boolean time = recording && !bad && !(offer && room > 0 && paint.measureText(text) > room);
    boolean small = !time && !l.end() && room > 0 && android.text.StaticLayout.Builder.obtain(text, 0, text.length(), paint, room).build().getLineCount() > 2;
    ((View) timer.getParent()).setVisibility(time ? VISIBLE : GONE);
    state.setTextSize(TypedValue.COMPLEX_UNIT_DIP, small ? 10.5f : 12.5f);
    state.setLineSpacing(0, small ? 0.92f : 1); // Three lines in the bar's height.
    state.setSingleLine(time);
    if (!time) state.setMaxLines(small ? 3 : 2);
  }

  // ------------------------------------------------------------------ while it's recorded

  private void recording(ChatHub.Shown s, ChatSession.View v, boolean phone, int attached) {
    boolean chosen = v.assistant() != Chat.NOBODY;
    dot = new View(getContext());
    dot.setBackground(ui.shape(ChatLook.REC, 0, 5));
    dot.setTag(SPARE);
    LayoutParams d = new LayoutParams(ui.dp(9), ui.dp(9));
    d.leftMargin = ui.dp(3);
    d.rightMargin = ui.dp(5);
    addView(dot, d);
    timer = null;
    screenTimer = null;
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
    if (!chosen) sources(phone);
    // With an assistant chosen it goes on translating, so the way to switch it is there too.
    boolean on = !v.into().isEmpty();
    round(R.drawable.i_globe, on ? tr("Translation is on. Switch it off") : tr("Translate"), on ? ChatLook.ON : look.muted(), on ? ChatLook.TRANSLATION : 0, x -> {
      ChatHub.Recording r = hub.now;
      if (r != null) r.session.translate(!on);
    });
    if (host.over()) camera(attached);
    else attach(attached);
    screen(s);
    space();
    if (!chosen) robots(false, host::choose);
    else {
      int color = Robots.color(getContext(), v.assistant());
      robot(v.assistant(), true, false, tr("%1$s is in the chat. Tap to let go", hub.name(v.assistant())), x -> hub.choose(Chat.NOBODY));
      if (v.aloud()) pill(R.drawable.i_aloud, tr("Aloud"), tr("Answers are read aloud. Switch it off"), color, x -> hub.aloud(false));
      else round(R.drawable.i_aloud, tr("Read answers aloud"), color, 0, x -> hub.aloud(true));
      if (v.every() > 0) pill(R.drawable.i_clock, every(v.every()), tr("Sent by itself every %1$s. Change it or switch it off", every(v.every())), color, x -> often(x, v.every()));
      else round(R.drawable.i_clock, tr("Send by itself again and again"), color, 0, x -> often(x, 0));
      send(v);
    }
    window(chosen);
  }

  private void send(ChatSession.View v) {
    round(R.drawable.i_send, v.sending() ? tr("Sending…") : tr("Send to %1$s", hub.name(v.assistant())), v.sending() ? look.dim() : look.text(), 0, x -> {
      ChatHub.Recording r = hub.now;
      if (r == null) return;
      r.session.send(); // What was said just now may still be on its way.
    });
  }

  private void ending() {
    timer = null;
    screenTimer = null;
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
    if (hub.now != null && hub.now.screen != null) return tr("What you say now goes with the screen recording, when you send that");
    if (v.sending()) return tr("Sending…");
    if (v.live() == null && s.chat().unsent().isEmpty()) return "";
    java.util.List<String> words = SendWord.words(hub.prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND);
    // The assistant's own button is lit: beside what translates there is no room for its name.
    if (!v.into().isEmpty() && !s.writer().isEmpty()) return words.isEmpty() ? tr("%1$s translates · Tap Send", by(s)) : tr("%1$s translates · Say “%2$s” or tap Send", by(s), words.get(0));
    String who = hub.name(v.assistant());
    return words.isEmpty() ? tr("Tap Send and it goes to %1$s", who) : tr("Say “%1$s” or tap Send: it goes to %2$s", words.get(0), who);
  }

  /** The live service, without where its key is from. */
  private static String service(ChatHub.Shown s) {
    return s.writer().replaceFirst(" · .*", "");
  }

  /** What translates: Soniox by itself; beside the others a text model. */
  private static String by(ChatHub.Shown s) {
    return service(s).equals(TalkAccess.title(TalkAccess.SONIOX)) ? service(s) : "Qwen";
  }

  /** What translates, and between which languages; "" while nothing does. */
  static String translating(ChatHub.Shown s) {
    ChatSession.View v = s.view();
    if (v == null || v.into().isEmpty() || v.phase() != ChatSession.Phase.RECORDING || s.writer().isEmpty()) return "";
    String mine = Languages.of(v.into()).name(), who = service(s);
    boolean itself = who.equals(by(s));
    if (v.theirs().isEmpty()) return tr("Waiting for a language other than %1$s · %2$s translates", mine, by(s));
    String both = mine + " ⇄ " + Languages.of(v.theirs()).name();
    return itself ? tr("%1$s · %2$s translates", both, who) : tr("%1$s · %2$s writes, %3$s translates", both, who, "Qwen");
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

  private void stopped(int with, boolean any, boolean text, int attached) {
    if (text && host.over()) {
      pill(R.drawable.i_insert, host.inserting() ? tr("One moment…") : tr("Insert"), tr("Insert the text where the cursor is"), ChatLook.YOU, x -> host.insert());
      round(R.drawable.i_copy, tr("Copy"), look.text(), 0, x -> host.copy());
    }
    if (!host.over()) attach(attached);
    space();
    if (any)
      if (with == Chat.NOBODY) robots(true, a -> {
        letGo = false;
          hub.give(of, a);
      });
      else robot(with, true, false, tr("%1$s is in the chat. Tap to choose another", hub.name(with)), x -> {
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

  /** words: with what each is called, as far as there's room. */
  private void robots(boolean words, Pick then) {
    for (int a : Robots.offered(getContext())) robot(a, false, words, tr("Hand it to %1$s", hub.name(a)), v -> then.chosen(a));
  }

  private void robot(int a, boolean on, boolean word, String description, View.OnClickListener click) {
    int color = Robots.color(getContext(), a);
    ImageView v = new ImageView(getContext());
    v.setImageDrawable(Robots.drawable(getContext(), a, on ? ChatLook.ON : look.over(color)));
    v.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
    android.graphics.drawable.GradientDrawable back = ui.shape(on ? color : look.soft(), on ? 0 : Robots.mix(color, look.soft(), 0.6f), 17);
    if (!word) {
      v.setBackground(back);
      button(v, description, click);
      return;
    }
    LinearLayout l = ui.horizontal();
    l.setBackground(back);
    l.addView(v, new LayoutParams(ui.dp(34), ui.dp(34)));
    TextView t = ui.text(a == Chat.BUILT_IN ? tr("Built-in") : hub.name(a), 13, look.over(color));
    t.setTypeface(Ui.BOLD);
    t.setSingleLine(true);
    t.setPadding(0, 0, ui.dp(11), 0);
    t.setTag(a == Chat.BUILT_IN ? LAST : NAME);
    l.addView(t);
    l.setContentDescription(description);
    l.setTooltipText(description);
    l.setOnClickListener(click);
    addView(l, gap(new LayoutParams(-2, ui.dp(34))));
  }

  private void attach(int attached) {
    if (attached == 0) round(R.drawable.i_clip, tr("Attach something"), look.muted(), 0, v -> host.attach());
    else pill(R.drawable.i_clip, String.valueOf(attached), tr("%1$d attached. Change it", attached), ChatLook.YOU, v -> host.attach());
  }

  /** Each tap takes one; how many things go along stands on it. */
  private void camera(int attached) {
    Counted v = new Counted(getContext(), attached);
    v.setImageResource(R.drawable.i_camera);
    v.setColorFilter(attached == 0 ? look.muted() : ChatLook.ON);
    v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    v.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
    v.setBackground(ui.shape(attached == 0 ? look.soft() : ChatLook.YOU, attached == 0 ? look.line() : 0, 17));
    button(v, attached == 0 ? tr("Take a screenshot") : tr("%1$d attached. Take another screenshot", attached), x -> host.screenshot());
  }

  private boolean filming() {
    return hub.now != null && hub.now.screen != null;
  }

  private void screenTime() {
    if (screenTimer != null && hub.now != null) screenTimer.setText(clock(hub.now.screenMs.get()));
  }

  /** Records the screen; while it does, a red dot and the time, and a tap stops it. Full screen in the app there is only that: what it shows is this app. */
  private void screen(ChatHub.Shown s) {
    if (!filming()) {
      if (!host.over() || !hub.screenOffered(s)) return;
      round(R.drawable.i_record, tr("Record the screen"), look.muted(), 0, x -> host.screen(true));
      return;
    }
    LinearLayout l = ui.horizontal();
    l.setBackground(ui.shape(0xff4a1f1f, ChatLook.REC, 17));
    l.setPadding(ui.dp(8), 0, ui.dp(9), 0);
    View red = new View(getContext());
    red.setBackground(ui.shape(ChatLook.REC, 0, 5));
    l.addView(red, new LayoutParams(ui.dp(9), ui.dp(9)));
    screenTimer = ui.text("0:00", 13, 0xffffffff);
    screenTimer.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
    screenTimer.setTypeface(Ui.BOLD);
    screenTimer.setFontFeatureSettings("tnum");
    screenTimer.setSingleLine(true);
    screenTimer.setPadding(ui.dp(5), 0, 0, 0);
    l.addView(screenTimer);
    l.setContentDescription(tr("The screen is being recorded. Stop that"));
    l.setTooltipText(tr("The screen is being recorded. Stop that"));
    l.setOnClickListener(x -> host.screen(false));
    addView(l, gap(new LayoutParams(-2, ui.dp(34))));
  }

  /** A button with a small number at its corner: it stays as wide as without one, where the next tap is. */
  private static final class Counted extends ImageView {
    private final String number;
    private final float dp;
    private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

    Counted(Context c, int count) {
      super(c);
      number = count == 0 ? "" : String.valueOf(count);
      dp = c.getResources().getDisplayMetrics().density;
      paint.setTypeface(Ui.BOLD);
      paint.setTextSize(10 * dp);
      paint.setTextAlign(android.graphics.Paint.Align.CENTER);
    }

    @Override
    protected void onDraw(android.graphics.Canvas c) {
      super.onDraw(c);
      if (number.isEmpty()) return;
      float r = 7.5f * dp, x = getWidth() - r, y = r;
      paint.setColor(ChatLook.ON);
      c.drawCircle(x, y, r, paint);
      paint.setColor(ChatLook.YOU);
      c.drawText(number, x, y - (paint.ascent() + paint.descent()) / 2, paint);
    }
  }

  private void window() {
    window(false);
  }

  /** One button goes through the sizes. talk: with an assistant, the bar comes after the whole chat. */
  private void window(boolean talk) {
    if (!host.over()) return;
    if (talk && host.expanded()) round(R.drawable.i_bar, tr("Hide the text"), look.muted(), 0, v -> host.bar(true));
    else round(host.expanded() ? R.drawable.i_fold : R.drawable.i_expand, host.expanded() ? tr("Smaller") : tr("Show the whole chat"), look.muted(), 0, v -> host.expand());
    round(R.drawable.i_close, tr("Close"), look.muted(), 0, v -> host.close());
  }

  /** What goes first when the row is too narrow for all of it: the dot, the word beside a picture; then the assistants' names. */
  private static final Integer SPARE = 1, NAME = 2, LAST = 3;

  /** The width the row was made to fit. */
  private int fitted;

  @Override
  protected void onMeasure(int width, int height) {
    int room = MeasureSpec.getSize(width) - getPaddingLeft() - getPaddingRight();
    if (room != fitted) { // Wider again: what had to go is back.
      fitted = room;
      for (int i = 0; i < getChildCount(); i++) {
        for (Integer which : new Integer[] {SPARE, NAME, LAST}) {
          View spare = which.equals(getChildAt(i).getTag()) ? getChildAt(i) : getChildAt(i).findViewWithTag(which);
          if (spare != null) spare.setVisibility(VISIBLE);
        }
        if (getChildAt(i) instanceof ImageView) getChildAt(i).getLayoutParams().width = ui.dp(34);
      }
    }
    if (MeasureSpec.getMode(width) != MeasureSpec.UNSPECIFIED)
      for (Integer which : new Integer[] {SPARE, NAME, LAST})
        for (int i = 0; i < getChildCount() && needed() > room; i++) {
          View spare = which.equals(getChildAt(i).getTag()) ? getChildAt(i) : getChildAt(i).findViewWithTag(which);
          if (spare != null) spare.setVisibility(GONE);
        }
    // No button goes: all of them get a little narrower instead.
    int less = MeasureSpec.getMode(width) == MeasureSpec.UNSPECIFIED ? 0 : needed() - room, buttons = 0;
    for (int i = 0; i < getChildCount(); i++) if (getChildAt(i) instanceof ImageView) buttons++;
    if (less > 0 && buttons > 0)
      for (int i = 0; i < getChildCount(); i++)
        if (getChildAt(i) instanceof ImageView v) v.getLayoutParams().width = Math.max(ui.dp(27), v.getLayoutParams().width - (less + buttons - 1) / buttons);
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
    if (image == R.drawable.i_clock) v.setTag(SPARE); // Its time says enough.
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
