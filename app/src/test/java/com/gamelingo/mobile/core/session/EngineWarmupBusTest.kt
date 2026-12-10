package com.gamelingo.mobile.core.session

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class EngineWarmupBusTest {

    @Before
    fun resetBus() {
        TranslationSessionBus.dismissError()
        TranslationSessionBus.onSessionStopped()
    }

    @After
    fun stopBus() {
        TranslationSessionBus.onSessionStopped()
    }

    @Test
    fun `warmup transitions publish for the running session`() {
        TranslationSessionBus.onSessionStarted()
        val generation = TranslationSessionBus.currentGeneration()
        assertEquals(EngineWarmupState.IDLE, TranslationSessionBus.engineWarmup.value)
        TranslationSessionBus.onEngineWarmup(EngineWarmupState.WARMING, generation)
        assertEquals(EngineWarmupState.WARMING, TranslationSessionBus.engineWarmup.value)
        TranslationSessionBus.onEngineWarmup(EngineWarmupState.FAILED, generation)
        assertEquals(EngineWarmupState.FAILED, TranslationSessionBus.engineWarmup.value)
        // A failed warm-up is not a session error: capture keeps running.
        assertEquals(SessionState.RUNNING, TranslationSessionBus.state.value)
    }

    @Test
    fun `stale generation warmup result is dropped`() {
        TranslationSessionBus.onSessionStarted()
        val stale = TranslationSessionBus.currentGeneration()
        TranslationSessionBus.onSessionStopped()
        TranslationSessionBus.onSessionStarted()
        TranslationSessionBus.onEngineWarmup(EngineWarmupState.READY, stale)
        assertEquals(EngineWarmupState.IDLE, TranslationSessionBus.engineWarmup.value)
    }

    @Test
    fun `stopping resets warmup to idle`() {
        TranslationSessionBus.onSessionStarted()
        TranslationSessionBus.onEngineWarmup(
            EngineWarmupState.WARMING,
            TranslationSessionBus.currentGeneration(),
        )
        TranslationSessionBus.onSessionStopped()
        assertEquals(EngineWarmupState.IDLE, TranslationSessionBus.engineWarmup.value)
    }
}
