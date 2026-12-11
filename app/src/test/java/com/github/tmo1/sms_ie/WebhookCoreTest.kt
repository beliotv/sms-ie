package com.github.tmo1.sms_ie

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.TimeZone

class WebhookCoreTest {
    private val nairobi = TimeZone.getTimeZone("Africa/Nairobi")

    private fun sms(id: Long, address: String, date: Long, body: String = "m$id") =
        SmsRecord(id, address, body, date)

    private fun senders(raw: String) = WebhookCore.parseSenders(raw)

    // --- sender matching ---

    @Test
    fun numbersMatchAcrossLocalAndInternationalForms() {
        val key = WebhookCore.senderKey("0712345678")
        assertEquals("n:712345678", key)
        assertEquals(key, WebhookCore.senderKey("+254712345678"))
        assertEquals(key, WebhookCore.senderKey("254712345678"))
        assertEquals(key, WebhookCore.senderKey("+254 712 345-678"))
        assertEquals(key, WebhookCore.senderKey("(0712) 345678"))
    }

    @Test
    fun differentNumbersDoNotMatch() {
        assertFalse(WebhookCore.senderKey("0712345678") == WebhookCore.senderKey("0712345679"))
        assertFalse(WebhookCore.senderKey("0712345678") == WebhookCore.senderKey("0112345678"))
    }

    @Test
    fun shortCodesMatchExactly() {
        assertEquals("n:22141", WebhookCore.senderKey("22141"))
        assertFalse(WebhookCore.senderKey("22141") == WebhookCore.senderKey("122141"))
    }

    @Test
    fun namesMatchIgnoringCaseAndSpaces() {
        assertEquals("a:mpesa", WebhookCore.senderKey("MPESA"))
        assertEquals("a:mpesa", WebhookCore.senderKey(" mpesa "))
        assertEquals("a:mpesa", WebhookCore.senderKey("MPesa"))
        assertFalse(WebhookCore.senderKey("MPESA") == WebhookCore.senderKey("M-PESA"))
    }

    @Test
    fun namesContainingDigitsAreNames() {
        assertEquals("a:safaricom1", WebhookCore.senderKey("Safaricom1"))
    }

    @Test
    fun blankAddressesHaveNoKey() {
        assertNull(WebhookCore.senderKey(""))
        assertNull(WebhookCore.senderKey("   "))
        assertNull(WebhookCore.senderKey("+-"))
    }

    @Test
    fun parseSendersSplitsTrimsAndDeduplicates() {
        val parsed = senders(" MPESA, Safaricom ;+254712345678\n0712345678,, mpesa ")
        assertEquals(listOf("MPESA", "Safaricom", "+254712345678"), parsed.map { it.label })
        assertEquals(listOf("a:mpesa", "a:safaricom", "n:712345678"), parsed.map { it.key })
        assertTrue(senders("").isEmpty())
        assertTrue(senders(" , ;").isEmpty())
        assertTrue(WebhookCore.parseSenders(null).isEmpty())
    }

    // --- since ---

    @Test
    fun sinceIsStartOfDayInLocalTime() {
        // 2026-01-01T00:00:00+03:00 == 2025-12-31T21:00:00Z
        assertEquals(1767214800000L, WebhookCore.parseSince("2026-01-01", nairobi))
        assertNull(WebhookCore.parseSince(null, nairobi))
        assertNull(WebhookCore.parseSince("  ", nairobi))
    }

