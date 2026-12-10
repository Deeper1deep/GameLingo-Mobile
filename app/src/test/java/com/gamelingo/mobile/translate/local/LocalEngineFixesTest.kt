package com.gamelingo.mobile.translate.local

import com.gamelingo.mobile.translate.MlKitTranslationEngine
import com.gamelingo.mobile.translate.TranslationEngine
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.TranslationResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure tests for chunking, size guard, verified markers, poison lifecycle. */
class LocalTextChunkerTest {

    @Test
    fun `sentences split on terminal punctuation but not decimals`() {
        assertEquals(
            listOf("It costs 3.5 coins.", "Run now!", "Really?"),
            LocalTextChunker.splitSentences("It costs 3.5 coins. Run now! Really?"),
        )
    }

    @Test
    fun `short text stays one unchanged chunk and blank is empty`() {
        assertEquals(listOf("Hello there."), LocalTextChunker.chunk("  Hello there.  ", 100))
        assertEquals(emptyList<String>(), LocalTextChunker.chunk("   ", 100))
    }

    @Test
    fun `long text packs sentences under the limit without losing any`() {
        val text = "One two three. Four five six. Seven eight nine. Ten eleven twelve."
        val chunks = LocalTextChunker.chunk(text, 32)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 32 })
        assertEquals(text, chunks.joinToString(" "))
    }

    @Test
    fun `oversized sentence falls back to clause then word boundaries`() {
        val text = "alpha beta gamma, delta epsilon zeta, eta theta iota kappa lambda"
        val chunks = LocalTextChunker.chunk(text, 20)
        assertTrue(chunks.all { it.length <= 20 })
        assertEquals(
            text.replace(",", ""),
            chunks.joinToString(" ").replace(",", ""),
        )
    }

    @Test
    fun `single overlong word is hard split and measure is honoured`() {
        val chunks = LocalTextChunker.chunk("abcdefghij", 4)
        assertEquals(listOf("abcd", "efgh", "ij"), chunks)
        // Token-like measure: 2 units per char.
        val byTokens = LocalTextChunker.chunk("aa bb cc", 6) { it.length * 2 }
        assertTrue(byTokens.all { it.length * 2 <= 6 })
        assertEquals("aa bb cc", byTokens.joinToString(" "))
    }
}

class SentencePieceCheckedEncodeTest {

    private fun tinyTokenizer(): SentencePieceTokenizer = SentencePieceTokenizer.load(
        """
        {"enc":[["▁",0.0,1],["a",0.0,2],["b",0.0,3]],
         "dec":[null,"▁","a","b"],"unk_id":1,"eos_id":0,"pad_id":0}
        """.trimIndent(),
    )

    @Test
    fun `encode under the limit is unchanged`() {
        val tokenizer = tinyTokenizer()
        assertEquals(listOf(1, 2, 3, 0), tokenizer.encode("ab").toList())
        assertEquals(3, tokenizer.tokenCount("ab"))
    }

    @Test
    fun `encode over 480 tokens throws instead of silently truncating`() {
        val tokenizer = tinyTokenizer()
        val long = "a".repeat(600)
        val thrown = runCatching { tokenizer.encode(long) }.exceptionOrNull()
        assertTrue(thrown is SentencePieceTokenizer.InputTooLongException)
        assertEquals(480, (thrown as SentencePieceTokenizer.InputTooLongException).maxTokens)
        assertTrue(thrown.tokenCount > 480)
    }
}

class DownloadSizeGuardTest {

    @Test
    fun `boundary writes pass and one byte over fails`() {
        assertFalse(DownloadSizeGuard.exceeds(90, 10, 100))
        assertTrue(DownloadSizeGuard.exceeds(90, 11, 100))
        assertTrue(DownloadSizeGuard.exceeds(101, 0, 100))
        assertFalse(DownloadSizeGuard.exceeds(0, 100, 100))
    }

