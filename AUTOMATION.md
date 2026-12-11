# External export trigger

This fork adds a broadcast so automation apps (MacroDroid, Tasker, ADB) can start the **same** export path as scheduled export: messages / calls / contacts written into the SAF directory already chosen in Settings.

Wipe and import are **not** exposed.

## Prerequisites

1. Grant SMS I/E `READ_SMS` (and contacts / call log if those types are enabled).
2. Settings → enable scheduled export **or** at least pick **Export to directory**. The worker reads that tree URI. An empty URI fails with `Invalid URI`.
3. Disable battery optimizations if exports are large.
4. The sending app must hold `android.permission.READ_SMS` (the receiver is gated on it). If it does not, Android drops the broadcast silently: no error, no export. Check the sending app's permissions first (in MacroDroid: Android Settings → Apps → MacroDroid → Permissions → SMS).
5. For a stable output filename, enable **Delete old exports** and **Remove datestamps from filenames**. See [Output](#output).

## Intent

| Field | Value |
|---|---|
| Package | `com.github.tmo1.sms_ie` |
| Action | `com.github.tmo1.sms_ie.EXPORT_NOW` |
| Component (optional) | `com.github.tmo1.sms_ie/.ExportNowReceiver` |
| Extras | none |

Must be an **explicit** intent (package or component set). Implicit broadcasts are not reliable on modern Android.

A second `EXPORT_NOW` while an export is already queued is ignored (`ExistingWorkPolicy.KEEP`).

An on-demand export does not affect the regular schedule: it does not queue another scheduled export, and it does not update the "last successful scheduled export" time that the next scheduled export is calculated from.

## Debug builds

Since upstream v2.13.0, debug builds (including the APK built by GitHub Actions) use the application ID `com.github.tmo1.sms_ie.debug`, so they can be installed next to a release build. For a debug build, use:

- Package: `com.github.tmo1.sms_ie.debug`
- Class: `com.github.tmo1.sms_ie.ExportNowReceiver` (the class name does not change)

The action string stays `com.github.tmo1.sms_ie.EXPORT_NOW`.

## MacroDroid

Action: **Send Intent**

- Target: Broadcast
- Action: `com.github.tmo1.sms_ie.EXPORT_NOW`
- Package: `com.github.tmo1.sms_ie`
- Class: `com.github.tmo1.sms_ie.ExportNowReceiver`

Wait for SMS I/E’s success/failure notification, then upload or sync the zip from the export folder (see [Output](#output) for the filename).

## ADB

```
adb shell am broadcast \
  -a com.github.tmo1.sms_ie.EXPORT_NOW \
  -n com.github.tmo1.sms_ie/.ExportNowReceiver
```

(For a debug build: `-n com.github.tmo1.sms_ie.debug/com.github.tmo1.sms_ie.ExportNowReceiver`.)

(ADB is not subject to the `READ_SMS` permission check the same way a third-party app is.)

## Output

Same as scheduled export:

- `messages-yyyy-MM-dd.zip` containing `messages.ndjson` and optional `data/`
- `calls-yyyy-MM-dd.json` / `contacts-yyyy-MM-dd.json` if those toggles are on

Android does not overwrite an existing file, so a second export on the same day is saved as `messages-yyyy-MM-dd (1).zip`. A macro that looks for `messages-yyyy-MM-dd.zip` would then pick up the older file. With **Delete old exports** and **Remove datestamps from filenames** both enabled, every export ends up as `messages.zip` (and `calls.json` / `contacts.json`), which is the simplest name for automation to pick up.

Active message filters still apply (AND only).
