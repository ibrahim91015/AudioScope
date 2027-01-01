package dev.audioscope;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.net.Network;
import java.io.*;
import java.net.*;
import java.security.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

final class SpeakrApi {
  static class Problem extends IOException {
    final boolean retry;

    Problem(String message, boolean retry) {
      super(message);
      this.retry = retry;
    }
  }

  private final SpeakrAccount account;

  interface Connection {
    HttpsURLConnection open(URL url) throws IOException;
  }

  private final Connection connection;
  volatile HttpsURLConnection active;
  volatile boolean stopped;

  SpeakrApi(SpeakrAccount a, Network n) {
    this(
        a,
        url -> {
          if (n == null) throw new InterruptedIOException();
          return (HttpsURLConnection) n.openConnection(url);
        });
  }

  SpeakrApi(SpeakrAccount a, Connection c) {
    account = a;
    connection = c;
  }

  void cancel() {
    stopped = true;
    HttpsURLConnection c = active;
    if (c != null) ScopeApp.IO.execute(c::disconnect);
  }

  private HttpsURLConnection open(String path) throws IOException {
    if (stopped) throw new InterruptedIOException();
    HttpsURLConnection c =
        connection.open(
            new URL(account.url + (path.startsWith("upload/session") ? "/" : "/api/v1/") + path));
    active = c;
    c.setUseCaches(false);
    c.setInstanceFollowRedirects(false);
    c.setConnectTimeout(15000);
    c.setReadTimeout(90000);
    c.setRequestProperty("Accept", "application/json");
    c.setRequestProperty("Authorization", "Bearer " + account.key);
    if (!account.tokenId.isEmpty()) {
      c.setRequestProperty("P-Access-Token-Id", account.tokenId);
      c.setRequestProperty("P-Access-Token", account.access);
    }
    if (stopped) throw new InterruptedIOException();
    return c;
  }

  private Object read(HttpsURLConnection c) throws Exception {
    boolean slice = c.getURL().getPath().contains("/upload/session");
    int status = c.getResponseCode();
    if (slice && status == 403)
      throw new Problem(
          "Speakr refused chunk uploads. Check the gateway and session permissions. Speakr 0.12.21"
              + " to 0.12.22 requires a full token for this route.",
          false);
    if (slice && status == 404)
      throw new Problem(
          "Speakr upload session unavailable. Check your server version and gateway.", false);
    if (status == 507)
      throw new Problem(
          "Speakr storage or in-progress upload quota reached. Free space or retry after other"
              + " files finish.",
          false);
    if (slice && status == 409)
      throw new Problem("Speakr chunk state changed. Checking progress again.", true);
    if (status == 401 || status == 403)
      throw new Problem("Access denied. Check both tokens and Speakr permissions.", false);
    if (status >= 300 && status < 400)
      throw new Problem("Redirect refused. Check the HTTPS address and Pangolin.", false);
    if (status == 413) throw new Problem("File exceeds the proxy or Speakr upload limit.", false);
    if (status < 200 || status >= 300)
      throw new Problem(
          "Speakr returned HTTP " + status + ".", status >= 500 || status == 429 || status == 408);
    try (InputStream in = c.getInputStream()) {
      byte[] data = in.readNBytes(2 * 1024 * 1024);
      try {
        return new JSONTokener(new String(data, UTF_8)).nextValue();
      } catch (JSONException e) {
        throw new Problem(
            "Unexpected response. Check your server address and sign-in gateway.", false);
      }
    }
  }

  private JSONObject response(HttpsURLConnection c) throws Exception {
    Object value = read(c);
    if (value instanceof JSONObject obj) return obj;
    throw new Problem("Expected a Speakr response. Check your gateway.", false);
  }

  private JSONObject get(String path) throws Exception {
    HttpsURLConnection c = open(path);
    try {
      return response(c);
    } finally {
      c.disconnect();
    }
  }

  String verify() throws Exception {
    JSONArray scopes = get("tokens/current").getJSONArray("scopes");
    Set<String> grants = new HashSet<>();
    for (int i = 0; i < scopes.length(); i++) grants.add(scopes.getString(i));
    if (!grants.contains("full") && !(grants.contains("read") && grants.contains("upload")))
      throw new Problem("Speakr needs read and upload permissions.", false);
    return account.url + " · account " + get("users/me").getLong("id");
  }

