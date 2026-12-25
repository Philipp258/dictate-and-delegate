package app.driftdictation;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.Test;

/** A recording as a chat while it goes on, with a clock that only moves when told. */
public class ChatSessionTest {
  private record Due(long at, long order, Runnable run) {}

  /** The live service: sound counts as written once a line came for it. */
  private static final class Ear implements Hearing {
    SpeechLine.State state = SpeechLine.State.OPEN;
    long length, written;
    int renewed, finished, drained;
    boolean closed;

    public void start() {}

    public void audio(byte[] pcm, int n) {
      length += n / LiveSpeech.BYTES_PER_MS;
    }

    public void renew() {
      renewed++;
    }

    public void finish() {
      finished++;
    }

    public void drain() {
      drained++;
    }

    public void resume() {}

    public void networkChanged() {}

    public void close() {
      closed = true;
    }

    public SpeechLine.State state() {
      return state;
    }

    public long written() {
      return written;
    }

    public long length() {
      return length;
    }
  }

  private static final class World implements ChatSession.Parts {
    long now = 1_000_000, order;
    final PriorityQueue<Due> due = new PriorityQueue<>(Comparator.comparingLong(Due::at).thenComparingLong(Due::order));
    final Ear ear = new Ear();
    java.util.function.Supplier<ChatSession.Want> want;
    final List<ChatSession.Turn> handed = new ArrayList<>();
    final List<ChatSession.Piece> spoken = new ArrayList<>();
    final List<Long> heard = new ArrayList<>();
    final List<String> judged = new ArrayList<>(), translated = new ArrayList<>(), log = new ArrayList<>();
    Consumer<Integer> speaking;
    int cutAt = 0;
    /** What the accurate model writes; null: it can't be asked. */
    String better;
    int written;
    final List<List<String>> soon = new ArrayList<>();
    Jev.Verdict verdict = new Jev.Verdict("over", 0.9, 0, null);
    String noVerdict;
    String translation = "translated";
    boolean over;

    public long now() {
      return now;
    }

    public void run(Runnable r) {
      r.run();
    }

    public void later(long ms, Runnable r) {
      due.add(new Due(now + ms, order++, r));
    }

    public Hearing hearing(SpeechLine.Events events, java.util.function.Supplier<ChatSession.Want> w) {
      want = w;
      return ear;
    }

    public void writeDown(long from, long to, long maxMs, Consumer<String> then) {
      written++;
      then.accept(better);
    }

    public void translate(String text, String from, String to, List<String> before, BiConsumer<String, String> then) {
      translated.add(from + ">" + to + " " + text);
      then.accept(translation, translation == null ? "no credit" : null);
    }

    public void judge(String said, Jev.Ending ending, BiConsumer<Jev.Verdict, String> then) {
      judged.add(said);
      then.accept(noVerdict == null ? verdict : null, noVerdict);
    }

    public void hand(ChatSession.Turn t) {
      handed.add(t);
    }

    public void soon(List<ChatSession.Piece> next) {
      soon.add(next.stream().map(ChatSession.Piece::text).toList());
    }

    public void speak(ChatSession.Piece p, Consumer<Integer> ended) {
      spoken.add(p);
      speaking = ended;
    }

    public void stopSpeaking() {
      Consumer<Integer> s = speaking;
      speaking = null;
      s.accept(cutAt);
    }

    public void heard(int from, long number) {
      heard.add(number);
    }

    public void changed(boolean content) {}

    public void over() {
      over = true;
    }

    public void log(String line) {
      log.add(line);
    }

    void pass(long ms) {
      long end = now + ms;
      while (!due.isEmpty() && due.peek().at() <= end) {
        Due d = due.poll();
        now = Math.max(now, d.at());
        d.run().run();
      }
      now = end;
    }
  }

  private final World w = new World();
  private ChatSession s = session(false);

  private ChatSession session(boolean translate) {
    return new ChatSession("rec", 0, "de", List.of("over"), translate, new Chat(), w);
  }

