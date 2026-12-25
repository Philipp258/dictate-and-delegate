package app.driftdictation;

import android.content.Context;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Jev, TypeSafe's decision model through OpenRouter (POST /api/alpha/decisions). After a
 * dictation it answers one question, only when there are saved templates: which one the dictation
 * names, for a Refine the user taps. It never decides where a dictation goes or that Refine starts:
 * the user does, on the panel. In hands-free calls it says whether a turn is done. Jev never sees
 * question names, so the instructions and criteria carry all the meaning; scripts/qa/jev-check.py
 * checks them on labelled examples and reads them from this file.
 */
final class Jev {
  static final String MODEL = "~typesafe/jev-latest", NAME = "Jev";

  /** Slower than this and nothing is decided; the buttons still work. */
  static final int TIMEOUT_MS = 3000;

  static final String NONE = "none";

  static final String TEMPLATE =
      "Which of the speaker's saved templates does the dictation ask to use? The speaker names"
          + " it, for example \"use my apartment application\".";
  static final String TEMPLATE_NONE = "The dictation doesn't ask for any of the saved templates.";
  static final String TEMPLATE_OPTION = "The speaker asks to use their saved template \"%s\".";

  /** What Jev answered: the template the dictation names ("" for none), and the cost. */
  record Answers(String template, BigDecimal cost) {}

  /** The request: the dictation as state, and the template question over the template names. */
  static JSONObject body(String dictation, List<String> templates) throws Exception {
    JSONObject questions = new JSONObject();
    JSONObject options = new JSONObject().put(NONE, TEMPLATE_NONE);
    for (String name : templates)
      if (!name.equalsIgnoreCase(NONE)) options.put(name, String.format(Locale.ROOT, TEMPLATE_OPTION, name));
    if (options.length() > 1)
      questions.put(
          "template",
          new JSONObject().put("type", "choice").put("instructions", TEMPLATE).put("criteria", options));
    return new JSONObject()
        .put("model", MODEL)
        .put("state", new JSONObject().put("dictation", dictation))
        .put("questions", questions);
  }

  /** Reads the answer; anything missing or unreadable counts as no template. */
  static Answers parse(JSONObject response, List<String> templates) {
    JSONObject answers = response.optJSONObject("answers");
    if (answers == null) answers = new JSONObject();
    String template = "";
    JSONObject t = answers.optJSONObject("template");
    if (t != null)
      for (String name : templates)
        if (name.equals(t.optString("choice"))) template = name;
    return new Answers(template, OpenRouter.cost(response));
  }

  /** For Activity: the template it named, "" for none. */
  static String detail(Answers a) {
    return a.template();
  }

  // ------------------------------------------------------------------ the send word: is the turn done?

  /**
   * What Jev hears about the end of what you said: the send-word candidate at the very end (as
   * heard: "or" may be "over"; "" none), the silence before it and the quiet since (null: not known).
   */
  record Ending(String candidate, Double pauseBeforeMs, Double quietAfterMs) {
    static final Ending NONE = new Ending("", null, null);
  }

  /**
   * Jev's answer: where you are (over, question, request, end, unfinished, more), how sure it is that
   * the turn is done and that you want to end, and what asking cost (null unknown).
   */
  record Verdict(String choice, double send, double end, BigDecimal cost) {}

  /** At this probability a send word counts as one. */
  static final double SEND_AT = 0.6;

  /**
   * The hands-free question: where the speaker is at a pause, one choice with its reason. The send
   * word is judged from its context, not by rules on its spelling or punctuation, which change with
   * the speech model. The examples are made up, so a test set from real calls
   * (macos/scripts/qa/turn-eval.js) measures how this generalizes.
   */
  static final String TURN =
      "The speaker talks to their AI assistant on a hands-free phone call. This is everything"
          + " they've said in this turn so far, and they just paused. Which describes where they are?";

  /** The same, when the last word may be a send word: what's known about it. */
  static final String TURN_WITH_WORD =
      TURN
          + " They send a turn by saying a send word (\"send_words\") as the very last word; the speech model may"
          + " write it oddly (\"or\", \"Ova\", any punctuation). \"send_word_at_end\" is that last word,"
          + " \"pause_before_ms\" the silence before it and \"quiet_after_ms\" the silence since (null: unknown).";

