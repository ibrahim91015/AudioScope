package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;
import static dev.audioscope.SpeakrQueue.*;
import static dev.audioscope.SpeakrTransfer.active;

import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.*;
import java.util.*;
import java.util.concurrent.*;

/** A pending OS job is a wake-up request, never ownership of the queue. */
public final class SpeakrJobs extends JobService {
  private static final int SCAN = 6101, SEND = 6102, NOW = 6103;
  static final ExecutorService scans = Executors.newSingleThreadExecutor();
  private static final Handler main = ScopeApp.MAIN;
  private static final Runnable pump = SpeakrJobs::dispatch;
  private static final Map<Integer, JobParameters> running = new HashMap<>();
  private static SpeakrJobs service;
  private static volatile int screens;
  private static SpeakrScan currentScan;
  private static long sendDeadline = Long.MAX_VALUE;
  private static long lastReport;
  private static volatile String status = "Ready";
  private static boolean schedulingError;

  static boolean directOnly() {
    return prefs().getBoolean("directOnly", false);
  }

  static boolean allowed() {
    return ready() && !prefs().getBoolean("paused", false);
  }

  static boolean busy() {
    return !active.isEmpty();
  }

  static boolean visible() {
    return screens > 0;
  }

  static boolean charging() {
    return !prefs().getBoolean("charging", false)
        || ScopeApp.app.getSystemService(BatteryManager.class).isCharging();
  }

  static void visible(boolean on) {
    screens = Math.max(0, screens + (on ? 1 : -1));
    if (!ready()) return;
    if (!visible() && directOnly()) {
      cancelScan();
      SpeakrScan.generation++;
      SpeakrMaintenance.cancel();
      SpeakrTransfer.reset();
    }
    schedule();
  }

  private static JobScheduler scheduler() {
    return ScopeApp.app.getSystemService(JobScheduler.class);
  }

  private static JobInfo.Builder job(int id) {
    return new JobInfo.Builder(id, new ComponentName(ScopeApp.app, SpeakrJobs.class))
        .setPersisted(true)
        .setRequiresCharging(prefs().getBoolean("charging", false));
  }

  static void reset() {
    SpeakrScan.generation++;
    SpeakrMaintenance.cancel();
    SpeakrTransfer.reset();
    main.removeCallbacks(pump);
    cancelScan();
    status = "Ready";

    sendDeadline = Long.MAX_VALUE;
    running.clear();
    for (int id : new int[] {SCAN, SEND, NOW}) scheduler().cancel(id);
    SpeakrTransferService.finish();
    revision.incrementAndGet();
  }

  static void schedule() {
    if (!ready()) return;
    main.removeCallbacks(pump);
    main.post(pump);
  }

  private static void enqueue(JobInfo.Builder b) {
    try {
      schedulingError = scheduler().schedule(b.build()) != JobScheduler.RESULT_SUCCESS;
    } catch (RuntimeException refused) {
      schedulingError = true;
    }
  }

  static void now() {
    if (!allowed() || !SpeakrScan.automatic()) return;
    if (visible() && charging()) startScan(null);
    else if (!directOnly() && scheduler().getPendingJob(NOW) == null)
      enqueue(job(NOW).setMinimumLatency(1));
    else if (directOnly()) prefs().edit().remove("automaticTime").apply();
    schedule();
  }

  private static void cancelScan() {
    if (currentScan != null) currentScan.cancelled = true;
    currentScan = null;
  }

  private static void startScan(JobParameters owner) {
    if (currentScan != null) {
      if (owner != null) finishJob(owner, false);
      return;
    }
    SpeakrScan scan = new SpeakrScan(true);
    currentScan = scan;
    scans.execute(
        () -> {
          boolean retry = false;
          try {
            if (scan.valid() && charging()) {
              scan.run(prefs().getBoolean("calls", false), prefs().getBoolean("folders", false));
              if (scan.valid())
                prefs().edit().putLong("automaticTime", System.currentTimeMillis()).apply();
            }
          } catch (RuntimeException e) {
            retry = true;
          } finally {
            boolean again = retry;
            main.post(
                () -> {
                  if (currentScan == scan) currentScan = null;
                  if (owner != null) finishJob(owner, again);
                  schedule();
                });
          }
        });
  }

  private static void arm(long due) {
    if (directOnly()) return;
    if (SpeakrScan.automatic() && scheduler().getPendingJob(SCAN) == null)
      enqueue(job(SCAN).setPeriodic(prefs().getInt("interval", 60) * 60000L));
    if (running.containsKey(SEND)) return;
    JobInfo pending = scheduler().getPendingJob(SEND);
    if (due < 0) {
      if (pending != null) scheduler().cancel(SEND);
      sendDeadline = Long.MAX_VALUE;
      return;
    }
    long now = System.currentTimeMillis();
    if (pending != null && (sendDeadline <= now || sendDeadline <= due)) return;
    JobInfo.Builder b = job(SEND).setBackoffCriteria(15000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
    if (due > now) b.setMinimumLatency(due - now);
    if (prefs().getBoolean("wifi", true)) {
      b.setRequiredNetwork(
          new NetworkRequest.Builder()
              .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
              .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
              .build());
    } else b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    enqueue(b);
    sendDeadline = due;
  }

  static String waiting(Network n) {
    if (!ready()) return "Connect in Settings";
    if (prefs().getBoolean("paused", false)) return "Paused";
    if (!charging()) return "Waiting for charging";
    NetworkCapabilities caps =
        n == null
            ? null
            : ScopeApp.app.getSystemService(ConnectivityManager.class).getNetworkCapabilities(n);
    if (prefs().getBoolean("wifi", true)
        && (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)))
      return "Waiting for Wi-Fi";
    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
      return "Waiting for network";
    return "";
  }

