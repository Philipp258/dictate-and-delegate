package app.driftdictation;

import android.content.Context;
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import org.json.*;

/**
 * The fake OpenRouter (scripts/fakes/fake_openrouter.py; scripts/device-test.sh starts it and
 * forwards it with adb reverse). Tests queue the transcripts, Jev's answers and Refine's replies
 * they expect, and read back what the app sent.
 */
final class TestServer {
  /** What the fake reports per call as usage.cost; notes show exactly these. */
  static final BigDecimal SPEECH = new BigDecimal("0.001"),
      JEV = new BigDecimal("0.00002"),
      TEXT = new BigDecimal("0.0003");

  /** The fake accepts any key except "bad". */
  static final String KEY = "sk-or-v1-fake", BAD_KEY = "bad";

  /** The fake's control API lives next to /api/v1. */
  private static String root() {
    return BuildConfig.OPENROUTER_URL.replaceFirst("/api/v1/?$", "");
  }

  static void reset() throws Exception {
    post("/test/reset", new JSONObject());
  }

  /** Saves the fake key, as setup does after checking it. */
  static void useKey(Context context) throws Exception {
    new Vault(context).put(OpenRouter.KEY, KEY);
  }

  static void removeKey(Context context) {
    new Vault(context).remove(OpenRouter.KEY);
  }

  /** Queues transcripts; null queues an error that isn't tried again (HTTP 400). */
  static void transcripts(String... texts) throws Exception {
    post("/test/script", new JSONObject().put("transcribe", answers(texts)));
  }

  /** Queues one answer of Jev: the template it names ("none"). */
  static void decide(String template) throws Exception {
    script("decide", new JSONObject().put("template", template));
  }

  /**
   * Queues Jev's hands-free answers, one per check at a pause: "over", "question", "request"
   * (sent), "end", "unfinished" or "more" (listens on). Without one the fake says "over".
   */
  static void turns(String... choices) throws Exception {
    for (String c : choices) script("decide", new JSONObject().put("turn", c));
  }

  /** Queues text-model replies; null queues an error that isn't tried again (HTTP 400). */
  static void replies(String... texts) throws Exception {
    post("/test/script", new JSONObject().put("text", answers(texts)));
  }

  /** Queues one error answer of the given kind ("transcribe", "decide", "text"): "credits" is a 402. */
  static void error(String kind, String error) throws Exception {
    script(kind, new JSONObject().put("error", error));
  }

  /** Queues one answer as the fake takes it, e.g. {"text": "…", "cost": null} for no usage.cost. */
  static void script(String kind, JSONObject item) throws Exception {
    post("/test/script", new JSONObject().put(kind, new JSONArray().put(item)));
  }

  /** The requests the fake received since the last reset, oldest first: {"kind", "body"}. */
  static JSONArray requests() throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(root() + "/test/requests").openConnection();
    try (InputStream in = c.getInputStream()) {
      return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8))
          .getJSONArray("requests");
    } finally {
      c.disconnect();
    }
  }

  private static JSONArray answers(String... texts) throws JSONException {
    JSONArray list = new JSONArray();
    for (String t : texts)
      // A failure that isn't tried again (400): a provider error (5xx) is "busy" since 3.8.0 and
      // would take the next queued answers on its retries.
      list.put(t == null ? new JSONObject().put("error", "invalid") : new JSONObject().put("text", t));
    return list;
  }

  private static void post(String path, JSONObject body) throws Exception {
    postTo(root(), path, body);
  }

  /** The fake streaming speech server (scripts/fakes/fake_streaming.py): its control API. */
  private static String liveRoot() {
    return BuildConfig.ASSEMBLYAI_URL.replaceFirst("^ws", "http").replaceFirst("/v3/ws/?$", "");
  }

  /** Queues what live transcription hears, a text per stretch of speech; null drops the connection then. */
  static void liveTexts(String... texts) throws Exception {
    JSONArray a = new JSONArray();
    for (String t : texts) a.put(t == null ? new JSONObject().put("drop", true) : t);
    postTo(liveRoot(), "/test/script", new JSONObject().put("texts", a));
  }

  static void liveReset() throws Exception {
    postTo(liveRoot(), "/test/reset", new JSONObject());
  }

  /** What the fake streaming server saw: connections ("open", with its path), "force", "final", "closed". */
  static JSONArray liveLog() throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(liveRoot() + "/test/log").openConnection();
    try (InputStream in = c.getInputStream()) {
      return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getJSONArray("log");
    } finally {
      c.disconnect();
    }
  }

  private static void postTo(String root, String path, JSONObject body) throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(root + path).openConnection();
    try {
      byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json");
      try (OutputStream out = c.getOutputStream()) {
        out.write(payload);
      }
      if (c.getResponseCode() >= 300)
        throw new IOException(path + " → HTTP " + c.getResponseCode() + " (is the fake running?)");
    } finally {
      c.disconnect();
    }
  }
}
