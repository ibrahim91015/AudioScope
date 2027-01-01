package dev.audioscope;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import java.io.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Only send recording details. Never serialize a manifest, document URI or diagnostic log. */
final class SpeakrMetadata {
  private final SpeakrQueue.Item item;
  private final Map<String, String> notes = new LinkedHashMap<>();
  private final boolean titles = SpeakrAccount.prefs().getBoolean("titles", false);
  private final boolean details = SpeakrAccount.prefs().getBoolean("identity", false);
  private String participant = "";
  long duration;
  private OffsetDateTime recorded;
  private static final Pattern STAMP =
      Pattern.compile("^(\\d{8}_\\d{6}\\.\\d{3}[+-]\\d{4})(?:_|\\.)");

  private static final Pattern CALL =
      Pattern.compile("^(in|out)_(\\+?[0-9]{3,18})\\.[A-Za-z0-9]+$", Pattern.CASE_INSENSITIVE);
  private static final Pattern VOICE =
      Pattern.compile("^Voice (\\d{6}_\\d{6})\\.[A-Za-z0-9]+$", Pattern.CASE_INSENSITIVE);

  SpeakrMetadata(SpeakrQueue.Item item) {
    this.item = item;
    recorded = Instant.ofEpochMilli(item.date).atZone(ZoneId.systemDefault()).toOffsetDateTime();
    add(
        "Source",
        item.mix()
            ? (new File(item.uri).getName().startsWith("carrier_mix.") ? "Carrier mix" : "Mono mix")
            : "Selected folder");
    add("Format", item.ext());
    add("Bytes", item.size);
    if (item.modified > 0) add("Modified", Instant.ofEpochMilli(item.modified));
    if (titles) add("Local title", item.title);
    readMedia();
    if (item.mix()) readSession();
    else {
      Matcher voice = VOICE.matcher(item.title);
      if (voice.matches()) {
        try {
          LocalDateTime stamp =
              LocalDateTime.parse(
                  voice.group(1),
                  DateTimeFormatter.ofPattern("uuMMdd_HHmmss", Locale.ROOT)
                      .withResolverStyle(ResolverStyle.STRICT));
          if (stamp.isBefore(LocalDateTime.now().plusDays(1))) {
            recorded = stamp.atZone(ZoneId.systemDefault()).toOffsetDateTime();
            add("Date source", "Voice filename (phone time zone)");
          }
        } catch (DateTimeException ignored) {
        }
      }
      Matcher m = STAMP.matcher(item.title);
      if (m.find()) {
        try {
          OffsetDateTime stamp =
              OffsetDateTime.parse(
                  m.group(1),
                  DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss.SSSxx", Locale.ROOT)
                      .withResolverStyle(ResolverStyle.STRICT));
          if (stamp.getYear() >= 1970
              && stamp.toInstant().isBefore(Instant.now().plusSeconds(86400))) {
            recorded = stamp;
            add("Date source", "Timestamp with offset in filename");
            Matcher call = CALL.matcher(item.title.substring(m.end()));
            if (call.matches()) {
              add("Call direction (filename)", call.group(1));
              if (details) {
                participant = call.group(2);
                add("Call number (filename)", participant);
              }
            }
          }
        } catch (DateTimeException ignored) {
        }
      }
    }
    add("Recorded / file date", recorded);
    if (duration > 0) add("Duration (ms)", duration);
  }