  long find(String hash, String system) throws Exception {
    JSONArray items =
        get("recordings?external_system=" + system + "&external_ref=" + hash)
            .getJSONArray("recordings");
    for (int i = 0; i < items.length(); i++) {
      JSONObject r = items.getJSONObject(i);
      JSONArray refs = r.optJSONArray("external_refs");
      if (refs == null) continue;
      for (int j = 0; j < refs.length(); j++) {
        JSONObject ref = refs.getJSONObject(j);
        if (hash.equals(ref.optString("ref")) && system.equals(ref.optString("system")))
          return r.getLong("id");
      }
    }
    return 0;
  }

  static String digest(byte[] hash) {
    StringBuilder b = new StringBuilder();
    for (byte v : hash)
      b.append(Character.forDigit((v & 255) >> 4, 16)).append(Character.forDigit(v & 15, 16));
    return b.toString();
  }

  interface Progress {
    void check(long bytes) throws IOException;
  }

  static String transfer(InputStream in, OutputStream out, Progress progress) throws Exception {
    MessageDigest hash = MessageDigest.getInstance("SHA-256");
    byte[] buf = new byte[131072];
    int n;
    long total = 0;
    while ((n = in.read(buf)) != -1) {
      progress.check(total);
      hash.update(buf, 0, n);
      if (out != null) out.write(buf, 0, n);
      total += n;
    }
    progress.check(total);
    return digest(hash.digest());
  }

  interface Stage {
    void check(long bytes, String phase) throws IOException;
  }

