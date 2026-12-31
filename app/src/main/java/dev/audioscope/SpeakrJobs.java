package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;
import static dev.audioscope.SpeakrQueue.*;

import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.BatteryManager;
import java.io.*;
import java.util.concurrent.*;
import org.json.*;

/** JobScheduler persists constraints across restarts. A stopped work item stays queued. */
public final class SpeakrJobs extends JobService {
  private static final int SCAN = 6101, SEND = 6102, NOW = 6103;
  private static final ExecutorService serial = Executors.newSingleThreadExecutor();
  private static volatile Run current;
  static volatile String progress = "";
  static volatile int percent;
  static volatile long activeId;

  private static JobScheduler scheduler() {
    return ScopeApp.app.getSystemService(JobScheduler.class);
  }

  private static JobInfo.Builder job(int id) {
    return new JobInfo.Builder(id, new ComponentName(ScopeApp.app, SpeakrJobs.class))
        .setPersisted(true)
        .setRequiresCharging(prefs().getBoolean("charging", false));
  }

  static boolean allowed() {
    return ready() && !prefs().getBoolean("paused", false);
  }

  static synchronized void reset() {
    SpeakrScan.generation++;
    Run run = current;
    if (run != null) run.cancel();
    scheduler().cancel(SCAN);
    scheduler().cancel(SEND);
    scheduler().cancel(NOW);
    revision.incrementAndGet();
  }

  static synchronized void now() {
    if (allowed() && SpeakrScan.automatic() && scheduler().getPendingJob(NOW) == null)
      scheduler().schedule(job(NOW).setMinimumLatency(1).build());
  }

  static synchronized void schedule() {
    if (!allowed()) return;
    if (SpeakrScan.automatic() && scheduler().getPendingJob(SCAN) == null)
      scheduler().schedule(job(SCAN).setPeriodic(prefs().getInt("interval", 60) * 60000L).build());
    if (db().value("SELECT count(*) FROM files WHERE state='Queued'") == 0
        || scheduler().getPendingJob(SEND) != null) return;
    JobInfo.Builder b = job(SEND).setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
    if (prefs().getBoolean("wifi", true)) {
      b.setRequiredNetwork(
          new NetworkRequest.Builder()
              .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
              .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
              .build());
    } else b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    scheduler().schedule(b.build());
  }

