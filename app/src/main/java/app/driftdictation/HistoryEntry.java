package app.driftdictation;

import java.math.BigDecimal;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One session is also its durable upload checkpoint. Costs are what OpenRouter reported, in USD
 * (notes from before version 2 hold what Drift's former server charged).
 */
final class HistoryEntry {
  final JSONObject json;

  HistoryEntry(JSONObject json) {
    this.json = json;
  }

  static HistoryEntry create(String id, String model, double seconds) throws Exception {
    return new HistoryEntry(
        new JSONObject()
            .put("id", id)
            .put("created", System.currentTimeMillis())
            .put("model", model)
            .put("duration", seconds)
            .put("text", "")
            .put("offset", 0)
            .put("knownCost", "0")
            .put("unpriced", 0)
            .put("unconfirmed", 0)
            .put("requests", 0)
            .put("status", "pending"));
  }

  String id() {
    return json.optString("id");
  }

  String recordingId() {
    return json.optString("recordingId", id());
  }

  long created() {
    return json.optLong("created");
  }

  String text() {
    return json.optString("text");
  }

  /** What the model wrote, before instructions or your edits. */
  String raw() {
    return json.optString("raw", text());
  }

  String model() {
    return json.optString("model");
  }

  long offset() {
    return json.optLong("offset");
  }

  double duration() {
    return json.optDouble("duration", 0);
  }

  /** Live services paid from credit at Vercel, which gives some of it away: kept apart from what is paid. */
  private static final String ON_CREDIT = TalkAccess.MAI;

  /** What was paid for it: what the services reported, and the live text at list price. Not what came out of credit elsewhere (vercelCost, anthropicCost). */
  BigDecimal cost() {
    BigDecimal all = reported().add(cloudLive());
    JSONObject live = json.optJSONObject("live");
    if (live != null) for (java.util.Iterator<String> i = live.keys(); i.hasNext(); ) {
      String service = i.next();
      if (!service.equals(ON_CREDIT)) all = all.add(liveCost(service));
    }
    return all;
  }

  /** A stored amount. One that can't be read must never keep a text from being saved or a page from opening: it counts as nothing. */
  static BigDecimal number(JSONObject o, String key) {
    try {
      return new BigDecimal(o.optString(key, "0"));
    } catch (NumberFormatException ex) {
      return BigDecimal.ZERO;
    }
  }

  private BigDecimal reported() {
    return number(json, "knownCost");
  }

  /** What a live service (TalkAccess's names) cost at list price; none of them reports it. */
  BigDecimal liveCost(String service) {
    JSONObject live = json.optJSONObject("live");
    return live == null ? BigDecimal.ZERO : number(live, service);
  }

  /** The live text through the cloud: its server takes credits for it by the same prices, but doesn't say how many for which recording. */
  BigDecimal cloudLive() {
    return number(json, "cloudLive");
  }

  void addLive(String service, BigDecimal cost) throws Exception {
    if (Cloud.on()) {
      addCost("cloudLive", cost);
      return;
    }
    JSONObject live = json.optJSONObject("live");
    if (live == null) json.put("live", live = new JSONObject());
    live.put(service, liveCost(service).add(cost).toPlainString());
  }

  /** Used from the credit at Vercel (MAI), about. */
  BigDecimal vercelCost() {
    return liveCost(ON_CREDIT);
  }

  /** The part of cost() that is only estimated from list prices. */
  boolean approximate() {
    return cost().compareTo(reported()) != 0 || number(json, "voiceApprox").signum() > 0;
  }

  /**
   * Its live text isn't in its cost: of 5.0 to 5.4, a transcript of an earlier version, a call of
   * 4.x with live words, or of 5.5.0 through the cloud.
   */
  boolean liveUncounted() {
    if (duration() <= 0) return false;
    if (!json.has("parts")) return oldLiveCall();
    if (!json.optBoolean("liveCounted")) return true;
    return !json.optBoolean("cloudCounted") && !json.has("live"); // 5.5.0 counted live text only with own keys.
  }

  /** 4.x wrote what live words cost in a call only into its log. */
  private boolean oldLiveCall() {
    JSONArray log = json.has("call") ? json.optJSONArray("handsFreeLog") : null;
    for (int i = 0; log != null && i < log.length(); i++) if (log.optString(i).contains("live text: first words")) return true;
    return false;
  }

  /** Every part of what it costs is counted from here on. */
  void counted() throws Exception {
    json.put("liveCounted", true).put("cloudCounted", true);
  }

  /** It went through the cloud. Versions before 5.5 didn't note that. */
  boolean byCloud() {
    return cloudCost().signum() > 0;
  }

  /** The part of cost() that was paid with credits of the cloud (as dollars; 1,000 credits are one). */
  BigDecimal cloudCost() {
    return number(json, "cloudCost").add(cloudLive());
  }

  /** The part of cost() for writing down sound that was recorded, not live. */
  BigDecimal speechCost() {
    return reported().subtract(textCost()).subtract(routeCost()).subtract(jevCost()).subtract(voiceCost()).subtract(translateCost());
  }

  /** The part of cost() for translating line by line. */
  BigDecimal translateCost() {
    return number(json, "translateCost");
  }

  /** The part of cost() the text model charged; 0 for notes from before it was recorded. */
  BigDecimal textCost() {
    return number(json, "textCost");
  }

  /** The part of cost the request check of versions 2.0 and 2.1 charged. */
  BigDecimal routeCost() {
    return number(json, "routeCost");
  }

  /** The part of cost the voice charged for reading the assistant's replies (hands-free). */
  BigDecimal voiceCost() {
    return number(json, "voiceCost");
  }

  /** The part of cost Jev charged. */
  BigDecimal jevCost() {
    return number(json, "jevCost");
  }

  /**
   * What Refine through the user's own Anthropic key cost, at list price. Paid from Anthropic
   * credits, so never part of cost().
   */
  BigDecimal anthropicCost() {
    return number(json, "anthropicCost");
  }

  /** Adds to a cost kept apart ("textCost", "jevCost") for Usage; null adds nothing. */
  void addCost(String key, BigDecimal cost) throws Exception {
    if (cost != null)
      json.put(key, number(json, key).add(cost).toPlainString());
  }

  /**
   * One step of the activity log: "speech", "jev", "refine" or "link" (older notes: "bb", "check",
   * "text", "simple", "smart", agent steps), the model, how long it took and what it cost (null
   * when unknown); detail is an error (in older notes, also the check's answer). The speech chunks
   * of one recording add up to one step. Returns the step, e.g. to add Jev's "answer".
   */
  JSONObject step(String kind, String model, long ms, BigDecimal cost, String detail) throws Exception {
    JSONArray steps = json.optJSONArray("steps");
    if (steps == null) json.put("steps", steps = new JSONArray());
    JSONObject last = steps.length() == 0 ? null : steps.getJSONObject(steps.length() - 1);
    if (kind.equals("speech")
        && last != null
        && last.optString("kind").equals("speech")
        && last.optString("model").equals(model)
        && !last.has("detail")) {
      last.put("ms", last.optLong("ms") + ms);
      if (cost == null || !last.has("cost")) last.remove("cost");
      else last.put("cost", new BigDecimal(last.getString("cost")).add(cost).toPlainString());
      if (detail != null) last.put("detail", detail);
      return last;
    }
    JSONObject s = new JSONObject().put("kind", kind).put("model", model).put("ms", ms);
    if (cost != null) s.put("cost", cost.toPlainString());
    if (detail != null) s.put("detail", detail);
    steps.put(s);
    return s;
  }

  /** Some call's cost is unknown ("estimated": charged at an estimate by the former server). */
  boolean incompleteCost() {
    return json.optInt("unpriced") > 0
        || json.optInt("estimated") > 0
        || json.optInt("unconfirmed") > 0
        || json.optInt("requests") == 0 && duration() > 0 && !json.optBoolean("liveCounted"); // Without sound (a text an assistant sent) nothing was asked.
  }

  void beginRequest() throws Exception {
    json.put("unconfirmed", json.optInt("unconfirmed") + 1);
  }

  void accept(OpenRouter.Result result, long offset) throws Exception {
    json.put("text", AudioFiles.append(text(), result.text()))
        .put("offset", offset)
        .put("requests", json.optInt("requests") + 1)
        .put("unconfirmed", Math.max(0, json.optInt("unconfirmed") - 1));
    charge(result.cost());
  }

  /** Adds what OpenRouter reported for a call on this note; null: it reported nothing. */
  void charge(BigDecimal cost) throws Exception {
    if (cost == null) json.put("unpriced", json.optInt("unpriced") + 1);
    else {
      json.put("knownCost", reported().add(cost).toPlainString());
      if (Cloud.on()) addCost("cloudCost", cost);
    }
  }

  /** Something read aloud, at list price until OpenRouter says what it was (voiceIs). */
  void chargeVoice(String model, BigDecimal about) throws Exception {
    charge(about);
    addCost("voiceCost", about);
    addCost("voiceApprox", about);
    json.put("voiceModel", model);
  }

  void voiceIs(BigDecimal about, BigDecimal exact) throws Exception {
    charge(exact.subtract(about));
    addCost("voiceCost", exact.subtract(about));
    addCost("voiceApprox", about.negate());
  }
}
