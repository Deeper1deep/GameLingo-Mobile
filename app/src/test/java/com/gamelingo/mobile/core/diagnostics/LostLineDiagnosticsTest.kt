package com.gamelingo.mobile.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lost-line ledger: reason recording, dedupe, aggregation, export hygiene. */
class LostLineDiagnosticsTest {

    private fun lost(
        ledger: LostLineLedger,
        reason: LostLineReason,
        subtitleId: Long,
        capturedAt: Long = 1_000L,
    ) = ledger.recordLost(
        LostLineLedger.Event(
            atMillis = 2_000L,
            subtitleId = subtitleId,
            reason = reason,
            capturedAtMillis = capturedAt,
            enqueuedAtMillis = capturedAt + 100L,
            sourceChars = 12,
        ),
    )

    @Test
    fun `each drop reason is counted by name`() {
        val ledger = LostLineLedger()
        val reasons = listOf(
            LostLineReason.QUEUE_EXPIRED,
            LostLineReason.QUEUE_OVERFLOW,
            LostLineReason.RATE_LIMIT_PARKED,
            LostLineReason.ENGINE_ERROR,
            LostLineReason.QUOTA,
            LostLineReason.OFFLINE_NO_LOCAL,
            LostLineReason.QUALITY_REJECTED,
            LostLineReason.SUPERSEDED,
            LostLineReason.SESSION_STOPPED,
        )
        reasons.forEachIndexed { index, reason ->
            assertTrue(lost(ledger, reason, subtitleId = index + 1L))
        }
        val summary = ledger.summary()
        assertEquals(reasons.size, summary.lost)
        reasons.forEach { assertEquals(1, summary.byReason[it]) }
    }

    @Test
    fun `a line is counted once - first terminal outcome wins`() {
        val ledger = LostLineLedger()
        // Quality rejection remembered first, generic worker failure second.
        assertTrue(lost(ledger, LostLineReason.QUALITY_REJECTED, subtitleId = 7L))
        assertFalse(lost(ledger, LostLineReason.ENGINE_ERROR, subtitleId = 7L))
        assertFalse(ledger.recordShown(subtitleId = 7L, capturedAtMillis = 1_000L))
        val summary = ledger.summary()
        assertEquals(1, summary.lost)
        assertEquals(0, summary.shown)
        assertEquals(1, summary.byReason[LostLineReason.QUALITY_REJECTED])
    }

    @Test
    fun `shown then lost for the same appearance counts as shown`() {
        val ledger = LostLineLedger()
        assertTrue(ledger.recordShown(subtitleId = 3L, capturedAtMillis = 500L))
        assertFalse(lost(ledger, LostLineReason.SUPERSEDED, subtitleId = 3L, capturedAt = 500L))
        assertEquals(1, ledger.summary().shown)
        assertEquals(0, ledger.summary().lost)
    }

    @Test
    fun `reading-level reasons never inflate the lost-line rate`() {
        val ledger = LostLineLedger()
        repeat(50) { lost(ledger, LostLineReason.OCR_UNSTABLE, subtitleId = 0L) }
        repeat(20) { lost(ledger, LostLineReason.DEDUPED, subtitleId = 0L) }
        repeat(5) { lost(ledger, LostLineReason.OCR_REJECTED, subtitleId = 0L) }
        ledger.recordShown(subtitleId = 1L, capturedAtMillis = 100L)
        lost(ledger, LostLineReason.ENGINE_ERROR, subtitleId = 2L)
        val summary = ledger.summary()
        assertEquals(1, summary.lost)
        assertEquals(50, summary.readingLevel[LostLineReason.OCR_UNSTABLE])
        assertEquals(20, summary.readingLevel[LostLineReason.DEDUPED])
        assertEquals(5, summary.readingLevel[LostLineReason.OCR_REJECTED])
        assertEquals(0.5, summary.lostRate, 0.0001)
    }

    @Test
    fun `lost rate is minus one until a line is decided`() {
        assertEquals(-1.0, LostLineLedger().summary().lostRate, 0.0)
    }

    @Test
    fun `session rollover keeps the last session summary`() {
        val ledger = LostLineLedger()
        ledger.recordShown(subtitleId = 1L, capturedAtMillis = 100L)
        lost(ledger, LostLineReason.QUEUE_EXPIRED, subtitleId = 2L)
        ledger.endSession()
        ledger.beginSession()
        assertEquals(0, ledger.summary().lost)
        val last = ledger.lastSessionSummary()
        assertEquals(1, last?.shown)
        assertEquals(1, last?.lost)
        assertEquals(0.5, last?.lostRate ?: -1.0, 0.0001)
    }

    @Test
    fun `worker reason strings map to diagnostics reasons`() {
        assertEquals(
            LostLineReason.QUEUE_OVERFLOW, LostLineReason.fromWorkerReason("overflow"),
        )
        assertEquals(
            LostLineReason.QUEUE_EXPIRED, LostLineReason.fromWorkerReason("expired"),
        )
        assertEquals(
            LostLineReason.RATE_LIMIT_PARKED, LostLineReason.fromWorkerReason("rate_limited"),
        )
        assertEquals(
            LostLineReason.SESSION_STOPPED, LostLineReason.fromWorkerReason("stopped"),
        )
        assertEquals(
            LostLineReason.ENGINE_ERROR, LostLineReason.fromWorkerReason("failed"),
        )
        assertEquals(LostLineReason.UNKNOWN, LostLineReason.fromWorkerReason("???"))
    }

    @Test
    fun `export carries reasons and counts but no text field`() {
        val ledger = LostLineLedger()
        lost(ledger, LostLineReason.QUOTA, subtitleId = 9L)
        val export = ledger.export()
        assertTrue(export.contains("QUOTA=1"))
        assertTrue(export.contains("lostRate=100.0%"))
        assertTrue(export.contains("src=12c"))
        assertFalse(export.contains("text="))
    }

    @Test
    fun `event ring is bounded but counters stay exact`() {
        val ledger = LostLineLedger(capacity = 10)
        repeat(100) { index ->
            lost(ledger, LostLineReason.ENGINE_ERROR, subtitleId = index + 1L, capturedAt = index.toLong())
        }
        assertEquals(10, ledger.snapshot().size)
        assertEquals(100, ledger.summary().lost)
    }
}
