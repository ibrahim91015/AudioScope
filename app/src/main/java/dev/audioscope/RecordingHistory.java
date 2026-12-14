package dev.audioscope;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Session-scoped log cleanup. Old versions copied the entire rolling log into every session. */
final class RecordingHistory {
  final String id;
  final long start, end;

  RecordingHistory(String id, long start, long end) {
    this.id = id;
    this.start = start;
    this.end = end;
  }

  boolean matches(String owner, String title, String detail, long time) {
    if (!owner.isEmpty()) return owner.equals(id);
    if (detail != null && detail.contains(id)) return true;
    if (start <= 0 || time < start || time > end) return false;
    if (title == null) return false;
    String topic = NotificationPolicy.topic(title);
    return topic.equals("recording")
        || topic.startsWith("source:")
        || Set.of(
                "Recording saved",
                "Bookmark added",
                "Recording limit reached",
                "Low storage · saving recording",
                "All recording sources stopped",
                "Audio saved · export needs attention",
                "Metadata copy needs attention",
                "Encoded copy could not be created",
                "Save folder unavailable")
            .contains(title)
        || (id.startsWith("self-test-") && title.equals("Offline self-test passed"));
  }

  List<String> filter(List<String> lines) {
    List<String> keep = new ArrayList<>();
    boolean legacy = false, continuation = false;
    for (String line : lines) {
      // Legacy entries use either clock format and have no date. Never match by clock alone.
      int startAt = line.indexOf("Session started: ");
      boolean tagged = line.matches(".*  (INFO|WARN|ERROR)  \\[\\d{4}-\\d\\d-\\d\\d_.*");
      if (startAt >= 0)
        legacy = !tagged && line.substring(startAt).equals("Session started: " + id);
      boolean stop = line.contains("Recording stopped; files finalized");
      boolean record = line.matches(".*  (INFO|WARN|ERROR|DEBUG)  .*");
      if (record) continuation = false;
      if (line.contains(id) || (legacy && !tagged && (stop || captureLine(line)))) {
        continuation = true;
      } else if (!continuation || record) keep.add(line);
      if (stop || tagged || line.contains("  INFO  AudioScope ")) legacy = false;
    }
    return keep;
  }

  private static boolean captureLine(String s) {
    return s.contains("Bookmark: ")
        || s.contains("Session paused")
        || s.contains("Session resumed")
        || s.contains("recording=true")
        || s.contains(" stopped • ")
        || s.contains(" started • ")
        || s.contains(" route: ")
        || s.contains("input preset ")
        || s.contains("Helper finalization:")
        || s.contains(" writer: ")
        || s.contains("Checkpoint: ")
        || s.contains("Finalize: ")
        || s.contains("communication_input")
        || s.contains("VOICE_CALL")
        || s.contains("existing tracks retained")
        || s.contains("ERROR  ") && s.contains(" • ");
  }

  void clean(File file) throws IOException {
    if (!file.exists()) return;
    if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException();
    long modified = file.lastModified();
    List<String> before = Files.readAllLines(file.toPath());
    if (before.stream().noneMatch(line -> line.contains(id))) return;
    List<String> after = filter(before);
    if (after.size() == before.size()) return;
    File tmp = new File(file.getPath() + ".redacted");
    if (Files.isSymbolicLink(tmp.toPath())) throw new IOException();
    try {
      Files.write(tmp.toPath(), after);
      if (modified > 0) tmp.setLastModified(modified);
      Files.move(
          tmp.toPath(),
          file.toPath(),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tmp.toPath());
    }
  }

  void cleanSnapshots(File root, File folder) throws IOException {
    File[] dirs = folder.getParentFile().listFiles();
    File[] reports = root.listFiles();
    if (dirs == null || reports == null) throw new IOException();
    for (File d : dirs)
      if (!folder.equals(d) && Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS))
        clean(new File(d, "events.log"));
    for (File f : reports) {
      if (f.getName().matches("diagnostics-\\d+\\.txt")) clean(f);
      // A cached share ZIP can outlive the log snapshot it contains. Rebuild it on next share.
      if (!f.getName().matches("\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}-\\d{3}\\.zip")
          || f.getName().equals(id + ".zip")
          || !Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
      boolean stale = false;
      try (ZipFile zip = new ZipFile(f)) {
        ZipEntry log = zip.getEntry(f.getName().replace(".zip", "") + "/events.log");
        if (log != null)
          try (BufferedReader in =
              new BufferedReader(new InputStreamReader(zip.getInputStream(log)))) {
            stale = in.lines().anyMatch(line -> line.contains(id));
          }
      } catch (ZipException invalidCache) {
        // Only an incomplete, regenerable AudioScope share cache, never an imported archive.
        stale = new File(folder.getParentFile(), f.getName().replace(".zip", "")).isDirectory();
      }
      if (stale) Files.delete(f.toPath());
    }
  }
}