    @Test
    fun `content length guard ignores unknown length and cannot overflow`() {
        assertFalse(DownloadSizeGuard.contentLengthExceeds(-1, 0, 100))
        assertTrue(DownloadSizeGuard.contentLengthExceeds(101, 0, 100))
        assertTrue(DownloadSizeGuard.contentLengthExceeds(Long.MAX_VALUE, 50, 100))
        assertFalse(DownloadSizeGuard.contentLengthExceeds(50, 50, 100))
    }
}

class VerifiedMarkerTest {

    @Test
    fun `format and parse round trip`() {
        val parsed = VerifiedMarker.parse(VerifiedMarker.format(3, 30))
        assertEquals(3, parsed?.modelVersion)
        assertEquals(30, parsed?.appVersionCode)
        assertEquals(false, parsed?.legacy)
    }

    @Test
    fun `legacy bare version parses as legacy and always rehashes`() {
        assertEquals(true, VerifiedMarker.parse("3")?.legacy)
        assertEquals(
            VerifiedMarker.Decision.REHASH,
            VerifiedMarker.decide("3", dirVersion = 3, specVersion = 3, appVersionCode = 30),
        )
    }

    @Test
    fun `current marker from same app version is trusted`() {
        assertEquals(
            VerifiedMarker.Decision.TRUST,
            VerifiedMarker.decide(
                VerifiedMarker.format(3, 30), dirVersion = 3, specVersion = 3, appVersionCode = 30,
            ),
        )
    }

    @Test
    fun `app update missing or corrupt marker rehashes locally`() {
        val decide = { marker: String? ->
            VerifiedMarker.decide(marker, dirVersion = 3, specVersion = 3, appVersionCode = 31)
        }
        assertEquals(VerifiedMarker.Decision.REHASH, decide(VerifiedMarker.format(3, 30)))
        assertEquals(VerifiedMarker.Decision.REHASH, decide(null))
        assertEquals(VerifiedMarker.Decision.REHASH, decide("garbage"))
        assertEquals(VerifiedMarker.Decision.REHASH, decide(VerifiedMarker.format(2, 31)))
    }

    @Test
    fun `only the current version directory is accepted`() {
        assertEquals(
            VerifiedMarker.Decision.REJECT,
            VerifiedMarker.decide(
                VerifiedMarker.format(2, 30), dirVersion = 2, specVersion = 3, appVersionCode = 30,
            ),
        )
        assertNull(VerifiedMarker.parse(""))
    }
}

class LocalEngineChainPoisonAndWarmupTest {

    private class FakeCandidate(
        override val engineId: String,
        var available: Boolean,
        var fatal: Error? = null,
        var ensureFailure: Throwable? = null,
    ) : LocalAiCandidate {
        var calls = 0
        var ensureCalls = 0
        override fun isAvailable(): Boolean = available
        override suspend fun ensureReady() {
            ensureCalls++
            ensureFailure?.let { throw it }
        }

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            calls++
            fatal?.let { throw it }
            return TranslationResult(translatedText = engineId, engineId = engineId)
        }

