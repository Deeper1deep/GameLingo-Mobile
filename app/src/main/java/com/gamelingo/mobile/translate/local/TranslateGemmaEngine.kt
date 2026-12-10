package com.gamelingo.mobile.translate.local

import android.app.ActivityManager
import android.content.Context
import com.gamelingo.mobile.translate.TranslationEngine
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.TranslationResult
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * HD local engine: TranslateGemma 4B (int4, LiteRT-LM) — the promptable LLM
 * translator that produces realistic Egyptian colloquial output, which the Marian
 * NMT engine structurally cannot. Downloaded separately (~1.9 GB), verified by
 * SHA-256, and run fully on-device: zero network during translation.
 *
 * Same guarantees as the Marian engine: single warm engine instance behind one
 * mutex, all work off the main thread, coroutine cancellation aborts the
 * generation, and a missing/unverified model fails visibly instead of faking it.
 *
 * A fresh Conversation is created per line: keeping history would let earlier
 * subtitles steer later ones and would grow the context unboundedly. Session
 * creation cost is measured on-device and reported honestly.
 */
@Singleton
class TranslateGemmaEngine @Inject constructor(
    private val modelManager: LocalModelManager,
    private val dictionary: EgyptianDictionaryHolder,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
) : LocalAiCandidate {

    class ModelNotInstalledException : Exception("translategemma_not_installed")

    /** Not enough free RAM to load a ~2GB model safely; refuse instead of dying. */
    class InsufficientMemoryException : Exception("translategemma_low_memory")

    override val engineId: String = ENGINE_ID

    private val loadMutex = Mutex()
    private val inferenceMutex = Mutex()

    @Volatile
    private var engine: Engine? = null

    /** Engines whose close was requested while a generation still used them. */
    private val pendingClose = java.util.concurrent.ConcurrentLinkedQueue<Engine>()

    init {
        modelManager.addReleaseListener(LocalModelManager.MODEL_TRANSLATEGEMMA) { close() }
    }

    override fun isAvailable(): Boolean = modelManager.isInstalled(LocalModelManager.MODEL_TRANSLATEGEMMA)

    override suspend fun ensureReady() {
        if (engine != null) return
        loadMutex.withLock {
            if (engine != null) return
            // Generation snapshot: a delete/re-download landing mid-load bumps
            // it, and this load must then be discarded instead of warming a
            // native engine over a model file that is being replaced.
            val generation = modelManager.generation(LocalModelManager.MODEL_TRANSLATEGEMMA)
            val modelFile = modelManager.modelFile(LocalModelManager.MODEL_TRANSLATEGEMMA, MODEL_FILE)
                ?: throw ModelNotInstalledException()
            // Pre-flight memory gate: loading a ~2GB model when the device cannot
            // spare it is a blind attempt at a guaranteed native OOM kill (the
            // kernel SIGKILLs the app; no Kotlin catch can stop that). Refuse
            // honestly instead and let the chain degrade to Marian.
            if (!hasEnoughMemory(availableMemoryBytes(), modelFile.length())) {
                throw InsufficientMemoryException()
            }
            withContext(Dispatchers.Default) {
                val config = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    // CPU: Mali-G68 GPU support is unverified on the A35; measure
                    // CPU first, try GPU on-device later and report honestly.
                    backend = Backend.CPU(),
                )
                // Throwable containment: LiteRT-LM init failures surface as
                // Errors (linkage, native checks), which the chain turns into a
                // visible degrade instead of a process crash.
                var created: Engine? = null
                val newEngine = try {
                    created = Engine(config)
                    created.initialize()
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (modelManager.generation(LocalModelManager.MODEL_TRANSLATEGEMMA) != generation) {
                        throw ModelNotInstalledException()
                    }
                    created
                } catch (failure: Throwable) {
                    // A half-initialised native engine must be released, not
                    // dropped: it holds the model mapping (~2 GB).
                    runCatching { created?.close() }
                    engine = null
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    // Model replaced mid-load: routing signal, not an init
                    // failure, so the chain must not poison the engine for it.
                    if (failure is ModelNotInstalledException) throw failure
                    throw EngineInitException(failure)
                }
                engine = newEngine
            }
        }
    }

    private fun availableMemoryBytes(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    /** Engine load failed at native level; surfaced as an Exception so callers degrade. */
    class EngineInitException(cause: Throwable) : Exception("translategemma_init_failed", cause)

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        ensureReady()
        // Dictionary line overrides are Egyptian stock renderings: they
        // belong to Egyptian mode only and must never leak into MSA output.
        if (request.arabicMode == com.gamelingo.mobile.data.settings.ArabicTranslationMode.EGYPTIAN_ARABIC) {
            dictionary.get().overrideFor(request.text)?.let { override ->
                return TranslationResult(translatedText = override, engineId = "$ENGINE_ID+dict")
            }
        }
        val localEngine = engine ?: throw ModelNotInstalledException()
        // Long lines are chunked on sentence boundaries and generated chunk
        // by chunk, so a long input can never overflow the model context and
        // come back silently cut. Context/glossary ride along on every chunk.
        if (request.text.length > MAX_INPUT_CHARS) {
            throw GenerationFailedException("input_too_long: ${request.text.length} chars")
        }
        val chunks = LocalTextChunker.chunk(request.text, MAX_CHUNK_CHARS)
        if (chunks.isEmpty()) throw GenerationFailedException("empty input")
        if (chunks.size > MAX_CHUNKS) {
            throw GenerationFailedException("input_too_long: ${chunks.size} chunks")
        }
        return withContext(Dispatchers.Default) {
            withInference {
                val parts = ArrayList<String>(chunks.size)
                var repaired = false
                for (chunk in chunks) {
                    val chunkRequest = request.copy(text = chunk)
                    val first = generateChunk(localEngine, chunkRequest, LocalSampling.DEFAULT)
                    val check = LocalQualityCheck.check(chunkRequest, first)
                    if (!check.retryWorthwhile) {
                        parts.add(first)
                    } else {
                        // Exactly one repair retry: conservative sampling plus
                        // the explicit correction. Whichever answer has fewer
                        // severe issues wins; never a loop, never a third call.
                        val retry = generateChunk(
                            localEngine,
                            chunkRequest,
                            LocalSampling.CONSERVATIVE,
                            repairHint = LocalQualityCheck.repairHint(check),
                        )
                        val retryCheck = LocalQualityCheck.check(chunkRequest, retry)
                        if (retryCheck.severe.size <= check.severe.size) {
                            parts.add(retry)
                            repaired = true
                        } else {
                            parts.add(first)
                        }
                    }
                }
                val joined = parts.joinToString(" ")
                val polished = if (request.arabicMode == com.gamelingo.mobile.data.settings.ArabicTranslationMode.EGYPTIAN_ARABIC) {
                    dictionary.get().toEgyptian(request.text, joined)
                } else {
                    joined
                }
                // Honest tag: a repaired answer says so, like "+dict" does.
                val tag = if (repaired) "$ENGINE_ID+qc" else ENGINE_ID
                TranslationResult(translatedText = polished, engineId = tag)
            }
        }
    }

    /** One fresh conversation per chunk: history never steers later chunks. */
    private suspend fun generateChunk(
        localEngine: Engine,
        request: TranslationRequest,
        sampling: LocalSampling.Config,
        repairHint: String = "",
    ): String {
        val conversation = localEngine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(systemInstructionFor(request.arabicMode)),
                samplerConfig = SamplerConfig(
                    topK = sampling.topK,
                    topP = sampling.topP,
                    temperature = sampling.temperature,
                ),
            ),
        )
        try {
            val prompt = LocalPromptBuilder.build(request, repairHint = repairHint)
            val sb = conversation.sendMessageAsync(prompt)
                .catch { e ->
                    if (e is CancellationException) throw e
                    throw GenerationFailedException(e.message ?: "generation failed")
                }
                .fold(StringBuilder()) { acc, message ->
                    message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .forEach { acc.append(it.text) }
                    acc
                }
                .toString()
                .trim()
            if (sb.isEmpty()) throw GenerationFailedException("empty output")
            return sb
        } finally {
            runCatching { conversation.close() }
        }
    }


    /** Runs one inference under the lock and finishes any close deferred during it. */
    private suspend fun <T> withInference(block: suspend () -> T): T =
        inferenceMutex.withLock {
            try {
                block()
            } finally {
                drainPendingClose()
            }
        }

    private fun drainPendingClose() {
        while (true) {
            val next = pendingClose.poll() ?: return
            if (next === engine) continue
            runCatching { next.close() }
        }
    }

    /**
     * Releases the native engine; the next translate reloads lazily. A close
     * requested mid-generation is deferred until the generation ends - the
     * native engine is never freed under a running conversation.
     */
    override fun close() {
        val old = engine
        engine = null
        if (old == null) return
        if (inferenceMutex.tryLock()) {
            try {
                runCatching { old.close() }
            } finally {
                inferenceMutex.unlock()
            }
        } else {
            pendingClose.add(old)
        }
    }

    class GenerationFailedException(message: String) : Exception(message)

    companion object {
        const val ENGINE_ID = "translategemma-4b-v1"
        private const val MODEL_FILE = "model.litertlm"

        /** Sentence-chunk budget per generation (chars), far inside context. */
        private const val MAX_CHUNK_CHARS = 1_200

        /** A line needing more chunks than this is not a subtitle: fail visibly. */
        private const val MAX_CHUNKS = 16

        /** Sanity cap before chunking: beyond this it is not a subtitle line. */
        private const val MAX_INPUT_CHARS = 20_000

        /**
         * Free RAM the device must keep beyond the model file itself: runtime
         * activations + the game + the OS. 1.2 GB is deliberately conservative.
         */
        internal const val MIN_FREE_HEADROOM_BYTES = 1_200_000_000L

        /** Pure gate, unit-tested: enough free RAM to load modelBytes safely? */
        internal fun hasEnoughMemory(availMemBytes: Long, modelBytes: Long): Boolean =
            availMemBytes >= modelBytes + MIN_FREE_HEADROOM_BYTES

        internal fun systemInstructionFor(
            mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
        ): String = com.gamelingo.mobile.translate.LocalPrompts.systemInstructionFor(mode)

    }
}
