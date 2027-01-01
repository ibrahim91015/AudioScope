# Speakr uploads in AudioScope 0.6.4

AudioScope starts with Speakr disabled. Open **Settings → Speakr uploads** and enable **Show Speakr tab**. Tools moves into the app header so the five bottom navigation labels still fit.

## Connect a server

Use **Enter server & tokens** with the HTTPS base address and a Speakr API token with read and upload scopes. For Pangolin, enter the shareable link token ID and access token. Leave both blank for a direct connection. If you have a private encrypted setup file, use **Import encrypted setup** instead. Confirm the host before verification. The connection check reads the current API token and user profile over your active network. It sends no audio.

AudioScope seals the credentials with an Android Keystore key. It refuses redirects. Changing accounts resets local selections, automatic rules and queue history. Disconnect clears local Speakr settings, credentials and history. Switching the tab off pauses jobs and preserves the setup. Neither action changes the server.

## Individual uploads and bulk rules

**Speakr → Choose file** opens Android's file picker, including files outside scanned folders. Choose a supported file and confirm. **Sessions → Send mix to Speakr** sends one finished mix. To retry one item in Review, Failed or Skipped, tap it and choose **Queue individually**. These actions bypass both the local maximum file size and minimum duration, even if Android cannot read the duration. An individually requested duplicate also bypasses these filters. Automatic retries and app restarts remember this choice.

**Queue all**, **Retry failed**, folder scans and automatic uploads use the bulk rules. Scans exclude oversized files. The queue checks the current size and length limits before a bulk transfer. To override them, choose the individual action. Wi-Fi, charging, pause, duplicate checks, read permissions, file integrity and actual Speakr limits still apply to individual transfers. A large manual file uses the same chunked upload path.

## Choose what to send

- **One recording** — Open Sessions, select the recording and tap **Send mix to Speakr**. This requires a finished mono or carrier mix. The default is WAV. Prefer encoded mix uses an existing M4A or WebM when available.
- **Past mixes** — Use **Scan → Scan saved mixes**. Review files, tap an entry to queue or skip it, or queue all files awaiting review across all pages.
- **Future calls** — Enable **Upload new automatic calls** to queue the preferred mix for calls recorded automatically after opt-in. Manually started recordings are excluded. If a session has no mix, use its exported tracks through a selected folder.
- **Other audio** — Add one or more folders in the Android document picker. Select extensions, maximum file size and whether to include subfolders. Run a manual scan of one or all selected folders. No all-files permission is required. Some storage roots and app-private locations cannot be selected.
- **Automatic folders** — This separate opt-in includes matching files already present by default. Turn on **Only new or modified files** first to set a cutoff. Mark a location **Manual scans only** to keep it out of automatic scans. Avoid overlapping roots because a parent can still include a child. Selecting your public recording folder can include individual microphone or call tracks. Selecting video formats transfers the whole file.

Manual scans add new items to **Review**. Automatic scans leave reviewed, skipped and previously processed entries alone while the path, size and modification date are unchanged. Unknown sizes are skipped. Automatic folder scans also skip missing modification dates and defer files less than one minute old. File comparisons cannot reliably detect replacements with identical size and timestamps.

## Performance and background delivery

Open **Settings → Speakr uploads → Upload performance**. Choose one to four simultaneous transfers. The default is two. Start with one on a slow server or try three or four on a fast local connection. Identical hashes are checked one at a time to prevent simultaneous duplicate submissions.

- Opening AudioScope starts eligible uploads directly. A pending Android job no longer blocks the visible app. A data sync foreground service can continue an active batch after leaving the app. The ongoing notification shows progress, remaining files and a Pause action. Tap the notification to open Speakr. Resume from the tab. Allow the Speakr uploads notification category to see progress.
- Android handles unattended wake-ups. Wi-Fi and charging rules apply to both visible and scheduled transfers. Scanning and uploading can overlap. Folder scans commit groups of files so transfers can begin before a large scan finishes. Overdue automatic scans also run when AudioScope opens.
- Temporary errors delay only the affected item. Retries become eligible after 15, 30 and 60 seconds. Android may delay actual execution further. Small files restart on retry. Large files use the last confirmed chunk when the session is still available. Permanent failures stay in Failed for review.
- **Developer · foreground only** bypasses Android upload jobs, scheduled scans and the upload service. AudioScope keeps its local queue, checks for due scans while visible, and interrupts work when the last AudioScope screen closes. Leave the app visible to complete a large transfer.
- **Transfer rules → Skip short recordings** is off by default. Set **Minimum length** to a positive whole number of seconds, initially 60. AudioScope checks bulk and automatic items before sending, including previously queued items. A file exactly at the limit qualifies. Shorter files go to Skipped. Files with unreadable duration go to Failed. Lowering or disabling the filter does not automatically send past skips. Requeue them manually.

