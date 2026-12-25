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
 * changes by itself; the expand button shows more of it, as high as you drag it. It never takes the
 * focus, so the cursor stays in the app you're in.
 */
final class ChatPanel implements ChatRow.Host {
  /** Nothing goes on any more: the window goes by itself after this long without a touch, later while an answer is awaited. */
  static final long IDLE_MS = 60_000, WAIT_MS = 5 * 60_000, INSERTED_MS = 8_000;
  /** Insert waits this long for the final text, then takes the live one. */
  static final long FINAL_MS = 4000;
  /** The row, a line about how it stands, and three lines of the text or the chat with their head. */
  private static final int WHOLE = 158;
  private static final String LEFT = "chatX", TOP = "chatY", HEIGHT = "chatHeight";

  private final Context context;
  private final ChatHub hub;
  private final Ui ui;
  private final ChatLook look = ChatLook.over();
  private final SharedPreferences prefs;
  private final WindowManager windows;
  private final WindowManager.LayoutParams at;
  private final Drag box;
  private final ChatRow row;
  private final ChatPlaces places;
  private final TextView problem;
  private final LinearLayout bottom;
  private final TextView clip;
  private final Handler main = new Handler(Looper.getMainLooper());
  private static final ExecutorService INSERTER = Executors.newSingleThreadExecutor(r -> new Thread(r, "insert"));
  private boolean on, expanded, inserting;
  private String message = "", of = "";
  private boolean messageBad;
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
    height(edge);
    bottom.addView(edge, new LinearLayout.LayoutParams(0, -1, 1));
    ImageView full = new ImageView(context);
    full.setImageResource(R.drawable.i_open);
    full.setColorFilter(look.muted());
    full.setPadding(ui.dp(60), ui.dp(6), ui.dp(6), ui.dp(6));
    full.setContentDescription(tr("Open it in the app"));
    full.setOnClickListener(v -> open());
    bottom.addView(full, new LinearLayout.LayoutParams(ui.dp(90), -1));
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
    private boolean moving;
    private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();

