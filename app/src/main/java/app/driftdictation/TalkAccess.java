package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONObject;

/**
 * What a recording's live text comes from: Soniox, ElevenLabs Scribe or MAI, with own keys or through the
 * cloud, and the text models that translate beside it.
 */
final class TalkAccess {
  private TalkAccess() {}

  /** The Vault entry with the user's own Soniox key. */
  static final String SONIOX_KEY = "sonioxKey";
  /** The Vault entry with the user's own key for Vercel's AI Gateway, which MAI runs over. */
  static final String VERCEL_KEY = "vercelKey";
  /** Setting: which live service; "" chooses by itself. */
  static final String SERVICE = "talkService", AUTO = "", SONIOX = "soniox", SCRIBE = "scribe", MAI = "mai";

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
   * The one used now. By itself: Soniox in the cloud or with a key for it, else Scribe. MAI only when
   * it was chosen and with an own key; it doesn't tell languages, so translating needs another one.
   */
  static String which(Context c, boolean translating) {
    String s = prefs(c).getString(SERVICE, AUTO);
    if (s.equals(MAI) && !Cloud.on()) {
      if (!translating) return MAI;
      return sonioxKey(c).isEmpty() ? SCRIBE : SONIOX;
    }
    if (s.equals(SCRIBE)) return SCRIBE;
    return s.equals(SONIOX) || Cloud.on() || !sonioxKey(c).isEmpty() ? SONIOX : SCRIBE;
  }

  static String title(String service) {
    return service.equals(MAI) ? "MAI" : service.equals(SONIOX) ? "Soniox" : "ElevenLabs Scribe";
  }

  /** Which one writes down now, and through what. */
  static String name(Context c, boolean translating) {
    String s = which(c, translating);
    return title(s) + " · " + (Cloud.on() ? tr("cloud") : s.equals(MAI) ? tr("your Vercel key") : tr("your key"));
  }

  /** Why nothing can listen, "" when something can. */
  static String missing(Context c) {
    if (Cloud.on()) return Cloud.signedIn() ? "" : Cloud.words("signed_out", "");
    String s = which(c, false);
    if (s.equals(MAI)) return vercelKey(c).isEmpty() ? tr("MAI is chosen, but there is no key for Vercel. Add it in Settings → Services and keys.") : "";
    if (s.equals(SONIOX)) return sonioxKey(c).isEmpty() ? tr("Soniox is chosen, but there is no key for it. Add it in Settings → Services and keys.") : "";
    return OpenRouter.hasKey(c) ? "" : tr("Add a key for OpenRouter or Soniox first, or use the cloud (Settings → Services and keys).");
  }

  /** Text models are there: translating, the built-in assistant, reading aloud. */
  static boolean text(Context c) {
    return OpenRouter.ready(c);
  }

  /** kind: what it's for in the cloud's usage list; speech: made anew for each connection, and says which service that one goes to; used: what own keys pay, told as it goes. */
  static SpeechLine.Service service(Context context, String kind, Supplier<LiveSpeech> speech, BiConsumer<String, BigDecimal> used) {
    Context c = context.getApplicationContext();
    return new SpeechLine.Service() {
      private LiveSpeech now;

      public LiveSpeech speech() {
        return now = speech.get();
      }

      @Override
      public void used(String service, BigDecimal dollars) {
        if (!Cloud.on()) used.accept(service, dollars); // The cloud counts credits itself.
      }

      public String url() {
        String query = now.query(), s = now.service();
        if (Cloud.on()) return Cloud.live(s.equals(SONIOX) ? "soniox" : "openrouter", query);
        return s.equals(SONIOX) ? BuildConfig.SONIOX_URL : (s.equals(MAI) ? BuildConfig.MAI_URL : BuildConfig.SCRIBE_URL) + query;
      }

      public Map<String, String> headers() throws IOException {
        if (Cloud.on()) return Cloud.headers(kind);
        String s = now.service();
        try {
          return Map.of("Authorization", "Bearer " + new Vault(c).get(s.equals(SONIOX) ? SONIOX_KEY : s.equals(MAI) ? VERCEL_KEY : OpenRouter.KEY).trim());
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