  static void cancelMissing() {
    for (SpeakrTransfer t : active.values()) if (!db().queued(t.item.id)) t.cancel();
    schedule();
  }

  static int percent() {
    long weighted = 0, total = 0;
    for (SpeakrTransfer t : active.values()) {
      if (active.size() == 1) return t.percent;
      if (t.sending && t.percent >= 0) {
        total += t.item.size;
        weighted += t.item.size * t.percent;
      }
    }
    return total == 0 ? -1 : (int) (weighted / total);
  }

  static String description() {
    if (!allowed()) return "Paused";
    if (!busy()) return status;
    int finalizing = 0, sending = 0;
    for (SpeakrTransfer t : active.values()) {
      if (active.size() == 1) return t.description();
      if (t.finishingSince != 0) finalizing++;
      else if (t.sending) sending++;
    }
    return active.size() + " active · " + sending + " sending · " + finalizing + " finishing";
  }

  static String notificationDetail() {
    StringJoiner detail = new StringJoiner("\n");
    if (active.size() > 1) for (SpeakrTransfer t : active.values()) detail.add(t.description());
    return detail.toString();
  }

  private static void dispatch() {
    main.removeCallbacks(pump);
    if (!allowed()) {
      SpeakrTransferService.finish();
      return;
    }
    boolean direct = directOnly();
    long now = System.currentTimeMillis();
    if (visible()
        && charging()
        && SpeakrScan.automatic()
        && currentScan == null
        && now - prefs().getLong("automaticTime", 0) >= prefs().getInt("interval", 60) * 60000L)
      startScan(null);
    JobParameters job = running.get(SEND);
    Network n = job == null ? null : job.getNetwork();
    if (n == null || !waiting(n).isEmpty())
      n = ScopeApp.app.getSystemService(ConnectivityManager.class).getActiveNetwork();
    long due = db().earliest();
    String block = waiting(n);
    boolean host = visible() || !direct && (job != null || SpeakrTransferService.instance != null);
    for (SpeakrTransfer t : active.values()) {
      if (!host
          || !waiting(t.network).isEmpty()
          || SystemClock.elapsedRealtime() - t.activity > 125000) t.cancel();
    }
    if (due >= 0 && due <= now && block.isEmpty() && host) {
      int limit = Math.max(1, Math.min(4, prefs().getInt("parallel", 2)));
      // Waiting for assembly does not consume an upload slot. Keep polling bounded.
      int readers = 0;
      for (SpeakrTransfer t : active.values()) if (t.finishingSince == 0) readers++;
      if (readers < limit && active.size() < 8) {
        for (Item item : db().available(now, limit + active.size())) {
          if (readers >= limit || active.size() >= 8) break;
          if (active.containsKey(item.id)) continue;
          SpeakrTransfer.start(item, n);
          readers++;
        }
      }
    }
    if (busy() && !direct && host) {
      if (visible()) SpeakrTransferService.begin();
      if (SystemClock.elapsedRealtime() - lastReport >= 1000 || lastReport == 0) {
        lastReport = SystemClock.elapsedRealtime();
        long left = db().value("SELECT COUNT(*) FROM files WHERE state='Queued'");
        SpeakrTransferService.report(description() + " · " + left + " left", percent());
      }
    } else if (!busy()) {
      lastReport = 0;
      SpeakrTransferService.finish();
      if (job != null) {
        boolean again = due >= 0;
        finishJob(job, again);
        if (again) sendDeadline = due > now ? due : 0;
      }
    }
    arm(due);
    status =
        due < 0
            ? "Ready"
            : !block.isEmpty()
                ? block
                : due > now
                    ? "Retry in " + ((due - now + 999) / 1000) + " s"
                    : schedulingError && !host
                        ? "Background scheduling unavailable · open AudioScope"
                        : host ? "Starting uploads…" : "Waiting for Android";
    if (visible() || busy()) main.postDelayed(pump, busy() ? 1000 : due >= 0 ? 2500 : 15000);
  }

  private static void finishJob(JobParameters p, boolean retry) {
    if (running.remove(p.getJobId(), p) && service != null)
      service.jobFinished(p, retry && allowed() && !directOnly());
  }

  @Override
  public boolean onStartJob(JobParameters p) {
    if (!allowed() || directOnly()) return false;
    service = this;
    running.put(p.getJobId(), p);
    if (p.getJobId() != SEND)
      main.post(
          () -> {
            if (running.get(p.getJobId()) == p) startScan(p);
          });
    else schedule();
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters p) {
    // Android can deliver a different parcel instance when stopping the same job.
    if (running.remove(p.getJobId()) != null && p.getJobId() != SEND) cancelScan();
    schedule();
    return allowed() && !directOnly() && p.getJobId() != SCAN;
  }

  @Override
  public void onDestroy() {
    if (service == this) {
      service = null;
      running.clear();
      schedule();
    }
    super.onDestroy();
  }
}
