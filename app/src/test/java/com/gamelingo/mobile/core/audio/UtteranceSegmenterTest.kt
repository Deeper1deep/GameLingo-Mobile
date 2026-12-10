package com.gamelingo.mobile.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UtteranceSegmenterTest {
    private fun frame(seg: UtteranceSegmenter, amp: Int) = ShortArray(seg.frameSamples) { if (it % 2 == 0) amp.toShort() else (-amp).toShort() }

    private fun run(seg: UtteranceSegmenter, pattern: List<Int>): List<UtteranceSegmenter.Event> {
        val events = mutableListOf<UtteranceSegmenter.Event>()
        var t = 0L
        for (amp in pattern) { events += seg.accept(frame(seg, amp), t); t += 30 }
        return events
    }

    @Test fun `silence produces nothing`() {
        assertTrue(run(UtteranceSegmenter(), List(100) { 0 }).isEmpty())
    }

    @Test fun `speech then silence gives one finished utterance with a stable id`() {
        val ev = run(UtteranceSegmenter(), List(20) { 5000 } + List(30) { 0 })
        val finished = ev.filterIsInstance<UtteranceSegmenter.Event.Finished>()
        assertEquals(1, finished.size)
        assertEquals(1L, finished[0].utteranceId)
        assertEquals(1L, ev.filterIsInstance<UtteranceSegmenter.Event.Started>().single().utteranceId)
        assertTrue(finished[0].pcm.size >= 20 * 480)
    }

    @Test fun `a click shorter than the minimum is dropped`() {
        val ev = run(UtteranceSegmenter(), listOf(5000, 5000) + List(30) { 0 })
        assertTrue(ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().isEmpty())
    }

    @Test fun `two utterances get increasing ids`() {
        val ev = run(UtteranceSegmenter(), List(15) { 5000 } + List(30) { 0 } + List(15) { 5000 } + List(30) { 0 })
        assertEquals(listOf(1L, 2L), ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().map { it.utteranceId })
    }

    @Test fun `long speech is cut at the maximum and emits partials`() {
        val ev = run(UtteranceSegmenter(maxUtteranceMillis = 3_000), List(150) { 5000 })
        assertTrue(ev.any { it is UtteranceSegmenter.Event.Partial })
        assertTrue(ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().isNotEmpty())
    }

    @Test fun `pre-roll audio before the voiced frame is handed over and kept`() {
        val seg = UtteranceSegmenter()
        val ev = run(seg, List(20) { 0 } + List(10) { 5000 } + List(30) { 0 })
        val started = ev.filterIsInstance<UtteranceSegmenter.Event.Started>().single()
        // 270 ms of pre-roll at 30 ms per frame.
        assertEquals(9, started.preRoll.size)
        val finished = ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().single()
        assertTrue(finished.pcm.size >= (9 + 10) * seg.frameSamples)
        assertEquals(started.atMillis, finished.startMillis)
    }

    @Test fun `a short meaningful word is kept`() {
        // Four voiced frames = 120 ms: a real "No!" the old 240 ms floor dropped.
        val ev = run(UtteranceSegmenter(), listOf(5000, 5000, 5000, 5000) + List(30) { 0 })
        assertEquals(1, ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().size)
    }

    @Test fun `quiet speech is caught after silence lowers the threshold`() {
        val seg = UtteranceSegmenter()
        // Silence first: the adaptive threshold drops below the fixed 900.
        run(seg, List(30) { 0 })
        assertTrue(seg.voicedThreshold < 900.0)
        val ev = run(seg, List(10) { 500 } + List(30) { 0 })
        assertEquals(1, ev.filterIsInstance<UtteranceSegmenter.Event.Finished>().size)
    }

    @Test fun `a steady ambient bed raises the threshold above itself`() {
        val seg = UtteranceSegmenter()
        val ev = run(seg, List(200) { 300 })
        assertTrue(ev.filterIsInstance<UtteranceSegmenter.Event.Started>().isEmpty())
        assertTrue(seg.voicedThreshold > 300.0)
    }

    @Test fun `dedupe matches the same dialogue across sources but not repeats from one source`() {
        val d = OcrAsrDeduper()
        assertFalse(d.isDuplicate("We need to go now", false, 0))
        assertTrue(d.isDuplicate("we need to go now!", true, 1_500))
        assertFalse(d.isDuplicate("Open the gate", true, 2_000))
        assertFalse(d.isDuplicate("Open the gate", true, 3_000))
        assertFalse(OcrAsrDeduper().isDuplicate("Go", true, 0))
    }

    @Test fun `dedupe expires after the window`() {
        val d = OcrAsrDeduper(windowMillis = 5_000)
        d.isDuplicate("We need to go now", false, 0)
        assertFalse(d.isDuplicate("We need to go now", true, 9_000))
    }

    @Test fun `dedupe never suppresses a changed negation number or name`() {
        fun dup(ocr: String, asr: String): Boolean {
            val d = OcrAsrDeduper()
            d.isDuplicate(ocr, false, 0)
            return d.isDuplicate(asr, true, 1_000)
        }
        assertFalse(dup("We should not go there now", "we should go there now"))
        assertFalse(dup("Reach level 5 to continue", "reach level 6 to continue"))
        assertFalse(dup("Tell Roman to open the gate", "tell niko to open the gate"))
        assertTrue(dup("Tell Roman to open the gate", "tell roman to open the gate"))
    }

    @Test fun `dedupe is sequential and tolerates a speaker label`() {
        fun dup(ocr: String, asr: String): Boolean {
            val d = OcrAsrDeduper()
            d.isDuplicate(ocr, false, 0)
            return d.isDuplicate(asr, true, 1_000)
        }
        // Same words, different order: a different line.
        assertFalse(dup("Go to the door right now", "right now go to the door"))
        // Speaker label on screen, absent in speech: still the same line.
        assertTrue(dup("Roman: we need to go now", "we need to go now"))
    }
}
