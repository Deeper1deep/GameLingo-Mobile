package com.gamelingo.mobile.core.text

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Documents what the stability gate does to a sentence that is on screen only briefly. */
class ShortLivedLineTest {
    @Test fun `a short line captured only once is held back, two captures accept it`() {
        val t = TextStabilityTracker()
        assertFalse(t.offer("Run!"))
        assertTrue(t.offer("Run!"))
    }

    @Test fun `a full length line is accepted on its first capture`() {
        val t = TextStabilityTracker()
        assertTrue(t.offer("Get in the car, we are leaving now!"))
    }
}
