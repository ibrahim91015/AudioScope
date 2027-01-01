package dev.audioscope;

import static dev.audioscope.SpeakrAccount.prefs;
import static dev.audioscope.SpeakrQueue.db;
import static java.nio.charset.StandardCharsets.UTF_8;

import android.test.InstrumentationTestCase;
import java.io.*;
import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** Uses an isolated emulator, generated PCM, and an in-memory Speakr endpoint. */
@SuppressWarnings("deprecation")
public class SpeakrChunkTest extends InstrumentationTestCase {
  private int count, created, polls, patches, currentFolder;
  private boolean auditing, deleted, hasFolder;
  private String notes = "My own notes";
  private long length, received;
  private String expected, form;
  private boolean finalized, linked, participant;
  private MessageDigest joined;

  private final class Endpoint extends HttpsURLConnection {
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    String answer = "{}";

    Endpoint(URL url) {
      super(url);
    }

    // HttpURLConnection's base mock rejects PATCH. Check Android's real HTTPS implementation
    // (without connecting or sending anything), then mirror its method in this fake endpoint.
    public void setRequestMethod(String verb) throws java.net.ProtocolException {
      if (!"PATCH".equals(verb)) {
        super.setRequestMethod(verb);
        return;
      }
      try {
        android.net.Network network =
            ScopeApp.app.getSystemService(android.net.ConnectivityManager.class).getActiveNetwork();
        HttpsURLConnection actual =
            (HttpsURLConnection)
                (network == null ? url.openConnection() : network.openConnection(url));
        actual.setRequestMethod(verb);
        method = actual.getRequestMethod();
        actual.disconnect();
      } catch (IOException e) {
        throw new java.net.ProtocolException(e.toString());
      }
    }

    public void connect() {}

    public void disconnect() {}

    public boolean usingProxy() {
      return false;
    }

    public String getCipherSuite() {
      return "";
    }

    public Certificate[] getLocalCertificates() {
      return null;
    }

    public Certificate[] getServerCertificates() {
      return null;
    }

    public OutputStream getOutputStream() {
      return body;
    }

    public InputStream getInputStream() {
      return new ByteArrayInputStream(answer.getBytes(UTF_8));
    }

    public int getResponseCode() throws IOException {
      if (responseCode < 0) responseCode = reply();
      return responseCode;
    }

