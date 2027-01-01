package dev.audioscope;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.widget.*;
import com.google.android.material.button.MaterialButton;
import java.io.*;
import java.util.*;
import org.json.*;

public final class LibraryPanel {
  public interface Actions {
    void share(File f);

    void browse(File f);

    void details(String title, String detail);
  }

  private final android.app.Activity activity;
  private final File selectedSession;
  private final Actions actions;
  private final LinearLayout host;
  private final List<PlayerRow> players = new ArrayList<>();
  private boolean clock24;
  private long revision;

  private static final class PlayerRow {
    File file;
    MaterialButton play, speed;
    PlaybackWaveform wave;
    TextView elapsed;
    long duration;
  }

  public LibraryPanel(android.app.Activity a, Actions x) {
    this(a, x, null);
  }

  public LibraryPanel(android.app.Activity a, Actions x, File folder) {
    activity = a;
    selectedSession = folder;
    actions = x;
    host = Ui.column(a);
    render();
  }

  public LinearLayout view() {
    return host;
  }

  private int dp(float n) {
    return Ui.dp(activity, n);
  }

  private TextView text(String v, int s, int c) {
    return Ui.text(activity, v, s, c);
  }

  private void render() {
    revision = RecordingDeletion.revision;
    if (selectedSession != null && !selectedSession.isDirectory()) {
      activity.finish();
      return;
    }
    clock24 = TimeDisplay.twentyFour();
    host.removeAllViews();
    players.clear();
    TextView heading = text(selectedSession == null ? "Sessions" : "Recording", 20, Ui.INK);
    heading.setTypeface(null, Typeface.BOLD);
    LinearLayout top = Ui.row(activity);
    if (selectedSession != null)
      top.addView(
          Ui.icon(activity, "‹", "Back to Sessions", activity::finish),
          new LinearLayout.LayoutParams(dp(44), dp(44)));
    top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    if (selectedSession == null)
      top.addView(
          Ui.icon(activity, "↻", "Refresh recordings", this::render),
          new LinearLayout.LayoutParams(dp(44), dp(44)));
    host.addView(top);
    host.addView(
        text(
            selectedSession == null
                ? "Tap a recording to play, share, rename or delete it."
                : "Tap or drag a waveform to seek. Each source is a separate track.",
            13,
            Ui.MUTED));
    if (!CaptureService.exportStatus.isEmpty())
      host.addView(text(CaptureService.exportStatus, 13, ThemePalette.accent(activity)));
    File[] folders =
        selectedSession == null
            ? ScopeApp.sessions().listFiles(File::isDirectory)
            : new File[] {selectedSession};
    if (folders != null)
      folders =
          Arrays.stream(folders)
              .filter(
                  f ->
                      !f.equals(CaptureService.session)
                          && (new File(f, ".deleting").exists() || hasAudio(f)))
              .toArray(File[]::new);
    if (folders == null || folders.length == 0) {
      host.addView(
          text("No saved recordings yet. Finished recordings will appear here.", 16, Ui.MUTED));
      return;
    }
    Arrays.sort(folders, Comparator.comparingLong(LibraryPanel::sessionTime).reversed());
    for (int i = 0; i < folders.length; i++) {
      File folder = folders[i];
      if (folder.equals(CaptureService.session)) continue;
      File[] wavs = folder.listFiles((d, n) -> n.endsWith(".wav"));
      if (wavs == null) continue;
      LinearLayout c = Ui.card(activity);
      JSONObject manifest = new JSONObject();
      try {
        manifest = new JSONObject(Exports.read(new File(folder, "session.json")));
      } catch (Exception ignored) {
      }
      TextView title =
          text(manifest.optString("label", folder.getName().replace('_', ' ')), 17, Ui.INK);
      title.setTypeface(null, Typeface.BOLD);
      c.addView(title);
      title.setOnClickListener(v -> open(folder));
      title.setContentDescription("Open recording " + title.getText());
      c.setOnClickListener(v -> open(folder));
      boolean pending = RecordingDeletion.busy(folder);
      if (pending || new File(folder, ".deleting").exists()) {
        c.addView(text(pending ? "Deleting recording…" : "Deletion interrupted", 14, Ui.MUTED));
        if (!pending) c.addView(deleteButton(folder, title.getText().toString(), manifest));
        host.addView(c);
        continue;
      }
      int count = (int) Arrays.stream(wavs).filter(f -> f.length() > 44).count();
      c.addView(
          text(
              count
                  + (count == 1 ? " audio track · " : " audio tracks · ")
                  + (folder.getName().startsWith("self-test")
                      ? "Generated test tones"
                      : recordedAt(folder, manifest)),
              13,
              Ui.MUTED));
      JSONObject call = manifest.optJSONObject("call");
      if (call != null) {
        List<String> identity = new ArrayList<>();
        for (String key : new String[] {"app", "direction", "contact", "number"}) {
          String value = call.optString(key, "");
          if (!value.isEmpty() && !value.equals("unknown") && !identity.contains(value))
            identity.add(value);
        }
        if (!identity.isEmpty())
          c.addView(text(String.join(" · ", identity), 13, ThemePalette.accent(activity)));
      }
      LinearLayout tracks = Ui.column(activity);
      boolean preferVoip = Exports.preferVoipMix(manifest);
      Arrays.sort(
          wavs,
          Comparator.<File>comparingInt(
                  f ->
                      f.getName().equals(preferVoip ? "mix.wav" : "carrier_mix.wav")
                          ? 0
                          : f.getName().equals(preferVoip ? "carrier_mix.wav" : "mix.wav") ? 1 : 2)
              .thenComparing(File::getName));
      int shown = 0;
      for (File wav : wavs)
        if (wav.length() > 44 && (selectedSession != null || shown++ == 0))
          tracks.addView(player(wav, manifest));
      c.addView(tracks);
      if (selectedSession == null) {
        if (count > 1)
          c.addView(
              text("+ " + (count - 1) + " more tracks · tap recording to open", 13, Ui.MUTED));
        host.addView(c);
        continue;
      }
      if (SpeakrAccount.ready() && SpeakrScan.preferred(folder, manifest) != null)
        c.addView(
            Ui.button(
                activity,
                "Send mix to Speakr",
                false,
                () ->
                    new AlertDialog.Builder(activity)
                        .setTitle("Queue this mix?")
                        .setMessage(
                            "Send one finished mix to "
                                + SpeakrAccount.prefs().getString("account", "Speakr")
                                + " regardless of size or duration. The server copy will remain if you"
                                + " delete this session.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Queue", (d, w) -> SpeakrScan.one(folder, activity))
                        .show()));
      c.addView(Ui.button(activity, "Rename recording", false, () -> rename(folder)));
      LinearLayout buttons = Ui.row(activity);
      MaterialButton share =
          Ui.button(
              activity,
              "Share session",
              false,
              () ->
                  ScopeApp.ARCHIVES.execute(
                      () -> {
                        try {
                          if (!available(folder)) return;
                          File zip = Exports.zip(folder);
                          ScopeApp.MAIN.post(
                              () -> {
                                if (available(folder)
                                    && !activity.isDestroyed()
                                    && !activity.isFinishing()) actions.share(zip);
                              });
                        } catch (Exception e) {
                          Notices.sessionError(folder, "Share failed", e.toString(), "library");
                        }
                      }));
      LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
      left.rightMargin = dp(4);
      buttons.addView(share, left);
      MaterialButton files =
          Ui.button(activity, "Files & details", false, () -> actions.browse(folder));
      LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
      right.leftMargin = dp(4);
      buttons.addView(files, right);
      c.addView(buttons);
      c.addView(deleteButton(folder, title.getText().toString(), manifest));
      host.addView(c);
      host.addView(SessionMetadata.view(activity, folder, manifest));
    }
  }

