package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The live transcript's screen (the Mac's transcript window, on a phone): the transcript being
 * recorded or a past one, Start, Pause and End (the Mac's New), the assistant that
 * follows it, with Send now, the page of the meeting as a second tab (also full screen), the list of
 * transcripts with search, and Copy, Save as Markdown and Delete. The transcript follows new words
 * only while you're at the bottom; scrolled up, it stays put and offers "↓ Latest".
 *
 * <p>The state changes up to ten times a second while words come in: the cards with buttons are
 * built again only when what they show changed, so a tap or a pasted link isn't lost.
 */
public final class TranscriptActivity extends Activity {
  private static final int REQ_PROJECTION = 1, REQ_MIC = 2, REQ_SAVE = 3, REQ_NOTIFY = 4;
  /** Whether Start also asks to record the phone's sound (Android asks each time). */
  static final String PHONE_SOUND = "transcriptPhoneSound";
  /** Extra: the list first. */
  static final String LIST = "list";

  private Ui ui;
  private Transcripts hub;
  private SharedPreferences prefs;
  private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "transcript-ui"));
  private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

  /** Which transcript is shown ("" = the one recording), the list instead, the page tab, full screen. */
  private String viewing = "";
  private boolean listing, pageTab, full;
  private LiveTranscript.Transcript shown; // A past transcript, loaded.
  private String callError = "", callFixLabel;
  private Runnable callFix;
  /** An action under way, in words ("" when none): its buttons are off meanwhile. */
  private String busy = "";
  private String savingId = "";

  // Views
  private LinearLayout root, top, controls, alerts, meetingBar, tabs, listPane, listBox, sourceRow, pagePane, scriptRow, fullBar;
  private Button scriptOpen;
  private TextView titleView, statusView, timerView, subView, noteView, footer, nopage, emptyView, fullText;
  private Button startButton, pauseButton, endButton, latest, fullSend;
  private ScrollView scroller;
  private LinearLayout turnsBox;
  private WebView web;
  private EditText search;
  private android.widget.Switch phoneSwitch;
  private String shownPageFor = "";
  private long shownPageAt;
  private int keepScroll = -1;
  /** Why the page can't be shown ("" when it can): until its next version, or another transcript. */
  private String pageBroken = "";
  /** What each card was built from: built again only when it changes. */
  private String alertsKey = "", meetingKey = "", tabsKey = "";

  /** What's drawn of the transcript: which, how many turns, the last speaker, the partial's view. */
  private String renderedId;
  private int renderedCount;
  private String renderedSpeaker;
  private View partialView;

  private final Runnable onChange = this::changed;
  private final java.util.concurrent.atomic.AtomicBoolean reloading = new java.util.concurrent.atomic.AtomicBoolean();
  private final java.util.function.Consumer<String> onPage = id -> {
    if (id.equals(currentId())) showPage(true);
  };
  private final Runnable timer =
      new Runnable() {
        public void run() {
          renderTimer();
          main.postDelayed(this, 1000);
        }
      };

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    Ui.theme(this);
    I18n.init(this);
    ui = new Ui(this);
    hub = Transcripts.get(this);
    prefs = getSharedPreferences("settings", MODE_PRIVATE);
    build();
    if (saved == null) listing = getIntent().getBooleanExtra(LIST, false);
    getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
  }

  @Override
  protected void onResume() {
    super.onResume();
    hub.screenOpen = true;
    hub.listen(onChange);
    hub.listenPages(onPage);
    hub.view(viewing);
    main.post(timer);
    if (listing) loadList();
    render();
  }

  @Override
  protected void onPause() {
    super.onPause();
    hub.screenOpen = false;
    hub.unlisten(onChange);
    hub.unlistenPages(onPage);
    main.removeCallbacks(timer);
  }

  @Override
  protected void onDestroy() {
    io.shutdown();
    if (web != null) web.destroy();
    super.onDestroy();
  }

  private void back() {
    if (full) setFull(false);
    else if (listing) {
      if (getIntent().getBooleanExtra(LIST, false)) {
        finish(); // Opened as the list.
        return;
      }
      listing = false;
      render();
    } else if (!viewing.isEmpty()) view("");
    else finish();
  }

  // ------------------------------------------------------------------ layout

  /** A 48 dp icon button. */
  private TextView icon(String glyph, String description, View.OnClickListener click) {
    TextView t = ui.text(glyph, 22, Ui.INK);
    t.setGravity(Gravity.CENTER);
    t.setContentDescription(description);
    t.setOnClickListener(click);
    t.setBackground(ripple());
    t.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    return t;
  }

  private android.graphics.drawable.Drawable ripple() {
    android.util.TypedValue v = new android.util.TypedValue();
    getTheme().resolveAttribute(android.R.attr.selectableItemBackground, v, true);
    return getDrawable(v.resourceId);
  }

  /** A compact button for a row (48 dp tall, as wide as its label). */
  private Button small(String label, Ui.Kind kind, View.OnClickListener click) {
    Button b = ui.button(label, kind, click);
    b.setMinHeight(ui.dp(48));
    b.setMinimumHeight(ui.dp(48));
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    b.setPadding(ui.dp(14), 0, ui.dp(14), 0);
    return b;
  }

  private void build() {
    root = ui.vertical();
    root.setBackgroundColor(Ui.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
          v.setPadding(i.left, full ? 0 : i.top, i.right, full ? 0 : i.bottom);
          return insets;
        });
    int pad = ui.dp(16);

    top = ui.horizontal();
    top.setPadding(ui.dp(4), 0, ui.dp(4), 0);
    top.addView(icon("←", tr("Back"), v -> back()));
    titleView = ui.title(tr("Live transcript"), 19);
    titleView.setSingleLine(true);
    titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
    titleView.setPadding(ui.dp(4), 0, 0, 0);
    top.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
    top.addView(icon("☰", tr("Transcripts"), v -> showList()));
    top.addView(icon("⋯", tr("More"), this::menu));
    root.addView(top);

    // One row: the state and time, then Start or Pause, and End.
    controls = ui.vertical();
    controls.setPadding(pad, 0, pad, 0);
    LinearLayout row = ui.horizontal();
    LinearLayout state = ui.vertical();
    LinearLayout line = ui.horizontal();
    statusView = ui.strong("", 15);
    line.addView(statusView);
    timerView = ui.mono("", 15, Ui.MUTED);
    timerView.setPadding(ui.dp(8), 0, 0, 0);
    line.addView(timerView);
    state.addView(line);
    subView = ui.text("", 12, Ui.MUTED);
    subView.setSingleLine(true);
    subView.setEllipsize(android.text.TextUtils.TruncateAt.END);
    state.addView(subView);
    row.addView(state, new LinearLayout.LayoutParams(0, -2, 1));
    startButton = small(tr("● Start"), Ui.Kind.PRIMARY, v -> startTapped());
    pauseButton = small(tr("❚❚ Pause"), Ui.Kind.RECORDING, v -> hub.pause());
    endButton = small(tr("End"), Ui.Kind.OUTLINE, v -> endTapped());
    row.addView(startButton);
    row.addView(pauseButton);
    LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(-2, -2);
    ep.leftMargin = ui.dp(8);
    row.addView(endButton, ep);
    controls.addView(row);
    // The phone's sound: a switch before Start (the row toggles it), ⓘ says what Android allows.
    sourceRow = ui.horizontal();
    TextView sourceLabel = ui.text(tr("Also record the phone's sound"), 14, Ui.BODY);
    sourceRow.addView(sourceLabel, new LinearLayout.LayoutParams(0, -2, 1));
    sourceRow.addView(icon("ⓘ", tr("What is recorded"), v -> explainSources()));
    phoneSwitch = ui.toggle(prefs.getBoolean(PHONE_SOUND, true));
    phoneSwitch.setContentDescription(tr("Also record the phone's sound"));
    phoneSwitch.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(PHONE_SOUND, on).apply());
    sourceRow.addView(phoneSwitch);
    sourceRow.setOnClickListener(v -> phoneSwitch.toggle());
    sourceRow.setMinimumHeight(ui.dp(48));
    controls.addView(sourceRow);
    noteView = ui.text("", 12, Ui.WARN);
    controls.addView(noteView);
    root.addView(controls);

    alerts = ui.vertical();
    alerts.setPadding(pad, 0, pad, 0);
    root.addView(alerts);

    meetingBar = ui.vertical();
    meetingBar.setPadding(pad, 0, pad, 0);
    root.addView(meetingBar);

    tabs = ui.horizontal();
    tabs.setPadding(pad, ui.dp(4), ui.dp(4), 0);
    root.addView(tabs);

    // In full screen: one strip with the recording's state (or its first problem); tap to leave.
    fullBar = ui.horizontal();
    fullBar.setBackgroundColor(Ui.INK);
    fullBar.setPadding(ui.dp(12), 0, ui.dp(4), 0);
    fullText = ui.text("", 13, Ui.BG);
    fullText.setSingleLine(true);
    fullText.setEllipsize(android.text.TextUtils.TruncateAt.END);
    fullBar.addView(fullText, new LinearLayout.LayoutParams(0, -2, 1));
    fullSend = small(tr("Send now"), Ui.Kind.PRIMARY, v -> sendNow());
    fullBar.addView(fullSend);
    TextView exit = icon("✕", tr("Show the transcript"), v -> setFull(false));
    exit.setTextColor(Ui.BG);
    fullBar.addView(exit);
    fullBar.setOnClickListener(v -> setFull(false));
    fullBar.setVisibility(View.GONE);
    root.addView(fullBar);

    FrameLayout body = new FrameLayout(this);
    scroller = new ScrollView(this);
    turnsBox = ui.vertical();
    turnsBox.setPadding(pad, ui.dp(4), pad, ui.dp(72));
    emptyView = ui.text("", 15, Ui.MUTED);
    scroller.addView(turnsBox);
    scroller.setOnScrollChangeListener((v, x, y, ox, oy) -> {
      if (nearBottom()) latest.setVisibility(View.GONE);
    });
    body.addView(scroller, new FrameLayout.LayoutParams(-1, -1));

    pagePane = ui.vertical();
    scriptRow = ui.horizontal();
    scriptRow.setGravity(Gravity.CENTER_VERTICAL);
    scriptRow.setPadding(pad, 0, pad, 0);
    scriptRow.addView(ui.text(tr("This page has scripts, which don't run here: part of it may be missing."), 13, Ui.MUTED), new LinearLayout.LayoutParams(0, -2, 1));
    scriptOpen = small(tr("Open"), Ui.Kind.QUIET, null);
    scriptRow.addView(scriptOpen);
    scriptRow.setVisibility(View.GONE);
    pagePane.addView(scriptRow, new LinearLayout.LayoutParams(-1, -2));
    body.addView(pagePane, new FrameLayout.LayoutParams(-1, -1));
    nopage = ui.text(tr("The meeting page appears here once there is one, a few minutes into the meeting."), 15, Ui.MUTED);
    nopage.setPadding(pad, ui.dp(24), pad, pad);
    body.addView(nopage, new FrameLayout.LayoutParams(-1, -2));

    listPane = ui.vertical();
    listPane.setPadding(pad, ui.dp(4), pad, 0);
    search = ui.input("", tr("Search transcripts"), false);
    search.addTextChangedListener(
        new TextWatcher() {
          public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

          public void onTextChanged(CharSequence s, int a, int b, int c) {}

          public void afterTextChanged(Editable e) {
            renderList();
          }
        });
    listPane.addView(search);
    ScrollView listScroll = new ScrollView(this);
    listBox = ui.vertical();
    listBox.setPadding(0, 0, 0, ui.dp(24));
    listScroll.addView(listBox);
    listPane.addView(listScroll, new LinearLayout.LayoutParams(-1, 0, 1));
    body.addView(listPane, new FrameLayout.LayoutParams(-1, -1));

    latest = ui.button(tr("↓ Latest"), Ui.Kind.DARK, v -> {
      scroller.smoothScrollTo(0, turnsBox.getHeight());
      latest.setVisibility(View.GONE);
    });
    latest.setMinHeight(ui.dp(48));
    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    lp.bottomMargin = ui.dp(12);
    latest.setVisibility(View.GONE);
    body.addView(latest, lp);
    root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

    footer = ui.text(priceLine(), 11, Ui.MUTED);
    footer.setPadding(pad, ui.dp(4), pad, ui.dp(6));
    root.addView(footer);
    setContentView(root);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (intent.getBooleanExtra(LIST, false)) listing = true;
  }

  private String priceLine() {
    if (hub.otherService()) return tr("%1$s, with speaker labels where it tells voices apart · kept on this phone", (TalkAccess.soniox(this) ? "Soniox" : "ElevenLabs Scribe") + (Cloud.on() ? " · " + tr("Cloud") : ""));
    return tr("AssemblyAI STT-3.7 Realtime with speaker labels · about %1$s an hour while recording · kept on this phone", String.format(Locale.ROOT, "$%.2f", LiveTranscript.PER_HOUR));
  }

  // ------------------------------------------------------------------ rendering

  private String currentId() {
    return viewing.isEmpty() ? hub.live.snapshot().id() : viewing;
  }

  /** A past meeting changes too, while its end is on its way or its page comes. */
  private void changed() {
    render();
    String id = viewing;
    if (id.isEmpty() || shown == null || shown.meeting == null || io.isShutdown() || !reloading.compareAndSet(false, true)) return;
    io.execute(
        () -> {
          LiveTranscript.Transcript now = null;
          try {
            now = hub.load(id);
          } catch (java.io.IOException deleted) {
            /* Shown as it was. */
          }
          LiveTranscript.Transcript t = now;
          main.post(() -> {
            reloading.set(false);
            if (t == null || !id.equals(viewing)) return;
            shown = t;
            render();
          });
        });
  }

  private void render() {
    if (isFinishing() || isDestroyed()) return;
    LiveTranscript.Snapshot s = hub.live.snapshot();
    boolean liveView = viewing.isEmpty();
    Meeting.Kept m = liveView ? s.meeting() : shown == null ? null : shown.meeting;
    boolean recording = s.state() == LiveTranscript.State.RECORDING;

    titleView.setText(listing ? tr("Transcripts") : liveView ? tr("Live transcript") : Transcripts.when(shown == null ? 0 : shown.startedAt));
    controls.setVisibility(!listing && liveView && !full ? View.VISIBLE : View.GONE);
    top.setVisibility(full ? View.GONE : View.VISIBLE);
    footer.setVisibility(!full && !listing && liveView && s.state() == LiveTranscript.State.IDLE ? View.VISIBLE : View.GONE);

    statusView.setText(statusLine(s));
    statusView.setTextColor(recording ? s.connection() == LiveTranscript.Connection.OPEN ? Ui.REC : Ui.WARN : Ui.INK);
    startButton.setVisibility(recording ? View.GONE : View.VISIBLE);
    startButton.setText(s.state() == LiveTranscript.State.PAUSED ? tr("● Resume") : tr("● Start"));
    pauseButton.setVisibility(recording ? View.VISIBLE : View.GONE);
    endButton.setVisibility(s.state() == LiveTranscript.State.IDLE ? View.GONE : View.VISIBLE);
    endButton.setText(s.meeting() != null && s.meeting().followed() ? tr("End meeting") : tr("End"));
    for (Button b : new Button[] {startButton, pauseButton, endButton}) b.setEnabled(busy.isEmpty());
    sourceRow.setVisibility(recording ? View.GONE : View.VISIBLE);
    noteView.setText(hub.phoneNote);
    noteView.setVisibility(hub.phoneNote.isEmpty() ? View.GONE : View.VISIBLE);
    renderTimer();

    renderAlerts(s, liveView);
    renderMeeting(s, m, liveView);

    String id = currentId();
    boolean hasPage = m != null || hub.hasPage(id);
    if (!hasPage) pageTab = false;
    String tk = listing + "|" + hasPage + "|" + full + "|" + pageTab;
    if (!tk.equals(tabsKey)) {
      tabsKey = tk;
      tabs.removeAllViews();
      if (!listing && hasPage && !full) {
        tabs.addView(tab(tr("Transcript"), !pageTab, false));
        View gap = new View(this);
        tabs.addView(gap, new LinearLayout.LayoutParams(ui.dp(8), 1));
        tabs.addView(tab(tr("Meeting page"), pageTab, true));
        tabs.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (pageTab) tabs.addView(icon("⤢", tr("Full screen"), v -> setFull(true)));
      }
    }
    tabs.setVisibility(tabs.getChildCount() > 0 ? View.VISIBLE : View.GONE);

    fullBar.setVisibility(full ? View.VISIBLE : View.GONE);
    if (full) {
      String problem = firstProblem(s);
      fullText.setText(problem.isEmpty() ? statusLine(s) + (s.id().isEmpty() ? "" : " " + duration(s.recordedMs())) : "⚠ " + problem);
      fullText.setTextColor(problem.isEmpty() ? Ui.BG : Ui.dark ? 0xff8a2a16 : 0xffffb4a8);
      fullSend.setVisibility(liveView && m != null && m.followed() ? View.VISIBLE : View.GONE);
      fullSend.setEnabled(busy.isEmpty());
    }

    boolean showPage = !listing && (pageTab || full);
    scroller.setVisibility(!listing && !showPage ? View.VISIBLE : View.GONE);
    listPane.setVisibility(listing ? View.VISIBLE : View.GONE);
    if (listing || showPage) latest.setVisibility(View.GONE);
    if (showPage) showPage(false);
    else {
      pagePane.setVisibility(View.GONE);
      nopage.setVisibility(View.GONE);
    }
    if (!listing && !showPage) renderTranscript(s);
  }

  private TextView tab(String label, boolean on, boolean page) {
    TextView t = ui.chip(label, on, v -> {
      pageTab = page;
      render();
    });
    t.setMinHeight(ui.dp(40));
    t.setGravity(Gravity.CENTER);
    return t;
  }

  /** The first thing wrong with the recording now ("" when nothing): for full screen. */
  private String firstProblem(LiveTranscript.Snapshot s) {
    for (String w : new String[] {s.error(), s.state() == LiveTranscript.State.RECORDING ? hub.audioWarning : "", hub.feed.error(s.id())})
      if (w != null && !w.isEmpty()) return w;
    return "";
  }

  private void renderTimer() {
    LiveTranscript.Snapshot s = hub.live.snapshot();
    timerView.setText(s.id().isEmpty() ? "" : duration(s.recordedMs()));
    String sub = "";
    if (s.state() == LiveTranscript.State.RECORDING) {
      String source = hub.phoneSound ? tr("Microphone and the phone's sound") : tr("Microphone only");
      if (s.connection() == LiveTranscript.Connection.OPEN)
        sub = (s.lastWords() == 0 ? tr("no words yet") : tr("last words %1$s", ago(s.lastWords()))) + " · " + source;
      else sub = source;
    } else if (s.state() == LiveTranscript.State.PAUSED) sub = tr("Nothing is recorded or billed while paused.");
    subView.setText(sub);
    subView.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
    if (full) {
      String problem = firstProblem(s);
      if (problem.isEmpty()) fullText.setText(statusLine(s) + (s.id().isEmpty() ? "" : " " + duration(s.recordedMs())));
    }
  }

  /** "12 s ago", "3 min ago". */
  private static String ago(long at) {
    long sec = Math.max(0, (System.currentTimeMillis() - at) / 1000);
    return sec < 60 ? tr("%1$d s ago", sec) : tr("%1$d min ago", sec / 60);
  }

  /** "Recording", "Connecting…", "Reconnecting…", "Paused", "Not recording". */
  static String statusLine(LiveTranscript.Snapshot s) {
    return switch (s.state()) {
      case RECORDING -> switch (s.connection()) {
        case OPEN -> tr("● Recording");
        case RETRYING -> tr("● Reconnecting…");
        default -> tr("● Connecting…");
      };
      case PAUSED -> tr("Paused");
      default -> tr("Not recording");
    };
  }

  static String duration(long ms) {
    long sec = ms / 1000, h = sec / 3600, m = sec % 3600 / 60, x = sec % 60;
    return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, x) : String.format(Locale.ROOT, "%d:%02d", m, x);
  }

  /** "Sent up to 14:05 · next around 14:08", "Sending…", "Not there yet (no answer); it goes by itself". */
  static String sentLine(Meeting.Kept m, Meeting.Feed feed, boolean recording, int turns) {
    String trouble = feed.sending(m) ? feed.trouble(m) : "";
    String sent = !m.again.isEmpty() && !m.followed() ? tr("Not finished") : !trouble.isEmpty() ? tr("Not there yet (%1$s); it goes by itself", trouble) : feed.sending(m) ? tr("Sending…") : m.part > 0 || m.id.isEmpty() ? tr("Sent up to %1$s", LiveTranscript.clockTime(m.sentAt)) : tr("Nothing sent yet");
    if (recording && m.followed()) {
      String next = LiveTranscript.clockTime(m.sentAt + Meeting.EVERY_MS);
      sent += " · " + (turns > m.sent ? tr("next around %1$s", next) : tr("next around %1$s if anything is said", next));
    } else if (m.endedAt > 0) sent += " · " + tr("ended %1$s", LiveTranscript.clockTime(m.endedAt));
    return sent;
  }

  // ------------------------------------------------------------------ alerts

  private record Alert(String text, String fixLabel, Runnable fix, boolean neutral) {}

  private void renderAlerts(LiveTranscript.Snapshot s, boolean liveView) {
    List<Alert> list = new ArrayList<>();
    if (!listing && !full) {
      if (!busy.isEmpty()) list.add(new Alert(busy, null, null, true));
      if (!callError.isEmpty()) list.add(new Alert(callError, callFixLabel, callFix, false));
      if (liveView) {
        if (!s.error().isEmpty() && !s.error().equals(callError))
          list.add(new Alert(s.error(), hub.live.keyRefused() ? tr("Open settings") : null, this::openKeySettings, false));
        if (s.state() == LiveTranscript.State.RECORDING && !hub.audioWarning.isEmpty()) list.add(new Alert(hub.audioWarning, null, null, false));
        if (s.state() != LiveTranscript.State.IDLE && !notificationsOn())
          list.add(new Alert(tr("Notifications are off for Dictate & Delegate: if the recording stops while you're in another app or the screen is off, only this screen says so."), tr("Open Android settings"), this::openNotificationSettings, false));
      }
      String id = currentId();
      Meeting.Kept m = liveView ? s.meeting() : shown == null ? null : shown.meeting;
      boolean again = m != null && !m.again.isEmpty() && !m.followed();
      String missing = hub.feed.error(id);
      if (missing.isEmpty() && again) missing = hub.feed.unfinished(m);
      if (!missing.isEmpty()) list.add(new Alert(missing, again ? tr("Send again") : null, () -> run(tr("Sending…"), () -> hub.sendAgain(id)), false));
      if (liveView && !hub.recoverError.isEmpty()) list.add(new Alert(hub.recoverError, null, null, false));
    }
    StringBuilder key = new StringBuilder();
    for (Alert a : list) key.append(a.text()).append('|').append(a.fixLabel()).append('\n');
    if (key.toString().equals(alertsKey)) return;
    alertsKey = key.toString();
    alerts.removeAllViews();
    for (Alert a : list) alert(a);
  }

  private void alert(Alert a) {
    LinearLayout card = ui.add(alerts, ui.card(a.neutral() ? Ui.PANEL : Ui.WARN_SOFT, 0), 6);
    card.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
    TextView t = ui.text(a.text(), 14, a.neutral() ? Ui.INK : Ui.WARN);
    t.setTextIsSelectable(!a.neutral());
    card.addView(t);
    if (a.fixLabel() != null && a.fix() != null) {
      Button b = small(a.fixLabel(), Ui.Kind.QUIET, v -> a.fix().run());
      b.setPadding(0, 0, 0, 0);
      b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
      card.addView(b);
    }
  }

  private boolean notificationsOn() {
    NotificationManager m = getSystemService(NotificationManager.class);
    return m != null && m.areNotificationsEnabled();
  }

  private void openNotificationSettings() {
    try {
      startActivity(new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName()));
    } catch (RuntimeException ex) {
      fail(tr("Android's notification settings didn't open: %1$s", String.valueOf(ex.getMessage())));
    }
  }

  // ------------------------------------------------------------------ the meeting bar

  private void renderMeeting(LiveTranscript.Snapshot s, Meeting.Kept m, boolean liveView) {
    String id = currentId();
    boolean recording = liveView && s.state() == LiveTranscript.State.RECORDING, followed = m != null && m.followed();
    List<Integer> ready = Assistants.ready(this), willing = new ArrayList<>();
    for (int a : ready) if (Link.accepts(this, a, "meeting")) willing.add(a);
    String sent = m == null ? "" : sentLine(m, hub.feed, recording, liveView ? s.turns().size() : 0);
    boolean newLink = false;
    for (int a : Assistants.offered(this)) newLink |= Assistants.needsLink(this, a);
    StringBuilder key = new StringBuilder(listing + "|" + full + "|" + id + "|" + liveView + "|" + s.state() + "|" + busy.isEmpty() + "|" + willing + newLink);
    for (int a : ready) key.append("|").append(Assistants.name(this, a));
    if (m != null) key.append("|").append(m.id).append(m.open).append(m.endedAt).append(sent);
    if (key.toString().equals(meetingKey)) return;
    meetingKey = key.toString();
    meetingBar.removeAllViews();
    if (listing || full || id.isEmpty() || m == null && !liveView) return; // A past transcript nobody followed.
    LinearLayout card = ui.add(meetingBar, ui.card(Ui.PANEL, 0), 6);
    card.setPadding(ui.dp(14), ui.dp(6), ui.dp(4), ui.dp(8));
    if (m != null) {
      LinearLayout head = ui.horizontal();
      TextView title = ui.strong(followed ? tr("%1$s is following", Assistants.name(this, m.assistant)) : tr("Meeting"), 15);
      title.setSingleLine(true);
      title.setEllipsize(android.text.TextUtils.TruncateAt.END);
      head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
      if (followed || m.open.startsWith("https://")) head.addView(icon("⋯", tr("Meeting options"), v -> meetingMenu(v, id, m)));
      card.addView(head);
      LinearLayout line = ui.horizontal();
      TextView sentView = ui.text(sent, 13, Ui.MUTED);
      line.addView(sentView, new LinearLayout.LayoutParams(0, -2, 1));
      if (liveView && followed) {
        Button send = small(tr("Send now"), Ui.Kind.PRIMARY, v -> sendNow());
        send.setEnabled(busy.isEmpty());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
        sp.rightMargin = ui.dp(10);
        line.addView(send, sp);
      }
      card.addView(line);
    }
    if (followed || !liveView) return;
    String who = willing.isEmpty() ? "" : Assistants.name(this, willing.get(0));
    if (willing.size() > 1) who = tr("%1$s or %2$s", who, Assistants.name(this, willing.get(1)));
    String what =
        ready.isEmpty() ? newLink ? tr("Your assistant needs a new link: paste it in Settings → Assistant.") : tr("Nobody follows this transcript: no assistant is connected (Settings → Assistant).")
            : willing.isEmpty() ? tr("Nobody follows this transcript: %1$s doesn't take meetings.", Assistants.name(this, ready.get(0)))
            : (m != null && m.endedAt > 0 ? tr("%1$s followed until %2$s.", Assistants.name(this, m.assistant), LiveTranscript.clockTime(m.endedAt)) : tr("Nobody follows this yet."))
                + " " + tr("Let %1$s follow: what is said from then on goes there every 3 minutes, or at once with Send now, and a page of the meeting comes back.", who);
    TextView whatView = ui.text(what, 13, Ui.MUTED);
    whatView.setPadding(0, 0, ui.dp(10), 0);
    card.addView(whatView);
    if (ready.isEmpty()) {
      Button connect = small(tr("Open settings"), Ui.Kind.QUIET, v -> startActivity(new Intent(this, MainActivity.class).putExtra("open", "connect")));
      connect.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
      connect.setPadding(0, 0, 0, 0);
      card.addView(connect);
      return;
    }
    LinearLayout row = ui.horizontal();
    row.setPadding(0, 0, ui.dp(10), 0);
    for (int a : willing) {
      Button follow = ui.addWeighted(row, small(tr("Let %1$s follow", Assistants.name(this, a)), Ui.Kind.PRIMARY, v -> run(tr("Sending…"), () -> hub.follow(a))), row.getChildCount() == 0 ? 0 : 8);
      follow.setEnabled(busy.isEmpty());
    }
    if (!willing.isEmpty()) ui.add(card, row, 6);
  }

  private void sendNow() {
    run(tr("Sending…"), hub::sendNow);
  }

  private void meetingMenu(View anchor, String id, Meeting.Kept m) {
    PopupMenu p = new PopupMenu(this, anchor);
    if (m.open.startsWith("https://")) p.getMenu().add(0, 1, 0, tr("Open the page ↗"));
    if (m.followed()) p.getMenu().add(0, 2, 0, tr("Stop following"));
    p.setOnMenuItemClickListener(
        item -> {
          if (item.getItemId() == 1) open(m.open);
          else run(tr("Sending…"), () -> hub.feed.end(id));
          return true;
        });
    p.show();
  }

  private void open(String link) {
    try {
      startActivity(Link.view(link));
    } catch (RuntimeException ex) {
      fail(tr("No app opens this link: %1$s", link));
    }
  }

  // ------------------------------------------------------------------ the page

  private void askToOpen(Uri u) {
    if (isFinishing() || isDestroyed()) return;
    String all = u.toString(), shown = all.length() > 300 ? all.substring(0, 300) + "… (" + I18n.plural(all.length(), "%1$d character", "%1$d characters") + ")" : all;
    new AlertDialog.Builder(this)
        .setTitle(tr("Open this link in the browser?"))
        .setMessage(shown)
        .setPositiveButton(tr("Open"), (d, w) -> {
          try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
          } catch (RuntimeException ex) {
            fail(tr("No app opens this link: %1$s", shown));
          }
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  /** The page's view, made when there is a page to show. Throws where this phone has none that works. */
  private void makeWeb() {
    if (web != null) return;
    web = new WebView(this);
    WebSettings s = web.getSettings();
    // The page of the meeting reads nothing on the phone and loads nothing from outside (it is one
    // self-contained file). No scripts: one could send what was said out over WebRTC, which nothing
    // else in a WebView stops.
    s.setJavaScriptEnabled(false);
    s.setAllowFileAccess(false);
    s.setAllowContentAccess(false);
    s.setBlockNetworkLoads(true);
    s.setDomStorageEnabled(false);
    s.setAlgorithmicDarkeningAllowed(false);
    web.setWebViewClient(
        new WebViewClient() {
          @Override
          public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            // A link on the page opens in the browser, not in place of the page, and only when you
            // has seen where it leads: an address can carry what was said.
            Uri u = request.getUrl();
            if (request.hasGesture() && ("https".equals(u.getScheme()) || "http".equals(u.getScheme()))) askToOpen(u);
            return true;
          }

          /** The page brought its view down (too much for it): the app and a recording go on. */
          @Override
          public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            pagePane.removeView(view);
            view.destroy();
            if (web == view) web = null;
            hub.log("meeting: the page's view stopped" + (detail.didCrash() ? " (crashed)" : ""));
            pageBroken = tr("The meeting page stopped working. It is shown again with its next version.");
            render();
            return true;
          }

          @Override
          public void onPageFinished(WebView view, String url) {
            // A new version of the page keeps the place you were reading.
            if (keepScroll > 0) {
              int y = keepScroll;
              view.postDelayed(() -> view.scrollTo(0, y), 100);
            }
            keepScroll = -1;
          }
        });
    pagePane.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
  }

  /** Shows the page of the meeting (reload: it changed), or why there's none. */
  private void showPage(boolean reload) {
    String id = currentId();
    if (listing || !(pageTab || full)) {
      shownPageFor = "";
      return;
    }
    if (reload || !id.equals(shownPageFor) || hub.pageAt(id) != shownPageAt) { // Also one that came while the screen was off.
      shownPageAt = hub.pageAt(id);
      pageBroken = "";
      boolean same = id.equals(shownPageFor);
      shownPageFor = id;
      if (hub.hasPage(id) && !io.isShutdown())
        io.execute(() -> {
          String html = hub.page(id);
          boolean scripts = Meeting.scripted(html);
          Meeting.Kept m = hub.meetingOf(id);
          String open = m == null ? "" : m.open;
          main.post(() -> load(id, html, same, scripts, open));
        });
    }
    boolean there = hub.hasPage(id) && pageBroken.isEmpty();
    pagePane.setVisibility(there ? View.VISIBLE : View.GONE);
    nopage.setVisibility(there ? View.GONE : View.VISIBLE);
    nopage.setText(pageBroken.isEmpty() ? tr("The meeting page appears here once there is one, a few minutes into the meeting.") : pageBroken);
  }

  /** same: a new version of the page you are reading. */
  private void load(String id, String html, boolean same, boolean scripts, String open) {
    if (isDestroyed() || !id.equals(shownPageFor)) return;
    try {
      if (html.isEmpty()) throw new IllegalStateException(tr("it can't be read"));
      makeWeb();
      scriptRow.setVisibility(scripts ? View.VISIBLE : View.GONE);
      scriptOpen.setVisibility(open.startsWith("https://") ? View.VISIBLE : View.GONE);
      scriptOpen.setOnClickListener(v -> open(open));
      keepScroll = same ? web.getScrollY() : -1;
      web.loadDataWithBaseURL(null, Meeting.alone(html), "text/html", "utf-8", null);
    } catch (RuntimeException ex) { // No WebView on this phone, or it is switched off.
      hub.log("meeting: the page can't be shown: " + ex);
      pageBroken = tr("The meeting page can't be shown on this phone: %1$s", String.valueOf(ex.getMessage()));
      render();
    }
  }

  private void setFull(boolean on) {
    full = on;
    if (on) pageTab = true;
    android.view.WindowInsetsController c = getWindow().getInsetsController();
    if (c != null) {
      if (on) {
        c.hide(WindowInsets.Type.systemBars());
        c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
      } else c.show(WindowInsets.Type.systemBars());
    }
    root.requestApplyInsets();
    render();
  }

  // ------------------------------------------------------------------ the transcript

  private boolean nearBottom() {
    View child = scroller.getChildAt(0);
    return child == null || child.getBottom() - (scroller.getHeight() + scroller.getScrollY()) < ui.dp(48);
  }

  private void renderTranscript(LiveTranscript.Snapshot s) {
    boolean liveView = viewing.isEmpty();
    String id = liveView ? s.id() : shown == null ? "" : shown.id;
    List<LiveTranscript.Turn> turns = liveView ? s.turns() : shown == null ? List.of() : shown.turns();
    boolean follow = nearBottom();
    if (!id.equals(renderedId) || turns.size() < renderedCount) {
      // Another transcript: drawn anew, from the top for a past one, at its end for the live one.
      turnsBox.removeAllViews();
      renderedId = id;
      renderedCount = 0;
      renderedSpeaker = null;
      partialView = null;
      latest.setVisibility(View.GONE);
      follow = liveView;
      if (!liveView) scroller.post(() -> scroller.scrollTo(0, 0));
    }
    int before = turnsBox.getChildCount();
    if (partialView != null) {
      turnsBox.removeView(partialView);
      partialView = null;
    }
    for (int i = renderedCount; i < turns.size(); i++) {
      LiveTranscript.Turn t = turns.get(i);
      if (t.gap()) {
        TextView g = ui.text("— " + gapLine(t) + " —", 13, Ui.WARN);
        g.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
        g.setPadding(0, ui.dp(10), 0, 0);
        turnsBox.addView(g);
        renderedSpeaker = null;
        continue;
      }
      if (!t.speaker().equals(renderedSpeaker)) turnsBox.addView(whoLine(t.speaker(), t.at()));
      renderedSpeaker = t.speaker();
      turnsBox.addView(turnText(t.text(), false));
    }
    renderedCount = turns.size();
    LiveTranscript.Partial p = liveView ? s.partial() : null;
    if (p != null) {
      LinearLayout box = ui.vertical();
      if (!p.speaker().equals(renderedSpeaker)) box.addView(whoLine(p.speaker(), System.currentTimeMillis()));
      box.addView(turnText(p.text(), true));
      turnsBox.addView(box);
      partialView = box;
    }
    boolean empty = turns.isEmpty() && p == null;
    if (empty) {
      turnsBox.removeView(emptyView);
      String text;
      if (!liveView) text = tr("Nothing was said in this transcript.");
      else if (s.state() == LiveTranscript.State.RECORDING)
        text = s.connection() == LiveTranscript.Connection.OPEN ? tr("Listening… Words appear here as they are spoken.") : hub.otherService() ? tr("Connecting…") : tr("Connecting to AssemblyAI…");
      else text = tr("Press Start. What the microphone hears (the room, or a meeting on another device's speaker) is written down live, and the speakers told apart. After Start, an assistant can follow it as a meeting.");
      emptyView.setText(text);
      turnsBox.addView(emptyView);
    } else turnsBox.removeView(emptyView);
    boolean grew = turnsBox.getChildCount() != before || p != null;
    if (follow) scroller.post(() -> scroller.scrollTo(0, turnsBox.getHeight()));
    else if (grew && liveView) latest.setVisibility(View.VISIBLE);
  }

  /** The gap line in the phone's language (the saved text is English, for the assistant). */
  private static String gapLine(LiveTranscript.Turn t) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d\\d:\\d\\d)–(\\d\\d:\\d\\d)").matcher(t.text());
    return m.find() ? tr("No connection %1$s–%2$s: words said then may be missing.", m.group(1), m.group(2)) : t.text();
  }

  private View whoLine(String speaker, long at) {
    LinearLayout w = ui.horizontal();
    w.setPadding(0, ui.dp(12), 0, ui.dp(2));
    TextView name = ui.text(speaker.isEmpty() ? tr("Speaker") : tr("Speaker %1$s", speaker), 13, Ui.TEAL);
    name.setTypeface(Ui.MEDIUM);
    w.addView(name);
    w.addView(ui.text("  " + LiveTranscript.clockTime(at), 12, Ui.MUTED));
    return w;
  }

  private TextView turnText(String text, boolean partial) {
    TextView t = ui.text(text, 16, partial ? Ui.MUTED : Ui.INK);
    if (partial) t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
    t.setTextIsSelectable(!partial);
    t.setPadding(0, ui.dp(2), 0, ui.dp(2));
    return t;
  }

  // ------------------------------------------------------------------ the list

  private List<LiveTranscript.Summary> summaries = new ArrayList<>();
  private List<String> unreadable = new ArrayList<>();

  private void showList() {
    listing = true;
    pageTab = false;
    render();
    loadList();
  }

  private void loadList() {
    io.execute(
        () -> {
          List<String> bad = new ArrayList<>();
          List<LiveTranscript.Summary> l = hub.store.list(bad);
          main.post(() -> {
            summaries = l;
            unreadable = bad;
            renderList();
          });
        });
  }

  private void renderList() {
    listBox.removeAllViews();
    String q = search.getText().toString().trim().toLowerCase(Locale.getDefault());
    String liveId = hub.live.snapshot().id();
    boolean recording = hub.live.state() == LiveTranscript.State.RECORDING;
    int n = 0;
    for (LiveTranscript.Summary x : summaries) {
      String day = Transcripts.when(x.startedAt());
      if (!q.isEmpty() && !(x.text() + " " + day).toLowerCase(Locale.getDefault()).contains(q)) continue;
      n++;
      boolean now = x.id().equals(liveId);
      LinearLayout item = ui.add(listBox, ui.card(now ? Ui.TEAL_TINT : Ui.BG, Ui.LINE), 8);
      item.setForeground(ripple());
      LinearLayout head = ui.horizontal();
      boolean talking = TalkHub.get(this).running(x.id());
      head.addView(ui.strong(day, 15), new LinearLayout.LayoutParams(0, -2, 1));
      if (now) head.addView(ui.text(recording ? tr("● now") : tr("current"), 13, recording ? Ui.REC : Ui.TEAL));
      if (talking) head.addView(ui.text(tr("● now"), 13, Ui.REC));
      item.addView(head);
      String meta = duration(x.recordedMs()) + " · " + I18n.plural(x.words(), "%1$d word", "%1$d words") + (x.meeting() ? " · " + tr("Meeting") : "") + (x.talk().isEmpty() ? "" : " · " + x.talk());
      TextView metaView = ui.text(meta, 13, Ui.MUTED);
      metaView.setSingleLine(true);
      metaView.setEllipsize(android.text.TextUtils.TruncateAt.END);
      item.addView(metaView);
      TextView preview = ui.text(x.preview().isEmpty() ? tr("(no words yet)") : x.preview(), 14, Ui.BODY);
      preview.setMaxLines(2);
      preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
      ui.add(item, preview, 4);
      item.setOnClickListener(v -> {
        if (!x.talk().isEmpty()) {
          Intent open = new Intent(this, TalkActivity.class);
          startActivity(talking ? open : open.putExtra(TalkActivity.ID, x.id()));
          return;
        }
        listing = false;
        view(now ? "" : x.id());
      });
    }
    if (n == 0) ui.add(listBox, ui.text(q.isEmpty() ? tr("Your transcripts appear here.") : tr("No transcript has these words."), 15, Ui.MUTED), 16);
    for (String bad : unreadable) ui.add(listBox, ui.text(tr("The transcript %1$s can't be read: its file is damaged.", bad), 13, Ui.WARN), 8);
  }

  private void view(String id) {
    if (id.isEmpty()) {
      viewing = "";
      shown = null;
      pageTab = false;
      hub.view("");
      render();
      return;
    }
    io.execute(
        () -> {
          try {
            LiveTranscript.Transcript t = hub.load(id);
            main.post(() -> {
              viewing = id;
              shown = t;
              pageTab = false;
              listing = false;
              hub.view(id);
              render();
            });
          } catch (Exception ex) {
            main.post(() -> fail(ex.getMessage()));
          }
        });
  }

  // ------------------------------------------------------------------ actions

  interface Work {
    void run() throws Exception;
  }

  /** Runs an action off the main thread, saying what it waits for; a failure shows on screen. */
  private void run(String waiting, Work w) {
    if (!busy.isEmpty()) return;
    busy = waiting;
    callError = "";
    callFix = null;
    render();
    io.execute(
        () -> {
          String error = "";
          try {
            w.run();
          } catch (Exception ex) {
            error = String.valueOf(ex.getMessage());
            hub.log("live transcript: action failed: " + error);
          }
          String e = error;
          LiveTranscript.Transcript reloaded = null;
          if (!viewing.isEmpty())
            try {
              reloaded = hub.load(viewing);
            } catch (Exception ignored) {
              /* Shown as it was. */
            }
          LiveTranscript.Transcript r = reloaded;
          main.post(() -> {
            busy = "";
            callError = e;
            if (r != null && r.id.equals(viewing)) shown = r;
            render();
          });
        });
  }

  private void fail(String why) {
    callError = why;
    callFix = null;
    render();
  }

  private void startTapped() {
    callError = "";
    callFix = null;
    if (TalkHub.get(this).session != null) {
      fail(tr("A conversation is going on. End it first."));
      return;
    }
    try {
      hub.key();
    } catch (Exception ex) {
      callError = ex.getMessage();
      callFixLabel = tr("Open settings");
      callFix = this::openKeySettings;
      render();
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("askedTranscriptNotifications", false)) {
      // The recording's notification (with Pause and Send now) and a paused recording's warning.
      prefs.edit().putBoolean("askedTranscriptNotifications", true).apply();
      requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
      return;
    }
    if (prefs.getBoolean(PHONE_SOUND, true)) {
      MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
      try {
        // The whole screen, not one app: what Android records then is every app's sound it allows.
        startActivityForResult(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()), REQ_PROJECTION);
        return;
      } catch (RuntimeException ex) {
        hub.phoneNote = tr("The phone's sound can't be recorded (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
      }
    } else hub.phoneNote = "";
    begin(0, null);
  }

  private void begin(int code, Intent data) {
    viewing = "";
    shown = null;
    listing = false;
    try {
      TranscriptService.start(this, code, data);
    } catch (RuntimeException ex) {
      hub.log("live transcript: the service couldn't start: " + ex);
      fail(tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())));
    }
    render();
  }

  private void endTapped() {
    LiveTranscript.Snapshot s = hub.live.snapshot();
    String id = s.id();
    boolean meeting = s.meeting() != null && s.meeting().followed();
    String msg = meeting ? tr("Recording stops and this transcript is kept. %1$s gets what wasn't sent yet, and that it's over. The next Start begins a new transcript.", Assistants.name(this, s.meeting().assistant)) : tr("Recording stops and this transcript is kept. The next Start begins a new transcript.");
    new AlertDialog.Builder(this)
        .setTitle(meeting ? tr("End the meeting?") : tr("End this transcript?"))
        .setMessage(msg)
        .setPositiveButton(tr("End it"), (d, w) -> {
          pageTab = false;
          run(tr("Ending…"), () -> {
            hub.newTranscript();
            // The ended meeting stays on screen: its last page arrives there.
            if (meeting) main.post(() -> view(id));
          });
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private void openKeySettings() {
    startActivity(new Intent(this, MainActivity.class).putExtra("open", hub.otherService() || BuildConfig.BETA && !hub.live.keyRefused() ? "access" : "live").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
  }

  private void explainSources() {
    new AlertDialog.Builder(this)
        .setTitle(tr("What is recorded"))
        .setMessage(tr("The microphone: the room, or a meeting on another device's speaker.\n\nThe phone's own sound, when it's on: videos, browser tabs and other media playing on this phone. Android asks each time you start, and stops it when the screen locks or from the status bar; the microphone goes on.\n\nNot recorded: calls and meeting apps on this phone (phone calls, Zoom, Meet, Teams and the like). Android keeps their sound from other apps, and while a call is on it may give this app only silence from the microphone. The screen says so when that happens.") + "\n\n" + priceLine())
        .setPositiveButton(tr("OK"), null)
        .show();
  }

  private void menu(View anchor) {
    PopupMenu p = new PopupMenu(this, anchor);
    String id = listing ? "" : currentId();
    if (!id.isEmpty()) {
      p.getMenu().add(0, 1, 0, tr("Copy as Markdown"));
      p.getMenu().add(0, 2, 0, tr("Save as Markdown…"));
      if (!viewing.isEmpty()) p.getMenu().add(0, 3, 0, tr("Delete this transcript"));
    }
    p.getMenu().add(0, 4, 0, tr("Recording log"));
    p.getMenu().add(0, 5, 0, tr("What is recorded"));
    p.setOnMenuItemClickListener(
        item -> {
          switch (item.getItemId()) {
            case 1 -> copy(id);
            case 2 -> save(id);
            case 3 -> delete(id);
            case 4 -> showLog();
            case 5 -> explainSources();
            default -> {}
          }
          return true;
        });
    p.show();
  }

  private void copy(String id) {
    try {
      String md = LiveTranscript.toMarkdown(hub.load(id));
      getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(tr("Transcript"), md));
      android.widget.Toast.makeText(this, tr("Copied"), android.widget.Toast.LENGTH_SHORT).show();
    } catch (Exception ex) {
      fail(tr("Couldn't copy it: %1$s", String.valueOf(ex.getMessage())));
    }
  }

  private void save(String id) {
    try {
      LiveTranscript.Transcript t = hub.load(id);
      savingId = id;
      String name = "Transcript " + new java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(new java.util.Date(t.startedAt)) + ".md";
      startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/markdown").putExtra(Intent.EXTRA_TITLE, name), REQ_SAVE);
    } catch (Exception ex) {
      fail(tr("Couldn't save it: %1$s", String.valueOf(ex.getMessage())));
    }
  }

  private void delete(String id) {
    new AlertDialog.Builder(this)
        .setTitle(tr("Delete this transcript?"))
        .setMessage(tr("It is removed from this phone."))
        .setPositiveButton(tr("Delete"), (d, w) -> run(tr("Deleting…"), () -> {
          hub.remove(id);
          main.post(() -> {
            viewing = "";
            shown = null;
            showList();
          });
        }))
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private void showLog() {
    String log = hub.recentLog(300);
    TextView t = ui.mono(log.isEmpty() ? tr("Nothing logged yet.") : log, 11, Ui.BODY);
    t.setTextIsSelectable(true);
    t.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
    ScrollView sv = new ScrollView(this);
    sv.addView(t);
    sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
    new AlertDialog.Builder(this)
        .setTitle(tr("Recording log"))
        .setView(sv)
        .setPositiveButton(tr("Copy"), (d, w) -> getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(tr("Recording log"), log)))
        .setNegativeButton(tr("Close"), null)
        .show();
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(code, permissions, results);
    boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
    if (code == REQ_MIC) {
      if (granted) startTapped();
      else {
        callError = tr("Dictate & Delegate may not use the microphone, so nothing can be recorded. Allow it in Android's settings.");
        callFixLabel = tr("Open Android settings");
        callFix = () -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
        render();
      }
    } else if (code == REQ_NOTIFY) startTapped(); // Asked once; it records either way (the screen says when they're off).
  }

  @Override
  protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code == REQ_PROJECTION) {
      if (result == RESULT_OK && data != null) {
        hub.phoneNote = "";
        begin(result, data);
      } else {
        hub.phoneNote = tr("The phone's sound isn't recorded: Android's sharing wasn't allowed. Only the microphone is recorded.");
        begin(0, null);
      }
    } else if (code == REQ_SAVE && result == RESULT_OK && data != null && data.getData() != null) {
      Uri uri = data.getData();
      String id = savingId;
      run(tr("Saving…"), () -> {
        String md = LiveTranscript.toMarkdown(hub.load(id));
        try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
          if (out == null) throw new java.io.IOException(tr("Android gave no file to write to."));
          out.write(md.getBytes(StandardCharsets.UTF_8));
        }
        main.post(() -> android.widget.Toast.makeText(this, tr("Saved"), android.widget.Toast.LENGTH_SHORT).show());
      });
    }
  }
}