    int reply() throws IOException {
      String path = url.getPath();
      assertEquals("Bearer fixture", getRequestProperty("Authorization"));
      assertEquals("gateway", getRequestProperty("P-Access-Token"));
      try {
        if (path.equals("/api/v1/recordings")) {
          assertTrue(url.getQuery().contains("page=1"));
          JSONArray rows = new JSONArray();
          if (!deleted)
            rows.put(
                new JSONObject()
                    .put("id", 94)
                    .put("folder_id", currentFolder)
                    .put("title", "New name")
                    .put("folder", new JSONObject().put("name", "Moved"))
                    .put("external_refs", new JSONArray().put(SpeakrMetadata.reference(expected))));
          answer =
              new JSONObject()
                  .put("pagination", new JSONObject().put("page", 1).put("has_next", false))
                  .put("recordings", rows)
                  .toString();
          return 200;
        }
        if (path.equals("/api/v1/recordings/94")) {
          if (deleted) return 404;
          if (method.equals("PATCH")) {
            JSONObject update = new JSONObject(body.toString("UTF-8"));
            assertFalse(update.has("title"));
            assertFalse(update.has("participants"));
            currentFolder = update.getInt("folder_id");
            assertEquals(91, currentFolder);
            assertFalse(update.has("meeting_date"));
            notes = update.getString("notes");
            patches++;
            answer = "{\"success\":true}";
          } else
            answer =
                new JSONObject()
                    .put("id", 94)
                    .put("folder_id", currentFolder)
                    .put("title", "New name")
                    .put("meeting_date", "2020-01-01")
                    .put("participants", "Edited")
                    .put("notes", notes)
                    .put("external_refs", new JSONArray().put(SpeakrMetadata.reference(expected)))
                    .toString();
          return 200;
        }
        if (path.equals("/api/v1/recordings/12/status")) {
          answer = "{\"processing_stage\":\"assembling\",\"progress\":{\"fraction\":0.45}}";
          return 200;
        }
        if (path.equals("/api/v1/recordings/upload")) {
          String multipart = body.toString("UTF-8");
          assertTrue(multipart.contains("Caller"));
          assertTrue(multipart.contains("file_last_modified"));
          assertTrue(multipart.contains("folder_id"));
          assertTrue(multipart.contains("RIFF"));
          assertTrue(multipart.contains(expected));
          answer = "{\"id\":13}";
          return 201;
        }
        if (path.equals("/api/v1/folders") && auditing) {
          if (method.equals("POST")) {
            assertFalse(hasFolder);
            hasFolder = true;
            assertEquals("AudioScope", new JSONObject(body.toString("UTF-8")).getString("name"));
            answer = "{\"id\":91,\"name\":\"AudioScope\",\"group_id\":null}";
            return 201;
          }
          answer =
              "[{\"id\":90,\"name\":\"AudioScope\",\"group_id\":3},{\"id\":93,\"name\":\"Trips\"}"
                  + (hasFolder ? ",{\"id\":91,\"name\":\"AudioScope\"}" : "")
                  + "]";
          return 200;
        }
        if (path.equals("/api/v1/folders")) {
          answer = "[{\"id\":43,\"name\":\"Test\"}]";
          return 200;
        }
        if (path.equals("/upload/session")) {
          created++;
          JSONObject data = new JSONObject(body.toString("UTF-8"));
          assertEquals(length, data.getLong("total_bytes"));
          assertFalse(data.getString("filename").contains("Private"));
          answer =
              "{\"session_id\":\"mock\",\"kind\":\"sliced_upload\",\"status\":\"recording\",\"max_chunk_bytes\":4194304}";
          return 201;
        }
        if (path.startsWith("/upload/session/mock/chunks/")) {
          assertEquals("POST", method);
          assertEquals("application/octet-stream", getRequestProperty("Content-Type"));
          assertEquals("/upload/session/mock/chunks/" + (++count), path);
          assertEquals(Math.min(length - received, 4194304L), (long) body.size());
          received += body.size();
          joined.update(body.toByteArray());
          if (count == 3) throw new IOException("lost acknowledgement");
          return 204;
        }
        if (path.equals("/upload/session/mock")) {
          answer =
              new JSONObject()
                  .put(
                      "status",
                      finalized ? (polls++ == 0 ? "finalizing" : "finalized") : "recording")
                  .put("kind", "sliced_upload")
                  .put("chunk_count", count)
                  .put("bytes_received", received)
                  .put("upload_total_bytes", length)
                  .put("finalized_recording_id", finalized ? 12 : 0)
                  .toString();
          return 200;
        }
        if (path.equals("/upload/session/mock/finalize-upload")) {
          assertEquals(length, received);
          assertEquals(expected, SpeakrApi.digest(joined.digest()));
          form = body.toString("UTF-8");
          finalized = true;
          answer = "{\"id\":12}";
          return 202;
        }
        if (path.equals("/api/v1/recordings/12")) {
          if (method.equals("PATCH"))
            participant =
                "Caller".equals(new JSONObject(body.toString("UTF-8")).getString("participants"));
          return 200;
        }
        if (path.equals("/api/v1/recordings/12/external-refs")) {
          linked = expected.equals(new JSONObject(body.toString("UTF-8")).getString("ref"));
          return 201;
        }
        fail("Unexpected endpoint " + path);
        return 500;
      } catch (JSONException e) {
        throw new IOException(e);
      }
    }
  }

