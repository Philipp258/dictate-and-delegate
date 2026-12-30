package app.driftdictation;

import java.math.BigDecimal;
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

    /** Every word up to here is in finished lines (ms of this connection's sound). */
    void done(long ms);

    /** The service said no, or had a problem; again: worth another try. */
    void problem(String code, String detail, boolean again);

    /** Cloud mode: credits left. */
    void credits(long left, boolean low);
  }

  static final int RATE = 16_000, BYTES_PER_MS = 32;
  /** Words arrive at least SHOWN_AFTER_MS after they were said. Silence in the last NEWS_MS may still turn out to be a word. */
  static final int SHOWN_AFTER_MS = 700, NEWS_MS = 1000;
  /** Sound from before a break is sent at once: a service hears it faster than it was said, MAI about five times as fast. */
  private static final int CATCHES_UP = 3;

  private final java.util.function.LongSupplier clock;
  /** ms of this connection's sound: surely at the service, and about heard by it. */
  private long there, heard, heardAt;

  LiveSpeech() {
    this(() -> System.nanoTime() / 1_000_000);
  }

  LiveSpeech(java.util.function.LongSupplier clock) {
    this.clock = clock;
    heardAt = clock.getAsLong();
  }

  /** So much of the sound is surely at the service: on a stalled connection less than was sent. */
  final synchronized void arrived(long ms) {
    hears();
    there = Math.max(there, ms);
  }

  /** About how much of the sound it has heard by now. */
  private synchronized long hears() {
    long now = clock.getAsLong();
    heard = Math.min(there, heard + (now - heardAt) * CATCHES_UP);
    heardAt = now;
    return heard;
  }

  /** For a service that gives no times: roughly where in the sound the words arriving now end. late: ms from a word being said to its text arriving. Rather too early than too late: too early repeats a word after a break, too late loses it. */
  final synchronized long upTo(int late) {
    return Math.max(0, hears() - late);
  }

  /** Which service it is (TalkAccess's names). */
  abstract String service();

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

  /** Asks it to finish the words it has heard; null: it only does at its end, so it is ended and a new connection goes on. */
  abstract String finish();

  /** Whether words may still come that aren't in a line yet. False only when the service wouldn't answer finish(). */
  boolean open() {
    return true;
  }

  /** What this service means by not taking a connection (HTTP status and body), null when it is what everybody means. */
  String refused(int status, String body) {
    return null;
  }

  /** Keeps the connection open without sound, null if nothing is needed. */
  Object keepAlive() {
    return null;
  }

  /** ms of silence that keepAlive() sends and the service counts in its word times. */
  int quietMs() {
    return 0;
  }

  /**
   * About what this connection has cost so far, in dollars, at the service's list price of December
   * 2026: none of them says it by itself. ms of sound sent (quiet that keeps it open too), and since it opened.
   */
  abstract BigDecimal price(long sentMs, long openMs);

  private static BigDecimal dollars(double d) {
    return BigDecimal.valueOf(d).setScale(8, java.math.RoundingMode.HALF_UP);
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
    /** Text that came back for good, which is billed beside the sound. */
    private volatile int texts;

    /** mine, theirs: language codes; theirs null: listening, translated into mine; both null: only written down. */
    Soniox(String mine, String theirs, long silenceMs) {
      this(mine, theirs, List.of(), silenceMs, true);
    }

    /** hints: languages to expect; speech in another one is still written down in that one. voices: tell them apart. */
    Soniox(String mine, String theirs, List<String> hints, long silenceMs, boolean voices) {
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
        config.put("enable_speaker_diarization", voices);
        if (mine != null && theirs == null) config.put("translation", new JSONObject().put("type", "one_way").put("target_language", mine));
        else if (mine != null && !mine.equals(theirs))
          config.put("translation", new JSONObject().put("type", "two_way").put("language_a", mine).put("language_b", theirs));
      } catch (JSONException ex) {
        throw new IllegalStateException(ex);
      }
    }

    @Override
    String service() {
      return TalkAccess.SONIOX;
    }

    @Override
    String hello() {
      return config.toString();
    }

    /** $2 a million for the sound (8.35 tokens a second of the longer of sound and connection), $4 for the text; checked against its usage log. */
    @Override
    BigDecimal price(long sentMs, long openMs) {
      return dollars(Math.max(sentMs, openMs) / 1000.0 * 8.35 * 2e-6 + (60 + texts * 1.5) * 4e-6);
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
        if (t.optBoolean("is_final")) texts++;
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
    /** Scribe finishes a line after half a second of quiet; the rest is travel time. */
    private static final int ENDS_MS = 700;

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
    String service() {
      return TalkAccess.SCRIBE;
    }

    @Override
    String query() {
      return "?model=" + MODEL + "&audio_format=pcm_16000&commit_strategy=vad&vad_silence_threshold_secs=0.5&include_language_detection=true" + (spoken.isEmpty() ? "" : "&language_code=" + spoken);
    }

    /** $0.22 an hour, by the time it is open. */
    @Override
    BigDecimal price(long sentMs, long openMs) {
      return dollars((openMs / 1000.0 + 1) * 0.22 / 3600);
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
          out.done(upTo(ENDS_MS));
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

  // ------------------------------------------------------------------ Inworld, over OpenRouter

  /** Inworld STT 1.5 live over OpenRouter: words with their times; no languages, no voices, no translation. */
  static final class Inworld extends LiveSpeech {
    static final String MODEL = "inworld/inworld-stt-1.5-realtime";
    /** Status codes of gRPC, which Inworld's own errors carry. EXHAUSTED: no credit, or too many requests; only its message says which. */
    private static final int INVALID = 3, NOT_FOUND = 5, DENIED = 7, UNKNOWN_KEY = 16, EXHAUSTED = 8;

    private final String spoken;
    private boolean finished;

    /** The characters a hint may have: with any other one the whole connection is refused. */
    private static final java.util.regex.Pattern TAKES = java.util.regex.Pattern.compile("[\\p{L}\\p{M}\\p{N} .,'():!?;-]+");

    private final JSONArray hints = new JSONArray();
    /** Someone began to talk, and the line isn't there yet. */
    private volatile boolean talking;

    /** spoken: the language to lean to; others are still written in theirs. hints: words to expect. */
    Inworld(String spoken, List<String> hints) {
      this.spoken = spoken;
      for (String w : hints) if (TAKES.matcher(w).matches()) this.hints.put(w);
    }

    @Override
    String service() {
      return TalkAccess.INWORLD;
    }

    @Override
    String query() {
      return "?model=" + MODEL;
    }

    @Override
    String hello() {
      return "{\"transcribeConfig\":{\"audioEncoding\":\"LINEAR16\",\"sampleRateHertz\":" + RATE + ",\"numberOfChannels\":1,\"language\":\"" + spoken + "\",\"includeWordTimestamps\":true,\"prompts\":" + hints + "}}";
    }

    /** $0.10 an hour of sound. */
    @Override
    BigDecimal price(long sentMs, long openMs) {
      return dollars(sentMs / 1000.0 * 0.1 / 3600);
    }

    @Override
    String audio(byte[] pcm) {
      return "{\"audioChunk\":{\"content\":\"" + Base64.getEncoder().encodeToString(pcm) + "\"}}";
    }

    @Override
    String finish() {
      return "{\"endTurn\":{}}";
    }

    /** It says when someone begins to talk, and answers endTurn only from then until the line. */
    @Override
    boolean open() {
      return talking;
    }

    @Override
    String keepAlive() {
      return audio(new byte[quietMs() * BYTES_PER_MS]);
    }

    @Override
    int quietMs() {
      return 100;
    }

    @Override
    String end() {
      return "{\"closeStream\":{}}";
    }

    @Override
    boolean finished() {
      return finished;
    }

    @Override
    void message(JSONObject m, Out out) {
      if (m.has("error")) {
        problem(m.opt("error"), out);
        return;
      }
      JSONObject result = m.optJSONObject("result"), heard = result == null ? null : result.optJSONObject("transcription");
      // How much it wrote down comes last, after every word.
      if (result != null && result.optJSONObject("usage") != null) finished = true;
      if (result != null && result.optJSONObject("speechStarted") != null) talking = true;
      if (heard == null) return;
      String text = heard.optString("transcript").trim();
      talking = !heard.optBoolean("isFinal");
      if (!heard.optBoolean("isFinal")) {
        out.partial(text, "", "", null);
        return;
      }
      JSONArray times = heard.optJSONArray("wordTimestamps");
      boolean timed = times != null && times.length() > 0;
      long start = timed ? times.optJSONObject(0).optLong("startTimeMs", -1) : -1, end = timed ? times.optJSONObject(times.length() - 1).optLong("endTimeMs", -1) : -1;
      if (text.isEmpty()) out.nothing();
      else out.line(new Line(text, "", "", null, start, end));
      if (end < 0) out.done(upTo(NEWS_MS));
      out.partial("", "", "", null);
    }

    /** OpenRouter's own errors carry HTTP's numbers, Inworld's those of gRPC. */
    private static void problem(Object e, Out out) {
      JSONObject o = e instanceof JSONObject j ? j : null;
      int code = o == null ? 0 : o.optInt("code");
      String why = o == null ? String.valueOf(e) : (code + " " + o.optString("message")).trim();
      boolean key = List.of(401, 403, DENIED, UNKNOWN_KEY).contains(code);
      boolean credit = code == 402 || code == EXHAUSTED && java.util.regex.Pattern.compile("credit|balance|budget", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(why).find();
      boolean refused = key || credit || List.of(400, 404, INVALID, NOT_FOUND).contains(code);
      out.problem(key ? "key_refused" : credit ? "service_no_credit" : refused ? "provider_refused" : "provider_down", why, !refused);
    }
  }

  // ------------------------------------------------------------------ MAI, over Vercel

  /**
   * Microsoft's MAI-Transcribe-2 live over Vercel's AI Gateway: only words, no languages, no voices,
   * no times. One text grows from the first word to the last: its end still changes (partial), what
   * comes as delta stays, two to three seconds after it was said. Lines are cut out of it here, at
   * the ends of sentences and at pauses.
   */
  static final class Mai extends LiveSpeech {
    static final String MODEL = "microsoft/mai-transcribe-2-streaming";
    /** Its account has no credit left; it wants a payment method first. */
    static final String NO_CREDIT = "vercel_no_credit", UNVERIFIED = "vercel_unverified", BUDGET = "vercel_budget";
    private static final java.util.regex.Pattern SENTENCE = java.util.regex.Pattern.compile("[.!?…。？！][\"'”“’»«)]*(?=\\s|$)");

    /** Words that stay, not in a line yet; the item's words in lines before them, in characters. */
    private final StringBuilder fixed = new StringBuilder();
    private int before;
    /** How long the text was when, in ms of the sound: tells roughly when a line ended. */
    private final java.util.ArrayDeque<long[]> grew = new java.util.ArrayDeque<>();
    private int empty;
    private boolean finished;
    /** Asked for its last words: they come as one line, and nothing looks finished before. */
    private volatile boolean last;

    Mai() {}

    Mai(java.util.function.LongSupplier clock) {
      super(clock);
    }

    @Override
    String service() {
      return TalkAccess.MAI;
    }

    @Override
    String query() {
      return "?ai-model-id=" + MODEL;
    }

    @Override
    String hello() {
      return "{\"type\":\"transcription-stream.start\",\"inputAudioFormat\":{\"type\":\"audio/pcm\",\"rate\":" + RATE + "}}";
    }

    /** $0.54 an hour of sound; measured once: 30.1 s were billed as that. */
    @Override
    BigDecimal price(long sentMs, long openMs) {
      return dollars(sentMs / 1000.0 * 0.54 / 3600);
    }

    @Override
    String finish() {
      last = true;
      return null;
    }

    @Override
    Object keepAlive() {
      return new byte[100 * BYTES_PER_MS];
    }

    @Override
    String end() {
      return "{\"type\":\"transcription-stream.audio-done\"}";
    }

    @Override
    boolean finished() {
      return finished;
    }

    @Override
    String refused(int status, String body) {
      if (status == 402) return body.contains("quota_for_entity_exceeded") ? BUDGET : NO_CREDIT;
      if (status == 403 && body.contains("verification_required")) return UNVERIFIED;
      return null;
    }

    @Override
    void message(JSONObject m, Out out) {
      switch (m.optString("type")) {
        case "transcript-delta" -> fixed.append(m.optString("delta"));
        case "transcript-partial" -> {
          String tail = m.optString("text");
          long at = upTo(SHOWN_AFTER_MS);
          int length = before + fixed.length() + tail.stripTrailing().length();
          if (grew.isEmpty() || length > grew.peekLast()[0]) grew.addLast(new long[] {length, at});
          if (last) {
            if (!(fixed + tail).isBlank()) out.partial((fixed + tail).trim(), "", "", null);
            return;
          }
          empty = tail.isBlank() ? empty + 1 : 0;
          sentences(tail, out);
          // Quiet, and what was said has no full stop: it is a line all the same.
          if (empty >= 2) cut(fixed.length(), out);
          if (fixed.toString().isBlank() && tail.isBlank()) out.done(upTo(NEWS_MS));
          out.partial((fixed + tail).trim(), "", "", null);
        }
        case "transcript-final" -> {
          // Everything once more: a piece that had not come by itself is taken from here.
          String all = m.optString("text");
          int have = before + fixed.length();
          if (all.length() > have && (fixed.length() == 0 || all.startsWith(fixed.toString(), before))) fixed.append(all, have, all.length());
          cut(fixed.length(), out);
          before = 0;
          grew.clear();
          out.partial("", "", "", null);
        }
        case "finish" -> {
          cut(fixed.length(), out);
          finished = true;
        }
        case "error" -> problem(m.opt("error"), out);
        default -> {
          /* stream-start and what may come new. */
        }
      }
    }

    /** What it says in the middle: about credit by its words, as no kind is documented for it. */
    private void problem(Object e, Out out) {
      JSONObject o = e instanceof JSONObject j ? j : new JSONObject();
      String type = o.optString("type", o.optString("name")), why = (type + " " + (e instanceof JSONObject ? o.optString("message") : String.valueOf(e))).trim();
      String low = why.toLowerCase(java.util.Locale.ROOT);
      String code =
          low.contains("quota_for_entity_exceeded") ? BUDGET
              : low.contains("verification_required") ? UNVERIFIED
              : low.contains("credit") && !low.contains("credential") || low.contains("insufficient") && low.contains("fund") || low.contains("payment required") ? NO_CREDIT
              : type.equals("authentication_error") || type.equals("forbidden") ? "key_refused"
              : type.equals("invalid_request_error") || type.equals("model_not_found") ? "provider_refused"
              : "provider_down";
      out.problem(code, why, code.equals("provider_down"));
    }

    private void sentences(String tail, Out out) {
      int end = 0;
      java.util.regex.Matcher s = SENTENCE.matcher(fixed);
      while (s.find()) if (s.end() < fixed.length() || tail.isEmpty() || Character.isWhitespace(tail.charAt(0))) end = s.end();
      if (end > 0) cut(end, out);
    }

    /** The first characters of what stays are a line. */
    private void cut(int length, Out out) {
      String text = fixed.substring(0, length), line = text.trim();
      fixed.delete(0, length);
      int words = before + text.length();
      while (words > before && !Character.isLetterOrDigit(text.charAt(words - before - 1))) words--; // Its full stop comes later.
      before += length;
      long end = -1;
      while (!grew.isEmpty() && end < 0) if (grew.peekFirst()[0] >= words) end = grew.peekFirst()[1];
        else grew.removeFirst();
      if (!line.isEmpty()) out.line(new Line(line, "", "", null, -1, end >= 0 ? end : upTo(NEWS_MS)));
    }
  }
}
