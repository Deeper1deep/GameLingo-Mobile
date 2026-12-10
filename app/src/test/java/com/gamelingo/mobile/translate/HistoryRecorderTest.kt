package com.gamelingo.mobile.translate

import com.gamelingo.mobile.data.local.HistoryWriteResult
import com.gamelingo.mobile.data.local.TranslationHistoryEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HistoryRecorderTest {

    private open class FakeStore : HistoryRecorder.Store {
        val rows = linkedMapOf<Long, TranslationHistoryEntity>()
        private var next = 1L

        private fun pruneLocked(cutoffMillis: Long, maxRows: Int): Int {
            var deleted = 0
            val old = rows.entries.filter { it.value.createdAt < cutoffMillis }.map { it.key }
            old.forEach { rows.remove(it); deleted++ }
            val keep = rows.entries
                .sortedWith(compareByDescending<Map.Entry<Long, TranslationHistoryEntity>> { it.value.createdAt }.thenByDescending { it.key })
                .take(maxRows.coerceAtLeast(1)).map { it.key }.toSet()
            rows.keys.filter { it !in keep }.forEach { rows.remove(it); deleted++ }
            return deleted
        }

        override suspend fun insert(entry: TranslationHistoryEntity, cutoffMillis: Long, maxRows: Int): HistoryWriteResult {
            val id = next++; rows[id] = entry
            return HistoryWriteResult(id, pruneLocked(cutoffMillis, maxRows))
        }

        override suspend fun insertUnlessRecentDuplicate(
            entry: TranslationHistoryEntity,
            duplicateSinceMillis: Long,
            cutoffMillis: Long,
            maxRows: Int,
        ): HistoryWriteResult {
            var pruned = pruneLocked(cutoffMillis, maxRows)
            val duplicate = rows.values.any {
                it.sourceText == entry.sourceText && it.translatedText == entry.translatedText &&
                    it.createdAt >= duplicateSinceMillis
            }
            if (duplicate) return HistoryWriteResult(-1L, pruned)
            val id = next++; rows[id] = entry
            pruned += pruneLocked(cutoffMillis, maxRows)
            return HistoryWriteResult(id, pruned)
        }

        override suspend fun update(id: Long, entry: TranslationHistoryEntity, cutoffMillis: Long, maxRows: Int): Int {
            rows[id] = entry
            return pruneLocked(cutoffMillis, maxRows)
        }

        override suspend fun prune(cutoffMillis: Long, maxRows: Int): Int = pruneLocked(cutoffMillis, maxRows)
    }

    private val noId = -1L
    private fun entry(src: String, ar: String, at: Long) =
        TranslationHistoryEntity(sourceText = src, translatedText = ar, engine = "e", createdAt = at)

    @Test fun `the same subtitle id updates its row instead of adding one`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(7, noId, entry("Get down", "انزل", 1_000))
        r.record(7, noId, entry("Get down now", "انزل دلوقتي", 2_000))
        assertEquals(1, s.rows.size)
        assertEquals("Get down now", s.rows.values.single().sourceText)
    }

    @Test fun `the same line under a new subtitle id is a new entry even inside the window`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(1, noId, entry("Get down", "انزل", 1_000))
        r.record(2, noId, entry("Get down", "انزل", 5_000))
        assertEquals(2, s.rows.size)
    }

    @Test fun `the same pair much later is a new occurrence`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(1, noId, entry("Get down", "انزل", 1_000))
        r.record(2, noId, entry("Get down", "انزل", 1_000 + HistoryRecorder.DUPLICATE_WINDOW_MILLIS + 1))
        assertEquals(2, s.rows.size)
    }

    @Test fun `different lines are separate rows`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(1, noId, entry("Hello", "أهلا", 1_000))
        r.record(2, noId, entry("Goodbye", "مع السلامة", 1_500))
        assertEquals(2, s.rows.size)
    }

    @Test fun `lines without a subtitle id still skip a fresh duplicate`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(noId, noId, entry("Hello", "أهلا", 1_000))
        r.record(noId, noId, entry("Hello", "أهلا", 2_000))
        assertEquals(1, s.rows.size)
    }

    @Test fun `an untranslated original is kept with its reason and no translation`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.recordUntranslated(5, noId, "Watch out", "overflow", 1_000)
        val row = s.rows.values.single()
        assertEquals("Watch out", row.sourceText)
        assertEquals("", row.translatedText)
        assertEquals("untranslated_overflow", row.status)
        assertEquals(true, row.isUntranslated)
    }

    @Test fun `an untranslated save never overwrites a translated row of the same subtitle`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(7, noId, entry("Get down", "انزل", 1_000))
        r.recordUntranslated(7, noId, "Get down", "stopped", 1_000)
        assertEquals(1, s.rows.size)
        assertEquals("انزل", s.rows.values.single().translatedText)
        assertEquals("translated", s.rows.values.single().status)
    }

    @Test fun `a later translation upgrades the saved original and a repeat of the text is its own row`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.recordUntranslated(7, noId, "Get down", "expired", 1_000)
        r.recordUntranslated(8, noId, "Get down", "expired", 5_000)
        assertEquals("same text, other appearance: its own row", 2, s.rows.size)
        r.recordUntranslated(7, noId, "Get down", "failed", 1_000)
        assertEquals("the same appearance is not saved twice", 2, s.rows.size)
        r.record(7, noId, entry("Get down", "انزل", 6_000))
        assertEquals(2, s.rows.size)
        assertEquals("translated", s.rows[1L]!!.status)
        assertEquals("انزل", s.rows[1L]!!.translatedText)
        assertEquals("untranslated_expired", s.rows[2L]!!.status)
    }

    @Test fun `retention policy bounds age and prune cadence`() {
        val now = HistoryRetentionPolicy.MAX_AGE_MILLIS + 1_000L
        assertEquals(1_000L, HistoryRetentionPolicy.cutoffMillis(now))
        assertTrue(HistoryRetentionPolicy.MAX_ROWS in 1..10_000)
        assertTrue(HistoryRetentionPolicy.pruneDue(0L, now))
        assertFalse(HistoryRetentionPolicy.pruneDue(now, now + 1_000L))
        assertTrue(HistoryRetentionPolicy.pruneDue(now, now + HistoryRetentionPolicy.PRUNE_INTERVAL_MILLIS))
    }

    @Test fun `a write prunes rows past the age bound and counts them`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        r.record(1, noId, entry("Old", "قديم", 1_000))
        r.record(2, noId, entry("New", "جديد", 1_000 + HistoryRetentionPolicy.MAX_AGE_MILLIS + 1))
        assertEquals(1, s.rows.size)
        assertEquals("New", s.rows.values.single().sourceText)
        assertEquals(1L, r.diagnostics.value.prunedRows)
        assertEquals(2L, r.diagnostics.value.successfulWrites)
    }

    @Test fun `concurrent id-less duplicates insert exactly one row`() = runBlocking {
        val s = FakeStore(); val r = HistoryRecorder(s)
        (1..16).map { async { r.record(noId, noId, entry("Hello", "أهلا", 1_000)) } }.awaitAll()
        assertEquals(1, s.rows.size)
    }

    @Test fun `a store failure is counted by type only and rethrown`() = runBlocking {
        val failing = object : FakeStore() {
            override suspend fun insert(
                entry: TranslationHistoryEntity,
                cutoffMillis: Long,
                maxRows: Int,
            ): HistoryWriteResult = throw IllegalStateException("disk full for secret text")
        }
        val r = HistoryRecorder(failing)
        try {
            r.record(1, noId, entry("Secret line", "سر", 5_000))
            fail("expected the store failure to propagate")
        } catch (_: IllegalStateException) {
            // expected
        }
        val d = r.diagnostics.value
        assertEquals(1L, d.failedWrites)
        assertEquals("IllegalStateException", d.lastFailureType)
        assertEquals(5_000L, d.lastFailureAtMillis)
        assertFalse(d.toString().contains("Secret"))
    }
}