  private void readMedia() {
    try (MediaMetadataRetriever media = new MediaMetadataRetriever()) {
      if (item.mix()) media.setDataSource(item.uri);
      else media.setDataSource(ScopeApp.app, Uri.parse(item.uri));
      duration = number(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
      add("Container", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE));
      add("Bit rate (bps)", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
      add(
          "Sample rate (Hz)",
          media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE));
      add(
          "Bits per sample",
          media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE));
      add("Media date", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
      add("Year", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR));
      add("Audio present", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
      add("Video present", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
      add(
          "Track number",
          media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER));
      add("Track count", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_NUM_TRACKS));
      add("Video width", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
      add("Video height", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      if (details) {
        add("Embedded title", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
        add("Artist", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
        add("Album artist", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST));
        add("Writer", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_WRITER));
        add("Album", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
        add("Author", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR));
        add("Composer", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER));
        add("Genre", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE));
      }
    } catch (Exception ignored) {
    }
    MediaExtractor extractor = new MediaExtractor();
    try {
      if (item.mix()) extractor.setDataSource(item.uri);
      else extractor.setDataSource(ScopeApp.app, Uri.parse(item.uri), null);
      long longestUs = 0;
      for (int i = 0; i < Math.min(32, extractor.getTrackCount()); i++) {
        MediaFormat f = extractor.getTrackFormat(i);
        String mime = f.getString(MediaFormat.KEY_MIME, "");
        if (!mime.startsWith("audio/")) continue;
        String prefix = "Audio " + (i + 1) + " ";
        add(prefix + "codec", mime);
        for (String k :
            List.of(
                MediaFormat.KEY_CHANNEL_COUNT,
                MediaFormat.KEY_SAMPLE_RATE,
                MediaFormat.KEY_BIT_RATE,
                MediaFormat.KEY_LANGUAGE,
                MediaFormat.KEY_DURATION))
          if (f.containsKey(k))
            add(prefix + k, k.equals(MediaFormat.KEY_LANGUAGE) ? f.getString(k) : f.getNumber(k));
        longestUs = Math.max(longestUs, f.getLong(MediaFormat.KEY_DURATION, 0));
      }
      if (duration <= 0) duration = longestUs / 1000;
    } catch (Exception ignored) {
    } finally {
      extractor.release();
    }
    if (item.mix() && item.ext().equals("wav")) {
      try (WavFile.Reader r = new WavFile.Reader(new File(item.uri))) {
        duration = r.frames * 1000 / r.rate;
      } catch (Exception ignored) {
      }
    }
  }

  private static long number(String s) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private void readSession() {
    try {
      JSONObject s =
          new JSONObject(
              Exports.read(new File(new File(item.uri).getParentFile(), "session.json")));
      copy(
          s,
          "Session ",
          "version",
          "automatic",
          "timestampUnixMs",
          "automaticLabel",
          "stereo",
          "mix",
          "elapsedMs",
          "backend",
          "normalizeMix",
          "codec",
          "bitrate",
          "android");
      JSONObject call = s.optJSONObject("call");
      if (call != null) {
        copy(call, "Call ", "direction", "app", "evidence");
        if (details) {
          copy(
              call,
              "Call ",
              "package",
              "contact",
              "number",
              "phoneStarted",
              "postedAt",
              "observedAt");
          participant = clean(call.optString("contact", ""), 300);
          if (participant.isEmpty()) participant = clean(call.optString("number", ""), 100);
        }
      }
      if (details) copy(s, "Session ", "device", "label");
      JSONArray tracks = s.optJSONArray("tracks");
      for (int i = 0; tracks != null && i < Math.min(64, tracks.length()); i++) {
        String prefix = "Track " + (i + 1) + " ";
        JSONObject t = tracks.optJSONObject(i);
        if (t == null) continue;
        copy(
            t,
            prefix,
            "id",
            "codec",
            "sampleRate",
            "channels",
            "frames",
            "offsetNs",
            "state",
            "gain",
            "muted",
            "everAudible",
            "clipped",
            "dropped",
            "systemSilenced",
            "captureBackend",
            "actualPreset",
            "savedByHelper");
        if (details) copy(t, prefix, "title", "device");
      }
      JSONArray markers = s.optJSONArray("markers");
      for (int i = 0; markers != null && i < Math.min(128, markers.length()); i++) {
        JSONObject m = markers.optJSONObject(i);
        if (m == null) continue;
        add(
            "Marker " + (i + 1),
            m.optLong("atMs")
                + " ms "
                + m.optString("event", "")
                + (details ? " " + m.optString("label", "") : ""));
      }
    } catch (Exception ignored) {
    }
  }

  private void copy(JSONObject object, String prefix, String... keys) {
    for (String key : keys) if (!object.isNull(key)) add(prefix + key, object.opt(key));
  }

  static String clean(String text, int limit) {
    String s = text.replaceAll("[\\p{Cntrl}]+", " ").strip();
    return s.substring(
        0, s.offsetByCodePoints(0, Math.min(limit, s.codePointCount(0, s.length()))));
  }

  private void add(String key, Object value) {
    if (value == null) return;
    String s = clean(value.toString(), 400);
    if (!s.isBlank()) notes.put(key, s);
  }

  String filename(String hash) {
    if (titles) {
      String name = clean(item.title, 220).replaceAll("[\\\\/\";]", "_");
      if (name.toLowerCase(Locale.ROOT).endsWith("." + item.ext())
          && name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 240) return name;
    }
    return "AudioScope-" + hash.substring(0, 16) + "." + item.ext();
  }

  Map<String, String> fields(String hash) throws Exception {
    String date = recorded.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put(
        "title",
        titles ? clean(item.title, 200) : "Audio " + date.substring(0, 16).replace('T', ' '));
    fields.put("meeting_date", date);
    if (item.modified > 0) fields.put("file_last_modified", Long.toString(item.modified));
    fields.put("client_tz_offset", Integer.toString(-recorded.getOffset().getTotalSeconds() / 60));
    if (!participant.isEmpty()) fields.put("participants", participant);
    StringBuilder b = new StringBuilder("AudioScope · SHA-256 ").append(hash);
    for (Map.Entry<String, String> n : notes.entrySet()) {
      if (b.length() > 30000) {
        b.append("\nAdditional details truncated");
        break;
      }
      b.append('\n')
          .append(n.getKey())
          .append(": ")
          .append(n.getValue().replace('<', '‹').replace('>', '›'));
    }
    fields.put("notes", b.toString());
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
    fields.put("external_refs", new JSONArray().put(reference(hash)).toString());
    return fields;
  }

  static JSONObject reference(String hash) throws JSONException {
    return new JSONObject().put("system", "audioscope").put("kind", "audio").put("ref", hash);
  }
}