    Drag(Context c) {
      super(c);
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

  private void height(View edge) {
    float[] from = new float[2];
    edge.setOnTouchListener(
        (v, e) -> {
          touch();
          if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            from[0] = e.getRawY();
            from[1] = at.height;
          } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
            prefs.edit().putInt(HEIGHT, Math.round(from[1] + e.getRawY() - from[0])).apply();
            place();
          }
          return true;
        });
  }

  /** Always whole on the screen. */
  private void place() {
    Rect b = windows.getCurrentWindowMetrics().getBounds();
    at.width = Math.min(b.width() - ui.dp(12), ui.dp(480));
    at.height = expanded ? Math.max(ui.dp(190), Math.min(prefs.getInt(HEIGHT, ui.dp(340)), Math.round(b.height() * 0.8f))) : ui.dp(WHOLE);
    at.x = Math.max(0, Math.min(at.x, b.width() - at.width));
    at.y = Math.max(ui.dp(28), Math.min(at.y, b.height() - at.height - ui.dp(24)));
    if (on) windows.updateViewLayout(box, at);
  }

  void touch() {
    touched = android.os.SystemClock.elapsedRealtime();
  }

  // ------------------------------------------------------------------ following the chat

  /** Shown while there is a chat for it, unless the chat is open full screen. */
  void update() {
    String id = hub.shown;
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
      touch();
    }
    if (!on) {
      Rect b = windows.getCurrentWindowMetrics().getBounds();
      at.x = prefs.getInt(LEFT, ui.dp(6));
      at.y = prefs.getInt(TOP, Math.round(b.height() * 0.12f));
      place();
      try {
        windows.addView(box, at);
        on = true;
      } catch (RuntimeException ex) {
        hub.log("chat: the window didn't open: " + ex);
        return;
      }
    }
    news(s);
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

  /** What it looks like, for the tests' pictures. */
  View look(ChatHub.Shown s, boolean whole) {
    expanded = whole;
    of = s.id();
    place();
    fill(s);
    return box;
  }

  private void fill(ChatHub.Shown s) {
    String wrong = message.isEmpty() ? s.problem() : message;
    if (wrong.isEmpty() && s.writing() && !s.waits().isEmpty()) wrong = tr("Trying again: %1$s", s.waits());
    problem.setText(wrong);
    problem.setVisibility(wrong.isEmpty() ? View.GONE : View.VISIBLE);
    problem.setTextColor(message.isEmpty() || messageBad ? ChatLook.over().bad() : ChatLook.TRANSLATION);
    problem.setOnClickListener(v -> {
      touch();
      if (s.again() && s.live()) hub.now.session.again();
      else if (s.again()) hub.finalAgain(s.id());
      else open();
    });
    // A message that failed is told also while you go on talking.
    if (wrong.isEmpty() && s.live()) {
      Chat.Item last = s.chat().awaited();
      if (last != null && last.sent == Chat.Sent.FAILED) {
        wrong = failed(last);
        problem.setText(wrong);
        problem.setVisibility(View.VISIBLE);
        problem.setTextColor(ChatLook.over().bad());
        problem.setOnClickListener(v -> hub.sendAgain(s.id(), last.request));
      }
    }
    bottom.setVisibility(expanded ? View.VISIBLE : View.GONE);
    int attached = new Attachments(context).pending().size();
    clip.setText(attached == 0 ? tr("Attach") : String.valueOf(attached));
    if (expanded) {
      places.show(s, true, null, hint(s));
      row.show(s);
      hub.seen(s.id());
      hub.seenNow.add(s.id());
      return;
    }
    hub.seenNow.add(s.id());
    few(s, wrong.isEmpty());
    row.show(s);
  }

  static String hint(ChatHub.Shown s) {
    return s.live() ? s.view().line() == SpeechLine.State.CONNECTING ? tr("Connecting… it's recording already.") : tr("Say something. It's written down here.")
        : s.writing() ? tr("Writing it down…") : tr("No speech recognized.");
  }

  /** The text or the chat, a few lines of it. free: nothing is wrong, so there is room to say how it stands. */
  private void few(ChatHub.Shown s, boolean free) {
    ChatSession.Live live = s.view() == null ? null : s.view().live();
    Chat c = s.chat();
    Chat.Item first = peek != 0 ? c.get(peek) : null, last = c.last();
    places.show(s, false, first, hint(s));
    Chat.Item text = places.text() ? places.shown(s) : null, said = ChatPlaces.along(c, text);
    Chat.Item seen = places.text() ? text : first != null ? first : live == null ? last : null;
    List<Chat.Item> fresh = new ArrayList<>();
    Chat.Item ready = null;
    for (Chat.Item i : c.items)
      if (i.who == Chat.Who.ASSISTANT && i.fresh)
        if (i.insert) ready = i;
        else fresh.add(i);
    if (seen != null && seen.fresh && (places.text() || !seen.insert)) {
      fresh.clear();
      ready = null;
      hub.seen(s.id());
    }
    if (!free) return;
    if (ready != null && !places.text()) {
      int id = ready.id;
      line(ready.title.isEmpty() ? tr("A text is ready. Show it") : tr("%1$s is ready. Show it", ready.title), ChatLook.YOU, v -> {
        touch();
        places.version(id);
      });
      return;
    }
    Chat.Item awaited = s.live() ? null : c.awaited();
    if (awaited != null) {
      state(s, awaited);
      return;
    }
    if (said != null) {
      line(Markdown.plain(said.text).replaceAll("\\s+", " "), look.over(Robots.color(context, said.number)), v -> {
        touch();
        places.toChat();
      });
      return;
    }
    if (!fresh.isEmpty()) {
      int newest = fresh.get(fresh.size() - 1).id;
      line(tr("%1$s answered. Show it", hub.name(fresh.get(fresh.size() - 1))), look.over(Robots.color(context, fresh.get(fresh.size() - 1).number)), v -> {
        touch();
        peek = newest;
        main.postDelayed(() -> {
          peek = 0;
          hub.changed();
        }, 12_000);
        hub.changed();
      });
    } else if (s.live()) {
      String how = ChatRow.how(hub, s);
      if (!how.isEmpty()) line(how, look.muted(), null);
    }
  }

  /** What stands between the row and the chat. */
  private void line(String text, int color, View.OnClickListener tap) {
    problem.setText(text);
    problem.setTextColor(color);
    problem.setOnClickListener(tap);
    problem.setClickable(tap != null);
    problem.setVisibility(View.VISIBLE);
  }

  private String failed(Chat.Item i) {
    return tr("%1$s: %2$s Tap to try again.", hub.name(i.handedTo), ChatView.sentence(i.why));
  }

  private void state(ChatHub.Shown s, Chat.Item item) {
    String who = hub.name(item.handedTo);
    switch (item.sent) {
      case SENDING -> line(s.writing() ? tr("Writing it down, then it goes to %1$s", who) : item.why.isEmpty() ? tr("On its way to %1$s…", who) : tr("Goes to %1$s by itself: %2$s", who, item.why), look.muted(), null);
      case THERE -> line(item.why.isEmpty() ? tr("%1$s is answering…", who) : tr("%1$s waits: %2$s", who, item.why), look.muted(), null);
      case FAILED -> line(failed(item), look.bad(), v -> hub.sendAgain(s.id(), item.request));
      default -> {}
    }
  }

  private void idle() {
    if (!on || hub.shown.isEmpty()) return;
    ChatHub.Shown s = hub.of(hub.shown);
    if (s == null || s.live()) return;
    news(s);
    boolean waits = s.writing() || inserting || !s.problem().isEmpty();
    for (Chat.Item i : s.chat().items) waits |= i.person() && (i.sent == Chat.Sent.SENDING || i.sent == Chat.Sent.THERE || i.sent == Chat.Sent.FAILED);
    long quiet = android.os.SystemClock.elapsedRealtime() - touched;
    if (quiet >= (waits ? WAIT_MS : inserted != null && message.equals(tr("Inserted")) ? INSERTED_MS : IDLE_MS)) {
      hub.close(s.id());
      hub.leftFailed(s.id());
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
  public void expand() {
    expanded = !expanded;
    peek = 0;
    place();
    if (expanded) places.toEnd();
    hub.changed();
  }

  @Override
  public void close() {
    if (hub.now != null && hub.now.id.equals(of)) Toast.makeText(context, tr("Stopped. It's in your recordings."), Toast.LENGTH_SHORT).show();
    hub.close(of);
  }

  private void open() {
    context.startActivity(ChatActivity.open(context, of).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  @Override
  public void attach() {
    context.startActivity(new Intent(context, AttachActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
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
    touch();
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
