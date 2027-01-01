package dev.audioscope;

import java.io.*;
import java.security.MessageDigest;

/** A Speakr slice is a separate POST, never HTTP chunked transfer encoding. */
final class SpeakrSlices {
  static final long LIMIT = 99_000_000L;
  static final int MAX = 64 * 1024 * 1024;

  static boolean needed(long size) {
    return size > LIMIT;
  }

  static int size(long serverMax) throws SpeakrApi.Problem {
    return size(serverMax, 16);
  }

  static int size(long serverMax, int requestedMiB) throws SpeakrApi.Problem {
    if (serverMax <= 0) throw new SpeakrApi.Problem("Invalid Speakr chunk limit.", false);
    return (int) Math.min(Math.max(1, Math.min(64, requestedMiB)) * 1048576L, serverMax);
  }

  static final class InvalidData extends SpeakrApi.Problem {
    InvalidData(String message) {
      super(message, false);
    }
  }

  interface Writer {
    void write(OutputStream out) throws IOException;
  }

  interface Sender {
    void post(int index, int bytes, Writer writer) throws Exception;
  }

  static void send(
      InputStream in,
      long length,
      String hash,
      int step,
      long count,
      long received,
      Sender sender,
      SpeakrApi.Progress progress)
      throws Exception {
    if (step <= 0 || step > MAX || length <= 0)
      throw new SpeakrApi.Problem("Invalid upload size.", false);
    long parts = 1 + (length - 1) / step;
    if (parts > Integer.MAX_VALUE
        || count < 0
        || count > parts
        || received != Math.min(length, count * step))
      throw new InvalidData("Speakr reported inconsistent chunk progress. Retry the file.");
    MessageDigest verify = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[128 * 1024];
    // Read the prefix locally to verify the complete file, even for non-seekable document
    // providers.
    for (long i = 0; i < parts; i++) {
      long start = i * step;
      int bytes = (int) Math.min(step, length - start);
      Writer writer =
          out -> {
            int done = 0;
            while (done < bytes) {
              progress.check(Math.max(received, start + done));
              int read = in.read(buffer, 0, Math.min(buffer.length, bytes - done));
              if (read < 0) throw new InvalidData("File became shorter. Scan again.");
              verify.update(buffer, 0, read);
              if (out != null) out.write(buffer, 0, read);
              done += read;
            }
          };
      if (i < count) writer.write(null);
      else sender.post((int) (i + 1), bytes, writer);
    }
    if (in.read() != -1 || !SpeakrApi.digest(verify.digest()).equals(hash))
      throw new InvalidData("File changed during upload. Scan again.");
    progress.check(length);
  }
}
