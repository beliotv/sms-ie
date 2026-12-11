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

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Pure logic for sending received SMS to a webhook. Nothing here touches Android APIs, so it can be
// unit tested on a plain JVM; WebhookWorker does the Android side (querying, HTTP, notifications).

/** Maximum number of messages in one POST. Larger backlogs are split into several POSTs. */
const val WEBHOOK_BATCH_SIZE = 500

/** One received SMS, reduced to the fields that are sent. */
data class SmsRecord(val id: Long, val address: String, val body: String, val dateMillis: Long)

/** A sender as written in the `senders` extra, plus the key used to match and track it. */
data class Sender(val label: String, val key: String)

/**
 * The newest message from one sender that the webhook has accepted. Messages are ordered by
 * received time, with the message ID breaking ties between messages received in the same
 * millisecond. The ID alone is not used, because Android can give a restored or imported old
 * message a new, higher ID.
 */
data class Watermark(val dateMillis: Long, val id: Long) {
    fun isBefore(record: SmsRecord): Boolean =
        record.dateMillis > dateMillis || (record.dateMillis == dateMillis && record.id > id)

    fun encode(): String = "$dateMillis:$id"

    companion object {
        fun decode(value: String?): Watermark? {
            val parts = value?.split(':') ?: return null
            if (parts.size != 2) return null
            val date = parts[0].toLongOrNull() ?: return null
            val id = parts[1].toLongOrNull() ?: return null
            return Watermark(date, id)
        }
    }
}

/** How the worker should treat an HTTP response. */
enum class WebhookOutcome { SUCCESS, AUTH_FAILURE, RETRY }

object WebhookCore {
    // Phone numbers match on their last 9 digits, which is the length of a Kenyan subscriber
    // number without the 0 or +254 prefix, so 0712345678 and +254712345678 are the same sender.
    private const val NUMBER_MATCH_DIGITS = 9

    private val NUMBER_CHARS = Regex("""^[+\d\s().-]+$""")

    /**
     * Returns the key a sender address is matched and tracked by, or null for a blank address.
     *
     * - Addresses made only of digits and phone punctuation are numbers. Numbers with at least 9
     *   digits are keyed by their last 9 digits; shorter ones (short codes like 22141) by all of
     *   their digits.
     * - Anything else is a sender name like MPESA, keyed case-insensitively.
     */
    fun senderKey(address: String): String? {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return null
        if (NUMBER_CHARS.matches(trimmed)) {
            val digits = trimmed.filter { it.isDigit() }
            if (digits.isEmpty()) return null
            return "n:" + digits.takeLast(NUMBER_MATCH_DIGITS)
        }
        return "a:" + trimmed.lowercase(Locale.ROOT)
    }

    /**
     * Parses the `senders` extra: senders separated by commas, semicolons or new lines. Blank
     * entries are dropped, and entries with the same key are kept once (the first spelling wins).
     */
    fun parseSenders(raw: String?): List<Sender> {
        if (raw == null) return emptyList()
        val seen = HashSet<String>()
        val senders = ArrayList<Sender>()
        for (part in raw.split(',', ';', '\n')) {
            val label = part.trim()
            val key = senderKey(label) ?: continue
            if (seen.add(key)) senders.add(Sender(label, key))
        }
        return senders
    }

