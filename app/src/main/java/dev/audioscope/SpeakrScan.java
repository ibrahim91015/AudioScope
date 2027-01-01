package dev.audioscope;

import static dev.audioscope.SpeakrAccount.prefs;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

final class SpeakrScan {
  static final String[] TYPES = {
    "wav", "m4a", "mp3", "flac", "ogg", "opus", "aac", "webm", "mp4", "mka", "amr", "wma", "m4b",
    "mov", "mkv"
  };
  static final Set<String> DEFAULTS =
      Set.of("wav", "m4a", "mp3", "flac", "ogg", "opus", "aac", "webm");
  static final AtomicBoolean running = new AtomicBoolean();
  static volatile String progress = "";
  static volatile int generation;
  private final int ticket = generation;
  volatile boolean cancelled;
  private long chargeChecked;
  private boolean powerReady;

  private boolean powerAllowed() {
    if (!background) return true;
    long now = android.os.SystemClock.elapsedRealtime();
    if (chargeChecked == 0 || now - chargeChecked >= 500) {
      chargeChecked = now;
      powerReady = SpeakrJobs.charging();
    }
    return powerReady;
  }

  private int found, skipped, errors, seen;
  private String only;
  private final boolean background;
  private final Set<String> types = prefs().getStringSet("types", DEFAULTS);
  private final long max = prefs().getInt("limit", 0) * 1048576L;

  SpeakrScan(boolean background) {
    this.background = background;
  }

  boolean valid() {
    return !cancelled
        && ticket == generation
        && (!SpeakrJobs.directOnly() || SpeakrJobs.visible())
        && powerAllowed()
        && SpeakrAccount.enabled()
        && (!background || !prefs().getBoolean("paused", false));
  }

  static Set<String> roots() {
    return new LinkedHashSet<>(prefs().getStringSet("roots", Collections.emptySet()));
  }

