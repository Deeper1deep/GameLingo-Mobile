package com.gamelingo.mobile.core.session

import com.gamelingo.mobile.core.text.Deduplicator
import com.gamelingo.mobile.core.text.TextStabilityTracker
import com.gamelingo.mobile.translate.ProcessorOutcome
import com.gamelingo.mobile.translate.TranslationWorker
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * SYNTHETIC end to end: frame-by-frame OCR readings (invented text and confidences, not real OCR)
 * -> presence + stability + dedup (as the capture service orders them) -> worker queue -> a fake
 * translator with fixed latency -> the bus line the overlay shows -> history. No real model, no device.
 */
class ShortAppearanceEndToEndTest {
    private val ok = ProcessorOutcome("fake", usedLocalFallback = false)
    private val history = ConcurrentLinkedQueue<String>()
    private val stability = TextStabilityTracker()
    private val dedup = Deduplicator()

    @Before fun reset() {
        TranslationSessionBus.dismissError()
        TranslationSessionBus.onSessionStopped()
        TranslationSessionBus.onSessionStarted()
    }

    private fun TestScope.worker(latencyMs: Long): TranslationWorker = TranslationWorker(
        processor = { r ->
            kotlinx.coroutines.delay(latencyMs)
            TranslationSessionBus.onTranslated(r.text, "AR " + r.text, "fake", false, r.capturedAtMillis, r.subtitleId, r.generation)
            history.add(r.text)
            ok
        },
        batchProcessor = null,
        dedupWindowMs = 0L,
        dispatcher = StandardTestDispatcher(testScheduler),
        now = { testScheduler.currentTime },
        logger = { },
        enableWatchdog = false,
    )

    /** One capture frame, in the order the capture service applies the gates. */
    private fun frame(w: TranslationWorker, t: Long, text: String, confidence: Float?) {
        if (TranslationSessionBus.onTextObserved(text, t)) { dedup.reset(); stability.reset() }
        TranslationSessionBus.onHeartbeat(t)
        if (text.isEmpty()) return
        if (!stability.offer(text, confidence)) { TranslationSessionBus.onUnstableRejected(); return }
        if (!dedup.shouldDeliver(text)) return
        TranslationSessionBus.onNewLine(text, t)
        val line = TranslationSessionBus.latestLine.value!!
        w.enqueue(line.text, line.capturedAtMillis, line.subtitleId, line.generation)
    }

    private fun TestScope.at(t: Long) { val d = t - testScheduler.currentTime; if (d > 0) advanceTimeBy(d); runCurrent() }

    @Test fun `a credible short line seen in one capture is translated and shown while it is still up`() = runTest {
        val w = worker(latencyMs = 500); w.start()
        at(600); frame(w, 600, "Behind you", 0.93f)
        at(1_150)
        assertEquals("AR Behind you", TranslationSessionBus.translatedLine.value?.translated)
        assertFalse(TranslationSessionBus.translatedLine.value!!.late)
        assertEquals(listOf("Behind you"), history.toList())
        w.stop()
    }

    @Test fun `a line that is gone before its translation arrives is shown briefly and kept in history`() = runTest {
        val w = worker(latencyMs = 3_000); w.start()
        at(600); frame(w, 600, "Behind you", 0.93f)
        at(1_200); frame(w, 1_200, "", null)
        at(1_800); frame(w, 1_800, "", null)
        assertNull(TranslationSessionBus.translatedLine.value)
        at(3_700)
        val shown = TranslationSessionBus.translatedLine.value
        assertNotNull(shown)
        assertTrue(shown!!.late)
        assertEquals("AR Behind you", shown.translated)
        assertEquals(1, TranslationSessionBus.lateShown.value)
        assertEquals(listOf("Behind you"), history.toList())
        // the overlay hides it after its display time
        TranslationSessionBus.clearLateLine(shown.subtitleId)
        assertNull(TranslationSessionBus.translatedLine.value)
        w.stop()
    }

    @Test fun `an old result never covers a newer unrelated line`() = runTest {
        val w = worker(latencyMs = 3_000); w.start()
        at(600); frame(w, 600, "Behind you", 0.93f)
        at(1_200); frame(w, 1_200, "", null)
        at(1_800); frame(w, 1_800, "", null)
        at(2_400); frame(w, 2_400, "We need to get out of here before they come back", null)
        at(3_700)
        // the old line's result arrived: not shown over the newer line, counted, still in history
        assertNull(TranslationSessionBus.translatedLine.value?.takeIf { it.original == "Behind you" })
        assertEquals(1, TranslationSessionBus.lateResults.value)
        assertEquals(0, TranslationSessionBus.lateShown.value)
        assertTrue(history.contains("Behind you"))
        at(7_000)
        assertEquals("AR We need to get out of here before they come back", TranslationSessionBus.translatedLine.value?.translated)
        w.stop()
    }

