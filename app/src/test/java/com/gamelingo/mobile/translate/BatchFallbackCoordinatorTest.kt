package com.gamelingo.mobile.translate

import androidx.test.core.app.ApplicationProvider
import com.gamelingo.mobile.core.session.EngineWarmupState
import com.gamelingo.mobile.core.session.TranslationSessionBus
import com.gamelingo.mobile.data.local.HistoryWriteResult
import com.gamelingo.mobile.data.local.TranslationHistoryDao
import com.gamelingo.mobile.data.settings.AiMode
import com.gamelingo.mobile.data.settings.AppSettings
import com.gamelingo.mobile.translate.local.EgyptianDictionaryHolder
import com.gamelingo.mobile.translate.local.LocalAiRouter
import com.gamelingo.mobile.translate.local.LocalModelManager
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Real coordinator + worker + hybrid engine in AUTO with a scripted online
 * engine: a failed batch falls back to the on-device engine per line instead
 * of losing every queued line (and Gemini is not re-asked for them), while
 * advisory quality findings and local corrections are accepted without
 * another online request. Real (short) wall-clock time.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class BatchFallbackCoordinatorTest {

    private class ScriptedOnline : TranslationEngine {
        override val engineId = GeminiTranslationEngine.ENGINE_ID
        val singleCalls = AtomicInteger(0)
        val batchCalls = AtomicInteger(0)
        @Volatile var batchFailure: Exception? = null
        @Volatile var batchAnswers: List<String?>? = null

        /**
         * When set, the first single-line request blocks on this latch
         * instead of a fixed latency, so the following lines are
         * guaranteed to queue behind it and form one batch however
         * slow the CI box is. Released by driveBatch once they are in.
         */
        @Volatile var singleGate: CountDownLatch? = null

        override suspend fun ensureReady() = Unit
        override suspend fun translate(request: TranslationRequest): TranslationResult {
            singleCalls.incrementAndGet()
            singleGate?.await()
            return TranslationResult("أونلاين: ${request.text}", engineId)
        }
        override suspend fun translateBatch(requests: List<TranslationRequest>): List<String?>? {
            batchCalls.incrementAndGet()
            batchFailure?.let { throw it }
            return batchAnswers
        }
        override fun close() = Unit
    }

    private class ScriptedLocal : TranslationEngine {
        override val engineId = MlKitTranslationEngine.ENGINE_ID
        val calls = AtomicInteger(0)
        override suspend fun ensureReady() = Unit
        override suspend fun translate(request: TranslationRequest): TranslationResult {
            calls.incrementAndGet()
            return TranslationResult("محلي: ${request.text}", engineId)
        }
        override fun close() = Unit
    }

    private class NoLocalModel(private val delegate: TranslationEngine) : LocalAiRouter {
        override fun hasLocalAiModel(): Boolean = false
        override fun plannedLocalEngineId(): String = delegate.engineId
        override suspend fun translate(request: TranslationRequest): TranslationResult =
            delegate.translate(request)
        override fun close() = Unit
    }

    private var coordinator: TranslationCoordinator? = null

    @Before fun resetGate() {
        OnlineRequestGate.shared.resetForTest()
        OnlineRequestGate.shared.jitter = { 0L }
    }

    @After fun stop() {
        coordinator?.shutdownForTest()
        // The shared collector count must be back to zero, or the next
        // test's subscription wait can pass on this test's collector.
        assertTrue(
            "OCR line collector leaked past shutdown",
            waitUntil { TranslationSessionBus.ocrLineCollectors.value == 0 },
        )
        TranslationSessionBus.onSessionStopped()
        OnlineRequestGate.shared.resetForTest()
    }

    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun start(online: ScriptedOnline, local: ScriptedLocal): TranslationCache {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val settings = FakeSettingsRepository(
            AppSettings(
                aiMode = AiMode.AUTO,
                cloudTranslationOptIn = true,
                onlineApiKey = "k",
                cacheEnabled = true,
            ),
        )
        val hybrid = HybridTranslationEngine(
            onlineEngine = online,
            localEngine = local,
            localChain = NoLocalModel(local),
            settingsRepository = settings,
        )
        hybrid.maxRetries = 0
        hybrid.autoSoftTimeoutMs = 10_000L
        val dao = Proxy.newProxyInstance(
            TranslationHistoryDao::class.java.classLoader, arrayOf(TranslationHistoryDao::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "insertAndPrune", "insertUnlessRecentDuplicate" -> HistoryWriteResult(1L, 0)
                "updateAndPrune", "prune", "deleteOlderThan", "deleteBeyondLimit" -> 0
                else -> if (method.returnType == java.lang.Long.TYPE) 1L else null
            }
        } as TranslationHistoryDao
        val cache = TranslationCache()
        val created = TranslationCoordinator(
            hybridEngine = hybrid,
            settingsRepository = settings,
            historyDao = dao,
            cache = cache,
            modelManager = LocalModelManager(context, OkHttpClient()),
            dictionaryHolder = EgyptianDictionaryHolder(context),
            understandingHolder = com.gamelingo.mobile.core.understanding.EnglishUnderstandingHolder(context),
        )
        TranslationSessionBus.dismissError()
        TranslationSessionBus.onSessionStopped()
        TranslationSessionBus.onSessionStarted()
        created.start()
        coordinator = created
        // No fixed sleep: wait until the line collector is actually
        // subscribed (the SharedFlow does not replay) and warm-up finished.
        assertTrue(
            "coordinator never became ready",
            waitUntil {
                TranslationSessionBus.ocrLineCollectors.value > 0 &&
                    TranslationSessionBus.engineWarmup.value == EngineWarmupState.READY
            },
        )
        return cache
    }

    /** First line occupies the consumer so the next two really form a batch. */
    private fun driveBatch(online: ScriptedOnline, first: String, second: String, third: String) {
        TranslationSessionBus.onNewLine(first, System.currentTimeMillis())
        // Wait for the expected state, not a fixed delay: the first line's
        // single request is held on the latch, so the next two queue
        // behind it and form one batch. The short settle while the latch
        // is still held lets the collector enqueue both lines before
        // the consumer is released, whatever the box's speed.
        assertTrue(
            "first line never reached the online engine",
            waitUntil { online.singleCalls.get() >= 1 },
        )
        TranslationSessionBus.onNewLine(second, System.currentTimeMillis())
        TranslationSessionBus.onNewLine(third, System.currentTimeMillis())
        if (online.singleGate != null) {
            Thread.sleep(500)
            online.singleGate?.countDown()
        }
    }

    @Test
    fun `a failed online batch falls back locally per line and never re-asks gemini`() {
        val online = ScriptedOnline().also {
            it.singleGate = CountDownLatch(1)
            it.batchFailure = ProviderUnavailableException("503")
        }
        val local = ScriptedLocal()
        val cache = start(online, local)

        driveBatch(online, "First line here", "Second line here", "Third line here")
        assertTrue(
            "batch lines never answered locally",
            waitUntil { TranslationSessionBus.translatedLine.value?.original == "Third line here" },
        )
        assertTrue(
            "both batch lines were not answered locally",
            waitUntil { local.calls.get() >= 2 },
        )
        Thread.sleep(500)
        assertEquals("محلي: Third line here", TranslationSessionBus.translatedLine.value?.translated)
        assertEquals(1, online.batchCalls.get())
        assertEquals("gemini re-asked for fallback lines", 1, online.singleCalls.get())
        assertEquals(2, local.calls.get())
        assertEquals(0, TranslationSessionBus.workerStatus.value.lostLines)
        // First line cached as online, both fallback lines cached under the
        // local engine: three entries, no fallback pinned as the online answer.
        assertEquals(3, cache.size())
    }

    @Test
    fun `advisory findings and local corrections are accepted without another request`() {
        val online = ScriptedOnline().also {
            it.singleGate = CountDownLatch(1)
            // NUMBER_LOST on the first, a dropped question mark (locally
            // corrected) on the second: neither may cost a redo request.
            it.batchAnswers = listOf("استنى ثواني", "إنت جاهز")
        }
        val local = ScriptedLocal()
        start(online, local)

        driveBatch(online, "Opening line here", "Wait 3 seconds", "Are you ready?")
        assertTrue(
            "corrected batch line never shown",
            waitUntil { TranslationSessionBus.translatedLine.value?.original == "Are you ready?" },
        )
        Thread.sleep(500)
        assertEquals("إنت جاهز؟", TranslationSessionBus.translatedLine.value?.translated)
        assertEquals(1, online.batchCalls.get())
        assertEquals("advisory findings cost a redo", 1, online.singleCalls.get())
        assertEquals(0, local.calls.get())
        assertEquals(0, TranslationSessionBus.workerStatus.value.lostLines)
    }
}