  private void say(String text, String voice, String lang, String tr) {
    long from = w.ear.length;
    s.audio(new byte[1000 * LiveSpeech.BYTES_PER_MS], 1000 * LiveSpeech.BYTES_PER_MS, true, false);
    w.pass(1000);
    w.ear.written = w.ear.length;
    s.line(new LiveSpeech.Line(text, lang, voice, tr, from, w.ear.length));
  }

  private void say(String text) {
    say(text, "1.1", "de", null);
  }

  private List<Chat.Item> items() {
    return s.view().chat().items;
  }

  private String all() {
    return s.view().chat().text(Chat::english);
  }

  @Test
  public void nobodyGetsAnythingWithoutBeingChosen() {
    say("Das ist nur für mich, over.");
    w.pass(60_000);
    s.send();
    s.every(60);
    w.pass(200_000);
    s.stop();
    s.drained(true);
    assertEquals(List.of(), w.handed);
    assertEquals("not even the check of the send word goes out", List.of(), w.judged);
    assertTrue(w.over);
  }

  @Test
  public void sendHandsOverWhatWasSaidOnce() {
    say("Erster Satz.");
    s.choose(0);
    say("Zweiter Satz.");
    s.send();
    w.pass(2000);
    assertEquals(1, w.handed.size());
    assertEquals("rec-1", w.handed.get(0).request());
    assertEquals(0, w.handed.get(0).assistant());
    assertEquals("Erster Satz. Zweiter Satz.", w.handed.get(0).text());
    assertFalse(w.handed.get(0).several());
    s.send();
    w.pass(2000);
    assertEquals("nothing new, nothing sent", 1, w.handed.size());
    say("Dritter.");
    s.send();
    w.pass(2000);
    assertEquals("Dritter.", w.handed.get(1).text());
  }

  @Test
  public void whatTheLiveServiceWroteGoesAtOnceAndNothingIsWrittenDownTwice() {
    s.choose(0);
    w.better = "Something else.";
    say("Treffen wir uns am Rudolfplatz?");
    s.send();
    assertEquals("Treffen wir uns am Rudolfplatz?", w.handed.get(0).text());
    assertEquals(0, w.written);
  }

  /** On which bubble the words being recognised are shown: 0 one of their own. */
  private int on() {
    return s.view().live().on();
  }

  @Test
  public void whatYouSayGrowsInItsBubbleAndStaysWhereItWasShown() {
    s.partial("Wir", "de", "1.1", null);
    assertEquals(0, on());
    say("Wir fahren morgen.");
    int first = items().get(0).id;
    w.pass(5000);
    s.partial("Erst", "de", "1.1", null);
    assertEquals("after a short pause it goes on in the same one from its first word", first, on());
    s.partial("Erst nach Hamburg", "de", "1.1", null);
    say("Erst nach Hamburg.");
    assertEquals("Wir fahren morgen. Erst nach Hamburg.", items().get(0).text);
    w.pass(ChatSession.SAME_BUBBLE_MS + 500);
    s.partial("Und", "de", "1.1", null);
    assertEquals("after a long one in a new one", 0, on());
    say("Und dann heim.");
    assertEquals(2, items().size());
    s.partial("Hello", "en", "1.2", null);
    assertEquals("somebody else has their own", 0, on());
  }

  @Test
  public void aBubbleThatWasSentTakesNothingMore() {
    s.choose(0);
    say("Das geht raus.");
    s.partial("Und noch", "de", "1.1", null);
    assertEquals(items().get(0).id, on());
    s.partial("", "", "", null);
    s.send();
    w.pass(2000);
    s.partial("Und noch was", "de", "1.1", null);
    assertEquals(0, on());
    say("Und noch was.");
    assertEquals(2, items().size());
  }

  @Test
  public void wordsTheServiceTakesBackForAMomentStay() {
    s.partial("We need four tables for the", "en", "1.1", null);
    s.partial("We need four tab", "en", "1.1", null);
    assertEquals("We need four tables for the", s.view().live().text());
    s.partial("We need five tables", "en", "1.1", null);
    assertEquals("other words count", "We need five tables", s.view().live().text());
    s.partial("", "", "", null);
    assertNull(s.view().live());
  }

