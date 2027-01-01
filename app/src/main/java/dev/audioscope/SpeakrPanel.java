package dev.audioscope;

import static dev.audioscope.SpeakrAccount.*;
import static dev.audioscope.SpeakrQueue.*;
import static dev.audioscope.Ui.*;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.*;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.io.*;
import java.util.*;
import org.json.*;

final class SpeakrPanel {
  static final int IMPORT = 901, TREE = 902, FILE = 903;
  final MainActivity a;
  final LinearLayout body;
  final Runnable render, setup, open;
  final int accent;
  LinearLayout items;
  TextView status, totals, summary;
  TextView[] counts = new TextView[3];
  Spinner stateFilter;
  ProgressBar bar, maintenanceBar;
  TextView maintenanceStatus;
  LinearLayout transfers;
  View stopWork;
  final Map<Long, TextView> details = new LinkedHashMap<>();
  final Map<Long, ProgressBar> meters = new HashMap<>();
  int seen = -1, page;
  String filter;
  long next;
  boolean pending, displayedPause;
  private final Map<Long, TextView> live = new HashMap<>();

  SpeakrPanel(MainActivity a, LinearLayout b, Runnable render, Runnable setup, Runnable open) {
    this.a = a;
    body = b;
    this.render = render;
    this.setup = setup;
    this.open = open;
    accent = ThemePalette.accent(a);
  }

  void toast(String text) {
    Toast.makeText(a, text, Toast.LENGTH_LONG).show();
  }

  TextView text(String s, int size, int color) {
    return Ui.text(a, s, size, color);
  }

  LinearLayout group(String name) {
    LinearLayout box = card(a);
    TextView t = text(name, 16, INK);
    t.setTypeface(null, Typeface.BOLD);
    box.addView(t);
    body.addView(box);
    return box;
  }

  void info(LinearLayout g, String detail) {
    g.addView(text(detail, 13, MUTED));
  }

  void button(LinearLayout g, String label, Runnable action) {
    g.addView(Ui.button(a, label, false, action));
  }

  void confirm(String title, String detail, String positive, Runnable action) {
    new AlertDialog.Builder(a)
        .setTitle(title)
        .setMessage(detail)
        .setNegativeButton("Cancel", null)
        .setPositiveButton(positive, (d, w) -> action.run())
        .show();
  }

  void toggle(LinearLayout g, String key, boolean def, String label, String help) {
    MaterialSwitch sw = new MaterialSwitch(a);
    sw.setChecked(prefs().getBoolean(key, def));
    sw.setText(label);
    sw.setTextSize(sp(15));
    sw.setTextColor(INK);
    sw.setMinHeight(dp(a, 50));
    sw.setSwitchPadding(dp(a, 12));
    g.addView(sw);
    if (!help.isEmpty()) info(g, help);
    sw.setOnCheckedChangeListener(
        (v, on) -> {
          Runnable apply =
              () -> {
                SpeakrJobs.reset();
                SharedPreferences.Editor e = prefs().edit().putBoolean(key, on);
                if (key.equals("newOnly"))
                  e.putLong("folderSince", on ? System.currentTimeMillis() : 0L);
                if (key.equals("enabled") && on && prefs().getBoolean("calls", false))
                  e.putLong("since", System.currentTimeMillis());
                if (key.equals("calls") && on) e.putLong("since", System.currentTimeMillis());
                if ((key.equals("calls") || key.equals("folders")) && on) e.remove("automaticTime");
                e.apply();
                if (key.equals("enabled")) render.run();
                SpeakrJobs.schedule();
              };
          if (on && (key.equals("folders") || key.equals("calls"))) {
            new AlertDialog.Builder(a)
                .setTitle(label + "?")
                .setMessage(
                    help
                        + " Turning this off stops future scans for this source. Files already"
                        + " queued stay queued.")
                .setPositiveButton("Enable", (d, w) -> apply.run())
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(
                    d -> {
                      if (!prefs().getBoolean(key, false)) {
                        sw.setOnCheckedChangeListener(null);
                        sw.setChecked(false);
                        render.run();
                      }
                    })
                .show();
          } else apply.run();
        });
  }

