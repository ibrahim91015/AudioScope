package dev.audioscope;

import android.content.*;
import android.database.*;
import android.database.sqlite.*;
import android.net.Uri;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A durable, single-destination queue. Changing account clears it before any new work can run. */
final class SpeakrQueue extends SQLiteOpenHelper {
  static final AtomicInteger revision = new AtomicInteger();
  private static SpeakrQueue instance;

  static synchronized SpeakrQueue db() {
    if (instance == null) instance = new SpeakrQueue();
    return instance;
  }

  private SpeakrQueue() {
    super(ScopeApp.app, "speakr.db", null, 4);
    setWriteAheadLoggingEnabled(true);
  }

  public void onConfigure(SQLiteDatabase db) {
    try (Cursor setting = db.rawQuery("PRAGMA secure_delete=ON", null)) {
      setting.moveToFirst();
    }
  }

  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT,source TEXT NOT NULL,uri TEXT NOT"
            + " NULL UNIQUE,title TEXT,bytes INTEGER,modified INTEGER,stamp INTEGER,state"
            + " TEXT,message TEXT DEFAULT '',hash TEXT DEFAULT '',remote INTEGER DEFAULT 0,tries"
            + " INTEGER DEFAULT 0,nonce TEXT DEFAULT '',notBefore INTEGER NOT NULL DEFAULT 0,"
            + " checkpoint TEXT NOT NULL DEFAULT '', individual INTEGER NOT NULL DEFAULT 0)");
    db.execSQL("CREATE INDEX states ON files(state,id)");
    indexes(db);
    db.execSQL("CREATE INDEX hashes ON files(hash)");
  }

  private void indexes(SQLiteDatabase db) {
    db.execSQL("CREATE INDEX IF NOT EXISTS roots ON files(source)");
    db.execSQL("CREATE INDEX IF NOT EXISTS due ON files(state,notBefore)");
    db.execSQL("CREATE INDEX IF NOT EXISTS dispatch ON files(state,tries,id)");
  }

  public void onUpgrade(SQLiteDatabase db, int oldVersion, int version) {
    if (oldVersion == 1)
      db.execSQL("ALTER TABLE files ADD COLUMN notBefore INTEGER NOT NULL DEFAULT 0");
    if (oldVersion < 3)
      db.execSQL("ALTER TABLE files ADD COLUMN checkpoint TEXT NOT NULL DEFAULT ''");
    if (oldVersion < 4)
      db.execSQL("ALTER TABLE files ADD COLUMN individual INTEGER NOT NULL DEFAULT 0");
    indexes(db);
  }

  static final class Item {
    final long id, size, modified, date, remote;
    final int tries;
    final boolean individual;
    final String source, uri, title, state, message, force, checkpoint, hash;

    Item(Cursor c) {
      id = c.getLong(0);
      source = c.getString(1);
      uri = c.getString(2);
      title = c.getString(3);
      size = c.getLong(4);
      modified = c.getLong(5);
      date = c.getLong(6);
      state = c.getString(7);
      message = c.getString(8);
      hash = c.getString(9);
      remote = c.getLong(10);
      tries = c.getInt(11);
      force = c.getString(12);
      checkpoint = c.getString(14);
      individual = c.getInt(15) != 0;
    }

    String ext() {
      return title.substring(title.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    boolean mix() {
      return source.startsWith("mix:");
    }

    InputStream open() throws Exception {
      if (mix()) {
        File f = new File(uri);
        if (!f.getCanonicalFile()
                .getParentFile()
                .equals(new File(ScopeApp.sessions(), source.substring(4)).getCanonicalFile())
            || RecordingDeletion.busy(f.getParentFile())
            || f.length() != size
            || f.lastModified() != modified) throw new FileNotFoundException();
        return new FileInputStream(f);
      }
      try (Cursor c =
          ScopeApp.app
              .getContentResolver()
              .query(
                  Uri.parse(uri),
                  new String[] {
                    android.provider.DocumentsContract.Document.COLUMN_SIZE,
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
                  },
                  null,
                  null,
                  null)) {
        if (c == null || !c.moveToFirst()) throw new FileNotFoundException();
        if ((c.getLong(0) != size && !(source.equals("single") && c.getLong(0) <= 0))
            || c.getLong(1) != modified)
          throw new SpeakrApi.Problem("File changed. Scan again before sending.", false);
      }
      InputStream in = ScopeApp.app.getContentResolver().openInputStream(Uri.parse(uri));
      if (in == null) throw new FileNotFoundException();
      return in;
    }
  }

  void change(String sql, Object... values) {
    getWritableDatabase().execSQL(sql, values);
    revision.incrementAndGet();
  }

  long value(String sql, String... params) {
    return DatabaseUtils.longForQuery(getReadableDatabase(), sql, params);
  }

  List<Item> list(String state, int limit, int offset) {
    List<Item> rows = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .query(
                "files",
                null,
                state == null ? null : "state=?",
                state == null ? null : new String[] {state},
                null,
                null,
                "CASE state WHEN 'Queued' THEN 0 WHEN 'Failed' THEN 1 WHEN 'Review' THEN 2 ELSE 3"
                    + " END,id DESC",
                offset + "," + limit)) {
      while (c.moveToNext()) rows.add(new Item(c));
    }
    return rows;
  }

  List<Item> available(long now, int limit) {
    List<Item> items = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT * FROM files WHERE state='Queued' AND notBefore<=? ORDER BY tries,id LIMIT"
                    + " ?",
                new String[] {Long.toString(now), Integer.toString(limit)})) {
      while (c.moveToNext()) items.add(new Item(c));
    }
    return items;
  }

  long earliest() {
    return value("SELECT coalesce(min(notBefore),-1) FROM files WHERE state='Queued'");
  }

  Item next() {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery("SELECT * FROM files WHERE state='Queued' ORDER BY tries,id LIMIT 1", null)) {
      return c.moveToFirst() ? new Item(c) : null;
    }
  }

  boolean queued(long id) {
    return value("SELECT count(*) FROM files WHERE state='Queued' AND id=?", Long.toString(id))
        != 0;
  }

  synchronized int add(
      String source, String uri, String title, long size, long modified, long date, boolean auto) {
    return add(source, uri, title, size, modified, date, auto, false);
  }

  synchronized int add(
      String source,
      String uri,
      String title,
      long size,
      long modified,
      long date,
      boolean auto,
      boolean individual) {
    if (!SpeakrAccount.enabled() || size <= 0) return 0;
    SQLiteDatabase db = getWritableDatabase();
    try (Cursor c =
        db.rawQuery("SELECT bytes,modified FROM files WHERE uri=?", new String[] {uri})) {
      if (c.moveToFirst() && size == c.getLong(0) && modified == c.getLong(1))
        return individual && queueIndividual(uri) ? 1 : 0;
    }
    change(
        "INSERT OR REPLACE INTO files(source,uri,title,bytes,modified,stamp,state,individual)"
            + " VALUES(?,?,?,?,?,?,?,?)",
        source,
        uri,
        title,
        size,
        modified,
        date,
        auto || individual ? "Queued" : "Review",
        individual ? 1 : 0);
    return 1;
  }

  private boolean queueIndividual(String uri) {
    if (value(
            "SELECT count(*) FROM files WHERE uri=? AND state IN"
                + " ('Review','Skipped','Failed','Queued')",
            uri)
        == 0) return false;
    change(
        "UPDATE files SET state='Queued',individual=1,tries=0,notBefore=0,message='' WHERE uri=?"
            + " AND state IN ('Review','Skipped','Failed','Queued')",
        uri);
    return true;
  }

  void checkpoint(Item item, String value) {
    change(
        "UPDATE files SET checkpoint=? WHERE id=? AND nonce=? AND state='Queued'",
        value,
        item.id,
        item.force);
  }

  void finish(Item item, String hash, long server, boolean duplicate) {
    change(
        "UPDATE files SET state=?,hash=?,remote=?,message='',nonce='',checkpoint='' WHERE id=? AND"
            + " state='Queued'",
        duplicate ? "Duplicate" : "Uploaded",
        hash,
        server,
        item.id);
  }

  void queue(Item item, boolean force) {
    change(
        "UPDATE files SET state='Queued',individual=1,message='',tries=0,notBefore=0,nonce=? WHERE"
            + " id=?",
        force ? UUID.randomUUID().toString().substring(0, 12) : item.force,
        item.id);
    SpeakrJobs.schedule();
  }

  static void removeSession(File f, org.json.JSONObject manifest) {
    if (!ScopeApp.app.getDatabasePath("speakr.db").exists()) return;
    String key = "mix:" + f.getName();
    synchronized (db()) {
      db().change("DELETE FROM files WHERE source=?", key);
      org.json.JSONArray tracks = manifest.optJSONArray("tracks");
      if (tracks != null)
        for (int i = 0; i < tracks.length(); i++) {
          org.json.JSONObject t = tracks.optJSONObject(i);
          if (t != null && t.has("publicUri"))
            db().change("DELETE FROM files WHERE uri=?", t.optString("publicUri"));
        }
      SpeakrJobs.cancelMissing();
    }
  }
}
