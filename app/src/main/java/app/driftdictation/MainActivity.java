package app.driftdictation;

import static app.driftdictation.I18n.plural;
import static app.driftdictation.I18n.tr;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

public final class MainActivity extends Activity {
  final Handler main = new Handler(Looper.getMainLooper());
  final ExecutorService io = Executors.newSingleThreadExecutor();
  final Deque<String> stack = new ArrayDeque<>();
  private Ui ui;
  private Vault vault;
  SharedPreferences prefs;
  private Profile profile;
  private ModelCatalog catalog;
  LinearLayout content;
  String page = "";
  private String noteId = "", templateId = "";
  static final String SOURCE_URL = "https://github.com/Philipp258/dictate-and-delegate";
  private long seenRevision = Long.MIN_VALUE;
  private boolean loading, reloadNotes, allowScreenshots;
  int usageMonth;
  private TextView updateLine;
  private LinearLayout wordsBox, modelList;
  private String modelsSort = "recommended", modelsQuery = "";
  /** The assistant the connection page is about (Assistants). */
  private int assistantShown;
  /**
   * The tile's message for the next page opened from an intent. Handed over here
   * rather than as intent extras: MainActivity is exported, so any app could send those.
   */
  static volatile String handoffMessage;

  /** Takes the message handed over for this intent, once. */
  private static String takeHandoff() {
    String m = handoffMessage;
    handoffMessage = null;
    return m;
  }

  private CloudPages cloudPages;
  private HomePages home;

  /** What came of a connection page's button, shown once. */
  private String notice = "";
  private boolean noticeOk;
  private final Runnable refresh =
      new Runnable() {
        public void run() {
          renderStatus();
          main.postDelayed(this, 750);
        }
      };