  static String waiting(Network n) {
    if (!ready()) return "Connect in Settings";
    if (prefs().getBoolean("paused", false)) return "Paused";
    if (prefs().getBoolean("charging", false)
        && !ScopeApp.app.getSystemService(BatteryManager.class).isCharging())
      return "Waiting for charging";
    NetworkCapabilities caps =
        ScopeApp.app.getSystemService(ConnectivityManager.class).getNetworkCapabilities(n);
    if (prefs().getBoolean("wifi", true)
        && (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)))
      return "Waiting for Wi-Fi";
    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
      return "Waiting for network";
    return "";
  }

  static void cancelMissing() {
    Run run = current;
    if (run != null && activeId > 0 && !db().queued(activeId) && run.api != null) run.api.cancel();
  }

  private final ConcurrentHashMap<Integer, Run> jobs = new ConcurrentHashMap<>();

  public boolean onStartJob(JobParameters params) {
    if (!allowed()) return false;
    Run run = new Run(params);
    jobs.put(params.getJobId(), run);
    serial.execute(run);
    return true;
  }

  public boolean onStopJob(JobParameters params) {
    Run r = jobs.remove(params.getJobId());
    if (r != null) r.cancel();
    return allowed() && params.getJobId() == SEND;
  }

  final class Run implements Runnable {
    final int ticket = SpeakrScan.generation;
    final JobParameters params;
    final Network network;
    volatile SpeakrApi api;
    volatile boolean stopped;
    long checked;

    Run(JobParameters p) {
      params = p;
      network = p.getNetwork();
    }

    void cancel() {
      stopped = true;
      if (api != null) api.cancel();
      if (params.getJobId() != SEND) SpeakrScan.generation++;
    }

    public void run() {
      boolean retry = false;
      current = this;
      try {
        if (stopped || !allowed() || ticket != SpeakrScan.generation) return;
        if (params.getJobId() != SEND) {
          new SpeakrScan(true)
              .run(prefs().getBoolean("calls", false), prefs().getBoolean("folders", false));
        } else retry = upload();
      } catch (Exception e) {
        retry = true;
      } finally {
        current = null;
        activeId = 0;
        progress = "";
        revision.incrementAndGet();
        boolean again = retry;
        ScopeApp.MAIN.post(
            () -> {
              if (jobs.remove(params.getJobId(), this)) {
                if (params.getJobId() != SEND && !stopped) schedule();
                jobFinished(params, again && !stopped && allowed());
                if (!again && !stopped) ScopeApp.MAIN.postDelayed(SpeakrJobs::schedule, 1200);
              }
            });
      }
    }

    void check(Item item, long total, String phase) throws IOException {
      if (ticket != SpeakrScan.generation || stopped || api != null && api.stopped)
        throw new InterruptedIOException();
      long now = android.os.SystemClock.elapsedRealtime();
      if (total == 0 || now - checked > 400) {
        checked = now;
        if (!allowed() || !waiting(network).isEmpty() || !db().queued(item.id))
          throw new InterruptedIOException();
        percent = (int) Math.min(100, total * 100 / Math.max(1, item.size));
        progress = phase + " · " + Math.min(100, total * 100 / Math.max(1, item.size)) + "%";
      }
      if (total > item.size) throw new SpeakrApi.Problem("File grew. Scan again.", false);
    }

    boolean upload() throws Exception {
      if (!waiting(network).isEmpty()) return true;
      boolean verified = false;
      while (!stopped && allowed()) {
        Item item = db().next();
        if (item == null) return false;
        activeId = item.id;
        revision.incrementAndGet();
        try {
          if (api == null) {
            try {
              api = new SpeakrApi(load(), network);
            } catch (Exception e) {
              throw new SpeakrApi.Problem("Reconnect your account in Settings.", false);
            }
          }
          check(item, 0, "Connecting");
          if (!verified) {
            if (!api.verify().equals(prefs().getString("account", "")))
              throw new SpeakrApi.Problem("Server account changed. Reconnect in Settings.", false);
            verified = true;
          }
          String hash;
          try (InputStream in = item.open()) {
            long[] length = {0};
            hash =
                SpeakrApi.transfer(
                    in,
                    null,
                    n -> {
                      length[0] = n;
                      check(item, n, "Checking");
                    });
            if (length[0] != item.size)
              throw new SpeakrApi.Problem("File size changed. Scan again.", false);
          }
          check(item, 0, "Checking duplicates");
          if (item.force.isEmpty()) {
            long existing =
                db().value(
                        "SELECT COALESCE(MAX(remote),0) FROM files WHERE hash=? AND remote>0 AND"
                            + " state IN ('Uploaded','Duplicate')",
                        hash);
            if (existing == 0 && prefs().getBoolean("remote", true)) {
              existing = api.find(hash, "audioscope");
              if (existing == 0 && item.ext().equals("wav") && prefs().getBoolean("zoom", true))
                existing = api.find(hash, "zoom-recorder");
            }
            if (existing > 0) {
              db().finish(item, hash, existing, true);
              continue;
            }
          }
          check(item, 0, "Uploading");
          JSONObject receipt = api.send(item, hash, n -> check(item, n, "Uploading"));
          db().finish(
                  item,
                  hash,
                  receipt.getLong("id"),
                  receipt.optBoolean("duplicate_replay")
                      || receipt.optBoolean("idempotent_replay"));
        } catch (Exception e) {
          if (ticket != SpeakrScan.generation || stopped || !allowed()) return false;
          if (!db().queued(item.id)) {
            api = null;
            verified = false;
            continue;
          }
          if (!waiting(network).isEmpty()) return true;
          boolean retry = e instanceof IOException;
          String msg = "Connection interrupted";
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
            msg = "Unexpected Speakr API response.";
            retry = false;
          }
          boolean again = retry && item.tries < 3;
          db().change(
                  "UPDATE files SET state=?,message=?,tries=tries+1 WHERE id=? AND state='Queued'",
                  again ? "Queued" : "Failed",
                  msg + (again ? " · retry " + (item.tries + 1) + "/3" : ""),
                  item.id);
          if (again) return true;
          if (!verified) {
            db().change("UPDATE files SET state='Failed',message=? WHERE state='Queued'", msg);
            return false;
          }
        } finally {
          activeId = 0;
          progress = "";
        }
      }
      return false;
    }
  }
}
