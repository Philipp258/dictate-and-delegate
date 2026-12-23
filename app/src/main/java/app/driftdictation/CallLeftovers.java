package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a call left that the chief never got (CallSounds): the app was killed during it, or your last
 * words couldn't be written down or sent. It becomes a note like any recording that wasn't written
 * down: on Home, with a notification, to retry or discard. Never sent by itself.
 */
final class CallLeftovers {
  private CallLeftovers() {}

  /** The calls going on (or still being ended): their folders are theirs. */
  private static final Set<String> LIVE = ConcurrentHashMap.newKeySet();

  static File root(Context c) {
    return new File(c.getNoBackupFilesDir(), "call-sounds");
  }

  /** Is this call going on, or its end still on its way? */
  static boolean live(String call) {
    return LIVE.contains(call);
  }

  /** Where a call that starts keeps what you say. */
  static CallSounds open(Context c, String call) {
    LIVE.add(call);
    return new CallSounds(new File(root(c), call));
  }

  /** The call is over, everything of it that could go went: what is left becomes a note. */
  static void close(Context c, CallSounds sounds) {
    try {
      boolean left = sounds.close();
      long gone = Math.max(1, Math.round(sounds.lost() / (double) AudioFiles.BYTES_PER_SECOND));
      String full = "";
      if (sounds.lost() > 0 && sounds.hung()) full = tr("%1$d s of what you said in a call couldn't be stored, storage didn't respond: they're lost.", gone);
      else if (sounds.lost() > 0) full = tr("%1$d s of what you said in a call couldn't be stored, storage was full: they're lost.", gone);
      if (sounds.wordsLost()) full = (full + " " + tr("Words that hadn't reached your chief of staff couldn't be stored either.")).trim();
      if (left) toNote(c, sounds.dir, (tr("Part of what you said in a call couldn't be written down.") + " " + full).trim());
      if (!full.isEmpty()) {
        Problems.callLost(c, sounds.dir.getName(), left, full);
        Outbox.failure(c, "recording:" + sounds.dir.getName() + ":lost", "recording", "Hands-free call: sound not stored before it ended", full, null, Outbox.NONE);
      }
    } finally {
      LIVE.remove(sounds.dir.getName());
    }
  }

  /** At the app's start: calls it was killed in. */
  static void adopt(Context c) {
    File[] all = root(c).listFiles();
    if (all == null) return;
    for (File dir : all) if (!LIVE.contains(dir.getName())) toNote(c, dir, tr("The app stopped during a call before these words went."));
  }

  /** Delete local data: a call going on keeps its own, and deletes it at its end. */
  static void deleteAll(Context c) {
    File[] all = root(c).listFiles();
    if (all != null) for (File dir : all) if (!LIVE.contains(dir.getName())) CallSounds.delete(dir);
  }

  /** May be cut off anywhere and run again: the note has the call's ID, its sound moves last. */
  private static synchronized void toNote(Context c, File dir, String why) {
    String id = dir.getName();
    try {
      long at = dir.lastModified();
      CallSounds.Left left = CallSounds.gather(dir);
      if (left.damaged()) why = why + " " + left.damage();
      HistoryEntry e;
      synchronized (DictationService.NOTES) {
        try (HistoryStore history = new HistoryStore(c)) {
          e = history.get(id);
          // Nothing left, or a kill came after its sound was moved: the note is there.
          if (left.sound() == null && (e != null || left.words().isEmpty())) {
            CallSounds.delete(dir);
            if (left.damaged()) Problems.callLost(c, id, e != null, why); // Nothing of it could be read.
            return;
          }
          if (e == null) {
            double seconds = left.sound() == null ? 0 : left.sound().length() / (double) AudioFiles.BYTES_PER_SECOND;
            e = HistoryEntry.create(id, new Profile(c.getSharedPreferences("settings", Context.MODE_PRIVATE)).fixedModel(), seconds);
            e.json.put("created", at > 0 ? at : System.currentTimeMillis()).put("text", left.words()).put("interrupted", true);
            if (left.sound() == null) e.json.put("status", "complete").put("raw", left.words()).put("original", left.words());
            else e.json.put("status", "needs attention").put("transcribeFailed", why);
            NoteFlow.event(e.json, System.currentTimeMillis(), "left from a hands-free call: " + (left.words().isEmpty() ? "" : "words not sent, ") + Math.round(seconds) + " s of sound not written down");
            history.save(e);
          }
        }
      }
      if (left.sound() != null) {
        DictationService.recordings(c).mkdirs();
        Files.move(left.sound().toPath(), DictationService.recording(c, id).toPath(), StandardCopyOption.REPLACE_EXISTING);
      }
      CallSounds.delete(dir);
      c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong("historyRevision", System.nanoTime()).apply();
      if (left.sound() == null) {
        Problems.callWords(c, e);
        if (left.damaged()) Problems.callLost(c, id, true, why); // Its sound isn't in the note.
      } else {
        Problems.notWritten(c, e, why);
        Outbox.failure(c, "recording:" + id, "recording", "Hands-free call: sound not written down before it ended", why, null, Outbox.NONE);
      }
    } catch (Exception ex) {
      // It stays where it is, and the next start tries again.
      Outbox.failure(c, "recording:" + id, "recording", "Hands-free call: what it left couldn't be made a note", String.valueOf(ex.getMessage()), ex, Outbox.NONE);
    }
  }
}