    @Test
    fun invalidSinceIsRejected() {
        for (bad in listOf("2026-13-01", "2026-02-30", "01/01/2026", "2026-1-1", "yesterday")) {
            try {
                WebhookCore.parseSince(bad, nairobi)
                fail("Accepted '$bad'")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    // --- selection ---

    @Test
    fun selectsOnlyRequestedSendersOldestFirst() {
        val records = sequenceOf(
            sms(3, "MPESA", 300),
            sms(1, "Bank", 100),
            sms(2, "+254712345678", 200),
            sms(4, "mpesa", 150),
        )
        val pending = WebhookCore.selectPending(records, senders("MPESA,0712345678"), null, emptyMap())
        assertEquals(listOf(4L, 2L, 3L), pending.map { it.id })
    }

    @Test
    fun sinceExcludesOlderMessages() {
        val records = sequenceOf(sms(1, "MPESA", 99), sms(2, "MPESA", 100), sms(3, "MPESA", 101))
        val pending = WebhookCore.selectPending(records, senders("MPESA"), 100, emptyMap())
        assertEquals(listOf(2L, 3L), pending.map { it.id })
    }

    @Test
    fun watermarkExcludesAlreadySentMessages() {
        val records = sequenceOf(
            sms(5, "MPESA", 100),
            sms(6, "MPESA", 200),
            sms(7, "MPESA", 200), // same millisecond as the watermark, higher ID: pending
            sms(8, "MPESA", 300),
            sms(2, "MPESA", 200), // same millisecond, lower ID: already sent
        )
        val marks = mapOf("a:mpesa" to Watermark(200, 6))
        val pending = WebhookCore.selectPending(records, senders("MPESA"), null, marks)
        assertEquals(listOf(7L, 8L), pending.map { it.id })
    }

    @Test
    fun restoredMessageWithHigherIdButOlderDateIsNotResent() {
        val records = sequenceOf(sms(9000, "MPESA", 50))
        val marks = mapOf("a:mpesa" to Watermark(200, 6))
        assertTrue(WebhookCore.selectPending(records, senders("MPESA"), null, marks).isEmpty())
    }

    @Test
    fun watermarksArePerSender() {
        val records = sequenceOf(sms(1, "MPESA", 100), sms(2, "Bank", 100), sms(3, "Bank", 50))
        val marks = mapOf("a:mpesa" to Watermark(100, 1))
        // Bank is new to this sender list: its full history is pending.
        val pending = WebhookCore.selectPending(records, senders("MPESA,Bank"), null, marks)
        assertEquals(listOf(3L, 2L), pending.map { it.id })
    }

    // --- query bound ---

    @Test
    fun queryLowerBound() {
        val s = senders("MPESA,Bank")
        val marks = mapOf("a:mpesa" to Watermark(500, 1), "a:bank" to Watermark(300, 1))
        assertEquals(300L, WebhookCore.queryLowerBound(s, null, marks))
        // A sender without progress and no since date: everything must be read.
        assertNull(WebhookCore.queryLowerBound(s, null, mapOf("a:mpesa" to Watermark(500, 1))))
        // ...but with a since date, that sender starts there.
        assertEquals(100L, WebhookCore.queryLowerBound(s, 100, mapOf("a:mpesa" to Watermark(500, 1))))
        // A since date later than all progress raises the bound.
        assertEquals(400L, WebhookCore.queryLowerBound(s, 400, marks))
    }

    // --- batching and progress ---

    @Test
    fun batchesSplitAt500AndKeepOrder() {
        val pending = (1L..1201L).map { sms(it, "MPESA", it) }
        val batches = WebhookCore.batches(pending)
        assertEquals(listOf(500, 500, 201), batches.map { it.size })
        assertEquals(pending, batches.flatten())
        assertTrue(WebhookCore.batches(emptyList()).isEmpty())
    }

    @Test
    fun advanceMovesEachSenderToItsNewestMessage() {
        val batch = listOf(sms(1, "MPESA", 100), sms(2, "+254712345678", 150), sms(3, "mpesa", 200))
        val marks = WebhookCore.advance(mapOf("a:bank" to Watermark(10, 1)), batch)
        assertEquals(Watermark(200, 3), marks["a:mpesa"])
        assertEquals(Watermark(150, 2), marks["n:712345678"])
        assertEquals(Watermark(10, 1), marks["a:bank"])
    }

    @Test
    fun advanceNeverMovesBackwards() {
        val marks = WebhookCore.advance(mapOf("a:mpesa" to Watermark(500, 9)), listOf(sms(1, "MPESA", 100)))
        assertEquals(Watermark(500, 9), marks["a:mpesa"])
    }

    @Test
    fun failedBatchLeavesLaterMessagesPending() {
        // Simulates a run where batch 1 succeeds and batch 2 fails.
        val all = (1L..1200L).map { sms(it, "MPESA", it * 10) }
        val s = senders("MPESA")
        val batches = WebhookCore.batches(WebhookCore.selectPending(all.asSequence(), s, null, emptyMap()))
        val afterFirst = WebhookCore.advance(emptyMap(), batches[0])
        val retry = WebhookCore.selectPending(all.asSequence(), s, null, afterFirst)
        assertEquals((501L..1200L).toList(), retry.map { it.id })
    }

    @Test
    fun watermarkEncodingRoundTrips() {
        val mark = Watermark(1767218400000L, 4812)
        assertEquals(mark, Watermark.decode(mark.encode()))
        assertNull(Watermark.decode(null))
        assertNull(Watermark.decode("garbage"))
        assertNull(Watermark.decode("1:2:3"))
        assertNull(Watermark.decode("x:2"))
    }

    // --- payload ---

    @Test
    fun jsonHasTheFourAgreedFields() {
        val body = "Confirmed. Ksh1,000.00 \"sent\" to\nJOHN \\ DOE 😀"
        val json = WebhookCore.toJson(listOf(sms(4812, "MPESA", 1765439880000L, body)), nairobi)
        val array = Json.parseToJsonElement(json).jsonArray
        assertEquals(1, array.size)
        val obj = array[0].jsonObject
        assertEquals(setOf("_id", "address", "body", "date"), obj.keys)
        assertEquals("4812", obj["_id"]!!.jsonPrimitive.content)
        assertEquals("MPESA", obj["address"]!!.jsonPrimitive.content)
        assertEquals(body, obj["body"]!!.jsonPrimitive.content)
        assertEquals("2025-12-11T10:58:00+03:00", obj["date"]!!.jsonPrimitive.content)
        assertEquals("[]", WebhookCore.toJson(emptyList(), nairobi))
    }

    // --- responses and settings ---

    @Test
    fun classifyResponses() {
        for (code in listOf(200, 201, 204, 299)) assertEquals(WebhookOutcome.SUCCESS, WebhookCore.classify(code))
        assertEquals(WebhookOutcome.AUTH_FAILURE, WebhookCore.classify(401))
        assertEquals(WebhookOutcome.AUTH_FAILURE, WebhookCore.classify(403))
        for (code in listOf(null, 301, 400, 404, 413, 429, 500, 502, 503)) {
            assertEquals(WebhookOutcome.RETRY, WebhookCore.classify(code))
        }
    }

    @Test
    fun onlyHttpsUrlsAreValid() {
        assertTrue(WebhookCore.isValidWebhookUrl("https://n8n.beliot.co.ke/webhook/sms"))
        assertTrue(WebhookCore.isValidWebhookUrl(" https://n8n.beliot.co.ke "))
        assertTrue(WebhookCore.isValidWebhookUrl("HTTPS://host:8443/a?b=c"))
        for (bad in listOf(null, "", "http://n8n.beliot.co.ke/webhook/sms", "n8n.beliot.co.ke", "https://", "https:// x", "ftp://x")) {
            assertFalse("Accepted '$bad'", WebhookCore.isValidWebhookUrl(bad))
        }
    }

    @Test
    fun uniqueWorkNameIgnoresOrderAndSpelling() {
        assertEquals(
            WebhookCore.uniqueWorkName(senders("MPESA,0712345678")),
            WebhookCore.uniqueWorkName(senders("+254712345678, mpesa")),
        )
        assertFalse(
            WebhookCore.uniqueWorkName(senders("MPESA")) == WebhookCore.uniqueWorkName(senders("MPESA,Bank"))
        )
    }
}
