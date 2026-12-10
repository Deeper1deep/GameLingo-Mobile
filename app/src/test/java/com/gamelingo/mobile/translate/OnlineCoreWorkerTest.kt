package com.gamelingo.mobile.translate

import com.gamelingo.mobile.core.session.RequestState
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Worker races and waits: provider waits only for online-bound lines, parked
 * rate-limited lines block nothing, a throwing batch processor cannot kill
 * the loop, stop joins its coroutines and cancels the resume, the watchdog
 * deadline follows the request timeout, and forced waiting does not age a
 * line out of the queue.
 */
class OnlineCoreWorkerTest {

    private val ok = ProcessorOutcome(engineId = "gemini-flash-lite", usedLocalFallback = false)

    private fun TestScope.worker(
        singles: ConcurrentLinkedQueue<String> = ConcurrentLinkedQueue(),
        batches: ConcurrentLinkedQueue<List<String>> = ConcurrentLinkedQueue(),
        cooldown: () -> Long = { 0L },
        recent: () -> Int = { 0 },
        maxAge: Long = 180_000L,
        lost: ConcurrentLinkedQueue<Pair<String, String>> = ConcurrentLinkedQueue(),
        goesOnline: suspend (QueuedRequest) -> Boolean = { true },
        batch: suspend (List<QueuedRequest>) -> BatchResult = { BatchResult(ok) },
        single: suspend (QueuedRequest) -> ProcessorOutcome = { ok },
    ) = TranslationWorker(
        onLost = { r, reason -> lost.add(r.text to reason) },
        processor = { singles.add(it.text); single(it) },
        batchProcessor = { batches.add(it.map { r -> r.text }); batch(it) },
        queueCapacity = 40,
        maxQueueAgeMs = maxAge,
        dedupWindowMs = 0L,
        dispatcher = StandardTestDispatcher(testScheduler),
        now = { testScheduler.currentTime },
        logger = { },
        enableWatchdog = false,
        cooldownRemainingMs = cooldown,
        recentOnlineRequests = recent,
        goesOnline = goesOnline,
    )

    @Test fun `coalesce window is a fraction of a second`() {
        assertTrue(TranslationWorker.DEFAULT_COALESCE_WINDOW_MS in 300L..700L)
    }

