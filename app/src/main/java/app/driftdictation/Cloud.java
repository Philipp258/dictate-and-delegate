package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Cloud mode: the app works through a server with an account instead of the user's own keys. The
 * server adds its key to a request, passes it on and counts it in credits. This is the account
 * (sign up, sign in, what's left) and where requests go.
 * With own keys nothing here is contacted.
 */
final class Cloud {
  private Cloud() {}

  /** Settings: "keys" or "cloud" ("" not chosen yet), the server's host, and who is signed in. */
  static final String MODE = "accessMode", KEYS = "keys", CLOUD = "cloud", HOST = "cloudHost", NAME = "cloudName";
  /** The Vault entry with this device's sign-in. */
  static final String TOKEN = "cloudToken";

  private static volatile Context app;
  private static volatile String token;

  /** What the server last said is left, in credits; -1 unknown. */
  static volatile long left = -1;

  static volatile boolean low;

  /** How long that lasts translating, as the server reckons; -1 unknown. */
  static volatile double hoursLeft = -1;

  /** Told when the account, the mode or the credits changed (any thread). */
  static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

  static void init(Context context) {
    app = context.getApplicationContext();
  }

  private static SharedPreferences prefs() {
    return app.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  /** Requests go through the cloud. */
  static boolean on() {
    return app != null && CLOUD.equals(prefs().getString(MODE, ""));
  }

  /** Somebody set up before there was a choice has their own keys. */
  static boolean chosen() {
    return app != null && (!prefs().getString(MODE, "").isEmpty() || prefs().getBoolean("onboarded", false));
  }

  static String token() {
    String t = token;
    if (t != null) return t;
    if (app == null) return "";
    try {
      return token = new Vault(app).get(TOKEN);
    } catch (Exception ex) {
      android.util.Log.w("Cloud", "the sign-in can't be read", ex);
      return "";
    }
  }

  static boolean signedIn() {
    return !token().isEmpty() && !host().isEmpty();
  }

  static String name() {
    return prefs().getString(NAME, "");
  }

  /** The server: the one signed in to, else the build's own ("" without one). */
  static String host() {
    String h = app == null ? "" : prefs().getString(HOST, "");
    return h.isEmpty() ? BuildConfig.CLOUD_HOST : h;
  }

  private static boolean local(String host) {
    return host.matches("(127\\.0\\.0\\.1|localhost)(:\\d+)?");
  }

  /** scheme "http" or "ws"; without encryption only to this phone itself (a test server). */
  static String url(String host, String path, String scheme) {
    return scheme + (local(host) ? "" : "s") + "://" + host + path;
  }

  static String openRouter() {
    return url(host(), "/v1/openrouter", "http");
  }

  static boolean mine(String url) {
    return on() && url.startsWith(openRouter() + "/");
  }

  /** service: "soniox" or "openrouter" (with its query). */
  static String live(String service, String query) {
    return url(host(), "/v1/live/" + service + query, "ws");
  }

  static Map<String, String> headers(String kind) {
    return Map.of("Authorization", "Bearer " + token(), "X-DD-Kind", kind);
  }

  // ------------------------------------------------------------------ what it says

  /** The server refused; its message says what to do. */
  static final class Refused extends IOException {
    final String code;

    Refused(String code, String said) {
      super(words(code, said));
      this.code = code;
    }
  }

  /** The code in an error answer of the cloud itself; "" for anything else (a service's own codes are numbers). */
  static String codeOf(String body) {
    try {
      JSONObject e = new JSONObject(body).optJSONObject("error");
      return e != null && e.opt("code") instanceof String s ? s : "";
    } catch (Exception ex) {
      return "";
    }
  }

  /** In a request: these don't go away by trying again. */
  static boolean fatal(String code) {
    return switch (code) {
      case "", "busy", "provider_down", "provider_refused", "idle", "cloud_error" -> false;
      default -> true;
    };
  }

  static String words(String code, String said) {
    return switch (code) {
      case "invite_invalid" -> tr("This invite code isn't known. Check that you copied all of it.");
      case "invite_used" -> tr("This invite code was used already. Sign in with your name and password, or ask for a new code.");
      case "name_taken" -> tr("This name is taken. Choose another one.");
      case "login_wrong" -> tr("That didn't fit. Check the name and the password, or ask for a new link.");
      case "too_many_tries" -> tr("Too many tries. Wait a few minutes, then try again.");
      case "signed_out" -> tr("This phone is signed out of the cloud. Sign in again in Settings → Services and keys.");
      case "blocked" -> tr("This account is blocked. Ask whoever invited you.");
      case "no_credit" -> tr("You don't have enough credits left for this. Ask whoever invited you for more, or use your own keys (Settings → Services and keys).");
      case "cloud_limit" -> tr("The cloud's limit for today is reached. Try again tomorrow; with your own keys it works now (Settings → Services and keys).");
      case "too_many_live" -> tr("Your account is already listening somewhere else. End that conversation, then try again.");
      case "not_allowed" -> tr("The cloud doesn't offer this (%1$s).", said);
      case "too_large" -> tr("This is too large for the cloud.");
      case "busy" -> tr("The cloud is busy. Try again in a moment.");
      case "provider_down" -> tr("The service behind the cloud doesn't answer right now.");
      case "provider_refused" -> tr("The service behind the cloud had a problem.");
      case "idle" -> tr("Nobody spoke for a while.");
      default -> said == null || said.isEmpty() ? tr("The cloud had a problem (%1$s).", code) : tr("The cloud had a problem (%1$s).", said);
    };
  }

  /** What a live connection or an account answer said is left. */
  static void heard(long credits, boolean isLow) {
    left = credits;
    low = isLow;
    changed();
  }

  private static void changed() {
    for (Runnable r : LISTENERS) r.run();
  }

  // ------------------------------------------------------------------ the account

  /** A request to the server's account part; body null: none; sign-in null: without one. Never on the main thread. */
  static JSONObject call(String method, String host, String path, JSONObject body, String signIn) throws IOException {
    if (host.isEmpty()) throw new IOException(tr("The cloud's address is missing. Open the link you were sent."));
    String url = url(host, path, "http");
    return NetLog.request(
        "cloud " + path.replaceAll("[?].*|/\\d+$", ""),
        method,
        url,
        net -> {
          HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
          try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(20_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            if (signIn != null) c.setRequestProperty("Authorization", "Bearer " + signIn);
            if (body != null) {
              byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
              c.setRequestProperty("Content-Type", "application/json");
              c.setDoOutput(true);
              c.setFixedLengthStreamingMode(b.length);
              try (OutputStream out = c.getOutputStream()) {
                out.write(b);
              }
            }
            int status = c.getResponseCode();
            net.status(status);
            String text = "";
            try (InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream()) {
              if (in != null) text = new String(in.readNBytes(1_000_000), StandardCharsets.UTF_8);
            }
            if (status >= 200 && status < 300)
              try {
                return new JSONObject(text);
              } catch (JSONException ex) {
                throw new IOException(tr("There is no cloud for this app at %1$s.", host), ex);
              }
            net.body(text);
            String code = codeOf(text);
            if (code.isEmpty()) throw new IOException(tr("There is no cloud for this app at %1$s.", host) + " (HTTP " + status + ")");
            throw new Refused(code, new JSONObject(text).getJSONObject("error").optString("message"));
          } catch (JSONException ex) {
            throw new IOException(ex);
          } catch (Refused | java.io.InterruptedIOException ex) {
            if (ex instanceof Refused r) throw r;
            throw new IOException(tr("The cloud can't be reached. Check your internet connection, then try again."), ex);
          } catch (java.net.UnknownHostException | java.net.SocketException | javax.net.ssl.SSLException ex) {
            throw new IOException(tr("The cloud can't be reached. Check your internet connection, then try again."), ex);
          } finally {
            c.disconnect();
          }
        });
  }

  private static JSONObject call(String method, String path, JSONObject body) throws IOException {
    if (token().isEmpty()) throw new Refused("signed_out", "");
    return call(method, host(), path, body, token());
  }

  private static JSONObject json(String... pairs) {
    try {
      JSONObject o = new JSONObject();
      for (int i = 0; i < pairs.length; i += 2) o.put(pairs[i], pairs[i + 1]);
      return o;
    } catch (JSONException ex) {
      throw new IllegalStateException(ex);
    }
  }

  static String device() {
    return android.os.Build.MODEL == null ? "Android" : android.os.Build.MODEL;
  }

  static void signUp(String host, String invite, String name, String password) throws Exception {
    signedIn(host, call("POST", host, "/v1/signup", json("invite", invite.trim(), "name", name.trim(), "password", password, "device", device()), null));
  }

  static void signIn(String host, String name, String password) throws Exception {
    signedIn(host, call("POST", host, "/v1/login", json("name", name.trim(), "password", password, "device", device()), null));
  }

  /** With the one-time code another device of the account made. */
  static void signInWith(String host, String code) throws Exception {
    signedIn(host, call("POST", host, "/v1/link", json("code", code.trim(), "device", device()), null));
  }

  /** The sign-in first, then the mode: no request goes out half set up. */
  private static void signedIn(String host, JSONObject answer) throws Exception {
    String t = answer.optString("token");
    if (t.isEmpty()) throw new IOException(tr("There is no cloud for this app at %1$s.", host));
    JSONObject a = answer.optJSONObject("account");
    String before = token(), at = host();
    // Signed out in between: no server ever gets the other one's sign-in.
    token = "";
    new Vault(app).remove(TOKEN);
    prefs().edit().putString(HOST, host).putString(NAME, a == null ? "" : a.optString("name")).commit();
    new Vault(app).put(TOKEN, t);
    token = t;
    prefs().edit().putString(MODE, CLOUD).commit();
    if (a != null) credits(a);
    changed();
    if (!before.isEmpty() && !before.equals(t)) endSignIn(at, before);
  }

  private static void credits(JSONObject account) {
    JSONObject c = account.optJSONObject("credits");
    if (c == null || !c.has("left")) return;
    left = Math.max(0, (long) Math.floor(c.optDouble("left")));
    low = left < 50;
    hoursLeft = account.optDouble("hoursLeft", -1);
  }

  /** {name, credits: {left, granted}, usage: {today, month}, hoursLeft}. */
  static JSONObject account() throws IOException {
    JSONObject a = call("GET", "/v1/account", null);
    prefs().edit().putString(NAME, a.optString("name")).apply();
    credits(a);
    changed();
    return a;
  }

  static JSONObject usage(int days) throws IOException {
    return call("GET", "/v1/account/usage?days=" + days, null);
  }

  static JSONObject devices() throws IOException {
    return call("GET", "/v1/account/devices", null);
  }

  static void removeDevice(long id) throws IOException {
    call("DELETE", "/v1/account/devices/" + id, null);
  }

  /** A link that signs one more device in, once. */
  static String linkForDevice() throws IOException {
    return url(host(), "/signin#" + call("POST", "/v1/account/link", json()).optString("code"), "http");
  }

  static void password(String old, String now) throws IOException {
    call("POST", "/v1/account/password", json("old", old, "password", now));
  }

  /** Signs this phone out; what the server said when its side couldn't be ended, else "". */
  static String signOut() {
    String problem = "";
    try {
      call("POST", "/v1/account/logout", json());
    } catch (IOException ex) {
      if (!(ex instanceof Refused r && r.code.equals("signed_out"))) problem = String.valueOf(ex.getMessage());
    }
    forget();
    return problem;
  }

  /** Tells the server that this sign-in is over; nothing to do when it can't be told. */
  static void endSignIn(String host, String was) {
    try {
      call("POST", host, "/v1/account/logout", json(), was);
    } catch (IOException ignored) {
      /* It can be ended from another device. */
    }
  }

  static void deleteAccount() throws IOException {
    call("DELETE", "/v1/account", null);
    forget();
  }

  /** The sign-in is gone from this phone; the mode stays, so nothing changes over to own keys by itself. */
  static void forget() {
    if (app == null) return;
    new Vault(app).remove(TOKEN);
    token = "";
    left = -1;
    low = false;
    hoursLeft = -1;
    prefs().edit().remove(NAME).apply();
    changed();
  }

  static void mode(String mode) {
    prefs().edit().putString(MODE, mode).commit();
    changed();
  }

  // ------------------------------------------------------------------ links

  /** An invite or a sign-in link; one of invite and code is "". */
  record Link(String host, String invite, String code) {
    private static final Pattern HOST = Pattern.compile("(?i)[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:\\d{1,5})?");

    /** dictate-delegate://cloud?host=…&invite=… (or code=…), or https://host/join#… (signin#…); null: something else. */
    static Link parse(String text) {
      String t = text == null ? "" : text.trim();
      try {
        URI u = URI.create(t);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (scheme.startsWith("http")) {
          String f = u.getFragment() == null ? "" : u.getFragment();
          boolean join = "/join".equals(u.getPath());
          if (f.isEmpty() || !join && !"/signin".equals(u.getPath()) || !safe(scheme, u.getAuthority())) return null;
          return new Link(u.getAuthority(), join ? f : "", join ? "" : f);
        }
        if (!scheme.startsWith("dictate-delegate") || !"cloud".equals(u.getAuthority())) return null;
        Map<String, String> q = new LinkedHashMap<>();
        for (String part : String.valueOf(u.getRawQuery()).split("&")) {
          int eq = part.indexOf('=');
          if (eq > 0) q.put(part.substring(0, eq), java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8"));
        }
        String host = q.getOrDefault("host", ""), invite = q.getOrDefault("invite", ""), code = q.getOrDefault("code", "");
        if (!HOST.matcher(host).matches() || invite.isEmpty() == code.isEmpty()) return null;
        return new Link(host.toLowerCase(java.util.Locale.ROOT), invite, code);
      } catch (IllegalArgumentException | java.io.UnsupportedEncodingException ex) {
        return null;
      }
    }

    private static boolean safe(String scheme, String host) {
      if (host == null) return false;
      Matcher m = HOST.matcher(host);
      return m.matches() && (scheme.equals("https") || local(host));
    }
  }
}
