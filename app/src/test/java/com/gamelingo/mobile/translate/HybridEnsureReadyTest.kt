package com.gamelingo.mobile.translate

import com.gamelingo.mobile.data.settings.AiMode
import com.gamelingo.mobile.data.settings.AppSettings
import com.gamelingo.mobile.translate.local.LocalAiRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ensureReady must warm the engine the next line would actually use. */
class HybridEnsureReadyTest {

    private class StubEngine(override val engineId: String) : TranslationEngine {
        var ensureCalls = 0
        override suspend fun ensureReady() {
            ensureCalls++
        }

        override suspend fun translate(request: TranslationRequest): TranslationResult =
            TranslationResult(translatedText = engineId, engineId = engineId)

        override fun close() = Unit
    }

    /** Router that is also an engine, like the production LocalEngineChain. */
    private class FakeChain(var hasModel: Boolean) : LocalAiRouter, TranslationEngine {
        override val engineId: String = "local-chain"
        var ensureCalls = 0
        override fun hasLocalAiModel(): Boolean = hasModel
        override fun plannedLocalEngineId(): String = engineId
        override suspend fun ensureReady() {
            ensureCalls++
        }

        override suspend fun translate(request: TranslationRequest): TranslationResult =
            TranslationResult(translatedText = engineId, engineId = engineId)

        override fun close() = Unit
    }

    private fun hybrid(
        settings: AppSettings,
        online: StubEngine,
        local: StubEngine,
        chain: FakeChain,
    ): HybridTranslationEngine {
        val engine = HybridTranslationEngine(
            online, local, chain, FakeSettingsRepository(settings),
        )
        engine.jitter = { 0 }
        engine.networkOnline = { true }
        return engine
    }

    @Test
    fun `local mode warms the chain not mlkit or online`() = runTest {
        val online = StubEngine("gemini")
        val local = StubEngine(MlKitTranslationEngine.ENGINE_ID)
        val chain = FakeChain(hasModel = true)
        hybrid(AppSettings(aiMode = AiMode.LOCAL), online, local, chain).ensureReady()
        assertEquals(1, chain.ensureCalls)
        assertEquals(0, local.ensureCalls)
        assertEquals(0, online.ensureCalls)
    }

    @Test
    fun `online mode warms online and unconfigured online fails visibly`() = runTest {
        val online = StubEngine("gemini")
        val local = StubEngine(MlKitTranslationEngine.ENGINE_ID)
        val chain = FakeChain(hasModel = false)
        hybrid(
            AppSettings(
                aiMode = AiMode.ONLINE,
                onlineApiKey = "key",
                cloudTranslationOptIn = true,
            ),
            online, local, chain,
        ).ensureReady()
        assertEquals(1, online.ensureCalls)

        val thrown = runCatching {
            hybrid(AppSettings(aiMode = AiMode.ONLINE), online, local, chain).ensureReady()
        }.exceptionOrNull()
        assertTrue(thrown is OnlineNotConfiguredException)
    }

    @Test
    fun `auto warms chain with local model, online with cloud, else mlkit`() = runTest {
        val online = StubEngine("gemini")
        val local = StubEngine(MlKitTranslationEngine.ENGINE_ID)
        val chain = FakeChain(hasModel = true)
        hybrid(AppSettings(aiMode = AiMode.AUTO), online, local, chain).ensureReady()
        assertEquals(1, chain.ensureCalls)
        assertEquals(0, online.ensureCalls)
        assertEquals(0, local.ensureCalls)

        chain.hasModel = false
        hybrid(
            AppSettings(
                aiMode = AiMode.AUTO,
                onlineApiKey = "key",
                cloudTranslationOptIn = true,
            ),
            online, local, chain,
        ).ensureReady()
        assertEquals(1, online.ensureCalls)
        assertEquals(0, local.ensureCalls)

        hybrid(AppSettings(aiMode = AiMode.AUTO), online, local, chain).ensureReady()
        assertEquals(1, local.ensureCalls)
    }
}

/** ML Kit model download consent gate: never implicit on metered data. */
class MlKitDownloadGateTest {

    @Test
    fun `unmetered always allows and wifi-only blocks metered`() {
        assertTrue(MlKitTranslationEngine.downloadAllowed(unmetered = true, wifiOnly = true))
        assertTrue(MlKitTranslationEngine.downloadAllowed(unmetered = true, wifiOnly = false))
        assertFalse(MlKitTranslationEngine.downloadAllowed(unmetered = false, wifiOnly = true))
    }

    @Test
    fun `explicitly disabling wifi-only is the metered consent`() {
        assertTrue(MlKitTranslationEngine.downloadAllowed(unmetered = false, wifiOnly = false))
        assertEquals(
            "mlkit_download_wifi_required",
            MlKitTranslationEngine.ModelDownloadConsentException().code,
        )
    }
}