  @Test
  public void theSendWordSendsAndIsntPartOfTheMessageAndTheRecordingGoesOn() {
    s.choose(0);
    say("Wann fährt der Bus? Over.");
    w.pass(ChatSession.SEND_QUIET_MS - 1);
    assertEquals(0, w.handed.size());
    w.pass(3000);
    assertEquals("Wann fährt der Bus?", w.handed.get(0).text());
    assertEquals(ChatSession.Phase.RECORDING, s.view().phase());
  }

  @Test
  public void aSendWordThatWasntMeantSendsNothing() {
    s.choose(0);
    w.verdict = new Jev.Verdict("unfinished", 0.2, 0, null);
    say("The game is over.");
    w.pass(5000);
    assertEquals(1, w.judged.size());
    assertEquals(0, w.handed.size());
    w.noVerdict = "no connection";
    say("Und jetzt over.");
    w.pass(5000);
    assertEquals(0, w.handed.size());
    assertTrue("it is said", s.view().notice().contains("no connection"));
    say("Over. Over.");
    w.pass(3000);
    assertEquals("said twice it needs no check", 1, w.handed.size());
  }

  @Test
  public void whoGoesOnSpeakingAfterTheSendWordIsntSent() {
    s.choose(0);
    say("Das kostet zwanzig over");
    w.pass(500);
    s.partial("und dann", "de", "1.1", null);
    w.pass(5000);
    assertEquals(0, w.handed.size());
  }

  @Test
  public void byItselfEverySoManyMinutesAndNothingWithoutWords() {
    s.choose(0);
    s.every(60);
    say("Die Besprechung beginnt.");
    w.pass(61_000);
    assertEquals(1, w.handed.size());
    assertTrue(w.handed.get(0).auto());
    w.pass(300_000);
    assertEquals(1, w.handed.size());
    s.choose(Chat.NOBODY);
    say("Das hört niemand.");
    w.pass(300_000);
    assertEquals("with nobody chosen it's off", 1, w.handed.size());
    assertEquals(0, s.view().every());
  }

  @Test
  public void everyTenSecondsEachPartGoesOnceAndTheAnswersInBetweenAreReadAll() {
    s.choose(0);
    s.aloud(true);
    s.every(10);
    say("Erstens.");
    w.pass(10_500);
    say("Zweitens.");
    w.pass(10_500);
    assertEquals(List.of("Erstens.", "Zweitens."), w.handed.stream().map(ChatSession.Turn::text).toList());
    answer("rec-1", 1, "Zum ersten.");
    answer("rec-2", 2, "Zum zweiten.");
    w.pass(3000);
    w.speaking.accept(-1);
    w.pass(3000);
    assertEquals(List.of("Zum ersten.", "Zum zweiten."), w.spoken.stream().map(ChatSession.Piece::text).toList());
    assertEquals(List.of("rec-1", "ANSWER", "rec-2", "ANSWER"), items().stream().map(i -> i.who == Chat.Who.ASSISTANT ? "ANSWER" : i.request).toList());
    // In the middle of a sentence it waits a little for its end.
    s.partial("Und drittens", "de", "1.1", null);
    w.pass(6000);
    assertEquals(2, w.handed.size());
    w.pass(8_000);
    assertEquals("Und drittens", w.handed.get(2).text());
  }

  @Test
  public void whatComesNextIsFetchedWhileTheSentenceBeforeIsRead() {
    s.choose(0);
    s.aloud(true);
    ask("Und?");
    for (int i = 1; i <= 4; i++) answer("rec-1", i, "Satz " + i + ".");
    w.pass(3000);
    assertEquals(List.of("Satz 2.", "Satz 3."), w.soon.get(w.soon.size() - 1));
    w.speaking.accept(-1);
    assertEquals("the next one follows at once", 2, w.spoken.size());
    assertEquals(List.of("Satz 3.", "Satz 4."), w.soon.get(w.soon.size() - 1));
  }

  private void answer(String request, long n, String text) {
    s.answer(request, 0, n, text, false, false);
  }

  private void ask(String text) {
    say(text);
    s.send();
    w.pass(10);
  }

