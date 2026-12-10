package com.gamelingo.mobile.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frame geometry mirrors the on-device case: 2400x1080 landscape.
 * The watermark rect mirrors the "GAMEPLAY ONLY" corner box from the user's
 * v0.1.2 screenshot; the subtitle rect mirrors the bottom-center dialogue line.
 */
class SubtitleBlockScorerTest {

    private val frameWidth = 2400
    private val frameHeight = 1080

    private val watermark = RecognizedBlock(
        "GAMEPLAY ONLY",
        PixelRect(2260, 980, 2380, 1040),
    )

    private fun subtitle(text: String) =
        RecognizedBlock(text, PixelRect(880, 990, 1520, 1045))

    @Test
    fun `changing bottom center line beats static corner watermark`() {
        val dynamics = BlockDynamicsTracker()
        // Watermark sits identical for many frames; the subtitle keeps changing.
        repeat(10) { i ->
            val line = subtitle("Subtitle line number $i of the dialogue")
            dynamics.offer(listOf(watermark, line))
        }
        val best = SubtitleBlockScorer.selectBest(
            listOf(watermark, subtitle("Joel: It is nice but I-")),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertTrue(best != null)
        assertTrue(best!!.text.startsWith("Joel:"))
    }

    @Test
    fun `static watermark alone falls below threshold and yields nothing`() {
        val dynamics = BlockDynamicsTracker()
        repeat(10) { dynamics.offer(listOf(watermark)) }
        val best = SubtitleBlockScorer.selectBest(
            listOf(watermark),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertNull(best)
    }

    @Test
    fun `bottom center line is selected from the very first frame`() {
        val dynamics = BlockDynamicsTracker()
        val best = SubtitleBlockScorer.selectBest(
            listOf(subtitle("Joel: It is nice but I-")),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertTrue(best != null)
    }

    @Test
    fun `a paused subtitle line is damped but still shown`() {
        val dynamics = BlockDynamicsTracker()
        val line = subtitle("Joel: It is nice but I-")
        // The same line sits unchanged far beyond the static threshold,
        // like a long held shot on one subtitle.
        repeat(15) { dynamics.offer(listOf(line)) }
        val best = SubtitleBlockScorer.selectBest(
            listOf(line),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertTrue(best != null)
        assertEquals(line, best)
    }

    @Test
    fun `empty frame yields no selection`() {
        val dynamics = BlockDynamicsTracker()
        assertNull(
            SubtitleBlockScorer.selectBest(emptyList(), frameWidth, frameHeight, dynamics),
        )
    }

    @Test
    fun `two stacked subtitle lines are merged top to bottom`() {
        val dynamics = BlockDynamicsTracker()
        val upper = RecognizedBlock("Joel: It is nice but I-", PixelRect(900, 920, 1500, 975))
        val lower = RecognizedBlock("don't want to talk about it", PixelRect(880, 990, 1520, 1045))
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(upper, lower),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertEquals("Joel: It is nice but I- don't want to talk about it", merged)
    }

    @Test
    fun `corner watermark is never merged into the subtitle`() {
        val dynamics = BlockDynamicsTracker()
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(watermark, subtitle("Joel: It is nice but I-")),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertEquals("Joel: It is nice but I-", merged)
    }

    @Test
    fun `unrelated text far above the winner is not merged`() {
        val dynamics = BlockDynamicsTracker()
        // Centered but far from the winner: a HUD label, not a wrapped line.
        val hud = RecognizedBlock("MISSION 3 DAYS GONE", PixelRect(900, 700, 1500, 755))
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(hud, subtitle("Joel: It is nice but I-")),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertEquals("Joel: It is nice but I-", merged)
    }

    @Test
    fun `select subtitle returns null when only a static watermark is visible`() {
        val dynamics = BlockDynamicsTracker()
        repeat(10) { dynamics.offer(listOf(watermark)) }
        assertNull(
            SubtitleBlockScorer.selectSubtitle(
                listOf(watermark),
                frameWidth,
                frameHeight,
                dynamics,
            ),
        )
    }

    @Test
    fun `corner watermark scores far below bottom center subtitle`() {
        val dynamics = BlockDynamicsTracker()
        val watermarkScore = SubtitleBlockScorer.score(watermark, frameWidth, frameHeight, dynamics)
        val subtitleScore = SubtitleBlockScorer.score(
            subtitle("Joel: It is nice but I-"),
            frameWidth,
            frameHeight,
            dynamics,
        )
        assertTrue(subtitleScore > watermarkScore * 4)
    }

    @Test
    fun `an obviously corrupted low confidence block is rejected`() {
        val bad = subtitle("#\$%^& *~ #@!").copy(confidence = 0.1f)
        val out = SubtitleBlockScorer.selectSubtitle(listOf(bad), frameWidth, frameHeight, BlockDynamicsTracker())
        assertNull(out)
    }

    @Test
    fun `a missing or normal confidence is never rejected`() {
        val none = subtitle("Hello there my friend")
        val good = subtitle("Hello there my friend").copy(confidence = 0.8f)
        assertTrue(SubtitleBlockScorer.selectSubtitle(listOf(none), frameWidth, frameHeight, BlockDynamicsTracker()) != null)
        assertTrue(SubtitleBlockScorer.selectSubtitle(listOf(good), frameWidth, frameHeight, BlockDynamicsTracker()) != null)
    }

    @Test
    fun `a corrupted line does not join a good subtitle and three lines keep reading order`() {
        val l1 = RecognizedBlock("First line of speech", PixelRect(880, 900, 1520, 955))
        val l2 = RecognizedBlock("second line goes here", PixelRect(880, 960, 1520, 1015))
        val l3 = RecognizedBlock("and a third one", PixelRect(880, 1020, 1520, 1075))
        val junk = RecognizedBlock("#$%^&*", PixelRect(880, 840, 1520, 895), confidence = 0.05f)
        val out = SubtitleBlockScorer.selectSubtitle(listOf(l3, junk, l1, l2), frameWidth, frameHeight, BlockDynamicsTracker())
        assertEquals("First line of speech second line goes here and a third one", out)
    }

    @Test
    fun `readable text is kept even when confidence is low`() {
        val stylised = subtitle("I told you not to touch it").copy(confidence = 0.05f)
        assertEquals("I told you not to touch it",
            SubtitleBlockScorer.selectSubtitle(listOf(stylised), frameWidth, frameHeight, BlockDynamicsTracker()))
    }

    @Test
    fun `garbled looking text with unknown confidence is not rejected by the gate`() {
        val unknown = subtitle("#\$%^& *~ #@!")
        assertTrue(SubtitleBlockScorer.isReadable(unknown))
    }

    @Test
    fun `a sentence-like line in a corner is accepted on its first frame`() {
        val cornerDialogue = RecognizedBlock(
            "We need to leave this place now",
            PixelRect(40, 990, 560, 1045),
        )
        val best = SubtitleBlockScorer.selectBest(
            listOf(cornerDialogue), frameWidth, frameHeight, BlockDynamicsTracker(),
        )
        assertEquals(cornerDialogue, best)
    }

    @Test
    fun `stillness does not drop a previously accepted line below threshold`() {
        val dynamics = BlockDynamicsTracker()
        val cornerDialogue = RecognizedBlock(
            "We need to leave this place now",
            PixelRect(40, 990, 560, 1045),
        )
        assertEquals(
            cornerDialogue,
            SubtitleBlockScorer.selectBest(listOf(cornerDialogue), frameWidth, frameHeight, dynamics),
        )
        // The same line sits still far beyond the static threshold: its raw
        // score falls below MIN_SCORE, but it was already accepted.
        repeat(15) { dynamics.offer(listOf(cornerDialogue)) }
        assertTrue(
            SubtitleBlockScorer.score(cornerDialogue, frameWidth, frameHeight, dynamics) <
                SubtitleBlockScorer.MIN_SCORE,
        )
        assertEquals(
            cornerDialogue,
            SubtitleBlockScorer.selectBest(listOf(cornerDialogue), frameWidth, frameHeight, dynamics),
        )
    }

    @Test
    fun `a watermark gets no hysteresis`() {
        val dynamics = BlockDynamicsTracker()
        dynamics.rememberAccepted(watermark)
        repeat(10) { dynamics.offer(listOf(watermark)) }
        assertNull(
            SubtitleBlockScorer.selectBest(listOf(watermark), frameWidth, frameHeight, dynamics),
        )
    }

    @Test
    fun `reading order groups lines top to bottom and blocks left to right`() {
        val lower = RecognizedBlock("general", PixelRect(100, 170, 300, 220))
        val right = RecognizedBlock("there", PixelRect(320, 105, 520, 155))
        val left = RecognizedBlock("Hello", PixelRect(100, 100, 300, 150))
        assertEquals(
            "Hello there general",
            OcrReadingOrder.joinText(listOf(lower, right, left)),
        )
    }

    @Test
    fun `an aligned block more than a line gap above is not merged`() {
        val hud = RecognizedBlock("MISSION OBJECTIVE UPDATED", PixelRect(880, 865, 1520, 920))
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(hud, subtitle("Joel: It is nice but I-")),
            frameWidth, frameHeight, BlockDynamicsTracker(),
        )
        assertEquals("Joel: It is nice but I-", merged)
    }

    @Test
    fun `same row fragments that nearly touch merge in reading order`() {
        val left = RecognizedBlock("We need", PixelRect(880, 990, 1100, 1045))
        val right = RecognizedBlock("to go now", PixelRect(1120, 990, 1520, 1045))
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(right, left), frameWidth, frameHeight, BlockDynamicsTracker(),
        )
        assertEquals("We need to go now", merged)
    }

    @Test
    fun `a far same row block is not merged into the subtitle`() {
        val side = RecognizedBlock("SCORE 12500 POINTS", PixelRect(1700, 990, 2300, 1045))
        val merged = SubtitleBlockScorer.selectSubtitle(
            listOf(side, subtitle("Joel: It is nice but I-")),
            frameWidth, frameHeight, BlockDynamicsTracker(),
        )
        assertEquals("Joel: It is nice but I-", merged)
    }
}
