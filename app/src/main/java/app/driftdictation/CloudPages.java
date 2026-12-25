package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The pages about where the app's requests go: the cloud with an account, or the user's own
 * keys. Part of MainActivity, which has the frame around them.
 */
final class CloudPages {
  private final MainActivity a;
  private final Ui ui;

  /** What came with a link, or was typed so far: kept while pages change. */
  private String host = "", invite = "", name = "";
  private boolean joining = true;
  /** Signing in to another account while this one is still signed in. */
  private boolean another;
  private JSONObject account, usage, devices;
  private String failed = "";

  CloudPages(MainActivity activity, Ui ui) {
    a = activity;
    this.ui = ui;
  }

  /** The setup pages, by what was chosen. */
  static List<String> setup(boolean cloud) {
    return Cloud.on() || cloud ? List.of("access1", "cloud1", "allow1") : List.of("access1", "key1", "soniox1", "allow1");
  }

  static String number(double n) {
    return NumberFormat.getIntegerInstance().format((long) Math.floor(Math.max(0, n)));
  }

  // ------------------------------------------------------------------ the choice

  void access(boolean onboarding) {
    LinearLayout c = a.content;
    boolean chosen = Cloud.chosen(), cloud = Cloud.on();
    if (onboarding) a.steps(false);
    a.heading(onboarding ? null : tr("Settings"), tr("How do you want to use it?"), onboarding ? tr("You can change this later in Settings.") : null);
    LinearLayout one = choice(c, "☁️", tr("Cloud"), tr("With an invite. No keys to set up: everything runs through the server you were invited to, and counts against your credits."), chosen && cloud);
    one.setOnClickListener(v -> choose(Cloud.CLOUD, onboarding));
    LinearLayout two = choice(c, "🔑", tr("Your own keys"), tr("With your accounts at OpenRouter and, for the best translation, Soniox. The app talks to them directly, and you pay them."), chosen && !cloud);
    two.setOnClickListener(v -> choose(Cloud.KEYS, onboarding));
    if (onboarding || !chosen) return;
    LinearLayout rows = ui.add(c, ui.card(Ui.BG, Ui.LINE), 20);
    rows.setPadding(0, 0, 0, 0);
    if (cloud || Cloud.signedIn()) rows.addView(ui.row(tr("Cloud account"), Cloud.signedIn() ? Cloud.name() : tr("Not signed in"), null, v -> a.open("cloud")));
    if (!cloud) {
      if (Cloud.signedIn()) rows.addView(ui.divider());
      rows.addView(ui.row(tr("OpenRouter key"), OpenRouter.hasKey(a) ? tr("Saved, encrypted") : tr("Not set"), null, v -> a.open("key")));
      rows.addView(ui.divider());
      rows.addView(ui.row(tr("Soniox key"), TalkAccess.sonioxKey(a).isEmpty() ? tr("Not set · translates with ElevenLabs Scribe over OpenRouter") : tr("Saved, encrypted"), null, v -> a.open("soniox")));
    }
  }

