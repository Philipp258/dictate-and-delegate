package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The translator's screen: choosing the languages, the conversation while it goes on, and one that
 * is over. Everything needed while talking is at the bottom, for one hand; the conversation itself
 * lives in TalkHub and goes on without this screen.
 */
public final class TalkActivity extends Activity {
  /** Extras: subtitles instead of a conversation; a saved one to show. */
  static final String LISTEN = "listen", ID = "id";
  private static final int REQ_PROJECTION = 1, REQ_MIC = 2, REQ_SAVE = 3, REQ_NOTIFY = 4;

  private Ui ui;
  private TalkHub hub;
  private SharedPreferences prefs;
  private boolean listen, more;
  /** The saved conversation shown, "" for the running one or the choices. */
  private String past = "";
  private LiveTranscript.Transcript saved;
  private String error = "";

  private LinearLayout root;
  /** What's built now: "setup", "live" or "past" with its id. */
  private String built = "";
  private TalkView view;
  private TextView state, timer, trouble;
  private Button fix, pause, voice, end;
  private LinearLayout troubleBox;
  private LevelMeter meter;
  private String savingId = "";

  private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
  private final Runnable onChange = this::render;
  private final Runnable tick =
      new Runnable() {
        public void run() {
          clock();
          main.postDelayed(this, 200);
        }
      };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    Ui.theme(this);
    I18n.init(this);
    ui = new Ui(this);
    hub = TalkHub.get(this);
    prefs = TalkHub.prefs(this);
    root = ui.vertical();
    root.setBackgroundColor(Ui.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    setContentView(root);
    if (state != null) {
      listen = state.getBoolean(LISTEN);
      past = state.getString(ID, "");
      load();
    } else from(getIntent());
    getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::finish);
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    out.putBoolean(LISTEN, listen);
    out.putString(ID, past);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    from(intent);
    render();
  }

  private void from(Intent intent) {
    error = "";
    listen = intent.getBooleanExtra(LISTEN, listen);
    past = intent.getStringExtra(ID) == null ? "" : intent.getStringExtra(ID);
    // From the notification or the floating window after it ended: that one.
    if (past.isEmpty() && !intent.hasExtra(LISTEN) && hub.session == null && hub.ended != null) past = hub.ended;
    load();
  }

  private void load() {
    saved = null;
    if (past.isEmpty()) return;
    try {
      saved = hub.load(past);
      if (saved.talk == null) throw new java.io.IOException(tr("This isn't a conversation."));
    } catch (Exception ex) {
      error = String.valueOf(ex.getMessage());
      past = "";
      saved = null;
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    hub.screenOpen = true;
    hub.listen(onChange);
    hub.changed(); // The floating window goes.
    built = ""; // Settings may have changed meanwhile.
    render();
    main.post(tick);
  }

  @Override
  protected void onPause() {
    super.onPause();
    hub.screenOpen = false;
    hub.unlisten(onChange);
    main.removeCallbacks(tick);
    hub.changed(); // The floating window comes, if wanted.
  }

  // ------------------------------------------------------------------ which screen

  private boolean wasLive;

  private void render() {
    if (isFinishing() || isDestroyed()) return;
    TalkSession s = hub.session;
    boolean live = s != null && past.isEmpty();
    if (s != null && !wasLive && past.isEmpty()) wasLive = true;
    if (s == null && wasLive) {
      // It just ended here: shown as it was, or back to the choices when nothing was said.
      wasLive = false;
      past = hub.ended == null ? "" : hub.ended;
      load();
    }
    String want = live ? "live" : past.isEmpty() ? "setup" : "past" + past;
    if (!want.equals(built)) {
      built = want;
      root.removeAllViews();
      view = null;
      if (live) buildLive(s);
      else if (past.isEmpty()) buildSetup();
      else buildPast();
      if (live) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    if (live) renderLive(s.view());
    if (!hub.startError.isEmpty()) {
      error = hub.startError;
      hub.startError = "";
      again();
    }
  }

  /** ‹ title, and what's at its right. */
  private LinearLayout top(String title, View right) {
    LinearLayout t = ui.horizontal();
    t.setPadding(ui.dp(4), 0, ui.dp(8), 0);
    t.addView(icon("←", tr("Back"), v -> finish()));
    TextView name = ui.title(title, 19);
    name.setSingleLine(true);
    name.setEllipsize(android.text.TextUtils.TruncateAt.END);
    t.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
    if (right != null) t.addView(right);
    root.addView(t);
    return t;
  }

  private TextView icon(String glyph, String description, View.OnClickListener click) {
    TextView t = ui.text(glyph, 21, Ui.INK);
    t.setGravity(Gravity.CENTER);
    t.setContentDescription(description);
    t.setOnClickListener(click);
    android.util.TypedValue v = new android.util.TypedValue();
    getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, v, true);
    t.setBackground(getDrawable(v.resourceId));
    t.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    return t;
  }

  // ------------------------------------------------------------------ the choices

  private void buildSetup() {
    Talk.Config c = TalkHub.config(this, listen);
    top(listen ? tr("Subtitles") : tr("Conversation"), icon("☰", tr("Past conversations"), v -> startActivity(new Intent(this, TranscriptActivity.class).putExtra(TranscriptActivity.LIST, true))));
    ScrollView scroll = new ScrollView(this);
    LinearLayout page = ui.vertical();
    page.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(20));
    scroll.addView(page);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    ui.add(page, ui.text(listen ? tr("Everything the microphone hears, translated as you listen: a talk, a film, people next to you.") : tr("Put the phone between you. Each of you talks as usual; the app tells who speaks and translates both ways."), 15, Ui.MUTED), 0);
    if (listen) language(page, tr("Translate into"), c.mine(), TalkHub.INTO, 16);
    else {
      language(page, tr("You speak"), c.mine(), TalkHub.MINE, 16);
      LinearLayout swap = ui.horizontal();
      swap.setGravity(Gravity.CENTER);
      swap.addView(icon("⇅", tr("Swap the languages"), v -> {
        prefs.edit().putString(TalkHub.MINE, c.theirs()).putString(TalkHub.THEIRS, c.mine()).apply();
        again();
      }));
      ui.add(page, swap, 0);
      language(page, tr("The other person speaks"), c.theirs(), TalkHub.THEIRS, 0);
      if (c.transcribeOnly()) ui.add(page, ui.text(tr("Both the same: it's only written down, not translated."), 13, Ui.MUTED), 8);
    }
    LinearLayout options = ui.add(page, ui.card(Ui.SOFT_BG, 0), 16);
    options.setPadding(0, ui.dp(2), 0, ui.dp(2));
    boolean text = TalkAccess.text(this);
    if (listen) {
      Switch phone = ui.toggle(prefs.getBoolean(TalkHub.PHONE_SOUND, false));
      phone.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(TalkHub.PHONE_SOUND, on).apply());
      LinearLayout row = ui.row(tr("Also the phone's own sound"), tr("Videos and other media. Android asks when you start."), phone, null);
      row.setOnClickListener(v -> phone.toggle());
      options.addView(row);
    } else {
      Switch aloud = ui.toggle(text && prefs.getBoolean(TalkHub.ALOUD, false));
      aloud.setEnabled(text);
      aloud.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(TalkHub.ALOUD, on).apply());
      LinearLayout row = ui.row(tr("Read translations aloud"), text ? tr("Stops when someone speaks") : tr("Needs an OpenRouter key"), aloud, null);
      if (text) row.setOnClickListener(v -> aloud.toggle());
      options.addView(row);
      if (!c.transcribeOnly()) {
        options.addView(ui.divider());
        options.addView(ui.row(tr("Help along the way"), !text ? tr("Needs an OpenRouter key") : role(c.role()) + " · " + roleNote(c.role()), null, text ? v -> chooseRole(c.role()) : null));
      }
    }
    // Works, and what would do more: said here, where it matters, and nowhere else.
    if (hub.session == null && !Cloud.on() && !TalkAccess.soniox(this) && TalkAccess.sonioxKey(this).isEmpty() && text) {
      ui.add(page, ui.text(tr("It works with your OpenRouter key: each sentence is translated once it is finished. With a Soniox key, or the cloud with an invite, you also read along while someone is still speaking."), 13, Ui.MUTED), 14);
      Ui.Flow ways = ui.add(page, ui.flow(), 6);
      ways.addView(ui.chip(tr("Add a Soniox key"), false, v -> settings("soniox")));
      ways.addView(ui.chip(Cloud.signedIn() ? tr("Use the cloud") : tr("I have an invite"), false, v -> settings(Cloud.signedIn() ? "access" : "cloud")));
    }
    if (!more) ui.add(page, ui.button(tr("More options"), Ui.Kind.QUIET, v -> {
      more = true;
      again();
    }), 4);
    else moreOptions(page, c);

    LinearLayout foot = ui.vertical();
    foot.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12));
    String blocked = hub.blocked();
    String why = error.isEmpty() ? blocked : error;
    if (!why.isEmpty()) {
      LinearLayout card = ui.card(Ui.WARN_SOFT, 0);
      card.addView(ui.text(why, 15, Ui.WARN));
      if (!TalkAccess.missing(this).isEmpty()) {
        Button b = ui.button(tr("Open settings"), Ui.Kind.QUIET, v -> settings("access"));
        b.setPadding(0, 0, 0, 0);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        card.addView(b);
      }
      foot.addView(card);
    }
    Button start = ui.button(tr("Start"), Ui.Kind.PRIMARY, v -> startTapped());
    start.setMinHeight(ui.dp(64));
    start.setTextSize(18);
    start.setEnabled(blocked.isEmpty());
    start.setAlpha(blocked.isEmpty() ? 1 : 0.4f);
    ui.add(foot, start, 8);
    TextView where = ui.text(where(), 12, Ui.MUTED);
    where.setGravity(Gravity.CENTER);
    ui.add(foot, where, 8);
    root.addView(foot);
  }

  private void again() {
    built = "";
    render();
  }

  /** Where the sound goes, in one line. */
  private String where() {
    String who = TalkAccess.soniox(this) ? "Soniox" : "ElevenLabs";
    return (Cloud.on() ? tr("What is said goes through the cloud to %1$s.", who) : TalkAccess.soniox(this) ? tr("What is said goes to %1$s, with your key.", who) : tr("What is said goes through OpenRouter to %1$s, with your key.", who)) + " " + tr("The text is kept on this phone.");
  }

  private void language(LinearLayout page, String label, String code, String key, int gap) {
    Languages.Language l = Languages.of(code);
    LinearLayout card = ui.add(page, ui.card(Ui.PANEL, 0), gap);
    card.setMinimumHeight(ui.dp(84));
    card.setGravity(Gravity.CENTER_VERTICAL);
    card.addView(ui.text(label, 13, Ui.MUTED));
    LinearLayout row = ui.horizontal();
    row.addView(ui.title(l.flag() + "  " + l.name(), 23), new LinearLayout.LayoutParams(0, -2, 1));
    row.addView(ui.text("▾", 20, Ui.MUTED));
    ui.add(card, row, 2);
    card.setOnClickListener(v -> chooseLanguage(label, code, key));
  }

  private void chooseLanguage(String label, String now, String key) {
    String[] names = new String[Languages.ALL.length];
    int at = -1;
    for (int i = 0; i < names.length; i++) {
      Languages.Language l = Languages.ALL[i];
      names[i] = l.flag() + "  " + l.name();
      if (l.code().equals(now)) at = i;
    }
    new AlertDialog.Builder(this)
        .setTitle(label)
        .setSingleChoiceItems(names, at, (d, which) -> {
          prefs.edit().putString(key, Languages.ALL[which].code()).apply();
          d.dismiss();
          again();
        })
        .show();
  }

  private static String role(Talk.Role r) {
    return switch (r) {
      case HELPER -> tr("Helper");
      case TEACHER -> tr("Teacher");
      default -> tr("Just translate");
    };
  }

  private static String roleNote(Talk.Role r) {
    return switch (r) {
      case HELPER -> tr("short notes on misunderstandings, facts and customs");
      case TEACHER -> tr("short corrections and explanations of the language");
      default -> tr("no notes");
    };
  }

  private void chooseRole(Talk.Role now) {
    Talk.Role[] all = Talk.Role.values();
    String[] names = new String[all.length];
    for (int i = 0; i < all.length; i++) names[i] = role(all[i]) + "\n" + roleNote(all[i]);
    new AlertDialog.Builder(this)
        .setTitle(tr("Help along the way"))
        .setSingleChoiceItems(names, now.ordinal(), (d, which) -> {
          prefs.edit().putString(TalkHub.ROLE, all[which].name()).apply();
          d.dismiss();
          again();
        })
        .show();
  }

  private void moreOptions(LinearLayout page, Talk.Config c) {
    if (!listen) {
      ui.add(page, ui.strong(tr("How long a pause ends a turn"), 15), 18);
      ui.add(page, ui.text(tr("Longer leaves time to think; shorter reads aloud sooner."), 13, Ui.MUTED), 2);
      Ui.Flow pauses = ui.add(page, ui.flow(), 8);
      for (int ms : new int[] {1000, 1500, 2000, 3000})
        pauses.addView(ui.chip(tr("%1$s s", new java.text.DecimalFormat("0.#").format(ms / 1000.0)), c.silenceMs() == ms, v -> {
          prefs.edit().putInt(TalkHub.SILENCE, ms).apply();
          again();
        }));
      ui.add(page, ui.strong(tr("Voice"), 15), 18);
      Ui.Flow voices = ui.add(page, ui.flow(), 8);
      String now = TalkReader.choice(this).id();
      for (Voice.Choice v : Voice.CHOICES)
        if (TalkReader.speaksMany(v))
          voices.addView(ui.chip(v.name().replaceAll("^(Fish Audio Drama 3|Gemini Flash Lite TTS) · ", ""), v.id().equals(now), x -> {
            prefs.edit().putString(TalkReader.VOICE, v.id()).apply();
            again();
          }));
    }
    ui.add(page, ui.strong(tr("Who listens"), 15), 18);
    ui.add(page, ui.text(tr("Soniox tells voices apart and translates while someone speaks. ElevenLabs Scribe goes by the language, and translates line by line."), 13, Ui.MUTED), 2);
    Ui.Flow services = ui.add(page, ui.flow(), 8);
    String now = prefs.getString(TalkAccess.SERVICE, TalkAccess.AUTO);
    String[][] all = {{TalkAccess.AUTO, tr("By itself")}, {TalkAccess.SONIOX, "Soniox"}, {TalkAccess.SCRIBE, "ElevenLabs Scribe"}};
    for (String[] s : all)
      services.addView(ui.chip(s[1], s[0].equals(now), v -> {
        prefs.edit().putString(TalkAccess.SERVICE, s[0]).apply();
        error = "";
        again();
      }));
  }

  private void settings(String page) {
    startActivity(new Intent(this, MainActivity.class).putExtra("open", page).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
  }

  // ------------------------------------------------------------------ starting

  private void startTapped() {
    error = "";
    if (!hub.blocked().isEmpty()) {
      again();
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("askedTalkNotifications", false)) {
      prefs.edit().putBoolean("askedTalkNotifications", true).apply();
      requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
      return;
    }
    if (listen && prefs.getBoolean(TalkHub.PHONE_SOUND, false))
      try {
        startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()), REQ_PROJECTION);
        return;
      } catch (RuntimeException ex) {
        error = tr("The phone's sound can't be used (%1$s). The microphone goes on.", String.valueOf(ex.getMessage()));
      }
    begin(0, null);
  }

  private void begin(int code, Intent data) {
    try {
      TalkService.start(this, listen, code, data);
    } catch (RuntimeException ex) {
      error = tr("Android didn't let the conversation start: %1$s", String.valueOf(ex.getMessage()));
      again();
    }
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(code, permissions, results);
    if (code == REQ_NOTIFY || code == REQ_MIC && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startTapped();
    else if (code == REQ_MIC) {
      error = tr("The app may not use the microphone, so it can't hear anyone. Allow it in Android's settings: Apps → this app → Permissions.");
      again();
    }
  }

  @Override
  protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code == REQ_PROJECTION) {
      begin(result == RESULT_OK ? result : 0, result == RESULT_OK ? data : null);
      if (result != RESULT_OK) main.postDelayed(() -> {
        hub.phoneNote = tr("The phone's sound isn't heard: Android's sharing wasn't allowed. Only the microphone is.");
        hub.changed();
      }, 500);
    } else if (code == REQ_SAVE && result == RESULT_OK && data != null && data.getData() != null) {
      Uri uri = data.getData();
      try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
        if (out == null) throw new java.io.IOException(tr("Android gave no file to write to."));
        out.write(TalkKeep.markdown(hub.load(savingId)).getBytes(StandardCharsets.UTF_8));
        toast(tr("Saved"));
      } catch (Exception ex) {
        toast(tr("Couldn't save it: %1$s", String.valueOf(ex.getMessage())));
      }
    }
  }

  // ------------------------------------------------------------------ while it goes on

  private void buildLive(TalkSession s) {
    listen = s.config().listen();
    LinearLayout bar = ui.horizontal();
    bar.setPadding(ui.dp(4), 0, ui.dp(4), 0);
    bar.addView(icon("←", tr("Back; the conversation goes on"), v -> finish()));
    LinearLayout texts = ui.vertical();
    LinearLayout first = ui.horizontal();
    state = ui.strong("", 15);
    first.addView(state);
    timer = ui.mono("", 13, Ui.MUTED);
    timer.setPadding(ui.dp(8), 0, 0, 0);
    first.addView(timer);
    texts.addView(first);
    texts.addView(ui.text(TalkKeep.languages(s.config()), 12, Ui.MUTED));
    bar.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
    meter = new LevelMeter(this);
    LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ui.dp(15), ui.dp(20));
    ml.rightMargin = ui.dp(6);
    bar.addView(meter, ml);
    TextView size = icon("Aa", tr("Text size"), this::textSize);
    size.setTextSize(17);
    bar.addView(size);
    bar.addView(icon("⧉", tr("Floating window over other apps"), v -> floating()));
    root.addView(bar);

    view = new TalkView(this, false, s::retry);
    view.size(prefs.getInt(TalkHub.TEXT_SIZE, 21));
    root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));

    LinearLayout foot = ui.vertical();
    foot.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(10));
    troubleBox = ui.card(Ui.WARN_SOFT, 0);
    troubleBox.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9));
    trouble = ui.text("", 14, Ui.WARN);
    trouble.setMaxLines(5);
    troubleBox.addView(trouble);
    fix = ui.button(tr("Open settings"), Ui.Kind.QUIET, v -> settings("access"));
    fix.setPadding(0, 0, 0, 0);
    fix.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    troubleBox.addView(fix);
    foot.addView(troubleBox);
    LinearLayout row = ui.horizontal();
    if (s.config().aloud()) {
      voice = ui.addWeighted(row, ui.button("", Ui.Kind.OUTLINE, v -> {
        hub.aloud(!hub.aloud());
        render();
      }), 0);
      voice.setPadding(ui.dp(4), 0, ui.dp(4), 0);
    } else voice = null;
    pause = ui.addWeighted(row, ui.button("", Ui.Kind.OUTLINE, v -> pauseTapped()), row.getChildCount() == 0 ? 0 : 8);
    end = ui.addWeighted(row, ui.button("", Ui.Kind.RECORDING, v -> endTapped()), 8);
    for (Button b : new Button[] {pause, end}) b.setPadding(ui.dp(4), 0, ui.dp(4), 0);
    ui.add(foot, row, 6);
    root.addView(foot);
  }

  private void renderLive(TalkSession.View v) {
    boolean off = v.state() == TalkSession.State.PAUSED || v.state() == TalkSession.State.REFUSED, ending = v.state() == TalkSession.State.ENDING;
    state.setText(TalkHub.stateLine(v));
    state.setTextColor(v.state() == TalkSession.State.LISTENING ? Ui.TEAL : v.state() == TalkSession.State.RETRYING || v.state() == TalkSession.State.REFUSED ? Ui.WARN : Ui.MUTED);
    String why = hub.trouble(v);
    boolean unsaved = why.equals(hub.saveError) && !why.isEmpty();
    fix.setText(unsaved ? tr("Try again") : tr("Open settings"));
    fix.setOnClickListener(unsaved ? x -> hub.saveAgain() : x -> settings("access"));
    if (ending && !v.problem().isEmpty()) why = tr("The last words wait for the connection. You can end without them.");
    trouble.setText(why);
    troubleBox.setVisibility(why.isEmpty() ? View.GONE : View.VISIBLE);
    fix.setVisibility(unsaved || settingsHelp(v.code()) ? View.VISIBLE : View.GONE);
    pause.setText(off ? tr("▶ Resume") : tr("❚❚ Pause"));
    pause.setEnabled(!ending);
    pause.setAlpha(ending ? 0.4f : 1);
    end.setText(ending ? v.problem().isEmpty() ? tr("End now") : tr("End without them") : tr("End"));
    if (voice != null) {
      boolean on = hub.aloud();
      voice.setText(on ? tr("🔊 Voice on") : tr("🔇 Voice off"));
      voice.setTextColor(on ? Ui.TEAL : Ui.MUTED);
      voice.setContentDescription(on ? tr("Translations are read aloud. Turn off") : tr("Translations aren't read aloud. Turn on"));
    }
    view.show(v.talk(), true);
    clock();
  }

  private static boolean settingsHelp(String code) {
    return switch (code) {
      case "key_refused", "signed_out", "no_credit", "cloud_limit", "service_no_credit", "not_allowed", "blocked" -> true;
      default -> false;
    };
  }

  private void clock() {
    TalkSession s = hub.session;
    if (s == null || timer == null || !built.equals("live")) return;
    TalkSession.View v = s.view();
    timer.setText(TranscriptActivity.duration(v.talkedMs()));
    boolean on = v.state() == TalkSession.State.LISTENING || v.state() == TalkSession.State.RETRYING;
    meter.show(s.level(), on ? HandsFreeSession.Hearing.VOICE : HandsFreeSession.Hearing.QUIET, on ? Ui.TEAL : Ui.MUTED);
  }

  private void pauseTapped() {
    TalkSession s = hub.session;
    if (s == null) return;
    TalkSession.State now = s.view().state();
    if (now == TalkSession.State.PAUSED || now == TalkSession.State.REFUSED) TalkService.resumeTalk(this);
    else s.pause();
  }

  private void endTapped() {
    TalkSession s = hub.session;
    if (s == null) return;
    if (s.view().state() == TalkSession.State.ENDING) s.endNow();
    else s.end();
  }

  private void textSize(View anchor) {
    int[] sizes = {17, 21, 26, 32};
    String[] names = {tr("Small"), tr("Normal"), tr("Large"), tr("Very large")};
    PopupMenu p = new PopupMenu(this, anchor);
    for (int i = 0; i < sizes.length; i++) p.getMenu().add(0, i, 0, names[i]).setCheckable(true).setChecked(sizes[i] == prefs.getInt(TalkHub.TEXT_SIZE, 21));
    p.setOnMenuItemClickListener(
        item -> {
          prefs.edit().putInt(TalkHub.TEXT_SIZE, sizes[item.getItemId()]).apply();
          if (view != null) view.size(sizes[item.getItemId()]);
          return true;
        });
    p.show();
  }

  private void floating() {
    if (!android.provider.Settings.canDrawOverlays(this)) {
      new AlertDialog.Builder(this)
          .setTitle(tr("A window over other apps"))
          .setMessage(tr("It shows the translation while you use another app. Android asks you once to allow it: turn on “Allow display over other apps”, then come back."))
          .setPositiveButton(tr("Open Android settings"), (d, w) -> {
            prefs.edit().putBoolean(TalkHub.FLOAT, true).apply();
            try {
              startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", getPackageName(), null)));
            } catch (RuntimeException ex) {
              toast(tr("Android's settings didn't open: %1$s", String.valueOf(ex.getMessage())));
            }
          })
          .setNegativeButton(tr("Cancel"), null)
          .show();
      return;
    }
    prefs.edit().putBoolean(TalkHub.FLOAT, true).apply();
    moveTaskToBack(true);
  }

  // ------------------------------------------------------------------ one that is over

  private void buildPast() {
    top(Transcripts.when(saved.startedAt), icon("⋯", tr("More"), this::menu));
    Talk.Config c = Talk.config(saved.talk);
    TextView sub = ui.text(TalkKeep.languages(c) + " · " + TranscriptActivity.duration(saved.recordedMs), 13, Ui.MUTED);
    sub.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(6));
    root.addView(sub);
    view = new TalkView(this, false, id -> {});
    view.size(prefs.getInt(TalkHub.TEXT_SIZE, 21));
    root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
    view.show(new Talk.Snapshot(c, Talk.items(saved.talk), null, false, 0, false, false), false);
    LinearLayout foot = ui.vertical();
    foot.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12));
    if (past.equals(hub.ended) && !hub.saveError.isEmpty()) {
      LinearLayout card = ui.card(Ui.WARN_SOFT, 0);
      card.addView(ui.text(tr("Not saved") + ". " + hub.saveError, 14, Ui.WARN));
      card.addView(ui.button(tr("Try again"), Ui.Kind.QUIET, v -> {
        String why = hub.saveAgain();
        toast(why.isEmpty() ? tr("Saved") : why);
        again();
      }));
      foot.addView(card);
    }
    foot.addView(ui.button(hub.session != null ? tr("Back to the one going on") : tr("New conversation"), Ui.Kind.PRIMARY, v -> {
      listen = c.listen();
      past = "";
      saved = null;
      again();
    }));
    root.addView(foot);
  }

  private void menu(View anchor) {
    PopupMenu p = new PopupMenu(this, anchor);
    p.getMenu().add(0, 1, 0, tr("Copy as Markdown"));
    p.getMenu().add(0, 2, 0, tr("Save as Markdown…"));
    p.getMenu().add(0, 3, 0, tr("Delete this conversation"));
    p.setOnMenuItemClickListener(
        item -> {
          switch (item.getItemId()) {
            case 1 -> {
              getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(tr("Conversation"), TalkKeep.markdown(saved)));
              toast(tr("Copied"));
            }
            case 2 -> {
              savingId = past;
              String name = "Conversation " + new java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(new java.util.Date(saved.startedAt)) + ".md";
              startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/markdown").putExtra(Intent.EXTRA_TITLE, name), REQ_SAVE);
            }
            default -> delete();
          }
          return true;
        });
    p.show();
  }

  private void delete() {
    new AlertDialog.Builder(this)
        .setTitle(tr("Delete this conversation?"))
        .setMessage(tr("It is removed from this phone."))
        .setPositiveButton(tr("Delete"), (d, w) -> {
          try {
            Transcripts.get(this).remove(past);
            if (past.equals(hub.ended)) hub.ended = null;
            finish();
          } catch (Exception ex) {
            toast(String.valueOf(ex.getMessage()));
          }
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private void toast(String text) {
    android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
  }
}
