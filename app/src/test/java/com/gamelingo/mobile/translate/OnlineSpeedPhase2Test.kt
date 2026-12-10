package com.gamelingo.mobile.translate

import com.gamelingo.mobile.data.settings.AppSettings
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 online speed: fresh-first scheduling for superseded lines, the
 * adaptive gathering window, and the Gemini connection warm-up.
 */
class OnlineSpeedPhase2Test {

    private val ok = ProcessorOutcome(engineId = "gemini-flash-lite", usedLocalFallback = false)

    private fun TestScope.worker(
        singles: ConcurrentLinkedQueue<String>,
        batches: ConcurrentLinkedQueue<List<String>> = ConcurrentLinkedQueue(),
        relevant: (QueuedRequest) -> Boolean = { true },
        recent: () -> Int = { 0 },
        single: suspend (QueuedRequest) -> ProcessorOutcome = { ok },
    ) = TranslationWorker(
        processor = { singles.add(it.text); single(it) },
        batchProcessor = { batches.add(it.map { r -> r.text }); BatchResult(ok) },
        queueCapacity = 40,
        maxQueueAgeMs = 180_000L,
        dedupWindowMs = 0L,
        dispatcher = StandardTestDispatcher(testScheduler),
        now = { testScheduler.currentTime },
        logger = { },
        enableWatchdog = false,
        recentOnlineRequests = recent,
        isRelevant = relevant,
    )

    @Test fun `a superseded line is deferred behind the live line but not lost`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val gate = CompletableDeferred<Unit>()
        var first = true
        val w = worker(
            singles,
            batches,
            // Only the last subtitle is still on screen.
            relevant = { it.subtitleId == 1L || it.subtitleId == 10L },
            single = {
                if (first) {
                    first = false
                    gate.await()
                }
                ok
            },
        )
        w.start()
        w.enqueue("live one", 0, subtitleId = 1, generation = 1)
        runCurrent()
        // Deep backlog: eight superseded lines ahead of the live one, more
        // than one batch carries.
        for (i in 2..9) w.enqueue("gone $i", i.toLong(), subtitleId = i.toLong(), generation = 1)
        w.enqueue("live now", 10, subtitleId = 10, generation = 1)
        gate.complete(Unit)
        runCurrent()
        // The live line leads the next batch instead of expiring behind a
        // full batch of gone lines; every superseded line is still
        // translated afterwards (history), never dropped.
        assertEquals("live now", batches.first().first())
        assertEquals(8, batches.sumOf { it.size })
        // The last superseded line follows as a single; nothing is dropped.
        assertEquals(listOf("live one", "gone 9"), singles.toList())
        assertEquals(0, w.currentStatus().lostLines)
        w.stop()
    }

    @Test fun `a normal burst keeps dialogue order within one batch`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val gate = CompletableDeferred<Unit>()
        var first = true
        val w = worker(
            singles,
            batches,
            relevant = { it.subtitleId != 2L },
            single = {
                if (first) {
                    first = false
                    gate.await()
                }
                ok
            },
        )
        w.start()
        w.enqueue("live one", 0, subtitleId = 1, generation = 1)
        runCurrent()
        w.enqueue("just gone", 1, subtitleId = 2, generation = 1)
        w.enqueue("live now", 2, subtitleId = 3, generation = 1)
        gate.complete(Unit)
        runCurrent()
        // Same request either way: order (and context) is preserved.
        assertEquals(listOf(listOf("just gone", "live now")), batches.toList())
        w.stop()
    }

    @Test fun `when every waiting line is superseded fifo order is kept`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val gate = CompletableDeferred<Unit>()
        var first = true
        val w = worker(
            singles,
            batches,
            relevant = { it.subtitleId == 1L },
            single = {
                if (first) {
                    first = false
                    gate.await()
                }
                ok
            },
        )
        w.start()
        w.enqueue("first", 0, subtitleId = 1, generation = 1)
        runCurrent()
        w.enqueue("gone a", 1, subtitleId = 2, generation = 1)
        w.enqueue("gone b", 2, subtitleId = 3, generation = 1)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("first"), singles.toList())
        assertEquals(listOf(listOf("gone a", "gone b")), batches.toList())
        w.stop()
    }

    @Test fun `coalesce window policy`() {
        fun window(recent: Int, waiting: Boolean) = TranslationWorker.coalesceWindowFor(
            recentRequests = recent,
            softRequestsPerMinute = TranslationWorker.DEFAULT_SOFT_REQUESTS_PER_MINUTE,
            fullWindowMs = TranslationWorker.DEFAULT_COALESCE_WINDOW_MS,
            queueWaiting = waiting,
        )
        // Isolated line: never delayed for batching.
        assertEquals(0L, window(recent = 0, waiting = false))
        assertEquals(0L, window(recent = 5, waiting = false))
        // Sustained dialogue: short gathering window.
        assertEquals(
            TranslationWorker.SHORT_COALESCE_WINDOW_MS,
            window(recent = TranslationWorker.GATHER_FROM_REQUESTS_PER_MINUTE, waiting = false),
        )
        // At the soft budget: full window.
        assertEquals(
            TranslationWorker.DEFAULT_COALESCE_WINDOW_MS,
            window(recent = TranslationWorker.DEFAULT_SOFT_REQUESTS_PER_MINUTE, waiting = false),
        )
        // Backlog already waiting: batch at once, delay buys nothing.
        assertEquals(0L, window(recent = 12, waiting = true))
    }

    @Test fun `sustained dialogue gathers a pair into one request`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val w = worker(singles, batches, recent = { 7 })
        w.start()
        w.enqueue("a", 0, subtitleId = 1, generation = 1)
        runCurrent()
        w.enqueue("b", 1, subtitleId = 2, generation = 1)
        runCurrent()
        assertTrue(singles.isEmpty() && batches.isEmpty())
        advanceTimeBy(TranslationWorker.SHORT_COALESCE_WINDOW_MS + 50L)
        runCurrent()
        assertEquals(listOf(listOf("a", "b")), batches.toList())
        w.stop()
    }

    @Test fun `warmup probes once per interval and swallows failures`() = runTest {
        val api = object : GeminiApi {
            override suspend fun generateContent(
                model: String,
                apiKey: String,
                request: GeminiRequest,
            ): GeminiResponse = GeminiResponse(candidates = emptyList())
        }
        val engine = GeminiTranslationEngine(
            api,
            FakeSettingsRepository(AppSettings(onlineApiKey = "k")),
        )
        var probes = 0
        var clock = 1_000_000L
        engine.nowMs = { clock }
        engine.warmupProbe = { probes++ }
        engine.ensureReady()
        engine.ensureReady()
        assertEquals(1, probes)
        clock += GeminiTranslationEngine.WARMUP_MIN_INTERVAL_MS + 1L
        engine.ensureReady()
        assertEquals(2, probes)
        // A failing probe (offline) must never fail the session warm-up.
        clock += GeminiTranslationEngine.WARMUP_MIN_INTERVAL_MS + 1L
        engine.warmupProbe = { throw IOException("offline") }
        engine.ensureReady()
    }
}
