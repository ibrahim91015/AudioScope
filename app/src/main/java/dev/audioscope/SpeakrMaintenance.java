package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;
import static dev.audioscope.SpeakrQueue.*;

import android.database.Cursor;
import android.net.*;
import android.os.SystemClock;
import java.io.*;
import java.util.*;
import org.json.*;

/** User-requested library maintenance. Never queues audio or trusts titles as identities. */
final class SpeakrMaintenance implements Runnable {
  static volatile SpeakrMaintenance current;
  final boolean repair;
  final int ticket = SpeakrScan.generation;
  volatile String progress = "Connecting to Speakr…";
  volatile int percent = -1;
  volatile boolean stopped;
  private volatile SpeakrApi api;
  private final Network network;
  private long lastCheck;
  private final Map<String, Long> destinations = new HashMap<>();
  private final Map<Long, Long> owners = new HashMap<>();
  private int moved;
  private int checked, matched, missing, unavailable, changed, errors, unmatched, examined;
  private final Map<String, List<Long>> refs = new HashMap<>();
  private final Set<Long> visited = new HashSet<>();
  private final Map<Long, String> names = new HashMap<>();

  SpeakrMaintenance(boolean repair) {
    this.repair = repair;
    network = ScopeApp.app.getSystemService(ConnectivityManager.class).getActiveNetwork();
  }

  static synchronized void start(boolean repair) {
    if (current != null || !ready()) return;
    current = new SpeakrMaintenance(repair);
    ScopeApp.IO.execute(current);
  }

  static void cancel() {
    SpeakrMaintenance task = current;
    if (task == null) return;
    task.stopped = true;
    if (task.api != null) task.api.cancel();
  }

  private void guard() throws IOException {
    if (stopped || ticket != SpeakrScan.generation || !ready()) throw new InterruptedIOException();
    long now = SystemClock.elapsedRealtime();
    if (now - lastCheck >= 500) {
      lastCheck = now;
      String reason = SpeakrJobs.waiting(network);
      if (!reason.isEmpty()) throw new InterruptedIOException(reason);
    }
  }

  private String summary() {
    return repair
        ? changed
            + " updated · "
            + moved
            + " moved · "
            + (examined - changed)
            + " already filled or unchanged · "
            + unmatched
            + " unmatched · "
            + unavailable
            + " unavailable · "
            + errors
            + " errors"
        : checked
            + " checked · "
            + matched
            + " matched · "
            + missing
            + " returned to Review · "
            + unmatched
            + " unmatched · "
            + unavailable
            + " unreadable · "
            + errors
            + " errors";
  }

  public void run() {
    String result;
    try {
      String reason = SpeakrJobs.waiting(network);
      if (!reason.isEmpty())
        throw new SpeakrApi.Problem(reason + ". Check transfer rules and try again.", false);
      api = new SpeakrApi(load(), network);
      guard();
      if (!api.verify().equals(prefs().getString("account", "")))
        throw new SpeakrApi.Problem("Account changed. Reconnect in Settings.", false);
      execute(api);
      result = summary();
    } catch (Exception e) {
      result =
          (stopped
                  ? "Stopped"
                  : e instanceof SpeakrApi.Problem
                      ? e.getMessage()
                      : "Interrupted. Check the connection and run again.")
              + " · "
              + summary();
    }
    synchronized (db()) {
      if (ticket == SpeakrScan.generation && ready())
        prefs()
            .edit()
            .putString(
                "maintenance",
                (repair ? "Metadata" : "Hash check")
                    + " · "
                    + TimeDisplay.date(System.currentTimeMillis())
                    + "\n"
                    + result)
            .apply();
    }
    current = null;
    revision.incrementAndGet();
  }

  // Throttled maintenance is safe to retry. Always read the latest notes before another PATCH.
  private void waitForServer(SpeakrApi.SlowDown limit, int retry) throws Exception {
    if (retry >= 3) throw limit;
    String previous = progress;
    for (int seconds = limit.seconds; seconds > 0; seconds--) {
      guard();
      progress = "Speakr rate limit · resuming in " + seconds + " s";
      Thread.sleep(1000);
    }
    progress = previous;
  }