## Transfer behavior

Wi-Fi only starts on and charging only starts off. Choose a scan interval from 15 minutes to one day, or request **Run automatic rules now**. Android JobScheduler manages the timing and can delay jobs under battery restrictions. A force-stopped app may need reopening. The SQLite queue persists across process restarts. Small uploads use an idempotency key. Large uploads keep the server session in the queue and query its status after interruption.

Queue states include Review, Queued, Failed, Uploaded, Duplicate and Skipped. Tap an item for actions. **Uploaded** means Speakr returned a recording ID. Transcription is a separate server task. Pause stops current work and preserves the queue. Changing file extensions affects new scans. Size and duration limits are rechecked for queued bulk uploads. Remove a folder to discard its queue entries, or skip individual items.

AudioScope compares SHA-256 hashes against successful local entries. Optional server checks look up AudioScope references and previous Zoom WAV import references before sending. Unrelated imports may lack these identifiers. Server-side duplicate settings can also affect results. Choose **Upload another copy** to request a separate recording. Removing an entry from history lets future scans discover it again.

## Files over 99 MB

AudioScope automatically uses [Speakr sliced file sessions](https://github.com/murtaza-nasir/speakr/blob/v0.12.21/src/api/recording_sessions.py) above 99,000,000 bytes. At or below that size the normal v1 upload is used. A slice is a separate HTTPS request, capped by the limit Speakr announces. In **Settings → Speakr uploads → Upload performance → Chunk size**, enter any whole number from 1 to 64 MiB. The default is 16 MiB. Existing sessions retain their original chunk size. Choosing 64 MiB on a server advertising 16 MiB still sends 16 MiB slices. The gateway must forward both /upload/session and /api/v1. Speakr 0.12.21 and 0.12.22 require a full token for session endpoints. A token limited to read and upload still works for normal files. A full token has broad access, so use it only on a trusted device.

- In **Speakr → Failed**, use **Retry failed** to send previously failed files. You can also tap one entry to queue just that file. No rescan is needed for unchanged files.
- The queue and notification show the chunk number. On retry, the phone checks the server byte count and chunk index. Local verification can reread the file, but only missing chunks cross the network. An expired incomplete session restarts. After submission the app checks the final ID before marking success. A retry of an accepted session can finish metadata without resending audio.
- Speakr reassembles one original file. Storage quotas, processing limits and the server's maximum assembled file size still apply. A 1.57 GB recording needs enough space for both slices and assembly. If processing fails, check Speakr's jobs and upload limits.
- Chunks within a single file are ordered. Larger chunks reduce request overhead but can cost more to retry. A saved hash lets a retry skip one full read. The app still verifies the complete file while streaming.
- Each active file shows its current chunk, total chunks, bytes, speed and transfer percentage. The server assembly bar then uses Speakr's [job status](https://github.com/murtaza-nasir/speakr/blob/v0.12.21/src/api/api_v1.py#L1908-L1941). A moving bar means no measured percentage is available. Check the stage, elapsed time and queue position instead. Long jobs can briefly return to the queue for another status check. A waiting job frees a transfer slot, with up to eight total active workers.

## Automatic Speakr folders

Under **Settings → Speakr uploads**, **Organize by source folder** starts on. Mixes from AudioScope sessions go to a personal folder called **AudioScope**. A scan of a selected phone folder uses that folder's display name. For example, scanning Music/Interviews including subfolders sends matching files into **Interviews**. Two roots with the same name use the same destination. AudioScope reuses personal folders and creates missing ones, without choosing a same-named team folder. Speakr requires write permission to create folders and limits names to 50 characters.

An existing **Folder override** takes precedence for all uploads. Clear it to use automatic organization. A single file picked outside a scan has no selected root. Without an override it follows server defaults, as do uploads with automatic folders off. The sliced path may omit token-specific default tags or folders. These rules also apply to past uploads when you confirm **Fill metadata**. A missing override folder is created as a personal folder. A shared override may share moved recordings with others.

## Library tools

Open **Speakr**. The two library actions sit below Choose file and Scan. These are manual actions for the connected account. Leave the app open for large libraries. Wi-Fi, charging and pause rules apply. Stop a check at any time and run it again later. Completed changes are retained. If Speakr rate limits requests, the tool waits and retries.

- **Check hashes** reads the listed local files and compares SHA-256 values with the account's AudioScope external references and enabled Zoom references. Scan folders first to include newly discovered files. This checks stored fingerprints without downloading server audio. Previously uploaded entries can use a saved fingerprint if local audio is inaccessible. Renames and moves retain their match. A matching replacement updates the saved ID. Missing recording IDs and deleted audio return to Review for your decision. A server ID with no matching reference stays unverified. This action never queues audio or modifies Speakr.
- **Fill metadata** checks Uploaded and Duplicate entries against the server again. For readable local files with a matching reference, it appends a missing AudioScope notes section and fills blank participant, date and title fields when available. The current personal details and title choices apply. Existing notes, titles, participants and dates are preserved. Matching recordings move to the current destination even if metadata is complete. This replaces manual folder placement. With no applicable destination, the existing folder stays unchanged. A saved hash can identify an upload for folder placement even when the local file is unavailable. AudioScope only requests folder creation and recording field updates. It sends no audio and requests no retranscription. Run the hash check first if your local history is incomplete. Server-only files with no matching local audio or reference cannot be reconstructed. Avoid editing the same notes while a repair is running.

## What Speakr receives

Both paths send the original file bytes including embedded tags. Speakr may convert files during processing. AudioScope supplies a title, meeting date with offset, modification time when known, language and folder if configured, and a SHA-256 external reference. Technical details go into recording notes. Depending on the source these include format, byte count, duration, audio codecs, channels, sample rate, bit rate, media dates, automatic capture, call direction and app, mix settings, source timing, gain, clipping, dropped samples and markers. Notes use bounded lengths and omit raw logs, storage URIs and credentials.

Mixes use their session start. Folder files use the file timestamp unless a supported date appears in the filename. Explicit timestamps with UTC offsets take precedence. Voice YYMMDD_HHMMSS filenames use the phone time zone. The length filter checks Android's metadata reader and falls back to audio track duration. When neither gives a reliable duration, use Queue individually to send the file with the filter still enabled.

In **Settings → Speakr uploads → What Speakr receives**, two options start off.

- **Use local titles** sends local titles and usable filenames, which may identify people.
- **Include personal recording details** adds available names, numbers, device and track names, marker labels and media credits to notes. A known caller can populate Participants. Timestamped call filenames with an explicit in/out direction and phone number can also supply that number. Existing participants on a replay are left alone.

These choices control extra fields. They cannot redact the recording or embedded tags. Earlier uploads are unchanged. Deleting a local recording leaves accepted server copies in place.

## Design references

The optional feature uses native Android scheduling and folder grants. The design drew on Immich’s [background upload service](https://github.com/immich-app/immich/blob/9fb8ce76f51f86d7d84e876dc7628e8fc3f00278/mobile/lib/services/background_upload.service.dart), [backup candidate selection](https://github.com/immich-app/immich/blob/9fb8ce76f51f86d7d84e876dc7628e8fc3f00278/mobile/lib/infrastructure/repositories/backup.repository.dart) and [backup options](https://github.com/immich-app/immich/blob/9fb8ce76f51f86d7d84e876dc7628e8fc3f00278/mobile/lib/domain/models/config/backup_config.dart). The server interface follows [Speakr’s versioned API](https://github.com/murtaza-nasir/speakr/blob/v0.12.21/src/api/api_v1.py).