  EditText input(String hint, boolean secret) {
    EditText t = new EditText(a);
    t.setTextSize(sp(14));
    t.setSingleLine();
    t.setHint(hint);
    t.setTextColor(INK);
    t.setHintTextColor(MUTED);
    t.setSaveEnabled(false);
    t.setInputType(
        InputType.TYPE_CLASS_TEXT
            | (secret
                ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
    t.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    return t;
  }

  void dialog(String title, LinearLayout fields, Runnable action) {
    ScrollView scroll = new ScrollView(a);
    scroll.addView(fields);
    scroll.setPadding(dp(a, 20), 0, dp(a, 20), 0);
    AlertDialog d =
        new AlertDialog.Builder(a)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue", (dialog, w) -> action.run())
            .create();
    d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    d.show();
  }

  void manual() {
    LinearLayout fields = column(a);
    EditText url = input("https://your-server", false),
        key = input("Speakr API token", true),
        id = input("Pangolin token ID", true),
        access = input("Pangolin access token", true);
    info(fields, "Use the base HTTPS address. The Speakr token needs read and upload access.");
    fields.addView(url);
    fields.addView(key);
    info(fields, "Both Pangolin fields are optional for direct connections.");
    fields.addView(id);
    fields.addView(access);
    dialog(
        "Connect Speakr",
        fields,
        () -> {
          try {
            review(
                new SpeakrAccount(
                    new JSONObject()
                        .put("url", url.getText().toString())
                        .put("apiKey", key.getText().toString())
                        .put("tokenId", id.getText().toString())
                        .put("accessToken", access.getText().toString())));
          } catch (Exception e) {
            toast("Check the HTTPS address, API token and both Pangolin fields.");
          }
        });
  }

  void review(SpeakrAccount cfg) {
    confirm(
        "Verify server?",
        cfg.url
            + "\n\n"
            + "Send the credentials to this address to check access. No audio is sent. Changing"
            + " accounts clears the queue, folder selections and automatic upload settings.",
        "Verify",
        () -> connect(cfg));
  }

  void connect(SpeakrAccount newAccount) {
    if (pending) return;
    pending = true;
    toast("Checking Speakr access…");
    String before = prefs().getString("sealed", "");
    ScopeApp.IO.execute(
        () -> {
          try {
            SpeakrAccount cfg = newAccount == null ? load() : newAccount;
            Network n = a.getSystemService(ConnectivityManager.class).getActiveNetwork();
            String account = new SpeakrApi(cfg, n).verify();
            String sealed = cfg.seal();
            a.runOnUiThread(
                () -> {
                  pending = false;
                  if (a.isDestroyed()
                      || !enabled()
                      || !before.equals(prefs().getString("sealed", ""))) return;
                  boolean different = !account.equals(prefs().getString("account", ""));
                  if (newAccount == null && different) {
                    toast("Server account changed. Connect again.");
                    return;
                  }
                  SpeakrJobs.reset();
                  if (different) {
                    synchronized (db()) {
                      releaseFolders();
                      db().change("DELETE FROM files");
                      prefs().edit().clear().putBoolean("enabled", true).commit();
                    }
                  }
                  prefs()
                      .edit()
                      .putString("account", account)
                      .putString("sealed", sealed)
                      .putBoolean("gateway", !cfg.access.isEmpty())
                      .putLong("verified", System.currentTimeMillis())
                      .apply();
                  toast("Connected to Speakr");
                  render.run();
                  SpeakrJobs.schedule();
                });
          } catch (Exception e) {
            a.runOnUiThread(
                () -> {
                  pending = false;
                  toast(
                      e instanceof SpeakrApi.Problem
                          ? e.getMessage()
                          : "Could not connect. Check HTTPS, credentials and network access.");
                });
          }
        });
  }

  void picked(int request, Uri uri) {
    if (!enabled()) return;
    if (request == IMPORT) {
      LinearLayout fields = column(a);
      EditText pin = input("16-character setup code", true);
      fields.addView(pin);
      dialog(
          "Unlock setup file",
          fields,
          () -> {
            String code = pin.getText().toString();
            ScopeApp.IO.execute(
                () -> {
                  try (InputStream in = a.getContentResolver().openInputStream(uri)) {
                    SpeakrAccount cfg = imported(in.readNBytes(8193), code);
                    a.runOnUiThread(
                        () -> {
                          if (!a.isDestroyed() && enabled()) review(cfg);
                        });
                  } catch (Exception e) {
                    a.runOnUiThread(() -> toast("Check your setup code and file."));
                  }
                });
          });
    } else if (request == FILE && ready()) {
      String account = prefs().getString("account", "");
      confirm(
          "Queue this file?",
          "Send the original file to "
              + account
              + " regardless of size or length. Wi-Fi, charging and duplicate rules still apply.",
          "Queue",
          () -> single(uri, account));
    } else if (request == TREE) {
      Runnable add =
          () -> {
            try {
              Set<String> roots = SpeakrScan.roots();
              a.getContentResolver()
                  .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
              String name = DocumentsContract.getTreeDocumentId(uri);
              roots.add(uri.toString());
              prefs()
                  .edit()
                  .putStringSet("roots", roots)
                  .putString(uri.toString(), name)
                  .remove("automaticTime")
                  .apply();
              render.run();
              SpeakrJobs.schedule();
            } catch (Exception ex) {
              toast("Choose a folder with persistent read access.");
            }
          };
      if (prefs().getBoolean("folders", false))
        confirm(
            "Include this folder?",
            "Automatic folder uploads are on. Matching files here will be sent to Speakr.",
            "Include",
            add);
      else add.run();
    }
  }

  private void single(Uri uri, String account) {
    int ticket = SpeakrScan.generation;
    ScopeApp.IO.execute(
        () -> {
          ContentResolver resolver = a.getContentResolver();
          String result;
          try {
            String name;
            long size, modified;
            try (Cursor c =
                resolver.query(
                    uri,
                    new String[] {
                      DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                      DocumentsContract.Document.COLUMN_SIZE,
                      DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    },
                    null,
                    null,
                    null)) {
              if (c == null || !c.moveToFirst()) throw new IOException();
              name = c.getString(0);
              size = c.getLong(1);
              modified = c.getLong(2);
            }
            if (name == null
                || !name.contains(".")
                || !Arrays.asList(SpeakrScan.TYPES)
                    .contains(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT))) {
              a.runOnUiThread(() -> toast("Choose a supported audio or video file."));
              return;
            }
            if (size <= 0) {
              size = 0;
              try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException();
                byte[] buffer = new byte[131072];
                for (int n; (n = in.read(buffer)) != -1; ) {
                  if (ticket != SpeakrScan.generation) return;
                  size += n;
                }
              }
              if (size == 0) throw new IOException();
            }
            synchronized (db()) {
              if (ticket != SpeakrScan.generation
                  || !ready()
                  || !account.equals(prefs().getString("account", ""))) throw new IOException();
              resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
              int added =
                  db().add(
                          "single",
                          uri.toString(),
                          name,
                          size,
                          modified,
                          modified > 0 ? modified : System.currentTimeMillis(),
                          true,
                          true);
              result =
                  added == 1
                      ? "File queued for Speakr"
                      : "Already uploaded. Open the entry to send another copy.";
            }
            SpeakrJobs.schedule();
          } catch (Exception e) {
            result =
                "Could not queue this file. Choose a nonempty file with persistent read access.";
          }
          String message = result;
          a.runOnUiThread(() -> toast(message));
        });
  }

