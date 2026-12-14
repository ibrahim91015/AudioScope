package dev.audioscope;

import static org.junit.Assert.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;

public class RecordingHistoryTest {
  private static final String ID = "2026-10-05_10-10-10-100", OTHER = "2026-10-05_10-10-10-101";
  private final RecordingHistory history = new RecordingHistory(ID, 100, 200);

  @Test
  public void legacyBlockPreservesSetupAndAdjacentRecordings() {
    List<String> saved =
        Arrays.asList(
            "10:00:00.000  INFO  Session started: " + OTHER,
            "10:00:00.001  INFO  Bookmark: retain",
            "10:00:00.002  INFO  Recording stopped; files finalized",
            "10:00:00.003  INFO  Session started: " + ID,
            "10:00:00.004  INFO  Bookmark: confidential",
            "continued",
            "10:00:00.005  INFO  Connected via Embedded ADB",
            "10:00:00.006  INFO  mic stopped • 200 frames",
            "10:00:00.007  INFO  Recording stopped; files finalized",
            "10:00:00.008  INFO  Bookmark: another");
    assertEquals(
        Arrays.asList(saved.get(0), saved.get(1), saved.get(2), saved.get(6), saved.get(9)),
        history.filter(saved));
  }

  @Test
  public void ownerWinsOverClockOrSimilarTitle() {
    assertTrue(history.matches(ID, "Bookmark added", "", 900));
    assertFalse(history.matches(OTHER, "Recording saved", ID, 150));
    assertFalse(history.matches("", "Wireless debugging paired", "", 150));
    assertTrue(history.matches("", "Recording saved", "", 150));
    assertFalse(history.matches("", "Recording saved", "", 201));
  }

  @Test
  public void cleanTaggedLogAcrossDateAndClockStyles() throws Exception {
    File log = File.createTempFile("scope-test", ".txt");
    try {
      List<String> lines =
          Arrays.asList(
              "1:00:00.000 PM  INFO  [" + ID + "] private",
              "13:00:00.000  INFO  [" + OTHER + "] keep",
              "13:00:00.123  WARN  /sessions/" + ID + "/track.wav");
      Files.write(log.toPath(), lines);
      history.clean(log);
      history.clean(log);
      assertEquals(Collections.singletonList(lines.get(1)), Files.readAllLines(log.toPath()));
    } finally {
      log.delete();
    }
  }
}
