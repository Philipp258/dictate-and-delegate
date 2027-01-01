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
    return cloud ? List.of("access1", "cloud1", "allow1", "try1", "over1", "connect1") : List.of("access1", "key1", "soniox1", "allow1", "try1", "over1", "connect1");
  }

  static String number(double n) {
    return NumberFormat.getIntegerInstance().format((long) Math.floor(Math.max(0, n)));
  }

  // ------------------------------------------------------------------ the choice

  void access(boolean onboarding) {
    if (onboarding) {
      a.steps(false);
      a.heading(null, tr("How do you want to use it?"), tr("You can change this later in Settings."));
      modes(true);
      return;
    }
    boolean cloud = Cloud.on();
    a.explained(tr("Settings"), tr("Models and keys"), tr("Writing down, answering and reading aloud is done by services on the internet. With your own keys you pay them directly; with an invite it runs through a cloud and its credits.") + "\n\n" + tr("The OpenRouter key is enough for everything. The others are optional: Soniox writes down while you talk, tells voices apart and translates at once; Vercel is for MAI; with Anthropic, Claude is paid from your credits there."));
    LinearLayout mode = a.group(null);
    a.entry(mode, tr("Access"), !Cloud.chosen() ? tr("Choose") : cloud ? tr("Cloud") : tr("Your own keys"), () -> a.open("mode"));
    if (!Cloud.chosen()) return;
    if (cloud || Cloud.signedIn()) a.entry(mode, tr("Cloud account"), Cloud.signedIn() ? Cloud.name() : tr("Not signed in"), () -> a.open("cloud"));
    a.models(a.group(tr("Models")));
    if (cloud) return;
    LinearLayout keys = a.group(tr("Keys"));
    String saved = tr("Saved"), none = tr("Not set");
    a.entry(keys, "OpenRouter", OpenRouter.hasKey(a) ? saved : none, () -> a.open("key"));
    a.entry(keys, "Soniox", TalkAccess.sonioxKey(a).isEmpty() ? none : saved, () -> a.open("soniox"));
    a.entry(keys, "Vercel", TalkAccess.vercelKey(a).isEmpty() ? none : saved, () -> a.open("vercel"));
    a.entry(keys, "Anthropic", Anthropic.hasKey(a) ? saved : none, () -> a.open("anthropic"));
  }

  /** Settings: the cloud or keys of your own. */
  void mode() {
    a.heading(tr("Back"), tr("Access"), null);
    modes(false);
  }

  private void modes(boolean onboarding) {
    boolean chosen = Cloud.chosen(), cloud = Cloud.on();
    LinearLayout one = choice(a.content, "☁️", tr("Cloud"), tr("With an invite. No keys to set up: everything runs through the server you were invited to, and counts against your credits."), chosen && cloud);
    one.setOnClickListener(v -> choose(Cloud.CLOUD, onboarding));
    LinearLayout two = choice(a.content, "🔑", tr("Your own keys"), tr("With your accounts at OpenRouter and, for the best translation, Soniox. The app talks to them directly, and you pay them."), chosen && !cloud);
    two.setOnClickListener(v -> choose(Cloud.KEYS, onboarding));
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
      if (Cloud.on() && !Cloud.signedIn()) signInPage();
      else a.goBack();
      return;
    }
    if (busy()) return;
    if (mode.equals(Cloud.CLOUD) && !Cloud.signedIn()) {
      // Own keys stay in use until somebody is signed in: turning back here changes nothing.
      if (onboarding) a.open("cloud1");
      else signInPage();
      return;
    }
    Cloud.mode(mode);
    if (onboarding) a.nextSetupPage();
    else if (!Cloud.on() && !OpenRouter.hasKey(a)) a.show("key"); // In place of the choice: back leads to Models and keys.
    else a.goBack();
  }

  /** In place of the choice, so that back leads to Models and keys. */
  private void signInPage() {
    forgetShown();
    a.show("cloud");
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
              a.keySaved();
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

  // ------------------------------------------------------------------ own Vercel key, for MAI

  void vercel() {
    boolean saved = !TalkAccess.vercelKey(a).isEmpty();
    a.heading(tr("Back"), tr("Your Vercel key"), tr("With it, Microsoft's MAI writes down while you talk, through your account at Vercel. In December 2026 that cost $0.54 an hour. MAI doesn't tell voices or languages apart: for translating, Soniox or ElevenLabs take over."));
    LinearLayout c = a.content;
    if (saved) {
      ui.add(c, ui.text(tr("✓  A key is saved on this phone, encrypted."), 14, Ui.TEAL), 16);
      TextView credit = result(c);
      a.connecting(null, credit, tr("Asking Vercel for your credit…"), false, () -> {
        double left = TalkAccess.vercelCredit(TalkAccess.vercelKey(a));
        MonthCard.vercelLeft(a, left);
        return credit(left);
      });
    }
    EditText input = ui.add(c, secret(saved ? tr("Paste a new key to replace it") : tr("Paste your key")), 16);
    TextView result = result(c);
    Button check = ui.button(tr("Check and save"), saved ? Ui.Kind.OUTLINE : Ui.Kind.PRIMARY, null);
    check.setOnClickListener(
        v -> {
          String key = input.getText().toString().trim();
          if (key.isEmpty()) a.toast(tr("Paste your key first"));
          else useVercel(key, check, result);
        });
    ui.add(c, check, 10);
    ui.add(c, ui.button(tr("Open Vercel's AI Gateway"), Ui.Kind.QUIET, v -> a.openUrl("https://vercel.com/d?to=%2F%5Bteam%5D%2F%7E%2Fai-gateway&title=Go+to+AI+Gateway")), 4);
    if (offered != null) {
      String key = offered;
      offered = null;
      new AlertDialog.Builder(a)
          .setTitle(tr("Use this Vercel key for MAI?"))
          .setMessage(tr("From the next recording on, what you say then goes to MAI through the Vercel account this key belongs to. Go on only if it is yours."))
          .setPositiveButton(tr("Use it"), (d, w) -> useVercel(key, check, result))
          .setNegativeButton(tr("Cancel"), null)
          .show();
    }
    if (!saved) return;
    Button remove = ui.button(tr("Remove key"), Ui.Kind.QUIET, v -> {
      new Vault(a).remove(TalkAccess.VERCEL_KEY);
      if (TalkAccess.prefs(a).getString(TalkAccess.SERVICE, "").equals(TalkAccess.MAI)) TalkAccess.prefs(a).edit().remove(TalkAccess.SERVICE).apply();
      MonthCard.forgetVercel(a);
      a.show("vercel");
    });
    remove.setTextColor(Ui.WARN);
    ui.add(c, remove, 18);
  }

  /** The key of a link that was opened, until its page asks about it. */
  private String offered;

  /** dictate-delegate://key/vercel#KEY; null when it's another link. */
  static String vercelKey(String link) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^[a-z-]+://key/vercel/?#([\\x21-\\x7e]+)$").matcher(link.trim());
    return m.matches() ? m.group(1) : null;
  }

  void offerVercel(String key) {
    offered = key;
  }

  /** Checked and saved; MAI writes from the next recording on, or takes over when it was chosen for that. */
  private void useVercel(String key, Button check, TextView result) {
    a.connecting(check, result, tr("Checking…"), false, () -> {
      double left = TalkAccess.vercelCredit(key);
      new Vault(a).put(TalkAccess.VERCEL_KEY, key);
      MonthCard.vercelLeft(a, left);
      a.main.post(() -> {
        if (a.isDestroyed()) return;
        boolean backup = a.keySaved().equals(TalkAccess.BACKUP);
        if (!backup) TalkAccess.prefs(a).edit().putString(TalkAccess.SERVICE, TalkAccess.MAI).apply();
        a.toast(Cloud.on() ? tr("Key saved. It counts once you use your own keys instead of the cloud.") : backup ? tr("Key saved") : tr("Key saved. MAI writes from the next recording on."));
        a.show("vercel");
      });
      return credit(left);
    });
  }

  private static String credit(double left) {
    java.text.NumberFormat f = java.text.NumberFormat.getCurrencyInstance();
    f.setCurrency(java.util.Currency.getInstance("USD"));
    return left > 0 ? tr("Credit left at Vercel: %1$s", f.format(left)) : tr("Your credit at Vercel is used up, so MAI doesn't write any more.");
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
                + (OpenRouter.savedKey(a) ? "\n\n" + tr("Your own keys stay saved on this phone: you can go back to them in Settings → Models and keys.") : "")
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
    rows.addView(ui.row(tr("Sign out"), tr("On this phone. Your history stays."), null, v -> signOut()));
    rows.addView(ui.divider());
    LinearLayout gone = ui.row(tr("Delete the account"), tr("With what's left of its credits"), null, v -> delete());
    ((TextView) ((LinearLayout) gone.getChildAt(0)).getChildAt(0)).setTextColor(Ui.WARN);
    rows.addView(gone);
    ui.add(c, ui.text(tr("The server passes on what you say and write, and keeps none of it. It keeps your name, your devices, and how many credits were used when and for what."), 13, Ui.MUTED), 12);
    if (account == null && failed.isEmpty()) load();
    failed = "";
  }

  static String hours(double h) {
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
      case "dictate" -> tr("Written down from the recording");
      case "refine" -> tr("Built-in assistant");
      case "voice" -> tr("Reading aloud");
      case "notes" -> tr("Helper and decisions");
      case "transcript" -> tr("Live text");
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

  /** In no picture, like the page it comes from: a dialog is a window of its own. */
  static AlertDialog unseen(AlertDialog.Builder b) {
    AlertDialog d = b.create();
    d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
    d.show();
    return d;
  }

  private void newDevice() {
    act(
        () -> {
          String link = Cloud.linkForDevice();
          a.main.post(() -> {
            if (a.isDestroyed() || !a.page.startsWith("cloud")) return; // Left meanwhile: the link isn't put over another page.
            TextView t = ui.text(link, 14, Ui.INK);
            t.setTextIsSelectable(true);
            t.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
            unseen(new AlertDialog.Builder(a)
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
                .setNegativeButton(tr("Close"), null));
          });
        });
  }

  private void password() {
    LinearLayout box = ui.vertical();
    box.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
    EditText old = ui.add(box, secret(tr("Password now")), 0), now = ui.add(box, secret(tr("New password, at least 8 characters")), 10);
    unseen(new AlertDialog.Builder(a)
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
        .setNegativeButton(tr("Cancel"), null));
  }

  /** Nothing changes over to another account or to other keys while something runs on them. */
  private boolean busy() {
    if (!ChatHub.get(a).working()) return false;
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
        .setMessage(tr("Your name, devices, usage and remaining credits are deleted on the server. It can't be undone. Your history on this phone stays.") + (keys ? "\n\n" + tr("The app then goes on with your own keys.") : ""))
        .setPositiveButton(tr("Delete"), (d, w) -> act(() -> {
          Cloud.deleteAccount();
          if (keys) Cloud.mode(Cloud.KEYS);
        }))
        .setNegativeButton(tr("Keep"), null)
        .show();
  }

  /** What leaves the phone, as it is set up now. */
  static String facts() {
    String here = tr("• Your history, words and templates stay on this phone.");
    String own =
        tr("• With your own keys nothing goes through a server of this app. To write down what you said, your recording goes straight to OpenRouter with your key, and on to the speech model's provider. If you have templates, the text goes the same way to Jev, a fast model that picks the template you named, with your template names. When you give it to the built-in assistant, it goes to the text model, with what you told Dictate & Delegate about you, your words, the template you named and what you attached.\n• With an assistant chosen, the text also goes to Jev when it ends with your send word, to tell whether you meant it.\n• While you record, the sound goes to the live service: Soniox with your key, MAI through Vercel with your key, or Inworld, ElevenLabs or MAI at pauses through OpenRouter. If the one you chose doesn't work, it goes to the one that takes over (Settings → Models and keys). While you translate, Soniox or ElevenLabs can write in place of Inworld or MAI, and while the phone's sound is on, in place of MAI at pauses. What is translated or read aloud goes through OpenRouter to the models that do it.\n• With your own Anthropic key, the built-in assistant goes straight to Anthropic instead.");
    String cloud =
        tr("• In cloud mode, what you record and give to the built-in assistant goes through the server you were invited to, and from there to the same providers. The server keeps no speech and no text, only your name, your devices, and how many credits were used when and for what.");
    return here
        + "\n"
        + (Cloud.on() ? cloud : own)
        + "\n"
        + tr("• If you connect an assistant, what you say to it goes to the address of its link: what you hand to it, with what you attached, and failure reports.")
        + "\n"
        + (BuildConfig.BETA ? tr("• About once a day the app asks the beta's server whether there is a newer version, also with your own keys.") : tr("• About once a day the app asks GitHub whether there is a newer version."))
        + " "
        + tr("The providers handle the data under their own policies.");
  }
}
