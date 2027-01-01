package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.json.JSONObject;

/**
 * What a recording's live text comes from: Soniox, Inworld, ElevenLabs Scribe or MAI (live, or in pieces at
 * each pause), with own keys or through the cloud, which one takes over when the chosen one doesn't work, and the text models that
 * translate beside it.
 */
final class TalkAccess {
  private TalkAccess() {}

  /** The Vault entry with the user's own Soniox key. */
  static final String SONIOX_KEY = "sonioxKey";
  /** The Vault entry with the user's own key for Vercel's AI Gateway, which MAI runs over. */
  static final String VERCEL_KEY = "vercelKey";
  /** Setting: which live service; "" chooses by itself. */
  static final String SERVICE = "talkService", AUTO = "", SONIOX = "soniox", SCRIBE = "scribe", MAI = "mai", INWORLD = "inworld", PIECES = "pieces";
  /**
   * Setting: which ones take over when that one doesn't work, in which order: "scribe,-inworld". A "-" is
   * switched off. What isn't named comes after them, in the order below, switched on.
   */
  static final String BACKUP = "talkBackup";

  /** key: the Vault entry it runs with; tells: it tells languages apart, which translating needs; cloud: the cloud has it too; hour: about what an hour costs, in dollars, at the list prices of December 2026. */
  record Live(String title, String key, boolean tells, boolean cloud, String hour) {}

  /** The live services, in the order they are offered and take over; MAI last, as it costs the most. */
  static final Map<String, Live> SERVICES = new LinkedHashMap<>();

  static {
    SERVICES.put(SONIOX, new Live("Soniox", SONIOX_KEY, true, true, "0.15"));
    SERVICES.put(INWORLD, new Live("Inworld", OpenRouter.KEY, false, false, "0.10"));
    SERVICES.put(SCRIBE, new Live("ElevenLabs Scribe", OpenRouter.KEY, true, true, "0.22"));
    // Not a live service: a request at each pause (Pieces). Each holds the sound before it too, so an hour of speech is more than an hour of sound.
    SERVICES.put(PIECES, new Live("MAI at pauses", OpenRouter.KEY, false, false, "0.30"));
    SERVICES.put(MAI, new Live("MAI", VERCEL_KEY, false, false, "0.54"));
  }

  static String sonioxKey(Context c) {
    return key(c, SONIOX_KEY);
  }

  static String vercelKey(Context c) {
    return key(c, VERCEL_KEY);
  }

  private static String key(Context c, String name) {
    try {
      String k = new Vault(c).get(name);
      return k == null ? "" : k.trim();
    } catch (Exception ex) {
      android.util.Log.w("Talk", name + " can't be read", ex);
      return "";
    }
  }

  /**
   * The one used now. By itself: Soniox in the cloud or with a key for it, else Scribe. The others only
   * when chosen and with an own key; those that don't tell languages leave translating to one that does.
   */
  static String which(Context c, boolean translating) {
    String chosen = prefs(c).getString(SERVICE, AUTO);
    Live s = SERVICES.get(chosen);
    if (s != null && (s.cloud || !Cloud.on()) && (s.tells || !translating)) return chosen;
    return Cloud.on() || !sonioxKey(c).isEmpty() ? SONIOX : SCRIBE;
  }

  /** One in the order, and whether it takes over. */
  record Step(String service, boolean on) {}

  /** The setting, complete. */
  static List<Step> order(String setting) {
    Map<String, Boolean> on = new LinkedHashMap<>();
    for (String t : setting.split(",")) {
      String id = t.startsWith("-") ? t.substring(1) : t;
      if (SERVICES.containsKey(id)) on.putIfAbsent(id, t.equals(id));
    }
    for (String id : SERVICES.keySet()) on.putIfAbsent(id, true);
    return new ArrayList<>(on.entrySet().stream().map(e -> new Step(e.getKey(), e.getValue())).toList());
  }

  static List<Step> order(Context c) {
    return order(prefs(c).getString(BACKUP, AUTO));
  }

  static String setting(List<Step> order) {
    return String.join(",", order.stream().map(s -> (s.on ? "" : "-") + s.service).toList());
  }