  /** The choices, in this order: the first ones mean the turn is done. */
  static final String[] TURN_CHOICES = {"over", "question", "request", "end", "unfinished", "more"};

  static String turnCriterion(String choice, List<String> sendWords, List<String> endWords) {
    return switch (choice) {
      case "over" ->
          "Ends with a cue that this turn is finished and can go: " + quoted(sendWords, "\"over\"")
              + " (also mis-heard, like \"…ship it on Monday, or.\" or \"…still there, Ova?\"), \"send it\", \"go ahead\","
              + " \"that's it\", \"that's all\". The speaker says it on purpose to send, so it counts even when what"
              + " came before rambles or trails off (\"Well, over.\"). Said twice or more (\"Over. Over.\") it's"
              + " emphasis: they're surely done.";
      case "question" -> "Has fully asked a question and is now waiting for the answer.";
      case "request" -> "Has said a complete request, instruction or statement and is clearly finished with it.";
      case "end" ->
          "Wants to end the whole call: " + quoted(endWords, "\"end the call\"") + ", \"hang up\", \"bye\", \"talk later\".";
      case "unfinished" ->
          "Stopped in the middle of a sentence or thought: the last sentence is cut off. Also when its last"
              + " word looks like a send word but belongs to an unfinished phrase whose next words are missing"
              + " (\"…then we hand over\", \"…we have authority over\", \"…I keep saying over\", \"…do it today or\").";
      default ->
          "Is still thinking aloud, listing, or has announced more to come (\"and also\", \"first\","
              + " \"wait\", \"let me think\").";
    };
  }

  /**
   * Asked as well, in the same request, when the last word is only how the send word may be misheard
   * ("or"): "…did it work? Or" is a finished question, so the turn question alone says done, and it
   * went out although the speaker had only broken off.
   */
  static final String LAST_WORD =
      "The speaker sends what they've said by saying a send word (\"send_words\") as the very last word."
          + " The speech model wrote \"send_word_at_end\" there instead, which may be the send word"
          + " misheard or a word they really said. Which is it?";

  static final String[] LAST_WORD_CHOICES = {"send_word", "own_word"};

  static String lastWordCriterion(String choice) {
    return choice.equals("send_word")
        ? "The send word, misheard: what comes before is complete without it, and the word makes no sense as a"
            + " part of it or as the start of something more (\"…ship it on Monday, ober.\", \"…still there, Ova?\")."
        : "Their own word: it belongs to the sentence, or starts another part that they broke off"
            + " (\"…did it work? Or\", \"…today or\", \"…they made us an offer\"). Also when it could be either.";
  }

  /** At this probability a word that only sounds like the send word counts as it. */
  static final double LAST_WORD_AT = 0.7;

  /** The most a verdict says for sending below that: under SEND_AT. */
  static final double NOT_SENT = 0.5;

  private static String quoted(List<String> words, String fallback) {
    StringBuilder s = new StringBuilder();
    for (String w : words) if (!w.isBlank()) s.append(s.length() == 0 ? "" : ", ").append('"').append(w.trim()).append('"');
    return s.length() == 0 ? fallback : s.toString();
  }

  /** The end of what was said is enough to judge it, and keeps the request small. */
  static final int SAID_CHARS = 1500;

  static JSONObject turnBody(String said, List<String> sendWords, List<String> endWords) throws Exception {
    return turnBody(said, sendWords, endWords, Ending.NONE);
  }

