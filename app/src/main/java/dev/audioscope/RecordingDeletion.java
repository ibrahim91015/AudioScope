package dev.audioscope;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.json.*;

/** Only recorded, verified export URIs and direct children of this session may be removed. */
final class RecordingDeletion {
  static final Object CACHES = new Object();
  private static final Set<File> pending = ConcurrentHashMap.newKeySet();
  static volatile long revision;

  static boolean busy(File folder) {
    return folder != null && pending.contains(folder);
  }

  enum Result {
    DELETED,
    LOCAL_ONLY,
    BUSY,
    EXPORT_BLOCKED,
    INCOMPLETE
  }

  static void request(
      File folder, boolean localOnly, java.util.function.Consumer<Result> callback) {
    if (inUse(folder) || !pending.add(folder)) {
      callback.accept(Result.BUSY);
      return;
    }
    PlaybackService.stopFor(folder);
    ScopeApp.ARCHIVES.execute(
        () -> {
          Result result = remove(folder, localOnly);
          ScopeApp.MAIN.post(
              () -> {
                pending.remove(folder);
                if (result == Result.DELETED || result == Result.LOCAL_ONLY)
                  CaptureService.forget(folder);
                revision++;
                callback.accept(result);
              });
        });
  }

  private static boolean inUse(File folder) {
    return CaptureService.stopping
        || folder.equals(CaptureService.session)
        || CaptureService.hasWriter(folder);
  }