  @Test
  public void anAnswerIsReadIntoSilenceAndOnlyWithReadingOn() {
    s.choose(0);
    ask("Wie spät ist es?");
    answer("rec-1", 1, "Zehn Uhr.");
    w.pass(5000);
    assertEquals(0, w.spoken.size());
    s.aloud(true);
    w.pass(5000);
    assertEquals("not what came before it was switched on", 0, w.spoken.size());
    ask("Und wo?");
    assertTrue(w.handed.get(1).aloud());
    s.partial("mhm", "de", "1.1", null);
    answer("rec-2", 2, "In Hamburg.");
    w.pass(3000);
    assertEquals("somebody speaks", 0, w.spoken.size());
    s.partial("", "", "", null);
    w.pass(3000);
    assertEquals(1, w.spoken.size());
    assertTrue(s.view().speaking());
    w.speaking.accept(-1);
    assertEquals(List.of(2L), w.heard);
    assertFalse(s.view().speaking());
  }

  @Test
  public void twoWordsStopItAndTheAssistantIsToldWhatWasHeard() {
    s.choose(0);
    s.aloud(true);
    ask("Erzähl.");
    answer("rec-1", 7, "Also, das ist eine lange Geschichte.");
    w.pass(3000);
    w.cutAt = 5;
    s.partial("hm", "de", "1.1", null);
    assertTrue("a sound of agreement doesn't", s.view().speaking());
    s.partial("hm warte mal kurz", "de", "1.1", null);
    assertFalse(s.view().speaking());
    ask("Warte mal kurz.");
    assertEquals(List.of(new ChatSession.Missed(0, 7, "Also,")), w.handed.get(1).missed());
    assertEquals(Chat.PART, items().stream().filter(i -> i.who == Chat.Who.ASSISTANT).findFirst().orElseThrow().heard);
    assertEquals("told once", List.of(), told("Danke."));
  }

  private List<ChatSession.Missed> told(String text) {
    ask(text);
    return w.handed.get(w.handed.size() - 1).missed();
  }

  @Test
  public void whatNeverFoundSilenceIsNotReadLater() {
    s.choose(0);
    s.aloud(true);
    ask("Erzähl.");
    answer("rec-1", 7, "Also.");
    for (int i = 0; i < 40; i++) {
      s.partial("ja" + i, "de", "1.1", null);
      w.pass(1000);
    }
    s.partial("", "", "", null);
    w.pass(5000);
    assertEquals(0, w.spoken.size());
    assertEquals(List.of(new ChatSession.Missed(0, 7, "")), told("Weiter."));
  }

  private void noise(int ms) {
    for (int i = 0; i < ms; i += 100) {
      s.audio(new byte[100 * LiveSpeech.BYTES_PER_MS], 100 * LiveSpeech.BYTES_PER_MS, true, false);
      w.pass(100);
    }
  }

  @Test
  public void noiseHoldsAnAnswerOnlyUntilItsClearThatItIsNoise() {
    s.choose(0);
    s.aloud(true);
    ask("Wie lange noch?");
    w.pass(5000);
    noise(500);
    answer("rec-1", 1, "Zehn Minuten.");
    noise(1500);
    assertEquals("words could still come of it", 0, w.spoken.size());
    noise(3000);
    assertEquals("drums don't keep it from being read", 1, w.spoken.size());
    noise(3000);
    assertTrue("nor stop it", s.view().speaking());
    answer("rec-1", 2, "Vielleicht elf.");
    w.speaking.accept(-1);
    noise(400);
    assertEquals("nor hold the next part", 2, w.spoken.size());
  }

  @Test
  public void itsOwnVoiceIsntTakenForSomebodys() {
    s.choose(0);
    s.aloud(true);
    ask("Wo treffen wir uns?");
    answer("rec-1", 1, "Ihr trefft euch am Rudolfplatz um acht.");
    w.pass(3000);
    assertTrue(s.view().speaking());
    say("trefft euch am Rudolfplatz", "1.2", "de", null);
    assertTrue(s.view().speaking());
    assertEquals(2, items().size());
  }

  @Test
  public void severalVoicesAreSeveralPeople() {
    say("Hallo zusammen, schön dass ihr da seid.");
    say("Danke für die Einladung, wir freuen uns.", "1.2", "de", null);
    say("Setzt euch.");
    assertEquals("Me: Hallo zusammen, schön dass ihr da seid.\n\nPerson 2: Danke für die Einladung, wir freuen uns.\n\nMe: Setzt euch.", all());
    s.choose(0);
    s.send();
    w.pass(2000);
    assertTrue(w.handed.get(0).several());
    assertTrue(w.handed.get(0).text().startsWith("Me: Hallo"));
  }