    /**
     * Parses the `since` extra, a date in yyyy-MM-dd form, as the start of that day in [timeZone].
     * Returns null for a missing or blank value. Throws [IllegalArgumentException] for anything
     * else that is not a valid date.
     */
    fun parseSince(raw: String?, timeZone: TimeZone): Long? {
        val value = raw?.trim()
        if (value.isNullOrEmpty()) return null
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            this.timeZone = timeZone
            isLenient = false
        }
        try {
            if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(value)) throw ParseException(value, 0)
            return format.parse(value)!!.time
        } catch (e: ParseException) {
            throw IllegalArgumentException("Invalid 'since' date '$value': expected yyyy-MM-dd", e)
        }
    }

    /**
     * The earliest received time worth querying for: messages before it cannot be pending.
     * Returns null when every message must be read (some sender has no progress yet and no
     * `since` date is set).
     */
    fun queryLowerBound(
        senders: List<Sender>, sinceMillis: Long?, watermarks: Map<String, Watermark>,
    ): Long? {
        var lowest: Long? = null
        for (sender in senders) {
            val from = watermarks[sender.key]?.dateMillis ?: sinceMillis ?: return null
            // A `since` date later than a sender's progress raises that sender's starting point.
            val effective = if (sinceMillis != null) maxOf(from, sinceMillis) else from
            lowest = if (lowest == null) effective else minOf(lowest, effective)
        }
        return lowest
    }

    /**
     * Picks the messages to send, oldest first: those from one of [senders], received at or after
     * [sinceMillis] if set, and newer than that sender's watermark.
     */
    fun selectPending(
        records: Sequence<SmsRecord>,
        senders: List<Sender>,
        sinceMillis: Long?,
        watermarks: Map<String, Watermark>,
    ): List<SmsRecord> {
        val keys = senders.mapTo(HashSet()) { it.key }
        return records.filter { record ->
            val key = senderKey(record.address) ?: return@filter false
            if (key !in keys) return@filter false
            if (sinceMillis != null && record.dateMillis < sinceMillis) return@filter false
            watermarks[key]?.isBefore(record) ?: true
        }.sortedWith(compareBy<SmsRecord> { it.dateMillis }.thenBy { it.id }).toList()
    }

    /** Splits pending messages into POST-sized batches, keeping their order. */
    fun batches(pending: List<SmsRecord>, size: Int = WEBHOOK_BATCH_SIZE): List<List<SmsRecord>> {
        require(size > 0) { "Batch size must be positive" }
        return pending.chunked(size)
    }

    /**
     * Returns the watermarks after [batch] was accepted: each sender in the batch moves to its
     * newest message in it. Watermarks never move backwards.
     */
    fun advance(watermarks: Map<String, Watermark>, batch: List<SmsRecord>): Map<String, Watermark> {
        val result = HashMap(watermarks)
        for (record in batch) {
            val key = senderKey(record.address) ?: continue
            val current = result[key]
            if (current == null || current.isBefore(record)) {
                result[key] = Watermark(record.dateMillis, record.id)
            }
        }
        return result
    }

    /** Formats a received time as ISO 8601 with the offset of [timeZone], e.g. 2026-12-11T10:58:00+03:00. */
    fun formatDate(millis: Long, timeZone: TimeZone): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(Date(millis))

    /** The POST body: a JSON array of {_id, address, body, date}. */
    fun toJson(batch: List<SmsRecord>, timeZone: TimeZone): String = buildJsonArray {
        for (record in batch) {
            addJsonObject {
                put("_id", record.id.toString())
                put("address", record.address)
                put("body", record.body)
                put("date", formatDate(record.dateMillis, timeZone))
            }
        }
    }.toString()

    /**
     * 2xx is success. 401 and 403 mean the secret is wrong, which retrying cannot fix. Anything
     * else (including network errors, reported as null) is retried later.
     */
    fun classify(httpStatus: Int?): WebhookOutcome = when {
        httpStatus != null && httpStatus in 200..299 -> WebhookOutcome.SUCCESS
        httpStatus == 401 || httpStatus == 403 -> WebhookOutcome.AUTH_FAILURE
        else -> WebhookOutcome.RETRY
    }

    /** Only HTTPS URLs with a host are accepted, so the secret is never sent in the clear. */
    fun isValidWebhookUrl(url: String?): Boolean {
        val value = url?.trim() ?: return false
        return Regex("""^https://[^/\s?#]+(/\S*)?$""", RegexOption.IGNORE_CASE).matches(value)
    }

    /** Name for the unique work of one sender set, so one set never runs twice at the same time. */
    fun uniqueWorkName(senders: List<Sender>): String =
        "webhook:" + senders.map { it.key }.sorted().joinToString(",")
}
