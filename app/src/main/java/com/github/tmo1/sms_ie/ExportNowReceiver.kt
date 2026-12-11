/*
 * SMS Import / Export: a simple Android app for importing and exporting SMS and MMS messages,
 * call logs, contacts, and blocked numbers from and to JSON / NDJSON files.
 *
 * Copyright (c) 2021-2026 Thomas More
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
 * along with SMS Import / Export.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.github.tmo1.sms_ie

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf

/**
 * Starts a scheduled-style export immediately.
 *
 * Send an *explicit* broadcast:
 *   action   = [ACTION_EXPORT_NOW]
 *   package  = com.github.tmo1.sms_ie
 *
 * The caller must hold [android.Manifest.permission.READ_SMS] (enforced by the manifest).
 * The worker uses the export directory and options already saved in Settings. The export is
 * flagged as on-demand, so it does not reschedule or shift the regular scheduled export.
 * No destination Uri extra is accepted — wipe/import are not exposed.
 */
class ExportNowReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXPORT_NOW) {
            Log.w(LOG_TAG, "ExportNowReceiver ignored unexpected action: ${intent.action}")
            return
        }

        Log.i(LOG_TAG, "EXPORT_NOW received from uid=${binderCallingUid()}")

        val request = OneTimeWorkRequestBuilder<ImportExportWorker>()
            .addTag(ImportExportWorker.TAG_ON_DEMAND_EXPORT)
            .setInputData(workDataOf(ImportExportWorker.KEY_ON_DEMAND to true))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private fun binderCallingUid(): Int =
        try {
            android.os.Binder.getCallingUid()
        } catch (_: Exception) {
            -1
        }

    companion object {
        const val ACTION_EXPORT_NOW = "com.github.tmo1.sms_ie.EXPORT_NOW"
        const val UNIQUE_WORK_NAME = "export_now"
    }
}