  @Test
  public void withTwoLanguagesEachIsTranslatedIntoTheOther() {
    s = session(true);
    assertEquals(new ChatSession.Want("de", ""), w.want.get());
    say("¿Dónde está la estación?", "1.1", "es", "Wo ist der Bahnhof?");
    assertEquals("the other person, though the first voice", Chat.Who.OTHER, items().get(0).who);
    assertEquals("Wo ist der Bahnhof?", items().get(0).tr);
    assertEquals(0, w.ear.renewed);
    w.translation = "Todo recto.";
    say("Geradeaus.", "1.2", "de", null);
    assertEquals(new ChatSession.Want("de", "es"), w.want.get());
    assertEquals(1, w.ear.renewed);
    assertEquals(List.of("de>es Geradeaus."), w.translated);
    assertEquals("Todo recto.", items().get(1).tr);
    assertEquals(Chat.Who.ME, items().get(1).who);
  }

  @Test
  public void aTranslationThatFailsIsShownAndCanBeAskedAgain() {
    s = session(true);
    w.translation = null;
    say("Where is the station?", "1.1", "en", null);
    assertEquals("no credit", items().get(0).trFailed);
    w.translation = "Wo ist der Bahnhof?";
    s.translateAgain(items().get(0).id);
    assertEquals("Wo ist der Bahnhof?", items().get(0).tr);
    assertEquals("", items().get(0).trFailed);
  }

  @Test
  public void soundWithoutALiveServiceIsMarkedAndWrittenDownFromTheRecording() {
    say("Davor.");
    s.lost(1000, 61_000);
    assertEquals(Chat.Who.GAP, items().get(1).who);
    w.better = "Dazwischen.";
    s.lost(61_000, 70_000);
    assertEquals("Dazwischen.", items().get(2).text);
    assertEquals(Chat.Who.GAP, items().get(1).who);
  }

  @Test
  public void stoppedWithoutAConnectionTheRestIsAGapAndNothingGoesByItself() {
    s.choose(0);
    say("Hallo.");
    w.ear.state = SpeechLine.State.RETRYING;
    s.audio(new byte[9000 * LiveSpeech.BYTES_PER_MS], 9000 * LiveSpeech.BYTES_PER_MS, true, false);
    s.send();
    w.pass(20_000);
    assertEquals("it waits for the connection", 0, w.handed.size());
    s.stop();
    assertTrue(w.over);
    Chat.Item gap = items().get(1);
    assertEquals(Chat.Who.GAP, gap.who);
    assertEquals(1000, gap.from);
    assertEquals(10_000, gap.to);
    assertTrue(w.ear.closed);
  }

  @Test
  public void backOnlineWhatWasSentMeanwhileGoes() {
    s.choose(0);
    say("Hallo.");
    w.ear.state = SpeechLine.State.RETRYING;
    s.audio(new byte[3000 * LiveSpeech.BYTES_PER_MS], 3000 * LiveSpeech.BYTES_PER_MS, true, false);
    s.send();
    w.pass(20_000);
    w.ear.state = SpeechLine.State.OPEN;
    s.state(SpeechLine.State.OPEN, "", "");
    w.ear.written = w.ear.length;
    s.line(new LiveSpeech.Line("Ich bin im Tunnel.", "de", "2.1", null, 1000, 4000));
    w.pass(5000);
    assertEquals("Hallo. Ich bin im Tunnel.", w.handed.get(0).text());
  }

  @Test
  public void stopWaitsForTheLastWordsButNotForever() {
    say("Eins.");
    s.stop();
    assertEquals(1, w.ear.drained);
    assertFalse(w.over);
    s.line(new LiveSpeech.Line("Zwei.", "de", "1.1", null, 1000, 1500));
    s.drained(true);
    assertTrue(w.over);
    assertEquals("Eins. Zwei.", all());
  }

