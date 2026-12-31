package dev.audioscope;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public class CaptureService extends Service {
  public static volatile CaptureService instance;
  public static final Map<String, Track> tracks = new ConcurrentHashMap<>();
  public static final Set<String> startingSources = ConcurrentHashMap.newKeySet();
  private static final List<Track> allTracks = new CopyOnWriteArrayList<>();
  public static volatile boolean paused, stopping, recordAllRequested;

  public static boolean allRecording(java.util.Collection<String> ids) {
    java.util.Set<String> recording = new java.util.HashSet<>();
    for (Track t : tracks.values()) if (t.running && t.frames > 0) recording.add(t.source.id);
    return CaptureSelection.all(recordAllRequested, active(), paused, ids, recording);
  }

  public static volatile long startedNs, pausedNs, pauseAt;
  public static volatile File session;
  public static volatile String sessionName = "Ready to capture";
  public static volatile String exportStatus = "";

  static boolean hasWriter(File folder) {
    for (Track track : allTracks)
      if (folder.equals(track.folder) && track.done.getCount() != 0) return true;
    return false;
  }

  static volatile File lastSaved;

  static void forget(File folder) {
    if (!folder.equals(lastSaved)) return;
    lastSaved = null;
    exportStatus = "";
    if (session != null || stopping) return;
    sessionName = "Ready to capture";
    tracks.clear();
    allTracks.clear();
    CaptureService service = instance;
    if (service != null) {
      service.callIdentity = new JSONObject();
      service.label = "Recording";
      service.captureWallStart = 0;
      while (service.markers.length() > 0) service.markers.remove(0);
    }
  }

  public static volatile boolean armed;
  private boolean automatic, autoStarting;
  private int phoneState;
  private final CallStateMachine callLogic = new CallStateMachine();
  private android.telephony.TelephonyCallback phoneCallback;
  private String label = "Recording";
  private MediaProjection projection;
  private PowerManager.WakeLock lock;
  private final Handler timer = new Handler(Looper.getMainLooper());
  private final JSONArray markers = new JSONArray();
  private int fallbackStage;
  private JSONObject exportSettings;
  private JSONObject callIdentity = new JSONObject();
  private long captureWallStart;
  private boolean automaticLabel;
  private boolean carrierCapture;
  private final BroadcastReceiver screenEvents =
      new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
          ScopeApp.sessionLog(
              session,
              "INFO",
              "Screen "
                  + (Intent.ACTION_SCREEN_OFF.equals(i.getAction()) ? "off" : "on")
                  + " · recording="
                  + active()
                  + " · helper="
                  + (ScopeApp.bridge != null));
        }
      };

  private boolean carrierCall() {
    int voice = 0;
    try {
      if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
          == android.content.pm.PackageManager.PERMISSION_GRANTED)
        voice = getSystemService(android.telephony.TelephonyManager.class).getVoiceNetworkType();
    } catch (Exception ignored) {
    }
    return CallCapturePlan.carrier(
        getSystemService(AudioManager.class).getMode(), phoneState, voice);
  }

  public static boolean preparingAuto() {
    return instance != null && instance.autoStarting;
  }

  public static boolean active() {
    return instance != null && session != null && !stopping;
  }

  public IBinder onBind(Intent i) {
    return null;
  }

  public void onCreate() {
    super.onCreate();
    instance = this;
    Notices.channels(this);
    IntentFilter screens = new IntentFilter(Intent.ACTION_SCREEN_OFF);
    screens.addAction(Intent.ACTION_SCREEN_ON);
    registerReceiver(screenEvents, screens, Context.RECEIVER_NOT_EXPORTED);
  }

  public int onStartCommand(Intent intent, int flags, int id) {
    if (intent == null) {
      stopSelf();
      return START_NOT_STICKY;
    }
    String action = intent.getAction();
    if ("ARM_AUTO".equals(action)) {
      armed = true;
      ScopeApp.prefs().edit().putBoolean("autoCalls", true).apply();
      startForeground(42, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      registerPhone();
      timer.removeCallbacks(autoPoll);
      timer.post(autoPoll);
      ScopeApp.IO.execute(
          () -> {
            try {
              if (ScopeApp.bridge != null)
                ScopeApp.bridge.arm(
                    "voice_playback",
                    ScopeApp.prefs().getInt("rate", 48000),
                    ScopeApp.prefs().getInt("channels", 1),
                    ScopeApp.prefs().getInt("uidFilter", -1));
            } catch (Exception e) {
              ScopeApp.log("WARN", "Auto-call prearm: " + e);
            }
          });
      Notices.event(
          "Automatic call recording armed",
          "AudioScope watches phone and communication audio state. Wi-Fi calls include VoIP"
              + " playback plus microphone; verify the live signal on your phone.",
          "record");
      return START_NOT_STICKY;
    }
    if ("DISARM_AUTO".equals(action)) {
      armed = false;
      ScopeApp.prefs().edit().putBoolean("autoCalls", false).apply();
      timer.removeCallbacks(autoPoll);
      unregisterPhone();
      if (!active()) {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
      }
      Notices.event(
          "Automatic call recording disarmed",
          "Calls will record only when you press Record.",
          "record");
      return START_NOT_STICKY;
    }
    if ("STOP".equals(action)) {
      stopSession();
      return START_NOT_STICKY;
    }
    if ("PAUSE".equals(action)) {
      togglePause();
      return START_NOT_STICKY;
    }
    if ("MARK".equals(action)) {
      mark("Notification bookmark");
      return START_NOT_STICKY;
    }
    if (session != null || stopping) return START_NOT_STICKY;
    String[] selected = intent.getStringArrayExtra("sources");
    if (selected == null || selected.length == 0) {
      Notices.sessionError(
          session,
          "No sources selected",
          "Choose at least one source with a live signal before recording.",
          "sources");
      if (!armed) stopSelf();
      return START_NOT_STICKY;
    }
    try {
      for (String source : selected) Source.get(source);
      boolean project = intent.hasExtra("projection");
      int type =
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
              | (project ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0);
      startForeground(42, notification(), type);
      if (project) {
        Intent data = intent.getParcelableExtra("projection");
        projection =
            getSystemService(MediaProjectionManager.class)
                .getMediaProjection(Activity.RESULT_OK, data);
        projection.registerCallback(
            new MediaProjection.Callback() {
              public void onStop() {
                ScopeApp.sessionLog(session, "WARN", "Android revoked playback-capture consent");
                for (Track t : tracks.values()) if (t.publicPlayback) t.stop();
              }
            },
            timer);
      }
      tracks.clear();
      allTracks.clear();
      while (markers.length() > 0) markers.remove(0);
      markers.put(new JSONObject().put("event", "session_start").put("atMs", 0));
      paused = false;
      stopping = false;
      pausedNs = 0;
      fallbackStage = 0;
      startedNs = System.nanoTime();
      automatic = intent.getBooleanExtra("automatic", false);
      carrierCapture = intent.getBooleanExtra("carrier", false);
      recordAllRequested = intent.getBooleanExtra("recordAll", false);
      label = intent.getStringExtra("label");
      if (label == null || label.isBlank()) label = automatic ? "Call" : "Recording";
      automaticLabel =
          intent.getBooleanExtra("autoLabel", label.equals("Call") || label.equals("Recording"));
      captureWallStart = System.currentTimeMillis();
      registerPhone();
      callIdentity = CallContext.snapshot();
      if (automaticLabel && callIdentity.length() > 0) label = CallContext.label(callIdentity);
      exportSettings = new JSONObject();
      for (String key :
          new String[] {
            "routeLeft",
            "routeRight",
            "stereo",
            "mix",
            "normalizeMix",
            "mka",
            "codec",
            "bitrate",
            "publicFiles",
            "publicMetadata"
          }) {
        Object value = ScopeApp.prefs().getAll().get(key);
        if (value != null) exportSettings.put(key, value);
      }
      exportSettings.put("mix", ScopeApp.prefs().getBoolean("mix", true));
      exportSettings.put("normalizeMix", ScopeApp.prefs().getBoolean("normalizeMix", true));
      exportSettings.put(
          "callKind", carrierCapture ? "carrier" : automatic ? "wifi_or_voip" : "manual");
      exportSettings.put("saveTree", ScopeApp.prefs().getString("saveTree", ""));
      exportSettings.put("saveFolderName", StorageFolders.label());
      sessionName = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(new Date());
      session = new File(ScopeApp.sessions(), sessionName);
      if (!session.mkdirs()) throw new IOException("Cannot create session directory");
      if (ScopeApp.prefs().getBoolean("wakelock", true)) {
        lock =
            getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioScope:capture");
        lock.acquire(12 * 60 * 60 * 1000L);
      }
      writeManifest(false);
      for (String s : new LinkedHashSet<>(Arrays.asList(selected))) startTrack(s);
      ScopeApp.sessionLog(session, "INFO", "Session started: " + sessionName);
      Notices.sessionEvent(
          session,
          automatic ? "Call capture started" : "Capture started",
          selected.length + " routes requested. Check the live waveforms to confirm audio.",
          "record");
      timer.post(tick);
    } catch (Throwable e) {
      ScopeApp.sessionLog(session, "ERROR", "Session startup: " + ShellBridge.root(e));
      Notices.sessionError(
          session,
          "Recording could not start",
          CaptureProblem.of(ShellBridge.root(e)).details(ShellBridge.root(e)),
          "sources");
      stopSession();
    }
    return START_NOT_STICKY;
  }

  private final Runnable tick =
      new Runnable() {
        public void run() {
          if (!active()) return;
          try {
            writeManifest(false);
            getSystemService(NotificationManager.class).notify(42, notification());
            fallback();
            boolean data = allTracks.stream().anyMatch(t -> t.frames > 0);
            boolean pending = allTracks.stream().anyMatch(t -> t.running || t.done.getCount() != 0);
            if (!data && (!pending || elapsedMs() > 8000)) {
              Notices.sessionError(
                  session,
                  "No audio recording started",
                  "None of the requested routes produced PCM. No empty session will be kept. Open"
                      + " Sources and tap a failed route for its repair steps; reconnect the helper"
                      + " if needed.",
                  "sources");
              stopSession();
              return;
            }
            if (data && !pending) {
              Notices.sessionError(
                  session,
                  "All recording sources stopped",
                  "The captured audio is being saved. Open Sources to inspect errors before"
                      + " starting another session.",
                  "sources");
              stopSession();
              return;
            }
            long max = ScopeApp.prefs().getInt("maxMinutes", 0);
            if (max > 0 && elapsedMs() > max * 60000L) {
              Notices.sessionEvent(
                  session,
                  "Recording limit reached",
                  "The configured session duration was reached. AudioScope is saving the audio.",
                  "library");
              stopSession();
              return;
            }
            if (ScopeApp.app.getExternalFilesDir(null).getUsableSpace() < 100 * 1024 * 1024L) {
              Notices.sessionError(
                  session,
                  "Low storage · saving recording",
                  "Less than 100 MiB remains. Free storage before recording again.",
                  "settings");
              stopSession();
              return;
            }
          } catch (Throwable e) {
            ScopeApp.sessionLog(session, "WARN", "Checkpoint: " + e);
          }
          timer.postDelayed(this, 1000);
        }
      };

  private void fallback() {
    if (automatic && carrierCapture && ScopeApp.bridge != null && !paused && fallbackStage == 0) {
      Track u = tracks.get("uplink"), d = tracks.get("downlink");
      boolean audible = u != null && u.everAudible || d != null && d.everAudible;
      boolean dead = (u == null || !u.running) && (d == null || !d.running);
      if (!audible && (dead || elapsedMs() >= 5000)) {
        fallbackStage = 2;
        startTrack("voice_playback");
        startTrack("communication_input");
        Notices.sessionEvent(
            session,
            "Carrier tracks quiet · checking Wi-Fi call routes",
            "Separate carrier tracks are retained. VoIP playback and Communication mic are added"
                + " because Wi-Fi telephony may not expose its transport.",
            "sources");
      }
      return;
    }
    if (!ScopeApp.prefs().getBoolean("fallback", false) || ScopeApp.bridge == null || paused)
      return;
    int seconds = ScopeApp.prefs().getInt("silenceSeconds", 5);
    if (elapsedMs() < (seconds + fallbackStage * seconds) * 1000L) return;
    Track call = tracks.get("voice_call");
    if (call == null || call.everAudible) return;
    if (fallbackStage == 0) {
      fallbackStage = 1;
      ScopeApp.sessionLog(
          session,
          "WARN",
          "VOICE_CALL has no measured signal; trying uplink + downlink alongside it");
      startTrack("uplink");
      startTrack("downlink");
    } else if (fallbackStage == 1) {
      Track u = tracks.get("uplink"), d = tracks.get("downlink");
      if (u != null && u.everAudible && d != null && d.everAudible) return;
      fallbackStage = 2;
      ScopeApp.sessionLog(
          session, "WARN", "Trying communication playback + mic; existing tracks retained");
      startTrack("voice_playback");
      startTrack("communication_input");
    }
  }

  public synchronized void startTrack(String id) {
    if (session == null || stopping) return;
    Track previous = tracks.get(id);
    if (previous != null && (previous.running || previous.done.getCount() != 0)) return;
    Source source = Source.get(id);
    startingSources.add(id);
    try {
      ScopeApp.monitor.pauseConflicts(source);
      Track t = new Track(source, session);
      tracks.put(id, t);
      allTracks.add(t);
      ScopeApp.IO.execute(t::run);
    } finally {
      startingSources.remove(id);
    }
  }

  public static long elapsedMs() {
    if (startedNs == 0) return 0;
    return Math.max(
        0,
        (System.nanoTime() - startedNs - pausedNs - (paused ? System.nanoTime() - pauseAt : 0))
            / 1000000);
  }

  public void togglePause() {
    if (!active()) return;
    if (paused) {
      pausedNs += System.nanoTime() - pauseAt;
      paused = false;
    } else {
      pauseAt = System.nanoTime();
      paused = true;
    }
    final boolean targetPause = paused;
    ScopeApp.IO.execute(
        () -> {
          ICaptureBridge b = ScopeApp.bridge;
          if (b != null)
            try {
              b.pauseSaved(targetPause);
            } catch (Exception e) {
              ScopeApp.sessionLog(session, "WARN", "Helper pause: " + ShellBridge.root(e));
            }
        });
    ScopeApp.sessionLog(
        session,
        "INFO",
        paused ? "Session paused; capture drained, audio discarded" : "Session resumed");
    Notices.sessionEvent(
        session,
        paused ? "Recording paused" : "Recording resumed",
        paused
            ? "Audio during the pause is discarded. Use Resume in the recording notification to"
                + " continue."
            : "Audio is being saved again.",
        "record");
    getSystemService(NotificationManager.class).notify(42, notification());
  }

  public synchronized void mark(String title) {
    if (!active()) return;
    try {
      markers.put(new JSONObject().put("atMs", elapsedMs()).put("label", title));
      ScopeApp.sessionLog(session, "INFO", "Bookmark: " + title);
      Notices.sessionEvent(
          session, "Bookmark added", title + " at " + formatTime(elapsedMs()), "record");
    } catch (Exception ignored) {
    }
  }

  private Notification notification() {
    PendingIntent open = Notices.open(this, "record", null, null, 42);
    boolean idle = session == null;
    String title =
        idle
            ? (armed ? "Auto call recording armed" : "Preparing capture")
            : stopping
                ? "Saving recording…"
                : paused ? "AudioScope · paused" : "AudioScope · recording";
    String detail =
        idle
            ? "Waiting for a phone or app call. Tap to open controls."
            : tracks.values().stream().filter(t -> t.running && t.frames > 0).count()
                + " sources receiving audio · "
                + formatTime(elapsedMs());
    StringBuilder status = new StringBuilder(detail);
    if (!idle)
      for (Track t : tracks.values())
        status
            .append("\n")
            .append(t.source.title)
            .append(": ")
            .append(t.error.isEmpty() ? t.state : CaptureProblem.of(t.error).title);
    Notification.Builder b =
        new Notification.Builder(this, "capture")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(new Notification.BigTextStyle().bigText(status))
            .setContentIntent(open)
            .setOngoing(true)
            .setGroup("audioscope.active.capture")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true);
    if (idle) {
      if (armed)
        b.addAction(
            new Notification.Action.Builder(null, "Disarm auto", action("DISARM_AUTO", 4)).build());
      return b.build();
    }
    b.addAction(
        new Notification.Action.Builder(null, paused ? "Resume" : "Pause", action("PAUSE", 1))
            .build());
    b.addAction(new Notification.Action.Builder(null, "Bookmark", action("MARK", 2)).build());
    b.addAction(new Notification.Action.Builder(null, "Stop", action("STOP", 3)).build());
    return b.build();
  }

  private PendingIntent action(String a, int id) {
    return PendingIntent.getService(
        this,
        id,
        new Intent(this, CaptureService.class).setAction(a),
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  public static String formatTime(long ms) {
    long s = ms / 1000;
    return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
  }

  public synchronized void stopSession() {
    if (stopping || session == null) {
      if (!armed && session == null) {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
      }
      return;
    }
    stopping = true;
    Notices.clear("recording");
    Notices.clear("monitoring");
    if (inCall()) callLogic.suppress();
    timer.removeCallbacks(tick);
    getSystemService(NotificationManager.class).notify(42, notification());
    ScopeApp.IO.execute(
        () -> {
          File finished = session;
          for (Track t : allTracks) t.stop();
          for (Track t : allTracks)
            try {
              t.done.await(6, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
          try {
            callIdentity =
                CallContext.enrich(callIdentity, captureWallStart, System.currentTimeMillis());
            if ("Phone".equals(callIdentity.optString("app"))
                && callIdentity.optString("number").isEmpty()
                && CallContext.phoneState == 0
                && CallContext.allowed(android.Manifest.permission.READ_CALL_LOG)) {
              for (int attempt = 0;
                  attempt < 3 && callIdentity.optString("number").isEmpty();
                  attempt++) {
                Thread.sleep(350);
                callIdentity =
                    CallContext.enrich(callIdentity, captureWallStart, System.currentTimeMillis());
              }
            }
            if (automaticLabel && callIdentity.length() > 0)
              label = CallContext.label(callIdentity);
            writeManifest(true);
            if (finished != null) ScopeApp.writeSessionEvents(finished);
          } catch (Throwable e) {
            ScopeApp.sessionLog(finished, "ERROR", "Finalize: " + e);
          }
          if (projection != null) {
            projection.stop();
            projection = null;
          }
          if (lock != null && lock.isHeld()) lock.release();
          boolean valid = allTracks.stream().anyMatch(t -> t.frames > 0);
          if (finished != null) {
            File[] empty = finished.listFiles((d, n) -> n.endsWith(".wav"));
            if (empty != null)
              for (File f : empty)
                if (f.length() <= 44) {
                  f.delete();
                  new File(finished, f.getName() + ".timestamps.jsonl").delete();
                  new File(finished, f.getName().replace(".wav", ".pcm")).delete();
                }
            if (!valid) {
              File[] files = finished.listFiles();
              if (files != null) for (File f : files) f.delete();
              finished.delete();
            }
          }
          lastSaved = finished;
          session = null;
          startedNs = 0;
          ScopeApp.sessionLog(finished, "INFO", "Recording stopped; files finalized");
          if (finished != null && valid) {
            exportStatus = "Preparing saved audio…";
            try {
              Exports.finish(finished);
              int published = PublicRecordings.publish(finished);
              exportStatus =
                  "Saved · " + published + " files in " + PublicRecordings.destination(finished);
              Notices.sessionEvent(
                  finished,
                  "Recording saved",
                  published > 0
                      ? published
                          + " audio files saved in "
                          + PublicRecordings.destination(finished)
                          + ". Files indexing was requested for Recent. Tap to listen."
                      : "Audio is ready in Sessions. Public file copies are disabled in Settings.",
                  "library");
            } catch (Throwable e) {
              exportStatus = "Public export needs attention";
              ScopeApp.sessionLog(finished, "ERROR", "Export failed: " + ShellBridge.root(e));
              Notices.sessionError(
                  finished,
                  "Audio saved · export needs attention",
                  "Original audio is safe in Sessions.\n\n" + ShellBridge.root(e),
                  "library");
            }
          }
          if (finished != null && valid) SpeakrScan.saved(finished);
          timer.post(
              () -> {
                stopping = false;
                automatic = false;
                if (armed) {
                  getSystemService(NotificationManager.class).notify(42, notification());
                } else {
                  stopForeground(STOP_FOREGROUND_REMOVE);
                  stopSelf();
                }
              });
        });
  }

  private synchronized void writeManifest(boolean complete) throws Exception {
    if (session == null) return;
    JSONObject j = new JSONObject();
    j.put("app", "AudioScope");
    j.put("version", BuildConfig.VERSION_NAME);
    j.put("label", label);
    j.put("automaticLabel", automaticLabel);
    j.put("call", callIdentity);
    j.put("timestampUnixMs", captureWallStart);
    j.put(
        "namingTemplate",
        ScopeApp.prefs()
            .getString("namingTemplate", "{date}_{app}_{direction}_{contact}_{source}"));
    j.put("automatic", automatic);
    j.put("device", Build.MANUFACTURER + " " + Build.MODEL);
    j.put("android", Build.VERSION.RELEASE);
    j.put("backend", ScopeApp.backend);
    j.put("session", sessionName);
    j.put("completed", complete);
    j.put("elapsedMs", elapsedMs());
    j.put("clock", "CLOCK_MONOTONIC; PCM16 little-endian; timestamps adjusted for global pauses");
    j.put("markers", markers);
    JSONArray ts = new JSONArray();
    for (Track t : allTracks) ts.put(t.json());
    j.put("tracks", ts);
    if (exportSettings != null) {
      Iterator<String> keys = exportSettings.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        j.put(key, exportSettings.get(key));
      }
    }
    File tmp = new File(session, "session.json.tmp");
    try (FileWriter w = new FileWriter(tmp)) {
      w.write(j.toString(2));
    }
    if (!tmp.renameTo(new File(session, "session.json")))
      throw new IOException("Manifest replace failed");
  }

  private boolean inCall() {
    int mode = getSystemService(AudioManager.class).getMode();
    if (BluetoothRouting.busy()
        && phoneState != android.telephony.TelephonyManager.CALL_STATE_OFFHOOK)
      mode = AudioManager.MODE_NORMAL;
    return mode == AudioManager.MODE_IN_CALL
        || mode == AudioManager.MODE_IN_COMMUNICATION
        || phoneState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK;
  }

  private final Runnable autoPoll =
      new Runnable() {
        public void run() {
          if (!armed) return;
          CallStateMachine.Action action =
              callLogic.update(
                  inCall(),
                  System.currentTimeMillis(),
                  active(),
                  automatic,
                  stopping || autoStarting);
          if (action == CallStateMachine.Action.START) {
            autoStarting = true;
            ScopeApp.monitor.disable();
            ScopeApp.IO.execute(
                () -> {
                  ScopeApp.monitor.stop();
                  timer.post(
                      () -> {
                        autoStarting = false;
                        if (!armed || !inCall() || active() || stopping) return;
                        boolean carrier = carrierCall();
                        String[] candidates =
                            CallCapturePlan.sources(carrier, ScopeApp.bridge != null);
                        Intent capture =
                            new Intent()
                                .setAction("RECORD")
                                .putExtra("sources", candidates)
                                .putExtra("automatic", true)
                                .putExtra("carrier", carrier)
                                .putExtra("label", "Call");
                        onStartCommand(capture, 0, 0);
                      });
                });
          } else if (action == CallStateMachine.Action.STOP) stopSession();
          timer.postDelayed(this, 1000);
        }
      };

  private final class PhoneWatcher extends android.telephony.TelephonyCallback
      implements android.telephony.TelephonyCallback.CallStateListener {
    public void onCallStateChanged(int state) {
      phoneState = state;
      CallContext.phone(state);
    }
  }

  private void registerPhone() {
    if (phoneCallback != null
        || checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
    try {
      phoneCallback = new PhoneWatcher();
      getSystemService(android.telephony.TelephonyManager.class)
          .registerTelephonyCallback(getMainExecutor(), phoneCallback);
    } catch (Exception e) {
      phoneCallback = null;
      ScopeApp.log("WARN", "Phone state: " + e);
    }
  }

  private void unregisterPhone() {
    if (phoneCallback != null) {
      getSystemService(android.telephony.TelephonyManager.class)
          .unregisterTelephonyCallback(phoneCallback);
      phoneCallback = null;
    }
  }

  public void onDestroy() {
    unregisterReceiver(screenEvents);
    timer.removeCallbacksAndMessages(null);
    unregisterPhone();
    armed = false;
    if (active()) for (Track t : allTracks) t.stop();
    instance = null;
    super.onDestroy();
  }

  public static final class Chunk {
    final byte[] data;
    final long time, frame;

    Chunk(byte[] d, long t, long f) {
      data = d;
      time = t;
      frame = f;
    }
  }

  public static final class Track {
    public final Source source;
    public volatile String state = "STARTING", error = "", device = "Unknown";
    public volatile boolean running = true, everAudible, publicPlayback;
    public volatile double rms, peak, db = -120, nonzero;
    public volatile long frames, dropped, clipped, silentMs, firstNs, lastNs;
    public volatile long lastAudibleMs;
    public volatile boolean previewRequested, systemSilenced;
    public volatile String captureBackend = "Local AudioRecord", actualPreset = "", routeNote = "";
    private boolean silencingNotified, recoveryNoticeCleared;

    private void receivedAudio() {
      if (!recoveryNoticeCleared) {
        recoveryNoticeCleared = true;
        Notices.sourceReady(source);
      }
    }

    private static boolean callAudioActive() {
      int mode = ScopeApp.app.getSystemService(AudioManager.class).getMode();
      return mode == AudioManager.MODE_IN_CALL
          || mode == AudioManager.MODE_IN_COMMUNICATION
          || CallContext.phoneState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK;
    }

    private void reportSilenced(boolean value) {
      if (value != systemSilenced)
        ScopeApp.sessionLog(
            folder,
            "WARN",
            source.id + (value ? " is silenced by Android" : " is no longer silenced"));
      if (systemSilenced && !value) Notices.clear("source:communication_input");
      systemSilenced = value;
      if (value && !monitor && !silencingNotified) {
        silencingNotified = true;
        Notices.sessionError(
            folder,
            "Android silenced Communication mic",
            "A call app owns the microphone. Connect the capture helper and enable its"
                + " Communication mic recovery in Advanced settings. A foreground service alone"
                + " cannot guarantee shared call input. Existing audio and playback tracks are"
                + " retained.",
            "sources");
      }
    }

    public volatile int rate, channels;
    public final float[] history = new float[160];
    public volatile int histPos;
    public volatile double gain;
    public volatile boolean muted;
    public final boolean monitor;
    public final String codec;
    private final File folder;
    private final ArrayBlockingQueue<Chunk> queue = new ArrayBlockingQueue<>(150);
    public final CountDownLatch done = new CountDownLatch(1);
    private AudioRecord local;
    private ParcelFileDescriptor pipe;
    private volatile boolean reading = true;
    private WavFile wav;
    private Thread consumer;
    private long lastLive = System.nanoTime();

    Track(Source s, File f) {
      source = s;
      folder = f;
      monitor = f == null;
      codec =
          ScopeApp.prefs().getString("format_" + s.id, ScopeApp.prefs().getString("codec", "WAV"));
      rate =
          s.bluetooth()
              ? ScopeApp.prefs().getInt("bluetoothRate", 16000)
              : ScopeApp.prefs().getInt("rate", 48000);
      channels = s.bluetooth() ? 1 : ScopeApp.prefs().getInt("channels", 1);
      gain = ScopeApp.prefs().getFloat("gain_" + s.id, 1);
      muted = ScopeApp.prefs().getBoolean("mute_" + s.id, false);
    }

    private ICaptureBridge openedBridge;
    private boolean bluetoothLease;
    private AudioDeviceInfo pinnedInput;
    private long routeMismatchAt, lastRouteCheck, lastPreferredCheck;
    private int lastRouteId = -1;

    @android.annotation.SuppressLint(
        "MissingPermission") // run() checks mic consent before opening; Android rejects revocation.
    private boolean openLocal(AudioRecord.Builder builder) throws Exception {
      int[] presets = source.flexiblePhone() ? new int[] {1, 0, 9, 6, 7} : new int[] {source.input};
      Exception failure = null;
      for (int preset : presets) {
        if (!running || monitor && !SourceMonitor.reason(source, previewRequested).isEmpty())
          return false;
        try {
          if (!source.playback()) builder.setAudioSource(preset);
          if (source.systemSelectedMic()) builder.setPrivacySensitive(false);
          local = builder.build();
          if (source.phoneMic() || source.bluetooth() || source.external()) {
            pinnedInput = BluetoothRouting.select(source);
            boolean preferred = pinnedInput != null && local.setPreferredDevice(pinnedInput);
            if (!preferred && !source.flexiblePhone() && !source.systemSelectedMic())
              throw new IOException("Microphone route rejected by Android");
          }
          if (!running || monitor && !SourceMonitor.reason(source, previewRequested).isEmpty())
            return false;
          if (local.getState() != AudioRecord.STATE_INITIALIZED)
            throw new IOException("AudioRecord initialization failed");
          local.startRecording();
          actualPreset = preset == 7 ? "VOICE_COMMUNICATION (7)" : "Input preset " + preset;
          if (local.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
            throw new IOException("AudioRecord not recording");
          if (source.flexiblePhone())
            ScopeApp.sessionLog(folder, "INFO", "Any Phone Mic opened input preset " + preset);
          return true;
        } catch (Exception e) {
          failure = e;
          if (local != null) {
            try {
              local.stop();
            } catch (Exception ignored) {
            }
            local.release();
            local = null;
          }
          if (!source.flexiblePhone()) throw e;
        }
      }
      throw new IOException("Any Phone Mic could not open a non-Bluetooth microphone", failure);
    }

    void run() {
      if (!running) {
        done.countDown();
        return;
      }
      try {
        ICaptureBridge bridge = ScopeApp.bridge;
        if (monitor && !SourceMonitor.reason(source, previewRequested).isEmpty())
          throw new IllegalStateException(
              "Another recording is in progress; monitoring is paused to protect it");
        boolean helperMic =
            bridge != null
                && source.systemSelectedMic()
                && ScopeApp.prefs().getBoolean("helperCommunicationMic", true);
        if (helperMic && !CallContext.allowed(android.Manifest.permission.RECORD_AUDIO))
          throw new SecurityException("Microphone permission was revoked");
        if (bridge != null
            && (!source.phoneMic() && !source.bluetooth() && !source.external() || helperMic)) {
          openedBridge = bridge;
          captureBackend = "Capture helper";
          if (!monitor) {
            File output = chooseWavPath();
            try (ParcelFileDescriptor fd =
                ParcelFileDescriptor.open(
                    output,
                    ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE
                        | ParcelFileDescriptor.MODE_READ_WRITE)) {
              pipe =
                  bridge.openSaved(
                      source.id,
                      rate,
                      channels,
                      ScopeApp.prefs().getInt("uidFilter", -1),
                      helperMic,
                      callAudioActive(),
                      ScopeApp.prefs().getBoolean("communicationRecovery", true),
                      fd);
              helperSaved = true;
              if (paused) bridge.pauseSaved(true);
            }
            captureBackend = "Capture helper · independent file writer";
          } else {
            pipe =
                helperMic
                    ? bridge.openCommunication(
                        rate,
                        channels,
                        callAudioActive(),
                        ScopeApp.prefs().getBoolean("communicationRecovery", true))
                    : bridge.open(
                        source.id, rate, channels, ScopeApp.prefs().getInt("uidFilter", -1));
          }
          try (DataInputStream in =
              new DataInputStream(
                  new BufferedInputStream(
                      new ParcelFileDescriptor.AutoCloseInputStream(pipe), 32768))) {
            if (in.readInt() != 0x41534350) throw new IOException("Bad capture stream");
            rate = in.readInt();
            channels = in.readInt();
            beginConsumer();
            while (running) {
              long time = in.readLong(), frame = in.readLong();
              int n = in.readInt();
              if (n <= 0 || n > 1048576 || n % (channels * 2) != 0)
                throw new IOException("Invalid PCM packet length");
              byte[] b = new byte[n];
              in.readFully(b);
              if (source.systemSelectedMic()
                  && android.os.SystemClock.elapsedRealtime() - lastRouteCheck > 750) {
                lastRouteCheck = android.os.SystemClock.elapsedRealtime();
                JSONObject status =
                    new JSONObject(bridge.sourceStatus(source.id, callAudioActive()));
                device = status.optString("device", "Android has not reported an input device");
                actualPreset = status.optString("preset", "Communication input");
                routeNote = status.optString("note", "");
                reportSilenced(status.optBoolean("silenced"));
                if (!CallContext.allowed(android.Manifest.permission.RECORD_AUDIO))
                  throw new SecurityException("Microphone permission was revoked");
              }
              accept(new Chunk(b, time, frame));
            }
          }
        } else {
          int mask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO,
              min = AudioRecord.getMinBufferSize(rate, mask, 2);
          if (min < 0) throw new IOException("Unsupported sample format");
          AudioRecord.Builder b =
              new AudioRecord.Builder()
                  .setAudioFormat(
                      new AudioFormat.Builder()
                          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                          .setSampleRate(rate)
                          .setChannelMask(mask)
                          .build())
                  .setBufferSizeInBytes(Math.max(min * 4, rate * channels / 5));
          if (source.playback()) {
            if (source.usage != 0 && source.usage != 1 && source.usage != 14)
              throw new SecurityException(
                  "This source needs the shell helper. Connect in Settings.");
            if (monitor || instance == null || instance.projection == null)
              throw new SecurityException("Playback-capture consent required");
            publicPlayback = true;
            AudioPlaybackCaptureConfiguration.Builder config =
                new AudioPlaybackCaptureConfiguration.Builder(instance.projection)
                    .addMatchingUsage(source.usage);
            int uid = ScopeApp.prefs().getInt("uidFilter", -1);
            if (uid >= 0) config.addMatchingUid(uid);
            b.setAudioPlaybackCaptureConfig(config.build());
          } else {
            if (source.privileged())
              throw new SecurityException("Telephony and submix need the shell helper");
            b.setAudioSource(source.input);
          }
          if (ScopeApp.app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
              != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Microphone permission was revoked");
          if (source.bluetooth()) bluetoothLease = BluetoothRouting.acquire(source);
          if (!openLocal(b)) return;
          if (!monitor && source.bluetooth()) BluetoothRouting.finishTransfer();
          rate = local.getSampleRate();
          channels = local.getChannelCount();
          beginConsumer();
          long frame = 0, recorderFrameBase = 0;
          byte[] bytes = new byte[rate * channels * 2 / 50];
          int recoveries = 0;
          while (running) {
            int n = local.read(bytes, 0, bytes.length);
            if (n == AudioRecord.ERROR_DEAD_OBJECT
                && (source.flexiblePhone() || source.systemSelectedMic())
                && running
                && recoveries++ < 3) {
              ScopeApp.sessionLog(
                  folder,
                  "WARN",
                  source.title + ": reopening lost input; same recording is retained");
              local.release();
              local = null;
              if (!openLocal(b)) break;
              recorderFrameBase = frame;
              if (local.getSampleRate() != rate || local.getChannelCount() != channels)
                throw new IOException(
                    "Restarted microphone changed PCM format; recorded audio is retained");
              routeMismatchAt = 0;
              continue;
            }
            if (n < 0) throw new IOException("Read error " + n);
            if (n == 0) continue;
            long now = android.os.SystemClock.elapsedRealtime();
            AudioDeviceInfo route = local.getRoutedDevice();
            if (source.phoneMic() || source.bluetooth() || source.external()) {
              // Use this recorder's configuration as corroboration, not a device-global guess.
              AudioRecordingConfiguration config = local.getActiveRecordingConfiguration();
              if (source.systemSelectedMic() && config != null)
                reportSilenced(config.isClientSilenced());
              AudioDeviceInfo configured = config == null ? null : config.getAudioDevice();
              if (BluetoothRouting.matches(source, configured, pinnedInput)
                  && (!source.phoneMic()
                      || route == null
                      || !MicRoutePolicy.bluetooth(route.getType()))) route = configured;
              if (source.bluetooth() && now - lastRouteCheck >= 500) {
                BluetoothRouting.maintain();
                lastRouteCheck = now;
              }
              boolean accepted =
                  source.systemSelectedMic()
                      || BluetoothRouting.matches(source, route, pinnedInput);
              // Any Phone Mic tolerates an unreported route only while no headset input/route
              // exists.
              if (route == null
                  && source.flexiblePhone()
                  && BluetoothRouting.inputs().isEmpty()
                  && !BluetoothRouting.busy()) accepted = true;
              if (!accepted) {
                if (routeMismatchAt == 0) routeMismatchAt = now;
                if (pinnedInput != null && now - lastPreferredCheck >= 500) {
                  local.setPreferredDevice(pinnedInput);
                  lastPreferredCheck = now;
                }
                frame += n / (channels * 2);
                if (now - routeMismatchAt > 3000)
                  throw new IOException(
                      "Microphone route unavailable or changed to "
                          + (route == null
                              ? "unreported input"
                              : route.getProductName() + " (type " + route.getType() + ")")
                          + "; the requested device could not be restored. Try Any Phone Mic for"
                          + " non-Bluetooth routing");
                continue; // Never save confirmed wrong-device PCM.
              }
              routeMismatchAt = 0;
            }
            if (route != null) {
              device = BluetoothRouting.inputDescription(route);
              if (lastRouteId != route.getId()) {
                lastRouteId = route.getId();
                ScopeApp.sessionLog(folder, "INFO", source.id + " route: " + device);
              }
            }
            AudioTimestamp ts = new AudioTimestamp();
            long time = System.nanoTime() - n * 1000000000L / (rate * channels * 2);
            if (local.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == 0)
              time =
                  ts.nanoTime + (frame - recorderFrameBase - ts.framePosition) * 1000000000L / rate;
            accept(new Chunk(Arrays.copyOf(bytes, n), time, frame));
            frame += n / (channels * 2);
          }
        }
      } catch (Throwable e) {
        if (running) {
          error = (source.bluetooth() ? "Bluetooth source: " : "") + ShellBridge.root(e);
          state = e instanceof SecurityException ? "BLOCKED" : "FAILED";
          ScopeApp.sessionLog(folder, "ERROR", source.id + " • " + error);
          if (!monitor) Notices.sessionProblem(folder, source, error, false);
        }
      } finally {
        running = false;
        reading = false;
        if (local != null) {
          try {
            local.stop();
          } catch (Exception ignored) {
          }
          local.release();
        }
        try {
          BluetoothRouting.release(bluetoothLease);
          if (!monitor && source.bluetooth()) BluetoothRouting.finishTransfer();
        } catch (Exception e) {
          ScopeApp.sessionLog(folder, "WARN", "Bluetooth route release: " + ShellBridge.root(e));
        }
        finishHelper();
        if (pipe != null)
          try {
            pipe.close();
          } catch (Exception ignored) {
          }
        if (openedBridge != null)
          try {
            openedBridge.close(source.id);
          } catch (Exception ignored) {
          }
        if (consumer != null)
          try {
            consumer.join(5000);
          } catch (Exception ignored) {
          }
        readHelperResult();
        if (error.isEmpty()) state = "STOPPED";
        if (!monitor)
          ScopeApp.sessionLog(
              folder,
              "INFO",
              source.id + " stopped • " + frames + " frames • " + dropped + " dropped chunks");
        done.countDown();
      }
    }

    private void beginConsumer() throws IOException {
      if (monitor) {
        state = "MONITORING";
        consumer = new Thread(this::consumeMonitor, "meter-" + source.id);
        consumer.start();
        return;
      }
      if (!helperSaved) wav = new WavFile(chooseWavPath(), rate, channels);
      state = "WAITING FOR SIGNAL";
      ScopeApp.sessionLog(
          folder, "INFO", source.id + " started • " + rate + " Hz • " + channels + " ch");
      consumer = new Thread(this::consume, "write-" + source.id);
      consumer.start();
    }

    private void measure(Chunk c) {
      receivedAudio();
      PcmStats stats = new PcmStats(c.data, c.data.length);
      rms = stats.rms;
      peak = stats.peak;
      db = stats.db;
      nonzero = stats.nonzero;
      clipped += stats.clipped;
      history[histPos % history.length] = (float) stats.peak;
      if (stats.db > ScopeApp.prefs().getInt("silenceDb", -60))
        lastAudibleMs = android.os.SystemClock.elapsedRealtime();
      histPos++;
      state =
          db > ScopeApp.prefs().getInt("silenceDb", -60)
              ? "MONITORING • SIGNAL"
              : "MONITORING • SILENT";
    }

    private void consumeMonitor() {
      try {
        while (reading || !queue.isEmpty()) {
          Chunk c = queue.poll(100, TimeUnit.MILLISECONDS);
          if (c != null) {
            measure(c);
            frames += c.data.length / (channels * 2);
          }
        }
      } catch (Exception e) {
        error = e.toString();
        state = "FAILED";
        running = false;
      }
    }

    private String wavName = "";
    private volatile boolean helperSaved;
    private volatile JSONObject helperResult;

    private File chooseWavPath() {
      File path = new File(folder, source.id + ".wav");
      int suffix = 2;
      while (path.exists()) path = new File(folder, source.id + "_" + suffix++ + ".wav");
      wavName = path.getName();
      return path;
    }

    private synchronized void finishHelper() {
      if (!helperSaved || helperResult != null || openedBridge == null) return;
      try {
        helperResult = new JSONObject(openedBridge.finishSaved(source.id));
      } catch (Exception e) {
        ScopeApp.sessionLog(folder, "WARN", "Helper finalization: " + ShellBridge.root(e));
      }
    }

    private void readHelperResult() {
      if (!helperSaved || wavName.isEmpty()) return;
      try {
        File path = new File(folder, wavName);
        WavFile.repair(path);
        frames = Math.max(0, (path.length() - 44) / (channels * 2));
        if (helperResult != null) {
          firstNs = helperResult.optLong("firstNs", firstNs);
          lastNs = helperResult.optLong("lastNs", lastNs);
          everAudible |= helperResult.optBoolean("everAudible");
          String failure = helperResult.optString("error");
          if (!failure.isEmpty()) error = failure;
        }
        if (codec.equals("PCM") || ScopeApp.prefs().getBoolean("raw", false))
          try (InputStream in = new FileInputStream(path);
              OutputStream out =
                  new FileOutputStream(new File(folder, wavName.replace(".wav", ".pcm")))) {
            new DataInputStream(in).readFully(new byte[44]);
            in.transferTo(out);
          }
      } catch (IOException e) {
        error = ShellBridge.root(e);
      }
    }

    private void accept(Chunk c) {
      if (!queue.offer(c)) dropped++;
    }

    private void consume() {
      long expected = -1, checkpoint = System.nanoTime();
      byte[] zeros = new byte[8192];
      try (FileWriter stamps = new FileWriter(new File(folder, wavName + ".timestamps.jsonl"));
          OutputStream raw =
              (!helperSaved && (codec.equals("PCM") || ScopeApp.prefs().getBoolean("raw", false)))
                  ? new FileOutputStream(new File(folder, wavName.replace(".wav", ".pcm")))
                  : OutputStream.nullOutputStream()) {
        while (reading || !queue.isEmpty()) {
          Chunk c = queue.poll(100, TimeUnit.MILLISECONDS);
          if (c == null) continue;
          int count = c.data.length / (channels * 2);
          if (paused) {
            expected = c.frame + count;
            continue;
          }
          receivedAudio();
          PcmStats stats = new PcmStats(c.data, c.data.length);
          rms = stats.rms;
          peak = stats.peak;
          db = stats.db;
          nonzero = stats.nonzero;
          clipped += stats.clipped;
          double threshold = ScopeApp.prefs().getInt("silenceDb", -60);
          long now = System.nanoTime();
          if (db > threshold) {
            lastAudibleMs = android.os.SystemClock.elapsedRealtime();
            everAudible = true;
            lastLive = now;
            silentMs = 0;
            state = "LIVE";
          } else {
            silentMs = (now - lastLive) / 1000000;
            state =
                silentMs >= ScopeApp.prefs().getInt("silenceSeconds", 5) * 1000L
                    ? "SILENT"
                    : "LOW SIGNAL";
          }
          history[histPos % history.length] = (float) stats.peak;
          if (stats.db > ScopeApp.prefs().getInt("silenceDb", -60))
            lastAudibleMs = android.os.SystemClock.elapsedRealtime();
          histPos++;
          if (expected >= 0 && c.frame > expected) {
            long gap = (c.frame - expected) * channels * 2;
            while (gap > 0) {
              int n = (int) Math.min(gap, zeros.length);
              if (!helperSaved) wav.write(zeros, n);
              raw.write(zeros, 0, n);
              frames += n / (channels * 2);
              gap -= n;
            }
            dropped++;
          }
          expected = c.frame + count;
          long adjusted = c.time - pausedNs;
          if (firstNs == 0) firstNs = adjusted;
          lastNs = adjusted + count * 1000000000L / rate;
          stamps.write(
              "{\"timeNs\":"
                  + adjusted
                  + ",\"frame\":"
                  + frames
                  + ",\"sourceFrame\":"
                  + c.frame
                  + ",\"count\":"
                  + count
                  + "}\n");
          if (!helperSaved) wav.write(c.data, c.data.length);
          raw.write(c.data);
          frames += count;
          if (now - checkpoint > 5_000_000_000L) {
            if (!helperSaved) wav.checkpoint();
            stamps.flush();
            checkpoint = now;
          }
        }
      } catch (Throwable e) {
        error = ShellBridge.root(e);
        state = "FAILED";
        running = false;
        ScopeApp.sessionLog(folder, "ERROR", source.id + " writer: " + error);
      } finally {
        try {
          if (wav != null) wav.close();
        } catch (Exception e) {
          error = e.toString();
          state = "FAILED";
        }
      }
    }

    public void stop() {
      running = false;
      finishHelper();
      if (local != null)
        try {
          local.stop();
        } catch (Exception ignored) {
        }
      if (pipe != null)
        try {
          pipe.close();
        } catch (Exception ignored) {
        }
      ICaptureBridge b = openedBridge;
      if (b != null)
        try {
          b.close(source.id);
        } catch (Exception ignored) {
        }
    }

    JSONObject json() throws JSONException {
      JSONObject j = new JSONObject();
      j.put("id", source.id);
      j.put("title", source.title);
      j.put("file", wavName);
      j.put("codec", codec);
      j.put("savedByHelper", helperSaved);
      if (helperResult != null) j.put("helperCapture", helperResult);
      j.put("sampleRate", rate);
      j.put("channels", channels);
      j.put("frames", frames);
      j.put("firstNs", firstNs);
      j.put("lastNs", lastNs);
      j.put("offsetNs", Math.max(0, firstNs - startedNs));
      j.put("state", state);
      j.put("everAudible", everAudible);
      j.put("dropped", dropped);
      j.put("clipped", clipped);
      j.put("error", error);
      j.put("device", device);
      j.put("captureBackend", captureBackend);
      j.put("actualPreset", actualPreset);
      j.put("systemSilenced", systemSilenced);
      j.put("routeNote", routeNote);
      j.put("gain", gain);
      j.put("muted", muted);
      return j;
    }
  }
}
