package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.util.*;
import org.json.JSONObject;

/**
 * Note versions as JSON in app-private storage (not in backups), by ID, recording ID and date. No
 * automatic expiry. Earlier versions sealed each row with Keystore, which took milliseconds per
 * row; such rows are opened once and rewritten plain (see unseal()).
 */
final class HistoryStore extends SQLiteOpenHelper {
  /** Setting: what deleted recordings cost, by when they were made (Spending.keep). */
  private static final String DELETED = "costsOfDeleted";

  private final Vault vault;
  private final SharedPreferences prefs;

  HistoryStore(Context context) {
    super(context, "history.db", null, 2);
    vault = new Vault(context);
    prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS history (id TEXT PRIMARY KEY, created INTEGER NOT NULL, payload TEXT NOT"
            + " NULL, recording TEXT)");
    db.execSQL("CREATE INDEX IF NOT EXISTS history_recording ON history (recording)");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    if (oldVersion < 2) {
      // Earlier rows get their recording when they are next read.
      db.execSQL("ALTER TABLE history ADD COLUMN recording TEXT");
      db.execSQL("CREATE INDEX IF NOT EXISTS history_recording ON history (recording)");
    }
  }

  private record Outdated(String json, String stored, HistoryEntry entry) {}

  /** Plain rows are JSON objects; sealed ones are base64 "iv:ciphertext". */
  private static boolean sealed(String payload) {
    return !payload.startsWith("{");
  }

  /** Rows of this query, read with COLUMNS. */
  private List<HistoryEntry> read(Cursor c) throws Exception {
    List<HistoryEntry> entries = new ArrayList<>();
    List<Outdated> outdated = new ArrayList<>();
    try (c) {
      while (c.moveToNext()) {
        String stored = c.getString(1), json = sealed(stored) ? vault.unseal(stored) : stored;
        HistoryEntry e = new HistoryEntry(new JSONObject(json));
        entries.add(e);
        if (c.isNull(2) || sealed(stored)) outdated.add(new Outdated(json, stored, e));
      }
    }
    // Rows saved by earlier versions are rewritten plain with their recording, unless saved meanwhile.
    if (!outdated.isEmpty()) {
      SQLiteDatabase db = getWritableDatabase();
      db.beginTransaction();
      try {
        for (Outdated o : outdated) {
          ContentValues values = new ContentValues();
          values.put("recording", o.entry().recordingId());
          values.put("payload", o.json());
          db.update("history", values, "id=? AND payload=?", new String[] {o.entry().id(), o.stored()});
        }
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
    }
    return entries;
  }

  void save(HistoryEntry entry) throws Exception {
    ContentValues values = new ContentValues();
    values.put("id", entry.id());
    values.put("created", entry.created());
    values.put("recording", entry.recordingId());
    values.put("payload", entry.json.toString());
    if (getWritableDatabase()
            .insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        < 0) throw new java.io.IOException(tr("Could not save your history."));
  }

  HistoryEntry get(String id) throws Exception {
    List<HistoryEntry> found =
        read(
            getReadableDatabase()
                .query("history", COLUMNS, "id=?", new String[] {id}, null, null, null));
    return found.isEmpty() ? null : found.get(0);
  }

  private static final String[] COLUMNS = {"id", "payload", "recording"};

  List<HistoryEntry> list(int limit, int offset) throws Exception {
    return read(
        getReadableDatabase()
            .query(
                "history",
                COLUMNS,
                null,
                null,
                null,
                null,
                "created DESC, id DESC",
                Math.max(0, offset) + "," + Math.max(1, limit)));
  }

  List<HistoryEntry> all() throws Exception {
    return list(Integer.MAX_VALUE, 0);
  }

  List<HistoryEntry> versions(String recordingId) throws Exception {
    List<HistoryEntry> result = new ArrayList<>();
    for (HistoryEntry entry :
        read(
            getReadableDatabase()
                .query(
                    "history",
                    COLUMNS,
                    "recording=? OR recording IS NULL",
                    new String[] {recordingId},
                    null,
                    null,
                    "created DESC, id DESC")))
      if (entry.recordingId().equals(recordingId)) result.add(entry);
    return result;
  }

  /** Rewrites rows of earlier versions plain, a page at a time; returns how many it did. */
  int unseal() throws Exception {
    int done = 0;
    for (List<HistoryEntry> page; ; done += page.size()) {
      page =
          read(
              getReadableDatabase()
                  .query(
                      "history",
                      COLUMNS,
                      "recording IS NULL OR payload NOT LIKE '{%'",
                      null,
                      null,
                      null,
                      "created DESC, id DESC",
                      "100"));
      if (page.isEmpty()) return done;
    }
  }

  void prefer(HistoryEntry selected) throws Exception {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      for (HistoryEntry entry : versions(selected.recordingId())) {
        entry.json.put("preferred", entry.id().equals(selected.id()));
        save(entry);
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  /** What it cost stays in the month's sum. */
  void delete(String id) throws Exception {
    HistoryEntry e = get(id);
    if (e == null) return;
    getWritableDatabase().delete("history", "id=?", new String[] {id});
    JSONObject deleted = deletedCosts(prefs);
    Spending.keep(deleted, e);
    prefs.edit().putString(DELETED, deleted.toString()).apply();
  }

  static JSONObject deletedCosts(SharedPreferences prefs) {
    try {
      return new JSONObject(prefs.getString(DELETED, "{}"));
    } catch (org.json.JSONException ex) {
      return new JSONObject();
    }
  }

  void migrate(Context context) throws Exception {
    var prefs = context.getSharedPreferences("settings", 0);
    if (prefs.getBoolean("historyMigrated", false)) return;
    String old = vault.get("transcript");
    if (!old.isBlank() && get("legacy-v1") == null) {
      HistoryEntry legacy =
          HistoryEntry.create("legacy-v1", tr("Previous version · model unknown"), 0);
      legacy.json.put("text", old).put("status", "imported").put("unpriced", 1);
      save(legacy);
    }
    prefs.edit().putBoolean("historyMigrated", true).commit();
  }
}
