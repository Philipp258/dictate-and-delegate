package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/**
 * Reads an assistant's answers aloud, one piece at a time; the next ones are fetched meanwhile, so
 * they follow without a pause. A voice that doesn't answer is said, and
 * the phone's own voice reads instead, where it has one.
 */
final class Speaker {
  /** Until a voice is chosen: the calls' own speaks English only. */
  private static final String MANY_LANGUAGES = "fish-drama";

  private static final class Job {
    final Consumer<Integer> ended;
    private boolean over;

    Job(Consumer<Integer> ended) {
      this.ended = ended;
    }

    /** Once, whoever ends it first. heard: characters, -1 all. */
    void end(int heard) {
      synchronized (this) {
        if (over) return;
        over = true;
      }
      ended.accept(heard);
    }

    synchronized boolean over() {
      return over;
    }
  }

  private final Context context;
  private final Voice voice;
  private final Consumer<String> log;
  /** What's wrong with reading aloud, as a code: "" fine, "device" (the phone's voice reads), "none" (nothing can). */
  private final Consumer<String> trouble;
  /** Told of everything that was asked of OpenRouter, also what isn't played in the end: it may be billed. */
  private final Paid paid;

  interface Paid {
    void read(Voice.Choice by, int characters, String generation);

    /** A request given up before its sound was used: the second of two, one that took too long, or you went on. */
    void givenUp(Voice.Choice by, String generation);
  }

  private final ExecutorService fetching = Executors.newSingleThreadExecutor(r -> new Thread(r, "chat-voice"));
  private final ExecutorService ahead = Executors.newFixedThreadPool(2, r -> new Thread(r, "chat-voice-ahead"));
  /** What is fetched before its turn, by its text. */
  private final Map<String, FutureTask<Voice.Prepared>> next = new LinkedHashMap<>();
  private volatile Job now;

  Speaker(Context context, Consumer<String> log, Consumer<String> trouble, Paid paid) {
    this.context = context;
    this.log = log;
    this.trouble = trouble;
    this.paid = paid;
    voice = new Voice(context);
    voice.givenUp = paid::givenUp;
    voice.androidStatus = s -> log.accept("voice: the phone's own: " + s);
    voice.warm();
    voice.keepOpen();
  }

  /** The chosen voice; until then one that speaks your language. */
  static Voice.Choice choice(SharedPreferences prefs) {
    return Voice.choice(prefs.getString(SendWord.VOICE, ChatHub.mine(prefs).equals("en") ? Voice.DEFAULT.id() : MANY_LANGUAGES));
  }

  void read(String text, Consumer<Integer> ended) {
    Job job = new Job(ended);
    now = job;
    reading = text;
    try {
      fetching.execute(() -> fetch(job, text));
    } catch (java.util.concurrent.RejectedExecutionException over) {
      job.end(0);
    }
  }

  /** These come after the one being read: their sound is fetched now, and nothing else is kept. */
  void soon(List<String> texts) {
    synchronized (next) {
      for (Iterator<Map.Entry<String, FutureTask<Voice.Prepared>>> i = next.entrySet().iterator(); i.hasNext(); ) {
        Map.Entry<String, FutureTask<Voice.Prepared>> e = i.next();
        if (texts.contains(e.getKey())) continue;
        drop(e.getValue());
        i.remove();
      }
      for (String text : texts) {
        if (next.containsKey(text)) continue;
        FutureTask<Voice.Prepared> t = new FutureTask<>(() -> prepare(text));
        next.put(text, t);
        try {
          ahead.execute(t);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
          return;
        }
      }
    }
  }

  private static void drop(FutureTask<Voice.Prepared> t) {
    if (t.cancel(true)) return;
    try {
      Voice.drop(t.get());
    } catch (Exception ignored) {
      /* Nothing came of it. */
    }
  }

  private Voice.Prepared prepare(String text) {
    SharedPreferences prefs = TalkAccess.prefs(context);
    Voice.Choice by = choice(prefs);
    String spoken = Markdown.plain(text);
    Voice.Prepared p = voice.prepare(by, spoken, voice.androidUnavailable ? 30_000 : SendWord.voiceWaitMs(prefs));
    if (p.ready()) paid.read(by, spoken.length(), p.generation());
    return p;
  }

  private Voice.Prepared prepared(String text) {
    FutureTask<Voice.Prepared> t;
    synchronized (next) {
      t = next.remove(text);
    }
    if (t != null)
      try {
        Voice.Prepared p = t.get();
        if (p.ready()) return p;
      } catch (Exception ex) {
        /* Asked anew. */
      }
    return prepare(text);
  }

  private void fetch(Job job, String text) {
    if (job.over()) return;
    SharedPreferences prefs = TalkAccess.prefs(context);
    String spoken = Markdown.plain(text);
    if (spoken.isEmpty()) { // Only a line across, say.
      job.end(-1);
      return;
    }
    Voice.Prepared p = prepared(text);
    boolean model = p.ready();
    if (!model) log.accept("voice: failed: " + p.fallback());
    if (job.over()) {
      Voice.drop(p);
      return;
    }
    voice.play(
        p,
        spoken,
        new Voice.Playback() {
          public void started(long ms) {
            trouble.accept(model || choice(prefs) == Voice.ANDROID ? "" : "device");
          }

          public void ended(boolean played) {
            if (!played && !job.over()) trouble.accept("none");
            job.end(played ? -1 : heard(text, spoken));
          }
        });
  }

  /** How far the text was heard: its signs aren't read, so it's a little further than what was. */
  private int heard(String text, String spoken) {
    int n = voice.heardChars();
    if (n <= 0 || spoken.length() >= text.length()) return n;
    // Up to the word it was cut at, where that can be found in it.
    String before = spoken.substring(0, Math.min(n, spoken.length()));
    int space = before.lastIndexOf(' ');
    String word = before.substring(Math.max(0, Math.min(before.length(), space - 12)));
    int at = word.length() < 4 ? -1 : text.indexOf(word, Math.max(0, before.length() - word.length()));
    return Math.min(text.length(), at >= 0 ? at + word.length() : (int) ((long) n * text.length() / spoken.length()));
  }

  private volatile String reading = "";

  void stop() {
    soon(List.of());
    Job job = now;
    now = null;
    if (job == null) return;
    String text = reading;
    int heard = voice.playing() ? heard(text, Markdown.plain(text)) : 0;
    job.end(heard);
    voice.stop();
  }

  void close() {
    stop();
    fetching.shutdownNow();
    ahead.shutdownNow();
    voice.shutdown();
  }
}
