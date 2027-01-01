package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;

/** Started only from visible AudioScope. Scheduled work uses a JobService instead. */
public final class SpeakrTransferService extends Service {
  static final int ID = 84;
  static volatile SpeakrTransferService instance;
  static long attempted;
  private PowerManager.WakeLock wake;
  private static long lastUpdate;
  private static boolean showing;

  public static final class Pause extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
      if (!ready()) return;
      prefs().edit().putBoolean("paused", true).apply();
      SpeakrJobs.reset();
    }
  }

  static Notification notification(String message, int percent) {
    Context c = ScopeApp.app;
    NotificationManager nm = c.getSystemService(NotificationManager.class);
    if (nm.getNotificationChannel("speakr") == null)
      nm.createNotificationChannel(
          new NotificationChannel("speakr", "Speakr uploads", NotificationManager.IMPORTANCE_LOW));
    PendingIntent pause =
        PendingIntent.getBroadcast(
            c,
            ID,
            new Intent(c, Pause.class),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    String details = SpeakrJobs.notificationDetail();
    return new Notification.Builder(c, "speakr")
        .setStyle(
            new Notification.BigTextStyle()
                .bigText(details.isEmpty() ? message : message + "\n" + details))
        .setSmallIcon(R.drawable.ic_speakr)
        .setContentTitle("AudioScope · Speakr")
        .setContentText(message)
        .setContentIntent(Notices.open(c, "speakr", null, null, ID))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        .setProgress(100, Math.max(0, percent), percent < 0)
        .addAction(new Notification.Action.Builder(null, "Pause", pause).build())
        .build();
  }

  static void begin() {
    long now = SystemClock.elapsedRealtime();
    if (instance != null || attempted > 0 && now - attempted < 10000) return;
    attempted = now;
    try {
      ScopeApp.app.startForegroundService(new Intent(ScopeApp.app, SpeakrTransferService.class));
    } catch (RuntimeException denied) {
      /* Visible uploads can continue without the service. */
    }
  }

  static void report(String message, int percent) {
    long now = SystemClock.elapsedRealtime();
    if (showing && now - lastUpdate < 1000) return;
    lastUpdate = now;
    try {
      ScopeApp.app
          .getSystemService(NotificationManager.class)
          .notify(ID, notification(message, percent));
      showing = true;
    } catch (SecurityException ignored) {
    }
  }

  static void finish() {
    if (instance != null) {
      SpeakrTransferService service = instance;
      instance = null;
      service.stopForeground(STOP_FOREGROUND_REMOVE);
      service.stopSelf();
      attempted = 0;
    }
    if (showing) ScopeApp.app.getSystemService(NotificationManager.class).cancel(ID);
    showing = false;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int id) {
    try {
      startForeground(
          ID,
          notification("Preparing uploads…", -1),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    } catch (RuntimeException denied) {
      stopSelf();
      return START_NOT_STICKY;
    }
    instance = this;
    showing = true;
    if (!SpeakrJobs.allowed() || SpeakrJobs.directOnly() || !SpeakrJobs.busy()) {
      finish();
      return START_NOT_STICKY;
    }
    if (wake == null) {
      wake =
          getSystemService(PowerManager.class)
              .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioScope:speakr");
      wake.acquire(30 * 60 * 1000L);
    }
    SpeakrJobs.schedule();
    return START_NOT_STICKY;
  }

  @Override
  public void onTimeout(int startId, int type) {
    finish();
    stopSelf();
    SpeakrJobs.schedule();
  }

  @Override
  public void onDestroy() {
    if (instance == this) instance = null;
    if (wake != null && wake.isHeld()) wake.release();
    super.onDestroy();
    SpeakrJobs.schedule();
  }

  public IBinder onBind(Intent i) {
    return null;
  }
}
