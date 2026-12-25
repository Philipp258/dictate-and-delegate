package app.driftdictation;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A live speech service in its own protocol: what is sent to it, and what its messages mean. One
 * object per connection. The same for own keys and the cloud, which only relays (Access says where
 * to and with what). No Android and no network in here.
 */
abstract class LiveSpeech {
  /** A finished piece of speech. voice "" when the service tells none apart; tr null when it didn't translate; times in ms of this connection's sound, -1 unknown. */
  record Line(String text, String lang, String voice, String tr, long startMs, long endMs) {}

  interface Out {
    /** Words still being recognised, whole each time ("" when there are none any more). */
    void partial(String text, String lang, String voice, String tr);

    void line(Line line);

    /** More of the translation of the last line this voice said. */
    void moreTranslation(String text, String voice);

    /** Asked to finish, there was nothing to finish. */
    void nothing();

    /** Every word up to here is in finished lines (ms of this connection's sound; -1: up to about now). */
    void done(long ms);

    /** The service said no, or had a problem; again: worth another try. */
    void problem(String code, String detail, boolean again);

    /** Cloud mode: credits left. */
    void credits(long left, boolean low);
  }

  static final int RATE = 16_000, BYTES_PER_MS = 32;

  /** What goes behind the address. */
  String query() {
    return "";
  }

  /** The first message on a new connection, null without one. */
  String hello() {
    return null;
  }

  /** Sound as this service takes it: a byte[] or a String message. */
  Object audio(byte[] pcm) {
    return pcm;
  }

  /** Asks it to finish the words it has heard. */
  abstract String finish();

  /** Keeps the connection open without sound, null if nothing is needed. */
  String keepAlive() {
    return null;
  }

  /** Nothing more comes: the last words, then it closes. */
  abstract String end();

  /** The service answered end(): everything is said. */
  boolean finished() {
    return false;
  }

  abstract void message(JSONObject m, Out out) throws JSONException;

  /** A message as it came: the cloud's own first (dd), then the service's. */
  final void message(String text, Out out) {
    try {
      JSONObject m = new JSONObject(text);
      switch (m.optString("dd")) {
        case "" -> message(m, out);
        case "error" -> out.problem(m.optString("code"), m.optString("message", m.optString("code")), again(m.optString("code")));
        case "credits" -> out.credits(m.optLong("left"), m.optBoolean("low"));
        default -> {
          /* From a newer cloud. */
        }
      }
    } catch (JSONException ex) {
      out.problem("not_understood", text.length() > 200 ? text.substring(0, 200) : text, true);
    }
  }

  /** Is a refusal with this code (the cloud's) worth trying again by itself? */
  static boolean again(String code) {
    return switch (code) {
      case "no_credit", "cloud_limit", "too_many_live", "signed_out", "not_allowed", "too_large", "provider_refused", "blocked", "bad_request" -> false;
      default -> true;
    };
  }

  // ------------------------------------------------------------------ Soniox

  /** Soniox stt-rt-v6: words, their language and voice, and their translation, in one stream. */
  /** Sent right behind end() by a service that needs asking twice, else null. */
  String endAgain() {
    return null;
  }

  static final class Soniox extends LiveSpeech {
    static final String MODEL = "stt-rt-v6";

    private final JSONObject config;

    private record Token(String text, String lang, String voice, boolean translation, long start, long end) {}

    /** Words that won't change any more, not in a line yet, in the order they came. */
    private final List<Token> fixed = new ArrayList<>();
    private boolean finished;

    /** mine, theirs: language codes; theirs null: listening, translated into mine; both null: only written down. */
    Soniox(String mine, String theirs, long silenceMs) {
      this(mine, theirs, List.of(), silenceMs);
    }

    Soniox(String mine, String theirs, List<String> hints, long silenceMs) {
      try {
        JSONArray h = new JSONArray();
        List<String> all = new ArrayList<>(hints);
        // Listening: nobody said what language comes, so it gets no hint.
        if (theirs != null) for (String l : new String[] {mine, theirs}) if (l != null && !all.contains(l)) all.add(l);
        for (String l : all) h.put(l);
        config =
            new JSONObject()
                .put("model", MODEL)
                .put("audio_format", "pcm_s16le")
                .put("sample_rate", RATE)
                .put("num_channels", 1)
                .put("enable_language_identification", true)
                .put("enable_endpoint_detection", true)
                .put("max_endpoint_delay_ms", Math.max(500, Math.min(3000, silenceMs)));
        if (h.length() > 0) config.put("language_hints", h);
        config.put("enable_speaker_diarization", true);
        if (mine != null && theirs == null) config.put("translation", new JSONObject().put("type", "one_way").put("target_language", mine));
        else if (mine != null && !mine.equals(theirs))
          config.put("translation", new JSONObject().put("type", "two_way").put("language_a", mine).put("language_b", theirs));
      } catch (JSONException ex) {
        throw new IllegalStateException(ex);
      }
    }