    @Test fun `a cache or local line behind an online line passes during the cooldown`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val w = worker(
            singles, batches,
            cooldown = { 100_000L },
            goesOnline = { it.text.startsWith("online") },
        )
        w.start()
        w.enqueue("online one", 0, subtitleId = 1, generation = 1)
        w.enqueue("cached one", 1, subtitleId = 2, generation = 1)
        runCurrent()
        assertEquals(listOf("cached one"), singles.toList())
        assertTrue(batches.isEmpty())
        w.stop()
    }

    @Test fun `local lines never wait for cooldown or budget`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val w = worker(
            singles, batches,
            cooldown = { 100_000L },
            recent = { 99 },
            goesOnline = { false },
        )
        w.start()
        w.enqueue("a", 0, subtitleId = 1, generation = 1)
        w.enqueue("b", 1, subtitleId = 2, generation = 1)
        runCurrent()
        assertEquals(listOf(listOf("a", "b")), batches.toList())
        w.stop()
    }

    @Test fun `parked rate limited lines block nothing and return in order`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        var limited = true
        val w = worker(singles, batches, batch = { lines ->
            if (limited) {
                limited = false
                BatchResult(null, retry = lines, error = QuotaExceededException("429", retryAfterMs = 10_000L))
            } else {
                BatchResult(ok)
            }
        })
        w.start()
        w.enqueue("a", 0, subtitleId = 1, generation = 1)
        w.enqueue("b", 1, subtitleId = 2, generation = 1)
        runCurrent()
        assertEquals(1, batches.size)
        // While a+b park, a fresh line is served at once.
        w.enqueue("c", 2, subtitleId = 3, generation = 1)
        runCurrent()
        assertEquals(listOf("c"), singles.toList())
        advanceTimeBy(12_000L)
        runCurrent()
        assertEquals(listOf(listOf("a", "b"), listOf("a", "b")), batches.toList())
        assertEquals(0, w.currentStatus().lostLines)
        w.stop()
    }

    @Test fun `a batch processor that throws cannot kill the loop`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        val lost = ConcurrentLinkedQueue<Pair<String, String>>()
        var fail = true
        val w = worker(singles, batches, lost = lost, batch = {
            if (fail) {
                fail = false
                throw IOException("boom")
            }
            BatchResult(ok)
        })
        w.start()
        w.enqueue("a", 0, subtitleId = 1, generation = 1)
        w.enqueue("b", 1, subtitleId = 2, generation = 1)
        runCurrent()
        assertEquals(2, w.currentStatus().lostLines)
        w.enqueue("c", 2, subtitleId = 3, generation = 1)
        w.enqueue("d", 3, subtitleId = 4, generation = 1)
        runCurrent()
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d")), batches.toList())
        assertEquals(RequestState.SUCCESS, w.currentStatus().state)
        w.stop()
    }

    @Test fun `stop cancels the pending resume so nothing resurrects`() = runTest {
        val calls = ConcurrentLinkedQueue<String>()
        val w = TranslationWorker(
            processor = { calls.add(it.text); throw QuotaExceededException("429", retryAfterMs = 5_000L) },
            dedupWindowMs = 0L,
            dispatcher = StandardTestDispatcher(testScheduler),
            now = { testScheduler.currentTime },
            logger = { },
            enableWatchdog = false,
        )
        w.start()
        w.enqueue("line", 0, subtitleId = 1, generation = 1)
        runCurrent()
        assertEquals(1, calls.size)
        w.stop()
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals("resume fired after stop", 1, calls.size)
    }

    @Test fun `stop waits for the consumer to actually finish`() = runTest {
        var cancelled = false
        val w = TranslationWorker(
            processor = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            },
            dedupWindowMs = 0L,
            dispatcher = StandardTestDispatcher(testScheduler),
            now = { testScheduler.currentTime },
            logger = { },
            enableWatchdog = false,
        )
        w.start()
        w.enqueue("hanging", 0, subtitleId = 1, generation = 1)
        runCurrent()
        val stopping = async { w.stop() }
        runCurrent()
        assertTrue("stop returned before the consumer finished", stopping.isCompleted)
        assertTrue(cancelled)
        assertEquals(RequestState.IDLE, w.currentStatus().state)
    }

    @Test fun `watchdog deadline follows the request timeout, not a fixed guess`() = runTest {
        val w = TranslationWorker(
            processor = { delay(2_000L); ok },
            dedupWindowMs = 0L,
            watchdogIntervalMs = 100L,
            stallThresholdMs = 300L,
            dispatcher = StandardTestDispatcher(testScheduler),
            now = { testScheduler.currentTime },
            logger = { },
            enableWatchdog = true,
            requestTimeoutMs = { 10_000L },
        )
        w.start()
        w.enqueue("slow but legitimate", 0, subtitleId = 1, generation = 1)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("recovered a healthy request", 0, w.currentStatus().recoveryCount)
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(RequestState.SUCCESS, w.currentStatus().state)
        assertEquals(0, w.currentStatus().recoveryCount)
        w.stop()
    }

    @Test fun `forced cooldown waiting does not age a line out, past the credit cap it expires`() = runTest {
        val singles = ConcurrentLinkedQueue<String>()
        val batches = ConcurrentLinkedQueue<List<String>>()
        var until = 100_000L
        val w = worker(
            singles, batches,
            maxAge = 30_000L,
            cooldown = { (until - testScheduler.currentTime).coerceAtLeast(0L) },
        )
        w.start()
        w.enqueue("old", testScheduler.currentTime, subtitleId = 1, generation = 1)
        runCurrent()
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals("line expired while the provider made it wait", listOf("old"), singles.toList())
        assertEquals(0, w.currentStatus().lostLines)
        w.stop()

        // Beyond the credit cap a line still expires instead of waiting forever.
        val singles2 = ConcurrentLinkedQueue<String>()
        val lost2 = ConcurrentLinkedQueue<Pair<String, String>>()
        until = 900_000L
        val w2 = worker(
            singles2, ConcurrentLinkedQueue(),
            maxAge = 30_000L,
            lost = lost2,
            cooldown = { (until - testScheduler.currentTime).coerceAtLeast(0L) },
        )
        w2.start()
        w2.enqueue("ancient", testScheduler.currentTime, subtitleId = 1, generation = 1)
        runCurrent()
        advanceTimeBy(950_000L)
        runCurrent()
        assertTrue(singles2.isEmpty())
        assertEquals(listOf("ancient" to "expired"), lost2.toList())
        w2.stop()
    }
}
