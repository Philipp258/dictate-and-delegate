package app.driftdictation;

import static app.driftdictation.I18n.tr;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * What you said in a call and the assistant hasn't got yet: its sound in files as it's recorded (one
 * per part of your turn, and one for the stretch going on), its words once it's written down. In
 * memory only the last RECENT_BYTES of it, so a call that hears a TV for hours doesn't fill the
 * app's memory; the rest is read back when it's written down. A file goes once its words went.
 *
 * What is left when the app was killed, or couldn't be written down at the call's end, becomes a
 * note to retry (gather, CallLeftovers): nothing you said is lost, and nothing piles up unseen.
 *
 * Files are written on a thread of their own (the microphone never waits for them). A full disk is
 * told (trouble): the sound is then kept in memory and written once there's room.
 */
class CallSounds {
  /** One part of your turn. Compared by identity. */
  static final class Sound {
    final int length;
    /** It goes on where the part before it stopped (a long stretch was cut): no pause between them. */
    final boolean follows;
    private final int number;
    private volatile byte[] pcm;
    private boolean stored;

    private Sound(int number, byte[] pcm, boolean follows) {
      this.number = number;
      this.pcm = pcm;
      this.length = pcm.length;
      this.follows = follows;
    }
  }

  /** The newest sound stays in memory too, up to this much (2 minutes). */
  static final int RECENT_BYTES = 120 * AudioFiles.BYTES_PER_SECOND;

  /** While files can't be written: tried again this often. */
  static final long RETRY_MS = 10_000;

  /** The call's end waits this long for files; a disk that hangs doesn't hold it up for ever. */
  static volatile long settleMs = 60_000;

  static final String STATE = "state.json", NOTE = "note.pcm";

  /** Null: in memory only. */
  final File dir;
  private final ExecutorService disk;
  /** Told once why files can't be written, and null once they can again. */
  private volatile java.util.function.Consumer<String> trouble = why -> {};

  private final List<Sound> kept = new ArrayList<>();
  /** Kept that can't be read back (setAside): they stay for the note, whatever happens to your turn. */
  private final Set<Sound> aside = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
  private String words = "";
  private int next;
  /** The file of the stretch going on, null without one. */
  private Going going;
  /** The numbers of what went; their files are deleted once the state says so. */
  private final List<Integer> stale = new ArrayList<>();
  /** The same for stretches going on that went with your turn, until keep() says what stands for them. */
  private final List<Integer> taken = new ArrayList<>();
  /** The state file isn't what it should be yet. */
  private boolean stateDue;

  private boolean failing;
  private long triedAt;
  private volatile boolean closed;

  /** The stretch going on: its number, and (only on the disk thread) how much of it is in its file and what isn't yet. */
  private static final class Going {
    final int number;
    long written;
    final java.io.ByteArrayOutputStream missing = new java.io.ByteArrayOutputStream();

    Going(int number) {
      this.number = number;
    }
  }

  CallSounds(File dir) {
    this.dir = dir;
    disk =
        dir == null
            ? null
            : Executors.newSingleThreadExecutor(
                r -> {
                  Thread t = new Thread(r, "call-sounds");
                  t.setDaemon(true);
                  return t;
                });
  }

  void onTrouble(java.util.function.Consumer<String> told) {
    trouble = told;
  }

  // ------------------------------------------------------------------ keeping

  /** A part of your turn; ends: it's the stretch going on (or the piece of it so far), so its file takes that one's place. */
  synchronized Sound add(byte[] pcm, boolean follows, boolean ends) {
    int gone = ends && going != null ? going.number : -1;
    Sound s = new Sound(gone >= 0 ? gone : next++, pcm, follows);
    if (gone >= 0) going = null;
    kept.add(s);
    later(() -> store(s));
    return s;
  }

  /** The stretch going on has this much more: appended to its file, so a kill loses a second at most. */
  synchronized void going(byte[] more) {
    if (dir == null || more.length == 0) return;
    if (going == null) going = new Going(next++);
    Going g = going;
    later(
        () -> {
          g.missing.write(more);
          grow(g);
        });
  }

  /** The stretch going on was nothing of yours. */
  synchronized void dropGoing() {
    if (going == null) return;
    File f = file(going.number, "going");
    going = null;
    later(f::delete);
  }

  /**
   * What the stretch going on has so far went with your turn: its file goes with the next keep(), in
   * one step with the words that stand for it. What comes now gets a new one.
   */
  synchronized void goingTaken() {
    if (going == null) return;
    taken.add(going.number);
    going = null;
  }

