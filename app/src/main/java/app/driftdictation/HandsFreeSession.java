package app.driftdictation;

import static app.driftdictation.I18n.tr;

import app.driftdictation.CallSounds.Sound;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One hands-free call, without Android: microphone frames go in, messages to the assistant and replies
 * to read aloud come out. It's strictly turn-based, with an open floor: when nobody holds the turn,
 * whoever starts first gets it.
 *
 * <ul>
 *   <li>You take the floor by speaking (the segmenter's three layers decide what counts). You hold
 *       it while you talk, while your words are written down, and while you have unsent text,
 *       until the message goes or your turn comes to nothing. Only the send word (Jev checks it
 *       was meant; it acts after sendQuietMs of quiet with no word added), Send now or the call's
 *       end send it: a pause never does, however long, since you may only be thinking. A silence
 *       doesn't end the call either: only your end words or hanging up do.
 *   <li>A reply arriving on an open floor is read aloud, as call audio the phone's echo
 *       cancellation removes from the microphone; a sound over it stops it only once
 *       BARGE_WORDS words of yours are heard in it (between the pieces of one answer too: a sound
 *       doesn't hold the next one), and the microphone is off a moment after it.
 *   <li>Never over you, no queue: your turn starts with BARGE_WORDS words of yours; a sound before
 *       that holds a reply LIVE_LAG_MS at most. Once your turn has words, every reply not played
 *       yet is dropped (also one arriving meanwhile), never played later, and noted in your next
 *       message. Only replies to your newest message play. Your next message (or the call's end)
 *       tells the assistant how far you heard and what didn't play, so it says again what still
 *       matters.
 *   <li>Every decision it makes is a reason on screen ({@link #reasons}), in plain words, and in
 *       the log; a few moments get a quiet sound ({@link Cue}).
 * </ul>
 *
 * HandsFreeService wires it to the microphone, the link and the voice.
 */
final class HandsFreeSession {
  enum State {
    LISTENING,
    READING,
    ENDED
  }

  /**
   * What the screen shows, and nothing else: you can talk, your message is on its way, the assistant
   * has it, or a reply is read.
   */
  enum Phase {
    LISTENING,
    SENDING,
    WORKING,
    READING
  }

  /** Who holds the turn. */
  enum Floor {
    OPEN,
    YOU,
    ASSISTANT
  }

  /** What's happening right now, in more detail than Phase: the live line on screen. */
  enum Live {
    LISTENING,
    HEARING,
    WRITING,
    WAITING_SEND,
    SENDING,
    SENT,
    WAITING_REPLY,
    REPLY_WAITING,
    REPLY_COMING,
    PLAYING,
    MUTED,
    ENDED
  }

  /** The moments that get a quiet sound. */
  enum Cue {
    HEARD,
    SENT,
    REPLY,
    FAILED
  }

  /** A decision and its reason, as shown on screen; times counts the same one in a row. */
  record Reason(long at, String text, int times) {}

  /**
   * What the microphone hears right now, for the meter on screen: quiet, a sound that doesn't count
   * as your speech (too quiet against the background, or too short so far), or your voice.
   */
  enum Hearing {
    QUIET,
    SOUND,
    VOICE
  }

  /**
   * The last words heard, for the call bar: your unsent words (counted), or what live
   * transcription hears while none of it counts as your speech (not counted: noise, the radio, or
   * your voice too quiet against the background).
   */
  record Heard(String words, boolean counted) {}

  /**
   * With live transcription, this much of your speech (as the segmenter counts it) with no words
   * coming back says so on screen: it isn't working, or what counts as speech is noise.
   */
  static final long NO_WORDS_MS = 5000;

  /** The live line says it hears you while your voice stopped less than this long ago. */
  static final long HEARING_MS = 700;

  /** How fast the meter falls back after a loud frame (each 20 ms frame: half in about 130 ms). */
  static final double METER_FALL = 0.9;

  /** How long the screen says Sent ✓ after a message went. */
  static final long SENT_SHOWN_MS = 3000;

  /** While a sound plays (and a moment after) the microphone can't start your speech with it. */
  static final int CUE_MS = 300;

  /** About how long a spoken notice ("No internet connection.") plays: its echo isn't your speech. */
  static final long NOTICE_MS = 2000;

  /** How many reasons the screen keeps. */
  static final int REASONS = 8;

  /** A message counts as being worked on until its answer is complete, or this long. */
  static final long WORKING_MS = 10 * 60_000;

  /** After a reply is read the microphone stays off this long, so its last word isn't caught. */
  static final long TAIL_MS = 800;

  /**
   * A reply's audio has to start this soon after the floor
   * is taken, and end this long after its own length, or the reading is given up and listening
   * resumes. The audio is fetched before, while the floor is still open.
   */
  static final long START_MS = 6000, OVERRUN_MS = 3000;

  /**
   * Past its length a reply keeps playing as long as the voice says audio is coming out; only one
   * that stalls, or plays this long in all, is given up.
   */
  static final long READING_CAP_MS = 10 * 60_000;

  /**
   * Talking while a reply plays (barge-in): replies are call audio, so the phone's echo
   * cancellation takes them out of the microphone, and the microphone's frames go to the
   * segmenter as when listening. This much of your speech (by its level and gate rules, without
   * the short-burst rule: a clatter isn't you) stops the reply at once; what you say goes on as
   * your turn, and the rest of the reply waits (from the sentence it stopped in): dropped once
   * your message goes (which then says how far you heard), played if your turn comes to nothing.
   */
  static final int BARGE_MS = 300;

  /**
   * A sound over a reply only stops it once this many words of yours are heard in it: noise in the
   * room is no interruption. Fillers (um, hmm) and words of the reply around where it's playing
   * (its echo) don't count. With live transcription the words come from it (the microphone goes to
   * it while a sound is going on); without it, the sound is written down every PROBE_MS while it
   * goes on, and once it ends.
   */
  static final int BARGE_WORDS = 2;
  /** How long live text may lag the voice: a reply waits this long at the start of a sound. */
  static final long LIVE_LAG_MS = 3000;

  static final long PROBE_MS = 1500, PROBE_TAIL_MS = 4000;

  /** At most this many sounds over one reply are written down to check (it's paid per minute). */
  static final int MAX_PROBES = 20;

  /** What speech models write for noise: not words of yours. */
  static final java.util.Set<String> NOISE_TEXTS = java.util.Set.of("thanks for watching", "thank you for watching", "thank you", "you", "bye");

  /** Filler sounds that aren't words of yours, for BARGE_WORDS. */
  static final java.util.Set<String> FILLERS =
      java.util.Set.of("um", "umm", "uh", "uhh", "uhm", "hm", "hmm", "mm", "mmm", "mhm", "ah", "ahh", "oh", "er", "erm", "eh", "huh");

  /** Once you hold the floor, a stretch this short still counts ("Over." on its own). */
  static final int SHORT_MS = 200;

  interface Transcriber {
    /** The text of a WAV file; throws when the speech model fails. */
    String transcribe(byte[] wav) throws Exception;
  }

  /**
   * Is your turn done? Asked at each longer pause with everything you said in it so far (Jev).
   * Throws when it can't tell (failed, too slow).
   */
  interface Judge {
    /** ending: the send-word candidate at the very end and the pauses around it (Ending.NONE: none). */
    Verdict judge(String said, Ending ending) throws Exception;
  }

  /**
   * What Jev hears about the end of what you said: the send-word candidate at the very end (as
   * heard: "or" may be "over"; "" none), the silence before it (from live transcription's word
   * times) and the quiet since (null: not known).
   */
  record Ending(String candidate, Double pauseBeforeMs, Double quietAfterMs) {
    static final Ending NONE = new Ending("", null, null);
  }

  /**
   * Live transcription (StreamingSpeech): the microphone's audio streams to a speech model while
   * you talk and its text comes back as you speak, so a send phrase sends at once and nothing waits
   * for writing down. Without it (or once it fails) your turn's audio is written down at the pauses.
   */
  interface LiveText {
    /** A 20 ms frame of what the microphone hears (silence while a reply plays). */
    void audio(byte[] frame);

    /** You're speaking: it's to be open (it closes itself after a while without speech). */
    void speech();

    /** The turn's text so far: final, then what's still live. */
    String text();

    /**
     * The turn's text once the model has finished what's live (asked to, at once), waited for at
     * most waitMs; the next turn starts after it. Throws once it failed.
     */
    String take(long waitMs) throws Exception;

    /** The turn so far is dropped (it came to nothing); the next starts now. */
    void discard();

    boolean working();

    /** The silence before the last word heard, in ms (from the provider's word times); null unknown. */
    default Double gapBeforeLastWord() {
      return null;
    }

    /** Lost its connection and connecting again: words said now may be missing. */
    default boolean reconnecting() {
      return false;
    }

    /**
     * on: the next connection starts clean, and the missing part, written down by a non-streaming
     * model, is joined to what comes after: the audio kept while it was closed isn't sent and
     * nothing of earlier connections is in its text, since the session writes that part down from
     * its own audio; a connection open now is closed, so what it may have missed is written down
     * too. It tells the session once that clean connection is open (liveOpened). off: as before.
     */
    default void cleanStart(boolean on) {}

    /**
     * The session cut the turn here (on the recording thread, before the next frame): audio before
     * this isn't sent (the session writes it down), audio from now on is.
     */
    default void cutHere() {}

    /** Why it stopped working, in a few words. */
    String failure();

    void close();
  }

  /** The longest a turn's final text from live transcription is waited for (it took 0.1 to 0.4 s). */
  static final long TAKE_MS = 1500;

  /**
   * A send or end phrase is an ending, not a word of the sentence, once you've been quiet this
   * long after it with no word added (and Jev agrees). Said mid-sentence ("…when the two teams hand
   * over", "then we start over") the next words came within a second, also when Jev was sure (up to
   * 0.96); after a real send word they came 6 s or more later (macos/scripts/qa/turn-eval.js and
   * real calls). Without that quiet within PHRASE_WAIT_MS the phrase is left to your next pause.
   * Tests lower them.
   */
  static volatile long sendQuietMs = 1500, endQuietMs = 1500;
  static final long PHRASE_WAIT_MS = 3000;

  /**
   * A turn of this many seconds of speech with fewer words a second than this in the live text
   * looks stalled (ElevenLabs once stuck on "Mm." for 30 s): it's written down from its audio.
   */
  static final double STALL_SECONDS = 4, STALL_WORDS_PER_SECOND = 0.3;

  /** The floor open this long with no speech: words the live text has (noise, a TV) are dropped. */
  static final long STRAY_MS = 3000;

  /**
   * Jev's answer: where you are (over, question, request, end, unfinished, more), how sure it is
   * that the turn is done and that you want to end the call, and what asking cost (null unknown).
   */
  record Verdict(String choice, double send, double end, java.math.BigDecimal cost) {}

  /**
   * At this probability Jev confirms an end word is a goodbye: the call ends. When Jev can't
   * answer nothing is sent or ended (the words decide only without Jev; the send word said twice
   * goes).
   */
  static final double END_AT = 0.8;

  /**
   * A turn ending with a send word (as heard: "or" for "over" too) goes when Jev, told about it and
   * the pauses around it, is at least this sure it was meant to send. Said twice or more in a row
   * ("Over. Over.") it goes without asking Jev. On 99 labelled turns from recorded calls and dictations
   * (macos/scripts/qa/turn-eval.js) 0.6 sent 56 of 62 and misfired on 3 of 37; the earlier rule
   * (send unless under 0.3, exact "over" only) sent 52 and misfired on 4.
   */
  static final double PHRASE_SEND_AT = 0.6;

  /** Whether a turn's text ends with the send word said twice or more in a row. */
  boolean repeatedSend(String text) {
    // Exact send words only: a mishearing ("…the tickets by post or") always goes to Jev.
    return HandsFree.endings(text, sendWords) >= 2;
  }

  /** A message of yours: what you said, and which items you didn't hear to their end (and how far). last: your last words, after the end. */
  record Message(String request, String text, List<LinkClient.Missed> missed, boolean last) {}

  interface Sender {
    /** A new ID, for a message about to go: it counts as ours from then on. */
    default String newRequest() {
      return LinkClient.newId();
    }

    /** Puts it where it goes by itself from now on, also after a restart. False: it couldn't be stored. */
    default boolean keep(Message m) {
      return false;
    }

    /** Sends it and waits until it's there. LinkClient.Later: not yet; one that was kept goes by itself. */
    void send(Message m) throws Exception;

    /** One that was refused is in the turn again (its words are kept there). */
    default void back(String request) {}

    /** One that was refused once the call was over: it's nobody's now but the sender's. */
    default void leave(String request) {}

    /** The app reads this item aloud now; you heard it to its end. */
    default void reading(long n) {}

    default void heard(long n) {}
  }

  interface Speaker {
    /**
     * Gets a reply ready to play, such as fetching its audio (on a background thread; may be slow).
     * Never throws: what it returns may simply play with a fallback voice.
     */
    Object prepare(String request, String text);

    /** Plays a prepared reply, telling the playback when audio started and when it ended. */
    void play(String request, String text, Object prepared, Playback playback);

    /** Is audio of the reply still coming out (for the watchdog)? */
    default boolean playing() {
      return false;
    }


    /** How many characters of the reply's text have been played (heard) so far. */
    default int heardChars() {
      return 0;
    }

    /** A prepared reply that won't be played (the call ended): whatever it still fetches stops. */
    default void drop(Object prepared) {}

    void stop();
  }

  interface Playback {
    /** Audio is coming out; it will take about this long. */
    void started(long durationMs);

    /** It's over: played to the end, or failed or stopped (played false). */
    void ended(boolean played);
  }

  /** A reply waiting to be read: being prepared until ready. */
  private static final class Held {
    final String request, text;
    volatile Object prepared;
    volatile boolean ready;
    /** Why it waited was shown (once per reason): told, and the last reason shown. */
    boolean told;
    String toldWhy;
    /** The seconds its voice has been fetched for, as last shown (0: not shown). */
    long voiceShown;
    /** Tries to play it that failed before (its voice fetched afresh each time). */
    int failures;
    /** When it arrived and when its voice was ready, for the timings in the log. */
    final long arrived;
    volatile long readyAt;
    /** Not to be played (an outdated reply, or the call ended): its voice, when it comes, is let go. */
    volatile boolean dropped;
    /** The number of the message it answers (0: none; see answers()). */
    int answers;
    /** The number of the item. */
    final long n;
    /** Nobody asked for it just now: it's no part of an answer. */
    final boolean news;

    Held(String request, String text, long n, boolean news, long arrived) {
      this.request = request;
      this.text = text;
      this.n = n;
      this.news = news;
      this.arrived = arrived;
    }
  }

  interface Listener {
    /** Something changed: floor, state, your text so far. */
    void changed();
  }

  final List<String> sendWords, endWords;
  /** The send words as the speech model may write them ("or" for "over"): candidates Jev judges. */
  final List<String> sendHeard;
  private final Transcriber transcriber;
  private final Sender sender;
  private final Speaker speaker;
  private final Listener listener;
  private final HandsFree.Segmenter segmenter;
  /**
   * Three queues, so nothing waits on what it doesn't need: work writes down what you say (in
   * order) and checks barge-ins; outbox delivers your messages (in order), so writing down
   * your next words never waits for that and a message never waits for transcription of words
   * that came after it; voices fetches the assistant's audio, each reply's at once.
   */
  private final ExecutorService work = Executors.newSingleThreadExecutor(),
      outbox = Executors.newSingleThreadExecutor(),
      voices = Executors.newCachedThreadPool(), // In parallel: a hanging voice never holds up the next reply's.
      speech = Executors.newCachedThreadPool();
  /** Live transcription, if it's on (set before the call starts). */
  volatile LiveText live;
  /** The live text was taken for stuck this turn and proved right: not judged stuck again. */
  private volatile boolean stallCleared;

  /** This turn is written down from its audio: its live text looked stalled. */
  private volatile boolean batchTurn;
  /**
   * The turn has audio live transcription missed (its connection was lost, there was no internet,
   * or it was connecting again when you started): kept, and nothing is decided on it (no send word
   * acts, a pause decides nothing) until a clean connection is open again; then the turn so far is
   * written down from its audio (catchUpNow) and live text goes on after it.
   */
  private volatile boolean catchUp;
  /** When catchUp began (for the log and the screen), and when its writing down was last tried. */
  private volatile long catchUpSince, catchUpTriedAt;
  /** The catch-up's writing down failed (said once per catch-up, with a sound). */
  private volatile boolean catchUpFailed, catchUpFailedSaid;

  /** Your turn is kept for live transcription (a catch-up is pending). */
  boolean catchingUp() {
    return catchUp;
  }

  /** A catch-up whose writing down failed is tried again this often while you're quiet. */
  static final long CATCH_UP_RETRY_MS = 10_000;
  /** A clean connection opened: the turn is cut there at the next frame (catchUpNow follows). */
  private volatile boolean cutPending;
  /** The stretch ended by the cut: it ends the audio catchUpNow writes down. */
  private volatile boolean cutting;
  /** The clean connection opened and the turn was cut: the parts before it are written down. */
  private volatile boolean cut;
  /** How many of the turn's parts lie before the cut (live text has what's after it). */
  private int cutParts;
  /** Counts catch-ups and their restarts (lost again): a cut is only made for the current one. */
  private int catchUpGen;
  /** The catchUpGen the open clean connection (cutPending) is for. */
  private volatile int cutGen;
  /** A send phrase heard in the live text is being acted on (and when it was heard, for the log). */
  private volatile boolean keyword;
  private volatile long keywordAt;
  /** When you last ended a turn (the send word was heard, or Send pressed), and per message: from there on you wait. */
  private volatile long overAt;
  /** When your voice stopped before the check running now: your turn's end when the send word is recognised at a pause. */
  private volatile long quietAt;
  private final java.util.Map<String, Long> overOf = new java.util.concurrent.ConcurrentHashMap<>();

  /** When the turn of the message with this request ID was over. */
  long overAt(String request) {
    return overOf.getOrDefault(request, clock.getAsLong());
  }

  /**
   * The words of a message that failed go with the next one handed over: its wait counts from the
   * first one's end, and its tries go on from there (0: nothing failed). Under this object's lock.
   */
  private long missedSince;
  private int missedTries;
  private final java.util.Map<String, Integer> triesOf = new java.util.concurrent.ConcurrentHashMap<>();

  /** Which try the message with this request ID is for the words it carries. */
  int tries(String request) {
    return triesOf.getOrDefault(request, 1);
  }

  /**
   * A phrase came while one was being checked ("Over. Over." while Jev was still asked about the
   * first): once that check ends without a send, the live text as it is then is checked again.
   */
  private volatile boolean phraseAgain;
  /** The stretch of speech going on when a send phrase sent the turn: its audio was in that message. */
  private volatile boolean dropStretch;
  /** Sound went with words taken from live transcription; more of its words may still come, only there (takeRest). */
  private volatile boolean restDue;
  /** When you started speaking in this turn, and whether its first live words were logged. */
  private volatile long turnSpeechAt;
  /** When the stretch of speech going on started (each one). */
  private volatile long stretchAt;
  /**
   * You started talking since your latest message was handed over (a new turn): every reply not
   * played yet is dropped, and one arriving now is too. Cleared when your next message goes.
   */
  private volatile boolean newTurn;
  private volatile boolean firstWordsLogged;
  /**
   * Sounds over the reply being read (BARGE_WORDS): overLive, they go to live transcription (its
   * text was empty as the reply began), else they're written down to check; overFed, the sound
   * going on is going to it; overHeard, some did in this reading. overParts: sounds over it that
   * ended before their words decided (yours, if they do). overProbing, overProbed: a check being
   * written down, and how much of the sound going on was.
   */
  private volatile boolean overLive, overFed, overHeard, overProbing, overTold, overFailTold;
  private volatile int overProbes;
  private volatile int overProbed;
  private final List<byte[]> overParts = new ArrayList<>();
  /** Those of overParts whose words are still being written down (under its lock; arrays are equal by identity). */
  private final java.util.Set<byte[]> overChecking = new java.util.HashSet<>();
  /** How many of overParts, at their end, are pieces of the sound still going on. */
  private int overGoing;
  private volatile String overLogged = "";
  /**
   * A sound goes on into the next piece of an answer (playOn): the piece before, as its echo comes
   * late, and the words live text had long before, which aren't an interruption of this one.
   */
  private volatile String overBefore = "", overOld = "", overText = "";
  private volatile long overTextAt;
  /** Was the reading before overLive: then what live text has came over it. */
  private volatile boolean overWas;
  /** The first reading the sound going on was over: what is written down of it counts for all since. */
  private volatile int overFrom;
  /** The piece read last. */
  private volatile String readText = "";
  /** When the sound going on began to count as speech, also over a reply. */
  private volatile long soundAt;
  /** You talked over a reply and no stretch of yours has been checked since: the next one ending is. */
  private volatile boolean bargeUnchecked;
  private static final byte[] SILENCE = new byte[640];
  /** The microphone's level for the meter: the loudest recent frame, falling back fast. */
  private volatile double meterLevel;
  /**
   * Your voice since live transcription's words last changed, in ms: the microphone's thread adds
   * to it, words and the turn's end reset it.
   */
  private final java.util.concurrent.atomic.AtomicLong speechSinceWords = new java.util.concurrent.atomic.AtomicLong();
  /** The live text when it last brought words: a repeat of it isn't new words. */
  private volatile String wordsSeen = "";
  /** The send or end word a running phrase check is about (for the live line). */
  private volatile String phraseWord = "";

  /**
   * Your turn: nothing is written down while you talk. Its audio is collected part by part (a
   * part ends at a longer pause, so in silence); at each such pause only the parts that are new
   * since the last check are written down, and the judge (Jev) is asked about the whole turn so
   * far: whether you're done. Null judge: the send and end words.
   */
  volatile Judge judge;
  /** The audio of this turn's parts, in order (under its lock), and what changes it counts. */
  private final List<Sound> turnAudio = new ArrayList<>();
  /** Where it's kept: in files too in a real call (HandsFreeService sets it before the first frame). */
  volatile CallSounds sounds = new CallSounds(null);
  /** The pieces of the stretch going on that are in the turn already (under turnAudio's lock). */
  private final List<Sound> stretchParts = new ArrayList<>();
  /** After the end: the sound of your last words until their text is known (under turnAudio's lock). */
  private List<Sound> endAudio = List.of();
  /** The texts of messages on their way, until they are stored to go or there (under turnAudio's lock). */
  private final List<String> carried = new ArrayList<>();
  private int turnVersion;
  /**
   * What each part said, once written down (under turnAudio's lock; by identity): a later check
   * only writes down the parts that are new. Parts written down together have their text on the
   * last of them ("" on the others).
   */
  private final java.util.Map<Sound, String> written = new java.util.IdentityHashMap<>();
  /**
   * The whole turn written down in one pass, started at a check alongside the new part (under
   * turnAudio's lock): what's sent. A part written down on its own misses the words around it, and
   * got words at its edges wrong (on real recordings, sometimes changing the meaning); the parts'
   * text is only for the screen and for Jev.
   */
  private Whole whole;

  /** A pass over a turn's parts in one, running in the background. */
  private static final class Whole {
    final List<Sound> parts;
    final long started;
    volatile long done;
    java.util.concurrent.Future<String> text;

    Whole(List<Sound> parts, long started) {
      this.parts = parts;
      this.started = started;
    }
  }
  /** Words of your turn said over a reply (written down then): they come before its audio. */
  private volatile String turnPrefix = "";
  /** Writing down took this long: shown as slow. */
  static final long SLOW_WRITING_MS = 4000;

  /** Writing down a turn is given up after this long and tried once more. */
  static volatile long writeTimeoutMs = 6000;
  /** The time writing down may take grows with the audio: this much per second of it. */
  static final long WRITE_MS_PER_SECOND = 150;

  /** What a running check is doing: "writing" (the speech model) or "asking" (Jev); "" none. */
  private volatile String checkStep = "";
  /** A check (writing down, then Jev) started (for the live line's seconds), 0 when none runs. */
  private volatile long writingSince;

  /** The check running on the work queue: since when, why, on which thread (stuckCheck). */
  private volatile long checkSince, stuckSaid;

  private volatile String checkWhy = "";
  private volatile Thread checkThread;

  /** Beyond its own limits (writing down twice, the whole pass, Jev): more than this is stuck. */
  static final long STUCK_EXTRA_MS = 20_000;

  /**
   * Each tick: a check running far longer than all its limits allow is said, on screen with a
   * sound and in the log with where it waits (Send once sat in "writing down" for 3 minutes with
   * nothing in the log). Your words stay kept; hanging up writes them down and sends them on a path
   * of its own.
   */
  private void stuckCheck(long now) {
    long since = checkSince;
    if (since <= 0 || stuckSaid == since) return;
    long bytes;
    synchronized (turnAudio) {
      bytes = bytes(turnAudio);
    }
    long limit = 3 * (writeTimeoutMs + bytes * WRITE_MS_PER_SECOND / AudioFiles.BYTES_PER_SECOND) + STUCK_EXTRA_MS;
    if (now - since < limit) return;
    stuckSaid = since;
    StringBuilder at = new StringBuilder();
    Thread t = checkThread;
    if (t != null)
      for (StackTraceElement e : t.getStackTrace()) {
        if (at.length() > 900) break;
        at.append(at.length() == 0 ? "" : " < ").append(e.getClassName().replace("app.driftdictation.", "")).append('.').append(e.getMethodName()).append(':').append(e.getLineNumber());
      }
    log(String.format(java.util.Locale.ROOT, "the check (%s) is stuck: %d s, its limits allow %d s; it waits at %s", checkWhy, (now - since) / 1000, limit / 1000, at));
    reason("Writing down is stuck (%1$d s, longer than its limits allow): your words are kept; hanging up writes them down and sends them", (now - since) / 1000);
    cue(Cue.FAILED);
    listener.changed();
  }
  /** Messages handed to the outbox and not delivered yet. */
  private final AtomicInteger outgoing = new AtomicInteger();
  /** Replies waiting to be read: once their voice is ready, the one playing ends, or your message went. */
  private final ArrayDeque<Held> held = new ArrayDeque<>();
  /**
   * A note for your next message; claimedBy is the number of the message on its way with it (0:
   * none): removed once that one is delivered, free again if it couldn't be sent.
   */
  private static final class Note {
    final long n;

    /** The words you heard of it ("" none). */
    final String upTo;
    int claimedBy;

    Note(long n, String upTo) {
      this.n = n;
      this.upTo = upTo;
    }
  }

  /** Notes about replies you didn't hear (their reading failed, or you talked over them). */
  private final List<Note> unheard = new ArrayList<>();
  /** Replies dropped unplayed (you started a new turn), not yet told with a message that went. */
  private final List<Note> outdated = new ArrayList<>();
  /**
   * Messages handed to the outbox so far (each one's number), and each request's number. A reply to
   * an older message than the latest handed over is dropped.
   */
  private int handedOff;
  /** The message whose answer you talked over: what else comes of that answer is dropped too. */
  private int stoppedAnswer;
  /** When the latest message was handed over. */
  private volatile long handedAt = Long.MIN_VALUE / 2;
  private final java.util.Map<String, Integer> requestNumber = new java.util.HashMap<>();
  /** The latest decisions with their reasons, oldest first (under its own lock). */
  private final ArrayDeque<Reason> reasons = new ArrayDeque<>();
  private final List<String> requests = new ArrayList<>();
  /** Messages whose answer is complete (or won't come), and those that brought text to insert. */
  private final java.util.Set<String> finished = new java.util.HashSet<>(), inserts = new java.util.HashSet<>();
  /** Request → {replies so far, sent at}, while its answer isn't complete. */
  private final java.util.Map<String, long[]> working = new java.util.HashMap<>();
  /** Checks of your turn (writing down, Jev) queued or running. */
  private final AtomicInteger transcribing = new AtomicInteger();
  private volatile State state = State.LISTENING;
  private volatile String pending = "", status = "", error = "", reply = "";
  private volatile boolean sendAfterFlush, takenByYou;
  /**
   * Send was pressed and your message hasn't gone yet (what you said may still be written down):
   * the screen says Sending… at once, and pressing again does nothing.
   */
  private volatile boolean sendPressed;
  /** When your last message went: a press right after it belongs to it, not to what follows. */
  private volatile long sentAt = Long.MIN_VALUE / 2;
  /** A press this soon after a message went is taken as a repeated press for that message. */
  static final long REPRESS_MS = 1500;
  private volatile long mutedUntil, deliveredAt = Long.MIN_VALUE / 2;
  /** Until when a sound of ours may be in the microphone's frames. */
  private volatile long cueUntil;
  /** A sound was heard while the microphone was paused after a reply (said once per reply). */
  private volatile boolean tailHeard;
  private int sinceCheck, sinceSaved;
  private static final int SAVE_FRAMES = 1000 / HandsFree.Segmenter.FRAME_MS;
  private volatile java.util.function.Consumer<String> events = e -> {};
  /** Plays a sound, true if it did; HandsFreeService's are quiet and short, and may be off. */
  volatile java.util.function.Predicate<Cue> cues = c -> false;
  /** Says a short notice aloud in a voice that needs no internet (Android's). */
  volatile java.util.function.Consumer<String> say = t -> {};
  /** No internet connection (connection()): what you say waits for it. */
  private volatile boolean offline;
  /** Send was pressed while offline: it goes once the connection is back. */
  private volatile boolean sendWhenOnline;
  /** The turn has audio kept while offline: live transcription never heard it. */
  private volatile boolean keptOffline;
  private int reading, sent;
  private Held current;
  private boolean playing;
  private long readingDeadline, readingSince;
  private final int pauseFrames;
  private final double gate;
  /** The time; tests set their own. */
  java.util.function.LongSupplier clock = System::currentTimeMillis;

  HandsFreeSession(
      int pauseMs,
      List<String> sendWords,
      List<String> endWords,
      Transcriber transcriber,
      Sender sender,
      Speaker speaker,
      Listener listener) {
    this(pauseMs, HandsFree.DEFAULT_TAKE_MS, HandsFree.DEFAULT_GATE, HandsFree.LEVEL, sendWords, endWords, transcriber, sender, speaker, listener);
  }

  HandsFreeSession(
      int pauseMs,
      int takeMs,
      double gate,
      HandsFree.Detector detector,
      List<String> sendWords,
      List<String> endWords,
      Transcriber transcriber,
      Sender sender,
      Speaker speaker,
      Listener listener) {
    this.pauseFrames = Math.max(1, pauseMs / HandsFree.Segmenter.FRAME_MS);
    this.gate = gate;
    this.sendWords = sendWords;
    this.sendHeard = HandsFree.sendCandidates(sendWords);
    this.endWords = endWords;
    this.transcriber = transcriber;
    this.sender = sender;
    this.speaker = speaker;
    this.listener = listener;
    segmenter =
        new HandsFree.Segmenter(
            pauseMs,
            // Taking the floor needs takeMs of speech; once it's yours, short stretches count too.
            // Over a reply, BARGE_MS of your speech stops it.
            () -> state == State.READING ? BARGE_MS : floorIsYours() ? SHORT_MS : takeMs,
            gate,
            detector,
            new HandsFree.Segmenter.Listener() {
              public void segment(byte[] pcm) {
                if (state == State.READING) { // A sound over the reply: its words decide.
                  overStretch(pcm);
                  return;
                }
                bargeUnchecked = false;
                boolean follows = segmenter.following();
                synchronized (turnAudio) {
                  stretchParts.clear();
                }
                if (cutting) { // The cut for a catch-up (cutTurn): this stretch is the last before it.
                  cutting = false;
                  // Part of it may have gone with a send word already ("Over. Print it."): kept
                  // whole all the same; twice is better than lost.
                  dropStretch = false;
                  addPart(pcm, follows, true);
                  markCut();
                  if (sendAfterFlush) check("button"); // Send pressed at the same moment: it goes after.
                  return;
                }
                if (dropStretch && catchUp) {
                  // "Over. Print it." in one breath, and live transcription is away: what came after
                  // the send word is only in this audio. Kept whole (the part before it may come
                  // twice; never lost).
                  dropStretch = false;
                  log("the rest of the stretch with the phrase is kept from its audio: live transcription is away");
                  addPart(pcm, follows, true);
                  check(sendAfterFlush ? "button" : "pause");
                  return;
                }
                if (dropStretch) { // Its words were taken from live transcription (sent, or in the turn's words).
                  dropStretch = false;
                  LiveText heard = streaming() ? live : null;
                  if ((heard == null || heard.text().isEmpty()) && segmenter.voicedSinceMark() >= SHORT_MS) {
                    // You talked on after they were taken, and live transcription has no words for
                    // it: it's a part like any other.
                    int sent = Math.min(segmenter.marked(), pcm.length);
                    log(String.format(java.util.Locale.ROOT, "%.1f s of the stretch came after its words were taken: kept from its audio", (pcm.length - sent) / (double) AudioFiles.BYTES_PER_SECOND));
                    addPart(java.util.Arrays.copyOfRange(pcm, sent, pcm.length), false, true);
                    check(sendAfterFlush ? "button" : "pause");
                    return;
                  }
                  restDue = true;
                  sounds.dropGoing();
                  log(String.format(java.util.Locale.ROOT, "the rest of the stretch with the phrase (%.1f s) was taken from live transcription already", pcm.length / (double) AudioFiles.BYTES_PER_SECOND));
                  // What you said after the phrase in the same breath ("Over. Print it.") is in the
                  // live text only: it's your turn's, and this is a pause like any other.
                  if (streaming()) check("rest");
                  return;
                }
                overWas = false; // Your turn has it now, and its words in live text.
                addPart(pcm, follows, true);
                // A longer pause: is the turn done? With Send pressed: it goes, no question.
                check(sendAfterFlush ? "button" : "pause");
              }

              /** A long stretch was cut (you, or a TV, talk on): kept like any part, but nothing is decided. */
              public void piece(byte[] pcm) {
                boolean follows = segmenter.following();
                if (state == State.READING) {
                  synchronized (overParts) {
                    overParts.add(pcm);
                    overGoing++;
                  }
                  overProbed = 0;
                  return;
                }
                byte[] mine = pcm;
                if (dropStretch && !catchUp) {
                  // It went with a send word: what came before that is in the message; what came
                  // after is your turn's.
                  int sent = segmenter.marked();
                  if (sent > pcm.length) return; // All of it; the next piece has the rest.
                  mine = java.util.Arrays.copyOfRange(pcm, sent, pcm.length);
                  follows = false;
                }
                dropStretch = false;
                Sound part = addPart(mine, follows, true);
                boolean much = false;
                synchronized (turnAudio) {
                  if (part != null) stretchParts.add(part);
                  long fresh = 0;
                  for (Sound p : turnAudio) if (!written.containsKey(p)) fresh += p.length;
                  much = fresh > LONG_TURN_S * (long) AudioFiles.BYTES_PER_SECOND;
                }
                // Without live transcription a turn this long is written down as it goes on, so Send
                // doesn't wait for all of it.
                if (much && !streaming() && !catchUp && !offline) check("piece");
              }

              public void started(double level, double background) {
                soundAt = clock.getAsLong();
                if (state == State.READING) { // Loud as speech; only words stop a reply.
                  log(String.format(java.util.Locale.ROOT, "a sound over the reply (level %.0f, background %.0f): it plays on unless %d words of yours are heard in it", level, background, BARGE_WORDS));
                  return;
                }
                LiveText lt = live;
                if (lt != null && lt.reconnecting()) startCatchUp("is connecting again");
                boolean taking = !takenByYou;
                takenByYou = true;
                stretchAt = clock.getAsLong();
                // A new turn: over a reply (you interrupted it), or without live transcription.
                // With it, your first words start it (liveText): a TV or a cough doesn't.
                if (state == State.READING || !streaming()) startTurn("you started talking");
                if (taking) {
                  log(String.format(java.util.Locale.ROOT, "floor: you (level %.0f, background %.0f)", level, background));
                  cue(Cue.HEARD);
                  turnSpeechAt = clock.getAsLong();
                  firstWordsLogged = false;
                }
                listener.changed();
              }

              public void noise(int speechMs, double level, double background) {
                dropStretch = false; // That stretch didn't count: the next one is yours again.
                overProbed = 0;
                // You talked over a reply, and the stretch it was in didn't count by its level:
                // your words still are your turn, checked now.
                if (bargeUnchecked && state == State.LISTENING) {
                  bargeUnchecked = false;
                  check("pause");
                } else if (judgeAfterStretch && state == State.LISTENING) {
                  // The catch-up put its judgement off for this stretch: it was noise, judged now.
                  judgeAfterStretch = false;
                  check("pause");
                }
                log(String.format(java.util.Locale.ROOT, "noise ignored (%d ms, level %.0f, background %.0f)", speechMs, level, background));
                // Clicks are left out of the reasons; anything you might have meant is in. Not over a
                // reply: what's left of its echo would fill the list.
                if (speechMs >= 100 && state != State.READING)
                  reason("Didn't count as speech: too short (%1$d ms, %2$d ms needed)", speechMs, floorIsYours() ? SHORT_MS : takeMs);
                // Send now during a sound too short to count: what was said before still goes.
                if (sendAfterFlush) check("button");
              }

              public void tooQuiet(int ms, double level, double background) {
                log(String.format(java.util.Locale.ROOT, "too quiet to count (%d ms, level %.0f, background %.0f, gate ×%.1f)", ms, level, background, gate));
                if (state != State.READING) reason("Didn't count as speech: too quiet (level %1$.0f < %2$.1f× background %3$.0f)", level, gate, background);
              }
            });
    segmenter.cuts = true;
  }

  State state() {
    return state;
  }

  /** What you said since the last message. */
  String pending() {
    return pending;
  }

  /** The reply being read aloud, "" when none is. */
  String reply() {
    return reply;
  }

  /** The last thing that happened. */
  String status() {
    return status;
  }

  /** The last error (a part not written down, a message not sent), "" when the last try worked. */
  String error() {
    return error;
  }

  int sent() {
    return sent;
  }

  boolean speaking() {
    return segmenter.speaking();
  }

  /** A reply's audio is coming out. */
  synchronized boolean audioPlaying() {
    return state == State.READING && playing;
  }

  /** Replies waiting to be read. */
  synchronized int held() {
    return held.size();
  }

  /** What's happening right now, for the live line on screen, the call bar and the notification. */
  Live live() {
    if (state == State.ENDED) return Live.ENDED;
    long now = clock.getAsLong();
    boolean voiceReady;
    synchronized (this) {
      if (state == State.READING) return !playing ? Live.REPLY_COMING : Live.PLAYING;
      voiceReady = held.isEmpty() || held.peekFirst().ready;
    }
    if (now < mutedUntil) return Live.MUTED;
    // A send word or your pause being checked: shown even while the stretch it ended in goes on.
    String step = checkStep();
    if (step.equals("pause") || step.equals("asking")) return Live.WRITING;
    // Your voice now; a stretch goes on through the pause that ends it, which isn't hearing you.
    if (voiceNow()) return Live.HEARING;
    if (transcribing.get() > 0) return Live.WRITING;
    if (sendPressed || outgoing.get() > 0) return Live.SENDING;
    // A reply waiting behind your unsent words: the line says your words come first.
    boolean unsent = "unsent words".equals(yourTurn(now));
    if (held() > 0 && !unsent) return voiceReady ? Live.REPLY_WAITING : Live.REPLY_COMING;
    if (unsent || hasTurn() || !pending.isEmpty()) return Live.WAITING_SEND;
    if (segmenter.speaking()) return Live.HEARING;
    if (now - deliveredAt < SENT_SHOWN_MS) return Live.SENT;
    synchronized (this) {
      for (long[] w : working.values()) if (now - w[1] < WORKING_MS) return Live.WAITING_REPLY;
    }
    return Live.LISTENING;
  }

  /** What the microphone hears right now (the meter's colour). */
  Hearing hearing() {
    if (voiceNow()) return Hearing.VOICE;
    // The same "clearly there" as the segmenter's too-quiet report: above its minimum and half
    // again the background.
    return meterLevel > Math.max(600, segmenter.background() * 1.5) ? Hearing.SOUND : Hearing.QUIET;
  }

  /**
   * Your voice is heard now: speech, and not the pause that ends it (a stretch lasts through that
   * pause, 5 s by default).
   */
  private boolean voiceNow() {
    return segmenter.speaking() && segmenter.silentMs() < HEARING_MS;
  }

  /** The meter's height, 0 to 1: the microphone's recent level on a log scale (100 to 10,000). */
  double meter() {
    double l = meterLevel;
    return l <= 100 ? 0 : Math.min(1, (Math.log10(l) - 2) / 2);
  }

  /** The last few words heard (see Heard), or null when there are none. */
  Heard heard() {
    String p = pending;
    if (!p.isEmpty()) return new Heard(lastWords(p, HEARD_WORDS), true);
    LiveText l = live;
    if (l == null || !l.working() || state != State.LISTENING || batchTurn) return null;
    String t = l.text();
    return t.isEmpty() ? null : new Heard(lastWords(t, HEARD_WORDS), false);
  }

  /** How many of the last words the call bar shows. */
  static final int HEARD_WORDS = 8;

  /** Does live transcription bring your words as you speak (this turn)? Else they come at your pause. */
  boolean liveWords() {
    return streaming();
  }

  /** Who the call is with, for what is said and shown; set before the first frame. */
  volatile String name = tr("your assistant");

  /** Why the connection to the assistant is gone, "" while it's there (or being made); why the assistant itself can't be reached or pauses. */
  private volatile String gone = "", away = "";
  private volatile boolean goneTried = true;

  /** The connection to the assistant is gone, for longer than a moment (why); back: "". Shown for as long as it lasts. */
  void connectionGone(String why, boolean tried) {
    String before = gone;
    gone = why;
    goneTried = tried;
    if (before.equals(why)) return;
    if (before.isEmpty()) {
      reason("The connection to %1$s is gone (%2$s). What you say is kept and goes once it's back.", name, why);
      if (!offline) { // That was said already.
        cue(Cue.FAILED);
        notice(tr("The connection to %1$s is gone.", name));
      }
    } else if (why.isEmpty()) {
      reason("The connection to %1$s is back", name);
      if (!offline) notice(tr("The connection to %1$s is back", name));
    }
    listener.changed();
  }

  /** How far a message is on the other side: the assistant can't be reached just now or pauses, at a usage limit (why: the answer comes later by itself), or "" again. */
  void assistantAway(String why) {
    if (away.equals(why)) return;
    if (away.isEmpty()) reason("Waiting for %1$s: %2$s", name, why);
    away = why;
    listener.changed();
  }

  /** The phone's microphone was asked for, but Android gives the Bluetooth one: said once aloud (in a car nobody looks), and shown while it lasts. */
  private volatile boolean otherMicrophone;

  void microphoneNotAsAsked(boolean wrong) {
    if (wrong == otherMicrophone || state == State.ENDED) return;
    otherMicrophone = wrong;
    if (wrong) {
      reason("Your phone doesn't use its own microphone while the sound is on Bluetooth. The Bluetooth microphone is on.");
      notice(tr("The Bluetooth microphone is on."));
    }
    listener.changed();
  }

  /**
   * Why your words may not be coming through, in a few words, or "": live transcription failed or
   * has no key (the whole call), or it brought no words for NO_WORDS_MS of your speech.
   */
  String trouble() {
    if (sounds.failing()) return tr("What you say can't be stored: it's only in memory, and lost if the app stops");
    if (offline) return tr("No internet connection: what you say is kept, and goes once it's back");
    if (!gone.isEmpty()) return tr("The connection to %1$s is gone (%2$s). What you say is kept and goes once it's back.", name, gone);
    if (!away.isEmpty()) return tr("Waiting for %1$s: %2$s", name, away);
    if (catchUp && cut && catchUpFailed) return tr("Couldn't write down what you said: kept; tried again shortly, or press Send");
    if (catchUp) return tr("Live transcription is connecting again: what you say is kept and written down once it's back, or press Send");
    LiveText l = live;
    if (l != null && !l.working()) return tr("Live transcription failed: %1$s", l.failure());
    if (!liveOff.isEmpty()) return tr("Live transcription is off: no %1$s key (Settings → Hands-free)", liveOff);
    long ms = speechSinceWords.get();
    if (streaming() && ms >= NO_WORDS_MS) return tr("No words for %1$d s of sound: live transcription may not be working", ms / 1000);
    if (otherMicrophone) return tr("Your phone doesn't use its own microphone while the sound is on Bluetooth. The Bluetooth microphone is on.");
    return "";
  }

  /**
   * As trouble(), short, for the call bar; "" when there's none. A missing key isn't here: the
   * call bar says that in the call's first minute (liveOffRecent).
   */
  String troubleShort() {
    if (sounds.failing()) return tr("Storage full · words in memory");
    if (offline) return tr("No internet connection");
    if (!gone.isEmpty()) return goneTried ? tr("Connection gone · trying again") : tr("Connection gone · tap to see why");
    if (!away.isEmpty()) return tr("Waiting for %1$s", name);
    if (catchUp && cut && catchUpFailed) return tr("Writing down failed · kept");
    if (catchUp) return tr("Live text away · words kept");
    LiveText l = live;
    if (l != null && !l.working()) return tr("No live text · words at pauses");
    if (!liveOff.isEmpty()) return tr("Live off · no %1$s key", liveOff); // The whole call, not only its start.
    long ms = speechSinceWords.get();
    if (streaming() && ms >= NO_WORDS_MS) return tr("No words for %1$d s", ms / 1000);
    return "";
  }

  /** The send or end word a running check heard and waits for a pause after; "" otherwise. */
  String phraseWaiting() {
    return "pause".equals(checkStep()) ? phraseWord : "";
  }

  /** The text's last n words, "…" before them when there were more. */
  static String lastWords(String text, int n) {
    String[] w = text.trim().split("\\s+");
    return (w.length > n ? "…" : "") + String.join(" ", java.util.Arrays.copyOfRange(w, Math.max(0, w.length - n), w.length));
  }

  /** The latest decisions with their reasons, newest first. */
  List<Reason> reasons() {
    synchronized (reasons) {
      List<Reason> out = new ArrayList<>(reasons);
      java.util.Collections.reverse(out);
      return out;
    }
  }

  /**
   * A decision, with its reason in plain words: on screen (translated), and in the log (in
   * English). The same one again in a row counts up instead of filling the list.
   */
  void reason(String english, Object... args) {
    log("→ " + (args.length == 0 ? english : String.format(java.util.Locale.ROOT, english, args)));
    show(english, false, args);
  }

  /**
   * A reason that counts up while it lasts ("… (3 s)"): it takes the place of the last one when
   * that's the same reason, and is logged only the first time.
   */
  private void ongoing(String english, Object... args) {
    boolean first;
    synchronized (reasons) {
      first = !english.equals(lastReason);
    }
    if (first) log("→ " + String.format(java.util.Locale.ROOT, english, args));
    show(english, true, args);
  }

  /** The English of the last reason shown (under reasons' lock). */
  private String lastReason = "";

  private void show(String english, boolean inPlace, Object... args) {
    String text = tr(english, args);
    long now = clock.getAsLong();
    synchronized (reasons) {
      Reason last = reasons.peekLast();
      if (last != null && inPlace && english.equals(lastReason)) {
        reasons.removeLast();
        reasons.addLast(new Reason(now, text, 1));
      } else if (last != null && last.text().equals(text)) {
        reasons.removeLast();
        reasons.addLast(new Reason(now, text, last.times() + 1));
      } else reasons.addLast(new Reason(now, text, 1));
      lastReason = english;
      while (reasons.size() > REASONS) reasons.removeFirst();
    }
    listener.changed();
  }

  /**
   * A quiet sound; for CUE_MS the microphone's frames can't start your speech or a barge-in. Not
   * for HEARD: it plays while you're talking, and your speech goes on through it.
   */
  private void cue(Cue c) {
    try {
      if (cues.test(c) && c != Cue.HEARD) cueUntil = clock.getAsLong() + CUE_MS;
    } catch (RuntimeException ignored) {
      /* A sound is a help, not a must. */
    }
  }

  /** May a sound of ours be in the frame coming in now? */
  private boolean inCue() {
    return clock.getAsLong() < cueUntil;
  }

  /**
   * After the end, once the messages on their way are settled: the items you didn't hear to their
   * end that no message told of, and how far you heard them.
   */
  synchronized List<LinkClient.Missed> endMissed() {
    List<LinkClient.Missed> out = new ArrayList<>();
    for (Note n : unheard) if (n.claimedBy == 0) out.add(new LinkClient.Missed(n.n, n.upTo));
    for (Note n : outdated) if (n.claimedBy == 0) out.add(new LinkClient.Missed(n.n, n.upTo));
    return out;
  }

  /** Replies that couldn't be read, not yet noted in a message. */
  synchronized int unheard() {
    return unheard.size();
  }

  /** Is your turn going on: speaking, being written down, unsent text, or going out? */
  private boolean floorIsYours() {
    return takenByYou || segmenter.speaking() || transcribing.get() > 0 || hasTurn() || outgoing.get() > 0;
  }

  Floor floor() {
    if (state == State.READING) return Floor.ASSISTANT;
    return floorIsYours() ? Floor.YOU : Floor.OPEN;
  }

  Phase phase() {
    if (state == State.READING) return Phase.READING;
    if (outgoing.get() > 0 || sendPressed) return Phase.SENDING;
    if (floorIsYours()) return Phase.LISTENING;
    long now = clock.getAsLong();
    synchronized (this) {
      for (long[] w : working.values()) if (now - w[1] < WORKING_MS) return Phase.WORKING;
    }
    return Phase.LISTENING;
  }

  /** Each thing that happens, for the hands-free log (what went wrong in a turn). */
  void onEvent(java.util.function.Consumer<String> listener) {
    events = listener;
  }

  private void log(String event) {
    events.accept(event);
  }

  /** The request sent last in this call; "" before the first. */
  synchronized String lastRequest() {
    return requests.isEmpty() ? "" : requests.get(requests.size() - 1);
  }

  /** Is this one of the requests sent in this call? */
  synchronized boolean ours(String request) {
    return requests.contains(request);
  }

  /**
   * One 20 ms frame from the microphone (on the recording thread). While a reply plays it's
   * checked for you talking over it (barge-in); for TAIL_MS after a reply ended frames are dropped,
   * so its last word doesn't start your turn.
   */
  void frame(byte[] frame) {
    if (cutPending) {
      if (HandsFree.Segmenter.level(frame, frame.length) <= Math.max(600, segmenter.background() * gate)) cutQuietFrames++;
      else cutQuietFrames = 0;
      // At a gap between your words (not in one, which would be half written down from the audio
      // and half live), or after CUT_WAIT_MS all the same: from this frame on it's live text.
      boolean gap = cutQuietFrames >= CUT_GAP_FRAMES;
      if (gap || clock.getAsLong() - cutPendingSince >= CUT_WAIT_MS) {
        if (!gap) log("catch-up: no gap in your words for " + CUT_WAIT_MS / 1000 + " s: cut in mid-word, a word there may come out twice or garbled");
        cutQuietFrames = 0;
        cutTurn();
      }
    }
    boolean cue = inCue();
    meterLevel = Math.max(HandsFree.Segmenter.level(frame, frame.length), meterLevel * METER_FALL);
    LiveText l = live;
    if (l != null && l.working() && state != State.ENDED && state != State.READING) {
      // Live transcription hears everything you say (not only what the segmenter keeps); a
      // reply's tail is silence to it (its echo isn't you). Over a reply: bargeFrame.
      boolean quiet = clock.getAsLong() < mutedUntil;
      l.audio(quiet ? SILENCE : frame);
      if (segmenter.speaking()) l.speech();
    }
    if (state == State.READING) {
      bargeFrame(frame, cue);
      return;
    }
    if (state != State.LISTENING) return;
    long now = clock.getAsLong();
    if (now < mutedUntil) {
      if (!tailHeard && HandsFree.Segmenter.level(frame, frame.length) > Math.max(600, segmenter.background() * gate)) {
        tailHeard = true;
        reason("A sound right after the reply was ignored (mic paused)");
      }
      return;
    }
    // A sound of ours just played: it can't start a stretch of speech (one going on goes on).
    if (cue && !segmenter.candidate()) return;
    segmenter.frame(frame);
    // The stretch going on goes to its file every second: the app being killed loses no more.
    if (++sinceSaved >= SAVE_FRAMES) {
      sinceSaved = 0;
      synchronized (segmenter) { // In one step with takeLive: what went isn't added after it.
        if (segmenter.speaking()) sounds.going(segmenter.unsaved(dropStretch));
      }
    }
    // Only frames loud as your voice count (not the gaps between words or the pause after them):
    // the warning rather comes late than when you're simply pausing.
    if (segmenter.speaking() && segmenter.silentMs() == 0 && streaming()) noWords(HandsFree.Segmenter.FRAME_MS);
    // A waiting reply plays once your turn is over: checked a few times a second.
    if (++sinceCheck >= 10) {
      sinceCheck = 0;
      noteTurn();
      if (held() > 0) readNext();
    }
  }

  /**
   * Your speech went on ms more without live transcription bringing words: past NO_WORDS_MS it's
   * on screen (and once in the log and the reasons, with the levels, as it may be noise counted as
   * speech) until words come.
   */
  private void noWords(long ms) {
    long was = speechSinceWords.getAndAdd(ms), now = was + ms;
    if (was < NO_WORDS_MS && now >= NO_WORDS_MS) {
      LiveText l = live;
      log(String.format(java.util.Locale.ROOT, "live transcription: no words for %d s of speech (background %.0f; it %s)", now / 1000, segmenter.background(),
          l == null ? "isn't there" : l.working() ? "says it's working" : "failed"));
      reason("No words came for %1$d s of sound: live transcription may not be working, or it's noise", now / 1000);
      cue(Cue.FAILED); // Heard too: the screen may not be in sight (driving).
    } else if (now >= NO_WORDS_MS && now / 1000 != was / 1000) listener.changed(); // The seconds on screen.
  }

  /**
   * Barge-in: the microphone's frames while a reply plays go to the segmenter (the reply's echo
   * cancelled by the phone). A sound it hears goes to live transcription (from its start, with the
   * little before it; silence otherwise), or is written down to check (probe); once BARGE_WORDS
   * words of yours are heard in it the reply stops (bargeIn). A clatter or a pan stops nothing.
   */
  private void bargeFrame(byte[] frame, boolean cue) {
    int token;
    synchronized (this) {
      if (state != State.READING) return; // Also before its audio starts: you may talk first.
      token = reading;
    }
    LiveText l = live;
    boolean feed = overLive && l != null && l.working();
    if (cue && !segmenter.candidate()) { // A sound of ours, not you.
      if (feed) l.audio(SILENCE);
      return;
    }
    segmenter.frame(frame);
    if (feed) {
      if (segmenter.candidate()) {
        if (!overFed) { // A sound starts: from its start, with the little before it.
          overFed = true;
          overHeard = true;
          // Words of an earlier sound over it (too few of yours) are forgotten: each sound is
          // judged on its own, and only the one that stops the reply becomes your turn.
          if (!l.text().isEmpty()) {
            forget(l);
            overLogged = overOld = "";
          }
          byte[] s = segmenter.stretchAudio();
          for (int i = 0; i + 640 <= s.length; i += 640) l.audio(java.util.Arrays.copyOfRange(s, i, i + 640));
        } else l.audio(frame);
        l.speech();
      } else {
        overFed = false;
        l.audio(SILENCE);
      }
    } else if (segmenter.speaking() && !overProbing && segmenter.stretchBytes() - overProbed >= PROBE_MS * AudioFiles.BYTES_PER_SECOND / 1000) {
      overProbed = segmenter.stretchBytes();
      probe(token, segmenter.stretchTail(PROBE_TAIL_BYTES), false);
    }
  }

  /** For tests: how much sound over the reply is kept until its words decide. */
  int overBytes() {
    synchronized (overParts) {
      int n = 0;
      for (byte[] p : overParts) n += p.length;
      return n;
    }
  }

  private static final int PROBE_TAIL_BYTES = (int) (PROBE_TAIL_MS * AudioFiles.BYTES_PER_SECOND / 1000);

  /** A sound over the reply ended before its words decided: kept, it's yours if they do. */
  private void overStretch(byte[] pcm) {
    int token = reading;
    synchronized (overParts) {
      overParts.add(pcm);
      overGoing = 0;
    }
    overProbed = 0;
    log(String.format(java.util.Locale.ROOT, "a sound over the reply ended (%.1f s): it's yours if %d words of yours are heard in it", pcm.length / (double) AudioFiles.BYTES_PER_SECOND, BARGE_WORDS));
    LiveText l = live;
    if (!(overLive && l != null && l.working())) probe(token, pcm, true);
  }

  /**
   * Without live transcription: a sound over the reply is written down (every PROBE_MS while it
   * goes on, once it ends) to see if it has BARGE_WORDS words of yours. A failure is said on
   * screen (the reply then plays on).
   */
  private void probe(int token, byte[] pcm, boolean ended) {
    if (pcm.length == 0) return;
    if (overProbes >= MAX_PROBES) {
      if (overProbes++ == MAX_PROBES) log("sounds over the reply: " + MAX_PROBES + " checks in this reply, no more (it plays on)");
      return;
    }
    overProbes++;
    // The last PROBE_TAIL_MS of it: a long sound isn't written down again and again from its start.
    byte[] last = pcm.length <= PROBE_TAIL_BYTES ? pcm : java.util.Arrays.copyOfRange(pcm, pcm.length - PROBE_TAIL_BYTES, pcm.length);
    overProbing = true;
    if (ended) synchronized (overParts) {
      overChecking.add(pcm);
    }
    int at = speaker.heardChars();
    try {
      speech.execute(
          () -> {
            try {
              String t = transcriber.transcribe(AudioFiles.wav(last)).trim();
              int now = reading;
              if (token < overFrom || state != State.READING) return;
              int own = ownOver(t, token == now ? at : speaker.heardChars());
              log(String.format(java.util.Locale.ROOT, "a sound over the reply written down: \"%s\" (%d word(s) of yours, %d needed)", tail(t), own, BARGE_WORDS));
              if (own >= BARGE_WORDS) bargeIn(now, t, own);
              else if (ended) overNoWords();
            } catch (Exception ex) {
              log("a sound over the reply couldn't be written down (" + ex.getMessage() + "): the reply plays on");
              if (token < overFrom || state != State.READING || overFailTold) return;
              overFailTold = true;
              reason("Couldn't check if you talked over the reply (%1$s): it plays on", String.valueOf(ex.getMessage()));
            } finally {
              overProbing = false;
              synchronized (overParts) {
                overChecking.remove(pcm);
              }
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ended2) {
      overProbing = false; // The call ended.
    }
  }

  /** Once a reading: a sound over it had too few words, so it plays on (said, so it's not a mystery). */
  private void overNoWords() {
    if (overTold) return;
    overTold = true;
    reason("A sound over the reply had no words of yours: it plays on");
  }

  /** How many words of yours are in what was heard over the reply being read, which is at this character. */
  private int ownOver(String heard, int at) {
    String[] w = wordsOf(heard), old = wordsOf(overOld);
    boolean goesOn = old.length > 0 && old.length <= w.length && java.util.Arrays.equals(old, java.util.Arrays.copyOf(w, old.length));
    String news = goesOn ? String.join(" ", java.util.Arrays.copyOfRange(w, old.length, w.length)) : heard;
    String before = overBefore.isEmpty() ? "" : overBefore + " ";
    return ownWords(news, before + reply, before.length() + at);
  }

  /**
   * How many words of yours are in what was heard over a reply: not fillers (um, hmm), and not
   * words of the reply around where it's playing (heardChars), as they may be its echo.
   */
  static int ownWords(String heard, String reply, int heardChars) {
    int at = Math.max(0, Math.min(heardChars, reply.length()));
    String near = reply.substring(Math.max(0, at - 250), Math.min(reply.length(), at + 80));
    java.util.Set<String> echo = new java.util.HashSet<>(java.util.Arrays.asList(wordsOf(near)));
    String[] w = wordsOf(heard);
    if (NOISE_TEXTS.contains(String.join(" ", w))) return 0;
    // Its echo: two words in a row as in the reply, or a longer word of it. Short words alone
    // (it, on, no, a) are too common to tell: they're yours ("Hold on", "Stop it").
    String[] r = wordsOf(near);
    java.util.Set<String> pairs = new java.util.HashSet<>();
    for (int i = 0; i + 1 < r.length; i++) pairs.add(r[i] + " " + r[i + 1]);
    int n = 0;
    for (int i = 0; i < w.length; i++) {
      boolean inPair = i + 1 < w.length && pairs.contains(w[i] + " " + w[i + 1]) || i > 0 && pairs.contains(w[i - 1] + " " + w[i]);
      if (!FILLERS.contains(w[i]) && !inPair && !(w[i].length() > 3 && echo.contains(w[i]))) n++;
    }
    return n;
  }

  /** The words of a text, lowercase, without punctuation. */
  static String[] wordsOf(String text) {
    String t = text.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}']+", " ").replaceAll("(^| )'+|'+( |$)", " ").trim();
    return t.isEmpty() ? new String[0] : t.split(" +");
  }

  /** You took the floor (talking over a reply, or still talking as it ended). */
  private void takeFloor(String why) {
    boolean taking = !takenByYou;
    takenByYou = true;
    stretchAt = clock.getAsLong();
    startTurn(why);
    if (taking) {
      log("floor: you (" + why + ")");
      cue(Cue.HEARD);
      turnSpeechAt = clock.getAsLong();
      firstWordsLogged = false;
    }
    listener.changed();
  }

  /**
   * You talk over the reply (BARGE_WORDS words of yours heard): it stops at once and the rest of
   * it is dropped (you've said something new; it no longer fits). Your next message tells the
   * assistant how far you heard; what you said over it is your turn.
   */
  private void bargeIn(int token, String heard, int own) {
    int at = speaker.heardChars();
    Held was;
    synchronized (this) {
      // Heard over an earlier piece of the answer: the sound goes on over this one (playOn).
      if (token < overFrom || state != State.READING || current == null) return;
      if (token != reading) at = 0; // The next piece began just now: nothing of it was heard.
      token = reading;
      was = current;
    }
    String text = was.text;
    int speech = segmenter.voicedMs();
    long since = clock.getAsLong();
    boolean whole = at >= text.length(); // You talked over its very last bit: heard.
    // What you said over it, from the start of that stretch.
    byte[] said = segmenter.stretchAudio();
    boolean fed = overLive;
    bargeUnchecked = true; // Before the reply ends: a sound ending as noise right after checks your turn.
    if (!endReading(token, null, false, true)) {
      bargeUnchecked = false;
      return;
    }
    speaker.stop();
    List<byte[]> parts;
    int same; // The last ones are pieces of the sound still going on.
    synchronized (overParts) {
      parts = new ArrayList<>(overParts);
      same = overGoing;
      overParts.clear();
      overGoing = 0;
    }
    LiveText l = live;
    // Live transcription didn't get the sounds over the reply: it gets them now, so your turn's
    // words have them.
    if (!fed && l != null && l.working()) {
      List<byte[]> all = new ArrayList<>(parts);
      all.add(said);
      for (byte[] p : all) for (int i = 0; i + 640 <= p.length; i += 640) l.audio(java.util.Arrays.copyOfRange(p, i, i + 640));
    }
    log(String.format(java.util.Locale.ROOT, "barge-in: %d word(s) of yours heard over the reply (\"%s\")", own, tail(heard)));
    takeFloor("you talked over the reply");
    // The rest isn't played again, nor what else comes of that answer: your next message (or the
    // call's end) tells how far you heard, so what still matters can be said again.
    if (whole) sender.heard(was.n);
    synchronized (this) {
      if (!whole) unheard.add(new Note(was.n, heardWords(text, at)));
      if (!was.news) stoppedAnswer = was.answers;
      // Pieces of that answer that wait already.
      for (java.util.Iterator<Held> it = held.iterator(); it.hasNext(); ) {
        Held w = it.next();
        if (!stopped(w)) continue;
        it.remove();
        w.dropped = true;
        letGo.add(w);
        outdated.add(new Note(w.n, ""));
      }
    }
    for (Held w : takeLetGo()) speaker.drop(w.prepared);
    for (int i = 0; i < parts.size(); i++) addPart(parts.get(i), i > parts.size() - same, false);
    // What ended already is checked now; a sound going on is, once it ends.
    boolean going = segmenter.candidate();
    if (!parts.isEmpty() || !going) check("pause");
    bargeUnchecked = going;
    log(String.format(java.util.Locale.ROOT, "barge-in: stopped (sound %d ms by level, stopped in %d ms, at character %d of %d)", speech, clock.getAsLong() - since, at, text.length()));
    reason("Reply stopped: you talked over it. Your next message says how far you heard");
  }

  /** A piece of the answer you talked over (under this object's lock). */
  private boolean stopped(Held h) {
    return !h.news && h.answers > 0 && h.answers == stoppedAnswer;
  }

  /** All the words of a reply you heard when it stopped at heardChars, from its beginning; "" when it was hardly begun. */
  static String heardWords(String reply, int heardChars) {
    String part = reply.substring(0, Math.max(0, Math.min(heardChars, reply.length()))).trim();
    // A word cut in the middle wasn't heard.
    if (heardChars < reply.length() && heardChars > 0 && Character.isLetterOrDigit(reply.charAt(heardChars))
        && Character.isLetterOrDigit(reply.charAt(heardChars - 1)))
      part = part.replaceAll("\\S+$", "").trim();
    return part.split("\\s+").length < 2 ? "" : part;
  }

  /** How long the call bar and screen say the voice model failed. */
  static final long VOICE_ERROR_MS = 20_000;

  private volatile String voiceError = "";
  private volatile long voiceErrorAt;

  /**
   * The voice model failed to deliver a reply's audio (why: its HTTP status and what it said, or
   * how long it didn't answer): on screen, on the call bar a while, and in the log. With Android's
   * voice the reply is read in it; without, playing it fails and it's tried once more.
   */
  void voiceFailed(String why, boolean android) {
    voiceError = why;
    voiceErrorAt = clock.getAsLong();
    if (android) reason("Voice failed (%1$s): Android's voice reads the reply", why);
    else reason("Voice failed (%1$s): this phone has no other voice", why);
  }

  /** Why the voice model failed, while it's shown; "" otherwise. */
  String voiceError() {
    return clock.getAsLong() - voiceErrorAt < VOICE_ERROR_MS ? voiceError : "";
  }

  /** How long the call bar says live transcription is off for a missing key. */
  static final long LIVE_OFF_MS = 60_000;

  private volatile String liveOff = "";
  private volatile long liveOffAt;

  /**
   * Live transcription is on, but its provider (AssemblyAI, ElevenLabs) has no key: your words
   * are written down from their audio at each pause, and a send word doesn't send at once. Said
   * at the call's start: in the reasons, on the screen for the whole call, on the call bar a while.
   */
  void liveKeyMissing(String provider) {
    liveOff = provider;
    liveOffAt = clock.getAsLong();
    reason("Live transcription is off: no %1$s key (Settings → Hands-free)", provider);
    cue(Cue.FAILED); // Heard too: no preview and no instant send word all call.
  }

  /** The provider whose key live transcription is missing this call, "" when it isn't. */
  String liveKeyMissing() {
    return liveOff;
  }

  /** Is the call bar still to say so? */
  boolean liveOffRecent() {
    return !liveOff.isEmpty() && clock.getAsLong() - liveOffAt < LIVE_OFF_MS;
  }

  /** Once a second: a held reply may start, a hung voice is let go. */
  void tick() {
    if (state == State.ENDED) return;
    int token;
    boolean late;
    long now = clock.getAsLong();
    liveCheck(now);
    sounds.tick();
    synchronized (this) {
      token = reading;
      late = state == State.READING && now > readingDeadline;
      // Longer than it said, but audio still coming out: let it finish.
      if (late && playing && now - readingSince < READING_CAP_MS && speaker.playing()) {
        readingDeadline = now + OVERRUN_MS;
        late = false;
      }
    }
    if (late) {
      boolean started;
      synchronized (this) {
        started = playing;
      }
      log(started ? "the reply played too long: listening again" : "the reply's audio didn't start: listening again");
      speaker.stop();
      finishReading(token, false, started ? tr("it played far too long") : tr("its audio didn't start"));
      return;
    }
    // Kept for a catch-up; live transcription is asked to connect.
    if (catchUp && !cut && !offline) {
      LiveText l = live;
      if (l != null && l.working()) l.speech();
    }
    stuckCheck(now);
    // Its writing down failed and you're quiet (no pause comes to try again): tried again.
    if (catchUp && cut && !offline && transcribing.get() == 0 && now - catchUpTriedAt >= CATCH_UP_RETRY_MS) check("catch-up");
    // Words live transcription heard while nobody had the floor (noise, a TV, someone else) don't
    // start your next turn.
    LiveText l = live;
    if (l != null && l.working() && state == State.LISTENING && floor() == Floor.OPEN && !segmenter.candidate()
        && segmenter.quietMs() >= STRAY_MS && !l.text().isEmpty()) {
      log("live text heard words while nobody had the floor: dropped (\"" + tail(l.text()) + "\")");
      forget(l);
    }
    if (state == State.LISTENING && floor() == Floor.OPEN && !segmenter.candidate() && segmenter.quietMs() >= STRAY_MS && !pending.isEmpty()) {
      log("words heard while nobody had the floor: let go (\"" + tail(pending) + "\")");
      pending = "";
      listener.changed();
    }
    readNext();
  }

  private void execute(Runnable r, Runnable rejected) {
    try {
      work.execute(r);
    } catch (java.util.concurrent.RejectedExecutionException ex) {
      if (rejected != null) rejected.run(); // Ended.
    }
  }

  /** Is live transcription on and working, for this turn? */
  private boolean streaming() {
    LiveText l = live;
    return l != null && l.working() && !batchTurn && !catchUp;
  }

  /** Live transcription forgets the words it has. */
  private void forget(LiveText l) {
    l.discard();
    textGone();
  }

  /** The live text was taken or forgotten: the same word heard again is a new one (oldWords). */
  private void textGone() {
    overText = "";
    overTextAt = clock.getAsLong();
  }

  /**
   * The live text changed (on the transcription's thread): shown as your words, and a send or end
   * phrase at its end acts at once (checked on the work queue: the model's final text decides).
   */
  void liveText(String text) {
    if (!text.equals(overText)) {
      overText = text;
      overTextAt = clock.getAsLong();
    }
    if (!text.isEmpty() && !text.equals(wordsSeen)) words(text);
    if (!text.isEmpty()) lateWords();
    if (state == State.READING && overLive && !text.isEmpty()) {
      // Heard over the reply: BARGE_WORDS words of yours stop it; else it plays on.
      int token = reading;
      int own = ownOver(text, speaker.heardChars());
      if (own >= BARGE_WORDS) bargeIn(token, text, own);
      else if (!text.equals(overLogged)) {
        overLogged = text;
        log(String.format(java.util.Locale.ROOT, "heard over the reply: \"%s\" (%d word(s) of yours, %d needed): it plays on", tail(text), own, BARGE_WORDS));
      }
    }
    String ending = text.isEmpty() ? null : HandsFree.endsWith(text, endWords) != null ? "end" : HandsFree.endsWith(text, sendHeard) != null ? "send" : null;
    if (state != State.LISTENING || !streaming() || text.isEmpty() || !floorIsYours()) {
      if (ending != null)
        phraseSkipped(ending, text,
            state == State.READING ? "a reply is playing" : state != State.LISTENING ? "the call ended"
                : !streaming() ? (catchUp ? "live transcription missed part of this turn: judged once that's written down" : batchTurn ? "this turn is written down from its audio" : "live transcription isn't working")
                : "nobody had the floor (no speech heard)");
      return;
    }
    LiveText now = live;
    if (now != null && !text.equals(now.text())) { // Overtaken (its turn was just taken).
      if (ending != null) phraseSkipped(ending, text, "the live text moved on (its turn was just taken)");
      return;
    }
    String prefix = turnPrefix;
    pending = (prefix + " " + text).trim();
    // Words you said after your message went ("Over. And also…" in one breath): a new turn. Only
    // with sound heard since (late words of the message just taken aren't you talking again).
    if (clock.getAsLong() - segmenter.silentMs() > handedAt) startTurn("you went on talking");
    if (!firstWordsLogged && turnSpeechAt > 0) {
      firstWordsLogged = true;
      log(String.format(java.util.Locale.ROOT, "live text: first words %d ms after you started speaking", clock.getAsLong() - turnSpeechAt));
    }
    listener.changed();
    String phrase = ending;
    if (phrase == null) return;
    if (phrase.equals("send") && heldPhrase.equals(HandsFree.normalize(pending))) {
      phraseSkipped(phrase, text, "Jev said you weren't done with these words");
      return;
    }
    if (keyword) {
      phraseAgain = true;
      phraseSkipped(phrase, text, "a phrase is being checked already; checked again after it");
      return;
    }
    keyword = true;
    overAt = keywordAt = clock.getAsLong();
    phraseWord = matched(text, phrase.equals("end") ? endWords : sendHeard);
    log("live text ends with the " + phrase + " phrase: \"" + tail(text) + "\"");
    check(phrase.equals("end") ? "end phrase" : "send phrase");
  }

  /** Live transcription brought words: it works (a warning that it brought none goes, and is logged). */
  private void words(String text) {
    wordsSeen = text;
    long was = speechSinceWords.getAndSet(0);
    if (was >= NO_WORDS_MS) {
      log(String.format(java.util.Locale.ROOT, "live transcription: words again, after %d s of speech without", was / 1000));
      listener.changed();
    }
  }

  /** When the first tick came; whether live transcription's state was logged (LIVE_CHECK_MS in). */
  private long firstTick;
  private boolean liveChecked;

  static final long LIVE_CHECK_MS = 10_000;

  /** Once, LIVE_CHECK_MS into the call: is live transcription running, so a log says why "over" didn't act. */
  private void liveCheck(long now) {
    if (liveChecked) return;
    if (firstTick == 0) firstTick = now;
    if (now - firstTick < LIVE_CHECK_MS) return;
    liveChecked = true;
    LiveText l = live;
    log("live transcription " + (LIVE_CHECK_MS / 1000) + " s into the call: "
        + (l == null ? "not used (off, or no key)" : !l.working() ? "failed (" + l.failure() + "): send words act at your pauses only" : "working"));
  }

  /** Which of the words the text ends with ("" none), as set. */
  static String matched(String text, List<String> words) {
    for (String w : words) if (HandsFree.endsWith(text, List.of(w)) != null) return w.trim();
    return "";
  }

  /** The phrase skip logged last, so the live text's repeats don't fill the log. */
  private String lastSkip = "";

  /**
   * Logs why a send or end phrase at the end of the live text didn't act: every one says why. Not
   * acting because your voice didn't count is on screen too: otherwise "over" seems ignored.
   */
  private void phraseSkipped(String phrase, String text, String why) {
    String line = "live text ends with the " + phrase + " phrase, not acted on: " + why + " (\"" + tail(text) + "\")";
    synchronized (this) {
      if (line.equals(lastSkip)) return;
      lastSkip = line;
    }
    log(line);
    if (why.startsWith("nobody had the floor"))
      reason("Heard %1$s, but your voice didn't count as speech (too quiet against the background?): not sent", quote(matched(text, phrase.equals("end") ? endWords : sendHeard)));
  }

  private static String quote(String word) {
    return "\"" + word + "\"";
  }

  /** The last few words, for the log. */
  private static String tail(String text) {
    String[] w = text.trim().split("\\s+");
    return (w.length > 6 ? "…" : "") + String.join(" ", java.util.Arrays.copyOfRange(w, Math.max(0, w.length - 6), w.length));
  }

  /**
   * What was said before hands-free started (the dictation it was switched to from): written down
   * as the start of your first turn, which it holds the floor for.
   */
  void seed(byte[] pcm) {
    if (pcm.length == 0) return;
    log(String.format(java.util.Locale.ROOT, "started from a dictation (%.1f s)", pcm.length / (double) AudioFiles.BYTES_PER_SECOND));
    takenByYou = true;
    // A long one in pieces, as a long stretch of the call is cut.
    int most = HandsFree.Segmenter.CUT_LATEST_S * AudioFiles.BYTES_PER_SECOND;
    for (int from = 0; from < pcm.length; ) {
      int to = pcm.length;
      if (to - from > most) to = HandsFree.Segmenter.quietest(java.util.Arrays.copyOfRange(pcm, from, from + most), most - 2 * AudioFiles.BYTES_PER_SECOND) + from;
      addPart(java.util.Arrays.copyOfRange(pcm, from, to), from > 0, false);
      from = to;
    }
    check("seed"); // Shown; you go on talking, so not judged yet.
  }

  /**
   * Send now (the panel's, the screen's, the notification's or the headset's button). It shows at
   * once (Sending…), since your message may wait for what you said last to be written down; a
   * second press meanwhile, or right after it went, does nothing (it would send the next words
   * you start on their own). Every press is logged, also the ones that do nothing.
   */
  void sendNow() {
    if (state == State.ENDED) return;
    if (!sendPressed) overAt = clock.getAsLong();
    if (sendPressed) {
      log("send pressed again: already sending");
      reason("Send ignored: already sending");
      return;
    }
    long since = clock.getAsLong() - sentAt;
    if (since < REPRESS_MS) {
      log("send pressed right after your message went: taken as the same press");
      reason("Send ignored: just sent (%1$.1f s ago)", since / 1000.0);
      return;
    }
    // Sounds that didn't count as speech just before: Send means they were meant, so they're
    // written down and sent.
    byte[] noise = state == State.LISTENING && !hasTurn() && transcribing.get() == 0 && !segmenter.candidate() ? segmenter.takeNoise() : null;
    if (noise != null) {
      sendPressed = true;
      takenByYou = true;
      log(String.format(java.util.Locale.ROOT, "send pressed: writing down the last %.1f s of sounds that didn't count as speech", noise.length / (double) AudioFiles.BYTES_PER_SECOND));
      reason("Send: writing down what didn't count as speech, then it goes");
      addPart(noise, false, false);
      check("button");
      return;
    }
    if (!hasTurn() && transcribing.get() == 0 && !talking()) {
      if (state == State.READING) {
        log("send pressed while a reply is read: nothing of yours to send (talk over the reply to interrupt it)");
        reason("Send ignored: a reply is playing and you have nothing unsent");
      } else {
        log("send pressed: nothing said yet");
        reason("Send ignored: nothing heard yet");
      }
      return;
    }
    sendPressed = true;
    listener.changed();
    if (talking()) {
      log("send pressed: ending what you're saying");
      reason("Send: ending what you're saying, then it goes");
      sendAfterFlush = true;
      segmenter.flush(true); // Written down even if it didn't count as speech yet.
    } else {
      // Your unsent words go also while a reply plays: sending doesn't stop it. Written down
      // first (after a check that's running), never judged: Send always sends.
      log("send pressed: writing down your turn, then it goes" + (state == State.READING ? " (a reply plays on)" : ""));
      reason("Send: writing down your turn, then it goes");
      check("button");
    }
  }

  /**
   * You started talking (a stretch counted as speech, or live words came after your message went):
   * a new turn. Replies waiting wait while it has no words yet; they're dropped once it has (readNext) or your message
   * goes (handOff), and play if your turn comes to nothing (noise, no words). Once per turn; a
   * reply playing pauses by itself (barge-in).
   */
  /** This turn is written down from its audio (live transcription may miss words of it). */
  private void batchTurn(String why) {
    if (batchTurn) return;
    batchTurn = true;
    log("this turn is written down from its audio: live transcription " + why);
  }

  /**
   * Live transcription missed, or may miss, audio of this turn (see catchUp): the turn is kept,
   * the next connection starts clean, and once it's open the turn so far is written down from its
   * audio. Said with a sound once per catch-up (not when "no internet" was just said and sounded).
   */
  private void startCatchUp(String why) {
    startCatchUp(why, true);
  }

  /**
   * reconnect: ask live transcription for a clean connection (not when one just opened clean:
   * liveOpened). Without it no sound either (nothing was lost to say).
   */
  private void startCatchUp(String why, boolean reconnect) {
    LiveText l = live;
    if (l == null || !l.working() || state == State.ENDED) return;
    synchronized (turnAudio) {
      if (catchUp) return;
      catchUp = true;
      cut = false;
      cutParts = 0;
      catchUpGen++;
    }
    cutPending = false;
    catchUpFailed = false;
    catchUpFailedSaid = false;
    catchUpSince = clock.getAsLong();
    if (reconnect) l.cleanStart(true);
    log("live transcription " + why + ": your turn is kept; once it's connected again, what you said so far is written down from its audio and live text goes on after it; nothing is sent or decided before that");
    if (reconnect) {
      reason("What you say is kept: it's written down once live transcription is back");
      if (!offline) cue(Cue.FAILED);
    }
    listener.changed();
  }

  /** The catch-up is over (done, or the turn went or ended): live text counts again. */
  private void resetCatchUp() {
    synchronized (turnAudio) {
      if (!catchUp) return;
      catchUp = false;
      cut = false;
      cutParts = 0;
    }
    cutPending = false;
    LiveText l = live;
    if (l != null) l.cleanStart(false);
  }

  /**
   * Live transcription opened a clean connection (cleanStart, on its connection's thread): the
   * turn is cut at the next frame (cutTurn), so what you said before is written down from its
   * audio and what you say from now on is live text.
   */
  void liveOpened() {
    if (!catchUp && state != State.ENDED && (takenByYou || hasTurn() || segmenter.candidate())) {
      // A clean connection while you're talking (asked for after a Send while it was away): what
      // you said before it opened is in no live text; it's written down from its audio too.
      startCatchUp("opened while you were talking", false);
    }
    if (!catchUp || state == State.ENDED) {
      LiveText l = live;
      if (l != null) l.cutHere(); // Nothing to catch up (any more): its audio goes out from now.
      return;
    }
    log("live transcription is connected again: your turn is cut here; what you said before is written down from its audio");
    synchronized (turnAudio) {
      cutGen = catchUpGen;
    }
    cutPendingSince = clock.getAsLong();
    cutQuietFrames = 0;
    cutPending = true;
  }

  /** The catch-up's end put a judgement off for the stretch going on (noise() makes it then). */
  private volatile boolean judgeAfterStretch;

  /** Quiet frames in a row while a cut waits (CUT_GAP_FRAMES make a gap between words). */
  private volatile int cutQuietFrames;

  /** 60 ms: a dip inside a word (a stop consonant) is shorter. */
  static final int CUT_GAP_FRAMES = 3;

  /** When the clean connection opened (liveOpened): the cut waits for a gap in your words. */
  private volatile long cutPendingSince;

  /** The longest stretch of kept audio written down in one request at a catch-up. */
  static final int CATCH_UP_BATCH_S = 120;

  /** At most this long the cut waits for a gap between your words (below StreamingSpeech.HOLD_MS). */
  static final long CUT_WAIT_MS = 2000;

  /**
   * On the recording thread, before the frame goes anywhere: the stretch going on ends here
   * (segment() marks the cut), or the cut is now when you're quiet.
   */
  private void cutTurn() {
    cutPending = false;
    LiveText l = live;
    if (l != null) l.cutHere(); // From this frame on, live transcription hears it.
    if (!catchUp || cut || state == State.ENDED) return;
    if (state == State.LISTENING && segmenter.candidate()) {
      cutting = true;
      segmenter.flush(true);
      if (!cutting) return; // segment() took it and marked the cut.
      cutting = false; // Nothing came of it (a click): the cut is here all the same.
    }
    markCut();
  }

  /** The turn's parts so far lie before the cut: they're written down (catchUpNow). */
  private void markCut() {
    synchronized (turnAudio) {
      if (!catchUp || cutGen != catchUpGen) return; // Lost again since: the next connection cuts.
      cutParts = turnAudio.size();
      cut = true;
    }
    check("catch-up");
  }

  /**
   * On the work queue: the parts before the cut are written down and become the turn's words
   * (turnPrefix), live text goes on after them. A send word said while live transcription was
   * away is judged now (Jev, as at a send word); without one your turn goes on. Writing down
   * failing keeps everything: tried again at your next pause, and Send sends it.
   */
  private void catchUpNow() {
    if (!catchUp || !cut || state == State.ENDED) return;
    if (offline) {
      log("catch-up waits: no internet connection (it goes once the connection is back)");
      return;
    }
    List<Sound> audio;
    int gen;
    synchronized (turnAudio) {
      audio = new ArrayList<>(turnAudio.subList(0, Math.min(cutParts, turnAudio.size())));
      gen = catchUpGen;
    }
    double seconds = bytes(audio) / (double) AudioFiles.BYTES_PER_SECOND;
    long start = clock.getAsLong();
    catchUpTriedAt = start;
    String text = "";
    if (!audio.isEmpty()) {
      writingSince = start;
      checkStep = "writing";
      listener.changed();
      try {
        // In batches of up to CATCH_UP_BATCH_S at the parts' edges (after a long outage one request
        // would be huge): each batch written stays written, also when a later one fails.
        text = writeTurn(audio, "catch-up", CATCH_UP_BATCH_S).text();
      } catch (Exception ex) {
        log(String.format(java.util.Locale.ROOT, "catch-up: %.1f s of your turn couldn't be written down (%s): kept; tried again at your next pause or in %d s, Send sends it", seconds, ex.getMessage(), CATCH_UP_RETRY_MS / 1000));
        catchUpFailed = true;
        if (!catchUpFailedSaid) { // Said once with a sound; each try is in the log.
          catchUpFailedSaid = true;
          reason("Couldn't write down what you said while live transcription was away (%1$s): kept; tried again shortly, or press Send", ex.getMessage());
          cue(Cue.FAILED);
        }
        listener.changed();
        return;
      }
    }
    if (state == State.ENDED) return; // The call's end sends it (end()).
    boolean lostAgain;
    synchronized (turnAudio) {
      // Only appended to since (a send or the end would have ended the catch-up): the same parts.
      int n = 0;
      while (n < audio.size() && n < turnAudio.size() && turnAudio.get(n) == audio.get(n)) n++;
      if (!catchUp || n != audio.size()) {
        log("catch-up: your turn changed meanwhile (it went or ended): nothing more to do");
        return;
      }
      turnAudio.subList(0, n).clear();
      turnPrefix = (turnPrefix + " " + text).trim();
      turnVersion++;
      kept();
      lostAgain = catchUpGen != gen;
      // A newer cut counted these parts too: they're written down now.
      cutParts = Math.max(0, cutParts - n);
      if (!lostAgain) { // Over, in one step with the check (a loss right after starts a new one).
        catchUp = false;
        cut = false;
        cutParts = 0;
      }
    }
    if (lostAgain) {
      // Lost again while it was written down: what was written stays in your turn; the rest is
      // written down once the next connection is open (the catch-up goes on).
      log(String.format(java.util.Locale.ROOT, "catch-up: %.1f s written down (\"%s\"), but live transcription lost its connection again meanwhile: the rest is written down once it's back", seconds, tail(text)));
      catchUpFailed = false;
      listener.changed();
      if (cut) check("catch-up"); // Already connected again and cut: the rest now.
      return;
    }
    cutPending = false;
    LiveText lc = live;
    if (lc != null) lc.cleanStart(false);
    keptOffline = false;
    catchUpFailed = false;
    log(String.format(java.util.Locale.ROOT, "catch-up: %.1f s from before live transcription was back written down in %d ms (\"%s\"); live text goes on after it", seconds, clock.getAsLong() - start, tail(text)));
    if (seconds < 0.5) reason("Live transcription is back");
    else if (text.isEmpty()) reason("Live transcription is back: no words in the %1$.0f s it missed", seconds);
    else {
      reason("Live transcription is back: %1$.0f s of what you said was written down", seconds);
      cue(Cue.HEARD);
    }
    listener.changed();
    // What live text heard since the cut counts now (a send word at its end acts); without any,
    // a send word at the end of what was written down is judged (a pause check does just that).
    LiveText l = live;
    String t = l == null ? "" : l.text();
    if (!t.isEmpty()) liveText(t);
    else if (segmenter.candidate()) {
      // You're talking right now: a send word at the end of what was written down waits for your
      // next pause, as any send word waits for the quiet after it (you may be taking it back).
      log("catch-up: you're talking: what was written down is judged at your next pause");
      judgeAfterStretch = true;
      pending = turnPrefix; // Shown now; live text adds to it as it comes.
      listener.changed();
    } else check("pause");
  }

  private void startTurn(String why) {
    LiveText lt = live;
    if (lt != null && lt.reconnecting()) startCatchUp("is connecting again");
    int waiting;
    synchronized (this) {
      if (newTurn || state == State.ENDED) return;
      newTurn = true;
      waiting = held.size();
    }
    log("new turn (" + why + ")" + (waiting == 0 ? "" : ": " + waiting + " reply(ies) wait; dropped once you say words"));
  }

  /** The connection for this call is still being made: the call bar says so. */
  private volatile boolean reaching;

  void reaching(boolean on) {
    reaching = on;
    listener.changed();
  }

  boolean reaching() {
    return reaching;
  }

  /** Has any message of this call been handed over to go (sent or on its way)? */
  synchronized boolean sentAny() {
    return handedOff > 0;
  }

  /** Messages handed over so far, for the technical data. */
  synchronized int messages() {
    return handedOff;
  }

  /** What ended the call: "end words"; "" while it runs or when you hung up. */
  volatile String endedBy = "";

  /** Ends the call. What you said but didn't send yet is sent first. */
  void end() {
    end(true);
  }

  /** Ends the call; sendWords false (a discarded call): what you said but didn't send isn't sent. */
  void end(boolean sendWords) {
    if (state == State.ENDED) return;
    // What you're saying right now is part of your last words. A sound that didn't count as speech
    // (a tap, a cough, a very short word) is written down too, unless live transcription works and
    // heard nothing in it: the model may invent words for it. Words it heard in it go.
    boolean sound = false;
    byte[] faint = null; // Written down only if live transcription fails at the end.
    if (state == State.LISTENING && sendWords)
      synchronized (segmenter) {
        sound = segmenter.candidate();
        boolean live = streaming();
        if (sound && live && !segmenter.speaking() && !dropStretch) faint = segmenter.stretchAudio();
        segmenter.flush(!live);
      }
    int at = state == State.READING ? speaker.heardChars() : 0;
    int waiting;
    List<Held> dropped;
    synchronized (this) {
      if (state == State.ENDED) return; // Ended once only (End and an end phrase at once).
      // What never reached you is told with your last words if they go, else with the end (endMissed).
      if (state == State.READING && current != null) unheard.add(new Note(current.n, heardWords(current.text, at)));
      for (Held h : held) {
        outdated.add(new Note(h.n, ""));
        h.dropped = true; // A voice still being fetched is let go when it comes.
      }
      dropped = new ArrayList<>(held);
      waiting = held.size();
      held.clear();
      state = State.ENDED;
    }
    for (Held h : dropped) speaker.drop(h.prepared); // Not played: not fetched on.
    if (waiting > 0) log("ended with " + waiting + " reply(ies) still waiting: the end tells it");
    if (sendWords) sendUnsent(sound || restDue, faint);
    else
      synchronized (turnAudio) { // Let go: nothing goes after a silent end.
        endTook = discarded = true;
        taken = null;
        turnAudio.clear();
        written.clear();
        turnPrefix = "";
        turnVersion++;
        kept();
      }
    log("ended");
    speaker.stop();
    status = "ended";
    work.shutdown();
    LiveText l = live;
    if (l != null)
      try {
        outbox.execute(l::close); // After your last words are taken from it.
      } catch (java.util.concurrent.RejectedExecutionException ended) {
        l.close();
      }
    outbox.shutdown(); // Messages on their way still go.
    voices.shutdownNow();
    speech.shutdown();
    listener.changed();
  }

  /**
   * A piece of an answer (or news), written at that time (unix ms, 0 unknown): its audio is fetched
   * right away, while the floor stays open; once ready it's read on an open floor. News counts as
   * coming with your latest message, also while that is on its way; not when it's late: from while
   * there was no connection, and you've said something since that isn't there yet.
   */
  void reply(String to, String text, long at, long n, boolean news, boolean late) {
    String request = news ? lastRequest() : to;
    if (state == State.ENDED) {
      replyAfterEnd(request, text);
      return;
    }
    assistantAway("");
    Held h = new Held(request, text, n, news, clock.getAsLong());
    long since;
    boolean old;
    String dropped = null;
    boolean speaking = segmenter.speaking(); // Asked before the session's lock (lock order).
    synchronized (this) {
      if (state == State.ENDED) { // Ended meanwhile: end() took what was waiting.
        replyAfterEnd(request, text);
        return;
      }
      long[] w = working.get(request);
      if (w != null) w[0]++;
      since = w == null ? -1 : clock.getAsLong() - w[1];
      Integer number = requestNumber.get(request);
      h.answers = number == null ? 0 : number;
      // Not kept for later (its voice isn't even fetched): a reply for an older message, or one
      // arriving while you're saying something (words of yours this turn: dropsReplies).
      if (outdated(h)) dropped = "it answers an older message than your latest";
      else if (late) dropped = "it was written before your latest message";
      else if (stopped(h)) dropped = "you talked over this answer";
      else if (dropsReplies(yourTurn(clock.getAsLong(), speaking))) dropped = "it came during your turn";
      old = dropped != null;
      if (old) outdated.add(new Note(n, ""));
      else held.addLast(h);
    }
    if (old) {
      log("reply to " + request + " dropped unplayed (" + text.length() + " characters): "
          + dropped
          + "; your next message says it didn't play");
      reason("A reply wasn't played: you've said more since. Your next message says so");
      listener.changed();
      return;
    }
    log("reply " + n + " to " + request + (news ? " (news)" : "") + " (" + text.length() + " characters" + (since < 0 ? "" : ", " + since + " ms after your message went")
        + (at <= 0 ? "" : ", " + Math.max(0, System.currentTimeMillis() - at) + " ms after it was written") + ")");
    prepare(h);
    readNext(); // Says why it waits, if it does.
    listener.changed();
  }

  /**
   * Is this reply for a turn before your newest: it answers an older message than the latest
   * handed over (also one still on its way; a reply without a request of ours counts as older
   * once a message went)? Such a reply is never played. One answering the message on its way
   * waits until it's delivered, then plays; one arriving while words of yours are this turn's is
   * dropped too (reply(): dropsReplies).
   */
  private synchronized boolean outdated(Held h) {
    return h.answers < handedOff;
  }

  /** A reply after the call's end isn't played: the end tells of it, or it came too late even for that. */
  private void replyAfterEnd(String request, String text) {
    log("reply to " + request + " after the call's end (" + text.length() + " characters): not played");
  }

  /** The answer to this message is complete. Text to insert came with nothing to say: that is said. */
  void done(String to) {
    boolean quietly;
    synchronized (this) {
      if (!requests.contains(to) || !finished.add(to)) return;
      long[] w = working.remove(to);
      quietly = inserts.contains(to) && (w == null || w[0] == 0) && state != State.ENDED;
    }
    assistantAway("");
    if (quietly) {
      reason("The text is ready, in your notes.");
      notice(tr("The text is ready, in your notes."));
    }
    listener.changed();
  }

  /** Text to insert came for this message. */
  synchronized void inserted(String to) {
    inserts.add(to);
  }

  /** No (complete) answer comes to this message. */
  void failed(String to, String why) {
    synchronized (this) {
      if (!requests.contains(to) || !finished.add(to) || state == State.ENDED) return;
      working.remove(to);
    }
    assistantAway("");
    cue(Cue.FAILED);
    reason("No answer to your message: %1$s", why);
    notice(tr("No answer to your message: %1$s", why));
    listener.changed();
  }

  /** Messages that aren't there yet and go by themselves. */
  private final java.util.Set<String> late = java.util.concurrent.ConcurrentHashMap.newKeySet(), lateOver = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** Also once the call is over. */
  boolean notThereYet() {
    return !lateOver.containsAll(late);
  }

  /** A message that wasn't there yet arrived after all. */
  void arrived(String request) {
    lateOver.add(request);
    synchronized (this) {
      if (!requests.contains(request) || state == State.ENDED) return;
      if (!finished.contains(request)) working.putIfAbsent(request, new long[] {0, clock.getAsLong()});
    }
    deliveredAt = clock.getAsLong();
    log("sent " + request + " after all");
    cue(Cue.SENT);
    reason("Sent ✓");
  }

  /** A message that wasn't there yet was refused: it's in the notes now, for your Send. */
  void stays(String request, String why) {
    lateOver.add(request);
    synchronized (this) {
      if (!requests.contains(request) || state == State.ENDED) return;
    }
    log("not sent " + request + ": " + why);
    cue(Cue.FAILED);
    reason("Not sent: %1$s. It's in your notes, to send yourself", why);
  }

  /** Fetches a reply's audio (on the voices queue); once ready it plays when it may. */
  private void prepare(Held h) {
    try {
      voices.execute(
          () -> {
            long start = clock.getAsLong();
            try {
              h.prepared = speaker.prepare(h.request, h.text);
              if (h.dropped) {
                speaker.drop(h.prepared); // Dropped while its voice was fetched.
                return;
              }
              log("voice ready for " + h.request + " in " + (clock.getAsLong() - start) + " ms");
            } catch (RuntimeException ex) {
              log("voice not ready for " + h.request + ": " + ex.getMessage());
            }
            h.readyAt = clock.getAsLong();
            h.ready = true;
            readNext();
          });
    } catch (java.util.concurrent.RejectedExecutionException ended) {
      /* The call ended. */
    }
  }

  /**
   * The next waiting reply plays once its audio is ready and nobody has the turn (silence): never
   * during your turn (yourTurn). A reply that would play while you're saying something (words of
   * yours this turn) isn't kept for later: it's dropped, and your next
   * message (or the call's end) tells the assistant it didn't play, so it brings it up again if it
   * still matters, as in a conversation where something was interrupted. It only waits for speech
   * without words yet (maybe noise) and for your message being sent (it may answer that one). Why
   * it waits is shown once per reason, and when it plays after waiting; while its voice is fetched
   * the seconds count up on screen.
   */
  private void readNext() {
    noteTurn();
    Held next;
    int token;
    String waits, plays = null;
    long now = clock.getAsLong(), fetching = 0;
    List<Held> talkedOver = null;
    boolean speaking = segmenter.speaking(); // Asked before the session's lock (lock order).
    synchronized (this) {
      if (state != State.LISTENING || held.isEmpty()) return;
      Held first = held.peekFirst();
      waits = holds(first, now, speaking);
      if (dropsReplies(waits)) {
        talkedOver = new ArrayList<>(held);
        held.clear();
        for (Held w : talkedOver) {
          w.dropped = true;
          outdated.add(new Note(w.n, ""));
        }
      } else if ("voice".equals(waits)) {
        // Shown from a second on (a voice is usually ready by then), and counted up each second.
        fetching = (now - first.arrived) / 1000;
        if (fetching < 1 || fetching == first.voiceShown) return;
        first.voiceShown = fetching;
      } else if (waits != null) {
        if (waits.equals(first.toldWhy)) return;
        first.told = true;
        first.toldWhy = waits;
      } else if (first.told) {
        plays = first.toldWhy == null ? "" : first.toldWhy;
      }
    }
    if (talkedOver != null) {
      for (Held w : talkedOver) {
        speaker.drop(w.prepared); // Let go when it comes, if it's still fetched.
        log("reply to " + w.request + " dropped unplayed (" + w.text.length() + " characters): you're saying something (" + waits + "); your next message says it didn't play");
      }
      if (talkedOver.size() == 1) reason("A reply wasn't played: you were saying something. Your next message says so");
      else reason("%1$d replies weren't played: you were saying something. Your next message says so", talkedOver.size());
      listener.changed();
      return;
    }
    if (waits != null) {
      switch (waits) {
        case "voice" -> {
          ongoing("Reply waits: its voice is being fetched (%1$d s)", fetching);
          return;
        }
        case "speaking" -> reason("Reply waits: you're talking");
        case "writing down" -> reason("Reply waits: checking whether you're done");
        case "sending" -> reason("Reply waits: your message is being sent");
        default -> reason("Reply waits: you're talking");
      }
      readNext(); // It may play right away after all (it was told, so this doesn't repeat).
      return;
    }
    boolean noWords = "speaking".equals(plays) && streaming(), went = "sending".equals(plays);
    if (plays != null && noWords) reason("Reply plays: that sound brought fewer than 2 words of yours");
    else if (plays != null && went) reason("Reply plays: your message went");
    else if (plays != null) reason("Reply plays: your turn is over");
    // A sound that hasn't counted as speech yet ends as noise (if it was you, talking on over the
    // reply interrupts it). Without live text, speech going on (a reply past its cap) ends as a
    // part of your turn, so the reset below doesn't lose it. With live text, a reply only plays
    // when that sound brought fewer than 2 words of yours (not your turn): it isn't cut into a
    // part to check or send (the reset below drops it); the live text keeps any word of it.
    if (!streaming()) segmenter.flush(segmenter.speaking());
    synchronized (segmenter) { synchronized (this) { // In that order: it's reset in one step with the turn.
      if (state != State.LISTENING || held.isEmpty() || holds(held.peekFirst(), clock.getAsLong(), segmenter.speaking()) != null) return;
      next = held.removeFirst();
      state = State.READING;
      reply = next.text;
      current = next;
      playing = false;
      // Pieces a long one was cut into go with it (the reset below).
      if (streaming())
        synchronized (turnAudio) {
          if (turnAudio.removeAll(stretchParts)) turnVersion++;
          kept();
        }
      // With live text, a sound going on now brought fewer than 2 words of yours (else the reply
      // would wait): it wasn't your turn, so the floor it took is open again.
      boolean freed = streaming() && takenByYou && !hasTurn();
      if (freed) {
        takenByYou = false;
        speechSinceWords.set(0);
      }
      boolean goesOn = goesOn(next, clock.getAsLong());
      // The microphone stays on: what it hears over the reply goes to the segmenter, afresh. Only a
      // sound going on between two pieces of an answer goes on over the next (its first word may be
      // there already, the second not yet). Not when live text had words of your turn before it.
      boolean over = goesOn && overWas && streaming() && segmenter.candidate() && !dropStretch && !restDue;
      if (!over) {
        segmenter.reset();
        sounds.dropGoing();
      }
      synchronized (turnAudio) {
        stretchParts.clear();
      }
      if (freed) log("floor: open (that sound brought fewer than " + BARGE_WORDS + " words of yours)");
      dropStretch = false; // Whatever stretch was going on is gone.
      segmenter.bursts = false;
      LiveText l = live;
      // Sounds over it go to live transcription only while its text is empty (a turn of yours
      // isn't mixed with them); else they're written down to check.
      overLive = over || streaming() && l.text().isEmpty();
      if (overLive) restDue = false; // No words are waiting: what it hears from here is over the reply.
      overFed = overHeard = over;
      overProbing = overTold = overFailTold = false;
      overProbes = 0;
      overProbed = 0;
      overLogged = "";
      synchronized (overParts) {
        overParts.clear();
        overGoing = 0;
      }
      overBefore = goesOn ? readText : "";
      overOld = over ? oldWords() : "";
      overFrom = reading + 1;
      token = nextReading();
    }}
    startReading(next, token);
  }

  /** Under the session's lock: another reading begins; its number. */
  private int nextReading() {
    readingSince = clock.getAsLong();
    readingDeadline = readingSince + START_MS;
    return ++reading;
  }

  /** The next piece of the answer (or of news) read last, a moment after it. */
  private boolean goesOn(Held next, long now) {
    // News goes on only under the same message of yours: said since, it's news again.
    boolean same = next.news == readNews && next.answers == readAnswer && (next.news || next.answers > 0);
    return same && now - readUntil < GOES_ON_MS;
  }

  /** What live text has had for so long that it isn't you cutting in now; what came just now may be your first word. */
  private String oldWords() {
    LiveText l = live;
    String t = l == null ? "" : l.text();
    return !t.isEmpty() && clock.getAsLong() - overTextAt >= LIVE_LAG_MS ? t : "";
  }

  /**
   * A piece of an answer was read to its end while a sound goes on (drums, a pan, or your first
   * words): the next piece follows at once, as if it were one text. The microphone keeps what it
   * has of the sound, so words begun over the last piece still stop the answer. Not when the next
   * isn't there yet, or something other than a sound holds it: then false, and the reading ends.
   */
  private boolean playOn(int token) {
    Held next;
    int then;
    synchronized (segmenter) { synchronized (this) { // In that order, as readNext.
      if (token != reading || state != State.READING || !segmenter.candidate()) return false;
      long now = clock.getAsLong();
      next = held.peekFirst();
      if (next == null || !next.ready || !goesOn(next, now) || outdated(next) || yourTurn(now, false) != null) return false;
      held.removeFirst();
      String before = (overBefore + " " + reply).trim();
      overBefore = before.substring(Math.max(0, before.length() - 300));
      String old = oldWords();
      if (!old.isEmpty()) overOld = old;
      reply = next.text;
      current = next;
      playing = false;
      synchronized (overParts) { // Only the sound going on can still be yours, and what is being written down.
        overParts.subList(0, overParts.size() - overGoing).removeIf(p -> !overChecking.contains(p));
      }
      overProbes = 0;
      then = nextReading();
    }}
    log("a sound goes on as this piece ended: the answer plays on, " + BARGE_WORDS + " words of yours stop it");
    startReading(next, then);
    return true;
  }

  /** Reads this one aloud: it has the floor already. */
  private void startReading(Held next, int token) {
    status = "reading";
    log("floor: the assistant, reading " + next.request);
    noteTurn();
    // The next sentence of an answer goes on where the last one stopped: no sound between them.
    boolean goesOn = goesOn(next, clock.getAsLong());
    readAnswer = next.answers;
    readNews = next.news;
    if (!goesOn) cue(Cue.REPLY);
    sender.reading(next.n);
    listener.changed();
    synchronized (this) {
      if (token != reading || state != State.READING) return; // You stopped it just now.
    }
    try {
      speaker.play(
          next.request,
          next.text,
          next.prepared,
          new Playback() {
            public void started(long durationMs) {
              synchronized (HandsFreeSession.this) {
                if (token != reading || state != State.READING) return;
                playing = true;
                readingDeadline = clock.getAsLong() + durationMs + OVERRUN_MS;
              }
              long now = clock.getAsLong();
              log(String.format(java.util.Locale.ROOT, "audio started (%.1f s) after %d ms", durationMs / 1000.0, now - readingSince));
              // Where the time went between the reply arriving and you hearing it.
              log(String.format(
                  java.util.Locale.ROOT,
                  "timing %s: voice %d ms, then waiting %d ms, then starting %d ms (%.1f s from arrival)",
                  next.request, next.readyAt - next.arrived, readingSince - next.readyAt, now - readingSince, (now - next.arrived) / 1000.0));
            }

            public void ended(boolean played) {
              finishReading(token, played, tr("the voice stopped"));
            }
          });
    } catch (RuntimeException ex) {
      log("the voice failed: " + ex.getMessage());
      finishReading(token, false, tr("the voice failed (%1$s)", ex.getMessage()));
    }
  }

  /**
   * Does what holds a reply mean you're saying something, so it's dropped rather than kept: words
   * of yours this turn (live text, or written down at a pause). Speech without words yet (maybe
   * noise: a reply then plays if the turn comes to nothing) and your
   * message being sent (the reply may answer it) keep it waiting.
   */
  private boolean dropsReplies(String waits) {
    if (waits == null || waits.equals("voice") || waits.equals("sending")) return false;
    // Only a turn of yours (late live words of a message that went, with nobody on the floor, are
    // let go by tick instead), and only words that can become a message: not a send or end word
    // on its own ("over" just after your message went), nor what speech models write for noise.
    if (!takenByYou && !hasTurn()) return false;
    // With live text, a sound in its first seconds (fewer than 2 words yet) only holds a reply.
    if (streaming() && waits.equals("speaking")) return false;
    return saysSomething(turnPrefix + " " + pending);
  }

  /** Words that are more than a send or end word, or a speech model's text for noise. */
  private boolean saysSomething(String text) {
    String t = text.trim();
    for (int i = 0; i < 4 && !t.isEmpty(); i++) { // "Over. Over." too.
      String cut = HandsFree.endsWith(t, sendWords);
      if (cut == null) cut = HandsFree.endsWith(t, endWords);
      if (cut == null) break;
      t = cut.trim();
    }
    String n = HandsFree.normalize(t);
    if (n.isEmpty() || NOISE_TEXTS.contains(n)) return false;
    for (String w : n.split(" ")) if (!FILLERS.contains(w)) return true;
    return false;
  }

  /**
   * Why the first waiting reply can't play now: it's your turn (yourTurn's why) or "voice" (its
   * audio isn't ready); null when it can.
   */
  private String holds(Held first, long now, boolean speaking) {
    // The answer goes on: a sound that began over it long ago has shown it's no words of yours.
    boolean known = streaming() && goesOn(first, now) && now - soundAt >= LIVE_LAG_MS;
    String yours = yourTurn(now, speaking && !known);
    if (yours != null) return yours;
    return first.ready ? null : "voice";
  }

  /**
   * Is it your turn, and why: "unsent words", "speaking", "writing down" (a check of your turn)
   * or "sending" (Send pressed, or a message on its way); null when it isn't. Unsent words come
   * from live transcription while it works for this turn: your turn starts once BARGE_WORDS (2)
   * words of yours are in the live text since your last message (or kept from before; fillers and
   * noise texts don't count), so loudness alone doesn't give you the turn and holds a reply only
   * the LIVE_LAG_MS live text may need to show your first words;
   * from then on everything holds it, pauses included. Without it (off, no key, failed) they come
   * from your unsent audio parts (and their words written down), and speech holds the turn while it
   * goes on. A sound that hasn't counted as speech (a cough, noise) never does. Unsent words hold
   * it also through a pause Jev called not done: a reply never plays into the middle of what you're
   * saying. It waits until your message goes (then it's dropped and noted in it) or your turn comes
   * to nothing.
   */
  String yourTurn(long now) {
    return yourTurn(now, segmenter.speaking());
  }

  /** As above; speaking is the segmenter's answer, asked before the session's lock is taken (lock order). */
  private String yourTurn(long now, boolean speaking) {
    if (streaming()) {
      // Your turn: 2 words of yours. Before that a sound (or one word) holds a reply only while
      // live text may still lag (below); if it plays, 2 words of yours over it stop it (barge-in).
      // (pending already starts with what's kept from before, turnPrefix; alone it's that.)
      boolean turn = ownWords(pending.isEmpty() ? turnPrefix : pending, "", 0) >= BARGE_WORDS;
      if (turn && transcribing.get() > 0) return "writing down";
      if (turn) return "unsent words";
      // Live text comes a second or two after the voice: a sound that just started may be your
      // first words (2.2 s measured in a call), so a reply waits up to 3 s rather than start into them. After that, still
      // fewer than 2 words: it isn't your turn (a TV, noise), and the reply plays.
      if (speaking && now - stretchAt < LIVE_LAG_MS) return "speaking";
    } else {
      if (speaking) return "speaking";
      if (transcribing.get() > 0) return "writing down";
      if (hasTurn() || !pending.isEmpty()) return "unsent words";
    }
    if (outgoing.get() > 0 || sendPressed) return "sending";
    return null;
  }

  /** The message whose answer (or under which news) was read last (its number), and when that reading ended. */
  private volatile int readAnswer;
  /** Was it news (it answers no message)? It comes in pieces too. */
  private volatile boolean readNews;
  private volatile long readUntil = Long.MIN_VALUE / 2;
  static final long GOES_ON_MS = 5_000;

  /** Whose turn it was when last logged: "yours (why)", "ours (a reply plays)" or "silence". */
  private String turnLogged = "silence";

  /**
   * Logs each change of turn, so the log shows why a reply waited: "turn: yours (unsent words)",
   * "turn: ours (a reply plays)", "turn: silence (sent)".
   */
  private void noteTurn() {
    if (state == State.ENDED) return;
    String why = state == State.READING ? null : yourTurn(clock.getAsLong());
    String now = state == State.READING ? "ours (a reply plays)" : why != null ? "yours (" + why + ")" : "silence";
    String was;
    synchronized (this) {
      if (turnLogged.equals(now)) return;
      was = turnLogged;
      turnLogged = now;
    }
    if (!now.equals("silence")) log("turn: " + now);
    else
      log("turn: silence (" + switch (was) {
            case "ours (a reply plays)" -> "the reply ended";
            case "yours (sending)" -> "sent";
            case "yours (writing down)" -> "nothing to send";
            case "yours (speaking)" -> "fewer than 2 words";
            default -> "your words were let go";
          } + ")");
  }

  /**
   * Reading number token ended (finished or given up): the floor is open again. A reply that didn't
   * play is noted in your next message as not heard.
   */
  private void finishReading(int token, boolean played, String why) {
    boolean heard, started;
    Held failed, whole;
    synchronized (this) {
      if (token != reading || state != State.READING) return;
      started = playing;
      heard = played && playing;
      failed = heard ? null : current;
      whole = heard ? current : null;
    }
    Note note = null;
    Held again = null;
    readUntil = clock.getAsLong();
    if (whole != null) readText = whole.text;
    else if (started && failed != null) readText = failed.text; // Its echo comes late too.
    if (heard) {
      log("reply played to the end");
      Held was = whole;
      if (was != null) sender.heard(was.n);
    }
    else if (failed != null && started) {
      // Part of it was heard: not played again from its start; your next message says how far.
      int at = speaker.heardChars();
      note = new Note(failed.n, heardWords(failed.text, at));
      log("reply stopped part-way (" + why + ", at character " + at + " of " + failed.text.length() + "): not played again; your next message says how far");
      cue(Cue.FAILED);
      reason("Reply stopped part-way (%1$s): your next message says how far you heard", why);
    } else if (failed != null && failed.failures < RETRIES) {
      // Never given up at once: its voice is fetched again (the voice model, else Android's).
      again = new Held(failed.request, failed.text, failed.n, failed.news, clock.getAsLong());
      again.failures = failed.failures + 1;
      again.answers = failed.answers; // Still the answer to the same message: not taken for outdated.
      log("reply not played (" + why + "): trying again (" + again.failures + " of " + RETRIES + ")");
      reason("Reply couldn't be played (%1$s): trying again", why);
    } else {
      note = failed == null ? null : new Note(failed.n, "");
      log("reply not heard: noted in your next message");
      cue(Cue.FAILED);
      reason("Reply couldn't be played: %1$s. Your next message says so", why);
    }
    if (heard && playOn(token)) return;
    if (!endReading(token, note, true, false)) return;
    if (again != null) {
      synchronized (this) {
        held.addFirst(again);
      }
      prepare(again);
    }
    readNext();
  }

  /** A reply that couldn't be played is tried once more before your message notes it. */
  static final int RETRIES = 1;

  /**
   * Ends reading number token: note (if any) goes with your next message; tail mutes the
   * microphone a moment and forgets what it heard during the reply. Not when you talked over it:
   * then your speech goes on, as your turn. False if it had ended.
   */
  private boolean endReading(int token, Note note, boolean tail, boolean barge) {
    boolean wasLive;
    synchronized (segmenter) { synchronized (this) { // In that order: it's reset in one step with the turn.
      if (token != reading || state != State.READING) return false;
      if (note != null) unheard.add(note);
      // You started talking over its last words: they're kept, the microphone stays on.
      if (tail && segmenter.candidate()) tail = false;
      wasLive = overLive && overHeard;
      overWas = overLive;
      overLive = overFed = false;
      current = null;
      mutedUntil = tail ? clock.getAsLong() + TAIL_MS : 0;
      tailHeard = false;
      if (tail) {
        segmenter.reset();
        sounds.dropGoing();
        dropStretch = false;
      }
      segmenter.bursts = true;
      reply = "";
      state = State.LISTENING;
    }}
    status = "listening";
    if (!barge) {
      int overs;
      synchronized (segmenter) { synchronized (overParts) { // In that order, as the microphone takes them.
        overs = overParts.size();
        // You talked on over its last words for long: what was cut off that stretch is yours too.
        if (!tail && segmenter.speaking())
          for (int i = overParts.size() - overGoing; i < overParts.size(); i++) addPart(overParts.get(i), i > overParts.size() - overGoing, false);
        overParts.clear();
        overGoing = 0;
      }}
      LiveText l = live;
      if (tail) {
        // Sounds over it that had words, too few of yours: live transcription forgets them. Not
        // when none came: a discard then guesses the next stretch is theirs, and would swallow
        // what you say right after the reply.
        if (wasLive && l != null && !l.text().isEmpty()) forget(l);
        if (wasLive || overs > 0) log("sounds over the reply had too few words of yours: dropped");
        if (!overLogged.isEmpty()) overNoWords();
      } else if (segmenter.speaking()) takeFloor("you were talking as the reply ended");
    }
    log("floor: " + (tail ? "open" : "you"));
    noteTurn();
    if (tail) reason("Mic paused %1$.1f s after the reply (echo)", TAIL_MS / 1000.0);
    listener.changed();
    return true;
  }

  /**
   * The call ended with words of yours not sent yet: they go now (written down first, if they
   * weren't), on the outbox, so before the call's end goes. liveMore: live transcription
   * may have words of yours that no part stands for. faint: a last sound that didn't count as speech,
   * written down if live transcription can't say whether it was a word (null: none).
   */
  private void sendUnsent(boolean liveMore, byte[] faint) {
    List<Sound> audio;
    String prefix;
    boolean fromLive = streaming(); // As the turn stood when you hung up.
    synchronized (turnAudio) {
      endTook = true; // From here on what you said is the end's to send, no check's.
      if (turnAudio.isEmpty() && turnPrefix.isEmpty() && taken == null && !taking && !(fromLive && liveMore) && faint == null) return;
      audio = new ArrayList<>(turnAudio);
      prefix = turnPrefix;
      turnAudio.clear();
      turnPrefix = "";
      turnVersion++;
      endAudio = audio; // Kept until its words are known.
      if (!prefix.isEmpty()) carried.add(prefix);
      kept();
    }
    log("ended with words not sent yet (" + audio.size() + " part(s)): they're sent before the call's end");
    outgoing.incrementAndGet();
    long queued = clock.getAsLong();
    Runnable last =
        () -> {
          String text = null, now = null;
          // After a check that is taking the final text right now. One that hangs far past its limit
          // isn't waited for: what you said is written down from its audio.
          boolean mine = false;
          try {
            mine = takes.tryLock(4 * TAKE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!mine) log("a check still waits for the final text: your last words are written down from their audio");
            else if (fromLive && streaming()) {
              now = live.take(TAKE_MS);
              textGone();
            }
          } catch (Exception ex) {
            liveFailed(ex.getMessage());
          } finally {
            if (mine) takes.unlock();
          }
          // Words a check had taken when you hung up ("over", then End) go here, once: it didn't send them.
          Taken t;
          String first = prefix;
          List<Sound> rest = audio;
          List<Sound> missed = new ArrayList<>();
          synchronized (turnAudio) {
            t = taken;
            taken = null;
            discarded = true; // Nothing taken after this is waited for: it's in what goes now.
            if (t != null) {
              carried.remove(prefix);
              if (!prefix.isEmpty()) carried.add(prefix);
              if (!t.words().isEmpty()) carried.add(t.words());
              rest = new ArrayList<>();
              for (Sound p : audio) if (notLive.contains(p) || !t.all && !t.audio.contains(p)) rest.add(p);
              endAudio = rest;
              kept();
            }
            else if (now == null && faint != null) {
              log("live transcription failed at the end: your last sound is written down too");
              rest = new ArrayList<>(audio);
              rest.add(sounds.add(faint, false, false));
              endAudio = rest;
              kept();
            }
            // Parts live transcription had no words for come before what it heard after them.
            if (t != null || now != null) for (Sound p : rest) if (notLive.contains(p)) missed.add(p);
          }
          List<Sound> lost = new ArrayList<>(); // Of those, what can't be written down this time either.
          if (t != null || !missed.isEmpty()) {
            if (!missed.isEmpty())
              try {
                writeTurn(missed, "end");
              } catch (Exception ex) {
                log("some of your last words couldn't be written down (" + ex.getMessage() + "): what was goes");
              }
            synchronized (turnAudio) {
              for (Sound p : missed) if (!written.containsKey(p)) lost.add(p);
              first = (prefix + " " + partsText(missed) + " " + (t == null ? "" : t.words())).replaceAll(" +", " ").trim();
              rest = new ArrayList<>(rest);
              rest.removeAll(missed);
              carried.remove(prefix);
              if (t != null) carried.remove(t.words());
              if (!first.isEmpty()) carried.add(first);
              endAudio = new ArrayList<>(rest);
              endAudio.addAll(lost);
              kept();
            }
          }
          if (t != null) log("ended while your final text was coming: it goes with the call's end (\"" + tail(t.words()) + "\")");
          // No live words for this audio: written down from it, as a pause or Send does.
          if (now != null && (t != null || rest.isEmpty() || !now.isEmpty())) text = (first + " " + now).trim();
          if (t != null && t.phrase != null && text != null && HandsFree.onlySendWords(text, sendWords)) text = "";
          boolean missing = false;
          if (text == null) {
            Whole all = startWhole(rest);
            String parts;
            try {
              Written w = writeTurn(rest, "end");
              parts = (first + " " + w.text()).trim();
              if (w.parts() > 0) log(String.format(java.util.Locale.ROOT, "your last words: %d new part(s), %.1f s, written down in %d ms", w.parts(), w.seconds(), w.ms()));
            } catch (Exception ex) {
              // What was written down before still goes (and all of it, if the whole pass works).
              missing = true;
              parts = (first + " " + partsText(rest)).trim();
              log("some of your last words couldn't be written down (" + ex.getMessage() + "): what was goes");
            }
            text = toSend(parts, all, first);
            if (missing && all != null && !text.equals(parts)) missing = false; // The whole pass has all of it.
          }
          long unwritten = 0;
          synchronized (turnAudio) {
            // What couldn't be written down stays: the call's end makes it a note to retry.
            List<Sound> left = new ArrayList<>();
            if (missing) for (Sound p : rest) if (!written.containsKey(p)) left.add(p);
            left.addAll(0, lost);
            missing |= !lost.isEmpty();
            endAudio = left;
            unwritten = bytes(left);
            carried.remove(first);
            if (!text.isEmpty()) carried.add(text);
            kept();
          }
          boolean note = unwritten > 0 && sounds.dir != null;
          long unstored = 0;
          boolean hung = false;
          if (note) {
            hung = !sounds.save(); // Tried once more before saying what there is.
            unstored = sounds.unstored(endAudio);
          }
          if (note && unstored > 0) {
            // Only what is true: what isn't in a file won't be in your notes.
            unstoredSaid = unstored;
            int gone = seconds(unstored), there = seconds(unwritten - unstored);
            log("your last words couldn't be written down, and " + gone + " s of them not stored (" + there + " s are)");
            if (text.isEmpty()) reason("Your last words couldn't be written down: not sent");
            else reason("Some of your last words couldn't be written down");
            if (unstored < unwritten && hung) reason("Storage doesn't respond: %1$d s of their recording are in your notes, to retry; %2$d s couldn't be stored", there, gone);
            else if (unstored < unwritten) reason("Storage is full: %1$d s of their recording are in your notes, to retry; %2$d s couldn't be stored", there, gone);
            else if (hung) reason("Storage doesn't respond: their recording (%1$d s) couldn't be stored, it isn't in your notes", gone);
            else reason("Storage is full: their recording (%1$d s) couldn't be stored, it isn't in your notes", gone);
          } else if (note && !text.isEmpty()) reason("Some of your last words couldn't be written down: their recording is in your notes, to retry");
          if (text.isEmpty()) {
            log(missing ? "your last words couldn't be written down: not sent" : "your last words had no words in them: nothing sent");
            // Said on screen too (e.g. kept while there was no internet): lost, never silently.
            if (unstored > 0) { /* Said above. */ }
            else if (note) reason("Your last words couldn't be written down: not sent. Their recording is in your notes, to retry");
            else if (missing && offline) reason("Your last words couldn't be written down without internet: not sent");
            else if (missing) reason("Your last words couldn't be written down: not sent");
            outgoing.decrementAndGet();
            return;
          }
          Handoff h = handOff(true);
          deliver(text, "end of the call", h, queued, true);
        };
    try {
      outbox.execute(last);
    } catch (java.util.concurrent.RejectedExecutionException ended) {
      new Thread(last, "last-words").start();
    }
  }

  /** Is there a turn of yours not sent yet (audio or words)? */
  private boolean hasTurn() {
    synchronized (turnAudio) {
      return !turnAudio.isEmpty() || !turnPrefix.isEmpty();
    }
  }

  /**
   * A part of your turn: its audio, written down at the next check. follows: it goes on where the
   * one before stopped (a stretch cut in two); going: it's the stretch going on, or a piece of it.
   */
  private Sound addPart(byte[] pcm, boolean follows, boolean going) {
    if (pcm.length == 0) return null; // The stretch ended with what was cut off it already.
    Sound part;
    synchronized (turnAudio) {
      part = sounds.add(pcm, follows, going);
      turnAudio.add(part);
      turnVersion++;
    }
    takenByYou = true;
    return part;
  }

  private static int seconds(long bytes) {
    return (int) Math.max(1, Math.round(bytes / (double) AudioFiles.BYTES_PER_SECOND));
  }

  private static long bytes(List<Sound> parts) {
    long bytes = 0;
    for (Sound p : parts) bytes += p.length;
    return bytes;
  }

  /** Under turnAudio's lock, after your turn changed: what is kept is what hasn't reached the assistant. */
  private void kept() {
    List<Sound> all = new ArrayList<>(turnAudio);
    all.addAll(endAudio);
    written.keySet().retainAll(all);
    notLive.retainAll(all);
    if (taken != null) all.removeAll(taken.audio); // Its words are kept instead.
    StringBuilder words = new StringBuilder();
    for (String t : carried) words.append(t.trim()).append(' ');
    sounds.keep(all, (words + " " + turnPrefix + (taken == null ? "" : " " + taken.words())).trim());
  }

  /** Where what you say is kept until the assistant has it (before the first frame). */
  void keepIn(CallSounds where) {
    where.onTrouble(
        why -> {
          if (why == null) {
            log("what you say is stored again");
            reason("What you say is stored again");
          } else {
            log("what you say can't be stored (" + why + "): kept in memory only");
            cue(Cue.FAILED);
            reason("What you say can't be stored (%1$s): until there's room it's only in memory, and lost if the app stops", why);
          }
        });
    sounds = where;
  }

  /** After the end: waits (at most ms) until nothing of this call is being written down or sent any more. */
  boolean awaitSettled(long ms) {
    long until = System.nanoTime() + ms * 1_000_000;
    if (!awaitDelivered(ms)) return false;
    try {
      while (outgoing.get() > 0) {
        if (System.nanoTime() > until) return false;
        Thread.sleep(200);
      }
      return true;
    } catch (InterruptedException ex) {
      return false;
    }
  }

  /** What the end said couldn't be stored, in bytes (soundsClosed). */
  private volatile long unstoredSaid;

  /**
   * After the end, once the call's sound is closed: it could be stored after the end said it
   * couldn't, so what it said is put right.
   */
  void soundsClosed() {
    long lost = sounds.lost();
    if (unstoredSaid == 0 || lost >= unstoredSaid) return;
    if (lost == 0) reason("It could be stored after all: the recording of your last words is in your notes, to retry");
    else reason("Part of it could be stored after all: %1$d s of your recording couldn't, the rest is in your notes, to retry", seconds(lost));
    unstoredSaid = 0;
  }

  /** Sent, and the assistant's reply hasn't come yet. */
  private boolean waitsForReply() {
    long now = clock.getAsLong();
    synchronized (this) {
      for (long[] w : working.values()) if (w[0] < 1 && now - w[1] < WORKING_MS) return true;
    }
    return false;
  }

  /**
   * Checks your turn, on the work queue: why is "pause" (a longer pause: written down; Jev is
   * asked only when it ends with a send or end word, a pause alone never sends), "button" (written
   * down and sent, no question) or "seed" (written down to show it).
   */
  private void check(String why) {
    transcribing.incrementAndGet();
    execute(() -> checkNow(why), () -> transcribing.decrementAndGet());
  }

  /** What a running check is doing: "writing", "asking" or "". */
  String checkStep() {
    return transcribing.get() == 0 ? "" : checkStep;
  }

  /**
   * Writes down audio with the speech model, at most writeTimeoutMs a try, twice: a request that
   * hangs is given up (and logged) rather than waited for.
   */
  private String writeDown(byte[] pcm, String why) throws Exception {
    byte[] wav = AudioFiles.wav(pcm);
    // Longer audio takes longer: 6 s plus 0.15 s per second of it (a 100 s turn gets 21 s; with a
    // fixed 6 s, turns of 80 to 115 s were given up every time).
    long limit = writeTimeoutMs + pcm.length * WRITE_MS_PER_SECOND / AudioFiles.BYTES_PER_SECOND;
    Exception last = null;
    for (int attempt = 1; attempt <= 2; attempt++) {
      java.util.concurrent.Future<String> f;
      try {
        f = speech.submit(() -> transcriber.transcribe(wav));
      } catch (java.util.concurrent.RejectedExecutionException ended) {
        return transcriber.transcribe(wav).trim(); // The call ended: your last words, here.
      }
      try {
        return f.get(limit, java.util.concurrent.TimeUnit.MILLISECONDS).trim();
      } catch (java.util.concurrent.TimeoutException slow) {
        f.cancel(true);
        log(String.format(java.util.Locale.ROOT, "writing down (%s, %.1f s of audio) took over %.0f s: %s", why, pcm.length / (double) AudioFiles.BYTES_PER_SECOND, limit / 1000.0, attempt == 1 ? "trying once more" : "given up"));
        if (attempt == 1) reason("Writing down took over %1$.0f s: trying once more", limit / 1000.0);
        last = new java.io.IOException(tr("the speech model took over %1$.0f s", limit / 1000.0));
      } catch (java.util.concurrent.ExecutionException ex) {
        throw ex.getCause() instanceof Exception e ? e : ex;
      }
    }
    throw last;
  }

  /**
   * Starts writing down these parts in one pass, in the background (or finds the pass already
   * started for them); null for a single part: its own pass is the whole.
   */
  private Whole startWhole(List<Sound> audio) {
    // Nor for a turn too long for one request: it's written down in batches (writeTurn), once.
    if (bytes(audio) > LONG_TURN_S * (long) AudioFiles.BYTES_PER_SECOND) return null;
    int stretches = 0;
    for (Sound p : audio) if (stretches == 0 || !p.follows) stretches++;
    if (stretches < 2) return null;
    Whole w;
    synchronized (turnAudio) {
      w = whole;
      if (w != null && w.parts.size() == audio.size()) {
        boolean same = true;
        for (int i = 0; i < audio.size() && same; i++) same = w.parts.get(i) == audio.get(i);
        if (same) return w;
      }
      w = new Whole(new ArrayList<>(audio), clock.getAsLong());
      whole = w;
    }
    Whole pass = w;
    java.util.concurrent.FutureTask<String> task =
        new java.util.concurrent.FutureTask<>(
            () -> {
              try {
                return writeDown(joined(pass.parts, null), "whole turn");
              } finally {
                pass.done = clock.getAsLong();
              }
            });
    pass.text = task;
    try {
      speech.execute(task);
    } catch (java.util.concurrent.RejectedExecutionException ended) {
      task.run(); // The call ended: your last words, here.
    }
    return pass;
  }

  /**
   * The text that goes: the whole turn's pass (prefix before it), waited for; without one (a
   * single part), or if it failed, the parts' text. The log says what it took and how many words
   * it changed.
   */
  private String toSend(String partsText, Whole w, String prefix) {
    if (w == null) return partsText;
    long start = clock.getAsLong();
    try {
      String all = (prefix + " " + w.text.get()).trim();
      log(String.format(java.util.Locale.ROOT, "whole turn (%d parts) written down in %d ms (waited %d ms for it); it changed %d of %d words of the parts' text",
          w.parts.size(), w.done - w.started, clock.getAsLong() - start, wordsChanged(partsText, all), HandsFree.normalize(partsText).split(" ").length));
      return all.isEmpty() ? partsText : all;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return partsText;
    } catch (java.util.concurrent.ExecutionException ex) {
      Throwable why = ex.getCause() == null ? ex : ex.getCause();
      log("the whole turn couldn't be written down (" + why.getMessage() + "): the parts' text goes");
      return partsText;
    }
  }

  /** How many words differ between two texts (words added, dropped or changed), case and punctuation ignored. */
  static int wordsChanged(String a, String b) {
    String na = HandsFree.normalize(a), nb = HandsFree.normalize(b);
    String[] x = na.isEmpty() ? new String[0] : na.split(" "), y = nb.isEmpty() ? new String[0] : nb.split(" ");
    int[] d = new int[y.length + 1];
    for (int j = 0; j <= y.length; j++) d[j] = j;
    for (int i = 1; i <= x.length; i++) {
      int diagonal = d[0];
      d[0] = i;
      for (int j = 1; j <= y.length; j++) {
        int was = d[j];
        d[j] = Math.min(Math.min(d[j] + 1, d[j - 1] + 1), diagonal + (x[i - 1].equals(y[j - 1]) ? 0 : 1));
        diagonal = was;
      }
    }
    return d[y.length];
  }

  /** A turn's text, and what writing it down took: the parts that were new, their seconds, and how long. */
  record Written(String text, int parts, double seconds, long ms) {}

  /**
   * The text of a turn's parts: those written down before as they were, the new ones written down
   * now, together in one pass (usually there's one: the part that just ended). Each part ends in
   * a pause, so no word is cut between two.
   */
  private Written writeTurn(List<Sound> audio, String why) throws Exception {
    return writeTurn(audio, why, LONG_TURN_S);
  }

  /**
   * As above; new parts longer than most seconds in all are written down in batches of up to
   * CATCH_UP_BATCH_S, at the parts' edges. A batch written stays written, also when a later one fails.
   */
  private Written writeTurn(List<Sound> audio, String why, int most) throws Exception {
    List<Sound> fresh = new ArrayList<>();
    synchronized (turnAudio) {
      for (Sound p : audio) if (!written.containsKey(p)) fresh.add(p);
    }
    long ms = 0;
    long all = bytes(fresh);
    boolean whole = all <= most * (long) AudioFiles.BYTES_PER_SECOND;
    long start = clock.getAsLong();
    for (int end = 0; end < fresh.size(); ) {
      int from = end;
      long batch = 0;
      do batch += fresh.get(end++).length;
      while (end < fresh.size() && (whole || batch + fresh.get(end).length <= CATCH_UP_BATCH_S * (long) AudioFiles.BYTES_PER_SECOND));
      List<Sound> now = fresh.subList(from, end);
      List<Sound> unread = new ArrayList<>();
      byte[] pcm = joined(now, unread);
      if (!unread.isEmpty()) unreadable(unread);
      String t = pcm.length == 0 ? "" : writeDown(pcm, why);
      ms = clock.getAsLong() - start;
      synchronized (turnAudio) {
        for (Sound p : now) written.put(p, "");
        written.put(now.get(now.size() - 1), t);
      }
    }
    return new Written(partsText(audio), fresh.size(), all / (double) AudioFiles.BYTES_PER_SECOND, ms);
  }

  /** Stored sound of your turn that can't be read back: the rest goes without it, and it's said. */
  private void unreadable(List<Sound> parts) {
    long kept = 0, gone = 0;
    for (Sound p : parts)
      if (sounds.setAside(p)) kept += p.length;
      else if (sounds.has(p)) gone += p.length;
    if (kept + gone == 0) return; // It went meanwhile.
    cue(Cue.FAILED);
    if (kept > 0) reason("%1$d s of what you said can't be read from storage: the rest goes without it. Its recording comes to your notes after the call", seconds(kept));
    if (gone > 0) reason("%1$d s of what you said are gone from storage: the rest goes without them", seconds(gone));
  }

  /** What these parts said, those written down so far, joined. */
  private String partsText(List<Sound> audio) {
    StringBuilder text = new StringBuilder();
    synchronized (turnAudio) {
      for (Sound p : audio) {
        String t = written.getOrDefault(p, "");
        if (!t.isEmpty()) text.append(text.length() == 0 ? "" : " ").append(t);
      }
    }
    return text.toString();
  }

  /** A turn longer than this (5 minutes) is written down in batches, and not once more as a whole. */
  static final int LONG_TURN_S = 300;

  /** Writing down a turn going on failed (said once, until it works again). */
  private volatile boolean piecesFailed;

  /** On the work queue, without live transcription: a very long turn, still going on, is written down so far. Nothing is decided. */
  private void writePieces() {
    List<Sound> audio;
    String prefix;
    synchronized (turnAudio) {
      audio = new ArrayList<>(turnAudio);
      prefix = turnPrefix;
    }
    if (audio.isEmpty()) return;
    checkStep = "writing";
    try {
      Written w = writeTurn(audio, "a long turn going on");
      piecesFailed = false;
      if (state == State.ENDED) return;
      pending = (prefix + " " + w.text()).trim();
      log(String.format(java.util.Locale.ROOT, "a long turn going on: %.1f s written down in %d ms", w.seconds(), w.ms()));
      listener.changed();
    } catch (Exception ex) {
      log("a long turn going on couldn't be written down so far (" + ex.getMessage() + "): kept; tried again as it goes on, at your pause or with Send");
      if (piecesFailed) return;
      piecesFailed = true;
      cue(Cue.FAILED);
      reason("Couldn't write down %1$.1f s of what you said: %2$s", bytes(audio) / (double) AudioFiles.BYTES_PER_SECOND, ex.getMessage());
    }
  }

  private void checkNow(String why) {
    checkThread = Thread.currentThread();
    checkSince = clock.getAsLong();
    checkWhy = why;
    if (why.equals("pause")) judgeAfterStretch = false; // Whatever was put off is judged now.
    boolean button = why.equals("button") || why.equals("rest") && sendAfterFlush;
    try {
      if (state == State.ENDED) return;
      if (why.endsWith(" phrase")) {
        phrase(why.equals("end phrase"));
        return;
      }
      if (why.equals("catch-up")) {
        catchUpNow();
        return;
      }
      if (why.equals("piece") && (streaming() || catchUp || offline)) return; // Not needed any more, or not now.
      if (why.equals("rest") || why.equals("pause") && restDue && !hasTurn()) {
        takeRest();
        why = sendAfterFlush ? "button" : "pause"; // Send pressed during the stretch: it goes.
      }
      if (catchUp && !button && !why.equals("seed")) {
        // Live transcription missed part of this turn: a pause decides nothing until it's back
        // and that part is written down (a failed catch-up is tried again here). Send still sends.
        if (cut && !offline) catchUpNow();
        else log("check (" + why + "): kept, not written down yet: " + (offline ? "no internet connection" : "live transcription is connecting again"));
        listener.changed();
        return;
      }
      if (why.equals("piece")) {
        writePieces();
        return;
      }
      List<Sound> audio;
      String prefix;
      int version;
      synchronized (turnAudio) {
        audio = new ArrayList<>(turnAudio);
        prefix = turnPrefix;
        version = turnVersion;
      }
      if (audio.isEmpty() && prefix.isEmpty()) {
        if (button) {
          sendAfterFlush = false;
          sendPressed = false;
          if (clock.getAsLong() - sentAt < 10_000) {
            log("send: your message had already gone");
            reason("Send: your message had already gone");
          } else reason("Nothing to send: no words were written down");
          listener.changed();
        }
        return;
      }
      long start = clock.getAsLong();
      writingSince = start;
      quietAt = start - segmenter.silentMs();
      listener.changed();
      String text = prefix;
      double seconds = bytes(audio) / (double) AudioFiles.BYTES_PER_SECOND;
      Written w = new Written("", 0, 0, 0);
      LiveText l = live;
      boolean streamed = streaming() && !why.equals("seed");
      if (!audio.isEmpty() && offline) {
        // No internet: kept for when it's back (connection()); sending it now would only time
        // out. Live transcription heard none of it, so it's written down from its audio then, not
        // taken as noise.
        keptOffline = true;
        // Live transcription never heard it: written down from its audio once live transcription
        // is back (catch-up), or the whole turn at a pause without live transcription; Send after
        // the connection is back sends it all (the live text alone would lose it).
        if (l != null && l.working()) startCatchUp("had no internet connection");
        else batchTurn("had no internet connection");
        log(String.format(java.util.Locale.ROOT, "check (%s): %.1f s kept, not written down: no internet connection", why, seconds));
        reason("No internet connection: %1$.0f s of what you said is kept", seconds);
        sendAfterFlush = false;
        sendPressed = false;
        if (button) sendWhenOnline = true;
        listener.changed();
        // Back since this check found no connection: connection() may have looked before Send was
        // put off, and then nobody would send it.
        if (!offline && takeSendWhenOnline()) check("button");
        return;
      }
      int stalledWords = -1; // The live text's words when it was just taken for stuck.
      if (streamed && why.equals("pause") && !keptOffline && seconds >= STALL_SECONDS && !stallCleared) {
        int words = HandsFree.normalize(l.text()).isEmpty() ? 0 : HandsFree.normalize(l.text()).split(" ").length;
        if (words < seconds * STALL_WORDS_PER_SECOND) {
          stalledWords = words;
          batchTurn = true;
          streamed = false;
          log(String.format(java.util.Locale.ROOT, "live text looks stuck (%d words for %.1f s of speech): this turn is written down from its audio", words, seconds));
          reason("Live transcription looks stuck (%1$d words for %2$.0f s): your words are written down instead", words, seconds);
          cue(Cue.FAILED);
        }
      }
      String liveText = null;
      boolean offLive = false;
      int liveWas = 0; // How much live text there was before writing down (offLive).
      if (streamed) {
        try {
          checkStep = "writing";
          liveText = why.equals("pause") ? l.text() : takeLive(l, null, audio);
          if (liveText != null) text = (prefix + " " + liveText).trim();
        } catch (Exception ex) {
          liveFailed(ex.getMessage());
        }
        if (liveText == null) {
          if (state == State.ENDED) return; // The call's end sends it (end()).
          streamed = false;
        }
        if (streamed && liveText.isEmpty() && !audio.isEmpty()) {
          // Audio but no live words (yet): written down from the audio rather than dropped.
          log(String.format(java.util.Locale.ROOT, "no live text for %.1f s of your speech: written down from its audio", seconds));
          // Not silent: no preview this turn, and a send word in it waits for the pause.
          reason("Live transcription brought no words for %1$.1f s of your speech: written down from its audio", seconds);
          if (speechSinceWords.get() < NO_WORDS_MS) cue(Cue.FAILED); // Else it sounded already (noWords).
          streamed = false;
          synchronized (turnAudio) {
            notLive.addAll(audio);
          }
          offLive = why.equals("pause");
          liveWas = l.text().length();
          text = prefix;
        }
      }
      // Parts it had no words for go too: written down now, before what it heard after them.
      if (streamed && (!why.equals("pause") || HandsFree.endsWith(text, sendHeard) != null || HandsFree.endsWith(text, endWords) != null)) {
        int changed = missedParts();
        if (changed < 0) return; // The call's end sends it (end()).
        if (changed > 0) {
          version += changed; // Its own change isn't you going on.
          synchronized (turnAudio) {
            audio.retainAll(turnAudio);
            prefix = turnPrefix;
          }
          text = (prefix + " " + liveText).trim();
        }
      }
      // What would be sent is written down whole meanwhile (not for the screen alone). Not for
      // parts live transcription missed at a pause: their words become the turn's (below).
      Whole all = why.equals("seed") || streamed || offLive ? null : startWhole(audio);
      if (!audio.isEmpty() && !streamed) {
        try {
          checkStep = "writing";
          w = writeTurn(audio, why);
          text = (prefix + " " + w.text()).trim();
        } catch (Exception ex) {
          status = "transcription failed: " + ex.getMessage();
          error = "Couldn't write down what you said: " + ex.getMessage();
          log(String.format(java.util.Locale.ROOT, "check (%s): %.1f s, transcription failed after %d ms: %s", why, seconds, clock.getAsLong() - start, ex.getMessage()));
          cue(Cue.FAILED);
          reason("Couldn't write down %1$.1f s of what you said: %2$s", seconds, ex.getMessage());
          // Its live words came after all, late: they stand for it.
          if (streaming() && !stale(version) && !segmenter.candidate()) {
            int sounds = segmenter.sounds();
            synchronized (turnAudio) {
              lateFor = audio; // Or they come later still, with no new sound before them (liveText).
              lateAt = sounds;
            }
            if (l.text().length() > liveWas) lateWords();
          }
          // Kept: the next pause or Send tries again with it.
          sendAfterFlush = false;
          sendPressed = false;
          listener.changed();
          return;
        }
      }
      long took = clock.getAsLong() - start;
      if (state == State.ENDED) return; // The call's end sends it (end()).
      error = "";
      pending = text;
      listener.changed();
      log(String.format(java.util.Locale.ROOT, "check (%s): %d part(s), %.1f s; %s: \"%s\"", why, audio.size(), seconds,
          streamed ? (why.equals("pause") ? "live text" : "final live text in " + took + " ms")
              : w.parts() == 0 ? "written down already" : String.format(java.util.Locale.ROOT, "%d new (%.1f s) written down in %d ms", w.parts(), w.seconds(), w.ms()), text));
      if (took >= SLOW_WRITING_MS) reason("Writing down took %1$.1f s (the speech model was slow)", took / 1000.0);
      // The live text was taken for stuck, but the audio has no more words than it: you said little
      // and paused (the stretch's seconds count its pauses), live transcription was right. Back
      // to it, so a send word acts at once again ("Well. Um." and a thinking pause once left "over"
      // doing nothing for 35 s).
      if (stalledWords >= 0 && batchTurn) {
        String n = HandsFree.normalize(text);
        int heard = n.isEmpty() ? 0 : n.split(" ").length;
        if (heard <= stalledWords + 1) {
          batchTurn = false;
          stallCleared = true; // A hesitant turn isn't taken for stuck again at each pause.
          log(String.format(java.util.Locale.ROOT, "the audio has %d word(s), the live text %d: live transcription wasn't stuck, back to it", heard, stalledWords));
          reason("Live transcription wasn't stuck after all (you paused): back to live words");
        }
      }
      if (why.equals("seed")) {
        if (streaming())
          // Live transcription didn't hear it: its text starts the turn.
          synchronized (turnAudio) {
            if (endTook) return; // The call ended meanwhile: its end sends it.
            turnAudio.removeAll(audio);
            turnPrefix = text;
            turnVersion++;
            kept();
          }
        return;
      }
      if (text.isEmpty() && all != null) text = toSend(text, all, prefix); // The parts had no words; the whole pass may.
      if (text.isEmpty()) {
        if (stale(version) && !button) return;
        reason("The speech model heard no words: your turn ends");
        giveUpTurn("nothing was said", true, audio);
        return;
      }
      if (!why.equals("pause")) {
        // Not during a catch-up: its live text has none of this audio (held until the cut), only
        // what you said after the cut, which is your next turn's.
        if (!streamed && !catchUp) forgetLive();
        else if (!streamed) log("sent from its audio during the catch-up: live text since live transcription was back is kept for your next turn");
        send(streamed ? text : toSend(text, all, prefix), why, audio.size(), prefix);
        return;
      }
      if (offLive && streaming()) {
        // Live transcription missed these parts (it connected late, or its words for them never
        // came): it only has what you say next, so their words start the turn, as words, before
        // it. Otherwise a send word after this pause would send the live text alone and drop them
        // (a sentence, a pause and then "Over." used to send nothing).
        boolean wentOn = stale(version);
        synchronized (turnAudio) {
          if (endTook) return; // The call ended meanwhile: its end sends it.
          turnAudio.removeAll(audio); // By identity: Sound doesn't override equals.
          turnPrefix = (turnPrefix + " " + w.text()).trim();
          turnVersion++;
          kept();
          prefix = turnPrefix;
          version = turnVersion;
        }
        // Its words that came late while they were written down would be there twice: dropped
        // (with what's still in flight of them). Not when nothing came: a drop then guesses the
        // next stretch, and would swallow what you say next. Not when you went on: what it has
        // now may be your new words.
        if (!wentOn && l.text().length() > liveWas) forgetLive();
        keptOffline = false;
        log("these words start your turn: live transcription didn't hear them" + (wentOn ? " (you went on: what it hears next follows them)" : ""));
        if (wentOn) { // The check queued for what you said since decides, about all of it.
          log("you went on talking: checked again at your next pause");
          return;
        }
        audio = List.of();
        streamed = true;
      }
      if (stale(version)) {
        log("you went on talking: checked again at your next pause");
        return;
      }
      boolean viaLive = streamed;
      String before = prefix;
      List<Sound> checked = audio;
      decide(
          text,
          audio.size(),
          before,
          version,
          viaLive,
          (t, ending) -> {
            if (viaLive) return finalLive(t, before, checked, ending);
            forgetLive();
            return toSend(t, all, before);
          });
    } finally {
      if (stuckSaid == checkSince && checkSince > 0) log(String.format(java.util.Locale.ROOT, "the check (%s) that was stuck went on after %d s", why, (clock.getAsLong() - checkSince) / 1000));
      checkSince = 0;
      boolean again = false;
      if (why.endsWith(" phrase")) {
        keyword = false;
        again = phraseAgain;
        phraseAgain = false;
      }
      writingSince = 0;
      checkStep = "";
      transcribing.decrementAndGet();
      listener.changed();
      readNext();
      // A phrase said again while this one was checked: the live text now decides (a text Jev
      // just held back isn't asked again; one this check sent was taken, so it's empty).
      LiveText l = live;
      if (again && l != null) {
        String t = l.text();
        if (!t.isEmpty()) liveText(t);
      }
    }
  }

  /**
   * The live text ended with a send (or end) phrase. Jev is asked at once whether you're done (or
   * saying goodbye), while the quiet after the phrase (sendQuietMs, endQuietMs) is waited for, so
   * it adds nothing to the wait; then the model is asked for its final text, and if that still
   * ends with the phrase the turn goes (or the call ends) without waiting for your longer pause. A
   * phrase mid-sentence ("until the concert is over", "hand over once …") sends nothing when you
   * add a word within that quiet, or when Jev is not sure enough that it was meant to send
   * (PHRASE_SEND_AT).
   */
  private void phrase(boolean end) {
    LiveText l = live;
    if (!streaming() || state != State.LISTENING) {
      log("the " + (end ? "end" : "send") + " phrase isn't checked: "
          + (state == State.READING ? "a reply started playing" : state != State.LISTENING ? "the call ended"
              : catchUp ? "live transcription missed part of this turn (judged once that's written down)"
              : batchTurn ? "this turn is written down from its audio" : "live transcription stopped working")
          + (catchUp ? "" : "; your next pause decides"));
      return;
    }
    // Asked at once: its answer comes while the quiet after the phrase is waited for. The send
    // word said twice or more in a row isn't asked about (null): it goes.
    String said = (turnPrefix + " " + l.text()).trim();
    Asked asked = !end && repeatedSend(said) ? null : ask(said, endingContext(said, null));
    try {
      phrase(end, l, asked, said);
    } finally {
      if (asked != null) asked.cancel(); // You went on, or the call ended: its answer is no longer wanted.
    }
  }

  private void phrase(boolean end, LiveText l, Asked asked, String said) {
    long waited = System.nanoTime();
    if (!quietAfterPhrase(end, l, end ? endQuietMs : sendQuietMs, said)) return;
    long quiet = (System.nanoTime() - waited) / 1_000_000;
    checkStep = "asking";
    listener.changed();
    Verdict v = asked == null ? null : asked.verdict();
    if (v != null) logVerdict(end ? "on the end phrase" : "on the send phrase", asked.ms(), v);
    if (state != State.LISTENING) return;
    if (asked == null) log("the send word said again and again: sent without asking Jev");
    else if (end) {
      // Hanging up by mistake is the worst: only when Jev confirms it's a goodbye. Without that
      // (no Jev, it failed, or not a goodbye) the turn goes on as it is.
      String why =
          v == null ? "Jev couldn't confirm the goodbye (" + asked.failed() + ")"
              : v.end() >= END_AT ? null : String.format(java.util.Locale.ROOT, "Jev: not a goodbye (end the call %.2f)", v.end());
      if (why != null) {
        log(why + ": not ended, the turn goes on");
        return;
      }
    } else if (v != null && v.send() < PHRASE_SEND_AT) {
      // "Over" as a word of the sentence ("let's go over"): the turn goes on, and the same text
      // doesn't ask again (the live text repeats it until you say more). Say it again to send.
      heldPhrase = HandsFree.normalize(asked.said);
      log(String.format(java.util.Locale.ROOT, "send phrase: Jev says you're not done (done %.2f): not sent, the turn goes on", v.send()));
      notDone(v);
      listener.changed();
      return;
    } else if (v == null && judge != null) {
      // The send word only asks: without Jev's clear "done" nothing goes. Your pause asks again.
      log("Jev couldn't tell whether you're done (" + asked.failed() + "): not sent, your pause asks again");
      reason("Couldn't ask whether you're done (%1$s): not sent; say %2$s again or press Send", asked.failed(), "\"" + sendWords.get(0) + "\"");
      listener.changed();
      return;
    } else if (v == null) log("no Jev: the send word decides");
    phraseTaken(end, l, quiet);
  }

  /**
   * True once you've been quiet for need ms and the live text still ends with the phrase. False
   * when you went on, the call stopped listening, or sound went on for PHRASE_WAIT_MS (left to
   * your next pause). Given said (the turn text Jev judged), any word added after it counts as
   * going on, even when the text again ends with the send word ("…hand over once it's done. Over.").
   */
  private boolean quietAfterPhrase(boolean end, LiveText l, long need, String said) {
    List<String> words = end ? endWords : sendHeard;
    long until = System.nanoTime() + PHRASE_WAIT_MS * 1_000_000;
    checkStep = "pause";
    listener.changed();
    while (segmenter.silentMs() < need) {
      if (state != State.LISTENING) return false;
      if (wentOn(l, words, said)) {
        log("you went on after the phrase: not an ending, the turn goes on");
        return false;
      }
      if (System.nanoTime() > until) {
        // The live text still ends with it, but sound went on: noise counted as speech (the car)
        // looks like this, and so does talking on before its words came. Said on screen, with the
        // levels in the log.
        log(String.format(java.util.Locale.ROOT, "no pause after the phrase in %d ms (sound went on: level %.0f, background %.0f, gate ×%.1f): it's left to your next pause",
            PHRASE_WAIT_MS, meterLevel, segmenter.background(), gate));
        if (!end) reason("Heard %1$s, but sound went on after it (noise?): not sent. Pause a moment, or press Send", quote(phraseWord));
        return false;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException ex) {
        return false;
      }
    }
    if (wentOn(l, words, said)) {
      log("you went on after the phrase: not an ending, the turn goes on");
      return false;
    }
    return state == State.LISTENING;
  }

  /** The live text no longer ends with the phrase, or has words added since Jev was asked (said). */
  private boolean wentOn(LiveText l, List<String> words, String said) {
    String t = l.text();
    return HandsFree.endsWith(t, words) == null || said != null && !HandsFree.normalize(turnPrefix + " " + t).equals(HandsFree.normalize(said));
  }

  /**
   * Words taken from live transcription that are in no message and not in the turn yet. phrase: the
   * send or end words that ended the turn (null: none did); audio: the parts they were said in; all:
   * everything of the turn (the call ended while they were on their way).
   */
  private record Taken(String text, List<String> phrase, List<Sound> audio, boolean all) {
    /** Without the send or end word. */
    String words() {
      String cut = phrase == null ? null : HandsFree.endsWith(text, phrase);
      return (cut == null ? text : cut).trim();
    }
  }

  /**
   * Under turnAudio's lock. Whoever takes it from here has the words, once: the check that took them
   * (into the message or the turn), or, once the call ended (endTook), its end (sendUnsent).
   */
  private Taken taken;
  /** Under turnAudio's lock: the call's end has the turn now (discarded: and what is taken later isn't needed). */
  private boolean endTook, discarded;
  /** Held while live transcription is asked for its final text: one at a time. The first lock of all. */
  private final java.util.concurrent.locks.ReentrantLock takes = new java.util.concurrent.locks.ReentrantLock();
  private volatile boolean taking;
  /** Under turnAudio's lock: parts live transcription brought no words for. */
  private final List<Sound> notLive = new ArrayList<>();

  /**
   * Takes live transcription's final text for a check. Its words are kept (taken) before anything
   * else happens to them, so a call that ends or an app that stops meanwhile doesn't lose them. Null:
   * it failed, or the call ended (its end takes them).
   * phrase: the send or end words the turn ends with, if it does. audio: the parts the words were
   * said in; null: the parts so far. The stretch going on, and parts that ended while the text was
   * on its way, went with it too, in one step: the microphone can't end that stretch in between. It
   * would come back as a new part, and its words be sent a second time.
   */
  private String takeLive(LiveText l, List<String> phrase, List<Sound> audio) {
    takes.lock();
    taking = true; // Before the state is read: the end sees one of the two.
    try {
      if (state == State.ENDED) return null;
      String text;
      List<Sound> before;
      synchronized (turnAudio) {
        before = new ArrayList<>(turnAudio);
      }
      try {
        text = l.take(TAKE_MS);
        textGone();
      } catch (Exception ex) {
        liveFailed(ex.getMessage());
        return null;
      }
      if (text.isEmpty()) return text;
      synchronized (segmenter) { // Before turnAudio's (lock order).
        dropStretch = segmenter.mark();
        if (dropStretch) sounds.goingTaken();
        restDue = false;
        synchronized (turnAudio) {
          if (audio != null && !endTook && turnAudio.retainAll(before)) { // Ended meanwhile: went with it.
            turnVersion++;
            restDue = true;
          }
          took(text, phrase, audio);
        }
      }
      return text;
    } finally {
      taking = false;
      takes.unlock();
    }
  }

  /** Under turnAudio's lock: these without what live transcription had no words for (missedParts). */
  private List<Sound> heard(List<Sound> parts) {
    List<Sound> heard = new ArrayList<>(parts);
    heard.removeAll(notLive);
    return heard;
  }

  /**
   * Before a message of live words goes: parts of the turn live transcription had no words for, and
   * that couldn't be written down when they ended, are tried once more. Their words start the turn
   * (what live transcription heard came after them). What still can't be written down is left for the
   * call's note, and said: the rest goes without it. Returns how often the turn changed (0 or 1), or
   * -1 once the call ended (its end does this then).
   */
  private int missedParts() {
    List<Sound> missed = new ArrayList<>();
    synchronized (turnAudio) {
      if (endTook) return -1;
      for (Sound p : turnAudio) if (notLive.contains(p)) missed.add(p);
    }
    if (missed.isEmpty()) return 0;
    checkStep = "writing";
    listener.changed();
    String failed = "";
    try {
      writeTurn(missed, "missed by live transcription");
    } catch (Exception ex) {
      failed = String.valueOf(ex.getMessage());
    }
    long gone = 0;
    boolean noted = true;
    synchronized (turnAudio) {
      if (endTook) return -1;
      for (Sound p : missed)
        if (!written.containsKey(p)) {
          gone += p.length;
          noted &= sounds.leaveForNote(p);
        }
      turnPrefix = (turnPrefix + " " + partsText(missed)).trim();
      turnAudio.removeAll(missed);
      turnVersion++;
      kept();
    }
    log(String.format(java.util.Locale.ROOT, "%.1f s live transcription had no words for: written down before your message goes%s", bytes(missed) / (double) AudioFiles.BYTES_PER_SECOND,
        gone == 0 ? "" : ", but " + seconds(gone) + " s couldn't be (" + failed + ")"));
    if (gone > 0) {
      cue(Cue.FAILED);
      if (noted) reason("%1$d s of what you said couldn't be written down: the rest goes without it. Its recording comes to your notes after the call", seconds(gone));
      else reason("%1$d s of what you said couldn't be written down: the rest goes without it", seconds(gone));
    }
    return 1;
  }

  /** Under turnAudio's lock: parts without live words that couldn't be written down, and how many sounds there were then. */
  private List<Sound> lateFor = List.of();
  private int lateAt;

  /** Live words came after a part had none and couldn't be written down. No sound since: they stand for it. */
  private void lateWords() {
    int sounds = segmenter.sounds();
    synchronized (turnAudio) {
      if (lateFor.isEmpty()) return;
      if (sounds == lateAt && notLive.removeAll(lateFor)) log("live words came late for a part that couldn't be written down: they stand for it");
      lateFor = List.of();
    }
  }

  private void took(String text, List<String> phrase, List<Sound> audio) {
    synchronized (turnAudio) {
      if (discarded) return;
      taken = new Taken(text, phrase, heard(audio == null ? turnAudio : audio), state == State.ENDED);
      kept();
    }
  }

  /** The phrase ends the turn: its final text is taken and sent, or the call ends. */
  private void phraseTaken(boolean end, LiveText l, long quiet) {
    long start = clock.getAsLong();
    writingSince = start;
    checkStep = "writing";
    listener.changed();
    List<String> words = end ? endWords : sendHeard;
    String text = takeLive(l, words, null);
    if (text == null) return;
    if (!text.isEmpty() && missedParts() < 0) {
      log("the call ended before your message went: its end sends your words");
      return;
    }
    long took = clock.getAsLong() - start;
    String cut = HandsFree.endsWith(text, words);
    String notEnding = cut == null ? String.format(java.util.Locale.ROOT, "the final text in %d ms doesn't end with the phrase (\"%s\")", took, tail(text)) : null;
    if (notEnding != null) {
      // Not an ending after all: the turn goes on. What was taken stays in it, as words: its
      // audio no longer needs writing down.
      synchronized (turnAudio) {
        if (endTook) return; // The call ended meanwhile: its end sends them.
        if (taken != null) {
          turnAudio.removeAll(taken.audio);
          taken = null;
          turnPrefix = (turnPrefix + " " + text).trim();
          turnVersion++;
          kept();
        }
      }
      log(notEnding + ": not " + (end ? "ended" : "sent") + ", the turn goes on");
      if (!end) reason("Heard %1$s, but the final words went on after it: not sent", quote(phraseWord));
      return;
    }
    // Its audio went with this message: the stretch going on now is part of it.
    List<Sound> audio;
    String prefix;
    synchronized (turnAudio) {
      if (endTook || taken == null) {
        log("the call ended while the final text was coming: its end sends your words");
        return;
      }
      audio = taken.audio;
      prefix = turnPrefix;
    }
    String rest = (prefix + " " + cut).trim();
    pending = rest;
    log(String.format(java.util.Locale.ROOT, "%s phrase: quiet %d ms after it, final text in %d ms (%d ms after the phrase was heard): \"%s\"", end ? "end" : "send", quiet, took, clock.getAsLong() - keywordAt, text));
    if (end) {
      log("end of the call");
      reason("Ending the call: you said goodbye");
      endedBy = "end words";
      if (!rest.isEmpty()) send(rest, "end phrase", audio.size(), prefix);
      end();
      return;
    }
    if (rest.isEmpty() || HandsFree.onlySendWords(rest, sendWords)) {
      // Nothing but send words ("Over, over") is never a message. The live text was just taken:
      // nothing of it to drop (dropping would lose what you say next).
      if (clock.getAsLong() - sentAt < 10_000) {
        log("the send word came after your message went: nothing more to send");
        reason("Send word heard: your message had already gone");
        endTurn(false, audio);
      } else {
        reason("Only the send word was heard: nothing to send");
        giveUpTurn("only the send word", false, audio);
      }
      return;
    }
    reason("Heard %1$s: sending", "\"" + sendWords.get(0) + "\"");
    send(rest, "send phrase", audio.size(), prefix);
  }

  /** The longest Jev's answer on a phrase is waited for (Jev gives up after 3 s itself). */
  static volatile long phraseJudgeMs = 3500;

  /**
   * A send phrase Jev said wasn't the end, as the turn's text (normalized): the live text keeps
   * ending with it until you say more, and that doesn't ask again. "" none.
   */
  private volatile String heldPhrase = "";

  /** A question to Jev on its way (on the speech pool): its answer, or why there is none. */
  private final class Asked {
    final String said;
    private final java.util.concurrent.Future<Verdict> answer;
    private final long started = clock.getAsLong();
    private volatile long answered;
    private String failed = "no judge";

    Asked(String said, Ending ending) {
      this.said = said;
      java.util.concurrent.Future<Verdict> f = null;
      Judge j = judge;
      if (j != null)
        try {
          f = speech.submit(() -> {
            try {
              return j.judge(said, ending);
            } finally {
              answered = clock.getAsLong();
            }
          });
        } catch (java.util.concurrent.RejectedExecutionException ended) {
          failed = "the call ended";
        }
      answer = f;
    }

    /** Waits for the answer (at most phraseJudgeMs); null when there's none (see failed()). */
    Verdict verdict() {
      if (answer == null) return null;
      try {
        return answer.get(phraseJudgeMs, java.util.concurrent.TimeUnit.MILLISECONDS);
      } catch (java.util.concurrent.TimeoutException slow) {
        failed = "no answer in " + phraseJudgeMs + " ms";
      } catch (java.util.concurrent.ExecutionException ex) {
        failed = String.valueOf((ex.getCause() == null ? ex : ex.getCause()).getMessage());
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        failed = "interrupted";
      } catch (java.util.concurrent.CancellationException ex) {
        failed = "cancelled";
      }
      return null;
    }

    String failed() {
      return failed;
    }

    long ms() {
      return (answered == 0 ? clock.getAsLong() : answered) - started;
    }

    void cancel() {
      if (answer != null) answer.cancel(true);
    }
  }

  /**
   * What Jev hears about the end of what you said: the send-word candidate at the very end (as
   * heard: "or" may be "over"), the silence before it (from live transcription's word times) and
   * the quiet since (null: not known yet).
   */
  Ending endingContext(String said, Double quietAfterMs) {
    if (HandsFree.endsWith(said, sendHeard) == null) return Ending.NONE;
    LiveText l = live;
    Double gap = l != null && streaming() ? l.gapBeforeLastWord() : null;
    String[] w = HandsFree.normalize(said).split(" ");
    return new Ending(w[w.length - 1], gap, quietAfterMs);
  }

  private Asked ask(String said, Ending ending) {
    if (!ending.candidate().isEmpty())
      log(String.format(java.util.Locale.ROOT, "asking Jev about \"%s\" at the end (%s silence before it)", ending.candidate(),
          ending.pauseBeforeMs() == null ? "unknown" : Math.round(ending.pauseBeforeMs()) + " ms"));
    return new Asked(said, ending);
  }

  /** Logs Jev's answer: what it chose, how sure it is, what it cost. */
  private void logVerdict(String on, long ms, Verdict v) {
    log(String.format(
        java.util.Locale.ROOT,
        "Jev%s in %d ms%s: %s (done %.2f, end the call %.2f)",
        on.isEmpty() ? "" : " " + on,
        ms,
        v.cost() == null ? "" : ", $" + v.cost().stripTrailingZeros().toPlainString(),
        v.choice(),
        v.send(),
        v.end()));
  }

  /** Says why your turn wasn't sent, from Jev's answer. */
  private void notDone(Verdict v) {
    int pct = (int) Math.round(100 * v.send());
    switch (v.choice()) {
      case "unfinished" -> reason("Not sent: you seem mid-sentence (%1$d%% done)", pct);
      case "more" -> reason("Not sent: you seem to have more to say (%1$d%% done)", pct);
      default -> reason("Not sent: not clearly done yet (%1$d%%)", pct);
    }
  }

  /**
   * The stretch with a send phrase went on after it and has ended: what live transcription heard
   * of it since then is your turn's (its audio went with the message, so the live text is all
   * there is of it). Taken into the turn as words; a pause check follows.
   */
  private void takeRest() {
    LiveText l = live;
    if (!streaming() || state != State.LISTENING || l.text().isEmpty()) return;
    String text = takeLive(l, null, null);
    if (text == null || text.isEmpty()) return;
    synchronized (turnAudio) {
      if (endTook) return; // The call ended meanwhile: its end sends them.
      if (taken != null) turnAudio.removeAll(taken.audio); // Said since, in the same words.
      taken = null;
      turnPrefix = (turnPrefix + " " + text).trim();
      turnVersion++;
      kept();
    }
    takenByYou = true;
    log("words after the phrase, in the same stretch: they're your turn's (\"" + tail(text) + "\")");
  }

  /** The live text's final version for sending (prefix before it), or what was checked if that fails. */
  private String finalLive(String checked, String prefix, List<Sound> audio, List<String> ending) {
    long start = clock.getAsLong();
    String text = takeLive(live, ending, audio);
    if (text == null) return checked;
    String t = (prefix + " " + text).trim();
    log(String.format(java.util.Locale.ROOT, "final live text in %d ms", clock.getAsLong() - start));
    return t.isEmpty() ? checked : t;
  }

  /** A turn sent from its audio: what live transcription has of it is dropped. */
  private void forgetLive() {
    LiveText l = live;
    if (l != null && l.working()) forget(l);
  }

  private volatile boolean liveFailedSaid;

  /** Live transcription stopped working: said once, and from now on your words are written down. */
  /**
   * Live transcription lost its connection and connects again (StreamingSpeech.retry): said on
   * screen; the turn going on may miss words it had in flight, so it's written down from its audio.
   */
  void liveDropped(String why) {
    log("live transcription lost its connection (" + why + "): connecting again");
    // At once, not behind a catch-up being written down (that one then keeps catching up rather
    // than saying it's back).
    boolean handled = catchUpAgain();
    // On the work queue, between checks: the turn going on is kept and caught up once it's back.
    // Every loss is told (also a second one soon after): each may cost words.
    Runnable say =
        () -> {
          reason("Live transcription lost its connection (%1$s): connecting again", why);
          // takenByYou too: a stretch that just ended may not be a part yet (no gap for a loss).
          if (takenByYou || hasTurn() || segmenter.candidate() || !pending.isEmpty()) {
            if (handled) {
              // Taken back above.
            } else if (catchUp) catchUpAgain();
            else startCatchUp("lost its connection");
          } else if (clock.getAsLong() - dropCuedAt >= DROP_CUE_MS) {
            dropCuedAt = clock.getAsLong();
            if (!offline) cue(Cue.FAILED);
          }
        };
    execute(say, say);
  }

  /** The last sound for a lost connection outside your turn: not more than one per DROP_CUE_MS. */
  private volatile long dropCuedAt = Long.MIN_VALUE / 2;

  static final long DROP_CUE_MS = 30_000;

  /**
   * Lost again during a catch-up: a cut not written down yet is taken back (the connection it was
   * made for is gone), and the next connection starts clean again.
   */
  private boolean catchUpAgain() {
    boolean again;
    synchronized (turnAudio) {
      if (!catchUp) return false;
      again = cut;
      if (cut) log("live transcription lost its connection again during the catch-up: written down once it's back");
      cut = false;
      cutParts = 0;
      catchUpGen++;
    }
    cutPending = false;
    LiveText l = live;
    if (l != null) l.cleanStart(true);
    if (again && !offline) cue(Cue.FAILED); // It was back: lost again is told with the sound too.
    return true;
  }

  /** Send, put off without internet: true for the one who sends it now. */
  private synchronized boolean takeSendWhenOnline() {
    boolean was = sendWhenOnline;
    sendWhenOnline = false;
    return was;
  }

  /**
   * The internet connection went or came back. Said plainly, on screen and aloud, not just as "No
   * live text". Offline, what you say is kept, not written down; once it's back your kept words are
   * checked (sent with Send pressed meanwhile), and live transcription opens again when you speak.
   */
  void connection(boolean online) {
    boolean kept;
    synchronized (turnAudio) {
      kept = !turnAudio.isEmpty();
    }
    if (online == !offline || state == State.ENDED) return;
    offline = !online;
    log(online ? "internet connection back" : "no internet connection: what you say is kept until it's back");
    if (online) reason("Internet connection back");
    else reason("No internet connection: what you say is kept, and goes once it's back");
    if (!online) cue(Cue.FAILED);
    notice(online ? tr("Connection is back.") : tr("No internet connection."));
    listener.changed();
    if (!online) {
      // Your turn going on: kept, and caught up once live transcription is back (not at a pause).
      if (takenByYou || hasTurn() || segmenter.candidate() || !pending.isEmpty()) execute(() -> startCatchUp("had no internet connection"), null);
      return;
    }
    if (takeSendWhenOnline()) {
      check("button");
    } else if (catchUp) {
      // Written down once live transcription is connected again (liveOpened); asked to try now.
      if (cut) check("catch-up");
      else {
        LiveText l = live;
        if (l != null) l.speech();
      }
    } else if (kept) check("pause");
  }

  /**
   * Says a short notice aloud, only when it can't talk over you (P1): not while the floor is yours
   * or words of yours wait to be sent; then it's on screen only (reason()). A failure is logged.
   */
  private void notice(String text) {
    boolean kept;
    synchronized (turnAudio) {
      kept = !turnAudio.isEmpty();
    }
    if (floor() == Floor.YOU || !pending.isEmpty() || kept) {
      log("not said aloud, you're talking: " + text);
      return;
    }
    cueUntil = clock.getAsLong() + NOTICE_MS; // Its echo isn't your speech.
    try {
      say.accept(text);
    } catch (RuntimeException ex) {
      log("couldn't say \"" + text + "\" aloud: " + ex);
    }
  }

  void liveFailed(String why) {
    LiveText l = live;
    if (l != null && l.working()) {
      batchTurn("couldn't give this turn's text");
      // Still working (a stalled connection it opens again): only this turn is written down from
      // its audio (one stall used to end live transcription for the whole call).
      log("live transcription couldn't give this turn's text (" + why + "): it's written down from its audio");
      Runnable turn = () -> reason("Live transcription couldn't give this turn's text (%1$s): it's written down from its audio", why);
      execute(turn, turn);
      return;
    }
    // It won't come back (the provider refused it): a turn kept for it is written down from its
    // audio at your next pause, as every turn from now on.
    Runnable fallBack =
        () -> {
          if (!catchUp) return;
          resetCatchUp();
          batchTurn("failed while your turn was kept for it");
          // Written down from its audio now; a send word in it is judged, nothing else.
          check("pause");
        };
    execute(fallBack, fallBack);
    if (liveFailedSaid) return;
    liveFailedSaid = true;
    log("live transcription failed (" + why + "): your words are written down from their audio from now on");
    // On the work queue (it's heard on the connection's thread): before the next check of your turn.
    Runnable say =
        () -> {
          cue(Cue.FAILED);
          reason("Live transcription failed (%1$s): your words are written down instead", why);
        };
    execute(say, say);
  }

  /** Did the turn change (a new part) or are you talking again, since the check began? */
  private boolean stale(int version) {
    // In this order: a stretch that ends in between is a new part by then.
    if (talking()) return true;
    synchronized (turnAudio) {
      return turnVersion != version;
    }
  }

  /**
   * A sound you may be making is going on. Not while a reply plays: what the segmenter has then
   * hasn't stopped it, so it isn't you (yet).
   */
  private boolean talking() {
    return state != State.READING && segmenter.candidate();
  }

  /**
   * The parts' audio in one, 0.3 s of silence between them (none where a stretch was only cut).
   * What can't be read is left out and added to unread (null: it fails).
   */
  private byte[] joined(List<Sound> parts, List<Sound> unread) throws java.io.IOException {
    int gap = AudioFiles.BYTES_PER_SECOND * 3 / 10 & ~1, length = 0;
    for (int i = 0; i < parts.size(); i++) length += parts.get(i).length + (i > 0 && !parts.get(i).follows ? gap : 0);
    byte[] all = new byte[length];
    int at = 0;
    for (int i = 0; i < parts.size(); i++) {
      byte[] p;
      try {
        p = sounds.read(parts.get(i));
      } catch (java.io.IOException ex) {
        if (unread == null) throw ex;
        unread.add(parts.get(i));
        continue;
      }
      if (at > 0 && !parts.get(i).follows) at += gap;
      System.arraycopy(p, 0, all, at, p.length);
      at += p.length;
    }
    return at == all.length ? all : java.util.Arrays.copyOf(all, at);
  }

  /**
   * At a longer pause: a pause alone never sends or ends anything, you may only be thinking. Only
   * when your words end with a send or end word (live transcription missed it, or Jev wasn't sure
   * enough when you said it) is the judge asked whether it was meant, and it acts: sends, ends the
   * call, or listens on. Without a judge the words decide.
   */
  private void decide(String text, int parts, String prefix, int version, boolean viaLive, java.util.function.BiFunction<String, List<String>, String> finalText) {
    String ended = HandsFree.endsWith(text, endWords), over = HandsFree.endsWith(text, sendHeard);
    if (ended == null && over == null) {
      log("pause without a send word: your turn goes on");
      reason("Not sent: no %1$s yet", sendWords.isEmpty() ? "send word" : "\"" + sendWords.get(0) + "\"");
      return;
    }
    Verdict v = null;
    long start = clock.getAsLong();
    String failed = null;
    checkStep = "asking";
    listener.changed();
    // The send word said twice or more in a row at the end: it goes, Jev isn't asked.
    boolean repeated = repeatedSend(text);
    if (judge != null && !repeated) {
      try {
        v = judge.judge(text, endingContext(text, (double) segmenter.silentMs()));
      } catch (Exception ex) {
        failed = String.valueOf(ex.getMessage());
      }
    }
    long ms = clock.getAsLong() - start;
    if (repeated) log("the send word said again and again: sent without asking Jev");
    if (v != null) logVerdict("", ms, v);
    else if (failed != null) log("Jev failed after " + ms + " ms (" + failed + "): not sent, nothing ended");
    if (state == State.ENDED) return; // The call's end sent it.
    if (stale(version)) {
      log("you went on talking: checked again at your next pause");
      return;
    }
    // Only Jev's clear answer sends or ends; the words decide only without Jev at all. Said
    // twice, the send word goes.
    boolean noJev = judge == null;
    boolean end = ended != null && (v != null ? v.end() >= END_AT : noJev);
    boolean done = repeated || over != null && (v != null ? v.send() >= PHRASE_SEND_AT : noJev && !HandsFree.normalize(text).equals(heldPhrase));
    if (failed != null) reason("Couldn't ask whether you're done (%1$s): not sent; say %2$s or press Send", failed, sendWords.isEmpty() ? "Send" : "\"" + sendWords.get(0) + "\"");
    if (end) {
      log("end of the call");
      reason("Ending the call: you said goodbye");
      endedBy = "end words";
      String sent = finalText.apply(text, endWords), cut = HandsFree.endsWith(sent, endWords);
      String rest = cut != null ? cut : ended != null && sent.equals(text) ? ended : sent;
      overAt = quietAt;
      if (!rest.isEmpty()) send(rest, "end phrase", parts, prefix);
      end();
      return;
    }
    if (done) {
      // What goes is the whole pass's text: it decides what's left once the send word is off.
      String sent = finalText.apply(text, sendHeard), cut = HandsFree.endsWith(sent, sendHeard);
      String kept = sent.equals(text) ? (over != null ? over : text) : cut != null ? cut : sent;
      String rest = HandsFree.onlySendWords(kept, sendWords) ? "" : kept; // "Over, over": never a message.
      if (stale(version)) { // You went on while it was written down whole: checked at your next pause.
        // Only a text taken from live transcription starts the rest of the turn; one written down
        // from audio stays as parts (its live text was dropped: what you said since would be lost).
        if (viaLive)
          synchronized (turnAudio) { // Taken from live transcription: it starts the rest of the turn.
            if (endTook) return; // The call ended meanwhile: its end sends it.
            taken = null;
            turnAudio.subList(0, Math.min(parts, turnAudio.size())).clear();
            turnPrefix = sent;
            kept();
            turnVersion++;
          }
        log("you went on talking: checked again at your next pause");
        return;
      }
      // The live text was taken (or dropped) for the final text already: nothing more to drop.
      if (rest.isEmpty() && clock.getAsLong() - sentAt < 10_000) { // "Over" just after Send.
        log("the send word came after your message went: nothing more to send");
        reason("Send word heard: your message had already gone");
        endTurn(false, firstParts(parts));
        return;
      }
      if (rest.isEmpty()) { // Only "over".
        reason("Only the send word was heard: nothing to send");
        giveUpTurn("only the send word", false, firstParts(parts));
        return;
      }
      reason("Heard %1$s: sending", "\"" + sendWords.get(0) + "\"");
      overAt = quietAt;
      send(rest, "send word at a pause", parts, prefix);
      return;
    }
    if (v != null) notDone(v);
    // Not sent: your words still hold the turn; a reply waiting is dropped (readNext) if they're
    // words of yours, never played into what you're saying.
    int waiting;
    synchronized (this) {
      waiting = held.size();
    }
    // A reply waiting now is dropped by readNext (your words: you're saying something).
    if (waiting > 0) log("not sent: your words hold the turn");
    listener.changed();
  }

  /** How long the current check (writing down, Jev) has been running, 0 when none is. */
  long writingMs() {
    long since = writingSince;
    return since == 0 || transcribing.get() == 0 ? 0 : Math.max(0, clock.getAsLong() - since);
  }

  /** The turn's first parts, those a check was about: what came since is behind them. */
  private List<Sound> firstParts(int parts) {
    synchronized (turnAudio) {
      return new ArrayList<>(turnAudio.subList(0, Math.min(parts, turnAudio.size())));
    }
  }

  /**
   * Your turn is over without a message, quietly (nothing was lost). checked: its parts that come to
   * nothing; one that was added meanwhile starts your next turn. forget drops what live
   * transcription has of the turn. Not when its text was just taken: a drop then would catch what
   * you say next ("Over. Print it.").
   */
  private void endTurn(boolean forget, List<Sound> checked) {
    synchronized (turnAudio) {
      if (endTook) return; // The call ended meanwhile: the turn is its end's.
    }
    pending = "";
    speechSinceWords.set(0); // The sound without words was this turn's.
    batchTurn = false;
    stallCleared = false;
    keptOffline = false;
    heldPhrase = "";
    if (forget) forgetLive();
    sendAfterFlush = false;
    sendPressed = false;
    boolean more, missed = false; // More of yours came meanwhile; missed: live transcription was away for it.
    synchronized (turnAudio) {
      if (endTook) return;
      int were = turnAudio.size();
      turnAudio.removeAll(checked); // By identity.
      more = !turnAudio.isEmpty();
      if (more && catchUp) {
        if (cut) cutParts = Math.max(0, cutParts - (were - turnAudio.size()));
        missed = !cut || cutParts > 0;
      }
      taken = null;
      whole = null;
      turnPrefix = "";
      turnVersion++;
      kept(); // Forgets what the parts that went were written down as.
      takenByYou = more;
    }
    if (more) {
      newTurn = true;
      log("a part came meanwhile: it starts your next turn");
    }
    if (!missed) resetCatchUp();
    else if (cut) check("catch-up");
    listener.changed();
  }

  /** Your turn came to nothing: the floor opens, and a waiting reply is read. */
  private void giveUpTurn(String why, boolean forget, List<Sound> checked) {
    log("your turn ended without a message (" + why + ")");
    endTurn(forget, checked);
  }

  /**
   * Your message goes, with a note for each reply that couldn't be played. Replies waiting for
   * an earlier message are dropped with it (handOff); one for this message plays once it's there.
   */
  private void send(String text, String why, int parts, String prefix) {
    if (state == State.ENDED) { // Ended meanwhile: nothing of the turn is changed, the end has it.
      log("the call ended meanwhile: its end sends your words, not this check");
      return;
    }
    sendAfterFlush = false;
    sendPressed = false;
    // Sent while live transcription is still away: what you say next is kept for it too.
    boolean away = catchUp && !cut;
    stallCleared = false;
    keptOffline = false;
    if (text.trim().isEmpty()) {
      resetCatchUp();
      reason("Nothing to send: no words were written down");
      giveUpTurn("empty", true, firstParts(parts));
      return;
    }
    boolean[] rest = new boolean[1]; // Cut meanwhile with parts after these before it.
    // The turn is over: the parts written down go; what you said since starts your next turn.
    // Taken under the handover's lock: the call's end can't send them a second time.
    boolean[] more = new boolean[1];
    Handoff h =
        handOff(
            false,
            () -> {
              synchronized (turnAudio) {
                turnAudio.subList(0, Math.min(parts, turnAudio.size())).clear();
                taken = null;
                if (turnPrefix.equals(prefix)) turnPrefix = "";
                turnVersion++;
                carried.add(text);
                kept();
                more[0] = !turnAudio.isEmpty() || !turnPrefix.isEmpty();
                if (catchUp && cut) { // Connected again while this was written down.
                  cutParts = Math.max(0, cutParts - parts);
                  rest[0] = cutParts > 0;
                }
              }
              if (more[0]) newTurn = true; // You went on talking: that's your next turn already.
            });
    if (h == null) {
      log("the call ended meanwhile: its end sends your words, not this check");
      return;
    }
    batchTurn = false;
    letGo();
    pending = "";
    speechSinceWords.set(0);
    takenByYou = more[0];
    if (rest[0]) {
      // What you said after these, before live transcription was back, is in no live text: it's
      // written down from its audio now (the catch-up goes on for it).
      takenByYou = true;
      log("sent while live transcription connected again: what you said after it, before then, is written down from its audio");
      check("catch-up");
    } else if (away && (more[0] || segmenter.candidate())) {
      // Still away and you're talking on: the catch-up goes on for your next turn (no new sound).
      takenByYou = true;
      log("sent while live transcription is still connecting again: what you say next is kept for it");
    } else {
      resetCatchUp();
      LiveText l = live;
      if (away && l != null && l.reconnecting()) l.cleanStart(true); // Your next turn starts kept (startTurn).
    }
    heldPhrase = "";
    outgoing.incrementAndGet();
    sentAt = clock.getAsLong();
    listener.changed();
    long queued = clock.getAsLong();
    Runnable delivery = () -> deliver(text, why, h, queued, false);
    try {
      outbox.execute(delivery);
    } catch (java.util.concurrent.RejectedExecutionException ended) {
      delivery.run(); // The call ended with this message (an end phrase): it still goes.
    }
  }

  /** A message handed over: its number, its ID and what it tells you didn't hear. */
  record Handoff(int number, String request, List<LinkClient.Missed> missed) {}

  /**
   * Hands a message over (under the lock end() takes): numbers it, registers its request ID (a
   * reply to it is ours from now on, also before it is there), and claims the notes no message on
   * its way carries yet. Null once the call ended, unless last (your last words, after the end).
   */
  private synchronized Handoff handOff(boolean last) {
    return handOff(last, () -> {});
  }

  /** As above; consume takes the message's words from your turn, at once with the handover. */
  private synchronized Handoff handOff(boolean last, Runnable consume) {
    if (state == State.ENDED && !last) return null;
    newTurn = false; // Your turn went; consume says if you went on meanwhile.
    handedAt = clock.getAsLong();
    consume.run();
    int number = ++handedOff;
    String request = sender.newRequest();
    requests.add(request);
    requestNumber.put(request, number);
    long over = last || overAt == 0 ? handedAt : overAt;
    overOf.put(request, missedSince > 0 ? Math.min(over, missedSince) : over);
    triesOf.put(request, missedTries + 1);
    missedSince = missedTries = 0;
    overAt = 0;
    // Replies still waiting answer an earlier message: dropped now, and this message says so.
    for (java.util.Iterator<Held> it = held.iterator(); it.hasNext(); ) {
      Held w = it.next();
      if (w.answers >= number) continue;
      it.remove();
      w.dropped = true;
      letGo.add(w);
      outdated.add(new Note(w.n, ""));
    }
    List<LinkClient.Missed> missed = new ArrayList<>();
    for (List<Note> notes : List.of(unheard, outdated))
      for (Note n : notes)
        if (n.claimedBy == 0) {
          n.claimedBy = number;
          missed.add(new LinkClient.Missed(n.n, n.upTo));
        }
    return new Handoff(number, request, missed);
  }

  /** Replies handOff dropped, their voices to let go (outside its lock). */
  private final List<Held> letGo = new ArrayList<>();

  /** Lets go of the replies the last handover dropped, and says so. */
  private void letGo() {
    List<Held> dropped = takeLetGo();
    if (dropped.isEmpty()) return;
    for (Held w : dropped) {
      speaker.drop(w.prepared); // Let go when it comes, if it's still fetched.
      log("reply to " + w.request + " dropped unplayed (" + w.text.length() + " characters): your new message went; it says it didn't play");
    }
    if (dropped.size() == 1) reason("A reply wasn't played: your new message went. It says so");
    else reason("%1$d replies weren't played: your new message went. It says so", dropped.size());
    listener.changed();
  }

  private synchronized List<Held> takeLetGo() {
    List<Held> dropped = new ArrayList<>(letGo);
    letGo.clear();
    return dropped;
  }

  /** The notes message number carries are free again: for the next message or the call's end. */
  private synchronized void unclaim(int number) {
    for (Note n : unheard) if (n.claimedBy == number) n.claimedBy = 0;
    for (Note n : outdated) if (n.claimedBy == number) n.claimedBy = 0;
  }

  /**
   * Delivers a message (on the outbox): in order, without holding up what you say next. Once it's
   * stored to go by itself its words are no longer the turn's. The log says how long it waited for
   * earlier messages and how long it took.
   */
  private void deliver(String text, String why, Handoff h, long queued, boolean last) {
    long start = clock.getAsLong();
    int number = h.number();
    String request = h.request();
    Message m = new Message(request, text.trim(), h.missed(), last);
    boolean kept = false;
    try {
      kept = sender.keep(m);
      if (kept) letWordsGo(text);
      boolean later = false;
      try {
        sender.send(m);
      } catch (LinkClient.Later ex) {
        if (!kept) throw ex;
        later = true;
        late.add(request);
        log(String.format(java.util.Locale.ROOT, "not there yet: %s (%s) after %d ms: %s; it goes by itself", request, why, clock.getAsLong() - start, ex.getMessage()));
      }
      long done = clock.getAsLong();
      List<Held> old = new ArrayList<>();
      synchronized (this) {
        if (!later && !finished.contains(request)) working.putIfAbsent(request, new long[] {0, done});
        unheard.removeIf(n -> n.claimedBy == number);
        outdated.removeIf(n -> n.claimedBy == number);
        // Replies waiting that are for an earlier turn (answering an older message, or you're
        // talking again): never played; your next message, or the call's end, says so.
        for (java.util.Iterator<Held> it = held.iterator(); it.hasNext(); ) {
          Held w = it.next();
          if (!outdated(w)) continue;
          it.remove();
          w.dropped = true;
          old.add(w);
          outdated.add(new Note(w.n, ""));
        }
      }
      for (Held w : old) {
        speaker.drop(w.prepared); // Its voice no longer fetched on (let go when it comes).
        log("reply " + w.n + " to " + w.request + " dropped unplayed (" + w.text.length() + " characters): it was waiting when your newer message " + request + " went; your next message says it didn't play");
      }
      if (old.size() == 1) reason("A reply wasn't played: you've said more since. Your next message says so");
      else if (old.size() > 1) reason("%1$d replies weren't played: you've said more since. Your next message says so", old.size());
      if (later) {
        status = "not sent yet (" + why + ")";
        cue(Cue.FAILED);
        reason("Not sent yet: the connection to %1$s is gone. It goes by itself once it's back.", name);
        return;
      }
      sent++;
      sentAt = done;
      deliveredAt = done;
      status = "sent (" + why + ")";
      error = "";
      log(String.format(java.util.Locale.ROOT, "sent %s (%s, %d characters; there after %d ms, waited %d ms%s)", request, why, text.length(), done - start, start - queued,
          why.equals("send phrase") || why.equals("end phrase") ? "; " + (done - keywordAt) + " ms after the phrase was heard" : ""));
      cue(Cue.SENT);
      switch (why) {
        case "send word at a pause", "send phrase" -> reason("Sent ✓");
        case "end phrase", "end of the call" -> reason("Sent ✓ before the call ended");
        default -> reason("Sent ✓ by the Send button");
      }
      letWordsGo(text);
    } catch (Exception ex) {
      // What it told of replies goes with the next message (or the call's end). Its request stays
      // ours: nobody got it, so no reply to it comes.
      synchronized (this) {
        unclaim(number);
        long over = overAt(request);
        missedSince = missedSince > 0 ? Math.min(missedSince, over) : over;
        missedTries = Math.max(missedTries, tries(request));
      }
      status = "not sent: " + ex.getMessage();
      error = "Not sent: " + ex.getMessage();
      log(String.format(java.util.Locale.ROOT, "not sent (%s) after %d ms: %s", why, clock.getAsLong() - start, ex.getMessage()));
      cue(Cue.FAILED);
      if (putBack(text, kept)) {
        sender.back(request);
        pending = pending.isEmpty() ? text : text + " " + pending;
        takenByYou = true;
        reason("Not sent: %1$s. Your words are kept; send again", ex.getMessage());
      } else {
        // The call is over: no turn takes them any more. The sender makes a note of what it
        // stored; what it couldn't store is among what the call keeps, which becomes one.
        sender.leave(request);
        reason("Not sent: %1$s. It's in your notes, to send yourself", ex.getMessage());
      }
    } finally {
      outgoing.decrementAndGet();
      listener.changed();
      readNext();
    }
  }

  /** Words that are stored elsewhere now, or there: the call needn't keep them. */
  private void letWordsGo(String text) {
    synchronized (turnAudio) {
      carried.remove(text);
      kept();
    }
  }

  /** Words that weren't taken start your turn again, before whatever you said since; false once the end took it. */
  private boolean putBack(String text, boolean stored) {
    synchronized (turnAudio) {
      if (endTook) return false;
      if (!stored) carried.remove(text);
      turnPrefix = (text + " " + turnPrefix).trim();
      turnVersion++;
      kept();
      return true;
    }
  }

  /** Waits (at most ms) until every message of the call is delivered: before its end goes. */
  boolean awaitDelivered(long ms) {
    try {
      return outbox.awaitTermination(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException ex) {
      return false;
    }
  }
}