  private LinearLayout choice(LinearLayout c, String glyph, String title, String text, boolean on) {
    LinearLayout card = ui.add(c, ui.card(on ? Ui.TEAL_TINT : Ui.PANEL, on ? Ui.TEAL : 0), 14);
    card.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18));
    card.addView(ui.title(glyph + "  " + title + (on ? "  ✓" : ""), 20));
    ui.add(card, ui.text(text, 15, Ui.BODY), 6);
    return card;
  }

  private void choose(String mode, boolean onboarding) {
    if (!onboarding && Cloud.chosen() && Cloud.on() == mode.equals(Cloud.CLOUD)) {
      if (Cloud.on() && !Cloud.signedIn()) a.open("cloud");
      return;
    }
    if (busy()) return;
    if (mode.equals(Cloud.CLOUD) && !Cloud.signedIn()) {
      // Own keys stay in use until somebody is signed in: turning back here changes nothing.
      a.open(onboarding ? "cloud1" : "cloud");
      return;
    }
    Cloud.mode(mode);
    if (onboarding) a.nextSetupPage();
    else if (!Cloud.on() && !OpenRouter.hasKey(a)) a.open("key");
    else a.show("access");
  }

  // ------------------------------------------------------------------ own Soniox key

  void soniox(boolean onboarding) {
    boolean saved = !TalkAccess.sonioxKey(a).isEmpty();
    if (onboarding) a.steps(true);
    a.heading(onboarding ? null : tr("Back"), tr("Your Soniox key"), tr("Soniox writes down, tells voices apart and translates while someone is still speaking: the best way to translate. Without this key, ElevenLabs Scribe over your OpenRouter key does it, line by line."));
    LinearLayout c = a.content;
    if (saved) ui.add(c, ui.text(tr("✓  A key is saved on this phone, encrypted."), 14, Ui.TEAL), 16);
    EditText input = ui.add(c, secret(saved ? tr("Paste a new key to replace it") : tr("Paste your key")), 16);
    TextView result = result(c);
    Button check = ui.button(tr("Check and save"), saved ? Ui.Kind.OUTLINE : Ui.Kind.PRIMARY, null);
    check.setOnClickListener(
        v -> {
          String key = input.getText().toString().trim();
          if (key.isEmpty()) {
            a.toast(tr("Paste your key first"));
            return;
          }
          a.connecting(check, result, tr("Checking…"), false, () -> {
            TalkAccess.checkSoniox(key);
            new Vault(a).put(TalkAccess.SONIOX_KEY, key);
            a.main.post(() -> {
              if (onboarding) a.nextSetupPage();
              else a.show("soniox");
            });
            return tr("Key saved");
          });
        });
    ui.add(c, check, 10);
    ui.add(c, ui.button(tr("Get a key on soniox.com"), Ui.Kind.QUIET, v -> a.openUrl("https://console.soniox.com")), 4);
    if (onboarding) {
      if (saved) a.continueButton(tr("Continue"));
      else ui.add(c, ui.button(tr("Without it for now"), Ui.Kind.QUIET, v -> a.nextSetupPage()), 4);
    } else if (saved) {
      Button remove = ui.button(tr("Remove key"), Ui.Kind.QUIET, v -> {
        new Vault(a).remove(TalkAccess.SONIOX_KEY);
        a.show("soniox");
      });
      remove.setTextColor(Ui.WARN);
      ui.add(c, remove, 18);
    }
  }

  private EditText secret(String hint) {
    EditText e = ui.input("", hint, false);
    android.graphics.Typeface face = e.getTypeface();
    e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    e.setTypeface(face);
    return e;
  }

  private TextView result(LinearLayout c) {
    TextView t = ui.add(c, ui.text("", 14, Ui.MUTED), 8);
    t.setVisibility(View.GONE);
    return t;
  }

  // ------------------------------------------------------------------ signing in

  void cloud(boolean onboarding) {
    if (Cloud.signedIn() && !another) account(onboarding);
    else signIn(onboarding);
  }

  private void signIn(boolean onboarding) {
    LinearLayout c = a.content;
    if (onboarding) a.steps(false);
    a.heading(onboarding ? null : tr("Back"), joining ? tr("Join with your invite") : tr("Sign in"), null);
    if (!failed.isEmpty()) ui.add(c, ui.text(failed, 14, Ui.WARN), 10);
    failed = "";
    Ui.Flow tabs = ui.add(c, ui.flow(), 14);
    tabs.addView(ui.chip(tr("I have an invite"), joining, v -> tab(true)));
    tabs.addView(ui.chip(tr("I have an account"), !joining, v -> tab(false)));
    String known = !host.isEmpty() ? host : Cloud.host();
    EditText address = null;
    if (known.isEmpty()) {
      ui.add(c, ui.strong(tr("Address"), 15), 16);
      address = ui.add(c, ui.input("", "cloud.example.com", false), 6);
      address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
      ui.add(c, ui.text(tr("Opening the link you were sent fills this in."), 13, Ui.MUTED), 4);
    }
    EditText code = null;
    if (joining) {
      ui.add(c, ui.strong(tr("Invite code"), 15), 16);
      code = ui.add(c, ui.input(invite, tr("The code, or the link you were sent"), false), 6);
      code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    }
    ui.add(c, ui.strong(tr("Name"), 15), 16);
    EditText who = ui.add(c, ui.input(name, joining ? tr("Choose one, to sign in with") : "", false), 6);
    ui.add(c, ui.strong(tr("Password"), 15), 16);
    EditText pass = ui.add(c, secret(joining ? tr("At least 8 characters") : ""), 6);
    TextView result = result(c);
    Button go = ui.button(joining ? tr("Create account") : tr("Sign in"), Ui.Kind.PRIMARY, null);
    EditText addressField = address, codeField = code;
    go.setOnClickListener(
        v -> {
          String h = addressField == null ? known : addressField.getText().toString().trim().replaceAll("(?i)^https?://|/.*$", "");
          name = who.getText().toString().trim();
          Cloud.Link whole = codeField == null ? null : Cloud.Link.parse(codeField.getText().toString());
          if (whole != null) { // The link that was sent, pasted: it names its server, so that is asked first.
            opened(whole);
            return;
          }
          if (codeField != null) invite = codeField.getText().toString().trim();
          String password = pass.getText().toString(), missing = "";
          if (h.isEmpty()) missing = tr("The address is missing: open the link you were sent.");
          else if (joining && invite.isEmpty()) missing = tr("The invite code is missing.");
          else if (name.isEmpty()) missing = tr("The name is missing.");
          else if (password.length() < 8) missing = tr("The password needs at least 8 characters.");
          if (!missing.isEmpty()) {
            result.setVisibility(View.VISIBLE);
            result.setTextColor(Ui.WARN);
            result.setText(missing);
            return;
          }
          if (busy()) return;
          boolean join = joining;
          a.connecting(go, result, tr("Connecting…"), false, () -> {
            if (join) Cloud.signUp(h, invite, name, password);
            else Cloud.signIn(h, name, password);
            a.main.post(() -> signedIn(onboarding));
            return tr("✓  Signed in");
          });
        });
    ui.add(c, go, 14);
    ui.add(c, ui.text(tr("No email address is needed. Forgotten passwords can't be recovered: ask whoever invited you for a new link."), 13, Ui.MUTED), 10);
  }

  private void tab(boolean join) {
    joining = join;
    a.show(a.page);
  }

  private void signedIn(boolean onboarding) {
    invite = "";
    another = false;
    account = usage = devices = null;
    if (onboarding) a.nextSetupPage();
    else a.show("cloud");
  }

  /** An invite or a sign-in link was opened. */
  void opened(Cloud.Link link) {
    if (busy()) return;
    boolean onboarded = a.prefs.getBoolean("onboarded", false);
    boolean other = Cloud.signedIn();
    new AlertDialog.Builder(a)
        .setTitle(link.invite().isEmpty() ? tr("Sign in at %1$s?", link.host()) : tr("Join at %1$s?", link.host()))
        .setMessage(
            tr("What you say and write in this app then goes through this server. Go on only if this link was made for you.")
                + (OpenRouter.savedKey(a) ? "\n\n" + tr("Your own keys stay saved on this phone: you can go back to them in Settings → Cloud or own keys.") : "")
                + (other ? "\n\n" + tr("You are signed in as %1$s now; this phone then changes to the other account.", Cloud.name()) : ""))
        .setNegativeButton(tr("Cancel"), null)
        .setPositiveButton(
            tr("Go on"),
            (d, w) -> {
              host = link.host();
              if (!link.code().isEmpty()) {
                TextView said = ui.text(tr("Signing in…"), 14, Ui.MUTED);
                a.content.addView(said, 0);
                a.connecting(null, said, tr("Signing in…"), false, () -> {
                  Cloud.signInWith(link.host(), link.code());
                  a.main.post(() -> {
                    forgetShown();
                    if (onboarded) a.show("cloud");
                    else {
                      a.stack.clear();
                      a.show("allow1");
                    }
                  });
                  return tr("✓  Signed in");
                });
                return;
              }
              forgetShown();
              another = other; // Whoever is signed in stays so until the new account is there.
              invite = link.invite();
              joining = true;
              if (!a.page.startsWith("cloud")) a.stack.push(a.page);
              a.show(onboarded ? "cloud" : "cloud1");
            })
        .show();
  }

  // ------------------------------------------------------------------ the account

  private void account(boolean onboarding) {
    if (onboarding) {
      a.steps(false);
      a.heading(null, tr("You're in"), tr("Signed in as %1$s.", Cloud.name()));
      if (Cloud.left >= 0) ui.add(a.content, ui.title(tr("%1$s credits", number(Cloud.left)), 34), 20);
      if (Cloud.hoursLeft >= 0) ui.add(a.content, ui.text(hours(Cloud.hoursLeft), 15, Ui.BODY), 2);
      a.continueButton(tr("Continue"));
      return;
    }
    a.heading(tr("Back"), Cloud.name().isEmpty() ? tr("Cloud account") : Cloud.name(), null);
    LinearLayout c = a.content;
    LinearLayout box = ui.add(c, ui.card(Ui.PANEL, 0), 12);
    if (account == null) box.addView(ui.text(failed.isEmpty() ? tr("Loading…") : failed, 15, failed.isEmpty() ? Ui.MUTED : Ui.WARN));
    else {
      JSONObject credits = account.optJSONObject("credits");
      box.addView(ui.text(tr("Credits left"), 14, Ui.MUTED));
      ui.add(box, ui.title(number(Cloud.left), 40), 2);
      if (Cloud.hoursLeft >= 0) ui.add(box, ui.text(hours(Cloud.hoursLeft), 14, Ui.BODY), 2);
      if (Cloud.low) ui.add(box, ui.text(tr("Nearly used up. Whoever invited you can give you more."), 14, Ui.WARN), 6);
      if (credits != null && credits.optDouble("granted") > 0) {
        LinearLayout track = ui.horizontal();
        track.setBackground(ui.shape(Ui.LINE, 0, 3));
        float share = (float) Math.max(0, Math.min(1, credits.optDouble("left") / credits.optDouble("granted")));
        View fill = new View(a);
        fill.setBackground(ui.shape(Ui.TEAL, 0, 3));
        track.addView(fill, new LinearLayout.LayoutParams(0, ui.dp(6), Math.max(0.01f, share)));
        track.addView(new View(a), new LinearLayout.LayoutParams(0, ui.dp(6), Math.max(0.0001f, 1 - share)));
        ui.add(box, track, 12);
      }
    }
    if (usage != null) usage(c);
    if (devices != null) devices(c);
    ui.add(c, ui.label(tr("Account")), 22);
    LinearLayout rows = ui.add(c, ui.card(Ui.BG, Ui.LINE), 8);
    rows.setPadding(0, 0, 0, 0);
    rows.addView(ui.row(tr("Sign in on another device"), tr("Makes a link that works once"), null, v -> newDevice()));
    rows.addView(ui.divider());
    rows.addView(ui.row(tr("Change the password"), null, null, v -> password()));
    rows.addView(ui.divider());
    rows.addView(ui.row(tr("Sign out"), tr("On this phone. Your notes and conversations stay."), null, v -> signOut()));
    rows.addView(ui.divider());
    LinearLayout gone = ui.row(tr("Delete the account"), tr("With what's left of its credits"), null, v -> delete());
    ((TextView) ((LinearLayout) gone.getChildAt(0)).getChildAt(0)).setTextColor(Ui.WARN);
    rows.addView(gone);
    ui.add(c, ui.text(tr("The server passes on what you say and write, and keeps none of it. It keeps your name, your devices, and how many credits were used when and for what."), 13, Ui.MUTED), 12);
    if (account == null && failed.isEmpty()) load();
    failed = "";
  }

  private static String hours(double h) {
    return h < 1 ? tr("about %1$d min of translating", Math.round(h * 60)) : tr("about %1$s h of translating", new java.text.DecimalFormat("0.#").format(h));
  }

  /** Home's line: "820 credits left". */
  static String line() {
    return !Cloud.signedIn() ? tr("Signed out") : Cloud.left < 0 ? Cloud.name() : tr("%1$s credits left", number(Cloud.left));
  }

  private void load() {
    a.io.execute(
        () -> {
          JSONObject acc = null, use = null, dev = null;
          String why = "";
          try {
            acc = Cloud.account();
            use = Cloud.usage(30);
            dev = Cloud.devices();
          } catch (Exception ex) {
            why = String.valueOf(ex.getMessage());
          }
          JSONObject x = acc, y = use, z = dev;
          String w = why;
          a.main.post(() -> {
            account = x;
            usage = y;
            devices = z;
            failed = w;
            if (a.page.equals("cloud") && !a.isDestroyed()) a.show("cloud");
          });
        });
  }

  /** Opened anew: what's shown is asked for again. */
  void forgetShown() {
    account = usage = devices = null;
    failed = "";
    another = false;
  }

  static String kind(String k) {
    return switch (k) {
      case "translate" -> tr("Translating");
      case "dictate" -> tr("Dictation");
      case "refine" -> tr("Refine");
      case "voice" -> tr("Reading aloud");
      case "notes" -> tr("Helper and decisions");
      case "transcript" -> tr("Live transcript");
      default -> tr("Other");
    };
  }

  private void usage(LinearLayout c) {
    JSONArray days = usage.optJSONArray("days");
    java.util.Map<String, Double> sum = new java.util.LinkedHashMap<>();
    double all = 0;
    for (int i = 0; days != null && i < days.length(); i++) {
      JSONObject by = days.optJSONObject(i) == null ? null : days.optJSONObject(i).optJSONObject("byKind");
      if (by == null) continue;
      for (java.util.Iterator<String> it = by.keys(); it.hasNext(); ) {
        String k = it.next();
        sum.merge(kind(k), by.optDouble(k), Double::sum);
        all += by.optDouble(k);
      }
    }
    ui.add(c, ui.label(tr("Used in 30 days")), 22);
    LinearLayout card = ui.add(c, ui.card(Ui.BG, Ui.LINE), 8);
    if (sum.isEmpty()) {
      card.addView(ui.text(tr("Nothing yet."), 14, Ui.MUTED));
      return;
    }
    List<java.util.Map.Entry<String, Double>> list = new ArrayList<>(sum.entrySet());
    list.sort((x, y) -> Double.compare(y.getValue(), x.getValue()));
    int n = 0;
    for (var e : list) {
      LinearLayout row = ui.horizontal();
      row.addView(ui.text(e.getKey(), 15, Ui.INK), new LinearLayout.LayoutParams(0, -2, 1));
      row.addView(ui.text(e.getValue() < 1 ? tr("under 1") : number(e.getValue()), 15, Ui.MUTED));
      ui.add(card, row, n++ == 0 ? 0 : 8);
    }
    LinearLayout total = ui.horizontal();
    total.addView(ui.strong(tr("Together"), 15), new LinearLayout.LayoutParams(0, -2, 1));
    total.addView(ui.strong(all < 1 ? tr("under 1") : number(all), 15));
    ui.add(card, total, 10);
  }

  private void devices(LinearLayout c) {
    JSONArray list = devices.optJSONArray("devices");
    if (list == null || list.length() == 0) return;
    ui.add(c, ui.label(tr("Signed in on")), 22);
    LinearLayout card = ui.add(c, ui.card(Ui.BG, Ui.LINE), 8);
    card.setPadding(0, 0, 0, 0);
    for (int i = 0; i < list.length(); i++) {
      JSONObject d = list.optJSONObject(i);
      if (d == null) continue;
      if (card.getChildCount() > 0) card.addView(ui.divider());
      boolean here = d.optBoolean("current") || d.optBoolean("this");
      String label = d.optString("name", d.optString("device"));
      card.addView(ui.row(label.isEmpty() ? tr("Device") : label, here ? tr("This phone") : tr("Tap to sign it out"), null, here ? null : v -> removeDevice(d.optLong("id"), label)));
    }
  }

  private void removeDevice(long id, String label) {
    new AlertDialog.Builder(a)
        .setTitle(tr("Sign %1$s out?", label))
        .setPositiveButton(tr("Sign out"), (d, w) -> act(() -> Cloud.removeDevice(id)))
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private interface Act {
    void run() throws Exception;
  }

  /** Something with the account, then its page anew; a failure is said on it. */
  private void act(Act what) {
    a.io.execute(
        () -> {
          String why = "";
          try {
            what.run();
          } catch (Exception ex) {
            why = String.valueOf(ex.getMessage());
          }
          String w = why;
          a.main.post(() -> {
            forgetShown();
            if (!w.isEmpty()) a.toast(w);
            // Signed out, with own keys again: where that is said.
            if (a.page.equals("cloud") && !a.isDestroyed()) {
              if (Cloud.on() || Cloud.signedIn()) a.show("cloud");
              else {
                a.stack.remove("access");
                a.show("access");
              }
            }
          });
        });
  }

  private void newDevice() {
    act(
        () -> {
          String link = Cloud.linkForDevice();
          a.main.post(() -> {
            if (a.isDestroyed()) return;
            TextView t = ui.text(link, 14, Ui.INK);
            t.setTextIsSelectable(true);
            t.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
            new AlertDialog.Builder(a)
                .setTitle(tr("Open this on the other device"))
                .setMessage(tr("It signs in to your account, once, within a short time. Give it to nobody else."))
                .setView(t)
                .setPositiveButton(tr("Copy"), (d, w) -> {
                  ClipData clip = ClipData.newPlainText(tr("Link"), link);
                  android.os.PersistableBundle extras = new android.os.PersistableBundle();
                  extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
                  clip.getDescription().setExtras(extras);
                  a.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                })
                .setNegativeButton(tr("Close"), null)
                .show();
          });
        });
  }

  private void password() {
    LinearLayout box = ui.vertical();
    box.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
    EditText old = ui.add(box, secret(tr("Password now")), 0), now = ui.add(box, secret(tr("New password, at least 8 characters")), 10);
    new AlertDialog.Builder(a)
        .setTitle(tr("Change the password"))
        .setMessage(tr("Your other devices are signed out."))
        .setView(box)
        .setPositiveButton(tr("Change"), (d, w) -> {
          String o = old.getText().toString(), n = now.getText().toString();
          if (n.length() < 8) a.toast(tr("The password needs at least 8 characters."));
          else act(() -> {
            Cloud.password(o, n);
            a.main.post(() -> a.toast(tr("Password changed")));
          });
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  /** Nothing changes over to another account or to other keys while something runs on them. */
  private boolean busy() {
    if (TalkHub.get(a).session == null && !TranscriptService.running() && !HandsFreeService.inCall() && !DictationService.busy()) return false;
    a.toast(tr("Something is still recording or being written down. End it first."));
    return true;
  }

  private void signOut() {
    if (busy()) return;
    boolean keys = Cloud.on() && OpenRouter.savedKey(a);
    new AlertDialog.Builder(a)
        .setTitle(tr("Sign out on this phone?"))
        .setMessage(keys ? tr("The app then goes on with your own keys.") : null)
        .setPositiveButton(tr("Sign out"), (d, w) -> act(() -> {
          String problem = Cloud.signOut();
          if (keys) Cloud.mode(Cloud.KEYS);
          if (!problem.isEmpty()) throw new java.io.IOException(tr("Signed out on this phone, but the server wasn't told: %1$s", problem));
        }))
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private void delete() {
    if (busy()) return;
    boolean keys = Cloud.on() && OpenRouter.savedKey(a);
    new AlertDialog.Builder(a)
        .setTitle(tr("Delete the account?"))
        .setMessage(tr("Your name, devices, usage and remaining credits are deleted on the server. It can't be undone. Your notes and conversations on this phone stay.") + (keys ? "\n\n" + tr("The app then goes on with your own keys.") : ""))
        .setPositiveButton(tr("Delete"), (d, w) -> act(() -> {
          Cloud.deleteAccount();
          if (keys) Cloud.mode(Cloud.KEYS);
        }))
        .setNegativeButton(tr("Keep"), null)
        .show();
  }

  /** The welcome page's picture: a question and its answer, each for the other. */
  View art() {
    LinearLayout box = ui.vertical();
    box.setGravity(Gravity.CENTER_VERTICAL);
    box.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18));
    box.setBackground(ui.shape(Ui.PANEL, 0, 28));
    box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    boolean english = java.util.Locale.getDefault().getLanguage().equals("en");
    Talk.Config c = new Talk.Config(false, english ? "en" : "de", "es", Talk.Role.NONE, false, 2000);
    TalkView v = new TalkView(a, true, id -> {});
    List<Talk.Item> items = new ArrayList<>();
    items.add(said(1, Talk.Who.ME, c.mine(), english ? "How do I get to the station?" : "Wie komme ich zum Bahnhof?", "es", "¿Cómo llego a la estación?"));
    items.add(said(2, Talk.Who.THEM, "es", "Todo recto, cinco minutos.", c.mine(), english ? "Straight on, five minutes." : "Geradeaus, fünf Minuten."));
    v.size(20);
    v.show(new Talk.Snapshot(c, items, null, false, 0, false, false), false);
    box.addView(v, new LinearLayout.LayoutParams(-1, -2));
    return box;
  }

  private static Talk.Item said(int id, Talk.Who who, String lang, String text, String into, String translated) {
    Talk.Item i = new Talk.Item();
    i.id = i.turn = i.bubble = id;
    i.who = who;
    i.lang = lang;
    i.text = text;
    i.trLang = into;
    i.tr = translated;
    return i;
  }

  // ------------------------------------------------------------------ home

  /** A conversation or subtitles going on now, or false. */
  boolean running(LinearLayout c) {
    TalkSession s = TalkHub.get(a).session;
    if (s == null) return false;
    boolean listen = s.config().listen();
    LinearLayout card = ui.add(c, ui.card(Ui.TEAL_TINT, Ui.TEAL), 14);
    card.addView(ui.strong(listen ? tr("Subtitles are on") : tr("A conversation is going on"), 17));
    ui.add(card, ui.text(TalkHub.stateLine(s.view()) + " · " + TalkKeep.languages(s.config()), 14, Ui.BODY), 2);
    card.setOnClickListener(v -> a.startActivity(new android.content.Intent(a, TalkActivity.class).putExtra(TalkActivity.LISTEN, listen)));
    return true;
  }

  /** The two ways to translate, one line under the app's other ways to talk. */
  void small(LinearLayout c) {
    LinearLayout row = ui.horizontal();
    for (boolean listen : new boolean[] {false, true})
      ui.addWeighted(row, ui.button(listen ? "💬 " + tr("Subtitles") : "🗣 " + tr("Conversation"), Ui.Kind.OUTLINE, v -> a.startActivity(new android.content.Intent(a, TalkActivity.class).putExtra(TalkActivity.LISTEN, listen))), listen ? 8 : 0);
    ui.add(c, row, 8);
  }

  /** The same, first on the beta's Home. */
  void home(LinearLayout c) {
    LinearLayout row = ui.horizontal();
    big(row, "🗣", tr("Conversation"), tr("Two people, two languages"), false, 0);
    big(row, "💬", tr("Subtitles"), tr("Understand what you hear"), true, 10);
    ui.add(c, row, 14);
  }

  private void big(LinearLayout row, String glyph, String title, String text, boolean listen, int gap) {
    LinearLayout card = ui.addWeighted(row, ui.card(listen ? Ui.PANEL : Ui.TEAL_SOFT, 0), gap);
    ((LinearLayout.LayoutParams) card.getLayoutParams()).height = -1;
    card.setMinimumHeight(ui.dp(128));
    card.setGravity(Gravity.BOTTOM);
    card.addView(ui.text(glyph, 28, Ui.INK));
    ui.add(card, ui.title(title, 18), 8);
    ui.add(card, ui.text(text, 13, Ui.BODY), 2);
    card.setOnClickListener(v -> a.startActivity(new android.content.Intent(a, TalkActivity.class).putExtra(TalkActivity.LISTEN, listen)));
  }

  /** What leaves the phone, as it is set up now. */
  static String facts() {
    String here = tr("• Your notes, recordings, conversations, words and templates stay on this phone.");
    String own =
        tr("• With your own keys nothing goes through a server of this app. To write down what you said, your recording goes straight to OpenRouter with your key, and on to the speech model's provider. If you have templates, the text goes the same way to Jev, a fast model that picks the template you named, with your template names. When you refine it, it goes to the text model, with what you told Dictate & Delegate about you, your words, the template you named and what you attached.\n• In calls, the text of what you say also goes to Jev the same way, to tell whether you're done.\n• A conversation or subtitles go, while they run, to Soniox with your key, or through OpenRouter to ElevenLabs, and their text through OpenRouter to the models that translate, help or read aloud.\n• With your own key for AssemblyAI, ElevenLabs or Anthropic, live transcription or Refine goes straight to that provider instead.");
    String cloud =
        tr("• In cloud mode, what you dictate, refine or say in a conversation goes through the server you were invited to, and from there to the same providers. The server keeps no speech and no text, only your name, your devices, and how many credits were used when and for what.\n• With your own key for AssemblyAI or ElevenLabs, live transcription in calls goes straight to that provider.");
    return here
        + "\n"
        + (Cloud.on() ? cloud : own)
        + "\n"
        + tr("• If you connect an assistant, what you say to it goes to the address of its link: calls, dictations you send, with what you attached, and failure reports.")
        + "\n"
        + (BuildConfig.BETA ? tr("• About once a day the app asks the beta's server whether there is a newer version, also with your own keys.") : tr("• About once a day the app asks GitHub whether there is a newer version."))
        + " "
        + tr("The providers handle the data under their own policies.");
  }
}
