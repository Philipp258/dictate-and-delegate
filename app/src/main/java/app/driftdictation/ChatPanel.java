package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The small window over other apps: one row of buttons and the last lines of the chat. Its size never
 * changes by itself; the expand button shows more of it, as high and as wide as you drag it. While you
 * talk with an assistant the same button then makes it a bar without the chat: how it stands or the
 * words you are saying, Stop and Send. It never takes the
 * focus, so the cursor stays in the app you're in.
 */
final class ChatPanel implements ChatRow.Host {
  /** Nothing goes on any more: the window goes by itself after this long without a touch, later while an answer is awaited. */
  static final long IDLE_MS = 60_000, WAIT_MS = 5 * 60_000, INSERTED_MS = 8_000;
  /** Insert waits this long for the final text, then takes the live one. */
  static final long FINAL_MS = 4000;
  /** The row, a line about how it stands, and three lines of the text or the chat with their head. */
  private static final int WHOLE = 158;
  /** The bar's height; and how much narrower it is while you talk: it has no Close button then, and the size button stays where it was. */
  private static final int BAR = 52, NARROWER = 38;
  private static final String LEFT = "chatX", TOP = "chatY", HEIGHT = "chatHeight", WIDTH = "chatWidth", AS_BAR = "chatBar";

  private final Context context;
  private final ChatHub hub;
  private final Ui ui;
  private final ChatLook look = ChatLook.over();
  private final SharedPreferences prefs;
  private final WindowManager windows;
  private final WindowManager.LayoutParams at;
  private final Drag box;
  private final ChatRow row;
  /** What became of a recording of the screen: the window is higher by this line while it waits for you. */
  private final ScreenLine screen;
  private boolean waits;
  private final ChatPlaces places;
  private final TextView problem;
  private final LinearLayout bottom;
  private final TextView clip;
  private final Handler main = new Handler(Looper.getMainLooper());
  private static final ExecutorService INSERTER = Executors.newSingleThreadExecutor(r -> new Thread(r, "insert"));
  private boolean on, expanded, inserting;
  /** wantsBar: you chose the bar for this chat. talk: an assistant is in the chat, or was at Stop; the bar needs both. bar: the window is one now. */
  private boolean wantsBar, talk, bar, live;
  /** Another service writes than the chosen one: the bar tells it for this long before your words take the line again. */
  private static final long INSTEAD_MS = 6000;
  private String instead = "";
  private long insteadAt;
  /** The stretch without live text the bar told last, and since when. */
  private String missed = "";
  private long missedAt;
  /** A second tap right after it became the bar, or the text again, would hit another button than the one you see. */
  private static final long SETTLE_MS = 400;
  private long resized = -SETTLE_MS;
  private String message = "", of = "";
  private boolean messageBad;
  /** Where a tap on it leads; null where it always does. */
  private Runnable messageTap;
  private boolean shooting;
  /** The answer you tapped "new" for. */
  private int peek;
  /** What has come so far (answers, the final text): something new counts like a touch. */
  private String had = "";
  private TalkAccessibility.Inserted inserted;
  private long touched = android.os.SystemClock.elapsedRealtime();
  private final Runnable idle = this::idle;

