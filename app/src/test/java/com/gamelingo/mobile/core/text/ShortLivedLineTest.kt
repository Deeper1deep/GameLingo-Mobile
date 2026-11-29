package com.gamelingo.mobile.core.text

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortLivedLineTest {
    @Test fun `a short line with no confidence information still needs two captures`() {
        val t = TextStabilityTracker()
        assertFalse(t.offer("Run away!"))
        assertTrue(t.offer("Run away!"))
    }

    @Test fun `a short credible line read once by a confident recogniser is accepted`() {
        assertTrue(TextStabilityTracker().offer("Behind you!", 0.93f))
        assertTrue(TextStabilityTracker().offer("Run away", 0.9f))
    }

    @Test fun `low confidence or garbage-looking short reads still need two captures`() {
        assertFalse(TextStabilityTracker().offer("Behind you!", 0.6f))
        assertFalse(TextStabilityTracker().offer("xxxxx", 0.95f))
        assertFalse(TextStabilityTracker().offer("zqrt", 0.95f))
        assertFalse(TextStabilityTracker().offer("a1b2c3", 0.95f))
        assertFalse(TextStabilityTracker().offer("ok", 0.99f))
        // and the second reading accepts them as before
        val t = TextStabilityTracker()
        assertFalse(t.offer("zqrt", 0.95f))
        assertTrue(t.offer("zqrt", 0.95f))
    }

    @Test fun `a full length line is accepted on its first capture`() {
        assertTrue(TextStabilityTracker().offer("Get in the car, we are leaving now!"))
    }

    @Test fun `a late result is allowed only when nothing is tracked and nothing newer was published`() {
        val p = TextPresenceTracker()
        val a = p.onLinePublished("Behind you", 0L)
        assertFalse("still on screen: normal path", p.acceptLate(a))
        p.observe("", 600L); p.observe("", 1_200L); p.observe("", 1_800L)
        assertTrue(p.acceptLate(a))
        val b = p.onLinePublished("A different sentence entirely", 2_000L)
        assertFalse("a newer line exists: the old result must not show", p.acceptLate(a))
        assertFalse(p.acceptLate(b))
        p.reset()
        assertFalse("a new session never accepts an old result", p.acceptLate(a))
    }
}