    @Test fun `a late translation is removed when a newer line appears`() = runTest {
        val w = worker(latencyMs = 3_000); w.start()
        at(600); frame(w, 600, "Behind you", 0.93f)
        at(1_200); frame(w, 1_200, "", null)
        at(1_800); frame(w, 1_800, "", null)
        at(3_700)
        assertTrue(TranslationSessionBus.translatedLine.value!!.late)
        at(3_800); frame(w, 3_800, "Another full sentence on the screen now", null)
        assertNull("the old late line must not sit over the new one while it waits", TranslationSessionBus.translatedLine.value)
        w.stop()
    }

    @Test fun `garbage or low confidence single reads are held back and counted, not translated`() = runTest {
        val w = worker(latencyMs = 100); w.start()
        at(600); frame(w, 600, "xxxxx", 0.97f)
        at(1_200); frame(w, 1_200, "", null)
        at(1_800); frame(w, 1_800, "Behind you", 0.5f)
        at(2_400); frame(w, 2_400, "", null)
        at(3_500)
        assertTrue(history.isEmpty())
        assertEquals(2, TranslationSessionBus.unstableRejected.value)
        w.stop()
    }

    /** Mimics the overlay: collectLatest over the translated line, with the same hold helper. */
    private fun kotlinx.coroutines.test.TestScope.overlayTimer(): kotlinx.coroutines.Job =
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            TranslationSessionBus.translatedLine.collectLatest { line -> if (line != null) TranslationSessionBus.holdLateLine(line) }
        }

    private fun late(id: Long, gen: Long) = TranslatedLine("old", "AR old", "e", false, 1L, id, gen, late = true)

    @Test fun `the late timer hides exactly its own line after the display time`() = runTest {
        overlayTimer(); runCurrent()
        val gen = TranslationSessionBus.currentGeneration()
        TranslationSessionBus.onNewLine("Behind you", 0L); val a = TranslationSessionBus.latestLine.value!!
        TranslationSessionBus.onTextObserved("", 600L); TranslationSessionBus.onTextObserved("", 1_200L); TranslationSessionBus.onTextObserved("", 1_800L)
        TranslationSessionBus.onTranslated("Behind you", "AR", "e", false, 0L, a.subtitleId, gen)
        runCurrent()
        assertTrue(TranslationSessionBus.translatedLine.value!!.late)
        advanceTimeBy(2_400L); runCurrent()
        assertNotNull(TranslationSessionBus.translatedLine.value)
        advanceTimeBy(200L); runCurrent()
        assertNull(TranslationSessionBus.translatedLine.value)
    }

    @Test fun `an old timer can never erase a newer translation`() = runTest {
        overlayTimer(); runCurrent()
        val gen = TranslationSessionBus.currentGeneration()
        TranslationSessionBus.onNewLine("Behind you", 0L); val a = TranslationSessionBus.latestLine.value!!
        TranslationSessionBus.onTextObserved("", 600L); TranslationSessionBus.onTextObserved("", 1_200L); TranslationSessionBus.onTextObserved("", 1_800L)
        TranslationSessionBus.onTranslated("Behind you", "AR", "e", false, 0L, a.subtitleId, gen)
        runCurrent()
        advanceTimeBy(1_000L); runCurrent()
        // a newer line appears and is translated before the old timer is due
        TranslationSessionBus.onNewLine("We have to leave right now before it is too late", 2_000L)
        val b = TranslationSessionBus.latestLine.value!!
        TranslationSessionBus.onTranslated(b.text, "AR new", "e", false, 2_000L, b.subtitleId, gen)
        runCurrent()
        advanceTimeBy(5_000L); runCurrent()
        assertEquals("AR new", TranslationSessionBus.translatedLine.value?.translated)
        // even a timer that was NOT cancelled cannot remove it: the direct call checks flag, id and session
        TranslationSessionBus.clearLateLine(a.subtitleId, gen)
        assertEquals("AR new", TranslationSessionBus.translatedLine.value?.translated)
    }

    @Test fun `a session change stops the old late timer from touching the new session`() = runTest {
        val oldGen = TranslationSessionBus.currentGeneration()
        TranslationSessionBus.onSessionStopped(); TranslationSessionBus.onSessionStarted()
        val newGen = TranslationSessionBus.currentGeneration()
        assertTrue(newGen != oldGen)
        TranslationSessionBus.onNewLine("New session line that is long enough", 0L); val n = TranslationSessionBus.latestLine.value!!
        TranslationSessionBus.onTranslated(n.text, "AR fresh", "e", false, 0L, n.subtitleId, newGen)
        // a late line object from the old session, same id space or not, is ignored
        TranslationSessionBus.clearLateLine(late(n.subtitleId, oldGen).subtitleId, oldGen)
        assertEquals("AR fresh", TranslationSessionBus.translatedLine.value?.translated)
    }
}