  private static boolean available(File folder) {
    return folder.isDirectory()
        && !RecordingDeletion.busy(folder)
        && !new File(folder, ".deleting").exists();
  }

  private static boolean hasAudio(File folder) {
    File[] tracks = folder.listFiles((dir, name) -> name.endsWith(".wav"));
    return tracks != null && Arrays.stream(tracks).anyMatch(f -> f.length() > 44);
  }

  private MaterialButton deleteButton(File folder, String label, JSONObject manifest) {
    MaterialButton delete =
        Ui.button(
            activity,
            "Delete recording",
            false,
            () -> {
              AlertDialog confirm =
                  new AlertDialog.Builder(activity)
                      .setTitle("Delete recording?")
                      .setMessage(
                          label
                              + "\n"
                              + TimeDisplay.full(
                                  manifest.optLong("timestampUnixMs", sessionTime(folder)))
                              + "\n\n"
                              + "This permanently removes all tracks, mixes, bookmarks, metadata,"
                              + " cached shares, related logs and alerts. It also deletes verified"
                              + " copies in Files and your selected save folder.\n\n"
                              + "Speakr uploads and other shared copies may remain. This can’t be"
                              + " undone.")
                      .setNegativeButton("Cancel", null)
                      .setPositiveButton("Delete", (d, w) -> delete(folder, false))
                      .show();
              confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Ui.RED);
            });
    delete.setTextColor(Ui.RED);
    delete.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff402531));
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
    p.topMargin = dp(10);
    delete.setLayoutParams(p);
    return delete;
  }

  private void delete(File folder, boolean localOnly) {
    RecordingDeletion.request(
        folder,
        localOnly,
        result -> {
          if (activity.isDestroyed() || activity.isFinishing()) return;
          switch (result) {
            case DELETED:
            case LOCAL_ONLY:
              Toast.makeText(
                      activity,
                      result == RecordingDeletion.Result.DELETED
                          ? "Recording deleted"
                          : "Local recording deleted. Check Files for remaining copies.",
                      Toast.LENGTH_LONG)
                  .show();
              if (selectedSession != null) activity.finish();
              else render();
              break;
            case BUSY:
              actions.details(
                  "Recording is busy", "Wait for recording or saving to finish and try again.");
              break;
            case EXPORT_BLOCKED:
              render();
              new AlertDialog.Builder(activity)
                  .setTitle("Couldn’t verify every copy")
                  .setMessage(
                      "The local recording is still here. A file may have changed, its metadata may"
                          + " be missing, or Android may have blocked access. Reconnect storage or"
                          + " choose the original folder again in Settings, then retry.\n\n"
                          + "Deleting locally leaves any remaining external copies for you to"
                          + " remove in Files and discards their links.")
                  .setNegativeButton("Cancel", null)
                  .setPositiveButton("Retry", (d, w) -> delete(folder, false))
                  .setNeutralButton(
                      "Delete locally…",
                      (d, w) ->
                          new AlertDialog.Builder(activity)
                              .setTitle("Delete local data only?")
                              .setMessage(
                                  "Permanently remove the session, logs and export links? Any"
                                      + " remaining copies in Files will stay there.")
                              .setNegativeButton("Cancel", null)
                              .setPositiveButton("Delete locally", (x, y) -> delete(folder, true))
                              .show())
                  .show();
              break;
            case INCOMPLETE:
              render();
              actions.details(
                  "Deletion incomplete",
                  "Some files may already be gone. Check storage access, then retry from"
                      + " Sessions.");
              break;
          }
        });
    if (RecordingDeletion.busy(folder)) render();
  }

  private void open(File folder) {
    if (selectedSession != null) return;
    activity.startActivity(
        new android.content.Intent(activity, SessionActivity.class)
            .putExtra("session", folder.getName()));
  }

  private LinearLayout player(File wav, JSONObject manifest) {
    PlayerRow r = new PlayerRow();
    String base = wav.getName().replace(".wav", "");
    File m4a = new File(wav.getParent(), base + ".m4a"),
        opus = new File(wav.getParent(), base + ".webm");
    r.file = m4a.isFile() ? m4a : opus.isFile() ? opus : wav;
    try (WavFile.Reader info = new WavFile.Reader(wav)) {
      r.duration = info.frames * 1000 / info.rate;
    } catch (Exception ignored) {
    }
    LinearLayout c = Ui.column(activity);
    c.setPadding(0, dp(selectedSession == null ? 4 : 14), 0, dp(selectedSession == null ? 4 : 14));
    String label = base;
    if (base.equals("mix")) label = "Mono mix";
    if (base.equals("carrier_mix")) label = "Carrier mix · strong normalization";
    try {
      if (!base.equals("mix")) label = Source.get(base.replaceFirst("_\\d+$", "")).title;
    } catch (Exception ignored) {
    }
    JSONArray saved = manifest.optJSONArray("tracks");
    if (saved != null)
      for (int i = 0; i < saved.length(); i++) {
        JSONObject track = saved.optJSONObject(i);
        if (track != null && wav.getName().equals(track.optString("file")))
          label = track.optString("title", label);
      }
    c.addView(
        text(
            label + " · " + (r.file.equals(m4a) ? "M4A" : r.file.equals(opus) ? "Opus" : "WAV"),
            14,
            Ui.INK));
    LinearLayout line = Ui.row(activity);
    r.play = Ui.icon(activity, "▶", "Play " + label, () -> PlaybackService.play(activity, r.file));
    line.addView(r.play, new LinearLayout.LayoutParams(dp(48), dp(48)));
    r.wave =
        new PlaybackWaveform(
            activity,
            wav,
            fraction -> {
              int ms = (int) (r.duration * fraction);
              if (PlaybackService.instance != null && r.file.equals(PlaybackService.file))
                PlaybackService.instance.seek(ms);
              else {
                PlaybackService.play(activity, r.file);
                ScopeApp.MAIN.postDelayed(
                    new Runnable() {
                      int tries;

                      public void run() {
                        if (PlaybackService.ready
                            && r.file.equals(PlaybackService.file)
                            && PlaybackService.instance != null) PlaybackService.instance.seek(ms);
                        else if (tries++ < 30) ScopeApp.MAIN.postDelayed(this, 100);
                      }
                    },
                    100);
              }
            });
    LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, dp(54), 1);
    wp.leftMargin = dp(10);
    line.addView(r.wave, wp);
    c.addView(line);
    LinearLayout times = Ui.row(activity);
    r.elapsed = text("0:00", 13, Ui.MUTED);
    times.addView(r.elapsed, new LinearLayout.LayoutParams(0, -2, 1));
    times.addView(text(clock(r.duration), 13, Ui.MUTED));
    c.addView(times);
    LinearLayout tools = Ui.row(activity);
    MaterialButton back =
        Ui.button(
            activity,
            "−10 s",
            false,
            () -> {
              if (PlaybackService.instance != null && r.file.equals(PlaybackService.file))
                PlaybackService.instance.seek(PlaybackService.position - 10000);
            });
    MaterialButton forward =
        Ui.button(
            activity,
            "+10 s",
            false,
            () -> {
              if (PlaybackService.instance != null && r.file.equals(PlaybackService.file))
                PlaybackService.instance.seek(PlaybackService.position + 10000);
            });
    r.speed =
        Ui.button(
            activity,
            "1×",
            false,
            () -> {
              if (PlaybackService.instance != null) PlaybackService.instance.changeSpeed();
            });
    for (MaterialButton b : new MaterialButton[] {back, forward, r.speed}) {
      LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
      p.setMargins(dp(3), 0, dp(3), 0);
      tools.addView(b, p);
    }
    if (selectedSession != null) c.addView(tools);
    players.add(r);
    return c;
  }

  public void update() {
    if (revision != RecordingDeletion.revision || clock24 != TimeDisplay.twentyFour()) {
      render();
      return;
    }
    for (PlayerRow r : players) {
      boolean current = r.file.equals(PlaybackService.file);
      r.play.setText(current && PlaybackService.playing ? "Ⅱ" : "▶");
      r.play.setContentDescription(
          (current && PlaybackService.playing ? "Pause " : "Play ") + r.file.getName());
      r.wave.progress(
          current ? (float) PlaybackService.position / Math.max(1, PlaybackService.duration) : 0);
      r.elapsed.setText(current ? clock(PlaybackService.position) : "0:00");
      r.speed.setText(PlaybackService.speed + "×");
    }
  }

  private static long sessionTime(File folder) {
    try {
      if (folder.getName().startsWith("self-test-"))
        return Long.parseLong(folder.getName().substring(10));
      return new java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US)
          .parse(folder.getName())
          .getTime();
    } catch (Exception e) {
      return folder.lastModified();
    }
  }

  private String recordedAt(File folder, JSONObject manifest) {
    return TimeDisplay.date(manifest.optLong("timestampUnixMs", sessionTime(folder)));
  }

  private void rename(File folder) {
    if (CaptureService.stopping) {
      actions.details(
          "Finishing recording",
          "Wait for the saved-file notification before renaming this session.");
      return;
    }
    EditText name = new EditText(activity);
    name.setTextSize(Ui.sp(14));
    name.setTextColor(Ui.INK);
    name.setHint("Session name");
    name.setSingleLine(true);
    try {
      name.setText(
          new JSONObject(Exports.read(new File(folder, "session.json"))).optString("label", ""));
    } catch (Exception ignored) {
    }
    name.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(60)});
    new AlertDialog.Builder(activity)
        .setTitle("Rename recording")
        .setView(name)
        .setPositiveButton(
            "Save",
            (dialog, which) -> {
              String label = name.getText().toString().trim();
              if (label.isEmpty()) return;
              ScopeApp.ARCHIVES.execute(
                  () -> {
                    try {
                      if (!available(folder)) return;
                      File metadata = new File(folder, "session.json");
                      JSONObject manifest = new JSONObject(Exports.read(metadata));
                      manifest.put("label", label);
                      manifest.put("automaticLabel", false);
                      JSONArray tracks = manifest.optJSONArray("tracks");
                      if (tracks != null)
                        for (int i = 0; i < tracks.length(); i++) {
                          JSONObject track = tracks.getJSONObject(i);
                          if (!track.has("publicUri")) continue;
                          android.net.Uri uri = android.net.Uri.parse(track.getString("publicUri"));
                          String ext = "wav";
                          try (android.database.Cursor cursor =
                              activity
                                  .getContentResolver()
                                  .query(
                                      uri,
                                      new String[] {
                                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME
                                      },
                                      null,
                                      null,
                                      null)) {
                            if (cursor != null && cursor.moveToFirst()) {
                              String old = cursor.getString(0);
                              ext = old.substring(old.lastIndexOf('.') + 1);
                            }
                          }
                          android.net.Uri renamed =
                              PublicRecordings.rename(
                                  uri,
                                  PublicRecordings.name(
                                      folder,
                                      label,
                                      track.optString("title", track.optString("id")),
                                      i,
                                      ext));
                          track.put("publicUri", renamed.toString());
                          try (FileWriter out = new FileWriter(metadata)) {
                            out.write(manifest.toString(2));
                          }
                        }
                      if (manifest.has("publicMetadataUri")) {
                        android.net.Uri meta =
                            android.net.Uri.parse(manifest.getString("publicMetadataUri"));
                        android.net.Uri renamed =
                            PublicRecordings.rename(
                                meta,
                                folder.getName()
                                    + "_"
                                    + label.replaceAll("[^a-zA-Z0-9 -]", "_")
                                    + ".metadata.json");
                        manifest.put("publicMetadataUri", renamed.toString());
                        try (FileWriter out = new FileWriter(metadata)) {
                          out.write(manifest.toString(2));
                        }
                        try (java.io.OutputStream out =
                            activity.getContentResolver().openOutputStream(renamed, "wt")) {
                          if (out != null)
                            out.write(
                                manifest
                                    .toString(2)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                      }
                      try (FileWriter out = new FileWriter(metadata)) {
                        out.write(manifest.toString(2));
                      }
                      ScopeApp.MAIN.post(this::render);
                    } catch (Exception e) {
                      Notices.sessionError(
                          folder, "Rename needs attention", e.toString(), "library");
                    }
                  });
            })
        .setNegativeButton("Cancel", null)
        .show();
  }

  public static String clock(long ms) {
    long s = ms / 1000;
    return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
  }
}
