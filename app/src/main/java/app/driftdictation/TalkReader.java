package app.driftdictation;

import android.content.Context;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Reads a conversation's translations aloud with the app's voices. One at a time; stopped at once
 * when someone speaks. A voice model that fails is said, and the phone's own voice reads instead,
 * where it has one for the language.
 */
final class TalkReader {
  /** The setting: which voice reads translations. The calls' own default speaks English only. */
  static final String VOICE = "talkVoice", DEFAULT = "fish-drama";
  private static final long WAIT_MS = 8000;

  private static final class Job {
    final Runnable done;
    boolean over;

    Job(Runnable done) {
      this.done = done;
    }

    /** Once, whoever ends it first. */
    void end() {
      synchronized (this) {
        if (over) return;
        over = true;
      }
      done.run();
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
  private final ExecutorService fetching = Executors.newSingleThreadExecutor(r -> new Thread(r, "talk-voice"));
  private volatile Job now;

  TalkReader(Context context, Consumer<String> log, Consumer<String> trouble) {
    this.context = context;
    this.log = log;
    this.trouble = trouble;
    voice = new Voice(context);
    voice.androidStatus = s -> log.accept("translator: the phone's own voice: " + s);
    voice.warm();
  }

  /** The voices that speak many languages. */
  static boolean speaksMany(Voice.Choice c) {
    return c.model().equals(Voice.FISH) || c.model().equals(Voice.GEMINI) || c == Voice.ELEVEN;
  }

  static Voice.Choice choice(Context c) {
    Voice.Choice v = Voice.choice(TalkAccess.prefs(c).getString(VOICE, DEFAULT));
    return speaksMany(v) ? v : Voice.choice(DEFAULT);
  }

  void read(Talk.Reading r, Runnable done) {
    Job job = new Job(done);
    now = job;
    try {
      fetching.execute(() -> fetch(job, r));
    } catch (java.util.concurrent.RejectedExecutionException over) {
      job.end();
    }
  }

  private void fetch(Job job, Talk.Reading r) {
    if (job.over()) return;
    voice.spoken = Locale.forLanguageTag(r.lang);
    Voice.Prepared p = voice.prepare(choice(context), r.text, WAIT_MS);
    boolean model = p.ready();
    if (!model) log.accept("translator: the voice failed: " + p.fallback());
    if (job.over()) {
      Voice.drop(p);
      return;
    }
    voice.play(
        p,
        r.text,
        new Voice.Playback() {
          public void started(long ms) {
            trouble.accept(model ? "" : "device");
          }

          public void ended(boolean played) {
            if (!played && !job.over()) trouble.accept("none");
            job.end();
          }
        });
  }

  void stop() {
    Job job = now;
    now = null;
    if (job == null) return;
    job.end();
    voice.stop();
  }

  void close() {
    stop();
    fetching.shutdownNow();
    voice.shutdown();
  }
}