  ChatPanel(Context context, ChatHub hub) {
    this.context = context;
    this.hub = hub;
    prefs = hub.prefs;
    ui = new Ui(context);
    windows = context.getSystemService(WindowManager.class);
    box = new Drag(context);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setBackground(ui.shape(look.back(), look.line(), 18));
    box.setPadding(ui.dp(8), ui.dp(7), ui.dp(8), ui.dp(6));
    row = new ChatRow(context, look, this);
    box.addView(row, new LinearLayout.LayoutParams(-1, ui.dp(38)));
    screen = new ScreenLine(context, look);
    box.addView(screen, new LinearLayout.LayoutParams(-1, -2));
    problem = ui.text("", 12.5f, look.bad());
    problem.setSingleLine(true);
    problem.setEllipsize(TextUtils.TruncateAt.END);
    problem.setPadding(ui.dp(4), 0, ui.dp(4), 0);
    problem.setGravity(Gravity.CENTER_VERTICAL);
    box.addView(problem, new LinearLayout.LayoutParams(-1, ui.dp(20)));
    places = new ChatPlaces(context, look, true, new ChatPlaces.Actions() {
      public void bubble(Chat.Item i, View v) {
        if (!expanded) open();
      }

      public void again(Chat.Item i) {
        ChatPanel.again(ChatPanel.this.hub, of, i);
      }

      public void copy(Chat.Item i, String text) {
        DictationService.copy(context, text);
        hub.took(i);
        say(tr("Copied"), false);
      }

      public void sheet() {
        if (!expanded) open();
      }
    });
    places.size(14.5f);
    box.addView(places, new LinearLayout.LayoutParams(-1, 0, 1));
    bottom = ui.horizontal();
    clip = ui.text("", 12.5f, look.muted());
    clip.setCompoundDrawablePadding(ui.dp(4));
    clip.setGravity(Gravity.CENTER_VERTICAL);
    clip.setPadding(ui.dp(4), 0, ui.dp(8), 0);
    clip.setOnClickListener(v -> attach());
    android.graphics.drawable.Drawable d = context.getDrawable(R.drawable.i_clip).mutate();
    d.setTint(look.muted());
    d.setBounds(0, 0, ui.dp(17), ui.dp(17));
    clip.setCompoundDrawables(d, null, null, null);
    bottom.addView(clip, new LinearLayout.LayoutParams(ui.dp(90), -1));
    FrameLayout edge = new FrameLayout(context);
    View grip = new View(context);
    grip.setBackground(ui.shape(look.line(), 0, 2));
    edge.addView(grip, new FrameLayout.LayoutParams(ui.dp(44), ui.dp(4), Gravity.CENTER));
    edge.setContentDescription(tr("Drag to change the height"));
    size(edge, false);
    bottom.addView(edge, new LinearLayout.LayoutParams(0, -1, 1));
    ImageView full = new ImageView(context);
    full.setImageResource(R.drawable.i_open);
    full.setColorFilter(look.muted());
    full.setPadding(ui.dp(26), ui.dp(6), ui.dp(6), ui.dp(6));
    full.setContentDescription(tr("Open it in the app"));
    full.setOnClickListener(v -> open());
    bottom.addView(full, new LinearLayout.LayoutParams(ui.dp(50), -1));
    View corner = new Corner(context, look.muted());
    corner.setContentDescription(tr("Drag to change the size"));
    size(corner, true);
    bottom.addView(corner, new LinearLayout.LayoutParams(ui.dp(40), -1));
    box.addView(bottom, new LinearLayout.LayoutParams(-1, ui.dp(30)));
    at =
        new WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT);
    at.gravity = Gravity.TOP | Gravity.LEFT;
    at.setTitle("Dictate & Delegate");
  }

  /** Dragged anywhere between its buttons; a tap still reaches them. */
  private final class Drag extends LinearLayout {
    private float x, y;
    private int fromX, fromY;
    /** early: this touch began too soon after the size changed; none of it counts. */
    private boolean moving, early;
    private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();

    Drag(Context c) {
      super(c);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
      if (e.getActionMasked() == MotionEvent.ACTION_DOWN) early = android.os.SystemClock.elapsedRealtime() - resized < SETTLE_MS;
      return early || super.dispatchTouchEvent(e);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
      touch();
      if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
        x = e.getRawX();
        y = e.getRawY();
        fromX = at.x;
        fromY = at.y;
        moving = false;
      }
      // In the open chat a drag scrolls it; everywhere else it moves the window.
      if (expanded && y - top() > row.getBottom()) return false;
      return e.getActionMasked() == MotionEvent.ACTION_MOVE && Math.hypot(e.getRawX() - x, e.getRawY() - y) > slop;
    }

    private int top() {
      int[] on = new int[2];
      getLocationOnScreen(on);
      return on[1];
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
      if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
        if (!moving && Math.hypot(e.getRawX() - x, e.getRawY() - y) <= slop) return true;
        moving = true;
        at.x = fromX + Math.round(e.getRawX() - x);
        at.y = fromY + Math.round(e.getRawY() - y);
        place();
      } else if (e.getActionMasked() == MotionEvent.ACTION_UP && moving) prefs.edit().putInt(LEFT, at.x).putInt(TOP, at.y).apply();
      return true;
    }
  }

  /** Two short lines across the corner, as windows have them. */
  private static final class Corner extends View {
    private final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final float dp;

    Corner(Context c, int color) {
      super(c);
      dp = c.getResources().getDisplayMetrics().density;
      line.setColor(color);
      line.setStrokeWidth(2 * dp);
      line.setStrokeCap(android.graphics.Paint.Cap.ROUND);
    }

    @Override
    protected void onDraw(android.graphics.Canvas c) {
      float x = getWidth() - 5 * dp, y = getHeight() - 5 * dp;
      c.drawLine(x - 12 * dp, y, x, y - 12 * dp, line);
      c.drawLine(x - 5 * dp, y, x, y - 5 * dp, line);
    }
  }

  /** wide: also its width. */
  private void size(View edge, boolean wide) {
    float[] from = new float[4];
    edge.setOnTouchListener(
        (v, e) -> {
          touch();
          if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            from[0] = e.getRawY();
            from[1] = at.height;
            from[2] = e.getRawX();
            from[3] = at.width;
          } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
            SharedPreferences.Editor to = prefs.edit().putInt(HEIGHT, Math.round(from[1] + e.getRawY() - from[0]));
            if (wide && Math.abs(e.getRawX() - from[2]) > ui.dp(6)) to.putInt(WIDTH, Math.round(from[3] + e.getRawX() - from[2]));
            to.apply();
            place();
          }
          return true;
        });
  }

  /** Always whole on the screen. */
  private void place() {
    Rect b = windows.getCurrentWindowMetrics().getBounds();
    int most = b.width() - ui.dp(12), wide = Math.min(most, Math.max(ui.dp(320), prefs.getInt(WIDTH, ui.dp(480))));
    at.width = bar ? Math.min(wide, ui.dp(480)) - (live ? ui.dp(NARROWER) : 0) : wide;
    at.height = bar ? ui.dp(BAR) : expanded ? Math.max(ui.dp(190), Math.min(prefs.getInt(HEIGHT, ui.dp(340)), Math.round(b.height() * 0.8f))) : ui.dp(WHOLE);
    at.height += screen.high();
    at.x = Math.max(0, Math.min(at.x, b.width() - at.width));
    at.y = Math.max(ui.dp(28), Math.min(at.y, b.height() - at.height - ui.dp(24)));
    if (on) windows.updateViewLayout(box, at);
  }

  /** Where you put it, whatever its size was since. */
  private void placeAgain() {
    at.x = prefs.getInt(LEFT, ui.dp(6));
    at.y = prefs.getInt(TOP, Math.round(windows.getCurrentWindowMetrics().getBounds().height() * 0.12f));
    place();
  }

  void touch() {
    touched = android.os.SystemClock.elapsedRealtime();
  }

  /** While the screen is recorded this window is a still, black place in the video: its clock and your words would count as news there, and the chat isn't what you show. */
  private void secure(boolean now) {
    int flags = now ? at.flags | WindowManager.LayoutParams.FLAG_SECURE : at.flags & ~WindowManager.LayoutParams.FLAG_SECURE;
    if (flags == at.flags) return;
    at.flags = flags;
    if (on) windows.updateViewLayout(box, at);
  }

  // ------------------------------------------------------------------ following the chat

  /** Shown while there is a chat for it, unless the chat is open full screen. */
  void update() {
    String id = hub.shown;
    if (hub.now != null && hub.now.id.equals(of)) talk = hub.now.session.view().assistant() != Chat.NOBODY; // Also while it's full screen.
    boolean want = !id.isEmpty() && !ChatActivity.front(id) && !ChatService.picking && !AttachActivity.open && android.provider.Settings.canDrawOverlays(context);
    ChatHub.Shown s = want ? hub.of(id) : null;
    if (s == null) {
      hide();
      return;
    }
    if (!id.equals(of)) {
      of = id;
      message = "";
      peek = 0;
      inserted = null;
      inserting = false;
      expanded = false;
      wantsBar = s.live() && prefs.getBoolean(AS_BAR, false);
      talk = false;
      missed = "";
      touch();
    }
    boolean was = bar, wasLive = live;
    live = s.live();
    if (live) talk = s.view().assistant() != Chat.NOBODY;
    else if (!talk) wantsBar = false; // Its text is in view: it stays there when an assistant gets it.
    bar = wantsBar && talk;
    int higher = screen.high();
    waits = screen.show(s);
    secure(hub.now != null && hub.now.screen != null);
    if (on && (bar != was || bar && live != wasLive || screen.high() != higher)) {
      resized = android.os.SystemClock.elapsedRealtime();
      placeAgain();
    }
    if (!on) {
      placeAgain();
      try {
        windows.addView(box, at);
        on = true;
      } catch (RuntimeException ex) {
        hub.log("chat: the window didn't open: " + ex);
        return;
      }
    }
    news(s);
    ChatHub.Told told = hub.told(id);
    if (told != null) say(told.text(), told.bad(), new Attachments(context).pending().isEmpty() ? null : this::attach);
    fill(s);
    if (inserting && !s.writing()) insertNow(s);
    main.removeCallbacks(idle);
    if (!s.live()) main.postDelayed(idle, 1000);
  }

  /** An answer, the final text or a failure came: from then on there is time to read it. */
  private void news(ChatHub.Shown s) {
    StringBuilder has = new StringBuilder(s.id()).append(s.writing());
    for (Chat.Item i : s.chat().items)
      if (i.who == Chat.Who.ASSISTANT) has.append(' ').append(i.id).append('.').append(i.text.length());
      else if (i.sent == Chat.Sent.FAILED) has.append(" !").append(i.request);
    if (!had.contentEquals(has)) touch();
    had = has.toString();
  }

  /** So much higher it is for what waits in it, px: for the tests' pictures. */
  int line() {
    return screen.high();
  }

  /** What it looks like, for the tests' pictures. */
  View look(ChatHub.Shown s, boolean whole, boolean asBar) {
    expanded = whole;
    bar = asBar;
    live = s.live();
    of = s.id();
    waits = screen.show(s);
    place();
    fill(s);
    return box;
  }

  private void fill(ChatHub.Shown s) {
    ChatPlaces.Line wrong = wrong(s);
    whole(wrong != null && !message.isEmpty() && messageBad);
    problem.setEllipsize(TextUtils.TruncateAt.END);
    if (wrong == null || bar) problem.setVisibility(View.GONE);
    else line(wrong);
    places.setVisibility(bar ? View.GONE : View.VISIBLE);
    bottom.setVisibility(expanded && !bar ? View.VISIBLE : View.GONE);
    int attached = new Attachments(context).pending().size();
    clip.setText(attached == 0 ? tr("Attach") : String.valueOf(attached));
    hub.seenNow.add(s.id());
    if (bar) places.show(s, true, null, hint(s)); // Not seen, but it knows what came.
    else fill(s, wrong == null);
    row.show(s);
  }

  /** Why something you tapped didn't work is there in whole, over the text for its few seconds; all else is one line. */
  private void whole(boolean now) {
    if (now == (problem.getMaxLines() > 1)) return;
    problem.setSingleLine(!now);
    if (now) problem.setMaxLines(4);
    problem.getLayoutParams().height = now ? LinearLayout.LayoutParams.WRAP_CONTENT : ui.dp(20);
    problem.requestLayout();
  }

  /** What went wrong, or what was just done; null nothing. */
  private ChatPlaces.Line wrong(ChatHub.Shown s) {
    String wrong = message.isEmpty() ? s.problem() : message;
    if (wrong.isEmpty() && s.writing() && !s.waits().isEmpty()) wrong = tr("Trying again: %1$s", s.waits());
    if (!wrong.isEmpty())
      // Where there is nothing to try again a tap on the bar brings the text back, not the whole app over what you look at.
      return new ChatPlaces.Line(wrong, message.isEmpty() || messageBad ? look.bad() : ChatLook.TRANSLATION, !message.isEmpty() && messageTap != null ? messageTap : bar && !s.again() ? null : () -> {
        again();
        if (s.again() && s.live()) hub.now.session.again();
        else if (s.again()) hub.finalAgain(s.id());
        else open();
      });
    // A message that failed is told also while you go on talking.
    Chat.Item last = s.live() ? s.chat().awaited() : null;
    return last == null || last.sent != Chat.Sent.FAILED ? null : new ChatPlaces.Line(failed(last), look.bad(), () -> {
      again();
      hub.sendAgain(s.id(), last.request);
    });
  }

  /** Tried again, the bar's line says something else at once: a second tap on it would bring the text back. */
  private void again() {
    if (bar) resized = android.os.SystemClock.elapsedRealtime();
  }

  /** For the bar: the words you are saying, else how it stands. An answer never stands there. */
  @Override
  public ChatPlaces.Line state(ChatHub.Shown s) {
    ChatPlaces.Line wrong = wrong(s);
    if (wrong != null) return wrong;
    // What happens now, then what waits for you, then that nothing does.
    if (s.live() && s.view().phase() != ChatSession.Phase.RECORDING) return muted(tr("Writing down the last words…"));
    if (s.live() && s.view().sending()) return muted(tr("Sending…"));
    if (!s.instead().equals(instead)) {
      instead = s.instead();
      insteadAt = android.os.SystemClock.elapsedRealtime();
    }
    if (!instead.isEmpty() && android.os.SystemClock.elapsedRealtime() - insteadAt < INSTEAD_MS) return muted(instead);
    String words = s.live() ? ChatPlaces.saying(s, hub.now != null && hub.now.screen != null ? hub.now.screen.id : "") : "";
    if (!words.isEmpty()) return new ChatPlaces.Line(words, look.text(), null, true);
    if (s.live() && s.view().speaking()) return muted(tr("Reading aloud"));
    if (s.live() && s.view().line() == SpeechLine.State.CONNECTING) return muted(tr("Connecting… it's recording already."));
    Chat.Item awaited = s.chat().awaited();
    if (awaited != null) return places.state(s, awaited);
    Chat.Item failed = null, ready = null, answered = null, gap = null;
    for (Chat.Item i : s.chat().items)
      if (i.who == Chat.Who.GAP) gap = i;
      else if (i.person() && i.sent == Chat.Sent.FAILED) failed = i;
      else if (i.who == Chat.Who.ASSISTANT && i.fresh)
        if (i.insert) ready = i;
        else if (!i.heard.equals(Chat.HEARD)) answered = i;
    // What came last stands first; a failure older than that waits until you have seen it.
    int newest = Math.max(ready == null ? -1 : s.chat().items.indexOf(ready), answered == null ? -1 : s.chat().items.indexOf(answered));
    if (failed != null && s.chat().items.indexOf(failed) > newest) {
      String request = failed.request;
      return new ChatPlaces.Line(failed(failed), look.bad(), () -> {
        again();
        hub.sendAgain(s.id(), request);
      });
    }
    // A stretch without text is named for a moment, and after Stop once more, then for as long as nothing else waits for you.
    String key = gap == null ? "" : gap.id + (s.live() ? "" : " stopped");
    if (gap != null && !missed.equals(key) && (!s.live() || newest < 0)) {
      missed = key;
      missedAt = android.os.SystemClock.elapsedRealtime();
      main.postDelayed(hub::changed, INSTEAD_MS + 50); // After Stop nothing else draws it anew.
    }
    boolean named = gap != null && missed.equals(key) && android.os.SystemClock.elapsedRealtime() - missedAt < INSTEAD_MS;
    if (gap != null && !s.live() && (named || newest < 0)) {
      boolean now = s.writing() || hub.filling(s.id(), gap);
      return new ChatPlaces.Line(ChatView.missing(s, gap, now), now ? look.muted() : look.bad(), now ? null : () -> {
        again();
        hub.fill(s.id());
      });
    }
    if (ready != null) {
      int id = ready.id;
      return new ChatPlaces.Line(ready.title.isEmpty() ? tr("A text is ready. Show it") : tr("%1$s is ready. Show it", ready.title), ChatLook.YOU, () -> {
        wantsBar = false;
        places.version(id);
      });
    }
    if (answered != null)
      return new ChatPlaces.Line(tr("%1$s answered. Show it", hub.name(answered)), look.over(Robots.color(context, answered.number)), () -> {
        wantsBar = false;
        places.toChat();
      });
    if (!s.live()) return muted(s.chat().anyWords() ? tr("Stopped. It's in the history.") : hint(s));
    if (named) return muted(ChatView.missing(s, gap, true));
    String how = s.instead().isEmpty() ? ChatRow.translating(s) : s.instead();
    return muted(how.isEmpty() ? tr("Listening") : how);
  }

  private ChatPlaces.Line muted(String text) {
    return new ChatPlaces.Line(text, look.muted(), null);
  }

  static String hint(ChatHub.Shown s) {
    return s.live() ? s.view().line() == SpeechLine.State.CONNECTING ? tr("Connecting… it's recording already.") : tr("Say something. It's written down here.")
        : s.writing() ? tr("Writing it down…") : discarded(s) ? capital(tr("you discarded the audio; nothing was written down or sent.")) : heardNothing(s) ? tr("No speech recognized.") : tr("No text yet");
  }

  private static boolean discarded(ChatHub.Shown s) {
    return s.entry() != null && s.entry().json.optString("status").equals("audio discarded");
  }

  static String capital(String t) {
    return t.substring(0, 1).toUpperCase(java.util.Locale.getDefault()) + t.substring(1);
  }

  /** Without a word because there was none: not when writing it down or saving it failed. */
  private static boolean heardNothing(ChatHub.Shown s) {
    String status = s.entry() == null ? "" : s.entry().json.optString("status");
    return status.equals("no speech") || s.problem().isEmpty();
  }

  /** The text or the chat. free: nothing is wrong, so there is room to say how it stands. */
  private void fill(ChatHub.Shown s, boolean free) {
    ChatSession.Live live = s.view() == null ? null : s.view().live();
    Chat c = s.chat();
    Chat.Item first = peek != 0 ? c.get(peek) : null, last = c.last();
    places.show(s, !expanded, first, hint(s));
    Chat.Item text = places.text() ? places.shown(s) : null;
    // A text made with the answer stands after it as one line: the answer itself is what is seen here.
    for (int i = c.items.size() - 1; i >= 0 && last.insert; i--) last = c.items.get(i);
    Chat.Item seen = places.text() ? text : first != null ? first : live == null ? last : null;
    List<Chat.Item> fresh = new ArrayList<>();
    Chat.Item ready = null;
    for (Chat.Item i : c.items)
      if (i.who == Chat.Who.ASSISTANT && i.fresh)
        if (i.insert) ready = i;
        else fresh.add(i);
    if (expanded || seen != null && seen.fresh && (places.text() || !seen.insert)) {
      if (places.text()) ready = null;
      else fresh.clear();
      places.seen(s);
    }
    String how = !s.live() ? "" : s.instead().isEmpty() || s.view().sending() ? ChatRow.how(hub, s) : s.instead();
    if (how.isEmpty()) how = ChatRow.translating(s);
    if (expanded && !places.text()) { // All of it is there, and a dot where there's more.
      // While somebody reads along the line is always there: coming and going it would push the text about.
      if (free && s.live() && !s.view().into().isEmpty() && !how.isEmpty()) line(muted(how));
      return;
    }
    if (!free) return;
    if (ready != null && !places.text()) {
      int id = ready.id;
      line(new ChatPlaces.Line(ready.title.isEmpty() ? tr("A text is ready. Show it") : tr("%1$s is ready. Show it", ready.title), ChatLook.YOU, () -> places.version(id)));
      return;
    }
    Chat.Item awaited = s.live() ? null : c.awaited();
    ChatPlaces.Line about = awaited != null ? places.state(s, awaited) : places.beside(s);
    if (about != null) {
      problem.setEllipsize(s.live() ? TextUtils.TruncateAt.START : TextUtils.TruncateAt.END);
      line(about);
      return;
    }
    if (!fresh.isEmpty()) {
      int newest = fresh.get(fresh.size() - 1).id;
      line(new ChatPlaces.Line(tr("%1$s answered. Show it", hub.name(fresh.get(fresh.size() - 1))), look.over(Robots.color(context, fresh.get(fresh.size() - 1).number)), () -> {
        if (places.text()) {
          places.toChat();
          return;
        }
        peek = newest;
        main.postDelayed(() -> {
          peek = 0;
          hub.changed();
        }, 12_000);
        hub.changed();
      }));
    } else if (!how.isEmpty()) line(muted(how));
  }

  /** What stands between the row and the chat. */
  private void line(ChatPlaces.Line l) {
    problem.setText(l.text());
    problem.setTextColor(l.color());
    problem.setOnClickListener(l.tap() == null ? null : v -> {
      touch();
      l.tap().run();
    });
    problem.setClickable(l.tap() != null);
    problem.setVisibility(View.VISIBLE);
  }

  private String failed(Chat.Item i) {
    return tr("%1$s: %2$s Tap to try again.", hub.name(i.handedTo), ChatView.sentence(i.why));
  }

  private void idle() {
    if (!on || hub.shown.isEmpty()) return;
    ChatHub.Shown s = hub.of(hub.shown);
    if (s == null || s.live()) return;
    news(s);
    boolean waits = this.waits || s.writing() || inserting || !s.problem().isEmpty();
    for (Chat.Item i : s.chat().items) waits |= i.person() && (i.sent == Chat.Sent.SENDING || i.sent == Chat.Sent.THERE || i.sent == Chat.Sent.FAILED);
    long quiet = android.os.SystemClock.elapsedRealtime() - touched;
    if (quiet >= (waits ? WAIT_MS : inserted != null && message.equals(tr("Inserted")) ? INSERTED_MS : IDLE_MS)) {
      hub.close(s.id());
      if (!this.waits) hub.leftFailed(s.id()); // Else that was told.
    }
    else main.postDelayed(idle, 1000);
  }

  void hide() {
    main.removeCallbacks(idle);
    if (!of.isEmpty() && !ChatActivity.front(of)) hub.seenNow.remove(of);
    if (!on) return;
    on = false;
    windows.removeView(box);
  }

  static void again(ChatHub hub, String id, Chat.Item i) {
    if (i.who == Chat.Who.GAP) hub.fill(id);
    else if (!i.trFailed.isEmpty()) {
      if (hub.now != null && hub.now.id.equals(id)) hub.now.session.translateAgain(i.id);
      else hub.translateAgain(id, i.id);
    } else if (i.sent == Chat.Sent.FAILED) hub.sendAgain(id, i.request);
  }

  // ------------------------------------------------------------------ the row

  @Override
  public boolean over() {
    return true;
  }

  @Override
  public boolean expanded() {
    return expanded;
  }

  @Override
  public boolean bar() {
    return bar;
  }

  @Override
  public void bar(boolean want) {
    prefs.edit().putBoolean(AS_BAR, want).apply();
    wantsBar = want;
    expanded = false;
    peek = 0;
    hub.changed();
  }

  /** Chosen here, its text is in view: it stays there. */
  @Override
  public void choose(int assistant) {
    wantsBar = false;
    hub.choose(assistant);
  }

  @Override
  public void expand() {
    expanded = !expanded;
    peek = 0;
    place();
    if (expanded) places.toEnd();
    hub.changed();
  }

  @Override
  public void close() {
    if (hub.now != null && hub.now.id.equals(of)) Toast.makeText(context, tr("Stopped. It's in the history."), Toast.LENGTH_SHORT).show();
    hub.close(of);
  }

  private void open() {
    context.startActivity(ChatActivity.open(context, of).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  @Override
  public void attach() {
    context.startActivity(new Intent(context, AttachActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  /** The window is out of the way for this long before the picture is taken: two frames, also on a slow phone. */
  private static final long AWAY_MS = 120;
  /** The app's own pages need a little longer until they can be seen: Android draws them anew. */
  private static final long UNCOVER_MS = 350;
  private static final int STARTING_TRIES = 10;
  private static final long STARTING_MS = 300;

  @Override
  public void screenshot() {
    if (shooting) return; // One after the other; while it is taken the window isn't to be seen.
    if (TalkAccessibility.instance == null && !TalkAccessibility.enabled(context)) {
      notAllowed(false);
      return;
    }
    shooting = true;
    touch();
    if (TalkAccessibility.instance == null) say(tr("One moment…"), false);
    shoot(Attachments.taking(of), STARTING_TRIES); // From the tap on it belongs to what you say now.
  }

  /** Right after an update Android starts the permission's service anew: waited for that many times. */
  private void shoot(Attachments.Taking t, int tries) {
    TalkAccessibility a = TalkAccessibility.instance;
    if (a == null && tries > 0) {
      main.postDelayed(() -> shoot(t, tries - 1), STARTING_MS);
      return;
    }
    if (a == null) {
      shooting = false;
      Attachments.end(t);
      notAllowed(TalkAccessibility.enabled(context));
      return;
    }
    if (MainActivity.keys()) { // Looked at last: one can have come up while Android started.
      shooting = false;
      Attachments.end(t);
      hub.log("screenshot: not taken: a page with a key");
      say(tr("No screenshot: a key or password can be on this page."), true);
      return;
    }
    String name = "Screenshot " + new java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.ROOT).format(new java.util.Date());
    away(true);
    Runnable cover = MainActivity.uncover();
    main.postDelayed(() -> shoot(a, t, name, cover, cover != null), cover != null ? UNCOVER_MS : AWAY_MS);
  }

  /** cover: hides the app's own page again, null when none was hidden. again: that page may not be seen yet, so once more. */
  private void shoot(TalkAccessibility a, Attachments.Taking t, String name, Runnable cover, boolean again) {
    a.screenshot(
        (picture, why, detail) -> {
          if (again && why == TalkAccessibility.No.BLOCKED) {
            main.postDelayed(() -> shoot(a, t, name, cover, false), UNCOVER_MS);
            return;
          }
          away(false);
          if (cover != null) cover.run();
          shooting = false;
          if (picture == null) {
            Attachments.end(t);
            notTaken(why, detail);
            return;
          }
          INSERTER.execute(
              () -> {
                String failed = "";
                Attachments.Taken what = Attachments.Taken.WAITS;
                try {
                  what = new Attachments(context).taken(t, name, picture);
                } catch (Exception | OutOfMemoryError ex) {
                  failed = ex instanceof Exception e ? DictationService.friendly(e) : String.valueOf(ex);
                } finally {
                  Attachments.end(t);
                }
                String wrong = failed;
                Attachments.Taken taken = what;
                main.post(
                    () -> {
                      if (!wrong.isEmpty()) notTaken(TalkAccessibility.No.OTHER, wrong);
                      else if (taken == Attachments.Taken.ALONG) say(tr("The screenshot goes along with your message"), false);
                      else if (taken == Attachments.Taken.APART) say(tr("The screenshot stays with the recording it was taken in."), true);
                      else if (taken == Attachments.Taken.LATE) say(tr("The screenshot came too late for your message. It goes along with the next one."), true, this::attach);
                      else say(tr("Screenshot added. Tap to see or remove it"), false, this::attach);
                    });
              });
        });
  }

  /** Not to be seen, and a tap goes to what is under it. */
  private void away(boolean now) {
    at.alpha = now ? 0 : 1;
    at.flags = now ? at.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE : at.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
    if (on) windows.updateViewLayout(box, at);
  }

  private void notTaken(TalkAccessibility.No why, String what) {
    hub.log("screenshot: not taken: " + why + ", " + what);
    switch (why) {
      case PERMISSION -> notAllowed(true);
      case BLOCKED -> say(tr("No screenshot: the app on the screen blocks them. Only that app can change it."), true);
      default -> say(tr("No screenshot: %1$s.", what.replaceFirst("\\.$", "")), true);
    }
  }

  /** Android doesn't let the app take one; a tap leads to where that changes. on: the permission is given, but doesn't work (yet). */
  private void notAllowed(boolean on) {
    hub.log("screenshot: the permission is " + (on ? "on, but doesn't work" : "off"));
    say(on ? tr("No screenshot: switch the Accessibility permission off and on. Tap to open it.") : tr("No screenshot: the Accessibility permission is off. Tap to switch it on."), true, () -> {
      TalkAccessibility.openSettings(context);
      if (!on) android.widget.Toast.makeText(context, tr("If Android calls a setting restricted: App info → ⋮ → Allow restricted settings."), android.widget.Toast.LENGTH_LONG).show();
    });
  }

  @Override
  public void screen(boolean want) {
    if (want && ScreenVideo.waiting(context, of) != null) say(tr("One screen recording at a time: send or delete the one that waits first."), true);
    else ChatService.screen(context, want);
  }

  @Override
  public void more() {
    ChatHub.Shown s = hub.of(of);
    if (s != null) RecordActivity.start(context, ChatRow.with(s.chat()), of);
  }

  @Override
  public void phoneSound(boolean want) {
    ChatService.phoneSound(context, want);
  }

  @Override
  public boolean text() {
    return places.text();
  }

  @Override
  public boolean inserting() {
    return inserting;
  }

  /** What Insert and Copy take: exactly what stands on the sheet. */
  static String text(ChatHub hub, ChatHub.Shown s, Chat.Item shown) {
    return shown != null ? shown.text.trim() : s.chat().mine(hub::name);
  }

  @Override
  public void copy() {
    ChatHub.Shown s = hub.of(of);
    if (s == null) return;
    Chat.Item i = places.shown(s);
    DictationService.copy(context, text(hub, s, i));
    hub.took(i);
    say(tr("Copied"), false);
  }

  @Override
  public void insert() {
    ChatHub.Shown s = hub.of(of);
    if (s == null) return;
    Chat.Item shown = places.shown(s);
    if (s.writing() && shown == null) {
      // The final text is a moment away; then it goes in, or the live one does.
      inserting = true;
      String id = of;
      main.postDelayed(
          () -> {
            ChatHub.Shown now = hub.of(id);
            if (inserting && of.equals(id) && now != null) insertNow(now);
          },
          FINAL_MS);
      hub.changed();
    } else insertNow(s);
  }

  private void insertNow(ChatHub.Shown s) {
    inserting = false;
    Chat.Item i = places.shown(s);
    String text = text(hub, s, i);
    boolean live = s.writing();
    if (text.isBlank()) return;
    hub.took(i);
    TalkAccessibility.Inserted earlier = inserted;
    INSERTER.execute(
        () -> {
          TalkAccessibility a = TalkAccessibility.instance;
          TalkAccessibility.Inserted r = null;
          boolean swapped = false;
          try {
            if (a != null && earlier != null) {
              r = a.replace(context, earlier, text);
              swapped = r != null;
            }
            if (a != null && r == null) r = a.insert(context, text);
          } catch (RuntimeException ex) {
            r = null; // The app went away mid-way: copied instead.
          }
          TalkAccessibility.Inserted done = r;
          boolean replaced = swapped;
          main.post(
              () -> {
                if (done == null) {
                  DictationService.copy(context, text);
                  say(a == null ? tr("Copied, paste it with a long press. Insert needs a permission: Settings → Permissions.") : tr("Copied, paste it with a long press: no text field has the cursor."), true);
                  return;
                }
                inserted = done;
                say(replaced ? tr("Replaced with this text") : live ? tr("Inserted (the live text: the final one took too long)") : tr("Inserted"), false);
              });
        });
    hub.changed();
  }

  private void say(String text, boolean bad) {
    say(text, bad, null);
  }

  private void say(String text, boolean bad, Runnable tap) {
    touch();
    messageTap = tap;
    message = text;
    messageBad = bad;
    main.postDelayed(
        () -> {
          if (!message.equals(text)) return;
          message = "";
          hub.changed();
        },
        bad ? 8000 : inserted != null && text.equals(tr("Inserted")) ? INSERTED_MS + 1000 : 3000);
    hub.changed();
  }
}
