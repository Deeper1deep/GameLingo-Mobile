package com.gamelingo.mobile.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfidenceOfTextTest {
    private fun block(text: String, c: Float?) = RecognizedBlock(text = text, rect = PixelRect(0, 0, 10, 10), confidence = c)

    @Test fun `only blocks that are part of the subtitle vouch for it, lowest value wins`() {
        val blocks = listOf(block("SCORE 1200", 0.99f), block("Behind you", 0.9f), block("Run", 0.88f))
        assertEquals(0.9f, confidenceOfText(blocks, "Behind you")!!, 0.0001f)
        assertEquals(0.88f, confidenceOfText(blocks, "Behind you Run")!!, 0.0001f)
    }

    @Test fun `unknown confidence or no matching block means null so the old rule applies`() {
        assertNull(confidenceOfText(listOf(block("Behind you", null)), "Behind you"))
        assertNull(confidenceOfText(listOf(block("SCORE 1200", 0.99f)), "Behind you"))
        assertNull(confidenceOfText(emptyList(), "Behind you"))
        assertNull(confidenceOfText(listOf(block("Behind you", 0.9f)), ""))
    }
}
