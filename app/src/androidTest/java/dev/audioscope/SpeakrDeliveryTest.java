package dev.audioscope;

import static dev.audioscope.SpeakrAccount.prefs;
import static dev.audioscope.SpeakrQueue.db;

import android.app.*;
import android.app.job.JobScheduler;
import android.content.Intent;
import android.test.InstrumentationTestCase;
import java.io.*;
import java.util.function.BooleanSupplier;

/** Disposable emulator only. No account, credentials, microphone, or remote uploads. */
@SuppressWarnings("deprecation")
public class SpeakrDeliveryTest extends InstrumentationTestCase {
  private void until(String label, BooleanSupplier condition) throws Exception {
    long end = System.currentTimeMillis() + 20000;
    while (!condition.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(50);
    assertTrue(label + " · " + SpeakrJobs.description(), condition.getAsBoolean());
  }

  private void ui(Runnable action) {
    getInstrumentation().runOnMainSync(action);
  }

  public void testQueueRecoveryAndDuration() throws Exception {
    assertTrue(
        android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"));
    assertFalse(prefs().contains("sealed"));
    assertEquals(0L, db().value("SELECT count(*) FROM files"));
    File dir = new File(ScopeApp.sessions(), "delivery-" + System.nanoTime());
    assertTrue(dir.mkdir());
    String source = "mix:" + dir.getName();
    Activity a = null;
    try {
      prefs()
          .edit()
          .putBoolean("enabled", true)
          .putString("sealed", "offline-fixture")
          .putBoolean("wifi", false)
          .putBoolean("shortFilter", true)
          .putBoolean("directOnly", true)
          .putBoolean("remote", false)
          .putInt("seconds", 2)
          .putInt("parallel", 2)
          .commit();
      File shortFile = new File(dir, "short.wav"), exact = new File(dir, "exact.wav");
      for (File file : new File[] {shortFile, exact}) {
        try (WavFile wav = new WavFile(file, 8000, 1)) {
          wav.write(new byte[32000], file == exact ? 32000 : 31998);
        }
        db().add(
                source,
                file.getPath(),
                file.getName(),
                file.length(),
                file.lastModified(),
                1,
                true);
      }
      String hash;
      try (InputStream in = new FileInputStream(exact)) {
        hash = SpeakrApi.transfer(in, null, n -> {});
      }
      db().add(source, "local-fixture", "prior.wav", 1, 1, 1, false);
      db().change(
              "UPDATE files SET state='Uploaded',hash=?,remote=42 WHERE uri='local-fixture'", hash);
      SpeakrJobs.schedule();
      Thread.sleep(300);
      assertEquals(2L, db().value("SELECT count(*) FROM files WHERE state='Queued'"));
      a =
          getInstrumentation()
              .startActivitySync(
                  new Intent(ScopeApp.app, MainActivity.class)
                      .putExtra("screen", "speakr")
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      until("direct drain", () -> db().earliest() < 0);
      assertEquals(
          1L, db().value("SELECT count(*) FROM files WHERE state='Skipped' AND title='short.wav'"));
      assertEquals(
          1L, db().value("SELECT count(*) FROM files WHERE state='Duplicate' AND remote=42"));
      // A tap on a skipped item must bypass the same duration rule on the next worker.
      // An existing local hash receipt lets the fixture reach duplicate detection offline.
      String shortHash;
      try (InputStream in = new FileInputStream(shortFile)) {
        shortHash = SpeakrApi.transfer(in, null, n -> {});
      }
      db().change("UPDATE files SET hash=? WHERE uri='local-fixture'", shortHash);
      db().queue(db().list("Skipped", 1, 0).get(0), false);
      until(
          "individual bypass",
          () ->
              db().value(
                          "SELECT COUNT(*) FROM files WHERE title='short.wav' AND individual=1 AND"
                              + " state='Duplicate'")
                  == 1);
      db().change("UPDATE files SET hash=? WHERE uri='local-fixture'", hash);
      db().change(
              "UPDATE files SET individual=0,remote=0,hash='',state='Skipped' WHERE"
                  + " title='short.wav'");
      assertNull(ScopeApp.app.getSystemService(JobScheduler.class).getPendingJob(6102));
      assertNull(SpeakrTransferService.instance);
      ui(
          () -> {
            SpeakrJobs.reset();
            prefs().edit().putBoolean("directOnly", false).apply();
            db().change(
                    "UPDATE files SET state='Queued',notBefore=? WHERE title='short.wav'",
                    System.currentTimeMillis() + 3000);
            db().change("UPDATE files SET state='Queued' WHERE title='exact.wav'");
            SpeakrJobs.schedule();
          });
      until(
          "ready rows bypass backoff",
          () -> db().value("SELECT count(*) FROM files WHERE state='Duplicate'") == 1);
      until("retry wakes automatically", () -> db().earliest() < 0);
      until("service stops", () -> !SpeakrJobs.busy() && SpeakrTransferService.instance == null);
      // Hold the connection gate so the notification can be exercised without any network.
      java.lang.reflect.Field lock = SpeakrTransfer.class.getDeclaredField("authLock");
      lock.setAccessible(true);
      synchronized (lock.get(null)) {
        ui(
            () -> {
              prefs().edit().putBoolean("shortFilter", false).apply();
              db().change("DELETE FROM files WHERE uri='local-fixture'");
              db().change("UPDATE files SET state='Queued',notBefore=0 WHERE source=?", source);
              SpeakrJobs.schedule();
            });
        until("parallel workers", () -> SpeakrTransfer.active.size() == 2);
        until("foreground service", () -> SpeakrTransferService.instance != null);
        NotificationManager manager = ScopeApp.app.getSystemService(NotificationManager.class);
        until(
            "notification",
            () ->
                java.util.Arrays.stream(manager.getActiveNotifications())
                    .anyMatch(n -> n.getId() == 84));
        for (android.service.notification.StatusBarNotification n :
            manager.getActiveNotifications())
          if (n.getId() == 84) n.getNotification().actions[0].actionIntent.send();
        until("notification pause", () -> prefs().getBoolean("paused", false));
      }
      until(
          "paused workers released",
          () -> !SpeakrJobs.busy() && SpeakrTransferService.instance == null);
      assertEquals(2L, db().value("SELECT count(*) FROM files WHERE state='Queued'"));
    } finally {
      Activity current = a;
      ui(
          () -> {
            SpeakrJobs.reset();
            prefs().edit().clear().commit();
            if (current != null) current.finish();
          });
      db().change("DELETE FROM files WHERE source=?", source);
      for (File f : dir.listFiles()) f.delete();
      dir.delete();
    }
  }
}