  private void releaseFolders() {
    try (Cursor c =
        db().getReadableDatabase().rawQuery("SELECT uri FROM files WHERE source='single'", null)) {
      while (c.moveToNext()) release(c.getString(0));
    }
    for (String root : SpeakrScan.roots()) release(root);
  }

  private void release(String root) {
    // A writable grant can also belong to the separate save-folder feature.
    ContentResolver resolver = a.getContentResolver();
    for (UriPermission p : resolver.getPersistedUriPermissions()) {
      if (!p.isWritePermission() && p.getUri().toString().equals(root)) {
        try {
          resolver.releasePersistableUriPermission(
              p.getUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
      }
    }
  }

  void settings() {
    LinearLayout first = group("Speakr");
    toggle(
        first,
        "enabled",
        false,
        "Show Speakr tab",
        "Optional uploads to your own server. Turning this off pauses all Speakr jobs and keeps"
            + " your local queue. Recording still works offline.");
    if (!enabled()) return;
    if (ready()) {
      info(
          first,
          prefs().getString("account", "")
              + "\n"
              + (prefs().getBoolean("gateway", false) ? "Pangolin + Speakr" : "Direct HTTPS")
              + " · verified "
              + TimeDisplay.date(prefs().getLong("verified", 0)));
      first.addView(Ui.button(a, "Open uploads", true, open));
      button(first, "Test connection", () -> connect(null));
    }
    button(
        first,
        "Import encrypted setup",
        () ->
            a.startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE),
                IMPORT));
    button(first, ready() ? "Replace credentials" : "Enter server & tokens", this::manual);
    if (!ready()) return;
    LinearLayout sources = group("Call mixes");
    toggle(
        sources,
        "calls",
        false,
        "Upload new automatic calls",
        "Send one finished carrier or mono mix per new automatic call. Separate source tracks stay"
            + " local unless you select their export folder.");
    toggle(
        sources,
        "encoded",
        false,
        "Prefer encoded mix",
        "Use M4A or WebM when available. Otherwise send the original WAV.");
    info(
        sources,
        "Open a recording in Sessions to send just its mix, or scan saved mixes from Speakr.");
    LinearLayout dirs = group("Phone folders");
    for (String root : SpeakrScan.roots()) {
      dirs.addView(text(SpeakrScan.label(root), 14, accent));
      toggle(
          dirs,
          "manual:" + root,
          false,
          "Manual scans only",
          "Exclude this location from scheduled scans. Avoid overlapping parent folders.");
      button(
          dirs,
          "Scan just this folder",
          () -> {
            SpeakrScan.folder(root);
            open.run();
          });
      button(
          dirs,
          "Remove folder",
          () ->
              confirm(
                  "Stop scanning this folder?",
                  "Remove its queue entries and local upload history. Original files and server"
                      + " copies stay in place.",
                  "Remove",
                  () -> {
                    SpeakrJobs.reset();
                    synchronized (db()) {
                      Set<String> roots = SpeakrScan.roots();
                      roots.remove(root);
                      prefs()
                          .edit()
                          .putStringSet("roots", roots)
                          .remove(root)
                          .remove("manual:" + root)
                          .apply();
                      db().change("DELETE FROM files WHERE source=?", root);
                      release(root);
                    }
                    render.run();
                    SpeakrJobs.schedule();
                  }));
    }
    button(
        dirs,
        "Add folder",
        () ->
            a.startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                TREE));
    toggle(
        dirs,
        "recursive",
        true,
        "Include subfolders",
        "Android limits which folders you can select. Add each storage location separately.");
    button(
        dirs,
        "File types · "
            + String.join(", ", new TreeSet<>(prefs().getStringSet("types", SpeakrScan.DEFAULTS))),
        this::extensions);
    toggle(
        dirs,
        "newOnly",
        false,
        "Only new or modified files",
        "For automatic folder scans, ignore files last changed before you enabled this switch.");
    toggle(
        dirs,
        "folders",
        false,
        "Automatically upload folders",
        "Send matching files in selected folders under the rules above. This can include files"
            + " already on your phone. Manual scans go to Review. Video files include the entire"
            + " video.");
    choice(
        dirs, "Scan interval", "interval", 60, new int[] {15, 30, 60, 180, 360, 720, 1440}, " min");
    LinearLayout speed = group("Upload performance");
    choice(speed, "Simultaneous uploads", "parallel", 2, new int[] {1, 2, 3, 4}, "");
    info(
        speed,
        "Two files at a time by default. Higher settings use more bandwidth and may increase server"
            + " load. Transfers started here can continue with a progress notification.");
    button(speed, "Chunk size · " + prefs().getInt("chunkMiB", 16) + " MiB", this::chunkSize);
    info(
        speed,
        "Files over 99 MB use the smaller of your setting and Speakr’s limit. Existing transfers"
            + " keep their original chunk size.");
    button(
        speed,
        "Upload notification settings",
        () -> {
          SpeakrTransferService.notification("Preparing uploads…", -1);
          a.startActivity(
              new Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                  .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, a.getPackageName())
                  .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, "speakr"));
        });
    toggle(
        speed,
        "directOnly",
        false,
        "Developer · foreground only",
        "Bypass Android scheduling for Speakr. Scans and transfers run only while AudioScope is"
            + " open. Leaving the app interrupts unfinished files, which continue when you return."
            + " Wi-Fi and charging rules still apply.");
    LinearLayout limits = group("Transfer rules");
    toggle(
        limits,
        "wifi",
        true,
        "Wi-Fi only",
        "Applies to queued audio transfers. Testing the connection uses your current network.");
    toggle(
        limits,
        "charging",
        false,
        "Only while charging",
        "Wait for charging before automatic scans and uploads.");
    toggle(
        limits,
        "shortFilter",
        false,
        "Skip short recordings",
        "Check bulk and automatic uploads only. Short files appear"
            + " in Skipped. Unreadable durations stay local under Failed.");
    button(
        limits, "Minimum length · " + prefs().getInt("seconds", 60) + " seconds", this::duration);
    choice(
        limits,
        "Maximum file size",
        "limit",
        0,
        new int[] {0, 25, 100, 250, 500, 1024, 2048},
        " MiB");
    info(
        limits,
        "Individual files and session mixes you select ignore size and length limits. Scans use"
            + " size and type filters.");
    toggle(
        limits,
        "remote",
        true,
        "Check Speakr before upload",
        "Compare content hashes on this device and check Speakr references from other AudioScope"
            + " installs. Local matching stays on.");
    toggle(
        limits,
        "zoom",
        true,
        "Recognize previous Zoom WAV imports",
        "With server checks on, also look for zoom-recorder references from your earlier import.");
    LinearLayout meta = group("What Speakr receives");
    info(
        meta,
        "Original file with embedded tags, date, audio properties, file fingerprint and available"
            + " session, source and call app details. Speakr may transcribe or share according to"
            + " its server rules.");
    toggle(
        meta,
        "titles",
        false,
        "Use local titles",
        "May include caller names, phone numbers or filenames. Otherwise use a date and a neutral"
            + " filename.");
    toggle(
        meta,
        "identity",
        false,
        "Include personal recording details",
        "Add available caller names and numbers, participants, marker labels, device names and"
            + " media credits to Speakr. Only enable this for a trusted destination.");
    toggle(
        meta,
        "autoFolders",
        true,
        "Organize by source folder",
        "Mixes go into AudioScope. Each scanned folder uses its name on Speakr, including files"
            + " from subfolders. Missing personal folders are created. An override takes"
            + " priority.");
    edit(
        meta,
        "destination",
        "Folder override",
        "Leave blank for automatic folders. Enter one Speakr folder name to send all"
            + " sources there. Shared folders can expose recordings to others.");
    edit(
        meta,
        "language",
        "Transcription language",
        "Use a language code such as en or leave blank for automatic detection.");
    button(
        meta,
        "Disconnect & clear Speakr data",
        () ->
            confirm(
                "Disconnect Speakr?",
                "Forget credentials, selections and local upload history. Server copies and phone"
                    + " recordings remain.",
                "Disconnect",
                () -> {
                  SpeakrJobs.reset();
                  synchronized (db()) {
                    releaseFolders();
                    db().change("DELETE FROM files");
                    SpeakrAccount.forget();
                  }
                  render.run();
                }));
  }

  void edit(LinearLayout g, String key, String label, String help) {
    String value = prefs().getString(key, "");
    button(
        g,
        label + " · " + (value.isEmpty() ? "Default" : value),
        () -> {
          LinearLayout fields = column(a);
          info(fields, help);
          EditText v = input(label, false);
          v.setText(value);
          fields.addView(v);
          dialog(
              label,
              fields,
              () -> {
                prefs().edit().putString(key, v.getText().toString().trim()).apply();
                render.run();
              });
        });
  }

  private void chunkSize() {
    LinearLayout fields = column(a);
    info(
        fields,
        "Enter 1 to 64 MiB. The default is 16. Larger chunks reduce requests but cost more to"
            + " resend after an interruption.");
    EditText value = input("Size in MiB", false);
    value.setInputType(InputType.TYPE_CLASS_NUMBER);
    value.setText(Integer.toString(prefs().getInt("chunkMiB", 16)));
    value.selectAll();
    fields.addView(value);
    dialog(
        "Chunk size",
        fields,
        () -> {
          int size = 0;
          try {
            size = Integer.parseInt(value.getText().toString().trim());
          } catch (NumberFormatException ignored) {
          }
          if (size < 1 || size > 64) {
            toast("Enter a whole number from 1 to 64.");
            return;
          }
          prefs().edit().putInt("chunkMiB", size).apply();
          render.run();
        });
  }

  private void duration() {
    LinearLayout fields = column(a);
    info(
        fields,
        "Enter whole seconds. A recording exactly this long is eligible. Previously skipped files"
            + " can be queued again manually.");
    EditText value = input("Seconds", false);
    value.setInputType(InputType.TYPE_CLASS_NUMBER);
    value.setText(Integer.toString(prefs().getInt("seconds", 60)));
    value.selectAll();
    fields.addView(value);
    dialog(
        "Minimum length",
        fields,
        () -> {
          int seconds;
          try {
            seconds = Integer.parseInt(value.getText().toString().trim());
          } catch (NumberFormatException e) {
            seconds = 0;
          }
          if (seconds < 1) {
            toast("Enter a positive whole number of seconds.");
            return;
          }
          SpeakrJobs.reset();
          prefs().edit().putInt("seconds", seconds).apply();
          SpeakrJobs.schedule();
          render.run();
        });
  }

  void choice(LinearLayout g, String title, String key, int def, int[] values, String unit) {
    String[] names = new String[values.length];
    int selected = 0;
    for (int i = 0; i < values.length; i++) {
      names[i] = values[i] == 0 ? "Unlimited" : values[i] + unit;
      if (prefs().getInt(key, def) == values[i]) selected = i;
    }
    int index = selected;
    button(
        g,
        title + " · " + names[index],
        () ->
            new AlertDialog.Builder(a)
                .setTitle(title)
                .setSingleChoiceItems(
                    names,
                    index,
                    (d, w) -> {
                      d.dismiss();
                      SpeakrJobs.reset();
                      prefs().edit().putInt(key, values[w]).apply();
                      SpeakrJobs.schedule();
                      render.run();
                    })
                .show());
  }

  void extensions() {
    Set<String> chosen = new TreeSet<>(prefs().getStringSet("types", SpeakrScan.DEFAULTS));
    String[] names = SpeakrScan.TYPES;
    boolean[] flags = new boolean[names.length];
    for (int i = 0; i < names.length; i++) flags[i] = chosen.contains(names[i]);
    new AlertDialog.Builder(a)
        .setTitle("Folder file types")
        .setMultiChoiceItems(
            names,
            flags,
            (d, i, on) -> {
              if (on) chosen.add(names[i]);
              else chosen.remove(names[i]);
            })
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Save",
            (d, w) -> {
              SpeakrJobs.reset();
              prefs().edit().putStringSet("types", chosen).apply();
              render.run();
              SpeakrJobs.schedule();
            })
        .show();
  }

  private Button compact(String title, boolean primary, Runnable action) {
    Button b = Ui.button(a, title, primary, action);
    b.setTextSize(sp(14));
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    b.setPadding(dp(a, 14), dp(a, 8), dp(a, 14), dp(a, 8));
    return b;
  }

  private void pair(LinearLayout host, Button left, Button right) {
    LinearLayout line = row(a);
    LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, -2, 1);
    first.setMarginEnd(dp(a, 8));
    line.addView(left, first);
    line.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
    params.topMargin = dp(a, 8);
    host.addView(line, params);
  }

  private void scanChoices() {
    Map<String, Runnable> actions = new LinkedHashMap<>();
    actions.put("Scan saved mixes", () -> SpeakrScan.manual(true));
    if (SpeakrScan.roots().isEmpty()) actions.put("Choose folders in Settings", setup);
    else actions.put("Scan selected folders", () -> SpeakrScan.manual(false));
    if (SpeakrScan.automatic() && !displayedPause)
      actions.put(
          "Run automatic rules now",
          () -> {
            SpeakrJobs.now();
            toast("Scan requested. Your charging rule applies.");
          });
    new AlertDialog.Builder(a)
        .setTitle("Find recordings")
        .setItems(
            actions.keySet().toArray(new String[0]),
            (dialog, index) -> new ArrayList<>(actions.values()).get(index).run())
        .setNegativeButton("Cancel", null)
        .show();
  }

  void dashboard() {
    LinearLayout header = row(a);
    TextView h = text("Speakr", 22, INK);
    h.setTypeface(null, Typeface.BOLD);
    LinearLayout heading = column(a);
    heading.addView(h);
    if (ready()) {
      TextView account =
          text(prefs().getString("account", "").replaceFirst("^https://", ""), 13, MUTED);
      account.setSingleLine(true);
      account.setEllipsize(android.text.TextUtils.TruncateAt.END);
      heading.addView(account);
    }
    header.setPadding(0, 0, 0, dp(a, 10));
    header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    header.addView(compact("Settings", false, setup), new LinearLayout.LayoutParams(-2, -2));
    body.addView(header, new LinearLayout.LayoutParams(-1, -2));
    if (!ready()) {
      LinearLayout box = group("Connect your server");
      info(
          box,
          "Add Speakr and optional Pangolin credentials. Choose which calls and folders to send"
              + " after connecting.");
      button(box, "Set up Speakr", setup);
      return;
    }
    LinearLayout hero = card(a);
    body.addView(hero);
    LinearLayout top = row(a);
    status = text("", 16, accent);
    status.setTypeface(null, Typeface.BOLD);
    String rules =
        (prefs().getBoolean("wifi", true) ? "Wi-Fi only" : "Any network")
            + (prefs().getBoolean("charging", false) ? " · Charging" : "")
            + (SpeakrJobs.directOnly() ? " · Foreground only" : "")
            + (prefs().getBoolean("shortFilter", false)
                ? " · Bulk minimum " + prefs().getInt("seconds", 60) + " s"
                : "");
    LinearLayout stateBox = column(a);
    stateBox.addView(status);
    stateBox.addView(text(rules, 12, MUTED));
    top.addView(stateBox, new LinearLayout.LayoutParams(0, -2, 1));
    boolean pause = displayedPause = prefs().getBoolean("paused", false);
    Button pauseButton =
        compact(
            pause ? "Resume" : "Pause",
            false,
            () -> {
              SpeakrJobs.reset();
              prefs().edit().putBoolean("paused", !pause).apply();
              SpeakrJobs.schedule();
              render.run();
            });
    pauseButton.setContentDescription(pause ? "Resume uploads" : "Pause uploads");
    top.addView(pauseButton, new LinearLayout.LayoutParams(-2, -2));
    hero.addView(top);
    bar = meter(hero);
    transfers = column(a);
    hero.addView(transfers);
    LinearLayout stats = row(a);
    String[] labels = {"Queued", "Review", "Failed"};
    int[] positions = {2, 1, 5};
    for (int i = 0; i < 3; i++) {
      LinearLayout cell = column(a);
      cell.setGravity(Gravity.CENTER);
      counts[i] = text("0", 19, INK);
      counts[i].setTypeface(null, Typeface.BOLD);
      cell.addView(counts[i], new LinearLayout.LayoutParams(-2, -2));
      cell.addView(text(labels[i], 13, MUTED), new LinearLayout.LayoutParams(-2, -2));
      int pos = positions[i];
      cell.setOnClickListener(v -> stateFilter.setSelection(pos));
      cell.setMinimumHeight(dp(a, 54));
      stats.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
      if (i < 2) {
        View divider = new View(a);
        divider.setBackgroundColor(0xff51435e);
        stats.addView(divider, new LinearLayout.LayoutParams(dp(a, 1), dp(a, 30)));
      }
    }
    hero.addView(stats);
    totals = text("", 13, MUTED);
    totals.setGravity(Gravity.CENTER);
    hero.addView(totals);
    LinearLayout actions = column(a);
    body.addView(actions);
    pair(
        actions,
        compact(
            "Choose file",
            true,
            () ->
                a.startActivityForResult(
                    new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(
                            Intent.EXTRA_MIME_TYPES,
                            new String[] {
                              "audio/*", "video/*", "application/ogg", "application/octet-stream"
                            })
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                    FILE)),
        compact("Scan…", false, this::scanChoices));
    pair(
        actions,
        compact("Check hashes", false, () -> maintain(false)),
        compact("Fill metadata", false, () -> maintain(true)));
    summary = text("", 13, MUTED);
    actions.addView(summary);
    maintenanceStatus = text("", 13, MUTED);
    actions.addView(maintenanceStatus);
    maintenanceBar = meter(actions);
    stopWork = Ui.button(a, "Stop library check", false, SpeakrMaintenance::cancel);
    actions.addView(stopWork);
    actions.setPadding(0, 0, 0, dp(a, 8));
    LinearLayout line = row(a);
    line.addView(text("Upload queue", 17, INK), new LinearLayout.LayoutParams(0, -2, 1));
    String[] states = {"All", "Review", "Queued", "Uploaded", "Duplicate", "Failed", "Skipped"};
    Spinner spinner = stateFilter = Ui.spinner(a, states, 0);
    spinner.setOnItemSelectedListener(
        new AdapterView.OnItemSelectedListener() {
          public void onNothingSelected(AdapterView<?> p) {}

          public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
            filter = pos == 0 ? null : states[pos];
            page = 0;
            seen = -1;
          }
        });
    line.addView(spinner, new LinearLayout.LayoutParams(-2, -2));
    body.addView(line);
    items = column(a);
    body.addView(items);
    update();
    SpeakrJobs.schedule();
  }

  private void maintain(boolean repair) {
    if (SpeakrMaintenance.current != null) {
      toast("A library check is running.");
      return;
    }
    confirm(
        repair ? "Fill metadata and organize?" : "Check every listed file?",
        repair
            ? "Fill blank fields and append missing notes using your privacy settings. "
                + (!prefs().getString("destination", "").trim().isEmpty()
                    ? "Move matching recordings to the override folder “"
                        + prefs().getString("destination", "").trim()
                        + "”. A shared destination may give others access. "
                    : prefs().getBoolean("autoFolders", true)
                        ? "Move matching mixes to AudioScope and scanned recordings to their source"
                              + " folders. This can replace manual placement. "
                        : "Automatic folders are off. Existing folders stay as they are. ")
                + "Missing folders are created. No audio is uploaded or transcription requested."
            : "Read local files and compare SHA-256 references on Speakr. Missing uploads return to"
                + " Review. This does not send audio, move recordings or edit Speakr.",
        repair ? "Fill metadata" : "Check hashes",
        () -> SpeakrMaintenance.start(repair));
  }

  private ProgressBar meter(LinearLayout host) {
    ProgressBar progress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
    progress.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
    progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(accent));
    host.addView(progress, new LinearLayout.LayoutParams(-1, dp(a, 12)));
    return progress;
  }

  private void paint(ProgressBar p, int value) {
    p.setIndeterminate(value < 0);
    if (value >= 0) p.setProgress(value, value >= p.getProgress());
  }

  private void progress() {
    SpeakrMaintenance work = SpeakrMaintenance.current;
    maintenanceStatus.setText(work == null ? prefs().getString("maintenance", "") : work.progress);
    maintenanceStatus.setVisibility(maintenanceStatus.length() == 0 ? View.GONE : View.VISIBLE);
    maintenanceBar.setVisibility(work == null ? View.GONE : View.VISIBLE);
    stopWork.setVisibility(work == null ? View.GONE : View.VISIBLE);
    if (work != null) paint(maintenanceBar, work.percent);
    Map<Long, SpeakrTransfer> active = new TreeMap<>(SpeakrTransfer.active);
    status.setText(
        active.size() == 1
            ? (active.values().iterator().next().finishingSince != 0
                ? "Finalizing on Speakr"
                : "Current upload")
            : SpeakrJobs.description());
    bar.setVisibility(active.size() > 1 ? View.VISIBLE : View.GONE);
    if (active.size() > 1) paint(bar, SpeakrJobs.percent());
    if (!details.keySet().equals(active.keySet())) {
      transfers.removeAllViews();
      details.clear();
      meters.clear();
      for (SpeakrTransfer t : active.values()) {
        TextView name = text(t.item.title, 14, INK);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        transfers.addView(name);
        meters.put(t.item.id, meter(transfers));
        TextView detail = text("", 13, MUTED);
        detail.setPadding(0, 0, 0, dp(a, 10));
        transfers.addView(detail);
        details.put(t.item.id, detail);
      }
    }
    for (SpeakrTransfer t : active.values()) {
      details.get(t.item.id).setText(t.description());
      paint(meters.get(t.item.id), t.percent);
    }
  }

  void update() {
    if (items == null || android.os.SystemClock.elapsedRealtime() < next) return;
    next = android.os.SystemClock.elapsedRealtime() + 240;
    boolean paused = prefs().getBoolean("paused", false);
    if (paused != displayedPause) {
      render.run();
      return;
    }
    progress();
    for (Map.Entry<Long, TextView> row : live.entrySet()) {
      SpeakrTransfer t = SpeakrTransfer.active.get(row.getKey());
      if (t != null) row.getValue().setText(t.queueLabel());
    }
    long time = prefs().getLong("scanTime", 0);
    summary.setText(
        SpeakrScan.running.get()
            ? SpeakrScan.progress
            : time == 0 ? "" : TimeDisplay.date(time) + "\n" + prefs().getString("summary", ""));
    summary.setVisibility(summary.length() == 0 ? View.GONE : View.VISIBLE);
    int rev = revision.get();
    if (seen == rev) return;
    seen = rev;
    items.removeAllViews();
    live.clear();
    Map<String, Integer> count = new HashMap<>();
    try (Cursor c =
        db().getReadableDatabase()
            .rawQuery("SELECT state,count(*) FROM files GROUP BY state", null)) {
      while (c.moveToNext()) count.put(c.getString(0), c.getInt(1));
    }
    int review = count.getOrDefault("Review", 0), failed = count.getOrDefault("Failed", 0);
    counts[0].setText(String.valueOf(count.getOrDefault("Queued", 0)));
    counts[1].setText(String.valueOf(review));
    counts[2].setText(String.valueOf(failed));
    counts[2].setTextColor(failed > 0 ? RED : INK);
    totals.setText(
        count.getOrDefault("Uploaded", 0)
            + " uploaded · "
            + count.getOrDefault("Duplicate", 0)
            + " duplicates");
    if (review > 0 && (filter == null || filter.equals("Review")))
      items.addView(
          Ui.button(a, "Queue all " + review + " for upload", true, () -> batch("Review", review)));
    if (failed > 0 && (filter == null || filter.equals("Failed")))
      button(items, "Retry failed (" + failed + ")", () -> batch("Failed", failed));
    if (items.getChildCount() > 0) {
      View spacer = new View(a);
      items.addView(spacer, new LinearLayout.LayoutParams(-1, dp(a, 8)));
    }
    List<Item> rows = db().list(filter, 21, page * 20);
    if (rows.isEmpty() && page == 0)
      info(items, "No matching files. Scans and uploads appear here.");
    if (page > 0)
      button(
          items,
          "Previous page",
          () -> {
            page--;
            seen = -1;
          });
    for (int i = 0; i < Math.min(20, rows.size()); i++) {
      Item item = rows.get(i);
      LinearLayout box = groupInQueue();
      TextView title = text(item.title, 15, INK);
      title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
      title.setMaxLines(2);
      title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
      box.addView(title);
      info(
          box,
          (item.mix() ? "Mix" : SpeakrScan.label(item.source))
              + " · "
              + android.text.format.Formatter.formatFileSize(a, item.size)
              + " · "
              + TimeDisplay.date(item.date));
      TextView state =
          text(
              item.state + (item.remote > 0 ? " · Speakr #" + item.remote : ""),
              14,
              item.state.equals("Failed") ? RED : accent);
      live.put(item.id, state);
      box.addView(state);
      SpeakrTransfer running = SpeakrTransfer.active.get(item.id);
      if (running != null) state.setText(running.queueLabel());
      if (item.individual && item.state.equals("Queued"))
        info(box, "Individual upload · no size or length filter");
      if (!item.message.isBlank()) info(box, item.message);
      if (running == null
          && SpeakrSlices.needed(item.size)
          && (item.state.equals("Queued") || item.state.equals("Failed")))
        state.append(item.checkpoint.isEmpty() ? " · Chunked" : " · Resume saved");
      box.setFocusable(true);
      box.setOnClickListener(v -> actions(item));
    }
    if (rows.size() > 20)
      button(
          items,
          "Next page",
          () -> {
            page++;
            seen = -1;
          });
  }

  LinearLayout groupInQueue() {
    LinearLayout g = card(a);
    items.addView(g);
    return g;
  }

  void batch(String state, int count) {
    if (SpeakrScan.running.get()) {
      toast("Wait for the scan to finish before selecting all.");
      return;
    }
    long lastId = db().value("SELECT COALESCE(MAX(id),0) FROM files");
    confirm(
        "Send " + count + " files?",
        "Includes all pages in "
            + state
            + ". Uploads go to "
            + prefs().getString("account", "Speakr")
            + " under your transfer rules.",
        "Queue",
        () -> {
          db().change(
                  "UPDATE files SET state='Queued',individual=0,tries=0,notBefore=0,message=''"
                      + " WHERE state=? AND id<=?",
                  state,
                  lastId);
          SpeakrJobs.schedule();
        });
  }

  void actions(Item item) {
    Map<String, Runnable> options = new LinkedHashMap<>();
    if (item.state.equals("Uploaded") || item.state.equals("Duplicate")) {
      options.put(
          "Upload another copy…",
          () ->
              confirm(
                  "Allow a duplicate?",
                  "This bypasses matching for this file and may run transcription again.",
                  "Send again",
                  () -> db().queue(item, true)));
    } else {
      if (!item.state.equals("Queued"))
        options.put("Queue individually · ignore size and length", () -> db().queue(item, false));
      else if (!item.individual && !SpeakrTransfer.active.containsKey(item.id))
        options.put("Ignore size and length for this file", () -> db().queue(item, false));
      if (!item.state.equals("Skipped"))
        options.put(
            "Skip this file",
            () -> {
              db().change(
                      "UPDATE files SET state='Skipped',message='',nonce='' WHERE id=?", item.id);
              SpeakrJobs.cancelMissing();
            });
    }
    options.put(
        "Forget entry…",
        () ->
            confirm(
                "Forget upload history?",
                "This removes the queue entry. Automatic scans may find it again. The original and"
                    + " server copy stay in place.",
                "Forget",
                () -> {
                  if (item.source.equals("single")) release(item.uri);
                  db().change("DELETE FROM files WHERE id=?", item.id);
                  SpeakrJobs.cancelMissing();
                }));
    new AlertDialog.Builder(a)
        .setTitle(item.title)
        .setItems(
            options.keySet().toArray(new String[0]),
            (d, i) -> new ArrayList<>(options.values()).get(i).run())
        .setNegativeButton("Close", null)
        .show();
  }
}
