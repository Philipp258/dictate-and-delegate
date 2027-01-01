package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A recording of the screen that is over: how long it is, Delete and Send. Nothing else can be done with it, and nothing else sends it. */
final class ScreenLine extends LinearLayout {
  static final int HIGH = 44;

  private final Ui ui;
  private final ChatLook look;
  private final ChatHub hub;
  private final LinearLayout line;
  /** Why it ended by itself, or doesn't go: two lines, the whole width. */
  private final TextView note;
  private final int noteHigh;
  private String built = "";
  /** Send was tapped, and there are several it can go to: this one's. */
  private String choosing = "";

  ScreenLine(Context c, ChatLook look) {
    super(c);
    ui = new Ui(c);
    this.look = look;
    hub = ChatHub.get(c);
    setOrientation(VERTICAL);
    setPadding(ui.dp(4), 0, 0, 0);
    setVisibility(GONE);
    line = new LinearLayout(c);
    line.setGravity(Gravity.CENTER_VERTICAL);
    addView(line, new LayoutParams(-1, ui.dp(HIGH)));
    note = ui.text("", 11.5f, look.muted());
    note.setMaxLines(2);
    note.setEllipsize(TextUtils.TruncateAt.END);
    note.setIncludeFontPadding(false);
    noteHigh = Math.round(note.getTextSize() * 2.6f);
    addView(note, new LayoutParams(-1, noteHigh));
  }

  /** What it needs, px: 0 while there is none, more with a reason below it. */
  int high() {
    return getVisibility() == GONE ? 0 : ui.dp(HIGH) + (note.getVisibility() == GONE ? 0 : noteHigh);
  }

  /** Whether there is one. */
  boolean show(ChatHub.Shown s) {
    ScreenVideo v = ScreenVideo.waiting(getContext(), s.id());
    setVisibility(v == null ? GONE : VISIBLE);
    if (v == null) return false;
    ChatHub.Recording r = hub.now;
    boolean sending = s.live() && r != null && r.id.equals(s.id()) && r.session.sendingScreen().equals(v.id);
    java.util.List<Integer> to = hub.screenTo(s);
    String key = v.id + v.ms() + v.request() + sending + to + choosing + s.writing() + (s.live() && s.view().phase() != ChatSession.Phase.RECORDING);
    if (key.equals(built)) return true;
    built = key;
    line.removeAllViews();
    boolean ask = choosing.equals(v.id) && to.size() > 1 && !sending;
    String label = ask ? tr("Send to:") : ChatHub.screenLabel(v);
    int dot = ask ? -1 : label.lastIndexOf(" · ");
    TextView what = new Label(getContext(), dot < 0 ? label : label.substring(0, dot), dot < 0 ? "" : label.substring(dot));
    what.setTextSize(13.5f);
    what.setTextColor(look.text());
    what.setTypeface(Ui.MEDIUM);
    what.setSingleLine(true);
    line.addView(what, new LayoutParams(0, -2, 1));
    String why = to.isEmpty() ? tr("No connected assistant takes screen recordings. It stays here.") : v.request().isEmpty() ? v.why() : tr("not sent");
    note.setText(ChatView.sentence(why));
    note.setVisibility(why.isEmpty() ? GONE : VISIBLE);
    if (sending) {
      TextView t = ui.text(tr("Sending…"), 13, look.muted());
      t.setPadding(ui.dp(8), 0, ui.dp(8), 0);
      line.addView(t);
      return true;
    }
    if (ask) {
      for (int a : to) {
        ImageView x = new ImageView(getContext());
        x.setImageDrawable(Robots.drawable(getContext(), a, look.over(Robots.color(getContext(), a))));
        x.setPadding(ui.dp(7), ui.dp(7), ui.dp(7), ui.dp(7));
        x.setBackground(ui.shape(look.soft(), look.line(), 18));
        x.setContentDescription(tr("Send to %1$s", hub.name(a)));
        x.setTooltipText(tr("Send to %1$s", hub.name(a)));
        x.setOnClickListener(y -> send(s.id(), a));
        LayoutParams l = new LayoutParams(ui.dp(40), ui.dp(36));
        l.leftMargin = ui.dp(8);
        line.addView(x, l);
      }
      button(tr("Cancel"), false, x -> choose(""));
      return true;
    }
    button(tr("Delete"), false, x -> hub.deleteScreen(s.id()));
    if (!to.isEmpty()) button(tr("Send"), true, x -> {
      if (to.size() == 1) send(s.id(), to.get(0));
      else choose(v.id);
    }).setContentDescription(to.size() == 1 ? tr("Send to %1$s", hub.name(to.get(0))) : tr("Send"));
    return true;
  }

  private void choose(String id) {
    choosing = id;
    hub.changed();
  }

  private void send(String chat, int to) {
    choosing = "";
    hub.sendScreen(chat, to);
    hub.changed();
  }

  private View button(String text, boolean main, View.OnClickListener click) {
    TextView t = ui.text(text, 13.5f, main ? ChatLook.ON : look.text());
    t.setTypeface(Ui.BOLD);
    t.setSingleLine(true);
    t.setGravity(Gravity.CENTER);
    t.setPadding(ui.dp(13), 0, ui.dp(13), 0);
    t.setBackground(ui.shape(main ? ChatLook.YOU : look.soft(), main ? 0 : look.line(), 18));
    t.setOnClickListener(click);
    LayoutParams l = new LayoutParams(-2, ui.dp(36));
    l.leftMargin = ui.dp(8);
    line.addView(t, l);
    return t;
  }

  /** Where it's narrow the words are cut off, never how long it is. */
  @android.annotation.SuppressLint("AppCompatCustomView")
  private static final class Label extends TextView {
    private final String words, time;

    Label(Context c, String words, String time) {
      super(c);
      this.words = words;
      this.time = time;
      setText(words + time);
    }

    @Override
    protected void onMeasure(int wide, int high) {
      String fits = TextUtils.ellipsize(words, getPaint(), MeasureSpec.getSize(wide) - getPaint().measureText(time) - 1, TextUtils.TruncateAt.END) + time;
      if (!fits.contentEquals(getText())) setText(fits);
      super.onMeasure(wide, high);
    }
  }
}