  JSONObject send(SpeakrQueue.Item item, String hash, SpeakrMetadata meta, Stage stage)
      throws Exception {
    String ext = item.ext();
    String name = meta.filename(hash);
    String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    if (mime == null) mime = "application/octet-stream";
    Map<String, String> fields = meta.fields(hash);
    if (SpeakrSlices.needed(item.size)) return sliced(item, hash, name, mime, fields, stage);
    String boundary = "scope" + UUID.randomUUID().toString().replace("-", "");
    StringBuilder header = form(fields, boundary);
    byte[] first =
        header
            .append("--")
            .append(boundary)
            .append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"")
            .append(name)
            .append("\"\r\nContent-Type: ")
            .append(mime)
            .append("\r\n\r\n")
            .toString()
            .getBytes(UTF_8);
    byte[] last = ("\r\n--" + boundary + "--\r\n").getBytes(UTF_8);
    HttpsURLConnection c = open("recordings/upload");
    try {
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
      c.setFixedLengthStreamingMode(first.length + item.size + last.length);
      try (InputStream in = item.open();
          OutputStream out = c.getOutputStream()) {
        out.write(first);
        if (!transfer(
                in, out, n -> stage.check(n, n == item.size ? "Awaiting receipt" : "Uploading"))
            .equals(hash)) throw new Problem("File changed. Scan again.", false);
        out.write(last);
      }
      JSONObject result = response(c);
      if (result.optLong("id") <= 0)
        throw new Problem("No receipt from Speakr. Retry to check the server.", true);
      return result;
    } finally {
      c.disconnect();
    }
  }

  private static StringBuilder form(Map<String, String> fields, String boundary) {
    StringBuilder data = new StringBuilder();
    for (Map.Entry<String, String> f : fields.entrySet())
      data.append("--")
          .append(boundary)
          .append("\r\nContent-Disposition: form-data; name=\"")
          .append(f.getKey())
          .append("\"\r\n\r\n")
          .append(f.getValue())
          .append("\r\n");
    return data;
  }

  private JSONObject request(String path, String method, String type, byte[] body)
      throws Exception {
    HttpsURLConnection c = open(path);
    try {
      c.setRequestMethod(method);
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", type);
      c.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = c.getOutputStream()) {
        out.write(body);
      }
      return response(c);
    } finally {
      c.disconnect();
    }
  }

  private JSONObject json(String path, String method, JSONObject body) throws Exception {
    return request(path, method, "application/json", body.toString().getBytes(UTF_8));
  }

  private void chunk(String path, int size, SpeakrSlices.Writer writer) throws Exception {
    HttpsURLConnection c = open(path);
    try {
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/octet-stream");
      c.setFixedLengthStreamingMode(size);
      try (OutputStream out = c.getOutputStream()) {
        writer.write(out);
      }
      if (c.getResponseCode() != 204) {
        read(c);
        throw new Problem("Unexpected chunk acknowledgement. Checking progress again.", true);
      }
    } finally {
      c.disconnect();
    }
  }

  private long folder(String name) throws Exception {
    HttpsURLConnection c = open("folders");
    try {
      Object data = read(c);
      if (!(data instanceof JSONArray folders))
        throw new Problem("Cannot read Speakr folders.", false);
      long id = 0;
      for (int i = 0; i < folders.length(); i++) {
        JSONObject f = folders.getJSONObject(i);
        if (!name.equals(f.optString("name"))) continue;
        if (id != 0)
          throw new Problem("Multiple Speakr folders have this name. Use a unique folder.", false);
        id = f.getLong("id");
      }
      if (id <= 0) throw new Problem("Check the exact Speakr folder name before uploading.", false);
      return id;
    } finally {
      c.disconnect();
    }
  }

  private JSONObject status(String path) throws Exception {
    HttpsURLConnection c = open(path);
    try {
      if (c.getResponseCode() == 404 || c.getResponseCode() == 410) return null;
      return response(c);
    } finally {
      c.disconnect();
    }
  }

  // Persist the session before sending any bytes. Only Speakr's GET confirms the next byte
  // after a lost acknowledgement. A placeholder ID is not the final receipt on duplicate replay.
  static String pendingHash(SpeakrQueue.Item item) throws JSONException {
    if (item.checkpoint.isEmpty()) return "";
    JSONObject saved = new JSONObject(item.checkpoint);
    String hash = saved.optString("hash");
    return saved.has("submitted")
            && hash.matches("[0-9a-f]{64}")
            && item.force.equals(saved.optString("nonce"))
        ? hash
        : "";
  }

  private JSONObject sliced(
      SpeakrQueue.Item item,
      String hash,
      String name,
      String mime,
      Map<String, String> fields,
      Stage stage)
      throws Exception {
    SpeakrQueue queue = SpeakrQueue.db();
    String key = fields.get("idempotency_key");
    JSONObject saved =
        item.checkpoint.isEmpty() ? new JSONObject() : new JSONObject(item.checkpoint);
    String session = saved.optString("session");
    JSONObject state = null;
    if (key.equals(saved.optString("key")) && session.matches("[A-Za-z0-9_-]{1,100}")) {
      stage.check(0, "Checking saved chunks");
      state = status("upload/session/" + session);
      if (state != null
          && "finalizing".equals(state.optString("status"))
          && !saved.has("placeholder")
          && state.optLong("finalized_recording_id") > 0) {
        saved.put("placeholder", state.getLong("finalized_recording_id"));
        queue.checkpoint(item, saved.toString());
      }
      if (state == null || Set.of("expired", "aborted").contains(state.optString("status"))) {
        if (saved.has("submitted"))
          throw new Problem(
              "Speakr lost the final receipt. Check the server before uploading another copy.",
              false);
        state = null;
      }
    }
    if (state == null || "recording".equals(state.optString("status"))) {
      String folderName = fields.remove("folder_name");
      if (folderName != null) fields.put("folder_id", Long.toString(folder(folderName)));
    }
    if (state == null) {
      stage.check(0, "Starting chunk upload");
      JSONObject created =
          json(
              "upload/session",
              "POST",
              new JSONObject()
                  .put("filename", name)
                  .put("mime_type", mime)
                  .put("total_bytes", item.size));
      session = created.getString("session_id");
      if (!session.matches("[A-Za-z0-9_-]{1,100}")
          || !"sliced_upload".equals(created.optString("kind")))
        throw new Problem("This Speakr server does not support sliced file uploads.", false);
      saved =
          new JSONObject()
              .put("key", key)
              .put("hash", hash)
              .put("nonce", item.force)
              .put("session", session)
              .put("step", SpeakrSlices.size(created.getLong("max_chunk_bytes")));
      queue.checkpoint(item, saved.toString());
      state =
          created
              .put("chunk_count", 0)
              .put("bytes_received", 0)
              .put("upload_total_bytes", item.size);
    }
    String path = "upload/session/" + session;
    if (!"sliced_upload".equals(state.optString("kind"))
        || state.optLong("upload_total_bytes") != item.size)
      throw new Problem("Speakr session does not match this file.", false);
    if ("recording".equals(state.optString("status"))) {
      int step = saved.getInt("step");
      if (step <= 0) throw new Problem("Invalid chunk size. Scan again.", false);
      long count = state.getLong("chunk_count");
      long received = state.getLong("bytes_received");
      long parts = 1 + (item.size - 1) / step;
      try (InputStream in = item.open()) {
        SpeakrSlices.send(
            in,
            item.size,
            hash,
            step,
            count,
            received,
            (index, bytes, writer) -> chunk(path + "/chunks/" + index, bytes, writer),
            n ->
                stage.check(
                    n, "Uploading chunk " + Math.min(parts, n / step + 1) + " of " + parts));
      } catch (SpeakrSlices.InvalidData changed) {
        queue.checkpoint(item, "");
        throw changed;
      }
      stage.check(item.size, "Finishing upload");
      String boundary = "scope" + UUID.randomUUID().toString().replace("-", "");
      byte[] data =
          form(fields, boundary)
              .append("--")
              .append(boundary)
              .append("--\r\n")
              .toString()
              .getBytes(UTF_8);
      queue.checkpoint(item, saved.put("submitted", System.currentTimeMillis()).toString());
      JSONObject receipt =
          request(
              path + "/finalize-upload", "POST", "multipart/form-data; boundary=" + boundary, data);
      if (receipt.optLong("id") <= 0) throw new Problem("Speakr has not confirmed assembly.", true);
      saved.put("placeholder", receipt.getLong("id"));
      queue.checkpoint(item, saved.toString());
      state = status(path);
    }
    // Poll briefly, then release this worker while the server runs its ingest job.
    for (int i = 0; state != null && "finalizing".equals(state.optString("status")) && i < 6; i++) {
      stage.check(item.size, "Finishing on Speakr");
      Thread.sleep(2000);
      state = status(path);
    }
    stage.check(item.size, "Finishing on Speakr");
    if (state == null)
      throw new Problem("Speakr session unavailable while checking the receipt.", true);
    String result = state.optString("status");
    if (result.equals("finalizing")) {
      if (System.currentTimeMillis() - saved.optLong("submitted", 0) > 86400000L)
        throw new Problem(
            "Speakr is still assembling this file after a day. Check its job queue.", false);
      return null;
    }
    if (!"finalized".equals(result)) {
      queue.checkpoint(item, "");
      throw new Problem(
          "Speakr rejected the assembled file. Check its size limits, processing jobs and free"
              + " space, then retry.",
          false);
    }
    long id = state.optLong("finalized_recording_id");
    if (id <= 0) throw new Problem("Missing final recording ID. Check Speakr.", true);
    long original = saved.optLong("placeholder");
    boolean duplicate = original > 0 && id != original;
    String target = "recordings/" + id;
    // The web session pipeline consumes notes, dates, folder_id and language, but the
    // external reference and participants are v1-only. Never edit a replay's participants.
    try {
      if (fields.containsKey("participants") && id == original) {
        JSONObject existing = get(target + "?format=minimal");
        if (existing.isNull("participants") || existing.optString("participants").isBlank())
          json(target, "PATCH", new JSONObject().put("participants", fields.get("participants")));
      }
      json(target + "/external-refs", "POST", SpeakrMetadata.reference(hash));
    } catch (Exception e) {
      if (stopped) throw e;
      throw new Problem(
          "Speakr saved recording #" + id + ". Retry to finish its metadata.",
          !(e instanceof Problem p) || p.retry);
    }
    return new JSONObject().put("id", id).put("duplicate_replay", duplicate);
  }
}