        override fun close() = Unit
    }

    private class FakeMlKit(var ensureFailure: Throwable? = null) : TranslationEngine {
        override val engineId: String = MlKitTranslationEngine.ENGINE_ID
        var ensureCalls = 0
        override suspend fun ensureReady() {
            ensureCalls++
            ensureFailure?.let { throw it }
        }

        override suspend fun translate(request: TranslationRequest): TranslationResult =
            TranslationResult(translatedText = "mlkit", engineId = engineId)

        override fun close() = Unit
    }

    private fun chain(
        gemma: FakeCandidate = FakeCandidate(TranslateGemmaEngine.ENGINE_ID, available = false),
        marian: FakeCandidate = FakeCandidate(LocalAiTranslationEngine.ENGINE_ID, available = false),
        mlKit: FakeMlKit = FakeMlKit(),
        gemmaOptIn: Boolean = false,
        generation: (String) -> Long = { 0L },
        nowMs: () -> Long = { 0L },
    ) = LocalEngineChain(
        gemma, marian, mlKit,
        gemmaOptIn = { gemmaOptIn },
        thermalHot = { false },
        modelGeneration = generation,
        nowMs = nowMs,
    )

    @Test
    fun `resetForNewSession clears poison`() = runTest {
        val marian = FakeCandidate(
            LocalAiTranslationEngine.ENGINE_ID, available = true,
            fatal = OutOfMemoryError("oom"),
        )
        val chain = chain(marian = marian)
        assertEquals(MlKitTranslationEngine.ENGINE_ID, chain.translate(TranslationRequest("one")).engineId)
        chain.translate(TranslationRequest("two"))
        assertEquals(1, marian.calls)
        marian.fatal = null
        chain.resetForNewSession()
        assertEquals(
            LocalAiTranslationEngine.ENGINE_ID,
            chain.translate(TranslationRequest("three")).engineId,
        )
        assertEquals(2, marian.calls)
    }

    @Test
    fun `poison expires after the ttl`() = runTest {
        var now = 1_000L
        val marian = FakeCandidate(
            LocalAiTranslationEngine.ENGINE_ID, available = true,
            fatal = UnsatisfiedLinkError("bad onnx"),
        )
        val chain = chain(marian = marian, nowMs = { now })
        chain.translate(TranslationRequest("one"))
        now += LocalEngineChain.POISON_TTL_MS - 1
        chain.translate(TranslationRequest("two"))
        assertEquals(1, marian.calls)
        now += 1
        marian.fatal = null
        assertEquals(
            LocalAiTranslationEngine.ENGINE_ID,
            chain.translate(TranslationRequest("three")).engineId,
        )
    }

    @Test
    fun `model generation change clears poison`() = runTest {
        var generation = 7L
        val marian = FakeCandidate(
            LocalAiTranslationEngine.ENGINE_ID, available = true,
            fatal = OutOfMemoryError("oom"),
        )
        val chain = chain(marian = marian, generation = { generation })
        chain.translate(TranslationRequest("one"))
        chain.translate(TranslationRequest("two"))
        assertEquals(1, marian.calls)
        // Delete / re-download bumps the generation: the fixed model retries.
        generation++
        marian.fatal = null
        assertEquals(
            LocalAiTranslationEngine.ENGINE_ID,
            chain.translate(TranslationRequest("three")).engineId,
        )
    }

    @Test
    fun `ensureReady warms the planned engine only`() = runTest {
        val marian = FakeCandidate(LocalAiTranslationEngine.ENGINE_ID, available = true)
        val mlKit = FakeMlKit()
        chain(marian = marian, mlKit = mlKit).ensureReady()
        assertEquals(1, marian.ensureCalls)
        assertEquals(0, mlKit.ensureCalls)
    }

    @Test
    fun `ensureReady deterministic failure poisons and warms the next engine`() = runTest {
        val gemma = FakeCandidate(
            TranslateGemmaEngine.ENGINE_ID, available = true,
            ensureFailure = TranslateGemmaEngine.InsufficientMemoryException(),
        )
        val marian = FakeCandidate(LocalAiTranslationEngine.ENGINE_ID, available = true)
        val chain = chain(gemma = gemma, marian = marian, gemmaOptIn = true)
        chain.ensureReady()
        assertEquals(1, gemma.ensureCalls)
        assertEquals(1, marian.ensureCalls)
        assertEquals(LocalAiTranslationEngine.ENGINE_ID, chain.plannedLocalEngineId())
    }

    @Test
    fun `ensureReady with no local model warms mlkit and propagates its failure`() = runTest {
        val mlKit = FakeMlKit(ensureFailure = IllegalStateException("wifi required"))
        val thrown = runCatching { chain(mlKit = mlKit).ensureReady() }.exceptionOrNull()
        assertEquals(1, mlKit.ensureCalls)
        assertTrue(thrown is IllegalStateException)
    }
}