  // Use a page of references per request instead of two lookups for each local file.
  void execute(SpeakrApi connection) throws Exception {
    api = connection;
    long last = db().value("SELECT coalesce(max(id),0) FROM files");
    String selection = repair ? " AND state IN ('Uploaded','Duplicate')" : "";
    long total =
        db().value("SELECT count(*) FROM files WHERE id<=?" + selection, Long.toString(last));
    if (total == 0) return;
    if (repair) {
      // When identical bytes occur in several roots, prefer the original upload receipt.
      try (Cursor c =
          db().getReadableDatabase()
              .rawQuery(
                  "SELECT remote,id FROM files WHERE remote>0 AND state IN ('Uploaded','Duplicate')"
                      + " ORDER BY state='Uploaded' DESC,id",
                  null)) {
        while (c.moveToNext()) owners.putIfAbsent(c.getLong(0), c.getLong(1));
      }
    }
    for (int page = 1; ; page++) {
      guard();
      progress = "Reading Speakr library · page " + page;
      JSONObject data;
      for (int attempt = 0; ; attempt++) {
        try {
          data =
              api.get(
                  "recordings?scope=own&per_page=100&sort_by=created_at&sort_order=asc&page="
                      + page);
          break;
        } catch (SpeakrApi.SlowDown limit) {
          waitForServer(limit, attempt);
        }
      }
      JSONObject pagination = data.getJSONObject("pagination");
      if (pagination.getInt("page") != page) throw new IOException();
      JSONArray list = data.getJSONArray("recordings");
      for (int i = 0; i < list.length(); i++) index(list.getJSONObject(i));
      if (!pagination.getBoolean("has_next")) break;
      if (list.length() == 0) throw new IOException();
    }
    long cursor = 0;
    while (cursor < last) {
      List<Item> batch = new ArrayList<>();
      try (Cursor c =
          db().getReadableDatabase()
              .rawQuery(
                  "SELECT * FROM files WHERE id>? AND id<=?" + selection + " ORDER BY id LIMIT 48",
                  new String[] {Long.toString(cursor), Long.toString(last)})) {
        while (c.moveToNext()) batch.add(new Item(c));
      }
      if (batch.isEmpty()) break;
      for (Item item : batch) {
        guard();
        cursor = item.id;
        progress =
            (repair ? "Organizing recordings" : "Comparing hashes")
                + " · "
                + (checked + 1)
                + " of "
                + total;
        for (int attempt = 0; ; attempt++) {
          try {
            checkItem(item);
            break;
          } catch (SpeakrApi.SlowDown limit) {
            waitForServer(limit, attempt);
          }
        }
        percent = (int) Math.min(100, ++checked * 100L / total);
      }
    }
  }

  private void index(JSONObject r) throws Exception {
    if (!r.optBoolean("audio_available", true) || r.optBoolean("is_shared")) return;
    long id = r.getLong("id");
    JSONArray references = r.optJSONArray("external_refs");
    for (int i = 0; references != null && i < references.length(); i++) {
      JSONObject ref = references.getJSONObject(i);
      String system = ref.optString("system");
      if (!system.equals("audioscope")
          && !(system.equals("zoom-recorder") && prefs().getBoolean("zoom", true))) continue;
      String key = ref.optString("ref").toLowerCase(Locale.ROOT);
      if (!key.matches("[0-9a-f]{64}")) continue;
      refs.computeIfAbsent(key, unused -> new ArrayList<>()).add(id);

      JSONObject folder = r.optJSONObject("folder");
      names.put(
          id,
          SpeakrMetadata.clean(r.optString("title", ""), 150)
              + (folder == null ? "" : " · " + SpeakrMetadata.clean(folder.optString("name"), 50)));
    }
  }

