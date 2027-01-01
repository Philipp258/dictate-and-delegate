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
    int renewed, finished, drained, hurried, apart;
    long quiet = -1, takes, to = -1;
    boolean closed;

    public void start() {}

    public void audio(byte[] pcm, int n, boolean voice) {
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

    public void hurry() {
      hurried++;
    }

    public void apart() {
      apart++;
    }

    public long quietBehind() {
      return quiet;
    }

    public long wordsTakeMs() {
      return takes;
    }

    public long heardTo() {
      return to;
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
    Jev.Verdict verdict = new Jev.Verdict(0.9, null);
    String noVerdict;
    /** What the second listen for the send word writes; noSound: why it can't. */
    String sound = "", noSound;
    /** So many times OpenRouter has the credit set aside. */
    int heldFor;
    final List<long[]> listened = new ArrayList<>();
    String translation = "translated";
    boolean over, silent, canPause = true;
    boolean soft;
    int sounds;
    final List<Tone> tones = new ArrayList<>();
    ChatSession session;

    public long now() {
      return now;
    }

    public void run(Runnable r) {
      r.run();
    }

    public void later(long ms, Runnable r) {
      due.add(new Due(now + ms, order++, r));
    }

    boolean elsewhere;

    public boolean voicesElsewhere() {
      return elsewhere;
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

    public void listen(long from, long to, BiConsumer<String, String> then, Consumer<String> held) {
      listened.add(new long[] {from, to});
      if (heldFor > 0) {
        heldFor--;
        held.accept("the credit is set aside");
        return;
      }
      then.accept(noSound == null ? sound : null, noSound);
    }

    public void judge(String before, String word, BiConsumer<Jev.Verdict, String> then) {
      judged.add(before);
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

    public boolean pauseSpeaking() {
      silent = canPause;
      return canPause;
    }

    public void resumeSpeaking() {
      silent = false;
    }

    public void softer(boolean on) {
      soft = on;
    }

    public void tone(Tone which) {
      if (which == Tone.SENT) sounds++;
      else tones.add(which);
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
    s.audio(new byte[1000 * LiveSpeech.BYTES_PER_MS], 1000 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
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
  public void whileTranslatingWordsThatOnlyGoOnStayWhoseTheyAre() {
    s = session(true);
    assertEquals("", s.view().theirs());
    s.partial("We need four", "en", "1.1", "Wir brauchen vier");
    s.partial("We need four tables", "de", "1.2", "Wir brauchen vier Tische");
    assertEquals(new ChatSession.Live(Chat.Who.OTHER, s.view().live().number(), "We need four tables", "en", "Wir brauchen vier Tische", 0), s.view().live());
    s.partial("We need four tables for the", "de", "1.2", "Wir brauchen vier Tische");
    assertEquals("two words more", "en", s.view().live().lang());
    s.partial("We need four tables for the garden party", "de", "1.2", "x");
    assertEquals("it holds on to it", "de", s.view().live().lang());
    s.partial("Genau, morgen früh", "de", "1.2", null);
    assertEquals("other words count anew", "de", s.view().live().lang());
    assertEquals(Chat.Who.ME, s.view().live().who());
  }

  @Test
  public void aTranslationTakenBackForAMomentStays() {
    s = session(true);
    s.partial("We need four tables", "en", "1.1", "Wir brauchen vier Tische");
    s.partial("We need four tables for", "en", "1.1", "");
    assertEquals("Wir brauchen vier Tische", s.view().live().tr());
    s.partial("We need four", "en", "1.1", "Wir brauchen");
    assertEquals("We need four tables for", s.view().live().text());
    assertEquals("Wir brauchen vier Tische", s.view().live().tr());
    s.partial("We need five", "en", "1.1", "Wir brauchen fünf");
    assertEquals("We need five", s.view().live().text());
    assertEquals("Wir brauchen fünf", s.view().live().tr());
  }

  @Test
  public void aSendWordTakenBackStaysOnScreenButSendsNothing() {
    s = session(true);
    s.choose(0);
    s.partial("Schick ihm die Datei over", "de", "1.1", "Send him the file over");
    w.pass(300);
    s.partial("Schick ihm die Datei", "de", "1.1", "Send him the file");
    w.pass(6000);
    assertEquals(0, w.judged.size());
    assertEquals(0, w.handed.size());
    assertEquals("Schick ihm die Datei over", s.view().live().text());
  }

  @Test
  public void theOtherLanguageIsKnownOnceItWasHeard() {
    s = session(true);
    say("Guten Morgen.", "1.1", "de", null);
    assertEquals("", s.view().theirs());
    s.partial("Good morning", "en", "1.2", "Guten Morgen");
    assertEquals("two words can be a mistake", "", s.view().theirs());
    s.partial("Good morning everybody", "en", "1.2", "Guten Morgen");
    assertEquals("en", s.view().theirs());
    say("Good morning everybody.", "1.2", "en", "Guten Morgen.");
    assertEquals("en", s.view().theirs());
    s.translate(false);
    assertEquals("", s.view().theirs());
  }

  @Test
  public void wordsGoOnWhenAllThatWasThereIsStillThere() {
    assertTrue(Words.goesOn("We need fo", "We need four tables"));
    assertTrue(Words.goesOn("We need", "We need"));
    assertFalse(Words.goesOn("We need four", "We need"));
    assertFalse(Words.goesOn("We need four", "We want four tables"));
    assertFalse(Words.goesOn("", "We"));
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
    w.verdict = new Jev.Verdict(0.2, null);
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
  public void aSendWordTheLiveTextMisheardSendsWhenTheSoundHasIt() {
    s.choose(0);
    w.sound = "Wann fährt der Bus? Over.";
    say("Wann fährt der Bus? Hold on.");
    w.pass(3000);
    assertEquals("Wann fährt der Bus?", w.handed.get(0).text());
    assertEquals("and it is asked whether it was meant", List.of("Wann fährt der Bus?"), w.judged);
    w.sound = "Das ist gut. Over.";
    say("Das ist gut, Oliver.");
    w.pass(3000);
    assertEquals("whatever was written for it", "Das ist gut", w.handed.get(1).text());
    w.sound = "Und der Zug? Over.";
    say("Und der Zug?");
    w.pass(3000);
    assertEquals("or nothing", "Und der Zug?", w.handed.get(2).text());
  }

  @Test
  public void aSendWordInOtherLettersSendsWhenTheSoundHasItAndIsntPartOfTheMessage() {
    s.choose(0);
    w.sound = "Das passt so. Over.";
    for (String word : new String[] {"Ова.", "オーバー。", "ओवर", "ഓവർ.", "Ovar.", "Ова. Ова."}) {
      say("Das passt so. " + word);
      w.pass(3000);
      assertEquals(word, "Das passt so.", w.handed.get(w.handed.size() - 1).text());
    }
    assertEquals(6, w.handed.size());
    // A hum in other letters: the sound has no send word.
    w.sound = "Und noch etwas. Mhm.";
    say("Und noch etwas. ممم");
    w.pass(5000);
    assertEquals(6, w.handed.size());
  }

  @Test
  public void anotherWordAtTheEndSendsNothing() {
    s.choose(0);
    w.sound = "Fahren wir heute or";
    say("Fahren wir heute or");
    w.pass(10_000);
    assertEquals(1, w.listened.size());
    assertEquals("the sound has no send word: nothing to ask", 0, w.judged.size());
    w.sound = "Es klingelt. Hold on.";
    say("Es klingelt. Hold on.");
    w.pass(10_000);
    w.sound = "Bis das Konzert over";
    w.verdict = new Jev.Verdict(0.2, null);
    say("Bis das Konzert offer");
    w.pass(10_000);
    assertEquals("the word is there, but belongs to the sentence", 1, w.judged.size());
    assertTrue(w.judged.get(0).endsWith("Konzert"));
    assertEquals(0, w.handed.size());
  }

  @Test
  public void whileTheCreditIsSetAsideTheSecondListenIsAskedAgain() {
    s.choose(0);
    w.sound = "Wann fährt der Bus? Over.";
    w.heldFor = 2;
    say("Wann fährt der Bus? Hold on.");
    w.pass(2000);
    assertEquals("not an error yet", "", s.view().notice());
    w.pass(6000);
    assertEquals(3, w.listened.size());
    assertEquals("Wann fährt der Bus?", w.handed.get(0).text());
    // Always: said in the end.
    w.heldFor = 100;
    say("Und der Zug?");
    w.pass(20_000);
    assertEquals(3 + 1 + ChatSession.HELD_AGAIN_MS.length, w.listened.size());
    assertEquals(1, w.handed.size());
    assertEquals("send word: the credit is set aside", s.view().notice());
  }

  @Test
  public void whoTalksOnIsntListenedToAgain() {
    s.choose(0);
    w.heldFor = 100;
    say("Wann fährt der Bus?");
    w.pass(ChatSession.SEND_QUIET_MS + 300);
    assertEquals(1, w.listened.size());
    s.partial("Und wann", "de", "1.1", null);
    w.pass(1000);
    assertEquals("the words since then are what counts", 1, w.listened.size());
    assertEquals("", s.view().notice());
  }

  @Test
  public void aVoiceSinceTheRefusalSendsNothingAlsoBeforeItsWordsAreThere() {
    s.choose(0);
    for (int refused = 1; refused < 3; refused++) {
      String said = refused == 1 ? "Wann fährt der Bus?" : "Bring bitte Brot mit.";
      w.sound = said + " Over.";
      w.listened.clear();
      w.heldFor = refused;
      sound(1000, true);
      s.partial(said + " Hold on.", "de", "1.1", null);
      for (int i = 0; i < 100 && w.listened.size() < refused; i++) sound(100, false);
      for (int i = 0; i < 120; i++) sound(100, true); // He talks on, and its words come only after a pause.
      assertEquals("not asked again", refused, w.listened.size());
      assertEquals(0, w.handed.size());
      assertEquals("", s.view().notice());
      w.heldFor = 0;
      w.sound = "Und wann der Zug? Over.";
      s.partial(said + " Hold on. Und wann der Zug? Hold on.", "de", "1.1", null);
      for (int i = 0; i < 40; i++) sound(100, false);
      assertEquals("what he says then is checked anew", 1, w.handed.size());
      w.handed.clear();
    }
    // Only a sound, no words: said in the end.
    w.listened.clear();
    w.heldFor = 1;
    sound(1000, true);
    s.partial("Noch etwas. Hold on.", "de", "1.1", null);
    for (int i = 0; i < 100 && w.listened.isEmpty(); i++) sound(100, false);
    sound(300, true);
    for (int i = 0; i < 80; i++) sound(100, false);
    w.sound = ""; // The line is finished, and what is listened to then has only the noise.
    s.line(new LiveSpeech.Line("Noch etwas. Hold on.", "de", "1.1", null, 0, 1000));
    for (int i = 0; i < 170; i++) sound(100, false);
    assertEquals(0, w.handed.size());
    assertEquals("send word: the credit is set aside", s.view().notice());
  }

  private void refusedWhileAnAnswerIsReadAloud(boolean speaks) {
    s.choose(0);
    s.aloud(true);
    ask("Wie steht es?");
    w.pass(3000);
    int sent = w.handed.size(), listened = w.listened.size();
    w.sound = "Ja. Over.";
    w.heldFor = 1;
    sound(1000, true); // One word: more than that would keep the answer from being read.
    s.line(new LiveSpeech.Line("Ja.", "de", "1.1", null, 4000, 5000));
    answer("rec-1", 1, "Eine lange Antwort.");
    for (int i = 0; i < 100 && w.listened.size() == listened; i++) sound(100, false);
    assertTrue(w.speaking != null);
    if (speaks) sound(300, true);
    for (int i = 0; i < 50; i++) sound(100, false);
    assertEquals(speaks ? 0 : 1, w.handed.size() - sent);
  }

  @Test
  public void whileAnAnswerIsReadAloudARefusedListenIsAskedAgain() {
    refusedWhileAnAnswerIsReadAloud(false);
  }

  @Test
  public void whileAnAnswerIsReadAloudARefusedListenIsntAskedAgainOnceSomebodySpeaks() {
    refusedWhileAnAnswerIsReadAloud(true);
  }

  private void sound(int ms, boolean voice) {
    s.audio(new byte[ms * LiveSpeech.BYTES_PER_MS], ms * LiveSpeech.BYTES_PER_MS, voice, voice, voice, false);
    w.pass(ms);
  }

  @Test
  public void theSecondListenGetsTheLastSecondsOnceItIsQuiet() {
    s.choose(0);
    for (int i = 0; i < 10; i++) sound(1000, true);
    s.partial("Schreib das auf", "de", "1.1", null);
    // The live text is late: the voice goes on.
    for (int i = 0; i < 10; i++) sound(200, true);
    sound(1200, false);
    assertEquals(0, w.listened.size());
    sound(400, false);
    assertEquals(1, w.listened.size());
    long from = w.listened.get(0)[0], to = w.listened.get(0)[1];
    assertEquals(5500, to - from);
    assertTrue("just after the last voice: " + to, to > 12_000 && to < 13_000);
  }

  @Test
  public void wordsSaidAfterTheSendWordStay() {
    s.choose(0);
    w.sound = "Schreib das auf. Over.";
    s.partial("Schreib das auf or", "de", "1.1", null);
    w.pass(ChatSession.SEND_QUIET_MS + 100);
    assertEquals("it waits for the final text", 0, w.handed.size());
    s.partial("Schreib das auf or Warte, hold on.", "de", "1.1", null);
    w.pass(3000);
    assertEquals("Schreib das auf or Warte, hold on.", w.handed.get(0).text());
  }

  private void heardAgain(String text) {
    s.line(new LiveSpeech.Line(text, "de", "1.1", null, 0, 1000));
    w.pass(5000);
  }

  @Test
  public void aMessageHeardAgainAfterABreakIsNotSentTwice() {
    s.choose(0);
    say("Kauf Milch und Brot. Over.");
    w.pass(3000);
    assertEquals(1, w.handed.size());
    w.ear.written = 0; // The new connection starts from there.
    s.partial("Kauf Milch und Brot over", "de", "1.1", null);
    w.pass(3000);
    heardAgain("Kauf Milch und Brot. Over.");
    assertEquals(1, w.handed.size());
    assertEquals("it stays where you see it", 2, items().size());
    heardAgain("Und Eier. Over.");
    assertEquals("words that were never sent go", 2, w.handed.size());
  }

  @Test
  public void aMessageHeardAgainWithoutTimesIsNotSentTwice() {
    s.choose(0);
    say("Kauf Milch und Brot. Over.");
    w.pass(3000);
    s.back(true);
    w.pass(2000);
    w.ear.length += 5000;
    s.line(new LiveSpeech.Line("Kauf Milch und Brot. Over.", "", "", null, -1, -1));
    w.pass(5000);
    assertEquals(1, w.handed.size());
    say("Und Eier. Over.");
    w.pass(3000);
    assertEquals(2, w.handed.size());
  }

  @Test
  public void theSameMessageSaidAgainIsSentAgain() {
    s.choose(0);
    for (int n = 1; n <= 2; n++) {
      if (n == 2) s.back(true);
      say("Nächster Punkt. Over.");
      w.pass(3000);
      assertEquals(n, w.handed.size());
    }
  }

  @Test
  public void theSoundOfTheLastMessageIsNotListenedToAgain() {
    s.choose(0);
    w.sound = "Kauf Milch. Over.";
    say("Kauf Milch or");
    w.pass(3000);
    assertEquals(1, w.handed.size());
    long handed = w.ear.length;
    w.sound = "";
    s.partial("Und vielleicht", "de", "1.1", null); // A voice too quiet to be noticed.
    w.pass(5000);
    assertTrue(w.listened.get(1)[0] >= handed);
  }

  @Test
  public void anOverThePhoneReadAloudSendsNothing() {
    s.choose(0);
    s.aloud(true);
    ask("Wie steht es?");
    answer("rec-1", 1, "The meeting is over.");
    w.pass(3000);
    w.sound = "The meeting is over.";
    w.speaking.accept(-1);
    s.partial("Mhm", "de", "1.1", null);
    w.pass(5000);
    assertEquals("nor is what was sent already listened to", 1, w.listened.size());
    assertEquals(1, w.handed.size());
  }

  @Test
  public void noiseHoldsTheSecondListenOnlyForAMoment() {
    s.choose(0);
    say("Schreib das auf, ober");
    for (int i = 0; i < 40; i++) sound(200, true);
    assertEquals(1, w.listened.size());
    assertTrue("where the words were, not where the noise is", w.listened.get(0)[0] < 1000 && w.listened.get(0)[1] >= 1000);
  }

  @Test
  public void aSecondListenThatFailsSendsNothingAndSaysSo() {
    s.choose(0);
    w.noSound = "no connection";
    say("Schreib das auf, ober");
    w.pass(5000);
    assertEquals(0, w.handed.size());
    assertTrue(s.view().notice().contains("no connection"));
    w.noSound = null;
    say("Und das auch.");
    w.pass(5000);
    assertEquals("it works again", "", s.view().notice());
  }

  private String sent(String sound, String... texts) {
    int n = w.handed.size();
    w.sound = sound;
    for (String t : texts) say(t);
    w.pass(3000);
    return w.handed.size() > n ? w.handed.get(w.handed.size() - 1).text() : null;
  }

  @Test
  public void noWordOfYoursIsLostWithASendWordMisheard() {
    s.choose(0);
    assertEquals("Schreib an Oliver.", sent("Schreib an Oliver. Over.", "Schreib an Oliver. Oliver."));
    assertEquals("Ruf Oliver an, ruf Oliver", sent("Ruf Oliver an, ruf Oliver, over.", "Ruf Oliver an, ruf Oliver"));
    assertEquals("Oliver. Over.", sent("", "Oliver. Over. Over."));
    assertEquals("heard as a text of its own", "Das ist gut.", sent("Das ist gut. Over.", "Das ist gut.", "Hold on."));
    assertEquals("nothing says where it begins: it stays", "Das war der Plan ober", sent("Ganz andere Worte. Over.", "Das war der Plan ober"));
    assertEquals("Wer war das, Oliver?", sent("Wer war das, Oliver? Over.", "Wer war das, Oliver?"));
    assertNull("says nothing by itself", sent("Over.", "Or."));
    assertEquals("and isn't left in front of the next one", "Und der Zug?", sent("", "Und der Zug? Over."));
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

  private List<String> offered() {
    return items().stream().filter(i -> i.who == Chat.Who.ASSISTANT && i.fresh).map(i -> i.text).toList();
  }

  @Test
  public void anAnswerYouTalkedOverIsntOfferedAnyMore() {
    s.choose(0);
    s.aloud(true);
    ask("Erzähl.");
    answer("rec-1", 7, "Also, das ist eine lange Geschichte.");
    w.pass(3000);
    w.cutAt = 5;
    assertEquals(List.of("Also, das ist eine lange Geschichte."), offered());
    s.partial("warte mal kurz", "de", "1.1", null);
    assertEquals("talked over", List.of(), offered());
    ask("Warte mal kurz.");
    s.partial("und noch etwas", "de", "1.1", null);
    answer("rec-2", 8, "Gut.");
    w.pass(3000);
    assertEquals("came while you were talking", List.of(), offered());
    assertEquals("the assistant knows", List.of(new ChatSession.Missed(0, 8, "")), told("Und noch etwas."));
    s.aloud(false);
    answer("rec-3", 9, "Bitte.");
    assertEquals("without reading aloud it is", List.of("Bitte."), offered());
  }

  @Test
  public void anAnswerThatStoppedForAnotherReasonIsStillOffered() {
    s.choose(0);
    s.aloud(true);
    ask("Erzähl.");
    answer("rec-1", 7, "Also, das ist eine lange Geschichte.");
    w.pass(3000);
    w.cutAt = 5;
    s.aloud(false);
    assertEquals(Chat.PART, items().stream().filter(i -> i.who == Chat.Who.ASSISTANT).findFirst().orElseThrow().heard);
    assertEquals("reading aloud was switched off", 1, offered().size());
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

  @Test
  public void aLongAnswerThatCameAtOnceIsReadToItsEnd() {
    s.choose(0);
    s.aloud(true);
    ask("Erzähl.");
    for (int i = 1; i <= 8; i++) answer("rec-1", i, "Satz " + i + ".");
    w.pass(2000);
    for (int i = 1; i <= 8; i++) {
      assertEquals("sentence " + i, i, w.spoken.size());
      w.pass(7000);
      w.speaking.accept(-1);
    }
    assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), w.heard);
    assertEquals(List.of(), told("Danke."));
  }

  private void noise(int ms) {
    for (int i = 0; i < ms; i += 100) {
      s.audio(new byte[100 * LiveSpeech.BYTES_PER_MS], 100 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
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

  private void answerIsRead() {
    s.choose(0);
    s.aloud(true);
    ask("Wo treffen wir uns?");
    answer("rec-1", 1, "Am Rudolfplatz um acht.");
    w.pass(3000);
    assertTrue(s.view().speaking());
  }

  @Test
  public void aVoicePausesAnAnswerAndWordsThatComeLateStopIt() {
    answerIsRead();
    noise(300);
    assertTrue("quieter as soon as a voice begins", w.soft);
    w.pass(100); // Speech has gaps between its syllables.
    noise(100);
    assertFalse("not yet", w.silent);
    noise(200);
    assertTrue(w.silent);
    assertEquals("it may go on yet", "", items().get(items().size() - 1).heard);
    for (int i = 0; i < 9; i++) {
      noise(400);
      w.pass(600);
    }
    assertTrue("while somebody speaks it stays silent, however late the words are", w.silent);
    w.cutAt = 9;
    say("Nein, lieber am Neumarkt.");
    assertFalse(s.view().speaking());
    assertFalse("the next answer is heard", w.silent);
    assertEquals(List.of(new ChatSession.Missed(0, 1, "Am Rudolf")), told("Um neun."));
  }

  @Test
  public void aShortVoiceOnlyMakesAnAnswerQuieterForAMoment() {
    answerIsRead();
    noise(300);
    assertTrue(w.soft);
    for (int i = 0; i < 8; i++) {
      s.audio(new byte[3200], 3200, false, false, false, false);
      w.pass(100);
    }
    assertFalse(w.soft);
    assertFalse(w.silent);
    noise(300);
    assertTrue("again the next time", w.soft);
    w.speaking.accept(-1);
    assertFalse("the next answer is as loud as usual", w.soft);
  }

  @Test
  public void withoutWordsAPausedAnswerGoesOnAndIsntPausedAgain() {
    answerIsRead();
    noise(1200);
    assertTrue(w.silent);
    w.pass(2600);
    assertTrue("words could still come", w.silent);
    w.pass(700);
    assertFalse(w.silent);
    noise(3000);
    assertFalse("a television can't chop it up", w.silent);
    assertFalse("nor keep it quiet to its end", w.soft);
    assertTrue(s.view().speaking());
    w.speaking.accept(-1);
    assertEquals(List.of(1L), w.heard);
    w.pass(5000);
    ask("Und wann?");
    answer("rec-2", 2, "Um acht.");
    w.pass(3000);
    noise(1200);
    assertTrue("the next answer can be paused", w.silent);
  }

  @Test
  public void endlessNoiseHoldsAPausedAnswerFor20SecondsAtMost() {
    answerIsRead();
    noise(20_000);
    assertTrue(w.silent);
    noise(1500);
    assertFalse(w.silent);
  }

  @Test
  public void withoutAConnectionAPausedAnswerWaitsForQuiet() {
    answerIsRead();
    w.ear.state = SpeechLine.State.RETRYING;
    noise(25_000);
    assertTrue("it can't be known that there are no words", w.silent);
    w.pass(3200);
    assertFalse(w.silent);
  }

  @Test
  public void nothingNewIsReadWhileAnAnswerIsPaused() {
    answerIsRead();
    answer("rec-1", 2, "Am Brunnen.");
    noise(1200);
    w.speaking.accept(-1); // Its last sound was out already.
    w.pass(2000);
    assertEquals(1, w.spoken.size());
    w.pass(1500);
    assertEquals(2, w.spoken.size());
    assertFalse(w.silent);
  }

  @Test
  public void wordsEndThePauseAlsoWhenThePartHasEndedMeanwhile() {
    answerIsRead();
    answer("rec-1", 2, "Am Brunnen.");
    noise(1200);
    w.speaking.accept(-1);
    assertEquals(List.of(new ChatSession.Missed(0, 2, "")), told("Nein, lieber am Neumarkt."));
    assertFalse(w.silent);
  }

  @Test
  public void aVoiceThatCantPauseReadsOnToTheEndOfTheAnswer() {
    w.canPause = false;
    answerIsRead();
    answer("rec-1", 2, "Am Brunnen.");
    noise(1200); // Also its own echo.
    w.speaking.accept(-1);
    assertEquals(2, w.spoken.size());
    int before = items().size();
    say("Am Rudolfplatz um acht.");
    assertTrue("its echo stops nothing", s.view().speaking());
    assertEquals("nor is it taken for yours", before, items().size());
  }

  @Test
  public void scatteredClicksDontPauseAnAnswer() {
    answerIsRead();
    for (int i = 0; i < 40; i++) {
      noise(100);
      w.pass(500);
    }
    assertFalse(w.silent);
  }

  @Test
  public void stoppingWhileAnAnswerIsPausedLeavesNothingPaused() {
    answerIsRead();
    noise(1200);
    s.stop();
    assertFalse(w.silent);
    assertFalse(s.view().speaking());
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

  /** An answer is being read; heard: what the microphone brings meanwhile. */
  private static World readingOver(String heard) {
    return readingOver(heard, "The blue bicycle is ready, and you can pick it up at the shop on Friday.");
  }

  private static World readingOver(String heard, String read) {
    World w = new World();
    ChatSession s = new ChatSession("rec", 0, "en", List.of("over"), false, new Chat(), w);
    s.choose(0);
    s.aloud(true);
    s.line(rl("What is new?", "en"));
    s.send();
    w.pass(3000);
    s.answer("rec-1", 0, 1, read, false, false);
    w.pass(3000);
    assertTrue(s.view().speaking());
    s.partial(heard, "en", "1.1", null);
    w.session = s;
    return w;
  }

  @Test
  public void yourWordsStopItAlsoWhenTheyOccurInWhatIsRead() {
    for (String heard : List.of("is it ready on Friday", "can you pick it up", "you can pick it up at the shop no no", "no no the blue bicycle is ready")) {
      ChatSession s = readingOver(heard).session;
      assertFalse(heard, s.view().speaking());
      s.line(rl(heard, "en"));
      List<Chat.Item> all = s.view().chat().items;
      assertEquals("the words that stopped the answer are written down", heard, all.get(all.size() - 1).text);
    }
  }

  @Test
  public void itsOwnVoiceHeardALittleWrongDoesntStopIt() {
    for (String heard : List.of("the blue bicycle is ready and you can", "the blue icicle is ready and you can pick it up", "you can pick it up at a shop on Friday"))
      assertTrue(heard, readingOver(heard).session.view().speaking());
  }

  @Test
  public void itsOwnVoiceDoesntStopItWithHalfAWordOrANumberWrittenOtherwise() {
    String[][] cases = {
      {"you can pick it up at a sh", "The blue bicycle is ready, and you can pick it up at the shop on Friday."},
      {"the new version for your phone is five point six point three and the old one stays", "The new version for your phone is 5.6.3 and the old one stays there for a while."},
      {"the lamp costs about twenty five euros in the shop on the corner", "The lamp costs about 25 € in the shop on the corner of the street."},
    };
    for (String[] c : cases) {
      ChatSession s = readingOver(c[0], c[1]).session;
      if (c == cases[0]) continue; // half a word is only in live text
      s.line(rl(c[0], "en"));
      assertEquals("not written down as yours: " + c[0], 2, s.view().chat().items.size());
    }
    assertTrue(readingOver(cases[0][0]).session.view().speaking());
    assertTrue(readingOver(cases[2][0], cases[2][1]).session.view().speaking());
  }

  @Test
  public void noAnswerStartsWhileTheSentSoundMayHideThatYouBegin() {
    s.choose(0);
    s.aloud(true);
    over("Wann fährt der Bus?");
    s.sent("rec-1", Chat.Sent.THERE, "");
    s.answer("rec-1", 0, 1, "Um acht.", false, false);
    noise(1000);
    assertEquals(0, w.spoken.size());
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
    s.audio(new byte[9000 * LiveSpeech.BYTES_PER_MS], 9000 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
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
    s.audio(new byte[3000 * LiveSpeech.BYTES_PER_MS], 3000 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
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
  public void shortWordsAtTheEndAreLeftForTheRecordingToo() {
    say("Eins.");
    s.audio(new byte[300 * LiveSpeech.BYTES_PER_MS], 300 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
    s.partial("ja", "de", "1.1", null);
    s.stop();
    s.drained(false);
    assertEquals(Chat.Who.GAP, items().get(1).who);
    assertEquals(300, items().get(1).to - items().get(1).from);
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

  private void over(String text) {
    say(text + " Over.");
    w.pass(3000);
  }

  @Test
  public void aSoundSaysOnceThatWhatYouEndedWithTheSendWordIsThere() {
    s.choose(0);
    over("Wann fährt der Bus?");
    s.sent("rec-1", Chat.Sent.SENDING, "no connection");
    assertEquals(1, w.handed.size());
    assertEquals("on its way", 0, w.sounds);
    s.sent("rec-1", Chat.Sent.THERE, "not reached");
    assertEquals("the assistant waits", 0, w.sounds);
    s.sent("rec-1", Chat.Sent.THERE, "");
    s.sent("rec-1", Chat.Sent.THERE, "");
    s.answer("rec-1", 0, 1, "Um acht.", false, false);
    assertEquals(1, w.sounds);
    over("Und der Zug?");
    s.answer("rec-2", 0, 2, "Um neun.", false, false);
    assertEquals("its answer came first", 2, w.sounds);
  }

  @Test
  public void noSoundForSendFailuresAndAfterStop() {
    s.choose(0);
    ask("Mit dem Knopf.");
    s.sent("rec-1", Chat.Sent.THERE, "");
    over("Das geht schief.");
    s.sent("rec-2", Chat.Sent.FAILED, "refused");
    over("Und das Letzte.");
    s.stop();
    s.sent("rec-3", Chat.Sent.THERE, "");
    assertEquals(3, w.handed.size());
    assertEquals(0, w.sounds);
  }

  @Test
  public void noSentSoundOnceYouHaveGoneOnTalking() {
    s.choose(0);
    over("Wann fährt der Bus?");
    say("Und noch etwas.");
    s.sent("rec-1", Chat.Sent.THERE, "");
    assertEquals(0, w.sounds);
  }

  @Test
  public void theBuiltInAssistantHasItAtOnce() {
    s.choose(Chat.BUILT_IN);
    over("Schreib eine Mail.");
    assertEquals(1, w.sounds);
  }

  private void line(SpeechLine.State state) {
    s.state(state, state == SpeechLine.State.OPEN ? "" : "offline", "");
  }

  private void inACall() {
    s.choose(0);
    s.aloud(true);
  }

  @Test
  public void inACallASoundSaysThatNothingIsWrittenDownAndWhenItIsAgain() {
    inACall();
    line(SpeechLine.State.RETRYING);
    w.pass(2900);
    assertEquals(List.of(), w.tones);
    w.pass(200);
    line(SpeechLine.State.RETRYING);
    w.pass(60_000);
    assertEquals("once, however long it takes", List.of(Tone.LOST), w.tones);
    line(SpeechLine.State.OPEN);
    w.pass(1000);
    assertEquals("a connection alone writes nothing down", List.of(Tone.LOST), w.tones);
    say("Da bin ich wieder.");
    assertEquals(List.of(Tone.LOST, Tone.BACK), w.tones);
    line(SpeechLine.State.REFUSED);
    w.pass(3500);
    assertEquals(List.of(Tone.LOST, Tone.BACK, Tone.LOST), w.tones);
  }

  @Test
  public void whenNobodySpeaksAConnectionThatHoldsIsBack() {
    inACall();
    line(SpeechLine.State.RETRYING);
    w.pass(4000);
    line(SpeechLine.State.OPEN);
    w.pass(7000);
    assertEquals(List.of(Tone.LOST, Tone.BACK), w.tones);
  }

  @Test
  public void aServiceThatConnectsButWritesNothingIsLostOnceAndNeverBack() {
    inACall();
    for (int i = 0; i < 10; i++) {
      line(SpeechLine.State.OPEN);
      w.pass(5000);
      line(SpeechLine.State.RETRYING);
      w.pass(2000);
    }
    assertEquals(List.of(Tone.LOST), w.tones);
  }

  @Test
  public void aBreakFromBeforeTheCallIsSaidInIt() {
    line(SpeechLine.State.RETRYING);
    w.pass(10_000);
    assertEquals(List.of(), w.tones);
    inACall();
    w.pass(600);
    assertEquals(List.of(Tone.LOST), w.tones);
  }

  @Test
  public void breaksThatAreOverSoonMakeNoSound() {
    inACall();
    for (int i = 0; i < 5; i++) {
      line(SpeechLine.State.RETRYING);
      w.pass(1000);
      line(SpeechLine.State.OPEN);
      w.pass(10_000);
    }
    assertEquals(List.of(), w.tones);
  }

  @Test
  public void withoutReadingAloudABreakMakesNoSound() {
    s.choose(0);
    line(SpeechLine.State.RETRYING);
    w.pass(5000);
    line(SpeechLine.State.OPEN);
    w.pass(10_000);
    assertEquals(List.of(), w.tones);
  }

  @Test
  public void theSentSoundIsNotSomebodySpeaking() {
    s.choose(0);
    s.aloud(true);
    over("Wann fährt der Bus?");
    s.sent("rec-1", Chat.Sent.THERE, "");
    noise(200);
    s.answer("rec-1", 0, 1, "Um acht.", false, false);
    w.pass(300);
    assertEquals(1, w.spoken.size());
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
      s.audio(b, 640, true, true, true, false); w.now += 20;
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

  // ------------------------------------------------------------------ speech written down in pieces: its words come at a pause, all at once

  @Test
  public void theSendWordCountsFromTheWordItselfWhenTheServiceSaysHowFarItHeard() {
    s.choose(0);
    w.ear.quiet = 700;
    s.partial("Schick das ab, over.", "", "", null);
    w.pass(700);
    w.ear.quiet = 1500;
    assertEquals(List.of(), w.judged);
    w.pass(150);
    assertEquals("0.8 s after its text came, 1.5 s after it was said", 1, w.judged.size());
  }

  @Test
  public void whoGoesOnBehindTheSendWordIsntSentThoughTheWordsAreNotThereYet() {
    s.choose(0);
    w.ear.quiet = 700;
    s.partial("Bis die Show over", "", "", null);
    w.pass(3000);
    assertEquals(List.of(), w.judged);
    assertTrue("it asks for them", w.ear.hurried > 0);
    s.partial("Bis die Show over ist und dann", "", "", null);
    w.ear.quiet = 2000;
    w.pass(3000);
    assertEquals(List.of(), w.judged);
    assertEquals(List.of(), w.handed);
  }

  @Test
  public void sendWaitsForWordsThatTakeLonger() {
    s.choose(0);
    w.ear.takes = 23_000;
    noise(1000);
    s.partial("Der Anfang", "", "", null);
    s.send();
    w.pass(5000);
    assertEquals(List.of(), w.handed);
    s.line(new LiveSpeech.Line("Der Anfang", "", "", null, 0, 200));
    w.pass(30_000);
    assertEquals("the rest is on its way", List.of(), w.handed);
    w.ear.written = 1000;
    s.line(new LiveSpeech.Line("und das Ende.", "", "", null, 200, 1000));
    w.pass(10);
    assertEquals("Der Anfang und das Ende.", w.handed.get(0).text());
  }

  /** Each press has its own words to wait for: the time of an earlier one says nothing about them. */
  @Test
  public void anEarlierSendDoesntEndTheWaitOfALaterOne() {
    s.choose(0);
    noise(1000);
    s.partial("Erstens", "", "", null);
    s.send();
    w.pass(1000);
    s.line(new LiveSpeech.Line("Erstens.", "", "", null, 0, 1000));
    assertEquals(1, w.handed.size());
    noise(1000);
    s.send();
    w.pass(600); // The first one's time is up; no word of the second is there yet.
    s.partial("Zweitens", "", "", null);
    w.pass(1000);
    assertEquals("Zweitens", w.handed.get(1).text());
  }

  @Test
  public void stoppedWhileWordsAreFetchedWhatIsThereStays() {
    w.ear.takes = 23_000;
    noise(3000);
    w.ear.to = 2000;
    s.partial("Das steht schon da", "", "", null);
    s.late("offline", "no answer");
    s.stop();
    w.pass(7000);
    List<Chat.Item> items = s.view().chat().items;
    assertEquals("Das steht schon da", items.get(0).text);
    assertEquals(Chat.Who.GAP, items.get(1).who);
    assertEquals(2000, items.get(1).from);
    assertEquals(3000, items.get(1).to);
  }

  /** The words of the last answer's end come seconds after it was read. */
  @Test
  public void anAnswerHeardAgainIsLeftOutHoweverLateItsWordsCome() {
    s.choose(0);
    s.aloud(true);
    ask("Frage?");
    w.pass(2000);
    s.answer("rec-1", 0, 1, "Der lange Bericht ist over", false, false);
    w.pass(1500);
    assertEquals(1, w.spoken.size());
    noise(1000);
    w.ear.takes = 23_000;
    w.ear.to = w.ear.length;
    w.ear.quiet = 0;
    w.speaking.accept(-1);
    for (int i = 0; i < 50; i++) {
      s.audio(new byte[3200], 3200, false, false, false, false);
      w.pass(100);
    }
    s.partial("Der lange Bericht ist over", "", "", null);
    w.pass(5000);
    assertEquals(1, w.handed.size());
    assertNull(s.view().live());
  }

  @Test
  public void whileTheConnectionIsBrokenNobodyKnowsWhetherTheSendWordCameLast() {
    s.choose(0);
    noise(1000);
    w.ear.quiet = 700;
    s.line(new LiveSpeech.Line("Schick das over", "", "", null, 0, 1000));
    w.ear.quiet = 0;
    w.ear.state = SpeechLine.State.RETRYING;
    s.state(SpeechLine.State.RETRYING, "offline", "");
    w.pass(5000);
    assertEquals(List.of(), w.judged);
    w.ear.quiet = -1; // Another service takes over, which doesn't say.
    w.ear.state = SpeechLine.State.OPEN;
    s.state(SpeechLine.State.OPEN, "", "");
    w.pass(500);
    assertEquals(List.of(), w.judged);
    s.line(new LiveSpeech.Line("da drüben hin.", "", "", null, 1000, 2000));
    w.pass(5000);
    assertEquals(List.of(), w.handed);
  }

  @Test
  public void aVoiceOverAnAnswerAsksForItsWords() {
    s.choose(0);
    s.aloud(true);
    ask("Frage?");
    w.pass(2000);
    s.answer("rec-1", 0, 1, "Eine lange Antwort.", false, false);
    w.pass(1500);
    assertEquals(1, w.spoken.size());
    int before = w.ear.hurried;
    noise(1300);
    assertTrue(w.ear.hurried > before);
    w.pass(3500);
    assertFalse("no words came", w.silent);
    int again = w.ear.hurried;
    noise(1300);
    assertFalse("paused only once", w.silent);
    assertTrue("but asked for the words each time", w.ear.hurried > again);
  }

  private void softVoice() {
    s.audio(new byte[3200], 3200, true, false, true, false);
    w.pass(100);
  }

  @Test
  public void aSoftVoiceAsksForItsWordsButOnlyOneCloseByPausesAnAnswer() {
    answerIsRead();
    int before = w.ear.hurried;
    for (int i = 0; i < 20; i++) softVoice();
    assertFalse(w.soft || w.silent);
    assertEquals(before + 1, w.ear.hurried);
    noise(600);
    assertTrue("somebody close by, over it", w.silent);
  }

  @Test
  public void aSoftVoiceHoldsBackAnAnswerThatWaits() {
    s.choose(0);
    s.aloud(true);
    ask("Frage?");
    w.pass(2000);
    for (int i = 0; i < 20; i++) {
      softVoice();
      if (i == 3) s.answer("rec-1", 0, 1, "Eine Antwort.", false, false);
    }
    assertEquals(0, w.spoken.size());
    w.pass(3000);
    assertEquals(1, w.spoken.size());
  }

  @Test
  public void aPausedAnswerWaitsForWordsThatAreOnTheirWay() {
    answerIsRead();
    w.ear.takes = 23_000;
    w.ear.to = w.ear.length;
    noise(600);
    assertTrue(w.silent);
    for (int i = 0; i < 80; i++) {
      s.audio(new byte[3200], 3200, false, false, false, false);
      w.pass(100);
    }
    assertTrue("what was heard is not known yet", w.silent);
    w.ear.to = w.ear.length;
    w.pass(300);
    assertFalse("no words", w.silent);
  }

  @Test
  public void aWordStillOpenLongAfterItWasSaidDoesntHoldAnAnswer() {
    s.choose(0);
    s.aloud(true);
    ask("Frage?");
    w.pass(2000);
    w.ear.takes = 23_000;
    w.ear.quiet = 300;
    w.ear.to = w.ear.length;
    s.partial("Hm", "", "", null);
    s.answer("rec-1", 0, 1, "Eine Antwort.", false, false);
    w.pass(300);
    assertEquals("it may go on", 0, w.ear.apart);
    w.ear.quiet = 1500;
    w.pass(300);
    assertTrue(w.ear.apart > 0);
  }

  @Test
  public void withThePhonesSoundAnotherServiceTakesOverWhenTheChosenOneLeavesVoicesToIt() {
    s.phone(true);
    assertEquals(0, w.ear.renewed);
    s.phone(false);
    w.elsewhere = true;
    s.phone(true);
    assertTrue(w.want.get().voices());
    assertEquals(1, w.ear.renewed);
    s.phone(true);
    assertEquals("nothing changed", 1, w.ear.renewed);
    s.phone(false);
    assertEquals(2, w.ear.renewed);
  }

  // ------------------------------------------------------------------ while the screen is recorded

  private List<String> texts() {
    return w.handed.stream().map(ChatSession.Turn::text).toList();
  }

  @Test
  public void anOverSaidWhileTheScreenIsRecordedDoesntSendWhatWasSaidBefore() {
    s.choose(0);
    w.sound = "I have two questions.";
    say("I have two questions.");
    w.pass(5000);
    s.screen("film", w.ear.length);
    w.sound = "And it stays there until the show is over.";
    say("And it stays there until the show is over.");
    s.screenOver("film", w.ear.length);
    w.pass(60_000);
    assertEquals("also once the recording is over", List.of(), texts());
    w.sound = "That was it. Over.";
    say("That was it, over.");
    w.pass(5000);
    assertEquals("the next one does", 1, w.handed.size());
    assertTrue(texts().get(0), texts().get(0).startsWith("I have two questions. That was it"));
  }

  @Test
  public void anOverSaidJustBeforeTheScreenIsRecordedStillSends() {
    justBefore("This one is done, over.");
  }

  @Test
  public void anOverMisheardJustBeforeTheScreenIsRecordedStillSends() {
    justBefore("This one is done, or");
  }

  private void justBefore(String live) {
    s.choose(0);
    w.sound = "This one is done. Over.";
    say(live);
    w.pass(300);
    s.screen("film", w.ear.length);
    for (int i = 0; i < 6; i++) say("Now look at this.");
    w.pass(5000);
    assertEquals(1, w.handed.size());
    assertTrue(texts().get(0), texts().get(0).startsWith("This one is done") && !texts().get(0).contains("over") && !texts().get(0).contains("look"));
    s.screenOver("film", w.ear.length);
    w.pass(60_000);
    assertEquals("what was said in it waits for its own Send", 1, w.handed.size());
  }

  @Test
  public void aServiceWithoutTimesWritesTheOverBeforeTheRecordingAtOnce() {
    overWrittenLate(300);
  }

  @Test
  public void aServiceWithoutTimesWritesTheOverBeforeTheRecordingASecondLate() {
    overWrittenLate(1200);
  }

  @Test
  public void aServiceWithoutTimesWritesTheOverBeforeTheRecordingLate() {
    overWrittenLate(2500);
  }

  private void overWrittenLate(int late) {
    s.choose(0);
    w.sound = "This one is done. Over.";
    voice(1500);
    s.screen("film", w.ear.length);
    voice(late); // You talk on at once.
    untimed("This one is done, over.");
    voice(2000);
    untimed("Now look at this, over.");
    w.pass(5000);
    assertEquals(1, w.handed.size());
    assertTrue(texts().get(0), texts().get(0).startsWith("This one is done"));
    Chat.Item last = items().get(items().size() - 1);
    assertEquals("what was said in it waits for its own Send", "film", last.video);
    assertEquals(Chat.Sent.NO, last.sent);
  }

  private void voice(int ms) {
    for (int i = 0; i < ms; i += 100) {
      s.audio(new byte[100 * LiveSpeech.BYTES_PER_MS], 100 * LiveSpeech.BYTES_PER_MS, true, true, true, false);
      w.pass(100);
    }
  }

  private void untimed(String text) {
    w.ear.written = w.ear.length;
    s.line(new LiveSpeech.Line(text, "de", "", null, -1, -1));
  }

  @Test
  public void whatIsSaidWhileTheScreenIsRecordedGoesOnlyWithItsSend() {
    s.choose(0);
    say("Look at my order.");
    s.screen("film", w.ear.length);
    say("Here, this one. Over.");
    w.pass(60_000);
    assertEquals("the send word sends nothing of it", List.of(), w.handed);
    s.every(10);
    say("And this.");
    w.pass(60_000);
    assertEquals("nor does the clock", List.of(), w.handed);
    s.every(0);
    s.screenOver("film", w.ear.length);
    w.pass(60_000);
    assertEquals(List.of(), w.handed);
    s.sendScreen("film", 2000, "Screen recording");
    w.pass(3000);
    assertEquals(List.of("Look at my order. Here, this one. Over. And this."), texts());
    assertEquals("film", w.handed.get(0).video());
    assertEquals(2000, items().get(items().size() - 1).videoMs);
    assertEquals("", s.sendingScreen());
  }

  @Test
  public void theTalkGoesOnWhileItWaits() {
    s.choose(0);
    s.screen("film", 0);
    say("In the picture.");
    s.screenOver("film", w.ear.length);
    say("Something else. Over.");
    w.pass(4000);
    assertEquals(List.of("Something else."), texts());
    assertEquals("", w.handed.get(0).video());
    s.aloud(true);
    s.answer("rec-1", 0, 1, "An answer.", false, false);
    w.pass(5000);
    assertEquals("the answer to it is read: what is kept back is no turn of yours any more", 1, w.spoken.size());
    s.sendScreen("film", 1000, "Screen recording");
    w.pass(3000);
    assertEquals("In the picture.", w.handed.get(1).text());
  }

  @Test
  public void sendBesideItTakesOnlyWhatWasSaidBefore() {
    s.choose(0);
    say("Before.");
    s.screen("film", w.ear.length);
    say("During.");
    s.send();
    w.pass(3000);
    assertEquals(List.of("Before."), texts());
  }

  @Test
  public void deletedItsWordsStayAndGoNowhere() {
    s.choose(0);
    s.screen("film", 0);
    say("Not for anybody.");
    s.screenOver("film", w.ear.length);
    say("This is. Over.");
    w.pass(4000);
    s.send();
    w.pass(4000);
    assertEquals(List.of("This is."), texts());
    assertEquals("Not for anybody.", items().get(0).text);
    assertTrue(items().get(0).kept);
    assertEquals(Chat.Sent.NO, items().get(0).sent);
    assertTrue("also once it was saved and read", Chat.from(s.view().chat().json()).items.get(0).kept);
  }

  @Test
  public void withoutAWordTheRecordingGoesAlone() {
    s.choose(0);
    s.screen("film", 0);
    s.screenOver("film", 9000);
    s.sendScreen("film", 9000, "Screen recording · 0:09");
    w.pass(3000);
    assertEquals(List.of(""), texts());
    assertEquals("film", w.handed.get(0).video());
    assertEquals("Screen recording · 0:09", items().get(0).text);
    assertEquals(Chat.Sent.SENDING, items().get(0).sent);
  }

  @Test
  public void aStretchWithoutLiveTextIsCutWhereTheScreenBeganAndEnded() {
    s.choose(0);
    w.ear.length = 30_000;
    s.screen("film", 10_000);
    s.screenOver("film", 20_000);
    s.lost(5_000, 30_000);
    assertEquals(List.of("5000-10000 false", "10000-20000 true", "20000-30000 false"), items().stream().map(i -> i.from + "-" + i.to + " " + i.kept).toList());
    assertEquals("film", items().get(1).video);
  }

  @Test
  public void stopSendsTheRestAndNotTheRecording() {
    s.choose(0);
    s.screen("film", 0);
    say("During.");
    s.stop();
    s.drained(true);
    assertTrue(w.over);
    assertEquals(List.of(), w.handed);
    assertTrue(items().get(0).kept);
    assertEquals(List.of(), s.view().chat().unsent());
    assertEquals(1, s.view().chat().unsent("film").size());
  }

  @Test
  public void aLineWithoutTimesBelongsWhereItsWordsWere() {
    s.choose(0);
    say("Before.");
    s.screen("film", 1000);
    w.ear.length = 4000;
    s.line(new LiveSpeech.Line("One two three", "de", "", null, -1, 3800));
    s.screenOver("film", 4000);
    w.ear.length = 30_000;
    s.line(new LiveSpeech.Line("Much later", "de", "", null, -1, 29_000));
    assertEquals(List.of(false, true, false), items().stream().map(i -> i.kept).toList());
    assertTrue(items().get(1).from >= 1000 && items().get(1).from < 3000);
  }
}
