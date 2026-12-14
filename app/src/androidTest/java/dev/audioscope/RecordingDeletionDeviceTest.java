package dev.audioscope;

import android.app.*;
import android.net.Uri;
import android.test.InstrumentationTestCase;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.*;

@SuppressWarnings("deprecation")
public class RecordingDeletionDeviceTest extends InstrumentationTestCase {
  private File makeSession(long now) throws Exception {
    File folder =
        new File(ScopeApp.sessions(), ClockText.file(now, true, java.time.ZoneId.systemDefault()));
    assertTrue(folder.mkdir());
    try (WavFile wav = new WavFile(new File(folder, "mic.wav"), 48000, 1)) {
      byte[] pcm = new byte[96000];
      new Random(now).nextBytes(pcm);
      wav.write(pcm, pcm.length);
    }
    JSONObject data =
        new JSONObject()
            .put("session", folder.getName())
            .put("app", "AudioScope")
            .put("label", "Generated deletion test")
            .put("timestampUnixMs", now)
            .put("saveTree", "")
            .put("publicFiles", true)
            .put(
                "tracks",
                new JSONArray()
                    .put(
                        new JSONObject()
                            .put("file", "mic.wav")
                            .put("id", "mic")
                            .put("title", "Microphone")
                            .put("codec", "WAV")
                            .put("frames", 48000)
                            .put("sampleRate", 48000)));
    write(new File(folder, "session.json"), data.toString());
    return folder;
  }

  private void write(File file, String data) throws Exception {
    try (FileWriter writer = new FileWriter(file)) {
      writer.write(data);
    }
  }

  private Uri publish(File folder) throws Exception {
    assertEquals(1, PublicRecordings.publish(folder));
    return Uri.parse(
        new JSONObject(Exports.read(new File(folder, "session.json")))
            .getJSONArray("tracks")
            .getJSONObject(0)
            .getString("publicUri"));
  }

  public void testCustomFolderAudioAndMetadata() throws Exception {
    String tree = ScopeApp.prefs().getString("saveTree", "");
    if (!tree.endsWith("%2FAudioScopeTest")) return; // Dedicated emulator fixture only.
    File folder = makeSession(System.currentTimeMillis());
    File manifest = new File(folder, "session.json");
    write(
        manifest,
        new JSONObject(Exports.read(manifest))
            .put("saveTree", tree)
            .put("publicMetadata", true)
            .toString());
    Uri audio = publish(folder);
    assertEquals("com.android.externalstorage.documents", audio.getAuthority());
    Uri metadata = Uri.parse(new JSONObject(Exports.read(manifest)).getString("publicMetadataUri"));
    assertEquals(RecordingDeletion.Result.DELETED, RecordingDeletion.remove(folder, false));
    for (Uri uri : Arrays.asList(audio, metadata)) {
      try (InputStream ignored = ScopeApp.app.getContentResolver().openInputStream(uri)) {
        fail("Export must be gone");
      } catch (FileNotFoundException expected) {
      }
    }
  }

  private android.view.View find(android.view.View view, String label) {
    if (view instanceof android.widget.Button
        && label.contentEquals(((android.widget.Button) view).getText())) return view;
    if (view instanceof android.view.ViewGroup) {
      android.view.ViewGroup group = (android.view.ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        android.view.View v = find(group.getChildAt(i), label);
        if (v != null) return v;
      }
    }
    return null;
  }

