package dev.audioscope;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.net.Network;
import java.io.*;
import java.net.*;
import java.security.*;
import java.time.*;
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
  private final Network network;
  volatile HttpsURLConnection active;
  volatile boolean stopped;

  SpeakrApi(SpeakrAccount a, Network n) {
    account = a;
    network = n;
  }

  void cancel() {
    stopped = true;
    HttpsURLConnection c = active;
    if (c != null) ScopeApp.IO.execute(c::disconnect);
  }

  private HttpsURLConnection open(String path) throws IOException {
    if (stopped || network == null) throw new InterruptedIOException();
    HttpsURLConnection c =
        (HttpsURLConnection) network.openConnection(new URL(account.url + "/api/v1/" + path));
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

  private JSONObject response(HttpsURLConnection c) throws Exception {
    int status = c.getResponseCode();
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
        return new JSONObject(new String(data, UTF_8));
      } catch (JSONException e) {
        throw new Problem(
            "Unexpected response. Check your server address and sign-in gateway.", false);
      }
    }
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

  JSONObject send(SpeakrQueue.Item item, String hash, Progress progress) throws Exception {
    String boundary = "scope" + UUID.randomUUID().toString().replace("-", "");
    String ext = item.ext();
    String name = "AudioScope-" + hash.substring(0, 16) + "." + ext;
    String date =
        Instant.ofEpochMilli(item.date)
            .atZone(ZoneId.systemDefault())
            .toOffsetDateTime()
            .toString();
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put(
        "title",
        SpeakrAccount.prefs().getBoolean("titles", false)
            ? item.title
            : "Audio " + date.substring(0, 16).replace('T', ' '));
    fields.put("meeting_date", date);
    String folder = SpeakrAccount.prefs().getString("destination", "").trim();
    if (!folder.isEmpty()) {
      fields.put("folder_name", folder);
      fields.put("strict", "true");
    }
    String language = SpeakrAccount.prefs().getString("language", "");
    if (!language.isEmpty()) fields.put("language", language);
    fields.put(
        "idempotency_key", "audioscope-" + hash + (item.force.isEmpty() ? "" : "-" + item.force));
    if (!item.force.isEmpty()) fields.put("allow_duplicate", "true");
    fields.put(
        "external_refs",
        new JSONArray()
            .put(new JSONObject().put("system", "audioscope").put("kind", "audio").put("ref", hash))
            .toString());
    StringBuilder header = new StringBuilder();
    for (Map.Entry<String, String> f : fields.entrySet()) {
      header
          .append("--")
          .append(boundary)
          .append("\r\nContent-Disposition: form-data; name=\"")
          .append(f.getKey())
          .append("\"\r\n\r\n")
          .append(f.getValue())
          .append("\r\n");
    }
    String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    byte[] first =
        header
            .append("--")
            .append(boundary)
            .append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"")
            .append(name)
            .append("\"\r\nContent-Type: ")
            .append(mime == null ? "application/octet-stream" : mime)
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
        if (!transfer(in, out, progress).equals(hash))
          throw new Problem("File changed. Scan again.", false);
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
}