  @Test
  public void stopEndsWhenTheServiceSaysNothing() {
    say("Eins.");
    s.stop();
    w.pass(ChatSession.END_MS + 1);
    assertTrue(w.over);
  }

  @Test
  public void anAnswerStandsBehindItsMessageAndMarksIt() {
    s.choose(0);
    ask("Frage eins.");
    s.sent("rec-1", Chat.Sent.THERE, "");
    say("Ich rede weiter.");
    s.answer("rec-1", 0, 1, "Antwort,", false, true);
    s.answer("rec-1", 0, 2, "zweiter Teil.", false, false);
    s.answer("rec-1", 0, 2, "zweiter Teil.", false, false);
    assertEquals("Me: Frage eins.\n\nAssistant: Antwort, zweiter Teil.\n\nMe: Ich rede weiter.", all());
    assertEquals(Chat.Sent.ANSWERED, items().get(0).sent);
    s.sent("rec-1", Chat.Sent.THERE, "");
    assertEquals(Chat.Sent.ANSWERED, items().get(0).sent);
  }

  @Test
  public void aChatIsKeptAsItWas() throws Exception {
    s = session(true);
    say("¿Dónde está?", "1.1", "es", "Wo ist es?");
    s.lost(1000, 2000);
    s.choose(1);
    s.send();
    w.pass(3000);
    s.answer("rec-1", 1, 4, "Da.", true, false);
    String kept = s.view().chat().json().toString();
    assertEquals(kept, Chat.from(new org.json.JSONObject(kept)).json().toString());
  }

  // What a second look at 5.0.0 found.
  private static ChatSession rs(World w, boolean tr) { return new ChatSession("r", 0, "en", List.of("over"), tr, new Chat(), w); }
  private static LiveSpeech.Line rl(String t, String lang) { return new LiveSpeech.Line(t, lang, "", null, 0, 1000); }

  @Test public void twoAssistantsCountTheirAnswersEachForItself() {
    World w = new World(); ChatSession s = rs(w, false); s.start();
    s.choose(0); s.line(rl("ask the first one something", "en")); s.send(); s.answer(w.handed.get(0).request(), 0, 5, "Answer of the first", false, false);
    s.choose(Chat.NOBODY); s.choose(1); s.line(rl("ask the second one something", "en")); s.send();
    s.answer(w.handed.get(1).request(), 1, 5, "Answer of the second", false, false);
    String all = s.view().chat().text(Chat::english);
    assertTrue(all, all.contains("Answer of the second"));
  }

  @Test public void withoutAConnectionAnySoundHoldsReadingAloud() {
    World w = new World(); ChatSession s = rs(w, false); s.start();
    s.choose(0); s.aloud(true); s.line(rl("what is the plan", "en")); s.send();
    w.ear.state = SpeechLine.State.RETRYING; s.state(SpeechLine.State.RETRYING, "offline", "");
    byte[] b = new byte[640]; long end = w.now + 15000; boolean told = false; long t0 = w.now;
    while (w.now < end) {
      s.audio(b, 640, true, false); w.now += 20;
      while (!w.due.isEmpty() && w.due.peek().at() <= w.now) w.due.poll().run().run();
      if (!told && w.now - t0 > 5000) { told = true; s.answer(w.handed.get(0).request(), 0, 1, "The plan is this.", false, false); }
    }
    assertEquals("reads aloud while someone talks without a pause", 0, w.spoken.size());
  }

  @Test public void theNewestAnswerIsTheLastWhenYouAskAgain() {
    Chat c = new Chat();
    Chat.Item me = new Chat.Item();
    me.text = "Tell him I come at four";
    me.request = "r-1";
    me.sent = Chat.Sent.SENDING;
    c.add(me);
    assertEquals("Tell him I come at four", c.awaited().text);
    ChatSession.put(c, "r-1", 0, 1, "First", false, "", false, 1);
    assertNull(c.awaited());
    me.request = "r-2";
    ChatSession.put(c, "r-2", 1, 1, "Second", false, "", false, 2);
    assertEquals("Second", c.last().text);
    me.trWaits = true;
    assertTrue("a translation on its way is still awaited after the app was closed", Chat.from(c.json()).items.get(0).trWaits);
  }
}
