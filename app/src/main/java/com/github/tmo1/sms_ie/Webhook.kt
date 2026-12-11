/*
 * SMS Import / Export: a simple Android app for importing and exporting SMS and MMS messages,
 * call logs, contacts, and blocked numbers from and to JSON / NDJSON files.
 *
 * This file is part of SMS Import / Export.
 *
 * SMS Import / Export is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMS Import / Export is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMS Import / Export.  If not, see <https://www.gnu.org/licenses/>
 *
 */

package com.github.tmo1.sms_ie

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

// Sending received SMS to an n8n (or any HTTPS) webhook. See AUTOMATION.md for how to use it.

const val ACTION_SEND_TO_WEBHOOK = "ke.co.beliot.sms_ie.SEND_TO_WEBHOOK"
const val EXTRA_SENDERS = "senders"
const val EXTRA_SINCE = "since"
const val EXTRA_RESET = "reset"

const val PREF_WEBHOOK_URL = "webhook_url"

private const val CHANNEL_ID_WEBHOOK = "WEBHOOK"
private const val TIMEOUT_MILLIS = 30_000

/**
 * The webhook secret, encrypted with an Android Keystore key that never leaves the device. It is
 * kept in its own preferences file, separate from the app's settings. If the encrypted value is
 * restored onto another device from a backup, it cannot be decrypted there and counts as unset.
 */
object WebhookSecret {
    private const val KEY_ALIAS = "webhook_secret_key"
    private const val PREFS_NAME = "webhook_secret"
    private const val PREF_VALUE = "iv_and_encrypted_secret"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun store(context: Context, secret: String) {
        if (Build.VERSION.SDK_INT < 23) throw IllegalStateException("Requires Android 6 or later")
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
                )
                generateKey()
            }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyStore.getKey(KEY_ALIAS, null))
        val encrypted = cipher.iv + cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
        prefs(context).edit(commit = true) {
            putString(PREF_VALUE, Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
    }

    fun clear(context: Context) {
        prefs(context).edit(commit = true) { remove(PREF_VALUE) }
    }

    /** The secret, or null if none is stored or it cannot be decrypted. */
    fun retrieve(context: Context): String? {
        val stored = prefs(context).getString(PREF_VALUE, null) ?: return null
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = keyStore.getKey(KEY_ALIAS, null) ?: return null
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, bytes, 0, GCM_IV_BYTES))
            cipher.doFinal(bytes, GCM_IV_BYTES, bytes.size - GCM_IV_BYTES).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Cannot decrypt the webhook secret", e)
            null
        }
    }

    fun isSet(context: Context) = retrieve(context) != null
}

/** Per-sender progress: the newest message each sender has had accepted by the webhook. */
class WebhookProgress(context: Context) {
    private val prefs = context.getSharedPreferences("webhook_progress", Context.MODE_PRIVATE)

    fun load(senders: List<Sender>): Map<String, Watermark> = senders.mapNotNull { sender ->
        Watermark.decode(prefs.getString(sender.key, null))?.let { sender.key to it }
    }.toMap()

    fun save(watermarks: Map<String, Watermark>) {
        // commit(), not apply(): progress must be on disk before the next batch is sent.
        prefs.edit(commit = true) {
            for ((key, mark) in watermarks) putString(key, mark.encode())
        }
    }

    /** Forgets progress for [keys], or for every sender if [keys] is null. */
    fun reset(keys: Collection<String>?) {
        prefs.edit(commit = true) {
            if (keys == null) clear() else keys.forEach { remove(it) }
        }
    }
}

object WebhookHttp {
    /**
     * POSTs [body] as JSON and returns the HTTP status. Throws [IOException] on network errors and
     * timeouts. Redirects are not followed, so the secret is only ever sent to the configured URL.
     */
    fun post(url: String, secret: String, body: String, headers: Map<String, String>): Int {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val connection = URI(url.trim()).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MILLIS
            connection.readTimeout = TIMEOUT_MILLIS
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Authorization", "Bearer $secret")
            connection.setRequestProperty("User-Agent", "SMS-IE-Webhook/${BuildConfig.VERSION_NAME}")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            // Read and discard the response so the connection can be reused.
            try {
                (if (status >= 400) connection.errorStream else connection.inputStream)?.use { input ->
                    val buffer = ByteArray(8192)
                    while (input.read(buffer) != -1) { /* discard */ }
                }
            } catch (_: IOException) {
            }
            return status
        } finally {
            connection.disconnect()
        }
    }
}

