package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The conversation in a small window over other apps: the last words, Pause, back to the app, and
 * close (the conversation goes on). Moved by its top bar, made taller or lower at its bottom edge.
 * It shows only while the conversation's own screen isn't in front.
 */
final class TalkOverlay {
  private static final String X = "talkFloatX", Y = "talkFloatY", H = "talkFloatH";

  private final Context context;
  private final TalkHub hub;
  private final SharedPreferences prefs;
  private final Ui ui;
  private final WindowManager windows;
  private final WindowManager.LayoutParams at;
  private final LinearLayout box;
  private final TextView state, pause;
  private final TalkView view;
  private boolean on;

  TalkOverlay(Context context, TalkHub hub) {
    this.context = context;
    this.hub = hub;
    prefs = TalkHub.prefs(context);
    ui = new Ui(context);
    windows = context.getSystemService(WindowManager.class);
    box = ui.vertical();
    GradientDrawable bg = ui.shape(0xf2101513, 0xff34403b, 18);
    box.setBackground(bg);
    box.setClipToOutline(true);
    LinearLayout bar = ui.horizontal();
    bar.setPadding(ui.dp(14), 0, ui.dp(2), 0);
    state = ui.text("", 13, 0xffcbd5d1);
    state.setSingleLine(true);
    state.setEllipsize(android.text.TextUtils.TruncateAt.END);
    bar.addView(state, new LinearLayout.LayoutParams(0, -2, 1));
    pause = icon("❚❚", tr("Pause"), v -> toggle());
    bar.addView(pause);
    bar.addView(icon("⤢", tr("Open the app"), v -> open()));
    bar.addView(icon("✕", tr("Close the window; the conversation goes on"), v -> {
      prefs.edit().putBoolean(TalkHub.FLOAT, false).apply();
      hide();
    }));
    box.addView(bar);
    view = new TalkView(context, true, id -> {
      TalkSession s = hub.session;
      if (s != null) s.retry(id);
    });
    box.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
    LinearLayout edge = ui.vertical();
    edge.setGravity(Gravity.CENTER);
    View grip = new View(context);
    grip.setBackground(ui.shape(0xff56635e, 0, 2));
    edge.addView(grip, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(4)));
    edge.setContentDescription(tr("Drag to change the height"));
    box.addView(edge, new LinearLayout.LayoutParams(-1, ui.dp(24)));
    at =
        new WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT);
    at.gravity = Gravity.TOP | Gravity.LEFT;
    drag(bar, false);
    drag(edge, true);
  }

  /** What it looks like, for the pictures of the tests. */
  View look(TalkSession.View v) {
    fill(v);
    return box;
  }

  private TextView icon(String glyph, String description, View.OnClickListener click) {
    TextView t = ui.text(glyph, 17, 0xffecf2ef);
    t.setGravity(Gravity.CENTER);
    t.setContentDescription(description);
    t.setOnClickListener(click);
    t.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(46), ui.dp(44)));
    return t;
  }

  private void toggle() {
    TalkSession s = hub.session;
    if (s == null) return;
    TalkSession.State now = s.view().state();
    if (now == TalkSession.State.PAUSED || now == TalkSession.State.REFUSED) TalkService.resumeTalk(context);
    else s.pause();
  }

  private void open() {
    context.startActivity(new Intent(context, TalkActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private void drag(View handle, boolean height) {
    float[] from = new float[4];
    handle.setOnTouchListener(
        (v, e) -> {
          switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
              from[0] = e.getRawX();
              from[1] = e.getRawY();
              from[2] = at.x;
              from[3] = height ? at.height : at.y;
            }
            case MotionEvent.ACTION_MOVE -> {
              if (height) at.height = Math.round(from[3] + e.getRawY() - from[1]);
              else {
                at.x = Math.round(from[2] + e.getRawX() - from[0]);
                at.y = Math.round(from[3] + e.getRawY() - from[1]);
              }
              fit();
              if (on) windows.updateViewLayout(box, at);
            }
            case MotionEvent.ACTION_UP -> prefs.edit().putInt(X, at.x).putInt(Y, at.y).putInt(H, at.height).apply();
            default -> {}
          }
          return true;
        });
  }

  /** Wide enough to read, and always whole on the screen. */
  private void fit() {
    Rect b = windows.getCurrentWindowMetrics().getBounds();
    at.width = Math.min(b.width() - ui.dp(16), ui.dp(480));
    at.height = Math.max(ui.dp(130), Math.min(at.height, Math.round(b.height() * 0.6f)));
    at.x = Math.max(0, Math.min(at.x, b.width() - at.width));
    at.y = Math.max(ui.dp(28), Math.min(at.y, b.height() - at.height - ui.dp(24)));
  }

  /** Follows the conversation; shown when it's wanted and allowed. */
  void update(TalkSession.View v) {
    boolean want = prefs.getBoolean(TalkHub.FLOAT, false) && !hub.screenOpen && v.state() != TalkSession.State.ENDED && android.provider.Settings.canDrawOverlays(context);
    if (!want) {
      hide();
      return;
    }
    if (!on) {
      at.x = prefs.getInt(X, ui.dp(8));
      at.y = prefs.getInt(Y, ui.dp(80));
      at.height = prefs.getInt(H, ui.dp(230));
      fit();
      try {
        windows.addView(box, at);
        on = true;
      } catch (RuntimeException ex) {
        hub.log("translator: the floating window didn't open: " + ex);
        return;
      }
    }
    fill(v);
  }

  private void fill(TalkSession.View v) {
    boolean off = v.state() == TalkSession.State.PAUSED || v.state() == TalkSession.State.REFUSED;
    String trouble = hub.trouble(v);
    state.setText(trouble.isEmpty() ? "● " + TalkHub.stateLine(v) : trouble);
    state.setTextColor(!trouble.isEmpty() ? 0xffffb59f : off ? 0xff98a5a0 : 0xff46cfa4);
    state.setOnClickListener(x -> open());
    state.setClickable(!trouble.isEmpty()); // Else a touch on it moves the window.
    pause.setText(off ? "▶" : "❚❚");
    pause.setContentDescription(off ? tr("Resume") : tr("Pause"));
    view.size(Math.max(15, prefs.getInt(TalkHub.TEXT_SIZE, 21) * 0.8f));
    view.show(v.talk(), true);
  }

  void hide() {
    if (!on) return;
    on = false;
    windows.removeView(box);
  }
}
