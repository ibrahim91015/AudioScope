package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;
import static dev.audioscope.SpeakrQueue.*;

import android.net.*;
import android.os.*;
import java.io.*;
import java.util.concurrent.*;
import org.json.*;

/** Each worker owns one connection and one row. Only identical hashes wait for one another. */
final class SpeakrTransfer implements Runnable {
  static final ConcurrentHashMap<Long, SpeakrTransfer> active = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, CountDownLatch> hashes = new ConcurrentHashMap<>();
  private static final ExecutorService pool = Executors.newFixedThreadPool(4);
  private static final Object authLock = new Object();
  private static SpeakrAccount verified;
  private static long verifiedAt;
  private static int verifiedGeneration;
  final Item item;
  final Network network;
  final int generation = SpeakrScan.generation;
  volatile SpeakrApi api;
  volatile String phase = "Preparing";
  volatile int percent;
  volatile boolean stopped;
  volatile long activity = SystemClock.elapsedRealtime();
  private long checked;

  SpeakrTransfer(Item item, Network network) {
    this.item = item;
    this.network = network;
  }

  static void start(Item item, Network n) {
    SpeakrTransfer task = new SpeakrTransfer(item, n);
    if (active.putIfAbsent(item.id, task) == null) {
      revision.incrementAndGet();
      pool.execute(task);
    }
  }

  static void reset() {
    for (SpeakrTransfer task : active.values()) task.cancel();
    ScopeApp.IO.execute(
        () -> {
          synchronized (authLock) {
            if (verifiedGeneration != SpeakrScan.generation) verified = null;
          }
        });
  }

  void cancel() {
    stopped = true;
    if (api != null) api.cancel();
  }

  private boolean obsolete() {
    return stopped || generation != SpeakrScan.generation || !SpeakrJobs.allowed();
  }

  private void check(long bytes, String stage) throws IOException {
    if (obsolete()) throw new InterruptedIOException();
    long now = SystemClock.elapsedRealtime();
    activity = now;
    if (bytes == 0 || now - checked >= 400) {
      checked = now;
      if (!SpeakrJobs.waiting(network).isEmpty() || !db().queued(item.id))
        throw new InterruptedIOException();
    }
    if (bytes > item.size) throw new SpeakrApi.Problem("File grew. Scan again.", false);
    percent = (int) (bytes * 100 / item.size);
    phase = stage;
  }

  private void connect() throws Exception {
    check(0, "Connecting");
    synchronized (authLock) {
      check(0, "Connecting");
      if (verified == null
          || generation != verifiedGeneration
          || SystemClock.elapsedRealtime() - verifiedAt > 120000) {
        SpeakrAccount cfg;
        try {
          cfg = load();
        } catch (Exception e) {
          throw new SpeakrApi.Problem("Reconnect your account in Settings.", false);
        }
        api = new SpeakrApi(cfg, network);
        check(0, "Connecting");
        if (!api.verify().equals(prefs().getString("account", "")))
          throw new SpeakrApi.Problem("Account changed. Reconnect in Settings.", false);
        verified = cfg;
        verifiedGeneration = generation;
        verifiedAt = SystemClock.elapsedRealtime();
      } else api = new SpeakrApi(verified, network);
    }
  }

  private boolean individualNow() {
    return db().value(
                "SELECT count(*) FROM files WHERE id=? AND individual=1", Long.toString(item.id))
        > 0;
  }