  private void checkItem(Item item) throws Exception {
    boolean history =
        item.remote > 0 && (item.state.equals("Uploaded") || item.state.equals("Duplicate"));
    String hash;
    boolean readable = true;
    try (InputStream in = item.open()) {
      long[] bytes = {0};
      hash =
          SpeakrApi.transfer(
              in,
              null,
              n -> {
                guard();
                bytes[0] = n;
              });
      if (bytes[0] != item.size) throw new IOException();
    } catch (InterruptedIOException stopped) {
      throw stopped;
    } catch (Exception inaccessible) {
      unavailable++;
      readable = false;
      if (!history || item.hash.isEmpty()) return;
      hash = item.hash;
    }
    if (history && !item.hash.isEmpty() && !hash.equals(item.hash)) {
      if (!repair) review(item, "Local audio changed. Review before resending.");
      else unavailable++;
      return;
    }
    List<Long> ids = refs.getOrDefault(hash, List.of());
    if (repair) {
      if (ids.isEmpty()) {
        unmatched++;
        return;
      }
      for (long id : ids) {
        if (visited.contains(id) || owners.getOrDefault(id, item.id) != item.id) continue;
        try {
          guard();
          JSONObject r = api.status("recordings/" + id + "?include=notes");
          if (r == null
              || r.optLong("id") != id
              || !r.optBoolean("audio_available", true)
              || !hasHash(r, hash)) {
            unmatched++;
            continue;
          }
          JSONObject patch =
              readable
                  ? missingFields(r, new SpeakrMetadata(item).fields(hash), hash)
                  : new JSONObject();
          guard();
          String source = item.mix() ? "mix" : item.source;
          Long folder = destinations.get(source);
          if (folder == null) {
            Map<String, String> fields = new HashMap<>();
            String override = prefs().getString("destination", "").trim();
            if (!override.isEmpty()) fields.put("folder_name", override);
            api.route(item, fields);
            folder = Long.parseLong(fields.getOrDefault("folder_id", "0"));
            destinations.put(source, folder);
          }
          boolean move = folder > 0 && r.optLong("folder_id") != folder;
          if (move) patch.put("folder_id", folder);

          if (patch.length() > 0) {
            guard();
            if (db().value(
                        "SELECT count(*) FROM files WHERE id=? AND state IN"
                            + " ('Uploaded','Duplicate')",
                        Long.toString(item.id))
                == 0) return;
            JSONObject response = api.json("recordings/" + id, "PATCH", patch);
            if (!response.optBoolean("success")) throw new IOException();
            if (move) {
              moved++;
              db().change(
                      "UPDATE files SET message='Folder updated on Speakr' WHERE remote=? AND state"
                          + " IN ('Uploaded','Duplicate')",
                      id);
            }
            changed++;
          }
          visited.add(id);
          examined++;
        } catch (SpeakrApi.Problem e) {
          if (e.retry || e.getMessage().startsWith("Access denied")) throw e;
          errors++;
        }
      }
      return;
    }
    if (!ids.isEmpty()) {
      matched++;
      long id = ids.contains(item.remote) ? item.remote : ids.get(0);
      if (!item.state.equals("Queued") && item.checkpoint.isEmpty()) {
        String state =
            history ? item.state : item.state.equals("Skipped") ? "Skipped" : "Duplicate";
        db().change(
                "UPDATE files SET state=?,hash=?,remote=?,message=? WHERE id=? AND state=? AND"
                    + " remote=?",
                state,
                hash,
                id,
                "Verified on Speakr · " + names.get(id),
                item.id,
                item.state,
                item.remote);
      }
    } else if (history) {
      // A missing page entry can be a concurrent edit or a removed reference. Check
      // the saved receipt directly before making the local copy eligible for review.
      guard();
      JSONObject r = api.status("recordings/" + item.remote + "?format=minimal");
      if (r == null || !r.optBoolean("audio_available", true)) {
        review(item, "Audio missing on Speakr. Review before uploading again.");
      } else if (hasHash(r, hash)) {
        matched++;
      } else {
        unmatched++;
        db().change(
                "UPDATE files SET message=? WHERE id=? AND state=? AND remote=?",
                "Speakr ID exists but its hash could not be verified.",
                item.id,
                item.state,
                item.remote);
      }
    } else unmatched++;
  }

  private void review(Item item, String reason) {
    db().change(
            "UPDATE files SET state='Review',hash='',remote=0,individual=0,message=? WHERE id=? AND"
                + " state=? AND remote=?",
            reason,
            item.id,
            item.state,
            item.remote);
    missing++;
  }

  static boolean hasHash(JSONObject r, String hash) {
    JSONArray a = r.optJSONArray("external_refs");
    for (int i = 0; a != null && i < a.length(); i++) {
      JSONObject ref = a.optJSONObject(i);
      if (ref != null
          && Set.of("audioscope", "zoom-recorder").contains(ref.optString("system"))
          && hash.equalsIgnoreCase(ref.optString("ref"))) return true;
    }
    return false;
  }

  static JSONObject missingFields(JSONObject current, Map<String, String> fields, String hash)
      throws Exception {
    JSONObject patch = new JSONObject();
    for (String field : List.of("participants", "title", "meeting_date"))
      if (fields.containsKey(field)
          && (current.isNull(field) || current.optString(field).isBlank()))
        patch.put(field, fields.get(field));
    if (!current.has("notes")) throw new IOException();
    String notes = current.isNull("notes") ? "" : current.getString("notes");
    if (!notes.contains("AudioScope · SHA-256 " + hash)) {
      String updated = notes.isBlank() ? fields.get("notes") : notes + "\n\n" + fields.get("notes");
      if (updated.length() > 200000)
        throw new SpeakrApi.Problem("Notes too long to append metadata.", false);
      patch.put("notes", updated);
    }
    return patch;
  }
}
