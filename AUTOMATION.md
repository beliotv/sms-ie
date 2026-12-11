# Sending SMS to an n8n webhook

This fork (`ke.co.beliot.sms_ie`) can send received SMS from chosen senders to a webhook, for
example in n8n. MacroDroid (or Tasker, or ADB) starts each run with a broadcast; the app sends
everything those senders have sent since the last successful run, and keeps retrying if the
webhook is unreachable.

- [Set up the app](#1-set-up-the-app)
- [Set up n8n](#2-set-up-n8n)
- [Set up MacroDroid](#3-set-up-macrodroid)
- [The broadcast](#the-broadcast)
- [What is sent](#what-is-sent)
- [Progress, retries and notifications](#progress-retries-and-notifications)
- [Troubleshooting](#troubleshooting)

## 1. Set up the app

1. Install the release APK built by GitHub Actions (artifact `ke.co.beliot.sms_ie.standard.release`).
   It installs next to upstream SMS Import / Export, not over it.
2. Open the app once and allow **SMS** access when asked (needed to read messages), and allow
   **notifications** (to see results).
3. Settings → **Webhook**:
   - **Webhook URL**: e.g. `https://n8n.beliot.co.ke/webhook/sms-ie`. Must be HTTPS.
   - **Secret**: a long random string, e.g. from `openssl rand -hex 32`. The app sends it as
     `Authorization: Bearer <secret>`. It is stored encrypted with a key that never leaves the
     phone, so it is not carried over by backups: after moving to a new phone, enter it again.
   - **Send test**: POSTs `[]` with the header `X-Webhook-Test: true` and shows the HTTP status.
     Do this after setting up n8n; you should see 200.
4. Recommended: Settings → Scheduled export → **Disable battery optimizations**, so Android does not
   delay runs. (The switch only appears once scheduled export is on; you can turn it on, set this,
   and turn scheduled export off again.)

## 2. Set up n8n

Import [`n8n/sms-ie-webhook.json`](n8n/sms-ie-webhook.json) (Workflows → Import from file). It:

1. receives the POST on `/webhook/sms-ie`, checking the secret with a **Header Auth** credential
   (a wrong or missing secret gets 403 from n8n, and the app stops and tells you);
2. answers test requests and empty batches straight away with `200 {"ok": true, ...}`;
3. turns each batch into one n8n item per message, adding a `key` field;
4. passes the items to **Process SMS (replace me)**, a placeholder for your own steps;
5. answers `200 {"ok": true, "received": N}` only after that. If one of your steps fails, n8n
   answers 500 instead and the app sends the batch again later, so nothing is lost.

After importing:

1. Create the credential: Credentials → New → **Header Auth**.
   - Name: `Authorization`
   - Value: `Bearer <secret>` (the word Bearer, a space, then the same secret as in the app)
2. Open the **Webhook** node and select that credential.
3. Replace **Process SMS (replace me)** with your own steps, keeping the last one connected to
   **Respond OK**. Each item looks like:

   ```json
   {"_id": "4812", "address": "MPESA", "body": "…", "date": "2026-12-11T10:58:00+03:00",
    "key": "MPESA|4812|1765439880000", "batchIndex": 1, "batchCount": 1}
   ```

4. **Activate** (publish) the workflow. The production URL is `https://<your n8n>/webhook/sms-ie`;
   the `/webhook-test/…` URL only works while the editor is listening.

**Make your processing idempotent, using `key`.** A batch can arrive twice: if n8n accepted it but
the app timed out (30 s) before the answer arrived, the app sends it again. `key` is the sender, the
message ID and the received time, so it is unique per message: store messages with an upsert on
it (e.g. Postgres "Insert or Update" with `key` as the unique column) and a repeated batch changes
nothing. Do not drop duplicates *before* your processing: if
processing then fails, the retried batch would be dropped too, and those messages lost.

If your steps deliberately filter out every message, n8n answers 200 with an empty body, which the
app counts as delivered.

The workflow was tested with n8n 2.50 (Webhook v2, If v2, Code v2, Respond to Webhook v1.1).

## 3. Set up MacroDroid

The quickest way is to import [`macrodroid/sms-to-n8n-webhook.macro`](macrodroid/sms-to-n8n-webhook.macro)
(MacroDroid → Export/Import → Import macro), then edit the `senders` extra. It runs every day at
06:00. To build it by hand instead:

- **Trigger**: **Day/Time Trigger** (fixed time of day), e.g. every day at 06:00.
- **Action**: **Send Intent**:

  | Field | Value |
  |---|---|
  | Target | Broadcast |
  | Action | `ke.co.beliot.sms_ie.SEND_TO_WEBHOOK` |
  | Package | `ke.co.beliot.sms_ie` |
  | Class | `com.github.tmo1.sms_ie.WebhookReceiver` |
  | Extra 1 | name `senders`, type String, value e.g. `MPESA,0712345678` |
  | Extra 2 (optional) | name `since`, type String, value e.g. `2026-01-01` |

  Package and Class must both be filled in: Android does not deliver a broadcast without them to an
  app that is not running.

**MacroDroid must hold the READ_SMS permission.** The app only accepts this broadcast from apps
that can read SMS themselves, because it sends SMS off the phone. Without it, Android drops the
broadcast silently: no run, no notification. In Android Settings → Apps → MacroDroid →
Permissions, allow **SMS**. If MacroDroid offers no SMS permission there, adding an SMS-related
trigger or action to any macro usually makes it ask for one.

Each run ends with a notification, so if the macro fires and no notification appears, the
broadcast did not arrive: check the permission and the Package and Class fields.

You can have several macros with different senders and times. Each sender's progress is tracked on
its own, so a sender that appears in two macros is still sent only once.

## The broadcast

Action `ke.co.beliot.sms_ie.SEND_TO_WEBHOOK`, component
`ke.co.beliot.sms_ie/com.github.tmo1.sms_ie.WebhookReceiver`.

| Extra | Type | Required | Meaning |
|---|---|---|---|
| `senders` | String | yes | Senders, separated by commas (or semicolons, or new lines). Names like `MPESA` match regardless of case; numbers match on their last 9 digits, so `0712345678` and `+254712345678` are the same sender. Short codes (fewer than 9 digits) must match exactly. |
| `since` | String | no | `yyyy-MM-dd`. Only messages received from the start of that day (phone's time zone) are sent. Without it, a sender's whole history is sent on its first run. |
| `reset` | Boolean, or String `true` | no | Forget these senders' progress first, so their messages (from `since`, or all of them) are sent again. |

Test from a computer with ADB:

```
adb shell am broadcast \
  -a ke.co.beliot.sms_ie.SEND_TO_WEBHOOK \
  -n ke.co.beliot.sms_ie/com.github.tmo1.sms_ie.WebhookReceiver \
  --es senders "MPESA,0712345678" \
  --es since 2026-12-01
```

Add `--ez reset true` to send those messages again.

## What is sent

Only **received** SMS (not sent messages, not MMS), oldest first, as a JSON array:

```
POST /webhook/sms-ie
Authorization: Bearer <secret>
Content-Type: application/json; charset=utf-8
X-Batch-Index: 1
X-Batch-Count: 3

[
  {"_id": "4812", "address": "MPESA", "body": "SGH7… Confirmed. Ksh1,000.00 …", "date": "2026-12-11T10:58:00+03:00"}
]
```

| Field | Meaning |
|---|---|
| `_id` | The message's ID on the phone (a string). Unique on this phone, but can be reused after a phone reset, so pair it with `address` and `date` when deduplicating. |
| `address` | The sender, exactly as the phone stored it (e.g. `MPESA`, `+254712345678`). |
| `body` | The message text. |
| `date` | When the phone received it, ISO 8601 with the phone's UTC offset. |

A run with more than 500 messages (typically the first one) is split into several POSTs, sent one
after another; `X-Batch-Index` and `X-Batch-Count` say which one this is (1-based). They describe
the current attempt: if batch 2 of 3 fails, the retry starts again at 1 with the messages still
left. A run with nothing new sends nothing.

## Progress, retries and notifications

- **Progress** is kept per sender: the newest message (by received time, then `_id`) that the
  webhook accepted with a 2xx response. It is saved after every accepted batch, so a run that fails
  halfway resumes where it stopped. A sender added to a macro later gets its own history, from
  `since` if set. Messages that appear later with an older received time (e.g. restored from a
  backup) are not sent.
- **Retries**: network errors, timeouts (30 s) and any non-2xx answer except 401/403 are retried
  automatically, only while the phone is online, waiting about 1 minute, then 2, 4, … up to 5 hours
  between attempts. If the macro fires again while a retry is pending for the same senders, the
  pending run is kept; it will include the newer messages anyway.
- **Notifications** (channel "Webhook alerts"): one after every run ("Sent N messages from …" or
  "No new messages from …"); one on the first failed attempt of a run (later retries stay quiet);
  "Sent N messages … after K failed attempts" when a retried run succeeds; and one for 401/403 or a
  missing URL, secret or permission, which are not retried.
- **Reset**: Settings → Webhook → **Reset webhook progress** forgets the progress of every sender.
  The `reset` extra does the same for just the senders in that broadcast.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| Macro fires, no notification at all | MacroDroid lacks READ_SMS, or Package/Class missing or wrong in the Send Intent action. |
| "Webhook rejected the secret (HTTP 401/403)" | Secret differs between the app and the n8n Header Auth credential (remember the `Bearer ` prefix in n8n). |
| "Could not send … (HTTP 404)" | Workflow not active in n8n, or wrong path in the URL. |
| "Could not send … (HTTP 3xx)" | URL redirects (e.g. `http`→`https` or a missing trailing path); use the final URL. Redirects are not followed, so the secret only goes where you configured it. |
| "No new messages" but you expected some | Those messages were already sent. Use `reset` to send them again. Check the sender spelling (`M-PESA` is not `MPESA`). |
| Runs happen late | Battery optimization; see step 1.4. |
