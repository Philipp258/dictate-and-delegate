package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.function.Supplier;
import org.json.JSONObject;

/**
 * What the translator (and the live transcript without an AssemblyAI key) connects to: Soniox or Scribe, with own
 * keys or through the cloud, and the text models behind it.
 */
final class TalkAccess {
  private TalkAccess() {}

  /** The Vault entry with the user's own Soniox key. */
  static final String SONIOX_KEY = "sonioxKey";
  /** Setting: which live service; "" chooses by itself. */
  static final String SERVICE = "talkService", AUTO = "", SONIOX = "soniox", SCRIBE = "scribe";

  static String sonioxKey(Context c) {
    try {
      String k = new Vault(c).get(SONIOX_KEY);
      return k == null ? "" : k.trim();
    } catch (Exception ex) {
      android.util.Log.w("Talk", "the Soniox key can't be read", ex);
      return "";
    }
  }

  /** Is Soniox the one used now? By itself: always in the cloud, else with a key for it. */
  static boolean soniox(Context c) {
    String s = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(SERVICE, AUTO);
    if (s.equals(SCRIBE)) return false;
    return s.equals(SONIOX) || Cloud.on() || !sonioxKey(c).isEmpty();
  }

  /** Why nothing can listen, "" when something can. */
  static String missing(Context c) {
    if (Cloud.on()) return Cloud.signedIn() ? "" : Cloud.words("signed_out", "");
    if (soniox(c)) return sonioxKey(c).isEmpty() ? tr("Soniox is chosen, but there is no key for it. Add it in Settings → Cloud or own keys.") : "";
    return OpenRouter.hasKey(c) ? "" : tr("Add a key for OpenRouter or Soniox first, or use the cloud (Settings → Cloud or own keys).");
  }

  /** Text models are there: translating Scribe's lines, notes, reading aloud. */
  static boolean text(Context c) {
    return OpenRouter.ready(c);
  }

  /** kind: what it's for in the cloud's usage list; speech: made anew for each connection. */
  static SpeechLine.Service service(Context context, boolean soniox, String kind, Supplier<LiveSpeech> speech) {
    Context c = context.getApplicationContext();
    boolean cloud = Cloud.on();
    return new SpeechLine.Service() {
      public LiveSpeech speech() {
        return speech.get();
      }

      public String url() {
        String query = soniox ? "" : LiveSpeech.Scribe.query();
        if (cloud) return Cloud.live(soniox ? "soniox" : "openrouter", query);
        return soniox ? BuildConfig.SONIOX_URL : BuildConfig.SCRIBE_URL + query;
      }

      public Map<String, String> headers() throws IOException {
        if (cloud) return Cloud.headers(kind);
        String key;
        try {
          key = soniox ? sonioxKey(c) : new Vault(c).get(OpenRouter.KEY);
        } catch (Exception ex) {
          throw new IOException(ex);
        }
        return Map.of("Authorization", "Bearer " + key);
      }
    };
  }

  static TalkText.Models models(Context context) {
    if (!text(context)) return null;
    OpenRouter translate = new OpenRouter(context, "translate"), notes = new OpenRouter(context, "notes");
    return new TalkText.Models() {
      public JSONObject chat(JSONObject body, String kind) throws Exception {
        return (kind.equals("notes") ? notes : translate).once(body, 12_000);
      }

      public JSONObject decide(JSONObject body) throws Exception {
        return notes.decide(body, 6000);
      }

      public boolean pointless(Exception ex) {
        return ex instanceof OpenRouter.KeyRefused || ex instanceof Cloud.Refused r && Cloud.fatal(r.code);
      }
    };
  }

  /** Does Soniox take this key? Asked before it's saved. */
  static void checkSoniox(String key) throws IOException {
    int status =
        NetLog.request(
            "soniox key",
            "GET",
            "https://api.soniox.com/v1/models",
            net -> {
              HttpURLConnection c = (HttpURLConnection) new URL("https://api.soniox.com/v1/models").openConnection();
              try {
                c.setConnectTimeout(15_000);
                c.setReadTimeout(15_000);
                c.setRequestProperty("Authorization", "Bearer " + key);
                int s = c.getResponseCode();
                net.status(s);
                return s;
              } catch (IOException ex) {
                throw new IOException(tr("Soniox can't be reached. Check your internet connection, then try again."), ex);
              } finally {
                c.disconnect();
              }
            });
    if (status == 401 || status == 403) throw new IOException(tr("This key isn't valid. Check that you copied all of it."));
    if (status >= 300) throw new IOException(tr("Soniox answered with an error (HTTP %1$d). Try again in a moment.", status));
  }

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }
}