  static Result remove(File folder, boolean localOnly) {
    if (inUse(folder)) return Result.BUSY;
    try {
      File root = ScopeApp.app.getExternalFilesDir(null);
      if (root == null
          || !folder.getParentFile().equals(ScopeApp.sessions())
          || !folder
              .getCanonicalFile()
              .equals(new File(root.getCanonicalFile(), "sessions/" + folder.getName()))
          || !folder
              .getName()
              .matches("(?:\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}-\\d{3}|self-test-\\d+)")
          || !Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS))
        return Result.INCOMPLETE;
      File manifest = new File(folder, "session.json");
      File marker = new File(folder, ".deleting");
      String id = folder.getName();
      JSONObject data = new JSONObject();
      boolean test = id.startsWith("self-test-");
      boolean verified = test;
      if (Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        try {
          data = new JSONObject(Exports.read(manifest));
          verified =
              id.equals(data.optString("session"))
                  && "AudioScope".equals(data.optString("app"))
                  && data.optJSONArray("tracks") != null;
        } catch (JSONException ignored) {
          verified = false;
        }
      }
      if (!localOnly && !marker.exists()) {
        if (!verified) return Result.EXPORT_BLOCKED;
        try {
          List<Uri> copies = exports(folder, data);
          for (Uri uri : copies) {
            if (DocumentsContract.isDocumentUri(ScopeApp.app, uri)) {
              if (!DocumentsContract.deleteDocument(resolver(), uri)) return Result.EXPORT_BLOCKED;
              StorageFolders.scanRemoved(uri);
            } else if (resolver().delete(uri, null, null) != 1) return Result.EXPORT_BLOCKED;
          }
        } catch (Exception inaccessible) {
          return Result.EXPORT_BLOCKED;
        }
      }
      // Keep a retryable row until even the last private file is gone.
      if (!marker.exists() && !marker.createNewFile()) return Result.INCOMPLETE;
      long start = test ? Long.parseLong(id.substring(10)) : data.optLong("timestampUnixMs");
      long end =
          Math.max(
              start + data.optLong("elapsedMs"), new File(folder, "events.log").lastModified());
      // Renaming updates the manifest long after capture. Never extend the matching
      // window up to a rename, or it could consume unrelated legacy notices.
      if (manifest.lastModified() >= end && manifest.lastModified() - end < 120000)
        end = manifest.lastModified();
      RecordingHistory history = new RecordingHistory(id, start, end + 2000);
      SpeakrQueue.removeSession(folder, data);
      ScopeApp.forget(history);
      history.cleanSnapshots(root, folder);
      Notices.forget(history);
      String remembered = ScopeApp.prefs().getString("recordingLabel", "");
      if (!remembered.isBlank()
          && !data.optBoolean("automaticLabel", true)
          && remembered.equals(data.optString("label"))
          && !CaptureService.active()
          && !ScopeApp.prefs().edit().remove("recordingLabel").commit()) return Result.INCOMPLETE;
      Files.deleteIfExists(new File(root, id + ".zip").toPath());
      synchronized (CACHES) {
        File[] files = folder.listFiles();
        if (files == null) return Result.INCOMPLETE;
        for (File f : files) {
          if (f.equals(marker) || f.equals(manifest)) continue;
          // All current formats, including timestamp sidecars and caches, are flat.
          if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) return Result.INCOMPLETE;
          Files.deleteIfExists(f.toPath());
        }
        Files.deleteIfExists(manifest.toPath());
        Files.delete(marker.toPath());
        Files.delete(folder.toPath());
      }
      return localOnly ? Result.LOCAL_ONLY : Result.DELETED;
    } catch (Exception failure) {
      // Don't reintroduce a path or caller name in logs during deletion.
      return Result.INCOMPLETE;
    }
  }

  private static ContentResolver resolver() {
    return ScopeApp.app.getContentResolver();
  }

  private static List<Uri> exports(File folder, JSONObject data) throws Exception {
    Map<String, File> targets = new LinkedHashMap<>();
    JSONArray tracks = data.optJSONArray("tracks");
    if (tracks != null)
      for (int i = 0; i < tracks.length(); i++) {
        JSONObject t = tracks.getJSONObject(i);
        if (!t.has("publicUri")) continue;
        String wav = t.getString("file");
        if (!wav.endsWith(".wav") || !new File(wav).getName().equals(wav)) throw new IOException();
        String ext =
            switch (t.optString("codec")) {
              case "AAC" -> ".m4a";
              case "Opus" -> ".webm";
              case "PCM" -> ".pcm";
              default -> ".wav";
            };
        File audio = new File(folder, wav.replace(".wav", ext));
        if (!audio.isFile() || audio.length() == 0) audio = new File(folder, wav);
        targets.put(t.getString("publicUri"), audio);
      }
    if (data.has("publicMetadataUri")) targets.put(data.getString("publicMetadataUri"), null);
    List<Uri> verified = new ArrayList<>();
    for (Map.Entry<String, File> target : targets.entrySet()) {
      Uri uri = Uri.parse(target.getKey());
      boolean document = DocumentsContract.isDocumentUri(ScopeApp.app, uri);
      if (document) {
        Uri tree = Uri.parse(data.getString("saveTree"));
        if (!"content".equals(tree.getScheme())
            || !DocumentsContract.isTreeUri(tree)
            || !DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getDocumentId(uri))
                .equals(uri)
            || DocumentsContract.getDocumentId(uri)
                .equals(DocumentsContract.getTreeDocumentId(tree))) throw new IOException();
        if (!childExists(tree, uri)) continue;
      } else {
        if (!uri.toString()
                .matches(
                    "content://media/(external|external_primary)/(audio/media|downloads)/[0-9]+")
            || target.getValue() == null) throw new IOException();
        try (Cursor c =
            resolver()
                .query(
                    uri,
                    new String[] {MediaStore.MediaColumns.OWNER_PACKAGE_NAME},
                    null,
                    null,
                    null)) {
          if (c == null) throw new IOException();
          if (!c.moveToFirst()) continue;
          if (!ScopeApp.app.getPackageName().equals(c.getString(0))) throw new IOException();
        }
      }
      try (InputStream stream = resolver().openInputStream(uri)) {
        if (stream == null) throw new IOException();
        if (target.getValue() == null) {
          byte[] bytes = stream.readNBytes(4 * 1024 * 1024);
          JSONObject meta =
              new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
          if (!folder.getName().equals(meta.optString("session"))
              || !"AudioScope".equals(meta.optString("app"))) throw new IOException();
        } else if (!sameAudio(target.getValue(), stream)) throw new IOException();
      }
      verified.add(uri);
    }
    return verified;
  }

  private static boolean childExists(Uri tree, Uri uri) throws IOException {
    Uri children =
        DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree));
    try (Cursor c =
        resolver()
            .query(
                children,
                new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                null,
                null,
                null)) {
      if (c == null
          || c.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)
          || c.getExtras().containsKey(DocumentsContract.EXTRA_ERROR)) throw new IOException();
      while (c.moveToNext())
        if (DocumentsContract.getDocumentId(uri).equals(c.getString(0))) return true;
      return false;
    }
  }

  static boolean sameAudio(File source, InputStream copy) throws IOException {
    if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS) || source.length() == 0)
      return false;
    try (InputStream in = new FileInputStream(source)) {
      byte[] a = new byte[65536], b = new byte[65536];
      int n;
      while ((n = in.read(a)) != -1) {
        int pos = 0;
        while (pos < n) {
          int count = copy.read(b, pos, n - pos);
          if (count <= 0) return false;
          pos += count;
        }
        for (int i = 0; i < n; i++) if (a[i] != b[i]) return false;
      }
      return copy.read() == -1;
    }
  }
}
