package dev.audioscope;

import static org.junit.Assert.*;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import org.junit.Test;

public class SpeakrSlicesTest {
  @Test
  public void decimalThresholdAndCaps() throws Exception {
    assertFalse(SpeakrSlices.needed(99_000_000L));
    assertTrue(SpeakrSlices.needed(99_000_001L));
    assertTrue(SpeakrSlices.needed(3_000_000_000L));
    assertEquals(16777216, SpeakrSlices.size(33554432));
    assertEquals(8388608, SpeakrSlices.size(8388608));
    assertEquals(123456, SpeakrSlices.size(123456));
    assertThrows(SpeakrApi.Problem.class, () -> SpeakrSlices.size(0));
  }

  @Test
  public void shortTailAndResume() throws Exception {
    byte[] src = new byte[524301];
    new Random(57).nextBytes(src);
    String hash = SpeakrApi.digest(MessageDigest.getInstance("SHA-256").digest(src));
    for (int confirmed = 0; confirmed <= 3; confirmed++) {
      ByteArrayOutputStream sink = new ByteArrayOutputStream();
      int received = Math.min(src.length, confirmed * 262144);
      sink.write(src, 0, received);
      int[] part = {confirmed};
      SpeakrSlices.send(
          new ByteArrayInputStream(src),
          src.length,
          hash,
          262144,
          confirmed,
          received,
          (index, size, writer) -> {
            assertEquals(++part[0], index);
            assertEquals(index == 3 ? 13 : 262144, size);
            writer.write(sink);
          },
          n -> assertTrue(n >= received && n <= src.length));
      assertArrayEquals(src, sink.toByteArray());
    }
  }

  @Test
  public void inconsistentStateAndChangedBytesCannotFinalize() {
    assertThrows(
        SpeakrApi.Problem.class,
        () ->
            SpeakrSlices.send(
                new ByteArrayInputStream(new byte[11]),
                11,
                "",
                4,
                1,
                3,
                (i, n, w) -> fail(),
                n -> {}));
    assertThrows(
        SpeakrApi.Problem.class,
        () ->
            SpeakrSlices.send(
                new ByteArrayInputStream(new byte[10]),
                11,
                "",
                4,
                0,
                0,
                (i, n, w) -> w.write(null),
                n -> {}));
    assertThrows(
        SpeakrApi.Problem.class,
        () ->
            SpeakrSlices.send(
                new ByteArrayInputStream(new byte[11]),
                11,
                "wrong",
                4,
                3,
                11,
                (i, n, w) -> fail(),
                n -> {}));
  }

  @Test
  public void gigabyteStreamUsesBoundedReads() throws Exception {
    long size = 1_570_000_000L;
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] zeros = new byte[1000000];
    for (int i = 0; i < 1570; i++) digest.update(zeros);
    InputStream in =
        new InputStream() {
          long remaining = size;

          public int read() {
            assertEquals(0L, remaining);
            return -1;
          }

          public int read(byte[] buf, int off, int len) {
            assertTrue(len <= 131072 && len <= remaining);
            remaining -= len;
            Arrays.fill(buf, off, off + len, (byte) 0);
            return len;
          }
        };
    long[] sent = {0};
    SpeakrSlices.send(
        in,
        size,
        SpeakrApi.digest(digest.digest()),
        SpeakrSlices.MAX,
        0,
        0,
        (index, bytes, writer) -> {
          assertEquals(sent[0] / SpeakrSlices.MAX + 1, index);
          assertTrue(bytes <= SpeakrSlices.MAX);
          writer.write(OutputStream.nullOutputStream());
          sent[0] += bytes;
        },
        n -> {});
    assertEquals(size, sent[0]);
  }
}
