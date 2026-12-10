package com.gamelingo.mobile.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeakerNameExtractorTest {

    @Test
    fun `labelled dialogue yields its speaker`() {
        assertEquals("Niko", SpeakerNameExtractor.speakerOf("Niko: Get in the car."))
        assertEquals("Roman Bellic", SpeakerNameExtractor.speakerOf("Roman Bellic: Cousin!"))
        assertEquals("NIKO", SpeakerNameExtractor.speakerOf("NIKO: Let's go."))
        assertEquals("Mary-Jane", SpeakerNameExtractor.speakerOf("Mary-Jane: Wait for me."))
        assertEquals("O'Brien", SpeakerNameExtractor.speakerOf("O'Brien: Move it."))
    }

    @Test
    fun `unlabelled dialogue yields nobody`() {
        assertNull(SpeakerNameExtractor.speakerOf("Get in the car, Niko."))
        assertNull(SpeakerNameExtractor.speakerOf("Niko said: get in."))
        assertNull(SpeakerNameExtractor.speakerOf("hello: is anyone there?"))
    }

    @Test
    fun `ui labels times and empty dialogue are not speakers`() {
        assertNull(SpeakerNameExtractor.speakerOf("Objective: Reach the marker."))
        assertNull(SpeakerNameExtractor.speakerOf("Warning: Health is low."))
        assertNull(SpeakerNameExtractor.speakerOf("Chapter One: The beginning."))
        assertNull(SpeakerNameExtractor.speakerOf("Wait: don't go yet."))
        assertNull(SpeakerNameExtractor.speakerOf("Niko:"))
        assertNull(SpeakerNameExtractor.speakerOf("Niko: 123"))
        assertNull(SpeakerNameExtractor.speakerOf("12:30"))
    }

    @Test
    fun `extract dedupes case-insensitively and keeps order`() {
        val names = SpeakerNameExtractor.extract(
            listOf(
                "Niko: Get in.",
                "Roman: Cousin, listen.",
                "NIKO: Now.",
                "Just a line with no label.",
            ),
        )
        assertEquals(listOf("Niko", "Roman"), names)
    }

    @Test
    fun `extract is bounded`() {
        val lines = (1..20).map { "Name${'A' + it}: line $it" }
        // Single-letter suffixes make most labels invalid on purpose; use
        // distinct valid names instead.
        val valid = listOf(
            "Alpha: one", "Bravo: two", "Charlie: three", "Delta: four",
            "Echo: five", "Foxtrot: six", "Golf: seven", "Hotel: eight",
            "India: nine", "Juliet: ten",
        )
        assertEquals(SpeakerNameExtractor.MAX_NAMES, SpeakerNameExtractor.extract(valid).size)
        assertEquals(emptyList<String>(), SpeakerNameExtractor.extract(lines).filter { it.length < 2 })
    }

    @Test
    fun `forRequest reads context then the current line only`() {
        val names = SpeakerNameExtractor.forRequest(
            contextLines = listOf("Niko: Get in."),
            text = "Roman: I'm coming.",
        )
        assertEquals(listOf("Niko", "Roman"), names)
        assertEquals(
            emptyList<String>(),
            SpeakerNameExtractor.forRequest(emptyList(), "Get in the car."),
        )
    }
}