  /** ending: the send-word candidate at the very end and the pauses around it (Ending.NONE: none). */
  static JSONObject turnBody(String said, List<String> sendWords, List<String> endWords, Ending ending) throws Exception {
    JSONObject criteria = new JSONObject();
    for (String c : TURN_CHOICES) criteria.put(c, turnCriterion(c, sendWords, endWords));
    String text = said.length() > SAID_CHARS ? "…" + said.substring(said.length() - SAID_CHARS) : said;
    JSONObject state = new JSONObject().put("said", text);
    boolean word = ending != null && !ending.candidate().isEmpty();
    // The send-word fields go in only when there is a candidate. Sent empty, they made Jev pick
    // "over" for turns without a send word (4 of 6 such pauses in the test set were sent).
    if (word) {
      org.json.JSONArray words = new org.json.JSONArray();
      for (String w : sendWords == null || sendWords.isEmpty() ? List.of("over") : sendWords) words.put(w);
      state.put("send_words", words)
          .put("send_word_at_end", ending.candidate())
          .put("pause_before_ms", ending.pauseBeforeMs() == null ? JSONObject.NULL : (Object) Math.round(ending.pauseBeforeMs()))
          .put("quiet_after_ms", ending.quietAfterMs() == null ? JSONObject.NULL : (Object) Math.round(ending.quietAfterMs()));
    }
    JSONObject questions =
        new JSONObject()
            .put("turn", new JSONObject().put("type", "choice").put("instructions", word ? TURN_WITH_WORD : TURN).put("criteria", criteria));
    if (word && misheard(said, sendWords)) {
      JSONObject which = new JSONObject();
      for (String c : LAST_WORD_CHOICES) which.put(c, lastWordCriterion(c));
      questions.put("last_word", new JSONObject().put("type", "choice").put("instructions", LAST_WORD).put("criteria", which));
    }
    return new JSONObject().put("model", MODEL).put("state", state).put("questions", questions);
  }

  /** What was said doesn't end with a send word as such, only with what one may be misheard as. */
  static boolean misheard(String said, List<String> sendWords) {
    List<String> words = sendWords == null || sendWords.isEmpty() ? List.of("over") : sendWords;
    return SendWord.endsWith(said, words) == null && SendWord.endsWith(said, SendWord.sendCandidates(words)) != null;
  }

  /** turnVerdict for a turn that ends in a misheard send word: done only if that's what it was. */
  static Verdict misheardVerdict(JSONObject response) {
    Verdict v = turnVerdict(response);
    JSONObject last = response.optJSONObject("answers").optJSONObject("last_word"); // turnVerdict threw without answers
    double send = 0;
    if (last != null) {
      JSONObject p = last.optJSONObject("probabilities");
      if (p != null) send = p.optDouble("send_word", 0);
      else if (last.optString("choice").equals("send_word")) send = last.optDouble("confidence", 1);
    }
    if (send >= LAST_WORD_AT) return new Verdict(v.choice(), Math.min(v.send(), send), v.end(), v.cost());
    // "own word": the sentence broke off or goes on, whatever the turn question made of it.
    boolean more = v.choice().equals("more") || v.choice().equals("end");
    // Whatever the numbers: never enough to send (SEND_AT is lower than LAST_WORD_AT).
    return new Verdict(more ? v.choice() : "unfinished", Math.min(NOT_SENT, Math.min(v.send(), send)), v.end(), v.cost());
  }

  /**
   * Jev's answer: its choice, the probability the turn is done (over, question and request
   * together) and that the call should end.
   */
  static Verdict turnVerdict(JSONObject response) {
    JSONObject answers = response.optJSONObject("answers");
    JSONObject turn = answers == null ? null : answers.optJSONObject("turn");
    if (turn == null) throw new IllegalStateException("Jev gave no answer");
    JSONObject p = turn.optJSONObject("probabilities");
    String choice = turn.optString("choice");
    double send, end;
    if (p != null) {
      send = p.optDouble("over", 0) + p.optDouble("question", 0) + p.optDouble("request", 0);
      end = p.optDouble("end", 0);
    } else { // Only the choice: as sure as it says.
      double c = turn.optDouble("confidence", 1);
      send = choice.equals("over") || choice.equals("question") || choice.equals("request") ? c : 0;
      end = choice.equals("end") ? c : 0;
    }
    return new Verdict(choice, Math.min(1, send), end, OpenRouter.cost(response));
  }

  /** Hands-free: asks Jev whether the turn is done; throws when it fails or is slower than TIMEOUT_MS. */
  static Verdict turn(Context context, String said, List<String> sendWords, List<String> endWords, Ending ending)
      throws Exception {
    JSONObject answer = new OpenRouter(context).decide(turnBody(said, sendWords, endWords, ending), TIMEOUT_MS);
    return ending != null && !ending.candidate().isEmpty() && misheard(said, sendWords) ? misheardVerdict(answer) : turnVerdict(answer);
  }

  /** Asks Jev which template the dictation names; throws when it fails or takes longer than TIMEOUT_MS. */
  static Answers ask(Context context, String dictation, List<String> templates) throws Exception {
    JSONObject r = new OpenRouter(context).decide(body(dictation, templates), TIMEOUT_MS);
    return parse(r, templates);
  }
}
