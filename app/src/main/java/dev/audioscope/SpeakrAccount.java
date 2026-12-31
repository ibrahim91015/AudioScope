package dev.audioscope;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.content.*;
import android.security.keystore.*;
import android.util.Base64;
import java.io.*;
import java.net.URI;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.*;

/** The server and both authentication layers are sealed as a single unit. */
final class SpeakrAccount {
  private static final String ALIAS = "audioscope.speakr.v1";
  final String url, key, tokenId, access;
  final JSONObject config;

  SpeakrAccount(JSONObject data) throws Exception {
    URI uri = new URI(data.getString("url").trim());
    if (!"https".equalsIgnoreCase(uri.getScheme())
        || uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null
        || !uri.normalize().equals(uri)) throw new IOException();
    url = uri.toASCIIString().replaceFirst("/+$", "").replaceFirst("/api/v1$", "");
    key = data.getString("apiKey").trim();
    tokenId = data.optString("tokenId").trim();
    access = data.optString("accessToken").trim();
    if (!key.matches("[!-~]+")
        || tokenId.isEmpty() != access.isEmpty()
        || !access.matches("[!-~]*")
        || !tokenId.matches("[!-~]*")) throw new IOException();
    config =
        new JSONObject()
            .put("url", url)
            .put("apiKey", key)
            .put("tokenId", tokenId)
            .put("accessToken", access);
  }

  static SharedPreferences prefs() {
    return ScopeApp.app.getSharedPreferences("speakr", Context.MODE_PRIVATE);
  }

  static boolean enabled() {
    return prefs().getBoolean("enabled", false);
  }

  static boolean ready() {
    return enabled() && prefs().contains("sealed");
  }

  static SpeakrAccount imported(byte[] bytes, String pin) throws Exception {
    if (bytes.length < 45 || bytes.length > 8192) throw new IOException();
    PBEKeySpec spec =
        new PBEKeySpec(
            pin.trim().toUpperCase(Locale.ROOT).toCharArray(),
            Arrays.copyOf(bytes, 16),
            300000,
            256);
    SecretKey key =
        new SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(),
            "AES");
    spec.clearPassword();
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, bytes, 16, 12));
    return new SpeakrAccount(
        new JSONObject(new String(c.doFinal(bytes, 28, bytes.length - 28), UTF_8)));
  }

  private static SecretKey secret(boolean create) throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
    ks.load(null);
    if (create && !ks.containsAlias(ALIAS)) {
      KeyGenerator gen =
          KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
      gen.init(
          new KeyGenParameterSpec.Builder(
                  ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .build());
      return gen.generateKey();
    }
    return (SecretKey) ks.getKey(ALIAS, null);
  }

  String seal() throws Exception {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, secret(true));
    return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)
        + "."
        + Base64.encodeToString(cipher.doFinal(config.toString().getBytes(UTF_8)), Base64.NO_WRAP);
  }

  static SpeakrAccount load() throws Exception {
    String[] parts = prefs().getString("sealed", "").split("\\.");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.DECRYPT_MODE,
        secret(false),
        new GCMParameterSpec(128, Base64.decode(parts[0], Base64.DEFAULT)));
    return new SpeakrAccount(
        new JSONObject(new String(cipher.doFinal(Base64.decode(parts[1], Base64.DEFAULT)), UTF_8)));
  }

  static void forget() {
    try {
      KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
      ks.load(null);
      ks.deleteEntry(ALIAS);
    } catch (Exception ignored) {
    }
    prefs().edit().clear().commit();
  }
}