  /**
   * Your turn is now these parts and these words (words written down already, or in a message on its
   * way): every other part's sound goes.
   */
  synchronized void keep(java.util.Collection<Sound> parts, String said) {
    Set<Sound> stay = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    stay.addAll(parts);
    stay.addAll(aside);
    boolean fewer = stale.addAll(taken);
    taken.clear();
    for (java.util.Iterator<Sound> i = kept.iterator(); i.hasNext(); ) {
      Sound s = i.next();
      if (stay.contains(s)) continue;
      i.remove();
      stale.add(s.number);
      fewer = true;
    }
    if (!fewer && said.equals(words) && !stateDue) return;
    words = said;
    stateDue = true;
    later(this::tidy);
  }

  /**
   * It can't be read: your turn goes on without it, its file stays for the call's note (what is
   * readable of it). False: there is no file with anything in it.
   */
  synchronized boolean setAside(Sound s) {
    if (!kept.contains(s) || file(s.number, "pcm").length() == 0) return false;
    aside.add(s);
    stateDue = true; // It says how long it should be: the note then says what is missing.
    later(this::tidy);
    return true;
  }

  /** It couldn't be written down: your turn goes on without it, its sound stays for the call's note. False: it can't be stored now. */
  synchronized boolean leaveForNote(Sound s) {
    if (dir == null || !kept.contains(s)) return false;
    aside.add(s);
    return !failing;
  }

  /** Still kept (not gone with a message meanwhile). */
  synchronized boolean has(Sound s) {
    return kept.contains(s);
  }

  /** Its sound (from its file when it is no longer in memory), or an IOException (its file is gone or can't be read). */
  byte[] read(Sound s) throws IOException {
    byte[] pcm = s.pcm;
    if (pcm != null) return pcm;
    byte[] all;
    try {
      all = Files.readAllBytes(file(s.number, "pcm").toPath());
    } catch (IOException ex) {
      throw new IOException(tr("its sound can't be read from storage"), ex);
    }
    if (all.length != s.length) throw new IOException(tr("its sound can't be read from storage"));
    return all;
  }

  // ------------------------------------------------------------------ files

  private File file(int number, String kind) {
    return new File(dir, String.format(java.util.Locale.ROOT, "%08d.%s", number, kind));
  }

  /** Something to do with files; a failure is told, and what it was for is made up for (recover). */
  private interface Work {
    void run() throws IOException;
  }

  private void later(Work w) {
    if (dir == null || closed) return;
    try {
      disk.execute(
          () -> {
            if (closed) return; // It hung until the call was over: what is left is a note's now.
            try {
              w.run();
            } catch (IOException | RuntimeException ex) {
              failed(ex);
              return;
            }
            // It could be written: what couldn't before is written now.
            if (failing()) recover(false);
          });
    } catch (java.util.concurrent.RejectedExecutionException ended) {
      /* Closed meanwhile: what is left is a note's now. */
    }
  }

