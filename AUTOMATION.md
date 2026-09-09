# External export trigger

This fork adds a broadcast so automation apps (MacroDroid, Tasker, ADB) can start the **same** export path as scheduled export: messages / calls / contacts written into the SAF directory already chosen in Settings.

Wipe and import are **not** exposed.

## Prerequisites

1. Grant SMS I/E `READ_SMS` (and contacts / call log if those types are enabled).
2. Settings → enable scheduled export **or** at least pick **Export to directory**. The worker reads that tree URI. An empty URI fails with `Invalid URI`.
3. Disable battery optimizations if exports are large.
4. The sending app must hold `android.permission.READ_SMS` (the receiver is gated on it).

## Intent

| Field | Value |
|---|---|
| Package | `com.github.tmo1.sms_ie` |
| Action | `com.github.tmo1.sms_ie.EXPORT_NOW` |
| Component (optional) | `com.github.tmo1.sms_ie/.ExportNowReceiver` |
| Extras | none |

Must be an **explicit** intent (package or component set). Implicit broadcasts are not reliable on modern Android.

A second `EXPORT_NOW` while an export is already queued is ignored (`ExistingWorkPolicy.KEEP`).

## MacroDroid

Action: **Send Intent**

- Target: Broadcast
- Action: `com.github.tmo1.sms_ie.EXPORT_NOW`
- Package: `com.github.tmo1.sms_ie`
- Class: `com.github.tmo1.sms_ie.ExportNowReceiver`

Wait for SMS I/E’s success/failure notification, then upload or sync the zip from the export folder (`messages-yyyy-MM-dd.zip`).

## ADB

```
adb shell am broadcast \\
  -a com.github.tmo1.sms_ie.EXPORT_NOW \\
  -n com.github.tmo1.sms_ie/.ExportNowReceiver
```

(ADB is not subject to the `READ_SMS` permission check the same way a third-party app is.)

## Output

Same as scheduled export:

- `messages-yyyy-MM-dd.zip` containing `messages.ndjson` and optional `data/`
- `calls-yyyy-MM-dd.json` / `contacts-yyyy-MM-dd.json` if those toggles are on

Active message filters still apply (AND only).
