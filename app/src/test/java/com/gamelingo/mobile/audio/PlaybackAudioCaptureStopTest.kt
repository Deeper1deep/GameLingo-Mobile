package com.gamelingo.mobile.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioCaptureStopTest {

    @Test fun `stop awaits a different reader thread but never itself`() {
        val current = Thread.currentThread()
        val other = Thread { }
        assertTrue(PlaybackAudioCapture.shouldAwaitReader(current, other))
        // Called from an onFrame callback on the reader thread: awaiting
        // would deadlock, so stop must only signal and return.
        assertFalse(PlaybackAudioCapture.shouldAwaitReader(current, current))
        // Reader not registered yet: the completion latch is still awaited.
        assertTrue(PlaybackAudioCapture.shouldAwaitReader(current, null))
    }
}