  private static void save(Context c, List<Step> order) {
    prefs(c).edit().putString(BACKUP, setting(order)).apply();
  }

  /** Takes over from now on, or not. */
  static void turn(Context c, String service, boolean on) {
    List<Step> all = order(c);
    all.replaceAll(s -> s.service.equals(service) ? new Step(service, on) : s);
    save(c, all);
  }

  /** The ones that can take over, as the page shows them: not the chosen one, and only with a key. */
  static List<Step> shown(Context c) {
    String main = which(c, false);
    return order(c).stream().filter(s -> !s.service.equals(main) && hasKey(c, s.service)).toList();
  }

  /** Tried before the one that is above it on the page. */
  static void up(Context c, String service) {
    List<Step> all = order(c), shown = shown(c);
    for (int i = 1; i < shown.size(); i++)
      if (shown.get(i).service.equals(service)) {
        all.remove(shown.get(i));
        all.add(all.indexOf(shown.get(i - 1)), shown.get(i));
        save(c, all);
      }
  }

  /** The ones that take over when the chosen one doesn't work, in their order: all with a key that aren't switched off. Not in the cloud: it's all one account. */
  static List<String> backups(Context c, boolean translating) {
    if (Cloud.on()) return List.of();
    String main = which(c, translating);
    return order(c).stream().filter(s -> s.on && !s.service.equals(main) && hasKey(c, s.service) && (SERVICES.get(s.service).tells || !translating)).map(Step::service).toList();
  }

  static boolean hasKey(Context c, String service) {
    return !key(c, SERVICES.get(service).key).isEmpty();
  }

  /** Whose key it runs with. */
  static String whose(String service) {
    String key = SERVICES.get(service).key;
    return key.equals(SONIOX_KEY) ? "Soniox" : key.equals(VERCEL_KEY) ? "Vercel" : "OpenRouter";
  }

  static String title(String service) {
    return service.equals(PIECES) ? tr("MAI at pauses") : SERVICES.get(service).title;
  }

  /** The chosen one leaves a recording in which other voices are expected (the phone's sound) to one that tells them apart. In pieces a line can hold half a minute of a conversation. */
  static boolean leavesVoices(Context c) {
    return which(c, false).equals(PIECES);
  }

  /** A service, and through what it runs. */
  static String name(Context c, String s) {
    return title(s) + " · " + (Cloud.on() ? tr("cloud") : s.equals(MAI) ? tr("your Vercel key") : tr("your key"));
  }

  /** Why nothing can listen, "" when something can. */
  static String missing(Context c) {
    if (Cloud.on()) return Cloud.signedIn() ? "" : Cloud.words("signed_out", "");
    String s = which(c, false);
    if (s.equals(MAI)) return vercelKey(c).isEmpty() ? tr("MAI is chosen, but there is no key for Vercel. Add it in Settings → Models and keys.") : "";
    if (s.equals(SONIOX)) return sonioxKey(c).isEmpty() ? tr("Soniox is chosen, but there is no key for it. Add it in Settings → Models and keys.") : "";
    if (OpenRouter.hasKey(c)) return "";
    return !sonioxKey(c).isEmpty() ? tr("%1$s is chosen, but there is no key for OpenRouter. Add it in Settings → Models and keys.", title(s)) : tr("Add a key for OpenRouter or Soniox first, or use the cloud (Settings → Models and keys).");
  }

  /** Text models are there: translating, the built-in assistant, reading aloud. */
  static boolean text(Context c) {
    return OpenRouter.ready(c);
  }

  /** The chosen service and those that take over, for a recording. */
  static Takeover takeover(Context context, BooleanSupplier translating) {
    Context c = context.getApplicationContext();
    return new Takeover(
        t -> {
          List<String> all = new ArrayList<>(List.of(which(c, t)));
          all.addAll(backups(c, t));
          return all;
        },
        translating,
        s -> SERVICES.get(s).key);
  }