  @Override
  public void onCreate(Bundle saved) {
    super.onCreate(saved);
    Ui.theme(this);
    I18n.init(this);
    QuietNotifications.initialize(this);
    ui = new Ui(this);
    cloudPages = new CloudPages(this, ui);
    home = new HomePages(this, ui);
    vault = new Vault(this);
    prefs = getSharedPreferences("settings", 0);
    profile = new Profile(prefs);
    profile.forgetRetired();
    // Note text is hidden from screenshots and recents; debug builds may lift that for UI checks.
    allowScreenshots = BuildConfig.DEBUG && getIntent().getBooleanExtra("debugScreenshots", false);
    try {
      new AudioArchive(this).prune();
      new Attachments(this).prune();
      catalog = new ModelCatalog(this);
      try (HistoryStore h = new HistoryStore(this)) {
        h.migrate(this);
      }
      // Notes of earlier versions were sealed row by row; rewrite them plain once, meanwhile pages
      // read them as they are.
      Context app = getApplicationContext();
      new Thread(
              () -> {
                try (HistoryStore h = new HistoryStore(app)) {
                  h.unseal();
                } catch (Exception ignored) {
                  // Rows stay readable as they are; the next start tries again.
                }
              },
              "unseal-notes")
          .start();
    } catch (Exception ex) {
      toast(tr("Could not load saved data. Your data has not been removed."));
    }
    // Left over from earlier versions: an OpenRouter key from before Drift's server (back then
    // under another name), the account at that server, in-app agents and their MCP servers, and
    // the model list the server sent.
    for (String old : new String[] {"apiKey", "accountToken", "agents", "mcpServers"})
      vault.remove(old);
    getSharedPreferences("catalog", 0).edit().clear().apply();
    String restored = saved == null ? null : saved.getString("page");
    if (restored != null && !restored.isEmpty()) {
      // Rotation or a language change recreates the activity; come back to the same page.
      ArrayList<String> back = saved.getStringArrayList("stack");
      if (back != null) stack.addAll(back);
      noteId = saved.getString("noteId", "");
      templateId = saved.getString("templateId", "");
      usageMonth = saved.getInt("usageMonth");
      assistantShown = Assistants.clamp(saved.getInt("assistantShown", 0));
      show(restored);
    } else show(prefs.getBoolean("onboarded", false) ? "home" : "welcome");
    if (saved == null) openFromIntent(getIntent());
    getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::goBack);
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    out.putString("page", page);
    out.putInt("assistantShown", assistantShown);
    out.putStringArrayList("stack", new ArrayList<>(stack));
    out.putString("noteId", noteId);
    out.putString("templateId", templateId);
    out.putInt("usageMonth", usageMonth);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    openFromIntent(intent);
  }

  /** The tile or the floating button open Dictate & Delegate on a page, e.g. the key when there is none; a link opened or scanned, on its page. */
  void openFromIntent(Intent intent) {
    String target = intent == null ? null : intent.getStringExtra("open");
    Uri link = intent == null ? null : intent.getData();
    if (link != null && LinkClient.Address.SCHEME.equalsIgnoreCase(link.getScheme())) {
      intent.setData(null);
      Cloud.Link cloud = Cloud.Link.parse(link.toString());
      String vercel = CloudPages.vercelKey(link.toString());
      if (vercel != null) {
        stack.clear();
        stack.push("home");
        stack.push("settings");
        stack.push("access");
        cloudPages.offerVercel(vercel);
        show("vercel");
      } else if (cloud != null) cloudPages.opened(cloud);
      else linkOpened(link.toString());
      return;
    }
    if ("note".equals(target) && prefs.getBoolean("onboarded", false)) {
      // From a notification: that recording, with what went wrong.
      String id = intent.getStringExtra("note");
      intent.removeExtra("open");
      stack.clear();
      show("home");
      if (id != null && !id.isEmpty()) startActivity(ChatActivity.open(this, id));
      return;
    }
    if ("details".equals(target)) { // From a recording's menu; back leads there again.
      intent.removeExtra("open");
      noteId = String.valueOf(intent.getStringExtra("note"));
      stack.clear();
      show("note");
      return;
    }
    if (target != null && prefs.getBoolean("onboarded", false)) {
      // From the tile: recording isn't possible right now, e.g. without a key.
      String message = takeHandoff();
      intent.removeExtra("open");
      stack.clear();
      stack.push("home");
      if (target.equals("connect")) { // An assistant's button without its link: what is missing stays on the page.
        assistantShown = Assistants.clamp(intent.getIntExtra(RecordActivity.ASSISTANT, 0));
        checked = false;
        notice = message == null ? "" : message;
        noticeOk = false;
        show("connect");
        return;
      }
      if (List.of("access", "soniox", "vercel", "cloud").contains(target)) {
        stack.push("settings");
        cloudPages.forgetShown();
      }
      show(List.of("key", "access", "soniox", "vercel", "cloud").contains(target) ? target : "home");
      if (message != null) toast(message);
    }
  }

  // ---------------------------------------------------------------- navigation

  void open(String next) {
    if (next.equals("cloud")) cloudPages.forgetShown();
    picked = null;
    stack.push(page);
    show(next);
  }

  void goBack() {
    if (stack.isEmpty()) finish();
    else show(stack.pop());
  }

  /** The app while it is on the screen, null else. Main thread. */
  private static MainActivity onScreen;
  private boolean lifted;

  /** Where a key, a password, an invite or an assistant's link is typed or pasted: in no picture at all, also not in your own. */
  private static final java.util.Set<String> KEYS = java.util.Set.of("key", "key1", "anthropic", "soniox", "soniox1", "vercel", "cloud", "cloud1", "connect", "connect1");

  /** A page with a key is on the screen. Main thread. */
  static boolean keys() {
    return onScreen != null && KEYS.contains(onScreen.page);
  }

  /** What you said is hidden from screenshots and recents, except from a screenshot you take with the camera button. */
  private void hide() {
    boolean said = HomePages.has(page) || List.of("note", "activity", "notelog").contains(page);
    if (!allowScreenshots && (KEYS.contains(page) || said && !lifted)) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
  }

  /**
   * You take a picture of the screen, and the app itself is on it: its pages can be seen until the returned
   * one has run. null when nothing was hidden. Main thread.
   */
  static Runnable uncover() {
    MainActivity a = onScreen;
    if (a == null || keys() || (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) return null;
    a.lifted = true;
    a.hide();
    return () -> {
      a.lifted = false;
      a.hide();
    };
  }

  @Override
  protected void onStart() {
    super.onStart();
    onScreen = this;
  }

  @Override
  protected void onStop() {
    if (onScreen == this) onScreen = null;
    super.onStop();
  }

  void show(String next) {
    page = next;
    hide();
    home.forget();
    updateLine = null;
    wordsBox = modelList = refineList = null;
    LinearLayout root = ui.vertical();
    root.setBackgroundColor(MENUS.contains(next) ? Ui.SOFT_BG : Ui.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    content = ui.vertical();
    content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28));
    if (HomePages.has(next)) home.top(root, next);
    if (next.equals("home")) root.addView(home.recordings(content), new LinearLayout.LayoutParams(-1, 0, 1));
    else {
      ScrollView scroll = new ScrollView(this);
      scroll.setFillViewport(true);
      root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
      scroll.addView(content, new ScrollView.LayoutParams(-1, -1));
    }
    switch (next) {
      case "welcome" -> home.welcome(content);
      case "access1" -> cloudPages.access(true);
      case "cloud1" -> cloudPages.cloud(true);
      case "key1" -> keyPage(true);
      case "soniox1" -> cloudPages.soniox(true);
      case "allow1" -> allowPage();
      case "try1" -> home.tryIt(content);
      case "over1" -> home.overApps(content);
      case "connect1" -> connectPage(true);
      case "assistants" -> home.assistants(content);
      case "builtin" -> home.builtIn(content);
      case "connect" -> connectPage(false);
      case "settings" -> settingsPage();
      case "general" -> generalPage();
      case "speech" -> speechPage();
      case "helpers" -> helpersPage();
      case "data" -> dataPage();
      case "debug" -> debugPage();
      case "mode" -> cloudPages.mode();
      case "order" -> orderPage();
      case "access" -> cloudPages.access(false);
      case "cloud" -> cloudPages.cloud(false);
      case "soniox" -> cloudPages.soniox(false);
      case "vercel" -> cloudPages.vercel();
      case "key" -> keyPage(false);
      case "anthropic" -> anthropicKeyPage();
      case "usage" -> usagePage();
      case "activity" -> activityPage();
      case "service" -> servicePage();
      case "models" -> modelsPage();
      case "voices" -> voicesPage();
      case "send" -> sendWordPage();
      case "words" -> wordsPage();
      case "start" -> startSettingsPage();
      case "sound" -> soundPage();
      case "setup" -> setupPage();
      case "refine" -> refinePage();
      case "refineModel" -> refineModelPage();
      case "templates" -> templatesPage();
      case "template" -> templatePage();
      case "about" -> aboutPage();
      case "note" -> notePage();
      case "notelog" -> noteLogPage();
      case "netlog" -> netLogPage();
      default -> home.home(content);
    }
    if (HomePages.has(next)) home.bottom(root);
    setContentView(root);
    seenRevision = prefs.getLong("historyRevision", 0);
    renderStatus();
  }

  View spacer() {
    View v = new View(this);
    content.addView(v, new LinearLayout.LayoutParams(-1, 0, 1));
    return v;
  }

  void heading(String back, String title, String subtitle) {
    if (back != null) content.addView(ui.back(back, v -> goBack()));
    ui.add(content, ui.title(title, 30), back == null ? 8 : 4);
    if (subtitle != null) ui.add(content, ui.text(subtitle, 15, Ui.MUTED), 8);
  }

  /** The same, with the explanation behind an i: it is read once, and then only takes room. */
  void explained(String back, String title, String info) {
    content.addView(ui.back(back, v -> goBack()));
    LinearLayout line = ui.horizontal();
    line.setGravity(Gravity.CENTER_VERTICAL);
    line.addView(ui.title(title, 30), new LinearLayout.LayoutParams(0, -2, 1));
    TextView i = ui.text("i", 16, Ui.MUTED), text = ui.text(info, 15, Ui.MUTED);
    i.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD_ITALIC));
    i.setGravity(Gravity.CENTER);
    i.setBackground(new android.graphics.drawable.InsetDrawable(ui.shape(0, Ui.MUTED, 999), ui.dp(9)));
    i.setContentDescription(tr("Explain this page"));
    text.setVisibility(View.GONE);
    i.setOnClickListener(v -> text.setVisibility(text.getVisibility() == View.GONE ? View.VISIBLE : View.GONE));
    line.addView(i, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    ui.add(content, line, 4);
    ui.add(content, text, 4);
  }

  /** The first start's pages, after the welcome; the last one (an assistant) is optional. */
  private List<String> setup() {
    return CloudPages.setup(page.equals("cloud1") || Cloud.on());
  }

  /** Progress dots for the setup page shown now, and an optional Skip to the next page. */
  void steps(boolean skippable) {
    List<String> pages = setup();
    int current = Math.max(0, pages.indexOf(page));
    LinearLayout row = ui.horizontal();
    for (int i = 0; i < pages.size(); i++) {
      View dot = new View(this);
      dot.setBackground(ui.shape(i <= current ? Ui.TEAL : Ui.LINE, 0, 3));
      LinearLayout.LayoutParams l =
          new LinearLayout.LayoutParams(ui.dp(i == current ? 22 : 6), ui.dp(6));
      l.rightMargin = ui.dp(6);
      row.addView(dot, l);
    }
    row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
    if (skippable) {
      TextView skip = ui.text(tr("Skip"), 15, Ui.MUTED);
      skip.setMinHeight(ui.dp(44));
      skip.setGravity(Gravity.CENTER_VERTICAL);
      skip.setOnClickListener(v -> nextSetupPage());
      row.addView(skip);
    }
    ui.add(content, row, 8);
  }

  void nextSetupPage() {
    List<String> pages = setup();
    int i = pages.indexOf(page);
    if (i >= 0 && i + 1 < pages.size()) open(pages.get(i + 1));
    else finishSetup();
  }

  private void finishSetup() {
    prefs.edit().putBoolean("onboarded", true).apply();
    stack.clear();
    show("home");
  }

  void continueButton(String label) {
    spacer();
    ui.add(content, ui.button(label, Ui.Kind.PRIMARY, v -> nextSetupPage()), 24);
  }

  /** The user's OpenRouter key: the first setup page, and Settings → Models and keys → OpenRouter. */
  private void keyPage(boolean onboarding) {
    boolean saved = OpenRouter.hasKey(this);
    if (onboarding) {
      steps(!saved); // A Soniox key alone writes down too.
      heading(
          null,
          tr("Your OpenRouter key"),
          tr("With your own keys, what you say and write goes straight from this phone to the services, and you pay them for what you use. Dictate & Delegate takes no cut. Only in cloud mode does it go through a server, paid with credits."));
    } else
      heading(
          tr("Back"),
          tr("OpenRouter key"),
          tr("Dictate & Delegate calls the speech and text models through OpenRouter with this key."));
    if (saved)
      ui.add(content, ui.text(tr("✓  A key is saved on this phone, encrypted."), 14, Ui.TEAL), 16);
    EditText input = ui.input("", saved ? tr("Paste a new key to replace it") : "sk-or-v1-…", false);
    // Hidden like a password: the key is a secret, also on screen.
    android.graphics.Typeface face = input.getTypeface();
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    input.setTypeface(face); // Password fields switch to monospace otherwise.
    ui.add(content, input, 16);
    TextView result = ui.add(content, ui.text("", 13, Ui.MUTED), 6);
    result.setVisibility(View.GONE);
    Button[] check = {null};
    check[0] =
        ui.add(
            content,
            ui.button(
                tr("Check and save"),
                saved ? Ui.Kind.OUTLINE : Ui.Kind.PRIMARY,
                v -> checkKey(input.getText().toString().trim(), check[0], result, onboarding)),
            10);
    ui.add(
        content,
        ui.button(
            tr("Get a key on openrouter.ai"),
            Ui.Kind.QUIET,
            v -> openUrl("https://openrouter.ai/keys")),
        4);
    ui.add(
        content,
        ui.text(
            tr("Create a key there and copy it, then paste it above. Add a few dollars of credits on OpenRouter too: a one-minute recording usually costs well under one cent."),
            13,
            Ui.MUTED),
        4);
    if (onboarding) {
      if (saved) continueButton(tr("Continue"));
      return;
    }
    if (saved) {
      Button remove =
          ui.button(
              tr("Remove key"),
              Ui.Kind.QUIET,
              v ->
                  new AlertDialog.Builder(this)
                      .setTitle(tr("Remove your OpenRouter key?"))
                      .setMessage(tr("Dictate & Delegate can't dictate until you add a key again."))
                      .setPositiveButton(
                          tr("Remove"),
                          (d, w) -> {
                            vault.remove(OpenRouter.KEY);
                            show("key");
                          })
                      .setNegativeButton(tr("Keep"), null)
                      .show());
      remove.setTextColor(Ui.WARN);
      ui.add(content, remove, 18);
    }
    ui.add(
        content,
        ui.button(
            tr("Credits and usage on openrouter.ai"),
            Ui.Kind.QUIET,
            v -> openUrl("https://openrouter.ai/settings/credits")),
        saved ? 0 : 18);
  }

  /** Asks OpenRouter whether the key works, then saves it; setup moves on by itself. */
  private void checkKey(String key, Button check, TextView result, boolean onboarding) {
    if (key.isEmpty()) {
      toast(tr("Paste your key first"));
      return;
    }
    check.setEnabled(false);
    result.setVisibility(View.VISIBLE);
    result.setTextColor(Ui.MUTED);
    result.setText(tr("Checking…"));
    io.execute(
        () -> {
          String failed = null;
          try {
            OpenRouter.check(key);
            vault.put(OpenRouter.KEY, key);
          } catch (Exception ex) {
            failed = DictationService.friendly(ex);
          }
          String message = failed;
          main.post(
              () -> {
                if (message != null) {
                  check.setEnabled(true);
                  result.setTextColor(Ui.WARN);
                  result.setText(message);
                  return;
                }
                toast(tr("Key saved"));
                keySaved();
                if (onboarding) nextSetupPage();
                else show("key");
              });
        });
  }

  /** Settings → Models and keys → Anthropic (optional): Refine goes to Anthropic directly, on its credits. */
  private void anthropicKeyPage() {
    boolean saved = Anthropic.hasKey(this);
    heading(
        tr("Back"),
        tr("Your Anthropic key"),
        tr("Optional. With your own Anthropic key, the built-in assistant uses Claude directly, paid from your Anthropic credits. Speech and Jev stay on OpenRouter. If Anthropic fails, it goes through OpenRouter instead."));
    if (saved)
      ui.add(content, ui.text(tr("✓  A key is saved on this phone, encrypted."), 14, Ui.TEAL), 16);
    EditText input = ui.input("", saved ? tr("Paste a new key to replace it") : "sk-ant-…", false);
    android.graphics.Typeface face = input.getTypeface();
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    input.setTypeface(face);
    ui.add(content, input, 16);
    TextView result = ui.add(content, ui.text("", 13, Ui.MUTED), 6);
    result.setVisibility(View.GONE);
    Button[] check = {null};
    check[0] =
        ui.add(
            content,
            ui.button(
                tr("Check and save"),
                saved ? Ui.Kind.OUTLINE : Ui.Kind.PRIMARY,
                v -> {
                  String key = input.getText().toString().trim();
                  if (key.isEmpty()) {
                    toast(tr("Paste your key first"));
                    return;
                  }
                  check[0].setEnabled(false);
                  result.setVisibility(View.VISIBLE);
                  result.setTextColor(Ui.MUTED);
                  result.setText(tr("Checking…"));
                  io.execute(
                      () -> {
                        String failed = null;
                        try {
                          Anthropic.check(key);
                          vault.put(Anthropic.KEY, key);
                        } catch (Exception ex) {
                          failed = DictationService.friendly(ex);
                        }
                        String message = failed;
                        main.post(
                            () -> {
                              if (message != null) {
                                check[0].setEnabled(true);
                                result.setTextColor(Ui.WARN);
                                result.setText(message);
                                return;
                              }
                              toast(tr("Key saved"));
                              show("anthropic");
                            });
                      });
                }),
            10);
    ui.add(
        content,
        ui.button(tr("Get a key on console.anthropic.com"), Ui.Kind.QUIET, v -> openUrl("https://console.anthropic.com/settings/keys")),
        4);
    if (saved) {
      Button remove =
          ui.button(
              tr("Remove key"),
              Ui.Kind.QUIET,
              v ->
                  new AlertDialog.Builder(this)
                      .setTitle(tr("Remove your Anthropic key?"))
                      .setMessage(tr("The built-in assistant goes through OpenRouter again."))
                      .setPositiveButton(
                          tr("Remove"),
                          (d, w) -> {
                            vault.remove(Anthropic.KEY);
                            show("anthropic");
                          })
                      .setNegativeButton(tr("Keep"), null)
                      .show());
      remove.setTextColor(Ui.WARN);
      ui.add(content, remove, 18);
    }
  }

  private void aboutPage() {
    heading(
        tr("Back"),
        tr("About you"),
        tr("Helps Dictate & Delegate spell names right and write texts for their purpose."));
    ui.add(content, ui.strong(tr("What you usually dictate"), 15), 20);
    Ui.Flow topics = ui.add(content, ui.flow(), 12);
    for (String t : Profile.TOPICS) {
      TextView chip = ui.chip(tr(t), profile.topics().contains(t), null);
      chip.setOnClickListener(
          v -> {
            List<String> now = new ArrayList<>(profile.topics());
            boolean on = !now.remove(t);
            if (on) now.add(t);
            profile.setTopics(now);
            ui.styleChip(chip, on);
          });
      topics.addView(chip);
    }
    ui.add(content, ui.strong(tr("Anything else Dictate & Delegate should know?"), 15), 22);
    EditText about =
        ui.input(
            profile.about(),
            tr("For example: I build an app called Dictate & Delegate. Jana is a colleague. Write numbers as digits."),
            true);
    about.setFilters(new InputFilter[] {new InputFilter.LengthFilter(2000)});
    ui.add(content, about, 10);
    autosave(about, s -> profile.setAbout(s));
  }

  private void wordsPage() {
    explained(tr("Speech"), tr("Names and words"), tr("So that they are spelled right in your texts."));
    LinearLayout addRow = ui.horizontal();
    EditText input = ui.input("", tr("Add a word or name"), false);
    addRow.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
    Button add =
        ui.button(
            tr("Add"),
            Ui.Kind.OUTLINE,
            v -> {
              profile.addWord(input.getText().toString());
              input.setText("");
              renderWords();
            });
    LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-2, -2);
    al.leftMargin = ui.dp(8);
    addRow.addView(add, al);
    input.setOnEditorActionListener(
        (v, action, event) -> {
          add.performClick();
          return true;
        });
    ui.add(content, addRow, 18);
    wordsBox = ui.add(content, ui.vertical(), 8);
    renderWords();
  }

  private void renderWords() {
    if (wordsBox == null) return;
    wordsBox.removeAllViews();
    List<String> words = profile.words();
    ui.add(wordsBox, ui.label(tr("Your words")), 22);
    if (words.isEmpty()) ui.add(wordsBox, ui.text(tr("No words yet."), 14, Ui.MUTED), 8);
    else {
      Ui.Flow flow = ui.add(wordsBox, ui.flow(), 10);
      for (String w : words) {
        TextView chip =
            ui.chip(
                w + "   ✕",
                false,
                v -> {
                  profile.removeWord(w);
                  renderWords();
                });
        chip.setBackground(ui.shape(Ui.PANEL, 0, 999));
        chip.setContentDescription(tr("Remove %1$s", w));
        flow.addView(chip);
      }
    }
  }

  /** Starting from any app: the volume key and the tile. */
  private void startSettingsPage() {
    explained(tr("Settings"), tr("Shortcuts"), tr("Hold the key to start, hold it again to stop. A short press still changes the volume. Works while the screen is on and unlocked, not during calls.") + "\n\n" + tr("The tile starts and stops too. It is in Quick Settings, which you open by swiping down from the top of the screen.") + keyChoosesInfo());
    String key = prefs.getString(TalkAccessibility.VOLUME_KEY, TalkAccessibility.OFF);
    LinearLayout keys = group(null);
    List<String> which = List.of(TalkAccessibility.OFF, TalkAccessibility.DOWN, TalkAccessibility.UP);
    String[] names = {tr("Off"), tr("Volume down"), tr("Volume up")};
    int now = Math.max(0, which.indexOf(key));
    entry(keys, tr("Volume key"), names[now], () -> choose(tr("Volume key"), names, now, i -> prefs.edit().putString(TalkAccessibility.VOLUME_KEY, which.get(i)).apply()));
    if (!key.equals(TalkAccessibility.OFF)) {
      int[] times = {300, 500, 800, 1000};
      String[] shown = new String[times.length];
      int hold = TalkAccessibility.holdMs(prefs), at = -1;
      for (int i = 0; i < times.length; i++) {
        shown[i] = seconds(times[i]);
        if (times[i] == hold) at = i;
      }
      int chosen = at;
      entry(keys, tr("Hold for"), seconds(hold), () -> choose(tr("Hold for"), shown, chosen, i -> prefs.edit().putInt(TalkAccessibility.HOLD_MS, times[i]).apply()));
      List<Integer> offered = Assistants.offered(this);
      if (!offered.isEmpty()) {
        // With two: this key for the first, the other volume key for the second.
        boolean two = offered.contains(1);
        toggle(keys, two ? tr("One key per assistant") : tr("Key chooses %1$s", Assistants.name(this, offered.get(0))), prefs.getBoolean(TalkAccessibility.KEY_CHOOSES, false), on -> prefs.edit().putBoolean(TalkAccessibility.KEY_CHOOSES, on).apply());
      }
      if (!TalkAccessibility.enabled(this)) {
        keys.addView(ui.divider());
        keys.addView(ui.setting(tr("Accessibility"), tr("Not allowed"), true, null, v -> open("setup")));
      }
    }
    LinearLayout tile = group(null);
    boolean added = prefs.getBoolean("tileAdded", false);
    entry(tile, tr("Quick Settings tile"), added ? tr("Added") : tr("Add"), added ? null : this::addTile);
  }

  /** What the switch for the assistants does, for those there are. */
  private String keyChoosesInfo() {
    List<Integer> offered = Assistants.offered(this);
    if (offered.isEmpty()) return "";
    boolean two = offered.contains(1);
    String first = Assistants.name(this, two ? 0 : offered.get(0));
    return "\n\n" + (two ? tr("One key per assistant") + ": " + tr("This key for %1$s, the other volume key for %2$s: Stop hands it over. Off: you choose in the window.", first, Assistants.name(this, 1)) : tr("Key chooses %1$s", first) + ": " + tr("Stop then hands it over. Off: you choose in the window."));
  }

  private static String seconds(int ms) {
    return String.format(Locale.getDefault(), "%.1f s", ms / 1000.0);
  }

  void tileCard(String title) {
    LinearLayout tile = ui.add(content, ui.card(Ui.BG, Ui.LINE), 16);
    tile.addView(ui.strong(title, 16));
    ui.add(
        tile,
        ui.text(
            tr("Swipe down from the top of the screen and tap Dictate & Delegate to start, tap it again to stop. Android adds new tiles at the end: swipe left to the last page, or tap the pencil and drag Dictate & Delegate to the front."),
            14,
            Ui.MUTED),
        4);
    if (prefs.getBoolean("tileAdded", false))
      ui.add(tile, ui.text(tr("✓  Added"), 14, Ui.TEAL), 8);
    else
      ui.add(tile, ui.button(tr("Add Dictate & Delegate to Quick Settings"), Ui.Kind.PRIMARY, v -> addTile()), 10);
  }

  /** The Accessibility permission: what it's for, what it doesn't do, and where to turn it on. */
  void accessCard(String title) {
    LinearLayout card = ui.add(content, ui.card(Ui.TEAL_TINT, Ui.BAR), 12);
    card.addView(ui.strong(title, 16));
    ui.add(
        card,
        ui.text(
            tr("Dictate & Delegate uses Android's Accessibility permission for three things only: to put your text at the cursor when you tap Insert, to notice when you hold the volume key you chose, and to take a screenshot when you tap the camera button. It asks for no accessibility events and doesn't watch your screen; it looks up the text field you're typing in only when you tap Insert. Dictate & Delegate is open source, so you can check."),
            14,
            Ui.BODY),
        4);
    if (TalkAccessibility.enabled(this)) {
      ui.add(card, ui.text(tr("✓  On"), 14, Ui.TEAL), 8);
      return;
    }
    ui.add(
        card,
        ui.button(tr("Open Accessibility settings"), Ui.Kind.PRIMARY, v -> openAccessibility()),
        10);
    ui.add(
        card,
        ui.text(
            tr("Tap Dictate & Delegate there and switch it on. If Android says the setting is restricted, open App info → ⋮ → Allow restricted settings, then try again."),
            12,
            Ui.MUTED),
        8);
  }

  private void openAccessibility() {
    TalkAccessibility.openSettings(this);
  }

  void overlayCard(String title) {
    LinearLayout overlay = ui.add(content, ui.card(Ui.BG, Ui.LINE), 12);
    overlay.addView(ui.strong(title, 16));
    ui.add(
        overlay,
        ui.text(
            tr("While you record, a small window stays on top of other apps: stop there, then insert the text or give it to an assistant. To allow it, Android shows a list of apps: tap Dictate & Delegate, switch it on, and come back."),
            14,
            Ui.MUTED),
        4);
    if (Settings.canDrawOverlays(this)) {
      ui.add(overlay, ui.text(tr("✓  Allowed"), 14, Ui.TEAL), 8);
      return;
    }
    ui.add(
        overlay,
        ui.button(
            tr("Allow display over other apps"),
            Ui.Kind.OUTLINE,
            v -> openOverlay()),
        10);
    ui.add(
        overlay,
        ui.text(
            tr("Optional. If Android won't let you turn it on, open App info → ⋮ → Allow restricted settings, then try again."),
            12,
            Ui.MUTED),
        8);
  }

  /** What Android has to allow: how each stands, and the way to change it. */
  private void setupPage() {
    boolean mic = microphone(), window = Settings.canDrawOverlays(this), insert = TalkAccessibility.enabled(this);
    explained("start".equals(stack.peek()) ? tr("Back") : tr("Settings"), tr("Permissions"), tr("The microphone is only used while you record. The window over other apps is where you stop and insert.") + "\n\n" + tr("Accessibility puts your text at the cursor when you tap Insert, notices when you hold the volume key you chose, and takes a screenshot when you tap the camera button. It doesn't watch your screen; it looks up the text field you're typing in only when you tap Insert."));
    LinearLayout box = group(null);
    permission(box, tr("Microphone"), mic, mic ? this::appInfo : this::askMicrophone);
    permission(box, tr("Window over other apps"), window, this::openOverlay);
    permission(box, tr("Accessibility"), insert, this::openAccessibility);
    if (!window || !insert) ui.add(content, ui.text(tr("If Android calls a setting restricted: App info → ⋮ → Allow restricted settings."), 13, Ui.MUTED), 10);
  }

  private void permission(LinearLayout box, String title, boolean allowed, Runnable tap) {
    if (box.getChildCount() > 0) box.addView(ui.divider());
    box.addView(ui.setting(title, allowed ? tr("Allowed") : tr("Not allowed"), !allowed, null, v -> tap.run()));
  }

  private void openOverlay() {
    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
  }

  private void askMicrophone() {
    if (prefs.getBoolean("permissionsRequested", false)
        && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) appInfo();
    else {
      prefs.edit().putBoolean("permissionsRequested", true).apply();
      requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 10);
    }
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(code, permissions, results);
    if (page.equals("setup") || page.equals("allow1")) show(page);
  }

  void openConnection(int assistant) {
    assistantShown = assistant;
    checked = false;
    open("connect");
  }

  /** The connection page tried the link once since it was opened. */
  private boolean checked;

  /**
   * Connect your assistant: paste its link, see whether it works, open its page, forget it. The
   * last setup page, and Assistants.
   */
  private void connectPage(boolean onboarding) {
    if (onboarding) steps(false);
    int a = assistantShown;
    boolean on = Link.ready(this, a);
    heading(
        onboarding ? null : tr("Assistants"),
        on ? Assistants.name(this, a) : tr("Connect your assistant"),
        on ? null : (onboarding ? tr("Optional: an assistant of your own, on your computer or a server.") + "\n\n" : "")
            + tr("Paste the link you were given for this device. What you give it, with files, its answers, and failure reports then go over one connection to that address."));
    boolean before = !onboarding && Assistants.needsLink(this, a);
    if (before && notice.isEmpty()) ui.add(content, ui.text(needsLinkTitle(a) + ".", 15, Ui.WARN), 14);
    TextView result;
    if (on) {
      LinearLayout card = ui.add(content, ui.card(Ui.TEAL_TINT, Ui.BAR), 14);
      TextView title = ui.strong(tr("Connected through %1$s to %2$s", Link.host(this, a), Assistants.name(this, a)), 16);
      card.addView(title);
      result = ui.add(card, ui.text("", 14, Ui.MUTED), 6);
      if (!Link.accepts(this, a, "files")) ui.add(card, ui.text(tr("Files aren't taken there: messages go without them."), 13, Ui.MUTED), 6);
      Ui.Flow buttons = ui.add(card, ui.flow(), 8);
      String page = Link.open(this, a);
      if (!page.isEmpty()) buttons.addView(ui.button(tr("Open ↗"), Ui.Kind.QUIET, v -> openAssistant(page)));
      Button[] test = {null};
      test[0] = ui.button(tr("Test connection"), Ui.Kind.QUIET, v -> testLink(a, test[0], result, title));
      buttons.addView(test[0]);
      Button forget = ui.button(tr("Forget this link"), Ui.Kind.QUIET, v -> forgetLink(a));
      forget.setTextColor(Ui.WARN);
      buttons.addView(forget);
      nameField(a);
      home.robot(content, a);
      ui.add(content, ui.strong(tr("Use another link"), 15), 22);
      if (!checked && notice.isEmpty()) {
        // Opened: what works now, not what worked when it was pasted.
        checked = true;
        testLink(a, test[0], result, title);
      }
    } else result = ui.text("", 14, Ui.MUTED);
    EditText link = ui.input("", "https://…/#…", false);
    link.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    ui.add(content, link, on ? 8 : 16);
    if (!on) ui.add(content, result, 10);
    Button[] connect = {null};
    connect[0] =
        ui.add(
            content,
            ui.button(
                tr("Connect"),
                on ? Ui.Kind.OUTLINE : Ui.Kind.PRIMARY,
                v -> connect(link.getText().toString().trim(), a, connect[0], result)),
            12);
    if (notice.isEmpty()) {
      if (result.getText().length() == 0) result.setVisibility(View.GONE);
    } else {
      result.setText(notice);
      result.setTextColor(noticeOk ? Ui.TEAL : Ui.WARN);
      notice = "";
    }
    if (before)
      ui.add(
          content,
          ui.button(
              tr("Go on without an assistant"),
              Ui.Kind.QUIET,
              v -> {
                Assistants.linkSettled(this, a);
                stack.clear();
                show("home");
              }),
          4);
    if (onboarding) {
      if (on) continueButton(tr("Done"));
      else ui.add(content, ui.button(tr("Later"), Ui.Kind.QUIET, v -> finishSetup()), 4);
    }
  }

  private static String needsLinkTitle(int assistant) {
    return assistant == 0 ? tr("Your assistant needs a new link") : tr("Your second assistant needs a new link");
  }

  /** For whoever had an assistant before links: what is missing, and the way there. */
  void needsLink() {
    for (int a = 0; a < Assistants.COUNT; a++) {
      if (!Assistants.needsLink(this, a)) continue;
      int assistant = a;
      LinearLayout card = ui.add(content, ui.card(Ui.WARN_SOFT, 0), 12);
      card.addView(ui.strong(needsLinkTitle(a), 15));
      ui.add(card, ui.text(tr("Since this update the app reaches it over a link. Paste yours to go on."), 14, Ui.BODY), 4);
      ui.add(card, ui.button(tr("Paste the link"), Ui.Kind.OUTLINE, v -> openConnection(assistant)), 8);
    }
  }

  /** Tries the link; the card's title says how it is. */
  private void testLink(int a, Button button, TextView result, TextView title) {
    connecting(
        button,
        result,
        tr("Connecting…"),
        false,
        () -> {
          boolean there = false;
          try {
            String name = Link.test(this, a);
            there = true;
            return tr("✓  Connected to %1$s.", name);
          } finally {
            String now = there ? tr("Connected through %1$s to %2$s", Link.host(this, a), Assistants.name(this, a)) : tr("No connection to %1$s right now", Assistants.name(this, a));
            main.post(() -> title.setText(now));
          }
        });
  }

  private void connect(String link, int assistant, Button button, TextView result) {
    connecting(
        button,
        result,
        tr("Connecting…"),
        true,
        () -> {
          String name = Link.connect(this, assistant, link);
          checked = true;
          return tr("✓  Connected to %1$s.", name);
        });
  }

  /** Its name here, instead of the one it gives itself. */
  private void nameField(int assistant) {
    ui.add(content, ui.strong(tr("Name"), 15), 18);
    EditText name = ui.input(Assistants.name(this, assistant), Assistants.defaultName(assistant), false);
    name.setFilters(new InputFilter[] {new InputFilter.LengthFilter(24)});
    ui.add(content, name, 6);
    autosave(name, t -> Assistants.setName(this, assistant, t));
    ui.add(content, ui.text(tr("Shown wherever something goes to it."), 12, Ui.MUTED), 4);
  }

  private void forgetLink(int assistant) {
    new AlertDialog.Builder(this)
        .setTitle(tr("Forget this link?"))
        .setMessage(tr("Nothing goes to %1$s any more until you paste a link again. Your history stays.", Assistants.name(this, assistant)))
        .setPositiveButton(
            tr("Forget it"),
            (d, w) ->
                io.execute(
                    () -> {
                      String why = "";
                      try {
                        Link.forget(this, assistant);
                      } catch (Exception ex) {
                        why = DictationService.friendly(ex);
                      }
                      String failed = why;
                      main.post(
                          () -> {
                            notice = failed;
                            noticeOk = false;
                            if (page.startsWith("connect")) show(page);
                            else if (!failed.isEmpty()) toast(failed);
                          });
                    }))
        .setNegativeButton(tr("Keep"), null)
        .show();
  }

  /** Runs something on the network, then says what came of it; again: the page is drawn anew when it worked. */
  void connecting(Button button, TextView result, String working, boolean again, Connecting task) {
    if (button != null) button.setEnabled(false);
    result.setVisibility(View.VISIBLE);
    result.setTextColor(Ui.MUTED);
    result.setText(working);
    String shown = page;
    int about = assistantShown;
    new Thread(
            () -> {
              String message;
              boolean ok;
              try {
                message = task.run();
                ok = true;
              } catch (Exception ex) {
                message = ex.getClass() == IOException.class && ex.getMessage() != null ? ex.getMessage() : DictationService.friendly(ex);
                ok = false;
              }
              String text = message;
              boolean success = ok;
              main.post(
                  () -> {
                    if (isDestroyed() || !page.equals(shown) || assistantShown != about) return;
                    if (!success || !again) {
                      result.setText(text);
                      result.setTextColor(success ? Ui.TEAL : Ui.WARN);
                      if (button != null) button.setEnabled(true);
                      return;
                    }
                    notice = text;
                    noticeOk = true;
                    show(page);
                  });
            },
            "connect")
        .start();
  }

  interface Connecting {
    String run() throws Exception;
  }

  /** A link opened from another app or scanned: any page could open one, so it says where it leads and asks. */
  private void linkOpened(String link) {
    boolean onboarded = prefs.getBoolean("onboarded", false);
    stack.clear();
    if (onboarded) {
      stack.push("home");
      stack.push("settings");
    }
    boolean first = Link.ready(this, 0), second = Link.ready(this, 1);
    assistantShown = 0;
    checked = true;
    show(onboarded ? "connect" : "connect1");
    LinkClient.Address a = LinkClient.Address.parse(link);
    if (a == null) {
      toast(tr("That isn't a complete link: it starts with https:// and has a # and a key at the end."));
      return;
    }
    AlertDialog.Builder ask =
        new AlertDialog.Builder(this)
            .setTitle(tr("Connect to %1$s?", a.host()))
            .setMessage(tr("What you say to your assistant then goes to this address. Go on only if this link was made for you."))
            .setPositiveButton(first ? tr("Replace %1$s", Assistants.name(this, 0)) : tr("Connect"), (d, w) -> connectOpened(link, 0))
            .setNegativeButton(tr("Cancel"), null);
    if (first) ask.setNeutralButton(second ? tr("Replace %1$s", Assistants.name(this, 1)) : tr("Add as second"), (d, w) -> connectOpened(link, 1));
    ask.show();
  }

  private void connectOpened(String link, int assistant) {
    assistantShown = assistant;
    show(page);
    TextView result = ui.text("", 14, Ui.MUTED);
    content.addView(result, 1);
    connect(link, assistant, null, result);
  }

  private static String appName() {
    return "Dictate & Delegate " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") · Android " + android.os.Build.VERSION.RELEASE;
  }

  /** The note's state in words, as NoteFlow says it, with the assistant's name. */
  NoteFlow.Status noteStatus(HistoryEntry e) {
    String id = e.id();
    String to = Assistants.name(this, NoteFlow.assistant(e.json));
    NoteFlow.Status st = NoteFlow.status(e.json, System.currentTimeMillis(), DictationService.JOBS.containsKey(id), DictationService.recording(this, id).exists(), to, java.time.ZoneId.systemDefault());
    String waits = NoteFlow.sent(e.json) ? Link.waits(this, NoteFlow.assistant(e.json), e.json.optString("chiefRequest")) : "";
    return waits.isEmpty() ? st : new NoteFlow.Status(st.line() + " · " + tr("waiting for %1$s: %2$s", to, waits), st.problem());
  }

  /** The note was sent to the assistant, or sending it failed. */
  private static boolean assistantNote(HistoryEntry e) {
    return NoteFlow.meantForAssistant(e.json) || e.json.optBoolean("handsFree") && e.json.has("chiefRequest");
  }

  // ---------------------------------------------------------------- one note

  private NoteList.Note currentNote() throws Exception {
    try (HistoryStore h = new HistoryStore(this)) {
      List<NoteList.Note> group = NoteList.group(h.versions(noteId));
      return group.isEmpty() ? null : group.get(0);
    }
  }

  /** "Send report to Ada": the assistant it's about, else the first that is set up (Outbox.NONE). */
  private String reportLabel(int assistant) {
    List<Integer> ready = Assistants.ready(this);
    return tr("Send report to %1$s", Assistants.name(this, ready.contains(assistant) || ready.isEmpty() ? Math.max(0, assistant) : ready.get(0)));
  }

  private static String time(long ms) {
    return ms <= 0
        ? "?"
        : java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()));
  }

  /**
   * Send report: what failed, the network log around it and the app's version go to the
   * assistant's address, now or as soon as it can be reached.
   */
  private void sendReport(String what, String why, int assistant) {
    List<Integer> ready = Assistants.ready(this);
    int to = ready.contains(assistant) || ready.isEmpty() ? Math.max(0, assistant) : ready.get(0);
    if (!Link.accepts(this, to, "report")) {
      toast(tr("%1$s doesn't take reports.", Assistants.name(this, to)));
      return;
    }
    Outbox.askReport(this, what, why, assistant);
    toast(tr("Sending the report…"));
    io.execute(
        () -> {
          Outbox.flush(this, true);
          boolean went = !Outbox.asked(this), busy = Outbox.busy();
          main.post(
              () -> {
                // Something else is being sent right now: the report goes with or after it.
                if (went || !busy) toast(went ? tr("Report sent") : tr("It can't be reached right now. The report goes by itself once it can."));
                if (page.equals("note") || page.equals("home")) show(page);
              });
        });
  }

  /**
   * A note's details: its state, what it's for, each step's state, every try with its real error
   * (from the note, kept for good) and the network log's lines for it (requests, results, sizes,
   * error bodies; kept a week). Selectable, and Copy copies all of it.
   */
  private void noteLogPage() {
    NoteList.Note n;
    try {
      n = currentNote();
    } catch (Exception ex) {
      n = null;
    }
    if (n == null) {
      heading(tr("Back"), tr("Not found"), null);
      return;
    }
    HistoryEntry e = n.shown();
    String text =
        NoteFlow.details(
            e.json, noteStatus(e).line(), NetLog.forNoteLines(NetLog.read(), e.id()), java.time.ZoneId.systemDefault(), appName());
    heading(tr("Back"), tr("Details"), tr("Every step and try of this recording, with what went wrong. Copy it to send it on."));
    ui.add(
        content,
        ui.button(
            tr("Copy"),
            Ui.Kind.PRIMARY,
            v -> {
              DictationService.copy(this, text);
              toast(tr("Copied"));
            }),
        8);
    TextView t = ui.mono(text, 11, Ui.INK);
    t.setTextIsSelectable(true);
    ui.add(content, t, 12);
  }

  /** The whole network log of the last days, newest last: selectable, with Copy. */
  private void netLogPage() {
    String log = NetLog.report(appName(), NetLog.read()).trim();
    explained(tr("Debugging"), tr("Network log"), tr("Every request of the last days: when, what, the result, how long, sizes, and the body of error answers. No keys or what you said."));
    ui.add(
        content,
        ui.button(
            tr("Copy"),
            Ui.Kind.PRIMARY,
            v -> {
              DictationService.copy(this, log);
              toast(tr("Copied. Paste it where you report the problem."));
            }),
        8);
    // The newest at the top, at most the last 400 lines on screen (Copy copies all).
    String[] lines = log.split("\n");
    StringBuilder shown = new StringBuilder();
    for (int i = lines.length - 1, k = 0; i >= 0 && k < 400; i--, k++) shown.append(lines[i]).append('\n');
    TextView t = ui.mono(shown.toString(), 10, Ui.INK);
    t.setTextIsSelectable(true);
    ui.add(content, t, 12);
  }

  /** Every note's steps, newest first, from what the notes on this device kept. */
  private void activityPage() {
    explained(
        tr("Debugging"),
        tr("Activity"),
        tr("Each recording, step by step: what did it, how long it took and what it cost. Times include the connection. Kept only on this phone."));
    List<HistoryEntry> entries;
    try (HistoryStore h = new HistoryStore(this)) {
      entries = h.list(100, 0);
    } catch (Exception ex) {
      entries = new ArrayList<>();
    }
    if (entries.isEmpty()) ui.add(content, ui.text(tr("Nothing yet."), 15, Ui.MUTED), 16);
    for (HistoryEntry e : entries) {
      LinearLayout card = ui.add(content, ui.card(Ui.BG, Ui.LINE), 10);
      LinearLayout head = ui.horizontal();
      boolean routed =
          e.json.has("route") || e.json.has("routeFailed") || e.json.has("textModel") || assistantNote(e);
      head.addView(
          ui.text(
              DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                      .format(new Date(e.created()))
                  + (routed ? " · " + routeLabel(e) : ""),
              13,
              Ui.MUTED),
          new LinearLayout.LayoutParams(0, -2, 1));
      head.addView(
          ui.mono(
              MonthCard.price(List.of(e)), 12, Ui.INK));
      card.addView(head);
      String text = e.text().replaceAll("\\s+", " ").trim();
      TextView preview = ui.text(text.isEmpty() ? tr("No text yet") : text, 15, Ui.INK);
      preview.setMaxLines(2);
      preview.setEllipsize(TextUtils.TruncateAt.END);
      ui.add(card, preview, 4);
      org.json.JSONArray steps = e.json.optJSONArray("steps");
      if (steps == null || steps.length() == 0)
        // Notes from before the activity log: only the models are known.
        ui.add(
            card,
            ui.mono(
                e.model() + (e.json.has("textModel") ? " + " + e.json.optString("textModel") : ""),
                11,
                Ui.MUTED),
            6);
      else
        for (int i = 0; i < steps.length(); i++) {
          JSONObject step = steps.optJSONObject(i);
          if (step != null) ui.add(card, stepRow(e, step), 6);
        }
      costRows(card, e, 6);
      card.setOnClickListener(v -> startActivity(ChatActivity.open(this, e.recordingId())));
    }
  }

  /** The request check of versions 2.0 and 2.1, in older notes' activity. */
  static final String LEGACY_CHECK = "deepseek/deepseek-v4.1-flash", LEGACY_CHECK_NAME = "DeepSeek V4.1 Flash";

  /** "Jev · 0.4 s · $0.00002 → refine 0.97", "Refine · Claude Sonnet 5.5 · 2.1 s · $0.0003". */
  private View stepRow(HistoryEntry e, JSONObject step) {
    String kind = step.optString("kind"), model = step.optString("model");
    String detail = step.optString("detail");
    String label =
        switch (kind) {
          case "speech" -> tr("Transcription");
          case "jev" -> "Jev";
          case "check" -> tr("Request check");
          // "text", "simple" and "smart": notes from before Refine.
          case "refine", "text", "simple", "smart" -> tr("Built-in assistant");
          case DictationService.LINK_STEP, "bb" -> tr("Sent on");
          case "voice" -> tr("Read aloud");
          default -> kind;
        };
    String name =
        switch (kind) {
          case "speech" -> modelName(model);
          case "jev" -> "";
          case "check" -> LEGACY_CHECK_NAME;
          case DictationService.LINK_STEP, "bb" -> "";
          case "voice" -> voiceName(model);
          default -> textModelName(model);
        };
    // A step's detail is an error, except the old check's answer; Jev's answer is kept apart.
    String answer =
        kind.equals("check") ? checkDetail(detail) : step.has("answer") ? step.optString("answer") : null;
    boolean failed = !detail.isEmpty() && !kind.equals("check");
    String line =
        label
            + (name.isEmpty() ? "" : " · " + name)
            + " · "
            + String.format(Locale.getDefault(), "%.1f s", step.optLong("ms") / 1000.0)
            + (step.has("cost")
                ? " · " + (step.optBoolean("approx") ? "≈" : "") + (step.optBoolean("approx") ? dollarsExact(new BigDecimal(step.optString("cost"))) : MonthCard.part(e, new BigDecimal(step.optString("cost"))))
                : "")
            + (step.optBoolean("approx") ? " " + tr("(Anthropic credits)") : "")
            + (failed ? " · " + detail : answer != null && !answer.isEmpty() ? " → " + answer : "")
            + (step.has("fallback") ? " · " + tr("via OpenRouter: %1$s", step.optString("fallback")) : "")
            + (step.has("files")
                ? " · "
                    + plural(step.optInt("files"), "%1$d file", "%1$d files")
                    + (step.optString("filesHow").contains("base64") ? " " + tr("(as base64)") : "")
                : "")
            + (step.has("filesFailed") ? " · " + tr("not passed on: %1$s", step.optString("filesFailed")) : "");
    TextView t = ui.text(line, 13, failed ? Ui.WARN : Ui.BODY);
    t.setContentDescription(line + " (" + model + ")");
    return t;
  }

  /** The old check's answer in words ("Text · Apartment application"); null for an error. */
  private static String checkDetail(String detail) {
    int cut = detail.indexOf(" · ");
    String rest = cut < 0 ? "" : detail.substring(cut);
    return switch (cut < 0 ? detail : detail.substring(0, cut)) {
      case "transcript" -> tr("Written down") + rest;
      case "text", "simple", "smart" -> tr("Built-in assistant") + rest;
      case "chief" -> tr("your assistant");
      default -> null;
    };
  }

  /** What happened to this note: refined, sent to an assistant, or the transcript as said. */
  private String routeLabel(HistoryEntry e) {
    if (assistantNote(e))
      return DictationService.sentToAssistant(e)
          ? tr("Sent to %1$s", Assistants.name(this, Assistants.of(e.json)))
          : tr("Not sent to %1$s", Assistants.name(this, Assistants.of(e.json)));
    if (e.json.has("processed")) return tr("Refined");
    if (e.json.has("routeFailed")) return tr("Request check failed, kept as said");
    return tr("Written down");
  }

  private JSONObject smarterModel(NoteList.Note n) {
    if (catalog == null) return null;
    Set<String> tried = new HashSet<>();
    for (HistoryEntry v : n.versions()) tried.add(v.model());
    return Feedback.alternative(
        catalog.models,
        catalog.find(n.shown().model()),
        Feedback.ACCURACY,
        tried);
  }

  // ---------------------------------------------------------------- usage

  private void usagePage() {
    content.addView(ui.back(tr("Home"), v -> goBack()));
    LinearLayout head = ui.horizontal();
    head.addView(ui.title(monthName(usageMonth), 30), new LinearLayout.LayoutParams(0, -2, 1));
    Button earlier =
        ui.button(
            tr("‹ Earlier"),
            Ui.Kind.QUIET,
            v -> {
              usageMonth++;
              show("usage");
            });
    earlier.setContentDescription(tr("Previous month"));
    head.addView(earlier);
    if (usageMonth > 0) {
      Button later =
          ui.button(
              tr("Later ›"),
              Ui.Kind.QUIET,
              v -> {
                usageMonth--;
                show("usage");
              });
      later.setContentDescription(tr("Next month"));
      head.addView(later);
    }
    ui.add(content, head, 4);
    LinearLayout box = ui.add(content, ui.vertical(), 8);
    int month = usageMonth;
    io.execute(
        () -> {
          List<HistoryEntry> all = new ArrayList<>();
          String wrong = "";
          try (HistoryStore h = new HistoryStore(this)) {
            all = h.all();
          } catch (Exception ex) {
            wrong = tr("Your history couldn't be read completely: %1$s", String.valueOf(ex.getMessage()));
          }
          long from = monthStart(month).getTimeInMillis(), to = monthStart(month - 1).getTimeInMillis();
          Map<String, double[]> byModel = new TreeMap<>(); // Seconds, dollars, and whether those are estimated (1).
          for (HistoryEntry e : all) {
            if (e.created() < from || e.created() >= to) continue;
            BigDecimal live = BigDecimal.ZERO;
            for (String service : TalkAccess.SERVICES.keySet()) {
              BigDecimal c = e.liveCost(service);
              spent(byModel, tr("Live text · %1$s", TalkAccess.title(service)) + (service.equals(TalkAccess.MAI) ? " · " + tr("credit at Vercel") : ""), true, c);
              if (!service.equals(TalkAccess.MAI)) live = live.add(c);
            }
            if (e.cloudCost().signum() > 0) { // Partly or all with the cloud's credits, which its parts don't tell apart: only what is yours.
              spent(byModel, modelName(e.model()), false, Spending.paid(e).subtract(live));
              continue;
            }
            BigDecimal speech = e.speechCost();
            // What was written down live never went to the model for recordings.
            if (speech.signum() > 0 || !e.json.has("chat") && e.duration() > 0) {
              double[] m = byModel.computeIfAbsent(modelName(e.model()), k -> new double[3]);
              m[0] += e.duration();
              m[1] += speech.doubleValue();
            }
            spent(byModel, modelName(SonioxFile.MODEL), true, e.sonioxCost());
            spent(byModel, tr("Reading aloud") + " · " + voiceName(e.json.optString("voiceModel")), HistoryEntry.number(e.json, "voiceApprox").signum() > 0, e.voiceCost());
            spent(byModel, textModelName(e.json.optString("textModel", TextModel.MODEL)), false, e.textCost());
            spent(byModel, textModelName(LEGACY_CHECK), false, e.routeCost());
            spent(byModel, "Jev", false, e.jevCost());
            spent(byModel, tr("Translating"), false, e.translateCost());
          }
          Spending sum = Spending.of(all, HistoryStore.deletedCosts(prefs), from, to, 1, System.currentTimeMillis(), MainActivity::dayStart);
          spent(byModel, tr("Deleted recordings"), sum.deletedAbout, sum.ofDeleted);
          spent(byModel, tr("Deleted recordings") + " · " + tr("credit at Vercel"), true, sum.vercelOfDeleted);
          String why = wrong;
          main.post(() -> renderUsage(box, sum, byModel, why));
        });
  }

  private static void spent(Map<String, double[]> by, String what, boolean about, BigDecimal dollars) {
    if (dollars.signum() == 0) return;
    double[] m = by.computeIfAbsent(what, k -> new double[3]);
    if (about) m[2] = 1;
    m[1] += dollars.doubleValue();
  }

  private void renderUsage(LinearLayout box, Spending sum, Map<String, double[]> byModel, String wrong) {
    if (!page.equals("usage") || isDestroyed()) return;
    if (!wrong.isEmpty()) { // A sum of a part of it would be wrong.
      ui.add(box, ui.text(wrong, 14, Ui.WARN), 8);
      return;
    }
    LinearLayout paid = ui.add(box, ui.card(Ui.PANEL, 0), 12);
    paid.addView(ui.text(tr("Paid"), 12, Ui.MUTED));
    paid.addView(ui.title(MonthCard.paid(sum), 26));
    LinearLayout tiles = ui.horizontal();
    String[][] values = {{tr("Recorded"), duration(sum.seconds)}, {tr("Recordings"), String.valueOf(sum.recordings)}};
    for (int i = 0; i < values.length; i++) {
      LinearLayout t = ui.card(Ui.PANEL, 0);
      t.addView(ui.text(values[i][0], 12, Ui.MUTED));
      t.addView(ui.title(values[i][1], 20));
      ui.addWeighted(tiles, t, i == 0 ? 0 : 8);
    }
    ui.add(box, tiles, 8);
    boolean now = usageMonth == 0 && !TalkAccess.vercelKey(this).isEmpty();
    if (now || sum.vercel.signum() > 0 || sum.anthropic.signum() > 0) {
      LinearLayout credit = ui.add(box, ui.card(Ui.PANEL, 0), 8);
      credit.addView(ui.text(tr("From credit, not in what you paid"), 12, Ui.MUTED));
      if (now) ui.add(credit, ui.text(MonthCard.vercelLine(this, sum.vercel), 15, Ui.INK), 4);
      else if (sum.vercel.signum() > 0) ui.add(credit, ui.text(tr("Credit at Vercel (MAI): %1$s used", MonthCard.about(sum.vercel)), 15, Ui.INK), 4);
      if (sum.anthropic.signum() > 0) ui.add(credit, ui.text(tr("Credit at Anthropic: %1$s used", MonthCard.about(sum.anthropic)), 15, Ui.INK), 4);
    }
    LinearLayout models = ui.add(box, ui.card(Ui.BG, Ui.LINE), 14);
    models.addView(ui.strong(tr("What for"), 15));
    double max = byModel.values().stream().mapToDouble(m -> m[1]).max().orElse(0);
    if (byModel.isEmpty()) ui.add(models, ui.text(tr("Nothing this month."), 14, Ui.MUTED), 8);
    List<Map.Entry<String, double[]>> most = new ArrayList<>(byModel.entrySet());
    most.sort((x, y) -> Double.compare(y.getValue()[1], x.getValue()[1]));
    for (Map.Entry<String, double[]> m : most) {
      LinearLayout row = ui.horizontal();
      row.addView(ui.text(m.getKey(), 13, Ui.INK), new LinearLayout.LayoutParams(0, -2, 1));
      row.addView(ui.text((m.getValue()[0] > 0 ? duration(m.getValue()[0]) + " · " : "") + (m.getValue()[2] > 0 ? MonthCard.about(BigDecimal.valueOf(m.getValue()[1])) : amount(BigDecimal.valueOf(m.getValue()[1]))), 12, Ui.MUTED));
      ui.add(models, row, 12);
      LinearLayout track = ui.horizontal();
      track.setBackground(ui.shape(Ui.DIVIDER, 0, 3));
      View fill = new View(this);
      fill.setBackground(ui.shape(m.getKey().endsWith(tr("credit at Vercel")) ? Ui.BAR2 : Ui.TEAL, 0, 3));
      float share = max <= 0 ? 0 : (float) (m.getValue()[1] / max);
      track.addView(fill, new LinearLayout.LayoutParams(0, ui.dp(6), Math.max(0.02f, share)));
      track.addView(new View(this), new LinearLayout.LayoutParams(0, ui.dp(6), Math.max(0.0001f, 1 - share)));
      ui.add(models, track, 6);
    }
    StringBuilder how = new StringBuilder(tr("Counted on this phone, from what OpenRouter reports for each request. The live services don't report it: that part (≈) is reckoned from their list prices of December 2026 and the time."));
    how.append(" ").append(tr("A recording counts in the month it was started."));
    if (sum.unpriced) how.append("\n\n").append(tr("Some requests reported no cost, so the real total is a little higher."));
    if (sum.uncounted > 0) how.append("\n\n").append(MonthCard.uncounted(sum.uncounted)).append(".");
    ui.add(box, ui.text(how, 13, Ui.MUTED), 14);
  }

  /** What each part of a recording cost that is no step of its own. */
  private void costRows(LinearLayout card, HistoryEntry e, int gap) {
    for (String service : TalkAccess.SERVICES.keySet())
      if (e.liveCost(service).signum() > 0)
        ui.add(card, ui.text(tr("Live text · %1$s", TalkAccess.title(service)) + " · ≈" + dollarsExact(e.liveCost(service)) + (service.equals(TalkAccess.MAI) ? " " + tr("(credit at Vercel)") : ""), 13, Ui.BODY), gap);
    if (e.cloudLive().signum() > 0) ui.add(card, ui.text(tr("Live text · %1$s", tr("cloud")) + " · ≈" + credits(e.cloudLive()), 13, Ui.BODY), gap);
    if (e.json.has("parts")) { // In a chat these are no steps of their own.
      BigDecimal speech = e.speechCost();
      org.json.JSONArray all = e.json.optJSONArray("steps");
      boolean own = false;
      for (int i = 0; all != null && i < all.length(); i++) own |= all.optJSONObject(i) != null && (all.optJSONObject(i).optString("kind").equals("speech") || all.optJSONObject(i).optString("kind").equals("jev"));
      if (!own && speech.signum() > 0) ui.add(card, ui.text(modelName(e.model()) + " · " + MonthCard.part(e, speech), 13, Ui.BODY), gap);
      if (!own && e.sonioxCost().signum() > 0) ui.add(card, ui.text(modelName(SonioxFile.MODEL) + " · ≈" + dollarsExact(e.sonioxCost()), 13, Ui.BODY), gap);
      if (!own && e.jevCost().signum() > 0) ui.add(card, ui.text("Jev · " + MonthCard.part(e, e.jevCost()), 13, Ui.BODY), gap);
    }
    if (e.translateCost().signum() > 0) ui.add(card, ui.text(tr("Translating") + " · " + MonthCard.part(e, e.translateCost()), 13, Ui.BODY), gap);
    org.json.JSONArray steps = e.json.optJSONArray("steps");
    for (int i = 0; steps != null && i < steps.length(); i++) if (steps.optJSONObject(i) != null && steps.optJSONObject(i).optString("kind").equals("voice")) return; // Of a call before 5.0.
    if (e.voiceCost().signum() > 0)
      ui.add(card, ui.text(tr("Reading aloud") + " · " + voiceName(e.json.optString("voiceModel")) + " · " + (HistoryEntry.number(e.json, "voiceApprox").signum() > 0 ? "≈" : "") + MonthCard.part(e, e.voiceCost()), 13, Ui.BODY), gap);
  }

  /** One for each assistant, null without a row. */
  private final TextView[] everythingLines = new TextView[Assistants.COUNT];

  /** What the app did, what goes to the assistant's address by itself, and everything on a tap. */
  private void debugPage() {
    if (!Link.ready(this, 0)) heading(tr("Settings"), tr("Debugging"), null);
    else explained(tr("Settings"), tr("Debugging"), tr("Automatic reports to %1$s:", Assistants.name(this, 0)) + "\n\n" + tr("For each request: when, how long it took, how much was sent, the kind of network, the model, and the error if it failed. For each recording: how long it was, how long it took and whether it worked.\n\nNever what you said, recordings, names, keys or addresses. It goes only to the address of your link, and waits here while there's no network."));
    LinearLayout logs = group(null);
    entry(logs, tr("Activity"), null, () -> open("activity"));
    entry(logs, tr("Network log"), null, () -> open("netlog"));
    LinearLayout card = group(null);
    if (Link.ready(this, 0)) telemetryRows(card);
    java.util.Arrays.fill(everythingLines, null);
    for (int a = 0; a < Assistants.COUNT; a++) {
      if (!Link.ready(this, a) && !(Everything.waiting(this) && Everything.to(this) == a)) continue;
      int to = a;
      if (card.getChildCount() > 0) card.addView(ui.divider());
      LinearLayout all = ui.row(tr("Send report to %1$s", Assistants.name(this, a)), " ", null, v -> sendEverything(to));
      everythingLines[a] = (TextView) ((LinearLayout) all.getChildAt(0)).getChildAt(1);
      everythingLines[a].setMaxLines(8);
      card.addView(all);
    }
    entry(card, tr("Report on GitHub"), tr("Public"), () -> openUrl(SOURCE_URL + "/issues"));
    renderEverything();
  }

  /** What the first assistant is told by itself. */
  private void telemetryRows(LinearLayout card) {
    String who = Assistants.name(this, 0);
    Switch on = ui.toggle(Telemetry.on(this));
    LinearLayout auto = ui.row(tr("Automatic reports to %1$s", who), Telemetry.line(this), on, null);
    TextView line = (TextView) ((LinearLayout) auto.getChildAt(0)).getChildAt(1);
    line.setMaxLines(8); // An error is shown whole.
    on.setOnCheckedChangeListener(
        (b, c) -> {
          Telemetry.turn(this, c);
          line.setText(Telemetry.line(this));
        });
    card.addView(auto);
  }

  private void renderEverything() {
    String state = Everything.line(this);
    for (int a = 0; a < everythingLines.length; a++)
      if (everythingLines[a] != null) {
        boolean says = !state.isEmpty() && Everything.to(this) == a;
        everythingLines[a].setText(says ? state : "");
        everythingLines[a].setVisibility(says ? View.VISIBLE : View.GONE);
      }
  }

  /** What goes along is chosen here; recordings only with their box ticked. */
  private void sendEverything(int to) {
    if (Everything.waiting(this)) {
      new AlertDialog.Builder(this)
          .setTitle(tr("One is still on its way."))
          .setMessage(Assistants.name(this, Everything.to(this)) + ": " + Everything.line(this))
          .setPositiveButton(tr("Try now"), (d, w) -> pushEverything(Everything.to(this), null))
          .setNegativeButton(tr("Don't send it"), (d, w) -> {
            boolean going = Everything.sending;
            Everything.drop(this);
            toast(going ? tr("It was just being sent, so it may still arrive.") : tr("It won't be sent."));
            renderEverything();
          })
          .show();
      return;
    }
    List<File> all = Everything.recordings(this, to);
    long ms = 0;
    int fit = 0;
    for (File f : all)
      if (Everything.fits(f)) {
        fit++;
        ms += f.length() * 1000 / AudioFiles.BYTES_PER_SECOND;
      }
    List<String> choices = new ArrayList<>();
    choices.add(tr("Always: the network log and the recent recordings' steps, without text"));
    if (!all.isEmpty()) {
      String longer = all.size() > fit ? tr("Longer than 5 minutes, stays here: %1$d", all.size() - fit) : "";
      choices.add(tr("Recordings that couldn't be written down: %1$d", fit) + (fit > 0 ? " (" + AudioFiles.elapsed(ms) + ")" : "") + (longer.isEmpty() ? "" : ". " + longer));
    }
    boolean[] ticked = new boolean[choices.size()];
    ticked[0] = true;
    new AlertDialog.Builder(this)
        .setTitle(tr("Send report to %1$s?", Assistants.name(this, to)))
        .setMultiChoiceItems(
            choices.toArray(new String[0]),
            ticked,
            (d, i, on) -> {
              if (i > 0) ticked[i] = on;
              else ((AlertDialog) d).getListView().setItemChecked(0, true); // This part always goes.
            })
        .setPositiveButton(
            tr("Send"),
            (d, w) -> {
              boolean audio = ticked.length > 1 && ticked[1];
              pushEverything(to, () -> Everything.prepare(getApplicationContext(), to, audio));
            })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private interface Prepare {
    void run() throws Exception;
  }

  private void pushEverything(int to, Prepare first) {
    if (everythingLines[to] != null) everythingLines[to].setText(tr("Sending…"));
    android.content.Context app = getApplicationContext();
    new Thread(
            () -> {
              String why;
              boolean ready = first == null;
              try {
                if (first != null) first.run();
                ready = true;
                why = Everything.send(app, true);
              } catch (Exception ex) {
                why = DictationService.friendly(ex);
              }
              String said = why == null ? tr("Sent.") + Everything.missing(app) : ready && Everything.waiting(app) ? Everything.line(app) : why;
              main.post(
                  () -> {
                    if (isDestroyed()) return;
                    toast(said);
                    renderEverything();
                  });
            },
            "everything")
        .start();
  }

  private static final int REQ_EXPORT = 21, REQ_IMPORT = 22;

  /** Android's own file picker: where the settings go, or which file they come from. */
  private void settingsFile(boolean export) {
    Intent pick = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
    // Some apps hand a .json over as another type: any file can be picked, and is looked at.
    if (export) pick.setType("application/json").putExtra(Intent.EXTRA_TITLE, SettingsFile.NAME);
    else pick.setType("*/*");
    try {
      startActivityForResult(pick, export ? REQ_EXPORT : REQ_IMPORT);
    } catch (ActivityNotFoundException ex) {
      toast(tr("This phone has no app to choose a file with."));
    }
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (result != RESULT_OK || data == null || data.getData() == null || request != REQ_EXPORT && request != REQ_IMPORT) return;
    Uri file = data.getData();
    offMain(() -> {
      if (request == REQ_EXPORT) {
        byte[] all = SettingsFile.export(this).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (java.io.OutputStream out = getContentResolver().openOutputStream(file, "wt")) {
          if (out == null) throw new java.io.IOException(tr("Android gave no file to write to."));
          out.write(all);
        }
        String name = fileName(file);
        main.post(() -> toast(tr("Exported to %1$s", name)));
        return;
      }
      byte[] all;
      try (java.io.InputStream in = getContentResolver().openInputStream(file)) {
        if (in == null) throw new java.io.IOException(tr("This file isn't a Dictate & Delegate settings file."));
        all = in.readNBytes(4 * SettingsFile.MAX); // Up to 4 bytes a character.
      }
      SettingsFile.Read read = SettingsFile.read(new String(all, java.nio.charset.StandardCharsets.UTF_8));
      main.post(() -> confirmImport(read));
    });
  }

  private void confirmImport(SettingsFile.Read file) {
    if (isFinishing() || isDestroyed()) return;
    new AlertDialog.Builder(this)
        .setTitle(tr("Import settings?"))
        .setMessage(tr("Your settings here are replaced by those in the file. Templates and words are added to yours. Keys, assistants and your history stay as they are."))
        .setPositiveButton(tr("Import"), (d, w) -> offMain(() -> {
          SettingsFile.apply(this, file);
          String said = I18n.plural(file.values().size(), "Imported %1$d setting.", "Imported %1$d settings.") + (file.keys() ? " " + tr("The keys in the file were left out: enter them by hand.") : "") + (file.skipped().isEmpty() ? "" : " " + tr("Skipped, as they had unexpected values: %1$s.", String.join(", ", file.skipped())));
          main.post(() -> {
            if (isDestroyed()) return;
            show(page);
            new AlertDialog.Builder(this).setMessage(said).setPositiveButton(tr("OK"), null).show();
          });
        }))
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private interface Work {
    void run() throws Exception;
  }

  /** Reads or writes a file, or the settings; what went wrong is said, and stays until you tap it away. */
  private void offMain(Work work) {
    new Thread(
            () -> {
              try {
                work.run();
              } catch (Exception ex) {
                String why = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                main.post(() -> {
                  if (!isFinishing() && !isDestroyed()) new AlertDialog.Builder(this).setMessage(why).setPositiveButton(tr("OK"), null).show();
                });
              }
            },
            "settings-file")
        .start();
  }

  private String fileName(Uri file) {
    try (android.database.Cursor c = getContentResolver().query(file, new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
    } catch (RuntimeException ignored) {
      /* Its usual name then. */
    }
    return SettingsFile.NAME;
  }

  private View keepAudioRow() {
    Switch keep = ui.toggle(prefs.getBoolean("retainAudio", true));
    keep.setOnCheckedChangeListener(
        (b, c) -> {
          prefs.edit().putBoolean("retainAudio", c).commit();
          try {
            new AudioArchive(this).prune();
          } catch (Exception ignored) {
            /* Pruning runs again on next launch. */
          }
        });
    return ui.setting(tr("Keep audio for 7 days"), null, false, keep, null);
  }

  private void deleteAudio() {
    if (ChatHub.get(this).working()) {
      toast(tr("Finish recording or upload first"));
      return;
    }
    new AlertDialog.Builder(this)
        .setTitle(tr("Delete kept audio?"))
        .setMessage(tr("Text and costs stay. Those recordings can no longer be written down again."))
        .setPositiveButton(
            tr("Delete"),
            (d, w) -> {
              try {
                new AudioArchive(this).deleteAll();
                toast(tr("The kept audio is deleted"));
              } catch (Exception ex) {
                toast(tr("Could not delete all audio"));
              }
            })
        .setNegativeButton(tr("Keep"), null)
        .show();
  }

  private void modelsPage() {
    explained(tr("Back"), tr("After recording"), tr("What couldn't be written down while you talked, for example without internet, is written down from the recording afterwards. This is what does it; also for a whole recording, when you ask for it there.") + " " + (SonioxFile.ready(this) ? tr("If OpenRouter can't do it at all, Soniox does, as long as it's on under “If it fails”. What fails is tried again by itself.") : tr("What fails is tried again by itself.")));
    Ui.Flow sorts = ui.add(content, ui.flow(), 14);
    String[][] options = {
      {"recommended", tr("Best overall")},
      {"accuracy", tr("Most accurate")},
      {"cost", tr("Cheapest")},
      {"speed", tr("Fastest")}
    };
    for (String[] o : options)
      sorts.addView(
          ui.chip(
              o[1],
              modelsSort.equals(o[0]),
              v -> {
                modelsSort = o[0];
                show("models");
              }));
    EditText search = ui.input(modelsQuery, tr("Search models"), false);
    search.setBackground(ui.shape(Ui.PANEL, 0, 14));
    search.addTextChangedListener(
        after(
            s -> {
              modelsQuery = s;
              renderModels();
            }));
    ui.add(content, search, 12);
    modelList = ui.add(content, ui.vertical(), 8);
    renderModels();
    // When the chosen model is busy or rate-limited (HTTP 429, 5xx): another host's model, same key.
    String chosen = profile.fixedModel(), fallback = profile.fallbackModel(chosen);
    ui.add(content, ui.label(tr("When it's busy")), 18);
    ui.add(
        content,
        ui.text(
            fallback.isEmpty()
                ? tr("No fallback: a busy model is tried 5 times over about a minute, then the recording waits for Retry.")
                : Cloud.on() ? tr("Tried twice, then %1$s, then both once more, over about a minute. The recording's details say which model wrote it down.", modelName(fallback)) : tr("Tried twice, then %1$s (%2$s), then both once more, over about a minute. Your OpenRouter key pays as usual; the recording's details say which model wrote it down.", modelName(fallback), perMinute(fallback)),
            13,
            Ui.MUTED),
        4);
    Ui.Flow fallbacks = ui.add(content, ui.flow(), 6);
    String saved = prefs.getString("fallbackModel", "");
    for (String id : new String[] {"", "openai/gpt-transcribe", "microsoft/mai-transcribe-2.5", "assemblyai/universal-3-5-pro", "none"}) {
      if (id.equals(chosen) || !id.isEmpty() && !id.equals("none") && !Profile.offered(id)) continue;
      String standard = Profile.FALLBACK_DEFAULT.equals(chosen) ? Profile.DEFAULT_MODEL : Profile.FALLBACK_DEFAULT;
      String label = id.isEmpty() ? tr("Default (%1$s)", modelName(standard)) : id.equals("none") ? tr("None") : modelName(id);
      fallbacks.addView(
          ui.chip(
              label,
              saved.equals(id),
              v -> {
                prefs.edit().putString("fallbackModel", id).apply();
                show("models");
              }));
    }
    ui.add(
        content,
        ui.text(
            tr(
                "Word and speed dots are editorial estimates, not measurements of your voice."
                    + " Prices per minute from %1$s.",
                catalog == null ? "—" : catalog.priceDate),
            12,
            Ui.MUTED),
        14);
  }

  private void renderModels() {
    if (modelList == null || catalog == null) return;
    modelList.removeAllViews();
    String selected = profile.fixedModel();
    List<JSONObject> list = ModelRanking.filter(catalog.models, modelsQuery, modelsSort);
    if (list.isEmpty()) ui.add(modelList, ui.text(tr("No models match."), 14, Ui.MUTED), 10);
    for (JSONObject m : list) {
      if (!Profile.offered(m.optString("id"))) continue; // The cloud has fewer.
      boolean on = m.optString("id").equals(selected);
      LinearLayout row = ui.card(on ? Ui.TEAL_TINT : Ui.BG, on ? Ui.TEAL : Ui.LINE);
      LinearLayout top = ui.horizontal();
      top.addView(ui.strong(ModelRanking.name(m), 16), new LinearLayout.LayoutParams(0, -2, 1));
      top.addView(ui.mono(perMinute(m.optString("id")), 12, Ui.INK));
      row.addView(top);
      ui.add(
          row,
          ui.mono(
              shortId(m.optString("id")).split("/")[0]
                  + " · "
                  + ModelRanking.languages(m)
                  + "   "
                  + tr(
                      "words %1$s  speed %2$s",
                      ModelRanking.dots(ModelRanking.accuracy(m)),
                      ModelRanking.dots(ModelRanking.speed(m))),
              11,
              Ui.MUTED),
          4);
      row.setOnClickListener(
          v -> {
            if (ChatHub.get(this).working()) {
              toast(tr("Finish recording or upload first"));
              return;
            }
            prefs.edit().putString("model", m.optString("id")).apply();
            toast(tr("Dictate & Delegate now always uses %1$s", ModelRanking.name(m)));
            goBack();
          });
      ui.add(modelList, row, 8);
    }
  }

  /** What a call uses a Bluetooth device for: one of three, the chosen one ticked. */
  private void bluetoothSetting() {
    LinearLayout card = group(null);
    String current = CallAudio.bluetooth(prefs);
    String[][] choices = {
      {CallAudio.BOTH, tr("Phone and Bluetooth")},
      {CallAudio.SOUND, tr("Bluetooth for listening only")},
      {CallAudio.NONE, tr("Phone only")}
    };
    for (String[] c : choices) {
      if (card.getChildCount() > 0) card.addView(ui.divider());
      card.addView(
          ui.setting(
              (c[0].equals(current) ? "✓  " : "") + c[1],
              null,
              false,
              noArrow(),
              v -> {
                prefs.edit().putString(CallAudio.BLUETOOTH, c[0]).apply();
                show(page);
              }));
    }
  }

  private static String voiceName(String model) {
    for (Voice.Choice c : Voice.CHOICES) if (c.model().equals(model) && !model.isEmpty()) return c.name();
    return model;
  }

  private static String voiceNote(Voice.Choice c) {
    String note =
        switch (c.note()) {
          case "best voice" -> tr("best voice");
          case "offline, free" -> tr("offline, free");
          case "fastest" -> tr("fastest");
          case "fast" -> tr("fast");
          case "fast, cheap" -> tr("fast, cheap");
          case "cheap" -> tr("cheap");
          default -> tr("cheapest");
        };
    if (c.model().isEmpty()) return note;
    if (Cloud.on()) return note + " · " + tr("%1$s per 1,000 characters", credits(c.perCharacter().multiply(BigDecimal.valueOf(1000))));
    // OpenRouter's price; Gemini's is per token, so about.
    String price = c.perCharacter().multiply(java.math.BigDecimal.valueOf(1_000_000)).stripTrailingZeros().toPlainString();
    return note + " · " + (c.model().equals(Voice.GEMINI) ? tr("about $%1$s per million characters", price) : tr("$%1$s per million characters", price));
  }

  /** Settings → Models and keys → Reading aloud: the voice that reads the replies. */
  private void voicesPage() {
    explained(tr("Back"), tr("Reading aloud"), tr("This voice reads answers aloud when you switch that on in a chat. Made for English; German works too, other languages aren't tried. Android's own voice expects English.") + "\n\n" + tr("The voice models run through OpenRouter with your key; what they cost shows in each recording's details. Android's voice works offline, and takes over when OpenRouter fails. When a voice model fails, the window says why."));
    String current = Voice.choice(prefs.getString(SendWord.VOICE, Voice.DEFAULT.id())).id();
    LinearLayout card = ui.add(content, ui.card(Ui.BG, 0), 12);
    card.setPadding(0, 0, 0, 0);
    for (Voice.Choice c : Voice.CHOICES) {
      if (card.getChildCount() > 0) card.addView(ui.divider());
      card.addView(
          ui.row(
              (c.id().equals(current) ? "✓  " : "") + c.name(),
              voiceNote(c),
              noArrow(),
              v -> {
                prefs.edit().putString(SendWord.VOICE, c.id()).apply();
                show(page);
              }));
    }
  }

  private void wordsField(String label, String key, String fallback) {
    EditText field = ui.input(prefs.getString(key, fallback), fallback, false);
    field.setContentDescription(label);
    ui.add(content, field, 18);
    autosave(field, t -> prefs.edit().putString(key, t).apply());
  }

  /** Everything Dictate & Delegate keeps lives on this phone; this removes all of it. */
  private void deleteLocalData() {
    if (ChatHub.get(this).working()) {
      toast(tr("Finish recording or upload first"));
      return;
    }
    new AlertDialog.Builder(this)
        .setTitle(tr("Delete everything on this phone?"))
        .setMessage(
            tr("This deletes your recordings, their sound, templates, words, About you, your keys, your assistant's link and settings on this phone. It can't be undone. Your accounts at OpenRouter and the other services stay as they are.") + (Cloud.signedIn() ? "\n\n" + tr("It also signs this phone out of the cloud. The cloud account stays, with its credits; delete it on its own page.") : ""))
        .setPositiveButton(
            tr("Delete everything"),
            (d, w) -> {
              try {
                new AudioArchive(this).deleteAll();
                DictationService.audio(this).delete();
                for (DictationService.Job j : DictationService.JOBS.values()) j.control.kill();
                File[] kept = DictationService.recordings(this).listFiles();
                if (kept != null) for (File f : kept) f.delete();
                CallLeftovers.deleteAll(this);
                deleteDatabase("history.db");
                vault.remove(OpenRouter.KEY);
                vault.remove(Anthropic.KEY);
                vault.remove("assemblyaiKey");
                vault.remove("elevenlabsKey");
                vault.remove(TalkAccess.SONIOX_KEY);
                vault.remove(TalkAccess.VERCEL_KEY);
                ChatHub.deleteAll(this);
                vault.remove("templates");
                new Attachments(this).deleteAll();
                OldTranscripts.deleteAll(this);
                NetLog.clear();
                Telemetry.clear(this);
                Everything.drop(this);
                vault.remove("transcript");
                vault.remove("progress");
                for (int a = 0; a < Assistants.COUNT; a++) Link.drop(this, a);
              } catch (Exception ignored) {
                /* Continue with what can be removed. */
              }
              if (Cloud.signedIn()) {
                String gone = Cloud.host(), was = Cloud.token();
                new Thread(() -> Cloud.endSignIn(gone, was), "cloud-sign-out").start();
              }
              Cloud.forget();
              prefs.edit().clear().commit();
              stack.clear();
              toast(tr("Local data deleted"));
              show("welcome");
            })
        .setNegativeButton(tr("Keep"), null)
        .show();
  }

  /** Assistants → Built-in assistant → Instructions: what Refine is told, with an example. */
  private void refinePage() {
    heading(
        tr("Back"),
        tr("Instructions"),
        tr("What the built-in assistant is told every time it answers."));
    ui.add(content, ui.text(tr("About you, your words and the template you name are added automatically."), 13, Ui.MUTED), 2);
    EditText prompt = ui.input(profile.refinePrompt(), "", true);
    prompt.setFilters(new InputFilter[] {new InputFilter.LengthFilter(4000)});
    prompt.setMinLines(8);
    prompt.setTextSize(14);
    ui.add(content, prompt, 8);
    autosave(
        prompt,
        t ->
            prefs
                .edit()
                .putString("processingPrompt", t.trim().equals(TextModel.DEFAULT_PROMPT) ? "" : t)
                .apply());
    ui.add(
        content,
        ui.button(
            tr("Reset to default"),
            Ui.Kind.QUIET,
            v -> {
              prefs.edit().remove("processingPrompt").apply();
              show("refine");
            }),
        4);
  }

  /** Which tab the Text model page shows, and OpenRouter's catalog once loaded. */
  private boolean refineOpenRouterTab;
  private List<JSONObject> refineCatalog;
  private String refineQuery = "";
  private LinearLayout refineList;

  /**
   * Settings → Models and keys → Built-in assistant: the Claude models on the Anthropic key, or any text
   * model in OpenRouter's catalog. With an Anthropic key, the OpenRouter model is the fallback.
   */
  private void refineModelPage() {
    boolean direct = Anthropic.hasKey(this);
    boolean openRouterTab = !direct || refineOpenRouterTab;
    explained(
        tr("Back"),
        tr("Built-in assistant"),
        direct
            ? tr("With your Anthropic key, the built-in assistant uses the Claude model you pick here. If Anthropic fails, it goes through OpenRouter, to the OpenRouter model.")
            : Cloud.on() ? tr("The built-in assistant uses the model you pick here, through the cloud.") : tr("The built-in assistant uses the model you pick here, through OpenRouter. Add an Anthropic key under Models and keys to use Claude on your Anthropic credits."));
    if (direct) {
      Ui.Flow tabs = ui.add(content, ui.flow(), 14);
      tabs.addView(
          ui.chip(
              tr("Anthropic · %1$s", TextModel.claude(this).name()),
              !openRouterTab,
              v -> {
                refineOpenRouterTab = false;
                show("refineModel");
              }));
      tabs.addView(
          ui.chip(
              tr("OpenRouter · %1$s", TextModel.modelName(this)),
              openRouterTab,
              v -> {
                refineOpenRouterTab = true;
                show("refineModel");
              }));
    }
    if (!openRouterTab) {
      String selected = TextModel.claude(this).id();
      for (Anthropic.Claude c : Anthropic.MODELS) {
        boolean on = c.id().equals(selected);
        LinearLayout row = ui.card(on ? Ui.TEAL_TINT : Ui.BG, on ? Ui.TEAL : Ui.LINE);
        LinearLayout top = ui.horizontal();
        top.addView(ui.strong(c.name(), 16), new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(ui.mono(TextModel.dollars(c.input()) + " / " + TextModel.dollars(c.output()), 12, Ui.INK));
        row.addView(top);
        ui.add(
            row,
            ui.mono(
                c.id() + (c.id().equals(Anthropic.MODELS.get(0).id()) ? " · " + tr("default") : ""),
                11,
                Ui.MUTED),
            4);
        row.setOnClickListener(
            v -> {
              prefs.edit().putString(TextModel.PREF_CLAUDE, c.id()).apply();
              toast(tr("The built-in assistant now uses %1$s", c.name()));
              show("refineModel");
            });
        ui.add(content, row, 8);
      }
      ui.add(content, ui.text(tr("Prices per million tokens in / out, Anthropic's list prices."), 12, Ui.MUTED), 14);
      return;
    }
    EditText search = ui.input(refineQuery, tr("Search models"), false);
    search.setBackground(ui.shape(Ui.PANEL, 0, 14));
    search.addTextChangedListener(
        after(
            q -> {
              refineQuery = q;
              renderRefineModels();
            }));
    ui.add(content, search, 4);
    refineList = ui.add(content, ui.vertical(), 8);
    ui.add(content, ui.text(Cloud.on() ? tr("Credits per million tokens in / out.") : tr("Prices per million tokens in / out, from OpenRouter."), 12, Ui.MUTED), 14);
    if (refineCatalog != null) {
      renderRefineModels();
      return;
    }
    ui.add(refineList, ui.text(Cloud.on() ? tr("Loading the models…") : tr("Loading OpenRouter's models…"), 14, Ui.MUTED), 10);
    io.execute(
        () -> {
          List<JSONObject> list = null;
          String failed = null;
          try {
            list = TextModel.catalog(OpenRouter.models());
          } catch (Exception ex) {
            failed = DictationService.friendly(ex);
          }
          List<JSONObject> loaded = list;
          String message = failed;
          main.post(
              () -> {
                if (loaded != null) refineCatalog = loaded;
                if (!page.equals("refineModel") || refineList == null) return;
                if (loaded != null) renderRefineModels();
                else {
                  refineList.removeAllViews();
                  ui.add(refineList, ui.text(message, 14, Ui.WARN), 10);
                }
              });
        });
  }

  private void renderRefineModels() {
    if (refineList == null || refineCatalog == null) return;
    refineList.removeAllViews();
    String selected = TextModel.model(this);
    String q = refineQuery.trim().toLowerCase(java.util.Locale.ROOT);
    int shown = 0;
    for (JSONObject m : refineCatalog) {
      String id = m.optString("id"), name = m.optString("name", id);
      if (!q.isEmpty()
          && !id.toLowerCase(java.util.Locale.ROOT).contains(q)
          && !name.toLowerCase(java.util.Locale.ROOT).contains(q)) continue;
      // The whole catalog is long; without a search, the first 40 (the default comes first).
      if (q.isEmpty() && shown >= 40 && !id.equals(selected)) continue;
      shown++;
      boolean on = id.equals(selected);
      LinearLayout row = ui.card(on ? Ui.TEAL_TINT : Ui.BG, on ? Ui.TEAL : Ui.LINE);
      LinearLayout top = ui.horizontal();
      top.addView(ui.strong(name, 16), new LinearLayout.LayoutParams(0, -2, 1));
      top.addView(ui.mono(TextModel.price(m), 12, Ui.INK));
      row.addView(top);
      ui.add(row, ui.mono(id + (id.equals(TextModel.MODEL) ? " · " + tr("default") : ""), 11, Ui.MUTED), 4);
      row.setOnClickListener(
          v -> {
            prefs.edit().putString(TextModel.PREF_MODEL, id).putString(TextModel.PREF_NAME, name).apply();
            toast(tr("The built-in assistant now uses %1$s", name));
            show("refineModel");
          });
      ui.add(refineList, row, 8);
    }
    if (shown == 0) ui.add(refineList, ui.text(tr("No models match."), 14, Ui.MUTED), 10);
  }

  /** Templates: texts you reuse, which a dictation can ask for and adapt. */
  private void templatesPage() {
    explained(tr("Back"), tr("Templates"), tr("Keep texts you write again and again, like an application for an apartment. Then dictate which one you want and what's different this time.") + "\n\n" + tr("Your templates stay on this device. Only the one you ask for is sent to the AI, together with what you said."));
    List<Templates.Template> all = new Templates(this).all();
    if (all.isEmpty())
      ui.add(content, ui.text(tr("No templates yet."), 15, Ui.MUTED), 18);
    else {
      LinearLayout list = ui.add(content, ui.card(Ui.BG, Ui.LINE), 18);
      list.setPadding(0, 0, 0, 0);
      for (int i = 0; i < all.size(); i++) {
        Templates.Template t = all.get(i);
        if (i > 0) list.addView(ui.divider());
        String preview = t.text().replace('\n', ' ');
        list.addView(
            ui.row(
                t.name().isBlank() ? tr("Untitled") : t.name(),
                preview.length() > 80 ? preview.substring(0, 80) + "…" : preview,
                null,
                v -> {
                  templateId = t.id();
                  open("template");
                }));
      }
    }
    ui.add(
        content,
        ui.button(
            tr("New template"),
            Ui.Kind.PRIMARY,
            v -> {
              templateId = "";
              open("template");
            }),
        14);
  }

  private void templatePage() {
    Templates store = new Templates(this);
    Templates.Template t = templateId.isEmpty() ? null : store.get(templateId);
    heading(tr("Back"), t == null ? tr("New template") : tr("Edit template"), null);
    ui.add(content, ui.strong(tr("Name"), 15), 18);
    EditText name =
        ui.input(t == null ? "" : t.name(), tr("For example: Apartment application"), false);
    ui.add(content, name, 8);
    ui.add(content, ui.strong(tr("Text"), 15), 18);
    ui.add(
        content,
        ui.text(tr("Paste or type the text as you'd send it."), 13, Ui.MUTED),
        2);
    EditText text = ui.input(t == null ? "" : t.text(), tr("Your template"), true);
    text.setMinLines(10);
    text.setTextSize(15);
    text.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Templates.MAX_TEXT)});
    ui.add(content, text, 8);
    ui.add(
        content,
        ui.button(
            tr("Save"),
            Ui.Kind.PRIMARY,
            v -> {
              if (name.getText().toString().isBlank() || text.getText().toString().isBlank()) {
                toast(tr("Give the template a name and a text"));
                return;
              }
              try {
                templateId =
                    store.save(
                        t == null ? null : t.id(),
                        name.getText().toString(),
                        text.getText().toString());
                toast(tr("Template saved"));
                goBack();
              } catch (Exception ex) {
                toast(tr("Could not save the template"));
              }
            }),
        16);
    if (t != null) {
      Button delete =
          ui.button(
              tr("Delete template"),
              Ui.Kind.QUIET,
              v ->
                  new AlertDialog.Builder(this)
                      .setTitle(tr("Delete this template?"))
                      .setPositiveButton(
                          tr("Delete"),
                          (d, w) -> {
                            try {
                              store.delete(t.id());
                            } catch (Exception ex) {
                              toast(tr("Could not delete the template"));
                            }
                            goBack();
                          })
                      .setNegativeButton(tr("Keep"), null)
                      .show());
      delete.setTextColor(Ui.WARN);
      ui.add(content, delete, 8);
    }
  }

  private String textModelName(String id) {
    if (LEGACY_CHECK.equals(id)) return tr("Request check · %1$s", LEGACY_CHECK_NAME);
    if (Jev.MODEL.equals(id)) return "Jev";
    if (TextModel.MODEL.equals(id)) return TextModel.NAME;
    if (TextModel.model(this).equals(id)) return TextModel.modelName(this);
    Anthropic.Claude claude = Anthropic.claude(id);
    if (claude != null) return claude.name() + " · Anthropic";
    return id;
  }

  private void addTile() {
    try {
      getSystemService(StatusBarManager.class)
          .requestAddTileService(
              new ComponentName(this, DictationTile.class),
              tr("Dictate & Delegate"),
              android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_drift),
              getMainExecutor(),
              result -> {
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                    || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                  prefs.edit().putBoolean("tileAdded", true).apply();
                  toast(tr("Dictate & Delegate is in Quick Settings, at the end. Swipe down, then left to find it."));
                  if (List.of("over1", "start").contains(page)) show(page);
                } else toast(tr("You can also add Dictate & Delegate using the Quick Settings edit button."));
              });
    } catch (RuntimeException ex) {
      toast(tr("Swipe down, edit Quick Settings, then add Dictate & Delegate."));
    }
  }

  // ---------------------------------------------------------------- live state

  // ------------------------------------------------------------------ updates

  /** Home: a newer version, what's new in it, and Update (Android then asks to confirm the install). */
  void updateBanner() {
    Updates.Release r = Updates.available(this);
    updateLine = null;
    if (r == null) return;
    LinearLayout card = ui.add(content, ui.card(Ui.TEAL_TINT, Ui.TEAL_SOFT), 12);
    card.addView(ui.strong(tr("Update to %1$s", r.version()), 15));
    String notes = Updates.notes(r.notes());
    if (!notes.isEmpty()) ui.add(card, ui.text(notes, 13, Ui.MUTED), 6);
    updateLine = ui.add(card, ui.text(UpdateReceiver.failure, 13, Ui.BODY), 6);
    updateLine.setVisibility(UpdateReceiver.failure.isEmpty() ? View.GONE : View.VISIBLE);
    ui.add(card, ui.button(tr("Update"), Ui.Kind.PRIMARY, v -> startUpdate(r)), 10);
  }

  private void updateLine(String s) {
    if (updateLine == null) return;
    updateLine.setText(s);
    updateLine.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
  }

  /** Update: download, check (checksum, this app's key), then Android's installer. */
  private void startUpdate(Updates.Release r) {
    if (!Updates.mayInstall(this)) {
      toast(tr("Allow Dictate & Delegate to install updates, then tap Update again."));
      startActivity(Updates.allowInstalls(this));
      return;
    }
    UpdateReceiver.failure = "";
    updateLine(tr("Downloading the update…"));
    new Thread(
            () -> {
              try {
                java.io.File apk =
                    Updates.download(this, r, pct -> main.post(() -> updateLine(tr("Downloading the update…") + (pct < 0 ? "" : " " + pct + " %"))));
                main.post(() -> updateLine(tr("Android asks you to confirm the update.")));
                Updates.install(this, apk);
              } catch (Exception ex) {
                Telemetry.problem("update", "update", Telemetry.error(ex));
                main.post(() -> updateLine(tr("The update couldn't be installed: %1$s", why(ex))));
              }
            },
            "update")
        .start();
  }

  /** Settings → General → Version: what the last check found. */
  private String updateState() {
    Updates.Release r = Updates.available(this);
    return r != null ? tr("Update to %1$s", r.version()) : tr("Up to date (%1$s)", BuildConfig.VERSION_NAME);
  }

  /** Check for updates: asks GitHub now; a newer version shows on Home. */
  private void checkUpdates() {
    updateFailed = "";
    toast(tr("Checking…"));
    new Thread(
            () -> {
              String said;
              boolean found = false, failed = false;
              try {
                Updates.Release r = Updates.check(this);
                found = r != null;
                said = found ? tr("Update to %1$s", r.version()) : tr("Up to date (%1$s)", BuildConfig.VERSION_NAME);
              } catch (Exception ex) {
                said = tr("Couldn't check for updates: %1$s", why(ex));
                failed = true;
              }
              String shown = said;
              boolean open = found, wrong = failed;
              main.post(
                  () -> {
                    updateFailed = wrong ? shown : "";
                    toast(shown);
                    if (open) open("home");
                    else if (page.equals("general")) show("general");
                  });
            },
            "update-check")
        .start();
  }

  /** Why the last check you asked for failed; "" when it didn't. */
  private String updateFailed = "";

  private static String why(Exception ex) {
    for (Throwable t = ex; t != null; t = t.getCause())
      if (t instanceof java.net.UnknownHostException || t instanceof java.net.ConnectException || t instanceof java.net.SocketTimeoutException)
        return tr("no connection");
    return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
  }

  @Override
  protected void onResume() {
    super.onResume();
    Link.look(this);
    ChatHub.get(this).opened();
    // What was allowed or connected meanwhile shows.
    if (List.of("setup", "settings", "general", "helpers", "debug", "allow1", "over1", "start").contains(page)) show(page);
    else if (HomePages.has(page) || page.equals("try1")) show(page);
    else renderStatus();
    if (Cloud.on() && Cloud.signedIn()) refreshCredits();
    main.post(refresh);
    // About once a day: is there a newer version? It shows on Home.
    Updates.checkIfDue(this, () -> main.post(() -> {
      if (page.equals("home") && Updates.available(this) != null && updateLine == null) show("home");
    }));
  }

  @Override
  protected void onPause() {
    main.removeCallbacks(refresh);
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    main.removeCallbacksAndMessages(null);
    io.shutdownNow();
    super.onDestroy();
  }

  /** The credits on Home, asked for when the app comes to the front. */
  private void refreshCredits() {
    io.execute(
        () -> {
          long before = Cloud.left;
          try {
            Cloud.account();
          } catch (Exception ex) {
            if (!(ex instanceof Cloud.Refused no && no.code.equals("signed_out"))) return; // Offline: as it was.
            Cloud.forget();
          }
          if (before != Cloud.left)
            main.post(
                () -> {
                  if (page.equals("home") && !isDestroyed()) show("home");
                });
        });
  }

  // ---------------------------------------------------------------- helpers

  boolean microphone() {
    return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        == PackageManager.PERMISSION_GRANTED;
  }

  private boolean ready() {
    if (Cloud.on() && !Cloud.signedIn()) {
      open("cloud");
      toast(Cloud.words("signed_out", ""));
      return false;
    }
    if (!OpenRouter.ready(this)) {
      open("key");
      toast(tr("Add your OpenRouter key to start dictating"));
      return false;
    }
    if (!microphone()) {
      open("setup");
      toast(tr("Finish setup to start dictating"));
      return false;
    }
    return true;
  }

  private String modelName(String id) {
    JSONObject m = catalog == null ? null : catalog.find(id);
    return m == null ? textModelName(shortId(id)) : ModelRanking.name(m);
  }

  private static String shortId(String id) {
    return id == null ? "" : id;
  }

  private String perMinute(String id) {
    JSONObject m = catalog == null ? null : catalog.find(id);
    double p = m == null ? Double.NaN : ModelRanking.minuteCost(m);
    return Double.isFinite(p) ? tr("%1$s/min", money(BigDecimal.valueOf(p), 4)) : "";
  }

  private String estimate(JSONObject m, double seconds) {
    double p = ModelRanking.minuteCost(m);
    return Double.isFinite(p)
        ? tr("about %1$s", money(BigDecimal.valueOf(p * seconds / 60), 4))
        : tr("price shown afterwards");
  }

  /** Spending: cents for a dollar and more, otherwise four decimals so small notes don't read $0.00. */
  static String amount(BigDecimal value) {
    return money(value, value.abs().compareTo(BigDecimal.ONE) >= 0 || value.signum() == 0 ? 2 : 4);
  }

  /** Charges to the last cent fraction that isn't zero, up to six decimals ("$0.000015"). */
  static String dollarsExact(BigDecimal value) {
    return dollars(value, Math.max(4, Math.min(6, value.stripTrailingZeros().scale())));
  }

  /** 1,000 credits are one dollar of what the services cost; next to nothing isn't shown as 0. */
  static String credits(BigDecimal dollars) {
    BigDecimal n = dollars.movePointRight(3);
    if (n.signum() > 0 && n.compareTo(new BigDecimal("0.05")) < 0) return tr("under 0.1 credits");
    java.text.NumberFormat f = java.text.NumberFormat.getNumberInstance(Locale.getDefault());
    f.setMaximumFractionDigits(n.abs().compareTo(BigDecimal.valueOf(100)) < 0 ? 1 : 0);
    return tr("%1$s credits", f.format(n));
  }

  /** Credits in cloud mode, never dollars there. US dollars, written the way the current language writes amounts ("$7.14", "7,14 $"). */
  static String money(BigDecimal value, int decimals) {
    return Cloud.on() ? credits(value) : dollars(value, decimals);
  }

  static String dollars(BigDecimal value, int decimals) {
    java.text.NumberFormat f = java.text.NumberFormat.getCurrencyInstance(Locale.getDefault());
    f.setCurrency(java.util.Currency.getInstance("USD"));
    f.setMinimumFractionDigits(decimals);
    f.setMaximumFractionDigits(decimals);
    f.setRoundingMode(java.math.RoundingMode.HALF_UP);
    return f.format(value);
  }

  static String duration(double seconds) {
    if (seconds > 0 && seconds < 60) return tr("%1$d s", Math.round(seconds));
    long minutes = Math.round(seconds / 60);
    return minutes >= 60
        ? tr("%1$d h %2$d min", minutes / 60, minutes % 60)
        : tr("%1$d min", minutes);
  }

  private static Calendar monthStart(int monthsAgo) {
    Calendar c = Calendar.getInstance();
    c.set(Calendar.DAY_OF_MONTH, 1);
    c.set(Calendar.HOUR_OF_DAY, 0);
    c.set(Calendar.MINUTE, 0);
    c.set(Calendar.SECOND, 0);
    c.set(Calendar.MILLISECOND, 0);
    c.add(Calendar.MONTH, -monthsAgo);
    return c;
  }

  static String monthName(int monthsAgo) {
    Calendar c = monthStart(monthsAgo);
    String name = c.getDisplayName(Calendar.MONTH, Calendar.LONG, Locale.getDefault());
    return monthsAgo == 0 ? name : name + " " + c.get(Calendar.YEAR);
  }

  static long dayStart(long millis) {
    Calendar c = Calendar.getInstance();
    c.setTimeInMillis(millis);
    c.set(Calendar.HOUR_OF_DAY, 0);
    c.set(Calendar.MINUTE, 0);
    c.set(Calendar.SECOND, 0);
    c.set(Calendar.MILLISECOND, 0);
    return c.getTimeInMillis();
  }

  static String dayLabel(long millis) {
    long days = (dayStart(System.currentTimeMillis()) - dayStart(millis)) / 86_400_000L;
    if (days == 0) return tr("Today");
    if (days == 1) return tr("Yesterday");
    return DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(millis));
  }

  interface OnText {
    void changed(String s);
  }

  /**
   * Text settings save as you type; a "✓ Saved" line under the field (already added to its page)
   * says so after each change.
   */
  private void autosave(EditText field, OnText save) {
    LinearLayout parent = (LinearLayout) field.getParent();
    TextView saved = ui.text(tr("✓ Saved"), 13, Ui.TEAL);
    saved.setVisibility(View.INVISIBLE);
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
    l.topMargin = Math.round(4 * getResources().getDisplayMetrics().density);
    parent.addView(saved, parent.indexOfChild(field) + 1, l);
    field.addTextChangedListener(
        after(
            t -> {
              save.changed(t);
              saved.setVisibility(View.VISIBLE);
            }));
  }

  static TextWatcher after(OnText listener) {
    return new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

      public void onTextChanged(CharSequence s, int a, int b, int c) {}

      public void afterTextChanged(Editable e) {
        listener.changed(e.toString());
      }
    };
  }

  private void appInfo() {
    startActivity(
        new Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + getPackageName())));
  }

  /** The assistant's page, where the conversation can be read. */
  private void openAssistant(String link) {
    try {
      startActivity(Link.view(link));
    } catch (Exception ex) {
      toast(tr("No browser available"));
    }
  }

  void openUrl(String url) {
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (Exception ex) {
      toast(tr("No browser available"));
    }
  }

  void toast(String s) {
    Toast.makeText(this, s, Toast.LENGTH_LONG).show();
  }

  // ---------------------------------------------------------------- recording

  /** The Start button: a new recording, or the one going on, in front. */
  void startRecording(int assistant) {
    if (ChatHub.get(this).now == null) {
      if (!ready()) return;
      try {
        ChatService.start(this, assistant, "");
      } catch (RuntimeException ex) {
        toast(tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())));
        return;
      }
    }
    startActivity(ChatActivity.open(this, ""));
  }

  /** Rows read per query. */
  private static final int NOTES_PAGE = 100;

  void loadNotes() {
    if (loading) {
      reloadNotes = true;
      return;
    }
    loading = true;
    reloadNotes = false;
    io.execute(
        () -> {
          List<HistoryEntry> entries = new ArrayList<>();
          Set<String> ids = new HashSet<>();
          String wrong = "";
          try (HistoryStore h = new HistoryStore(this)) {
            for (int offset = 0; ; offset += NOTES_PAGE) {
              List<HistoryEntry> page = h.list(NOTES_PAGE, offset);
              // A recording saved meanwhile shifts the pages by a row.
              for (HistoryEntry e : page) if (ids.add(e.id())) entries.add(e);
              if (page.size() < NOTES_PAGE) break;
              if (offset > 0) continue;
              List<NoteList.Note> first = NoteList.complete(NoteList.group(entries));
              main.post(() -> home.show(first));
            }
          } catch (Exception ex) {
            wrong = tr("Your history couldn't be read completely: %1$s", String.valueOf(ex.getMessage()));
          }
          List<NoteList.Note> all = NoteList.group(entries);
          String why = wrong;
          JSONObject deleted = HistoryStore.deletedCosts(prefs);
          boolean before = !entries.isEmpty() || deleted.length() > 0;
          Spending month = Spending.of(entries, deleted, monthStart(0).getTimeInMillis(), monthStart(-1).getTimeInMillis(), 14, System.currentTimeMillis(), MainActivity::dayStart);
          main.post(
              () -> {
                loading = false;
                if (isDestroyed()) return;
                if (!why.isEmpty()) toast(why);
                boolean first = !home.tried();
                home.show(all);
                home.show(month, why, before);
                if (page.equals("try1") && !all.isEmpty() && first) show("try1");
                if (reloadNotes) loadNotes();
              });
        });
  }

  /** A recording that wasn't written down, or a message that wasn't sent, is said as a notification: Android wants to be asked, once. */
  void askNotifications() {
    if (android.os.Build.VERSION.SDK_INT < 33
        || !microphone()
        || prefs.getBoolean("askedNotifications", false)
        || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
    prefs.edit().putBoolean("askedNotifications", true).apply();
    requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 8);
  }

  // ---------------------------------------------------------------- the first start

  private void allowPage() {
    steps(false);
    heading(null, tr("Microphone and privacy"), null);
    microphoneCard();
    LinearLayout data = ui.add(content, ui.card(Ui.TEAL_TINT, Ui.BAR), 12);
    data.addView(ui.strong(tr("What leaves your phone"), 16));
    ui.add(data, ui.text(CloudPages.facts(), 14, Ui.BODY), 6);
    spacer();
    Button next = ui.add(content, ui.button(tr("Continue"), Ui.Kind.PRIMARY, v -> {
      if (!microphone()) toast(tr("Allow the microphone first"));
      else nextSetupPage();
    }), 24);
    next.setAlpha(microphone() ? 1f : 0.5f);
  }

  private void microphoneCard() {
    LinearLayout mic = ui.add(content, ui.card(Ui.BG, Ui.LINE), 12);
    mic.addView(ui.strong(tr("Microphone"), 16));
    ui.add(mic, ui.text(tr("Only while you record."), 14, Ui.MUTED), 4);
    if (microphone()) ui.add(mic, ui.text(tr("✓  Allowed"), 14, Ui.TEAL), 8);
    else ui.add(mic, ui.button(tr("Allow microphone"), Ui.Kind.PRIMARY, v -> askMicrophone()), 10);
  }

  // ---------------------------------------------------------------- what is behind a recording

  /** What it was made with: its models, costs and sound, writing it down again, and its log. The text itself is in the chat. */
  private void notePage() {
    NoteList.Note n;
    try {
      n = currentNote();
    } catch (Exception ex) {
      n = null;
    }
    content.addView(ui.back(tr("Back"), v -> goBack()));
    if (n == null) {
      ui.add(content, ui.title(tr("This was deleted."), 22), 8);
      return;
    }
    HistoryEntry e = n.shown();
    ui.add(content, ui.title(tr("Sound, costs and log"), 26), 4);
    ui.add(content, ui.text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(n.created())) + (e.duration() > 0 ? " · " + tr("%1$s recorded", ChatRow.clock(Math.round(e.duration() * 1000))) : ""), 13, Ui.MUTED), 6);
    if (e.json.has("input")) ui.add(content, ui.text(tr("Microphone: %1$s", e.json.optString("input")), 13, Ui.MUTED), 2);
    LinearLayout cost = ui.add(content, ui.card(Ui.PANEL, 0), 16);
    BigDecimal onVercel = n.versions().stream().map(HistoryEntry::vercelCost).reduce(BigDecimal.ZERO, BigDecimal::add);
    String all = MonthCard.paid(Spending.Price.of(n.versions())); // As in the history.
    boolean uncounted = n.versions().stream().anyMatch(HistoryEntry::liveUncounted);
    if (!all.isEmpty())
      cost.addView(ui.strong(!n.incompleteCost() || uncounted && n.cost().signum() > 0 ? tr("Cost %1$s", all) : n.cost().signum() > 0 ? tr("Cost %1$s so far", all) : uncounted ? tr("Its cost isn't known") : tr("No cost was reported for it yet"), 16));
    if (onVercel.signum() > 0) cost.addView(ui.strong(tr("%1$s of your credit at Vercel", "≈" + dollars(onVercel, 4)), 16));
    if (uncounted) ui.add(cost, ui.text(tr("Versions before 5.5 didn't count all of it: what the live text, translating and reading aloud cost is missing."), 13, Ui.MUTED), 2);
    if (n.anthropicCost().signum() > 0) ui.add(cost, ui.text(tr("Built-in assistant: Anthropic credits ≈%1$s", dollarsExact(n.anthropicCost())), 13, Ui.MUTED), 2);
    for (HistoryEntry v : n.versions()) {
      org.json.JSONArray steps = v.json.optJSONArray("steps");
      for (int i = 0; steps != null && i < steps.length(); i++) if (steps.optJSONObject(i) != null) ui.add(cost, stepRow(v, steps.optJSONObject(i)), 8);
      costRows(cost, v, 8);
    }
    boolean audio;
    try {
      audio = new AudioArchive(this).get(noteId) != null;
    } catch (Exception ex) {
      audio = false;
    }
    boolean writing = DictationService.transcribing(noteId);
    JSONObject smarter = smarterModel(n);
    ui.add(content, ui.strong(tr("Sound"), 16), 22);
    ui.add(content, ui.text(writing ? tr("Writing it down…") : audio ? tr("Kept for 7 days.") : e.json.optBoolean("soundLeft") ? tr("Not kept: there wasn't enough room for it.") : tr("Not kept any more."), 14, Ui.MUTED), 4);
    if (audio && !writing) {
      ui.add(content, ui.button(tr("Share the sound"), Ui.Kind.OUTLINE, v -> SoundFile.choose(this, noteId, () -> startActivity(ChatActivity.open(this, noteId)))), 10);
      String no = smarter == null ? tr("This recording already used the most accurate model.") : ChatHub.get(this).redoable(noteId) ? "" : tr("It can't be written down as a whole again: it holds more than one part, person or message.");
      if (no.isEmpty()) {
        ui.add(content, ui.button(tr("Write it down again, more accurately"), Ui.Kind.OUTLINE, v -> {
          ChatHub.get(this).redo(noteId, smarter.optString("id"));
          toast(tr("Writing it down…"));
          main.postDelayed(() -> { if (page.equals("note")) show("note"); }, 400);
        }), 10);
        ui.add(content, ui.text(modelName(smarter.optString("id")) + " · " + estimate(smarter, e.duration()) + ". " + tr("It replaces the text."), 13, Ui.MUTED), 4);
      } else ui.add(content, ui.text(no, 13, Ui.MUTED), 6);
      ui.add(content, ui.button(tr("Delete the sound"), Ui.Kind.QUIET, v -> {
        try {
          new AudioArchive(this).delete(noteId);
          show("note");
        } catch (Exception ex) {
          toast(tr("Could not delete audio"));
        }
      }), 4);
    }
    ui.add(content, ui.strong(tr("Log"), 16), 22);
    ui.add(content, ui.text(tr("Every step and try of this recording, with what went wrong. Copy it to send it on."), 14, Ui.MUTED), 4);
    Ui.Flow log = ui.add(content, ui.flow(), 6);
    log.addView(ui.button(tr("Open the log"), Ui.Kind.OUTLINE, v -> open("notelog")));
    HistoryEntry own = e;
    if (!Assistants.ready(this).isEmpty())
      log.addView(ui.button(reportLabel(Outbox.NONE), Ui.Kind.QUIET, v -> sendReport("Recording " + Telemetry.tag(noteId), own.json.optString("transcribeFailed", own.json.optString("finalFailed")), Outbox.NONE)));
  }

  // ---------------------------------------------------------------- settings

  LinearLayout group(String title) {
    if (title != null) ui.add(content, ui.label(title), 24);
    LinearLayout box = ui.add(content, ui.card(Ui.BG, 0), 8);
    box.setPadding(0, 0, 0, 0);
    return box;
  }

  /** The pages made of groups. */
  private static final List<String> MENUS = List.of("settings", "general", "speech", "start", "helpers", "access", "setup", "data", "debug", "service", "order", "sound");

  void entry(LinearLayout box, String title, String now, Runnable tap) {
    if (box.getChildCount() > 0) box.addView(ui.divider());
    box.addView(ui.setting(title, now, false, null, tap == null ? null : v -> tap.run()));
  }

  private void toggle(LinearLayout box, String title, boolean on, java.util.function.Consumer<Boolean> set) {
    Switch s = ui.toggle(on);
    s.setContentDescription(title);
    s.setOnCheckedChangeListener((v, yes) -> set.accept(yes));
    if (box.getChildCount() > 0) box.addView(ui.divider());
    box.addView(ui.setting(title, null, false, s, null));
  }

  /** One of a few, in a dialog; now: -1 when none of them is set. */
  private void choose(String title, String[] names, int now, java.util.function.IntConsumer set) {
    new AlertDialog.Builder(this)
        .setTitle(title)
        .setSingleChoiceItems(names, now, (d, which) -> {
          set.accept(which);
          d.dismiss();
          show(page);
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  /** One line for each kind of setting. Only what needs you says something here. */
  private void settingsPage() {
    heading(tr("Home"), tr("Settings"), null);
    LinearLayout menu = group(null);
    Updates.Release r = Updates.available(this);
    entry(menu, tr("General"), r == null ? null : tr("Update to %1$s", r.version()), () -> open("general"));
    entry(menu, tr("Speech"), null, () -> open("speech"));
    entry(menu, tr("Shortcuts"), null, () -> open("start"));
    entry(menu, tr("Assistants"), null, () -> open("helpers"));
    menu.addView(ui.divider());
    String blocked = ChatHub.get(this).blocked();
    menu.addView(ui.setting(tr("Models and keys"), blocked.isEmpty() ? null : Cloud.on() ? tr("Not signed in") : tr("Key missing"), true, null, v -> open("access")));
    menu.addView(ui.divider());
    int missing = (microphone() ? 0 : 1) + (Settings.canDrawOverlays(this) ? 0 : 1) + (TalkAccessibility.enabled(this) ? 0 : 1);
    menu.addView(ui.setting(tr("Permissions"), missing == 0 ? null : tr("%1$d missing", missing), !microphone(), null, v -> open("setup")));
    entry(menu, tr("Data"), null, () -> open("data"));
    entry(menu, tr("Debugging"), null, () -> open("debug"));
  }

  private void generalPage() {
    heading(tr("Settings"), tr("General"), null);
    LinearLayout box = group(null);
    Updates.Release r = Updates.available(this);
    String name = BuildConfig.BETA ? getString(R.string.app_name) + " " : "";
    entry(box, tr("Version"), name + (r == null ? Updates.upToDate(this) && updateFailed.isEmpty() ? tr("%1$s · up to date", BuildConfig.VERSION_NAME) : BuildConfig.VERSION_NAME : tr("%1$s · update to %2$s", BuildConfig.VERSION_NAME, r.version())), this::checkUpdates);
    entry(box, tr("App language"), getResources().getConfiguration().getLocales().get(0).getDisplayLanguage(), () -> {
      // Android keeps the per-app language; this opens its picker for Dictate & Delegate.
      try {
        startActivity(new Intent(Settings.ACTION_APP_LOCALE_SETTINGS).setData(Uri.fromParts("package", getPackageName(), null)));
      } catch (ActivityNotFoundException ex) {
        toast(tr("Change the language in Android settings → Apps → Dictate & Delegate."));
      }
    });
    entry(box, tr("Source code"), "GitHub", () -> openUrl(SOURCE_URL));
    if (r == null && !updateFailed.isEmpty()) ui.add(content, ui.text(updateFailed, 13, Ui.WARN), 8);
  }

  private void speechPage() {
    heading(tr("Settings"), tr("Speech"), null);
    LinearLayout box = group(null);
    entry(box, tr("Your language"), Languages.of(ChatHub.mine(prefs)).name(), this::chooseLanguage);
    int words = profile.words().size();
    entry(box, tr("Names and words"), words == 0 ? null : "" + words, () -> open("words"));
    entry(box, tr("Microphone"), microphoneLabel(), () -> open("sound"));
    entry(box, tr("Send word"), SendWord.words(prefs, SendWord.SEND_WORDS, SendWord.DEFAULT_SEND).stream().findFirst().orElse("–"), () -> open("send"));
  }

  /** The same assistants as in their tab. */
  private void helpersPage() {
    heading(tr("Settings"), tr("Assistants"), null);
    LinearLayout box = group(null);
    entry(box, ChatHub.get(this).name(Chat.BUILT_IN), null, () -> open("builtin"));
    int free = -1;
    for (int a = Assistants.COUNT - 1; a >= 0; a--) if (!Link.ready(this, a) && !Assistants.needsLink(this, a)) free = a;
    for (int a = 0; a < Assistants.COUNT; a++) {
      int as = a;
      boolean needs = !Link.ready(this, a) && Assistants.needsLink(this, a);
      if (!Link.ready(this, a) && !needs) continue;
      box.addView(ui.divider());
      box.addView(needs ? ui.setting(Assistants.name(this, a), tr("Needs a new link"), true, null, v -> openConnection(as)) : ui.row(Assistants.name(this, a), Link.line(this, a), null, v -> openConnection(as)));
    }
    if (free < 0) return;
    int next = free;
    ui.add(content, ui.button("+  " + tr("Connect an assistant"), Ui.Kind.OUTLINE, v -> openConnection(next)), 16);
  }

  private void dataPage() {
    explained(tr("Settings"), tr("Data"), tr("Kept audio can be shared or written down again. Deleting it leaves the texts.") + "\n\n" + tr("An export holds your settings, templates and words, for another phone or a computer. It has no keys, assistants or history."));
    LinearLayout sound = group(null);
    sound.addView(keepAudioRow());
    entry(sound, tr("Delete kept audio"), null, this::deleteAudio);
    LinearLayout file = group(null);
    entry(file, tr("Export settings"), null, () -> settingsFile(true));
    entry(file, tr("Import settings"), null, () -> settingsFile(false));
    entry(file, tr("Privacy"), null, () -> new AlertDialog.Builder(this).setTitle(tr("What leaves your phone")).setMessage(CloudPages.facts()).setPositiveButton(tr("OK"), null).show());
    LinearLayout gone = group(null);
    entry(gone, tr("Delete everything"), null, this::deleteLocalData);
    // In warning colour: this one can't be undone.
    ((TextView) ((LinearLayout) ((LinearLayout) gone.getChildAt(0)).getChildAt(0)).getChildAt(0)).setTextColor(Ui.WARN);
  }

  private void chooseLanguage() {
    String[] names = new String[Languages.ALL.length];
    int now = 0;
    for (int i = 0; i < names.length; i++) {
      names[i] = Languages.ALL[i].name();
      if (Languages.ALL[i].code().equals(ChatHub.mine(prefs))) now = i;
    }
    new AlertDialog.Builder(this)
        .setTitle(tr("Your language"))
        .setSingleChoiceItems(names, now, (d, which) -> {
          prefs.edit().putString(ChatHub.MINE, Languages.ALL[which].code()).apply();
          d.dismiss();
          show(page);
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  /** What each kind of work is done with. */
  void models(LinearLayout box) {
    String live = TalkAccess.which(this, false);
    boolean key = Cloud.on() || TalkAccess.hasKey(this, live);
    box.addView(ui.setting(tr("Live transcription"), key ? TalkAccess.title(live) : TalkAccess.title(live) + " · " + tr("needs a key"), !key, null, v -> open("service")));
    if (!Cloud.on()) {
      long on = TalkAccess.shown(this).stream().filter(TalkAccess.Step::on).count();
      entry(box, tr("If it fails"), on == 0 ? tr("Off") : tr("%1$d in order", (int) on), () -> open("order"));
    }
    entry(box, tr("After recording"), modelName(profile.fixedModel()), () -> open("models"));
    entry(box, tr("Built-in assistant"), Anthropic.hasKey(this) ? TextModel.claude(this).name() : TextModel.modelName(this), () -> open("refineModel"));
    entry(box, tr("Reading aloud"), Voice.choice(prefs.getString(SendWord.VOICE, Voice.DEFAULT.id())).name(), () -> open("voices"));
  }

  /** For a row that is chosen on the spot and leads nowhere. */
  private View noArrow() {
    View v = new View(this);
    v.setLayoutParams(new LinearLayout.LayoutParams(0, 0));
    return v;
  }

  private String microphoneLabel() {
    return switch (CallAudio.bluetooth(prefs)) {
      case CallAudio.SOUND -> tr("Bluetooth for listening only");
      case CallAudio.NONE -> tr("Phone only");
      default -> tr("Phone and Bluetooth");
    };
  }

  /** What writes while you talk. */
  private void servicePage() {
    explained(tr("Back"), tr("Live transcription"), tr("Writes while you talk. A change counts from the next recording on. Prices are about what an hour of speech costs.")
        + (Cloud.on() ? "" : "\n\n" + tr("Soniox tells voices and languages apart, ElevenLabs Scribe languages, and both translate. Inworld and MAI only write: while you translate, Soniox or ElevenLabs writes instead. MAI at pauses needs no lasting connection, which helps where yours often drops. It shows your words whenever you pause, not word by word. While the phone's sound is on, Soniox or ElevenLabs writes in its place too, as it can't tell voices apart.")));
    String chosen = TalkAccess.which(this, false);
    LinearLayout box = group(null);
    for (String s : TalkAccess.SERVICES.keySet()) if (!Cloud.on() || TalkAccess.SERVICES.get(s).cloud()) live(box, s, s.equals(chosen));
  }

  /** What takes over when that one fails, and in which order. */
  private void orderPage() {
    explained(tr("Back"), tr("If it fails"), tr("The next one takes over by itself, and the recording says so. If all are off, what was missed is written down after you stop. Inworld, ElevenLabs and MAI at pauses all run on your OpenRouter key: when its credit is used up, none of them works."));
    LinearLayout box = group(null);
    String chosen = TalkAccess.which(this, false);
    List<TalkAccess.Step> can = TalkAccess.shown(this);
    for (int i = 0; i < can.size(); i++) step(box, can.get(i), i);
    for (String s : TalkAccess.SERVICES.keySet()) if (!s.equals(chosen) && !TalkAccess.hasKey(this, s)) entry(box, TalkAccess.title(s), tr("needs a key"), () -> keyFor(TalkAccess.BACKUP, s));
  }

  /** One that takes over: its place, a tap to be tried earlier, and whether it is on. */
  private void step(LinearLayout box, TalkAccess.Step s, int at) {
    LinearLayout controls = ui.horizontal();
    if (at > 0) {
      TextView up = ui.text("↑", 22, Ui.TEAL);
      up.setGravity(Gravity.CENTER);
      up.setContentDescription(tr("Move %1$s up", TalkAccess.title(s.service())));
      up.setOnClickListener(v -> {
        TalkAccess.up(this, s.service());
        show(page);
      });
      controls.addView(up, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    }
    Switch on = ui.toggle(s.on());
    on.setContentDescription(TalkAccess.title(s.service()));
    on.setOnCheckedChangeListener((v, yes) -> TalkAccess.turn(this, s.service(), yes));
    controls.addView(on);
    if (box.getChildCount() > 0) box.addView(ui.divider());
    box.addView(ui.setting((at + 1) + ". " + TalkAccess.title(s.service()), null, false, controls, null));
  }

  /** A live service to choose; without its key, the page for that. */
  private void live(LinearLayout box, String service, boolean on) {
    TalkAccess.Live s = TalkAccess.SERVICES.get(service);
    boolean key = Cloud.on() || TalkAccess.hasKey(this, service);
    String line = Cloud.on() ? null : "$" + s.hour() + "/h" + (key ? "" : " · " + tr("needs a key"));
    if (box.getChildCount() > 0) box.addView(ui.divider());
    box.addView(ui.setting((on ? "✓  " : "") + TalkAccess.title(service), line, false, key ? noArrow() : null, v -> {
      if (key) {
        prefs.edit().putString(TalkAccess.SERVICE, service).apply();
        show(page);
      } else keyFor(TalkAccess.SERVICE, service);
    }));
  }

  /** The page for its key; saving one chooses it for that setting. */
  private void keyFor(String setting, String service) {
    String main = TalkAccess.which(this, false), key = TalkAccess.SERVICES.get(service).key();
    open(key.equals(TalkAccess.SONIOX_KEY) ? "soniox" : key.equals(TalkAccess.VERCEL_KEY) ? "vercel" : "key");
    picked = new String[] {setting, service, main};
  }

  /** The setting and the service that were tapped, while the page for its key is open, and the main service until then. */
  private String[] picked;

  /** A key was saved: what was tapped for it is chosen now. Gives the setting, "" for none. */
  String keySaved() {
    if (picked == null) return "";
    String setting = picked[0];
    // Without a choice the main service follows the keys: the one that writes now stays it.
    prefs.edit().putString(TalkAccess.SERVICE, setting.equals(TalkAccess.BACKUP) ? picked[2] : picked[1]).apply();
    if (setting.equals(TalkAccess.BACKUP)) TalkAccess.turn(this, picked[1], true);
    picked = null;
    return setting;
  }

  private void sendWordPage() {
    explained(tr("Speech"), tr("Send word"), tr("With an assistant chosen, say this word at the end of what you want to send. A small model checks that you meant it. It only sends: the recording goes on. Separate several with commas."));
    wordsField(tr("Send word"), SendWord.SEND_WORDS, SendWord.DEFAULT_SEND);
  }

  private void soundPage() {
    explained(tr("Speech"), tr("Microphone"), tr("Recordings use the phone's microphone, or that of a headset that is plugged in. What you choose here counts while an assistant's answers are read aloud.") + "\n\n" + tr("Phone and Bluetooth: you listen and speak through the headset or car, as in a phone call. Listening only: for a car or a speaker that doesn't hear you well."));
    bluetoothSetting();
  }

  /** What the built-in assistant is and knows (HomePages). */
  void builtInRows(LinearLayout box) {
    entry(box, tr("Model"), Anthropic.hasKey(this) ? TextModel.claude(this).name() : TextModel.modelName(this), () -> open("refineModel"));
    entry(box, tr("Instructions"), profile.refinePrompt().equals(TextModel.DEFAULT_PROMPT) ? tr("Default") : tr("Your own"), () -> open("refine"));
    int templates = new Templates(this).all().size();
    entry(box, tr("Templates"), templates == 0 ? null : "" + templates, () -> open("templates"));
    List<String> topics = profile.topics();
    entry(box, tr("About you"), topics.isEmpty() ? tr("Not set") : String.join(", ", topics.stream().map(I18n::tr).toList()), () -> open("about"));
  }

  private void renderStatus() {
    home.status();
    long revision = prefs.getLong("historyRevision", 0);
    if (revision == seenRevision) return;
    seenRevision = revision;
    if (page.equals("home") || page.equals("try1")) loadNotes();
    else if (page.equals("note")) show("note");
  }
}
