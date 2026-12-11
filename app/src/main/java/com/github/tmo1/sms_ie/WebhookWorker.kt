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
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.Telephony
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.TimeZone

/**
 * Sends received SMS from a set of senders to the configured webhook, in batches of up to 500,
 * oldest first. Progress is saved after every accepted batch, so a failed run resumes where it
 * stopped. Network errors and non-2xx responses are retried with exponential backoff (WorkManager
 * caps the wait at 5 hours); 401/403 and configuration problems are not.
 *
 * Notifications: a success notification after every run (including runs with nothing new), a
 * failure notification on the first failed attempt of a run, and one for every 401/403.
 */
class WebhookWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    companion object {
        const val TAG = "webhook"
        const val KEY_SENDERS = "senders"
        const val KEY_SINCE = "since"
        private const val NOTIFICATION_ID_FOREGROUND = 3
        // Messages sent by earlier, failed attempts of this run, so the final notification can
        // report the run's total. Keyed by work request ID, removed when the run ends.
        private const val PREFS_RUN_TOTALS = "webhook_run_totals"
    }

    private val senders = WebhookCore.parseSenders(inputData.getString(KEY_SENDERS))
    private val sinceRaw = inputData.getString(KEY_SINCE)
    private val workName = WebhookCore.uniqueWorkName(senders)
    private val notificationId = WebhookNotifier.idFor(workName)
    private val senderList = senders.joinToString(", ") { it.label }
    private val runTotals = appContext.getSharedPreferences(PREFS_RUN_TOTALS, Context.MODE_PRIVATE)
    private val runKey = id.toString()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        if (senders.isEmpty()) return@withContext fail(context.getString(R.string.webhook_error_no_senders))
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) return@withContext fail(context.getString(R.string.webhook_error_no_read_sms))

        val url = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_WEBHOOK_URL, null)
        if (!WebhookCore.isValidWebhookUrl(url)) {
            return@withContext fail(context.getString(R.string.webhook_error_no_url))
        }
        val secret = WebhookSecret.retrieve(context)
            ?: return@withContext fail(context.getString(R.string.webhook_error_no_secret))

        val timeZone = TimeZone.getDefault()
        val sinceMillis = try {
            WebhookCore.parseSince(sinceRaw, timeZone)
        } catch (e: IllegalArgumentException) {
            return@withContext fail(context.getString(R.string.webhook_error_bad_since, sinceRaw))
        }

        val progress = WebhookProgress(context)
        var watermarks = progress.load(senders)
        val pending = try {
            WebhookCore.selectPending(
                readInbox(WebhookCore.queryLowerBound(senders, sinceMillis, watermarks)),
                senders, sinceMillis, watermarks,
            )
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Reading SMS for webhook failed", e)
            return@withContext fail(context.getString(R.string.webhook_error_read_failed, e.message))
        }
        val batches = WebhookCore.batches(pending)
        Log.i(LOG_TAG, "Webhook: ${pending.size} pending message(s) in ${batches.size} batch(es) for $senderList")

        var sentThisAttempt = 0
        for ((index, batch) in batches.withIndex()) {
            if (isStopped) return@withContext Result.retry()
            val headers = mapOf(
                "X-Batch-Index" to (index + 1).toString(),
                "X-Batch-Count" to batches.size.toString(),
            )
            var errorDetail: String? = null
            val status = try {
                WebhookHttp.post(url!!, secret, WebhookCore.toJson(batch, timeZone), headers)
            } catch (e: IOException) {
                Log.w(LOG_TAG, "Webhook POST failed", e)
                errorDetail = e.message ?: e.javaClass.simpleName
                null
            }
            when (WebhookCore.classify(status)) {
                WebhookOutcome.SUCCESS -> {
                    watermarks = WebhookCore.advance(watermarks, batch)
                    progress.save(watermarks)
                    sentThisAttempt += batch.size
                }

                WebhookOutcome.AUTH_FAILURE -> {
                    addToRunTotal(sentThisAttempt)
                    return@withContext fail(context.getString(R.string.webhook_error_auth, status))
                }

                WebhookOutcome.RETRY -> {
                    addToRunTotal(sentThisAttempt)
                    val reason = if (status != null) "HTTP $status" else errorDetail
                    // Only the first failed attempt of a run notifies; later retries stay quiet
                    // until the run succeeds.
                    if (runAttemptCount == 0) {
                        WebhookNotifier.notify(
                            context, notificationId, context.getString(R.string.webhook_failed_title),
                            context.getString(R.string.webhook_failed_retrying, senderList, reason),
                        )
                    }
                    return@withContext Result.retry()
                }
            }
        }

        val total = sentThisAttempt + takeRunTotal()
        val text = when {
            total == 0 -> context.getString(R.string.webhook_success_nothing_new, senderList)
            runAttemptCount > 0 -> context.getString(R.string.webhook_success_after_retry, total, senderList, runAttemptCount)
            else -> context.getString(R.string.webhook_success, total, senderList)
        }
        WebhookNotifier.notify(context, notificationId, context.getString(R.string.webhook_success_title), text)
        Result.success()
    }

    /** A failure that retrying cannot fix: notify and end the run. */
    private fun fail(message: String): Result {
        Log.e(LOG_TAG, "Webhook run failed: $message")
        takeRunTotal()
        WebhookNotifier.notify(
            applicationContext, notificationId,
            applicationContext.getString(R.string.webhook_failed_title), message,
        )
        return Result.failure()
    }

    private fun addToRunTotal(count: Int) {
        if (count == 0) return
        runTotals.edit(commit = true) { putInt(runKey, runTotals.getInt(runKey, 0) + count) }
    }

    private fun takeRunTotal(): Int {
        val total = runTotals.getInt(runKey, 0)
        runTotals.edit(commit = true) { remove(runKey) }
        return total
    }

    /** Received SMS at or after [fromMillis] (all of them if null), with the fields that are sent. */
    private fun readInbox(fromMillis: Long?): Sequence<SmsRecord> {
        val keys = senders.mapTo(HashSet()) { it.key }
        val records = ArrayList<SmsRecord>()
        applicationContext.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            fromMillis?.let { "${Telephony.Sms.DATE} >= ?" },
            fromMillis?.let { arrayOf(it.toString()) },
            "${Telephony.Sms.DATE} ASC, ${Telephony.Sms._ID} ASC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
            val addressCol = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val bodyCol = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val dateCol = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
            while (cursor.moveToNext()) {
                val address = cursor.getString(addressCol) ?: continue
                // Drop other senders here to keep memory low on phones with large inboxes.
                val key = WebhookCore.senderKey(address) ?: continue
                if (key !in keys) continue
                records.add(
                    SmsRecord(
                        id = cursor.getLong(idCol),
                        address = address,
                        body = cursor.getString(bodyCol) ?: "",
                        dateMillis = cursor.getLong(dateCol),
                    )
                )
            }
        } ?: throw IOException("SMS inbox query returned nothing")
        return records.asSequence()
    }

    // Used when the run is expedited on Android 11 and older, which runs it as a foreground service.
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID_PERSISTENT)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(applicationContext.getString(R.string.webhook_sending))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        return ForegroundInfo(NOTIFICATION_ID_FOREGROUND, notification, type)
    }
}