  private void store(Sound s) throws IOException {
    synchronized (this) {
      if (!kept.contains(s) || s.stored) return; // Went already.
    }
    File f = file(s.number, "pcm"), temp = file(s.number, "part");
    try {
      append(temp, s.pcm, true);
      Files.move(temp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException ex) {
      temp.delete();
      throw ex;
    }
    file(s.number, "going").delete();
    synchronized (this) {
      s.stored = true;
      // The newest stay in memory; older ones are read back from their files.
      long recent = 0;
      for (int i = kept.size() - 1; i >= 0; i--) {
        Sound k = kept.get(i);
        if (k.pcm == null) continue;
        recent += k.length;
        if (recent > RECENT_BYTES && k.stored) k.pcm = null;
      }
    }
  }

  /** Appends what isn't in its file yet, after what surely is (a write that failed may have left half of it). */
  private void grow(Going g) throws IOException {
    File f = file(g.number, "going");
    if (f.length() > g.written)
      try (RandomAccessFile cut = new RandomAccessFile(f, "rw")) {
        cut.setLength(g.written);
      }
    append(f, g.missing.toByteArray(), g.written == 0);
    g.written += g.missing.size();
    g.missing.reset();
  }

  /** The words and what sound belongs to them, in one step; then the files of what went are deleted: a kill in between doubles nothing. */
  private void tidy() throws IOException {
    List<Integer> gone, stay = new ArrayList<>();
    JSONObject lengths = new JSONObject();
    String said;
    int from;
    synchronized (this) {
      if (!stateDue) return;
      gone = new ArrayList<>(stale);
      for (Sound s : kept) {
        stay.add(s.number);
        try {
          lengths.put(String.valueOf(s.number), s.length);
        } catch (org.json.JSONException never) {
          throw new IllegalStateException(never);
        }
      }
      stay.addAll(taken);
      if (going != null) stay.add(going.number);
      from = next;
      said = words;
      stateDue = false;
    }
    IOException failed = null;
    try {
      state(said, stay, lengths, from);
    } catch (IOException ex) {
      synchronized (this) {
        stateDue = true;
      }
      if (!said.isEmpty()) throw ex; // Better twice than lost: its files stay until the next time.
      new File(dir, STATE).delete(); // They went: their files go also with the disk full.
      failed = ex;
    }
    for (int number : gone) {
      file(number, "pcm").delete();
      file(number, "going").delete(); // It went before its own file was written.
    }
    synchronized (this) {
      stale.removeAll(gone);
    }
    if (failed != null) throw failed;
  }

  private void append(File f, byte[] pcm, boolean first) throws IOException {
    dir.mkdirs();
    try (FileOutputStream out = new FileOutputStream(f, !first)) {
      write(out, pcm);
    }
  }

  /** Tests make it fail (a full disk). */
  void write(OutputStream out, byte[] pcm) throws IOException {
    out.write(pcm);
  }

  /** The words, the parts that are left and how long each is (so a damaged file shows), and the first number given out after this. */
  private void state(String said, List<Integer> parts, JSONObject lengths, int from) throws IOException {
    dir.mkdirs();
    File temp = new File(dir, STATE + ".part");
    try (FileOutputStream out = new FileOutputStream(temp)) {
      write(out, new JSONObject(java.util.Map.of("words", said, "parts", new org.json.JSONArray(parts), "lengths", lengths, "from", from)).toString().getBytes(StandardCharsets.UTF_8));
    }
    Files.move(temp.toPath(), new File(dir, STATE).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private void failed(Exception ex) {
    boolean tell;
    synchronized (this) {
      tell = !failing;
      failing = true;
      triedAt = System.nanoTime();
    }
    if (tell) trouble.accept(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
  }

  /** On the disk thread: what couldn't be written is written now, all of it, or it stays a failure (told once). */
  private void recover(boolean now) {
    List<Sound> due = new ArrayList<>();
    Going g;
    synchronized (this) {
      // Room for a second of sound isn't room for all: not tried with every second of it.
      if (!now && recoveredAt != 0 && System.nanoTime() - recoveredAt < RETRY_MS * 1_000_000) return;
      for (Sound s : kept) if (!s.stored) due.add(s);
      g = going;
    }
    File probe = new File(dir, "probe");
    try {
      tidy();
      for (Sound s : due) store(s);
      if (g != null && g.missing.size() > 0) grow(g);
      append(probe, new byte[AudioFiles.BYTES_PER_SECOND], true); // There's room for more, too.
    } catch (IOException ex) {
      failed(ex);
      synchronized (this) {
        recoveredAt = System.nanoTime();
      }
      return;
    } finally {
      probe.delete();
    }
    boolean told;
    synchronized (this) {
      told = failing;
      failing = false;
      recoveredAt = 0;
    }
    if (told) trouble.accept(null);
  }

  /** When recover() failed last (0: it didn't). */
  private long recoveredAt;

  /** Now and then during the call: after a failure, tries again. */
  void tick() {
    synchronized (this) {
      if (!failing || System.nanoTime() - triedAt < RETRY_MS * 1_000_000) return;
      triedAt = System.nanoTime();
    }
    later(() -> recover(true));
  }

  /** What couldn't be written is tried once more, now, and waited for (the call's end); false: a file still hangs. */
  boolean save() {
    if (!settle()) return false; // The disk hangs: not waited for twice.
    // What was being written may have failed only now.
    if (!failing()) return true;
    later(() -> recover(true));
    return settle();
  }

  /** How much of these isn't in a file, in bytes. */
  synchronized long unstored(java.util.Collection<Sound> parts) {
    long n = 0;
    // Not stored as a part, it may still have some of it from when it went on.
    for (Sound s : parts) if (!s.stored) n += dir == null ? s.length : Math.max(0, s.length - file(s.number, "going").length());
    return n;
  }

  /** Files can't be written right now. */
  synchronized boolean failing() {
    return failing;
  }

  /** The sound in memory, in bytes. */
  synchronized long inMemory() {
    long n = 0;
    for (Sound s : kept) if (s.pcm != null) n += s.length;
    return n;
  }

  /** Waits until everything so far is on disk (the call's end, tests); false: a file still hangs. */
  boolean settle() {
    if (dir == null || disk.isShutdown()) return true;
    try {
      disk.submit(() -> {}).get(settleMs, java.util.concurrent.TimeUnit.MILLISECONDS);
      return true;
    } catch (Exception ex) {
      return false;
    }
  }

  /**
   * The call is over and its words went: true when something is left (it stays in dir, for a note),
   * else the folder goes. What couldn't be written is tried once more; lost() is what still couldn't.
   */
  boolean close() {
    if (dir == null) return false;
    dropGoing();
    boolean settled = save();
    hung = !settled;
    closed = true;
    disk.shutdown();
    boolean left;
    synchronized (this) {
      lost = unstored(kept);
      wordsLost = stateDue && !words.isEmpty();
      left = !settled || lost < bytes(kept) || !words.isEmpty() && new File(dir, STATE).exists();
      kept.clear();
    }
    if (!left) delete(dir);
    return left;
  }

  private long lost;
  private volatile boolean hung;

  /** After close(): what is lost is lost because the storage didn't respond, not because it was full. */
  boolean hung() {
    return hung;
  }

  private boolean wordsLost;

  /** After close(): the sound that couldn't be stored, in bytes. */
  synchronized long lost() {
    return lost;
  }

  /** After close(): words that weren't sent couldn't be stored. */
  synchronized boolean wordsLost() {
    return wordsLost;
  }

  private static long bytes(List<Sound> parts) {
    long n = 0;
    for (Sound s : parts) n += s.length;
    return n;
  }

  // ------------------------------------------------------------------ what a call left

  static void delete(File dir) {
    File[] all = dir.listFiles();
    if (all != null) for (File f : all) f.delete();
    dir.delete();
  }

  /**
   * What a call left in its folder: the words written down already, and the sound that wasn't (null:
   * none); damaged: some of it couldn't be read; missing: how much of it, in bytes (0: not known).
   */
  record Left(String words, File sound, boolean damaged, long missing) {
    /** What to say about it, "" when nothing is damaged. */
    String damage() {
      if (!damaged) return "";
      if (missing == 0) return tr("Some of it can't be read from storage.");
      return tr("%1$d s of it can't be read from storage and are missing.", Math.max(1, Math.round(missing / (double) AudioFiles.BYTES_PER_SECOND)));
    }
  }

  /**
   * Puts what a call left in one recording, in order, needing no room of its own (each file is
   * appended, then deleted). It may be cut off and run again: a file's name says where it was
   * appended, so it's never there twice.
   */
  static Left gather(File dir) throws IOException {
    String words = "";
    int from = 0;
    Set<Integer> stay = new java.util.HashSet<>();
    JSONObject lengths = null;
    File state = new File(dir, STATE);
    if (state.exists())
      try {
        JSONObject o = new JSONObject(new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8));
        words = o.optString("words");
        from = o.optInt("from");
        lengths = o.optJSONObject("lengths");
        org.json.JSONArray parts = o.optJSONArray("parts");
        for (int i = 0; parts != null && i < parts.length(); i++) stay.add(parts.getInt(i));
      } catch (org.json.JSONException ex) {
        /* Not readable: all its sound is there. */
      }
    java.util.TreeMap<Integer, File> parts = new java.util.TreeMap<>();
    File[] all = dir.listFiles();
    if (all != null)
      for (File f : all) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{8})\\.(pcm|going)(\\.at-\\d+)?").matcher(f.getName());
        if (!m.matches()) continue;
        int number = Integer.parseInt(m.group(1));
        // A part's own file is whole; the one written while it went on is there too if a kill came
        // between the two.
        if (number < from && !stay.contains(number) || m.group(2).equals("going") && parts.containsKey(number)) f.delete();
        else {
          File other = parts.put(number, f);
          if (other != null) other.delete();
        }
      }
    File out = new File(dir, NOTE);
    boolean damaged = false;
    long missing = 0;
    for (java.util.Map.Entry<Integer, File> part : parts.entrySet()) {
      File f = part.getValue();
      boolean whole = f.getName().contains(".pcm"); // Not the one written while it went on: a kill may leave it short.
      long read = 0;
      int at = f.getName().indexOf(".at-");
      long start;
      if (at >= 0) start = Long.parseLong(f.getName().substring(at + 4));
      else {
        start = out.length();
        File named = new File(dir, f.getName() + ".at-" + start);
        Files.move(f.toPath(), named.toPath(), StandardCopyOption.ATOMIC_MOVE);
        f = named;
      }
      try (RandomAccessFile to = new RandomAccessFile(out, "rw");
          java.io.FileInputStream in = new java.io.FileInputStream(f)) {
        to.setLength(start);
        to.seek(start);
        byte[] buffer = new byte[64 * 1024];
        while (true) {
          int n;
          try {
            n = in.read(buffer);
          } catch (IOException ex) {
            damaged = true; // What can be read of it is there; the rest of the call mustn't wait for it.
            break;
          }
          if (n <= 0) break;
          to.write(buffer, 0, n);
          read += n;
        }
        long due = whole && lengths != null ? lengths.optLong(String.valueOf(part.getKey())) : 0;
        if (read < due) {
          damaged = true;
          missing += due - read;
        }
        to.setLength(to.length() & ~1L); // Whole samples.
      }
      f.delete();
    }
    return new Left(words, out.length() > 0 ? out : null, damaged, missing);
  }
}