    @Override
    String hello() {
      return config.toString();
    }

    @Override
    String finish() {
      return "{\"type\":\"finalize\"}";
    }

    @Override
    String keepAlive() {
      return "{\"type\":\"keepalive\"}";
    }

    @Override
    String end() {
      return "";
    }

    @Override
    boolean finished() {
      return finished;
    }

    @Override
    void message(JSONObject m, Out out) {
      int error = m.optInt("error_code");
      if (error != 0) {
        String why = error + " " + m.optString("error_type") + ": " + m.optString("error_message");
        // Refused is refused; busy, a time limit or a fault of its own is worth another try.
        boolean again = error == 408 || error == 429 || error >= 500;
        out.problem(error == 402 ? "service_no_credit" : error == 401 || error == 403 ? "key_refused" : again ? "provider_down" : "provider_refused", why.trim(), again);
        return;
      }
      List<Token> open = new ArrayList<>();
      JSONArray tokens = m.optJSONArray("tokens");
      boolean ended = false;
      for (int i = 0; tokens != null && i < tokens.length(); i++) {
        JSONObject t = tokens.optJSONObject(i);
        if (t == null) continue;
        String text = t.optString("text");
        if (text.equals("<end>") || text.equals("<fin>")) {
          if (words(fixed, false).isBlank()) out.nothing();
          else flush(fixed, out);
          fixed.clear();
          ended = true;
          continue;
        }
        Token x = new Token(text, t.optString("language"), t.optString("speaker"), t.optString("translation_status").equals("translation"), t.optLong("start_ms", -1), t.optLong("end_ms", -1));
        if (!t.optBoolean("is_final")) open.add(x);
        else if (x.translation() && words(fixed, false).isBlank()) out.moreTranslation(text, x.voice());
        else fixed.add(x);
      }
      if (m.optBoolean("finished")) {
        if (!words(fixed, false).isBlank()) flush(fixed, out);
        fixed.clear();
        finished = ended = true;
      }
      if (!ended) early(out);
      // Nothing open: everything up to here is in lines, or was quiet.
      if (fixed.isEmpty() && open.isEmpty()) out.done(Math.max(0, m.optLong("final_audio_proc_ms")));
      List<Token> now = new ArrayList<>(fixed);
      now.addAll(open);
      List<List<Token>> runs = runs(now);
      List<Token> last = runs.isEmpty() ? now : runs.get(runs.size() - 1);
      // Several people in the words still open: all of the text, as the one who talks now.
      out.partial(words(now, false).trim(), language(last), voice(last), words(now, true).trim());
    }

    /** Someone else has taken over in the middle: what was said before is finished, without waiting for a pause. */
    private void early(Out out) {
      List<List<Token>> runs = runs(fixed);
      if (runs.size() < 2) return;
      List<Token> last = runs.get(runs.size() - 1);
      if (Words.real(words(last, false)) < 2) return;
      List<Token> before = new ArrayList<>();
      for (List<Token> r : runs.subList(0, runs.size() - 1)) before.addAll(r);
      flush(before, out);
      fixed.clear();
      fixed.addAll(last);
    }

    private static void flush(List<Token> tokens, Out out) {
      for (List<Token> r : runs(tokens)) {
        String text = words(r, false).trim(), tr = words(r, true).trim();
        if (text.isEmpty()) continue;
        long start = -1, end = -1;
        for (Token t : r) {
          if (t.translation()) continue;
          if (start < 0) start = t.start();
          if (t.end() >= 0) end = t.end();
        }
        out.line(new Line(text, language(r), voice(r), tr.isEmpty() ? null : tr, start, end));
      }
    }

    /**
     * The tokens cut where the voice changes. A single stray word of another voice stays where it
     * is (telling voices apart wavers), unless it's a reaction ("Sí").
     */
    private static List<List<Token>> runs(List<Token> tokens) {
      List<List<Token>> cut = new ArrayList<>();
      for (Token t : tokens) {
        List<Token> last = cut.isEmpty() ? null : cut.get(cut.size() - 1);
        if (last != null && last.get(0).voice().equals(t.voice())) last.add(t);
        else cut.add(new ArrayList<>(List.of(t)));
      }
      List<List<Token>> out = new ArrayList<>();
      for (List<Token> r : cut) {
        String text = words(r, false);
        List<Token> last = out.isEmpty() ? null : out.get(out.size() - 1);
        boolean stands = Words.real(text) >= 2 || Words.isReaction(text);
        if (last != null && (!stands || last.get(0).voice().equals(r.get(0).voice()))) last.addAll(r);
        else if (last != null && out.size() == 1 && Words.real(words(last, false)) < 2 && !Words.isReaction(words(last, false))) {
          // A stray first word belongs to what follows.
          last.addAll(r);
        } else out.add(new ArrayList<>(r));
      }
      return out;
    }