  /** kind: what it's for in the cloud's usage list; who: which service a connection goes to; speech: made anew for each connection, for that service; used: what it costs, told as it goes. */
  static SpeechLine.Service service(Context context, String kind, Takeover who, Function<String, LiveSpeech> speech, BiConsumer<String, BigDecimal> used) {
    Context c = context.getApplicationContext();
    return new SpeechLine.Service() {
      private LiveSpeech now;
      private boolean cloud = Cloud.on();

      public LiveSpeech speech() {
        if (cloud != Cloud.on()) {
          cloud = !cloud;
          who.fresh(); // It has other services and other keys.
        }
        return now = speech.apply(who.next());
      }

      @Override
      public void fresh() {
        who.fresh();
      }

      @Override
      public boolean instead(String code, String detail, boolean refusal, int tries) {
        return who.instead(code, detail, refusal, tries);
      }

      @Override
      public void used(String service, BigDecimal dollars) {
        used.accept(service, dollars);
      }

      public String url() {
        String query = now.query(), s = now.service();
        if (s.equals(PIECES)) return ""; // Its opener makes the requests (ChatHub).
        if (Cloud.on()) return Cloud.live(s.equals(SONIOX) ? "soniox" : "openrouter", query);
        return s.equals(SONIOX) ? BuildConfig.SONIOX_URL : (s.equals(MAI) ? BuildConfig.MAI_URL : BuildConfig.SCRIBE_URL) + query;
      }

      public Map<String, String> headers() throws IOException {
        if (Cloud.on()) return Cloud.headers(kind);
        String s = now.service();
        if (s.equals(PIECES)) return Map.of();
        try {
          return Map.of("Authorization", "Bearer " + new Vault(c).get(SERVICES.get(s).key).trim());
        } catch (Exception ex) {
          throw new IOException(ex);
        }
      }
    };
  }

  /** cost: told what each request cost, null when that wasn't said. */
  static TalkText.Models models(Context context, Consumer<BigDecimal> cost) {
    if (!text(context)) return null;
    OpenRouter translate = new OpenRouter(context, "translate");
    return new TalkText.Models() {
      public JSONObject chat(JSONObject body, String kind) throws Exception {
        JSONObject r = translate.once(body, 12_000);
        cost.accept(OpenRouter.cost(r));
        return r;
      }

      public boolean pointless(Exception ex) {
        return ex instanceof OpenRouter.KeyRefused || ex instanceof Cloud.Refused r && Cloud.fatal(r.code);
      }
    };
  }

  /** Does Soniox take this key? Asked before it's saved. */
  static void checkSoniox(String key) throws IOException {
    ask("soniox key", "Soniox", "https://api.soniox.com/v1/models", key);
  }

  /** The credit left at Vercel in dollars; throws in words when it doesn't take this key or doesn't answer. */
  static double vercelCredit(String key) throws IOException {
    String answer = ask("vercel credit", "Vercel", BuildConfig.MAI_URL.replaceFirst("^ws", "http").replaceFirst("(//[^/]+)/.*", "$1") + "/v1/credits", key);
    double left;
    try {
      left = new JSONObject(answer).optDouble("balance");
    } catch (org.json.JSONException ex) {
      left = Double.NaN;
    }
    if (Double.isNaN(left)) throw new IOException(tr("%1$s gave an answer the app doesn't understand.", "Vercel"));
    return left;
  }

  private static String ask(String what, String name, String url, String key) throws IOException {
    String[] body = {""};
    int status =
        NetLog.request(
            what,
            "GET",
            url,
            net -> {
              HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
              try {
                c.setConnectTimeout(15_000);
                c.setReadTimeout(15_000);
                c.setRequestProperty("Authorization", "Bearer " + key);
                int s = c.getResponseCode();
                net.status(s);
                if (s < 300) body[0] = new String(c.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                return s;
              } catch (IOException ex) {
                throw new IOException(tr("%1$s can't be reached. Check your internet connection, then try again.", name), ex);
              } finally {
                c.disconnect();
              }
            });
    if (status == 401 || status == 403) throw new IOException(tr("This key isn't valid. Check that you copied all of it."));
    if (status >= 300) throw new IOException(tr("%1$s answered with an error (HTTP %2$d). Try again in a moment.", name, status));
    return body[0];
  }

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }
}
