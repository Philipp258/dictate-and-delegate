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
  private String built = "";
  /** Send was tapped, and there are several it can go to: this one's. */
  private String choosing = "";

  ScreenLine(Context c, ChatLook look) {
    super(c);
    ui = new Ui(c);
    this.look = look;
    hub = ChatHub.get(c);
    setGravity(Gravity.CENTER_VERTICAL);
    setPadding(ui.dp(4), 0, 0, 0);
    setVisibility(GONE);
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
    removeAllViews();
    LinearLayout about = ui.vertical();
    about.setGravity(Gravity.CENTER_VERTICAL);
    boolean ask = choosing.equals(v.id) && to.size() > 1 && !sending;
    TextView what = ui.text(ask ? tr("Send to:") : ChatHub.screenLabel(v), 13.5f, look.text());
    what.setTypeface(Ui.MEDIUM);
    what.setSingleLine(true);
    what.setEllipsize(TextUtils.TruncateAt.END);
    about.addView(what);
    String why = to.isEmpty() ? tr("No connected assistant takes screen recordings. It stays here.") : v.request().isEmpty() ? v.why() : tr("not sent");
    if (!why.isEmpty() && !ask) {
      TextView t = ui.text(why, 11.5f, look.muted());
      t.setMaxLines(2);
      t.setEllipsize(TextUtils.TruncateAt.END);
      t.setLineSpacing(0, 0.92f);
      t.setIncludeFontPadding(false);
      about.addView(t);
    }
    addView(about, new LayoutParams(0, -2, 1));
    if (sending) {
      TextView t = ui.text(tr("Sending…"), 13, look.muted());
      t.setPadding(ui.dp(8), 0, ui.dp(8), 0);
      addView(t);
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
        addView(x, l);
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
    t.setPadding(ui.dp(14), 0, ui.dp(14), 0);
    t.setBackground(ui.shape(main ? ChatLook.YOU : look.soft(), main ? 0 : look.line(), 18));
    t.setOnClickListener(click);
    LayoutParams l = new LayoutParams(-2, ui.dp(36));
    l.leftMargin = ui.dp(8);
    addView(t, l);
    return t;
  }
}