    private static String words(List<Token> tokens, boolean translation) {
      StringBuilder b = new StringBuilder();
      for (Token t : tokens) if (t.translation() == translation) b.append(t.text());
      return b.toString();
    }

    private static String language(List<Token> tokens) {
      return most(tokens, false);
    }

    private static String voice(List<Token> tokens) {
      return most(tokens, true);
    }

    /** The voice, or the language, of most of the spoken words. */
    private static String most(List<Token> tokens, boolean voice) {
      Map<String, Integer> n = new HashMap<>();
      String best = "";
      for (Token t : tokens) {
        String k = voice ? t.voice() : t.lang();
        if (t.translation() || k.isEmpty()) continue;
        n.merge(k, t.text().trim().length(), Integer::sum);
        if (best.isEmpty() || n.get(k) > n.get(best)) best = k;
      }
      return best;
    }
  }

  // ------------------------------------------------------------------ Scribe, over OpenRouter

  /**
   * ElevenLabs Scribe v3 live over OpenRouter: words and the language of each line; no voices, no
   * translation. Two people who follow quickly on each other come as one line (TalkText cuts it).
   */
  static final class Scribe extends LiveSpeech {
    static final String MODEL = "elevenlabs/scribe-v3-live";

    /** "" when each line's language is to be told. */
    private final String spoken;
    private boolean ending, finished;

    /**
     * spoken: the language to expect. Left to guess, it takes a hum for a word of any language, in that
     * language's script (Japanese in a test). Sentences in another language are still written in theirs.
     */
    Scribe(String spoken) {
      this.spoken = spoken;
    }

    @Override
    String query() {
      return "?model=" + MODEL + "&audio_format=pcm_16000&commit_strategy=vad&vad_silence_threshold_secs=0.5&include_language_detection=true" + (spoken.isEmpty() ? "" : "&language_code=" + spoken);
    }

    private static String chunk(byte[] pcm, boolean commit) {
      return "{\"message_type\":\"input_audio_chunk\",\"audio_base_64\":\"" + Base64.getEncoder().encodeToString(pcm) + "\",\"commit\":" + commit + ",\"sample_rate\":" + RATE + "}";
    }

    @Override
    Object audio(byte[] pcm) {
      return chunk(pcm, false);
    }

    /** With quiet before it: asked with under 0.3 s of sound since its last line, it refuses and the open sentence never comes. */
    @Override
    String finish() {
      return chunk(new byte[500 * BYTES_PER_MS], true);
    }

    @Override
    String keepAlive() {
      return chunk(new byte[100 * BYTES_PER_MS], false);
    }

    @Override
    String end() {
      ending = true;
      return finish();
    }

    @Override
    String endAgain() {
      return finish();
    }

    @Override
    boolean finished() {
      return finished;
    }

    @Override
    void message(JSONObject m, Out out) {
      String type = m.optString("message_type"), text = m.optString("text").trim();
      switch (type) {
        case "partial_transcript" -> out.partial(text, "", "", "");
        case "committed_transcript_with_timestamps" -> {
          if (text.isEmpty()) out.nothing();
          else out.line(new Line(text, !spoken.isEmpty() || m.isNull("language_code") ? "" : m.optString("language_code"), "", null, -1, -1));
          out.done(-1);
          out.partial("", "", "", "");
          // Lines may still wait behind this one; asked twice, an empty one comes after the last.
          if (ending && text.isEmpty()) finished = true;
        }
        case "session_started", "committed_transcript", "warning" -> {
          /* The one with the language says the same. */
        }
        default -> {
          Object e = m.opt("error");
          if (e == null && !type.contains("error") && !type.contains("exceeded")) return;
          JSONObject o = e instanceof JSONObject j ? j : null;
          int status = o == null ? 0 : o.optInt("code");
          String why = (type + " " + (o == null ? String.valueOf(e) : status + " " + o.optString("message"))).trim();
          boolean key = type.equals("auth_error") || status == 401 || status == 403, credit = type.equals("quota_exceeded") || status == 402;
          boolean refused = key || credit || status == 400 || status == 404 || type.equals("unaccepted_terms") || type.equals("input_error");
          out.problem(key ? "key_refused" : credit ? "service_no_credit" : refused ? "provider_refused" : "provider_down", why, !refused);
        }
      }
    }
  }
}