  public void testResumeAndMetadata() throws Exception {
    assertTrue(
        android.os.Build.MODEL.contains("sdk") || android.os.Build.FINGERPRINT.contains("generic"));
    assertFalse(prefs().contains("sealed"));
    assertEquals(0L, db().value("SELECT count(*) FROM files"));
    File folder = new File(ScopeApp.sessions(), "chunk-test-" + System.nanoTime());
    assertTrue(folder.mkdir());
    File audio = new File(folder, "mix.wav"), manifest = new File(folder, "session.json");
    try {
      prefs()
          .edit()
          .putBoolean("enabled", true)
          .putBoolean("identity", false)
          .putBoolean("titles", false)
          .putString("destination", "Test")
          .commit();
      try (FileOutputStream out = new FileOutputStream(manifest)) {
        out.write(
            ("{\"completed\":true,\"automatic\":true,\"label\":\"Private\",\"call\":{\"contact\":\"Caller\",\"direction\":\"in\",\"number\":\"5551234\"},"
                 + "\"tracks\":[{\"id\":\"mic\",\"sampleRate\":8000,\"publicUri\":\"content://private\"}]}")
                .getBytes(UTF_8));
      }
      try (WavFile wav = new WavFile(audio, 8000, 1)) {
        byte[] buf = new byte[1000000];
        for (int i = 0; i < 100; i++) {
          buf[0] = (byte) i;
          wav.write(buf, buf.length);
        }
      }
      length = audio.length();
      assertTrue(length > 99000000);
      joined = MessageDigest.getInstance("SHA-256");
      prefs().edit().putInt("limit", 25).putLong("since", 0).commit();
      new SpeakrScan(false).mix(folder, false);
      new SpeakrScan(true).mix(folder, true);
      assertEquals(0L, db().value("SELECT count(*) FROM files"));
      new SpeakrScan(false).mix(folder, true);
      SpeakrQueue.Item item = db().next();
      assertTrue(item.individual);
      try (InputStream in = item.open()) {
        expected = SpeakrApi.transfer(in, null, n -> {});
      }
      SpeakrMetadata basic = new SpeakrMetadata(item);
      String notes = basic.fields(expected).get("notes");
      assertFalse(notes.contains("5551234"));
      assertFalse(notes.contains("Caller"));
      assertFalse(notes.contains("Private"));
      assertTrue(notes.contains("8000"));
      assertEquals(6250000L, basic.duration);
      prefs().edit().putBoolean("identity", true).commit();
      SpeakrAccount account =
          new SpeakrAccount(
              new JSONObject()
                  .put("url", "https://example.invalid")
                  .put("apiKey", "fixture")
                  .put("tokenId", "test")
                  .put("accessToken", "gateway"));
      SpeakrApi api = new SpeakrApi(account, Endpoint::new);
      try {
        api.send(item, expected, new SpeakrMetadata(item), (n, phase) -> {});
        fail("Expected a dropped acknowledgement");
      } catch (IOException e) {
        assertEquals("lost acknowledgement", e.getMessage());
      }
      item = db().next();
      assertFalse(item.checkpoint.isEmpty());
      assertEquals(3, count);
      java.util.List<String> phases = new java.util.ArrayList<>();
      SpeakrApi.Stage progress =
          new SpeakrApi.Stage() {
            public void check(long bytes, String label) {
              if (!phases.contains(label)) phases.add(label);
            }

            public void server(long bytes, String label, long since, int percent) {
              phases.add(label + " " + percent);
            }
          };
      JSONObject receipt =
          new SpeakrApi(account, Endpoint::new)
              .send(item, expected, new SpeakrMetadata(item), progress);
      assertTrue(phases.contains("Uploading chunk 4 of 24"));
      assertTrue(phases.contains("Confirming chunk 24 of 24"));
      assertTrue(phases.toString(), phases.contains("Assembling audio · 24 chunks received 45"));
      assertEquals(-1, SpeakrApi.serverPercent(new JSONObject()));
      assertEquals(
          25, SpeakrApi.serverPercent(new JSONObject("{\"progress\":{\"done\":2,\"total\":8}}")));
      assertEquals(12, receipt.getLong("id"));
      assertEquals(1, created);
      assertTrue(linked);
      assertTrue(participant);
      assertTrue(form.contains("5551234"));
      assertTrue(form.contains("folder_id\"\r\n\r\n43"));
      assertTrue(form.contains("file_last_modified"));
      assertTrue(form.contains(expected));
      assertFalse(form.contains("content://"));
      // A retry after assembly must complete metadata without uploading the audio again.
      int before = count;
      linked = false;
      item = db().next();
      assertEquals(expected, SpeakrApi.pendingHash(item));
      api.send(item, expected, new SpeakrMetadata(item), (n, phase) -> {});
      assertTrue(linked);
      assertEquals(before, count);
      assertEquals(1, created);
      db().finish(item, expected, 12, false);
      assertEquals(0L, db().value("SELECT count(*) FROM files WHERE checkpoint<>''"));
      try (WavFile small = new WavFile(audio, 8000, 1)) {
        small.write(new byte[16000], 16000);
      }
      db().add(
              "mix:" + folder.getName(),
              audio.getPath(),
              "Private.wav",
              audio.length(),
              audio.lastModified(),
              1700000000000L,
              true);
      item = db().next();
      try (InputStream in = item.open()) {
        expected = SpeakrApi.transfer(in, null, n -> {});
      }
      assertEquals(
          13, api.send(item, expected, new SpeakrMetadata(item), (n, phase) -> {}).getInt("id"));
      assertEquals(1, created);
      db().finish(item, expected, 13, false);
      auditing = true;
      prefs()
          .edit()
          .remove("destination")
          .putString("sealed", "offline-fixture")
          .putBoolean("wifi", false)
          .commit();
      for (int i = 0; i < 2; i++) {
        java.util.Map<String, String> fields = new java.util.HashMap<>();
        api.route(item, fields);
        assertEquals("91", fields.get("folder_id"));
      }
      assertTrue(hasFolder);
      assertEquals(
          "Trips",
          SpeakrScan.destinationName("content://example.invalid/tree/primary%3AMusic%2FTrips"));
      new SpeakrMaintenance(false).execute(api);
      SpeakrQueue.Item moved = db().list("Uploaded", 1, 0).get(0);
      assertEquals(94L, moved.remote);
      assertTrue(moved.message.contains("New name") && moved.message.contains("Moved"));
      new SpeakrMaintenance(true).execute(api);
      new SpeakrMaintenance(true).execute(api);
      assertEquals(1, patches);
      assertTrue(this.notes.startsWith("My own notes\n\nAudioScope"));
      assertTrue(this.notes.contains(expected));
      deleted = true;
      new SpeakrMaintenance(false).execute(api);
      assertEquals(0L, db().list("Review", 1, 0).get(0).remote);
      assertNull(db().next());
    } finally {
      db().change("DELETE FROM files WHERE uri=?", audio.getPath());
      prefs().edit().clear().commit();
      audio.delete();
      manifest.delete();
      folder.delete();
    }
  }
}