  private void upload() throws Exception {
    check(0, "Checking length");
    String submitted = SpeakrApi.pendingHash(item);
    long max = prefs().getInt("limit", 0) * 1048576L;
    if (!item.individual && submitted.isEmpty() && max > 0 && item.size > max && !individualNow()) {
      db().change(
              "UPDATE files SET state='Skipped',message='Above bulk size limit. Queue individually"
                  + " to send.',notBefore=0 WHERE id=? AND state='Queued' AND individual=0",
              item.id);
      return;
    }
    SpeakrMetadata metadata = new SpeakrMetadata(item);
    if (!item.individual && submitted.isEmpty() && prefs().getBoolean("shortFilter", false)) {
      int seconds = prefs().getInt("seconds", 60);
      long ms = metadata.duration;
      if (ms <= 0 && !individualNow())
        throw new SpeakrApi.Problem(
            "Duration unavailable from both Android readers. Check the audio or disable Skip short"
                + " recordings, or queue this file individually.",
            false);
      if (ms > 0 && ms < seconds * 1000L && !individualNow()) {
        check(0, "Checking length");
        db().change(
                "UPDATE files SET state='Skipped',message=?,nonce='',notBefore=0 WHERE id=? AND"
                    + " state='Queued' AND individual=0",
                "Below minimum of " + seconds + " s · " + ms / 1000 + " s",
                item.id);
        return;
      }
    }
    String hash;
    if (!submitted.isEmpty()) hash = submitted;
    else
      try (InputStream in = item.open()) {
        long[] length = {0};
        hash =
            SpeakrApi.transfer(
                in,
                null,
                n -> {
                  length[0] = n;
                  check(n, "Hashing");
                });
        if (length[0] != item.size)
          throw new SpeakrApi.Problem("File size changed. Scan again.", false);
      }
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch prior;
    while ((prior = hashes.putIfAbsent(hash, release)) != null) {
      check(0, "Waiting for matching file");
      prior.await(500, TimeUnit.MILLISECONDS);
    }
    try {
      check(0, "Checking duplicates");
      if (item.force.isEmpty() && submitted.isEmpty()) {
        long existing =
            db().value(
                    "SELECT COALESCE(MAX(remote),0) FROM files WHERE hash=? AND remote>0 AND state"
                        + " IN ('Uploaded','Duplicate')",
                    hash);
        if (existing == 0 && prefs().getBoolean("remote", true)) {
          connect();
          check(0, "Checking Speakr");
          existing = api.find(hash, "audioscope");
          if (existing == 0 && item.ext().equals("wav") && prefs().getBoolean("zoom", true)) {
            check(0, "Checking Zoom");
            existing = api.find(hash, "zoom-recorder");
          }
        }
        if (existing > 0) {
          db().finish(item, hash, existing, true);
          return;
        }
      }
      if (api == null) connect();
      check(0, "Uploading");
      JSONObject receipt = api.send(item, hash, metadata, this::check);
      if (receipt == null) {
        db().change(
                "UPDATE files SET notBefore=?,message='Speakr is assembling the file. Checking"
                    + " again shortly.' WHERE id=? AND state='Queued'",
                System.currentTimeMillis() + 30000,
                item.id);
        return;
      }
      db().finish(
              item,
              hash,
              receipt.getLong("id"),
              receipt.optBoolean("duplicate_replay") || receipt.optBoolean("idempotent_replay"));
    } finally {
      hashes.remove(hash, release);
      release.countDown();
    }
  }

  private void failed(Exception e) {
    if (obsolete() || !db().queued(item.id) || !SpeakrJobs.waiting(network).isEmpty()) return;
    boolean retry = e instanceof IOException;
    String msg =
        SpeakrSlices.needed(item.size)
            ? "Connection interrupted. Retry to resume confirmed chunks."
            : "Connection interrupted";
    if (e instanceof SpeakrApi.Problem p) {
      msg = p.getMessage();
      retry = p.retry;
    } else if (e instanceof FileNotFoundException || e instanceof SecurityException) {
      msg = "File unavailable. Reconnect the folder or scan again.";
      retry = false;
    } else if (e instanceof javax.net.ssl.SSLException) {
      msg = "HTTPS verification failed.";
      retry = false;
    } else if (e instanceof JSONException) {
      msg = "Unexpected Speakr response.";
      retry = false;
    }
    boolean again = retry && item.tries < 3;
    long when = again ? System.currentTimeMillis() + (15000L << item.tries) : 0;
    db().change(
            "UPDATE files SET state=?,message=?,tries=tries+1,notBefore=? WHERE id=? AND"
                + " state='Queued'",
            again ? "Queued" : "Failed",
            msg + (again ? " · retry " + (item.tries + 1) + "/3" : ""),
            when,
            item.id);
  }

  public void run() {
    try {
      upload();
    } catch (Exception e) {
      failed(e);
    } finally {
      active.remove(item.id, this);
      revision.incrementAndGet();
      SpeakrJobs.schedule();
    }
  }
}