object WebhookNotifier {
    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID_WEBHOOK,
                    context.getString(R.string.webhook_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = context.getString(R.string.webhook_channel_description) }
            )
        }
    }

    /** One notification slot per sender set, so each macro's latest result replaces its previous one. */
    fun idFor(workName: String) = 10_000 + (workName.hashCode() and 0xFFFF)

    @SuppressLint("MissingPermission") // Checked below; the permission only exists on Android 13+.
    fun notify(context: Context, id: Int, title: String, text: String) {
        val allowed = if (Build.VERSION.SDK_INT >= 33) {
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
        if (!allowed) {
            Log.w(LOG_TAG, "Cannot post webhook notification, permission missing: $title: $text")
            return
        }
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_WEBHOOK)
            .setSmallIcon(R.drawable.ic_scheduled_export_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(id, notification)
    }
}

/** Queues a webhook run for [senders]. A run for the same sender set that is already queued is kept. */
fun enqueueWebhookWork(context: Context, senders: List<Sender>, since: String?) {
    val request = OneTimeWorkRequestBuilder<WebhookWorker>()
        .setInputData(
            workDataOf(
                WebhookWorker.KEY_SENDERS to senders.joinToString(",") { it.label },
                WebhookWorker.KEY_SINCE to since,
            )
        )
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .addTag(WebhookWorker.TAG)
        .build()
    // KEEP: if a run for these senders is still queued or waiting to retry, that run will pick up
    // any newer messages too, so a second one is not needed.
    WorkManager.getInstance(context)
        .enqueueUniqueWork(WebhookCore.uniqueWorkName(senders), ExistingWorkPolicy.KEEP, request)
}

/**
 * Receives `ke.co.beliot.sms_ie.SEND_TO_WEBHOOK` from MacroDroid, Tasker or ADB. Only apps holding
 * READ_SMS can send it (see the manifest), since it causes SMS to be sent off the device.
 *
 * Extras:
 * - `senders` (String, required): sender names and/or numbers, comma separated.
 * - `since` (String, optional): yyyy-MM-dd; only messages received from that day on are sent.
 * - `reset` (Boolean or "true", optional): forget these senders' progress first, so their messages
 *   (from `since`, or all of them) are sent again.
 */
class WebhookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SEND_TO_WEBHOOK) return
        val extras = intent.extras
        val senders = WebhookCore.parseSenders(extras?.getString(EXTRA_SENDERS))
        val since = extras?.getString(EXTRA_SINCE)?.trim()?.takeIf { it.isNotEmpty() }
        val reset = extras?.getString(EXTRA_RESET)?.trim()?.equals("true", ignoreCase = true)
            ?: extras?.getBoolean(EXTRA_RESET, false) ?: false
        val notificationId = WebhookNotifier.idFor(WebhookCore.uniqueWorkName(senders))

        if (senders.isEmpty()) {
            WebhookNotifier.notify(
                context, notificationId, context.getString(R.string.webhook_failed_title),
                context.getString(R.string.webhook_error_no_senders),
            )
            return
        }
        try {
            WebhookCore.parseSince(since, TimeZone.getDefault())
        } catch (e: IllegalArgumentException) {
            WebhookNotifier.notify(
                context, notificationId, context.getString(R.string.webhook_failed_title),
                context.getString(R.string.webhook_error_bad_since, since),
            )
            return
        }

        // Reset here rather than in the worker: a retried run must not reset again and resend
        // batches that were already accepted.
        if (reset) WebhookProgress(context).reset(senders.map { it.key })
        Log.i(LOG_TAG, "Webhook run requested for ${senders.map { it.label }} since=$since reset=$reset")
        enqueueWebhookWork(context, senders, since)
    }
}

/** Whether the webhook URL and secret are both configured. */
fun isWebhookConfigured(context: Context): Boolean {
    val url = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_WEBHOOK_URL, null)
    return WebhookCore.isValidWebhookUrl(url) && WebhookSecret.isSet(context)
}