  private void press(String label) throws Exception {
    for (int tries = 0; tries < 50; tries++) {
      android.view.accessibility.AccessibilityNodeInfo root =
          getInstrumentation().getUiAutomation().getRootInActiveWindow();
      if (root != null)
        for (android.view.accessibility.AccessibilityNodeInfo node :
            root.findAccessibilityNodeInfosByText(label)) {
          if (label.contentEquals(String.valueOf(node.getText()))
              && node.isClickable()
              && node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            return;
        }
      Thread.sleep(100);
    }
    fail("No dialog action " + label);
  }

  public void testConfirmCancelAndPlayingTrack() throws Exception {
    File folder = makeSession(System.currentTimeMillis());
    Activity a =
        getInstrumentation()
            .startActivitySync(
                new android.content.Intent(ScopeApp.app, SessionActivity.class)
                    .putExtra("session", folder.getName())
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
    android.view.View button = find(a.getWindow().getDecorView(), "Delete recording");
    assertNotNull(button);
    getInstrumentation().runOnMainSync(button::performClick);
    press("Cancel");
    Thread.sleep(400);
    assertTrue(folder.exists());
    File track = new File(folder, "mic.wav");
    getInstrumentation().runOnMainSync(() -> PlaybackService.play(a, track));
    for (int i = 0; i < 40 && !PlaybackService.ready; i++) Thread.sleep(100);
    assertEquals(track, PlaybackService.file);
    getInstrumentation().runOnMainSync(button::performClick);
    press("Delete");
    for (int i = 0; i < 120 && !a.isFinishing(); i++) Thread.sleep(100);
    assertTrue(a.isFinishing());
    assertFalse(folder.exists());
    assertNull(PlaybackService.file);
  }

  public void testPublicDeletionAndSiblingIsolation() throws Exception {
    long now = System.currentTimeMillis();
    File folder = makeSession(now), sibling = makeSession(now + 500);
    String id = folder.getName();
    Uri uri = publish(folder);
    ScopeApp.sessionLog(folder, "INFO", "Bookmark: delete this");
    ScopeApp.sessionLog(sibling, "INFO", "Bookmark: keep this");
    File siblingLog = new File(sibling, "events.log");
    write(siblingLog, ScopeApp.logText(""));
    File otherZip = Exports.zip(sibling);
    write(new File(folder, "mic.wav.peaks"), "test");
    write(new File(folder, "mic.wav.timestamps.jsonl"), "test");
    File zip = Exports.zip(folder);
    File report = new File(ScopeApp.app.getExternalFilesDir(null), "diagnostics-" + now + ".txt");
    write(report, ScopeApp.diagnosticHistory());
    assertTrue(Exports.read(report).contains(id));
    Notices.sessionEvent(folder, "Bookmark added", "delete this", "record");
    Notices.sessionEvent(sibling, "Recording saved", "keep this", "library");
    Thread.sleep(400);
    assertEquals(RecordingDeletion.Result.DELETED, RecordingDeletion.remove(folder, false));
    assertFalse(folder.exists());
    assertFalse(zip.exists());
    assertFalse(otherZip.exists());
    assertTrue(new File(sibling, "mic.wav").length() > 44);
    assertTrue(Exports.read(siblingLog).contains("keep this"));
    assertFalse(Exports.read(siblingLog).contains(id));
    assertFalse(Exports.read(report).contains(id));
    assertFalse(ScopeApp.logText("").contains(id));
    assertFalse(ScopeApp.diagnosticHistory().contains(id));
    String history = ScopeApp.prefs().getString("noticeHistory", "");
    assertFalse(history.contains(id));
    assertTrue(history.contains(sibling.getName()));
    Thread.sleep(300);
    for (android.service.notification.StatusBarNotification n :
        ScopeApp.app.getSystemService(NotificationManager.class).getActiveNotifications())
      assertFalse(id.equals(n.getNotification().extras.getString("audioscope.session")));
    try (android.database.Cursor c =
        ScopeApp.app.getContentResolver().query(uri, new String[] {"_id"}, null, null, null)) {
      assertNotNull(c);
      assertFalse(c.moveToFirst());
    }
    assertEquals(RecordingDeletion.Result.DELETED, RecordingDeletion.remove(sibling, false));
    assertTrue(report.delete());
  }

  public void testReplacedExportIsPreservedAndRetryWorks() throws Exception {
    File folder = makeSession(System.currentTimeMillis());
    Uri uri = publish(folder);
    try (OutputStream out = ScopeApp.app.getContentResolver().openOutputStream(uri, "wt")) {
      out.write(new byte[] {4, 5, 6});
    }
    assertEquals(RecordingDeletion.Result.EXPORT_BLOCKED, RecordingDeletion.remove(folder, false));
    assertTrue(new File(folder, "mic.wav").exists());
    assertEquals(1, ScopeApp.app.getContentResolver().delete(uri, null, null));
    assertEquals(RecordingDeletion.Result.DELETED, RecordingDeletion.remove(folder, false));
  }

  public void testCorruptManifestAndRetryWhenNoAudioLeft() throws Exception {
    File folder = makeSession(System.currentTimeMillis());
    write(new File(folder, "session.json"), "broken");
    assertEquals(RecordingDeletion.Result.EXPORT_BLOCKED, RecordingDeletion.remove(folder, false));
    assertTrue(new File(folder, "mic.wav").exists());
    assertEquals(RecordingDeletion.Result.LOCAL_ONLY, RecordingDeletion.remove(folder, true));
    assertFalse(folder.exists());
    File partial = makeSession(System.currentTimeMillis() + 1);
    assertTrue(new File(partial, ".deleting").createNewFile());
    assertTrue(new File(partial, "mic.wav").delete());
    assertEquals(RecordingDeletion.Result.DELETED, RecordingDeletion.remove(partial, false));
    assertFalse(partial.exists());
    assertEquals(
        RecordingDeletion.Result.INCOMPLETE, RecordingDeletion.remove(ScopeApp.sessions(), true));
  }
}