  static String destinationName(String root) throws SpeakrApi.Problem {
    Uri tree = Uri.parse(root);
    String document = DocumentsContract.getTreeDocumentId(tree);
    Uri dir = DocumentsContract.buildDocumentUriUsingTree(tree, document);
    String name = "";
    try (Cursor c =
        ScopeApp.app
            .getContentResolver()
            .query(dir, new String[] {Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0).strip();
    } catch (RuntimeException ignored) {
    }
    if (name.isEmpty() && document.contains(":"))
      name =
          document
              .substring(Math.max(document.lastIndexOf('/'), document.lastIndexOf(':')) + 1)
              .strip();
    if (name.isEmpty()
        || name.codePointCount(0, name.length()) > 50
        || name.matches(".*[\\p{Cntrl}].*"))
      throw new SpeakrApi.Problem(
          "Speakr needs a folder name of 1–50 characters. Set a folder override in Settings.",
          false);
    return name;
  }

  static String label(String root) {
    if (root.equals("single")) return "Selected file";
    return prefs().getString(root, Uri.parse(root).getLastPathSegment());
  }

  static boolean automatic() {
    return prefs().getBoolean("folders", false) || prefs().getBoolean("calls", false);
  }

  static void folder(String root) {
    SpeakrScan scan = new SpeakrScan(false);
    scan.only = root;
    SpeakrJobs.scans.execute(() -> scan.run(false, true));
  }

  static void manual(boolean mixes) {
    SpeakrScan scan = new SpeakrScan(false);
    SpeakrJobs.scans.execute(
        () -> {
          scan.run(mixes, !mixes);
          SpeakrJobs.schedule();
        });
  }

  void run(boolean mixes, boolean trees) {
    if (!running.compareAndSet(false, true)) return;
    progress = "Scanning…";
    try {
      if (mixes) {
        File[] dirs = ScopeApp.sessions().listFiles(File::isDirectory);
        if (dirs != null)
          for (File folder : dirs) {
            if (!valid()) break;
            if (folder.getName().startsWith("self-test-")) continue;
            if (SpeakrQueue.db()
                    .value("SELECT count(*) FROM files WHERE source=?", "mix:" + folder.getName())
                > 0) continue;
            try {
              mix(folder, false);
            } catch (Exception e) {
              errors++;
            }
          }
      }
      if (trees)
        for (String root : roots()) {
          if (!valid()) break;
          if (only != null && !root.equals(only)
              || background && prefs().getBoolean("manual:" + root, false)) continue;
          try {
            walk(root);
          } catch (Exception e) {
            errors++;
          }
        }
      if (valid())
        prefs()
            .edit()
            .putString(
                "summary", found + " new · " + skipped + " skipped · " + errors + " unavailable")
            .putLong("scanTime", System.currentTimeMillis())
            .apply();
    } finally {
      running.set(false);
      progress = "";
      SpeakrQueue.revision.incrementAndGet();
    }
  }

  static void saved(File folder) {
    if (!SpeakrAccount.ready() || !prefs().getBoolean("calls", false)) return;
    if (SpeakrJobs.directOnly() && !SpeakrJobs.visible()) {
      prefs().edit().remove("automaticTime").apply();
      return;
    }
    try {
      new SpeakrScan(true).mix(folder, true);
      SpeakrJobs.schedule();
    } catch (Exception ignored) {
      prefs().edit().putString("summary", "Mix unavailable. Scan saved mixes to retry.").apply();
    }
  }

  static File preferred(File folder, JSONObject data) {
    String[] names =
        Exports.preferVoipMix(data)
            ? new String[] {"mix", "carrier_mix"}
            : new String[] {"carrier_mix", "mix"};
    for (String name : names) {
      File wav = new File(folder, name + ".wav");
      if (!wav.isFile() || wav.length() <= 44) continue;
      if (prefs().getBoolean("encoded", false)) {
        for (String ext : new String[] {".m4a", ".webm"}) {
          File f = new File(folder, name + ext);
          if (f.length() > 0) return f;
        }
      }
      return wav;
    }
    return null;
  }

  void mix(File folder, boolean explicit) throws Exception {
    if (folder.equals(CaptureService.session)
        || (!(background && explicit)
            && CaptureService.stopping
            && folder.equals(CaptureService.lastSaved))
        || new File(folder, ".deleting").exists()
        || RecordingDeletion.busy(folder)) return;
    JSONObject data = new JSONObject(Exports.read(new File(folder, "session.json")));
    long when = data.optLong("timestampUnixMs", folder.lastModified());
    if (!data.optBoolean("completed")) return;
    if (background
        && (!data.optBoolean("automatic") || when < prefs().getLong("since", Long.MAX_VALUE)))
      return;
    File chosen = preferred(folder, data);
    // An automatic call also requests an immediate mix, but only the Sessions button is manual.
    boolean individual = explicit && !background;
    if (chosen == null || !individual && max > 0 && chosen.length() > max) {
      skipped++;
      return;
    }
    synchronized (SpeakrQueue.db()) {
      if (ticket != generation
          || RecordingDeletion.busy(folder)
          || !chosen.isFile()
          || new File(folder, ".deleting").exists()) return;
      String ext = chosen.getName().substring(chosen.getName().lastIndexOf('.'));
      String source = "mix:" + folder.getName();
      if (!explicit
          && SpeakrQueue.db().value("SELECT COUNT(*) FROM files WHERE source=?", source) > 0)
        return;
      int added =
          SpeakrQueue.db()
              .add(
                  source,
                  chosen.getPath(),
                  data.optString("label", "Recording") + ext,
                  chosen.length(),
                  chosen.lastModified(),
                  when,
                  explicit || background,
                  individual);
      found += added;
    }
  }

  static void one(File folder, android.app.Activity a) {
    ScopeApp.IO.execute(
        () -> {
          String result;
          try {
            SpeakrScan scan = new SpeakrScan(false);
            scan.mix(folder, true);
            result =
                scan.found == 1
                    ? "Mix queued for Speakr"
                    : scan.skipped > 0
                        ? "No finished mix available"
                        : "Already listed. Open Speakr to review or retry.";
            SpeakrJobs.schedule();
          } catch (Exception e) {
            result = "Mix unavailable. Wait for saving to finish.";
          }
          String text = result;
          ScopeApp.MAIN.post(
              () ->
                  android.widget.Toast.makeText(a, text, android.widget.Toast.LENGTH_LONG).show());
        });
  }

  private record Candidate(String uri, String name, long size, long modified) {}

  private void flush(String root, List<Candidate> batch) {
    if (batch.isEmpty() || !valid()) return;
    int added = 0;
    SpeakrQueue q = SpeakrQueue.db();
    synchronized (q) {
      if (!valid()) return;
      android.database.sqlite.SQLiteDatabase sql = q.getWritableDatabase();
      sql.beginTransactionNonExclusive();
      try {
        for (Candidate file : batch) {
          if (!valid()) return;
          added +=
              q.add(
                  root,
                  file.uri,
                  file.name,
                  file.size,
                  file.modified,
                  file.modified > 0 ? file.modified : System.currentTimeMillis(),
                  background);
        }
        sql.setTransactionSuccessful();
      } finally {
        sql.endTransaction();
        batch.clear();
      }
    }
    if (background && added > 0 && (found == 0 || found / 128 != (found + added) / 128))
      SpeakrJobs.schedule();
    found += added;
  }

  void walk(String root) throws Exception {
    List<Candidate> batch = new ArrayList<>(48);
    Uri tree = Uri.parse(root);
    ArrayDeque<String> dirs = new ArrayDeque<>();
    Set<String> visited = new HashSet<>();
    dirs.add(DocumentsContract.getTreeDocumentId(tree));
    while (valid() && !dirs.isEmpty()) {
      String parent = dirs.remove();
      if (!visited.add(parent)) continue;
      Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
      try (Cursor c =
          ScopeApp.app
              .getContentResolver()
              .query(
                  children,
                  new String[] {
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE,
                    Document.COLUMN_SIZE,
                    Document.COLUMN_LAST_MODIFIED
                  },
                  null,
                  null,
                  null)) {
        if (c == null || c.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)) {
          errors++;
          continue;
        }
        while (valid() && c.moveToNext()) {
          String id = c.getString(0), name = c.getString(1);
          if (name == null || name.startsWith(".")) continue;
          if (Document.MIME_TYPE_DIR.equals(c.getString(2))) {
            if (prefs().getBoolean("recursive", true)) dirs.add(id);
            continue;
          }
          if (++seen % 50 == 0) progress = "Checked " + seen + " files · " + found + " new";
          int dot = name.lastIndexOf('.');
          if (dot < 0 || !types.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT)))
            continue;
          long size = c.getLong(3), date = c.getLong(4);
          if (size <= 0
              || max > 0 && size > max
              || background
                  && (date <= 0
                      || date > System.currentTimeMillis() - 60000
                      || date < prefs().getLong("folderSince", 0))) {
            skipped++;
            continue;
          }
          batch.add(
              new Candidate(
                  DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
                  name,
                  size,
                  date));
          if (batch.size() >= 48) flush(root, batch);
        }
      } catch (SecurityException | IllegalArgumentException e) {
        errors++;
      }
      flush(root, batch);
    }
  }
}
