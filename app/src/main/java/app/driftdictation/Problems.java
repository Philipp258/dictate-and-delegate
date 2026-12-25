package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/**
 * Fail loudly: a recording that wasn't written down, or a note that didn't reach its assistant, shows
 * as a phone notification (besides the note and Home) until it's resolved, written down, sent or
 * discarded. Tapping it opens the note, with what went wrong and its details. One per note.
 */
final class Problems {
  private Problems() {}

  static final String CHANNEL = "needs_you";

  private static NotificationManager manager(Context context) {
    NotificationManager m = context.getSystemService(NotificationManager.class);
    if (m != null && m.getNotificationChannel(CHANNEL) == null) {
      NotificationChannel c = new NotificationChannel(CHANNEL, tr("Not written down or not sent"), NotificationManager.IMPORTANCE_DEFAULT);
      c.setDescription(tr("A recording that wasn't written down, or a message that didn't reach your assistant."));
      m.createNotificationChannel(c);
    }
    return m;
  }

  static void channel(Context context) {
    manager(context);
  }

  private static int id(String noteId) {
    return 1000 + (noteId.hashCode() & 0x3fffffff);
  }

  private static String to(Context context, HistoryEntry e) {
    return Assistants.name(context, NoteFlow.assistant(e.json));
  }

  /** It wasn't written down (why: plain words with the real error). */
  static void notWritten(Context context, HistoryEntry e, String why) {
    boolean send = NoteFlow.meantForAssistant(e.json);
    show(context, e, send ? tr("Not written down, not sent to %1$s", to(context, e)) : tr("Recording not written down"), why + " " + tr("The audio is kept: open it to retry."));
  }

  /** Words of a call that never reached its assistant (all written down): the user reads and sends them. */
  static void callWords(Context context, HistoryEntry e) {
    show(context, e, tr("Words from a call not sent"), tr("Your last words in a call didn't reach %1$s. Open the recording to read and send them.", to(context, e)));
  }

  /** A transcript from before 5.0 couldn't become a recording; its file stays. */
  static void oldTranscript(Context context, String why) {
    show(context, "old-transcripts", "", tr("An old transcript couldn't be taken over"), why, "");
  }

  /** What a call couldn't store before it ended: it's in no note (note: the rest is in one). */
  static void callLost(Context context, String call, boolean note, String why) {
    show(context, call + ":lost", note ? call : "", tr("Part of a call is lost"), why, "");
  }

  /** A recording of only silence: nothing was written down or sent (why: the input and its fix). */
  static void silent(Context context, String noteId, String why) {
    try (HistoryStore history = new HistoryStore(context)) {
      HistoryEntry e = history.get(noteId);
      if (e == null) return;
      boolean send = NoteFlow.meantForAssistant(e.json);
      show(context, e, send ? tr("Only silence recorded, not sent to %1$s", to(context, e)) : tr("Only silence recorded"), why);
    } catch (Exception ex) {
      android.util.Log.w("Problems", "silent: " + ex);
    }
  }

  /** It didn't reach its assistant, and isn't tried again by itself (or keeps failing). */
  static void notSent(Context context, HistoryEntry e, String why) {
    show(context, e, tr("Not sent to %1$s", to(context, e)), why);
  }

  /** It got there, but no answer comes (why). */
  static void unanswered(Context context, HistoryEntry e, String why) {
    show(context, e, tr("No answer from %1$s", to(context, e)), why);
  }

  /** A text an assistant sent can't be stored: it comes again as long as it can't. */
  static void textNotStored(Context context, int assistant, String why) {
    show(context, "text:" + assistant, "", tr("A text from %1$s couldn't be stored", Assistants.name(context, assistant)), tr("%1$s It's fetched again.", why), "");
  }

  /** What a link kept to send couldn't be read when the app started. */
  static void linkStateLost(Context context, int assistant) {
    show(context, "link:" + assistant, "", tr("Something for %1$s may be lost", Assistants.name(context, assistant)), tr("What was still on its way, in either direction, couldn't be read when the app started. Look at the last messages of your last call in your recordings."), "");
  }

  /** Written down, meant for an assistant, but too old to go by itself: the user reads it and sends it. */
  static void waitsForYou(Context context, HistoryEntry e) {
    show(
        context,
        e,
        tr("Not sent to %1$s: waits for you", to(context, e)),
        tr("%1$s, so it doesn't go by itself. Open it to read it, then Send or Don't send.", capital(NoteFlow.waitReason(e.json, System.currentTimeMillis(), java.time.ZoneId.systemDefault()))));
  }

  private static String capital(String s) {
    return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(java.util.Locale.getDefault()) + s.substring(1);
  }

  private static void show(Context context, HistoryEntry e, String title, String text) {
    show(context, e.id(), e.recordingId(), title, text, e.text());
  }

  private static void show(Context context, String key, String note, String title, String text, String words) {
    try {
      NotificationManager m = manager(context);
      if (m == null) return;
      String said = words.replaceAll("\\s+", " ").trim();
      String body = text + (said.isEmpty() ? "" : "\n“" + (said.length() > 120 ? said.substring(0, 120) + "…" : said) + "”");
      Intent open = new Intent(context, MainActivity.class).putExtra("open", "note").putExtra("note", note).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
      PendingIntent tap = PendingIntent.getActivity(context, id(key), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      m.notify(
          id(key),
          new Notification.Builder(context, CHANNEL)
              .setSmallIcon(R.drawable.ic_mic)
              .setContentTitle(title)
              .setContentText(text)
              .setStyle(new Notification.BigTextStyle().bigText(body))
              .setContentIntent(tap)
              .setAutoCancel(true)
              .setOnlyAlertOnce(true)
              .build());
    } catch (RuntimeException ignored) {
      /* No permission to post: the note and Home still show it. */
    }
  }

  /** Resolved (written down, sent, discarded): its notification goes. */
  static void clear(Context context, String noteId) {
    try {
      NotificationManager m = context.getSystemService(NotificationManager.class);
      if (m != null) m.cancel(id(noteId));
    } catch (RuntimeException ignored) {
      /* Nothing to take back. */
    }
  }
}
