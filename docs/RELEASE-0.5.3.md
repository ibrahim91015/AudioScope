# AudioScope 0.5.3

Open **Sessions**, select a recording and tap **Delete recording** below its playback and sharing controls. Confirm **Delete** to remove the whole session. This cannot be undone.

- Removes all tracks, mixes, encoded and raw audio, bookmarks, timestamps, waveform caches, metadata and the cached share ZIP.
- Removes matching AudioScope log entries, local diagnostic references, alert history and active notifications. New recordings keep separate event logs. Earlier versions sometimes stored events without a recording ID, so matching older entries is best effort.
- Checks linked copies in Files and custom folders against the saved audio or metadata before deleting them. If verification fails, reconnect the folder and retry. **Delete locally** discards the links and leaves remaining external copies in place.
- Stops playback of the selected recording, protects active captures and keeps interrupted cleanup accessible from Sessions.

Deletion covers files and records controlled by AudioScope. Copies moved or shared elsewhere, provider trash, backups, Android notification history and the phone’s own call log can remain. This is ordinary file deletion and does not guarantee forensic erasure.

This build retains the [Android 17 reconnection and screen-off changes](https://github.com/ibrahim91015/AudioScope/blob/main/docs/VALIDATION-0.5.3-rc2.md). Phone validation of deletion is pending.
