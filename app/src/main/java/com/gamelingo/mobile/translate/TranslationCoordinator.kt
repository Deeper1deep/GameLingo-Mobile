package com.gamelingo.mobile.translate

import com.gamelingo.mobile.core.context.ContextMemory
import com.gamelingo.mobile.core.session.EngineWarmupState
import com.gamelingo.mobile.core.session.RequestState
import com.gamelingo.mobile.core.session.SessionNotice
import com.gamelingo.mobile.core.session.SessionState
import com.gamelingo.mobile.core.session.TranslationSessionBus
import com.gamelingo.mobile.core.timing.PipelineTiming
import com.gamelingo.mobile.data.local.TranslationHistoryDao
import com.gamelingo.mobile.data.local.TranslationHistoryEntity
import com.gamelingo.mobile.data.settings.AiMode
import com.gamelingo.mobile.data.settings.SettingsRepository
import com.gamelingo.mobile.data.settings.mergeCharacterNames
import com.gamelingo.mobile.data.settings.withActiveProfile
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Watches the session bus for accepted OCR lines and hands them to the
 * [TranslationWorker], whose bounded queue, single consumer and watchdog
 * keep translations flowing even when individual requests fail or stall.
 * A newer subtitle line never cancels an in-flight translation anymore:
 * lines are processed in arrival order, and the queue's drop-oldest policy
 * keeps a burst of stale lines from starving fresh ones.
 *
 * Honours the user's settings on every line: AI mode and API key (inside
 * the hybrid engine), request timeout, cache enablement and context line
 * count. The cache key covers the full translation context (mode, planned
 * engine, prompt version, dialogue context, language pair), so a mode
 * switch or a prompt upgrade never serves a stale answer.
 *
 * When the effective engine is not the one the user picked (ONLINE without
 * setup, or an AUTO fallback after an online failure), a [SessionNotice] is
 * published so the UI can say so instead of hiding the downgrade.
 */
@Singleton
class TranslationCoordinator @Inject constructor(
    private val hybridEngine: HybridTranslationEngine,
    private val settingsRepository: SettingsRepository,
    private val historyDao: TranslationHistoryDao,
    private val cache: TranslationCache,
    private val modelManager: com.gamelingo.mobile.translate.local.LocalModelManager,
    private val dictionaryHolder: com.gamelingo.mobile.translate.local.EgyptianDictionaryHolder,
    private val understandingHolder: com.gamelingo.mobile.core.understanding.EnglishUnderstandingHolder,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    /** In-flight session-start warm-up, if any; cancelled when the session stops. */
    @Volatile private var warmupJob: Job? = null

    /** Session generation already warmed/warming, so a repeat RUNNING never re-warms. */
    @Volatile private var warmedGeneration: Long = TranslationSessionBus.NO_ID

    /** Last user timeout seen, so the worker watchdog can size its deadline. */
    @Volatile private var lastKnownTimeoutMs: Long = 0L

    /** Context entries as prompt pairs; speaker only from an explicit label. */
    private fun contextPairsOf(
        entries: List<com.gamelingo.mobile.core.context.ContextMemory.ContextEntry>,
    ): List<DialogueContextLine> = entries.map { entry ->
        DialogueContextLine(
            original = entry.original,
            translated = entry.translated,
            speaker = SpeakerNameExtractor.speakerOf(entry.original),
        )
    }

    /**
     * The prompt version that actually produced (or will produce) a result:
     * the local model's own prompt shape for the local engine, the cloud
     * mandate otherwise. Keying both under one version would serve stale
     * literal local output after a local prompt upgrade.
     */
    private fun promptVersionForEngine(
        engineId: String,
        mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
    ): Int = if (baseEngineId(engineId) ==
        com.gamelingo.mobile.translate.local.TranslateGemmaEngine.ENGINE_ID
    ) {
        LocalPrompts.VERSION
    } else {
        ArabicStylePrompt.promptVersionFor(mode)
    }

    /**
     * Test support: end this coordinator's collectors so it cannot keep
     * consuming the shared bus, WAITING for them to actually finish.
     * A fire-and-forget cancel let a dying collector keep the shared
     * ocrLineCollectors count above zero, so the next test's
     * "collector subscribed" wait could pass on this stale collector
     * and its lines were emitted before the new collector subscribed.
     * The history scope is joined too: its saves must not leak into
     * the next test either.
     */
    internal fun shutdownForTest() {
        val jobs = listOfNotNull(
            scope.coroutineContext[Job],
            historyScope.coroutineContext[Job],
            warmupJob,
        )
        kotlinx.coroutines.runBlocking {
            worker?.stop()
            jobs.forEach { it.cancel() }
            jobs.forEach { it.join() }
        }
    }
    private fun sourceOf(subtitleId: Long): com.gamelingo.mobile.core.context.ContextMemory.Source = when {
        subtitleId == 0L -> com.gamelingo.mobile.core.context.ContextMemory.Source.UNKNOWN
        com.gamelingo.mobile.core.session.TranslationSessionBus.isAudioId(subtitleId) -> com.gamelingo.mobile.core.context.ContextMemory.Source.AUDIO
        else -> com.gamelingo.mobile.core.context.ContextMemory.Source.OCR
    }

    private val contextMemory = ContextMemory(maxLines = MAX_CONTEXT_LINES)
    @Volatile private var lastContextMode: com.gamelingo.mobile.data.settings.ArabicTranslationMode? = null
    private val historyRecorder = HistoryRecorder.over(historyDao)
    private val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Visible for tests: the worker driving every translation request. */
    var worker: TranslationWorker? = null
        private set

    /** Idempotent: safe to call from every service start and app launch. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        val translationWorker = TranslationWorker(
            // Every captured line is translated even when it has left the screen by now: a late
            // translation goes to the history instead of being skipped.
            processor = { processRequest(it, includeOffscreen = true) },
            batchProcessor = ::processBatch,
            onLost = ::keepOriginal,
            recentOnlineRequests = { OnlineRequestGate.shared.startsInLast(RECENT_WINDOW_MS) },
            // A bounded backlog: while the provider's wait is active lines queue instead of being skipped.
            queueCapacity = BACKLOG_CAPACITY,
            maxQueueAgeMs = BACKLOG_MAX_AGE_MS,
            cooldownRemainingMs = { OnlineRequestGate.shared.remainingMs() },
            // Provider waits apply only to lines that will really go online:
            // LOCAL/AUTO-on-device lines and cache hits pass immediately.
            goesOnline = { goesOnline(it) },
            requestTimeoutMs = { lastKnownTimeoutMs },
            isRelevant = { r ->
                TranslationSessionBus.state.value == SessionState.RUNNING &&
                    (r.generation == TranslationSessionBus.NO_ID ||
                        r.generation == TranslationSessionBus.currentGeneration()) &&
                    TranslationSessionBus.isSubtitleActive(r.subtitleId)
            },
        )
        worker = translationWorker
        translationWorker.start()
        scope.launch {
            // The lossless worker stream, NOT latestLine: a StateFlow
            // conflates, so collecting latestLine here silently dropped
            // subtitle lines under fast dialogue. The UI keeps latestLine;
            // the pipeline gets every line.
            TranslationSessionBus.ocrLines.collect { line ->
                // Lines buffered by a previous session (stop then a quick
                // restart) belong to that session: never translate them into
                // the new one.
                val startedAt = TranslationSessionBus.startedAtMillis.value
                if (TranslationSessionBus.state.value != SessionState.RUNNING ||
                    (startedAt != null && line.capturedAtMillis < startedAt)
                ) {
                    return@collect
                }
                translationWorker.enqueue(
                    text = line.text,
                    capturedAtMillis = line.capturedAtMillis,
                    subtitleId = line.subtitleId,
                    generation = line.generation,
                )
            }
        }
        scope.launch {
            var seen = TranslationSessionBus.contextResetToken.value
            TranslationSessionBus.contextResetToken.collect { token ->
                if (token != seen) { seen = token; contextMemory.clear(); com.gamelingo.mobile.core.context.SuggestionPool.clear() }
            }
        }
        // The worker follows the session: a stopped session stops it
        // (queued lines belong to that session and must not leak into the
        // next one), and a fresh start re-arms it. Both calls are
        // idempotent, so repeated starts never spawn a second consumer.
        scope.launch {
            TranslationSessionBus.state.collect { state ->
                when (state) {
                    SessionState.RUNNING -> {
                        // Starting a session is the deliberate recovery from an indefinite block.
                        OnlineRequestGate.shared.clearIndefiniteBlock()
                        translationWorker.start()
                        warmUpEngine()
                    }
                    SessionState.STOPPED -> {
                        warmupJob?.cancel()
                        warmupJob = null
                        warmedGeneration = TranslationSessionBus.NO_ID
                        translationWorker.stop()
                        contextMemory.clear()
                    }
                    SessionState.ERROR -> Unit
                }
            }
        }
    }

    /**
     * Warms the selected engine (model load/download) as soon as a session
     * starts, in parallel with capture and OUTSIDE any line's request
     * timeout: the first subtitle must not pay the whole warm-up cost, and
     * capture must not wait for it either. Progress is published on the bus
     * so the session screen can say the engine is still preparing. A failed
     * warm-up is a visible state, not a dead session: lines still go through
     * the normal path, where the engine retries or a fallback answers.
     * No timeout is imposed here on purpose — a first model download may
     * legitimately take minutes, and cancelling it would restart it on the
     * first line; the WARMING state stays honest meanwhile.
     */
    private fun warmUpEngine() {
        val generation = TranslationSessionBus.currentGeneration()
        if (warmedGeneration == generation) return
        warmedGeneration = generation
        hybridEngine.resetLocalEnginesForNewSession()
        warmupJob?.cancel()
        TranslationSessionBus.onEngineWarmup(EngineWarmupState.WARMING, generation)
        // IO: first warm-up may re-hash a multi-GB model once after an app update.
        warmupJob = scope.launch(Dispatchers.IO) {
            try {
                hybridEngine.ensureReady()
                TranslationSessionBus.onEngineWarmup(EngineWarmupState.READY, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                TranslationSessionBus.onEngineWarmup(EngineWarmupState.FAILED, generation)
            }
        }
    }

    /**
     * Translates one queued line: cache, engine call with the user's
     * timeout, publication, history. Failures are surfaced to the bus and
     * then rethrown so the worker can classify them into a [RequestState];
     * a cancellation (session stop or worker recovery) always propagates.
     */
    private suspend fun processRequest(
        queued: QueuedRequest,
        includeOffscreen: Boolean = false,
        forceLocal: Boolean = false,
    ): ProcessorOutcome {
        // OCR clean-up is its own step, before translation and before the
        // cache key: only safe fixes (whitespace, doubled capture, "|" for
        // "I"); anything uncertain stays exactly as read.
        val cleaned = com.gamelingo.mobile.core.text.OcrPreprocessor.clean(queued.text).text
        val request = if (cleaned.isNotBlank() && cleaned != queued.text) queued.copy(text = cleaned) else queued
        // Stage latency for the diagnostics trace: how long this line sat
        // in the worker queue before processing started.
        val queueWaitMs = (System.currentTimeMillis() - queued.enqueuedAtMillis).coerceAtLeast(0L)
        // Session generation guard: if the session stops or restarts while
        // this request is in flight, its result belongs to the old session
        // and must not be published into the new one.
        val generation = if (request.generation != TranslationSessionBus.NO_ID) {
            request.generation
        } else {
            TranslationSessionBus.currentGeneration()
        }
        // The subtitle may have left the screen while the request waited in
        // the queue: translating a gone line only burns tokens and battery.
        if (isStale(generation) || (!includeOffscreen && !TranslationSessionBus.isSubtitleActive(request.subtitleId))) {
            recordLostLine(
                com.gamelingo.mobile.core.diagnostics.LostLineReason.SUPERSEDED, queued,
            )
            return ProcessorOutcome("skipped-stale", false)
        }
        val settings = settingsRepository.settings.first().withActiveProfile()
        val arabicMode = settings.arabicTranslationMode
        // A different Arabic style is a different conversation setup: the old
        // lines were translated under the other style and must not steer this one.
        if (lastContextMode != null && lastContextMode != arabicMode) contextMemory.clear()
        lastContextMode = arabicMode
        val contextEntries = contextMemory.selectEntries(request.text, settings.contextLines, MAX_CONTEXT_CHARS, sourceOf(request.subtitleId))
        val contextLines = contextEntries.map { it.original }
        lastKnownTimeoutMs = settings.requestTimeoutSec * MILLIS_PER_SECOND
        // A forced-local line (batch fallback after an online failure) keys
        // its cache on the local engine it will really use.
        val plannedEngine = if (forceLocal) hybridEngine.localPlannedEngineId()
        else hybridEngine.plannedEngineId()
        val cacheContext = cacheContextFor(settings, arabicMode, plannedEngine, contextLines)

        if (settings.cacheEnabled) {
            cache.get(request.text, cacheContext)?.let { hit ->
                if (!isPublishableNow(generation, arabicMode)) return ProcessorOutcome(hit.engineId, false)
                publish(
                    original = request.text,
                    result = TranslationResult(
                        translatedText = hit.translatedText,
                        engineId = hit.engineId,
                        fromCache = true,
                    ),
                    capturedAtMillis = request.capturedAtMillis,
                    subtitleId = request.subtitleId,
                    generation = generation,
                )
                contextMemory.add(request.text, request.capturedAtMillis, sourceOf(request.subtitleId), hit.translatedText, request.subtitleId, arabicMode.name)
                com.gamelingo.mobile.core.context.SuggestionPool.record(request.text)
                return ProcessorOutcome(
                    engineId = hit.engineId,
                    usedLocalFallback = isLocalFallback(settings.aiMode, hit.engineId),
                )
            }
        }

        val engineStartNanos = System.nanoTime()
        try {
            val baseRequest = TranslationRequest(
                text = request.text,
                contextLines = contextLines,
                // Previous lines WITH their shown translations + speaker:
                // the local prompt matches names/pronouns/register to them.
                contextPairs = contextPairsOf(contextEntries),
                // Only names a line explicitly labels ("Niko: ...") in the
                // context being sent or the line itself; never guessed.
                characterNames = mergeCharacterNames(
                    settings.profileCharacterNames,
                    SpeakerNameExtractor.forRequest(contextLines, request.text),
                ),
                // Feed the terminology layer: prompt-capable engines
                // (Gemini) render the established gaming terms into
                // the prompt instead of guessing them. Mode-aware:
                // the Egyptian layer never reaches an MSA prompt and
                // vice versa.
                glossary = mergedGlossary(request.text, arabicMode, settings),
                arabicMode = arabicMode,
                // Non-literal expressions as meaning hints for
                // prompt-capable engines; empty for plain lines.
                understandingHints = understandingHolder.get()
                    .promptHints(request.text, arabicMode),
            )
            // At most one retry, with the dialogue context dropped, for an
            // output that looks corrupted (loop, leaked instructions, empty
            // or runaway text). A second bad answer is rejected: never
            // cached, published or saved as a translation.
            val attempt = com.gamelingo.mobile.core.quality.BoundedRetry.run(
                first = { translateOnce(baseRequest, settings.requestTimeoutSec, arabicMode, request.text, forceLocal) },
                retry = {
                    translateOnce(
                        baseRequest.copy(contextLines = emptyList(), contextPairs = emptyList()),
                        settings.requestTimeoutSec, arabicMode, request.text, forceLocal,
                    )
                },
                isCorrupt = { com.gamelingo.mobile.core.quality.TranslationQualityGate.isCorrupt(it.second) },
            )
            // A rejected output may still be rescued by the line's one known
            // reference rendering (local, deterministic); otherwise it fails.
            val rescue = if (attempt.accepted) null else {
                understandingHolder.get().exactLineRendering(request.text, arabicMode)
                    ?: run {
                        com.gamelingo.mobile.core.diagnostics.PipelineTrace.record(
                            com.gamelingo.mobile.core.diagnostics.PipelineTrace.Event(
                                System.currentTimeMillis(), request.subtitleId, "rejected",
                                attempt.value.first.engineId, request.text.length,
                                attempt.value.first.translatedText.length,
                                attempt.value.second.issues.map { it.name }, attempt.retried,
                                false, (System.nanoTime() - engineStartNanos) / NANOS_PER_MS,
                                queueWaitMillis = queueWaitMs,
                                totalMillis = (System.currentTimeMillis() - request.capturedAtMillis)
                                    .coerceAtLeast(0L),
                            ),
                        )
                        rememberLostReason(
                            queued,
                            com.gamelingo.mobile.core.diagnostics.LostLineReason.QUALITY_REJECTED,
                        )
                        throw RejectedOutputException()
                    }
            }
            val result = if (rescue != null) {
                attempt.value.first.copy(translatedText = rescue, engineId = "${attempt.value.first.engineId}+idiom")
            } else {
                attempt.value.first
            }
            val inspection = if (rescue != null) {
                com.gamelingo.mobile.core.quality.TranslationQualityGate.Inspection(rescue, emptyList(), false)
            } else {
                attempt.value.second
            }
            // A flagged output for a line that is, as a whole, one known
            // expression ("This is us.") is replaced by that expression's
            // reference rendering: local, deterministic, no second engine call.
            val knownRendering = if (inspection.issues.any { it in REPLACEABLE_ISSUES }) {
                understandingHolder.get().exactLineRendering(request.text, arabicMode)
            } else {
                null
            }
            val finalResult = when {
                knownRendering != null -> result.copy(
                    translatedText = knownRendering,
                    engineId = "${result.engineId}+idiom",
                )
                inspection.corrected -> result.copy(
                    translatedText = inspection.text,
                    engineId = "${result.engineId}+qc",
                )
                else -> result
            }
            PipelineTiming.mark(
                "engine",
                (System.nanoTime() - engineStartNanos) / NANOS_PER_MS,
                finalResult.engineId,
            )
            PipelineTiming.endToEnd("translated", request.capturedAtMillis)
            com.gamelingo.mobile.core.diagnostics.PipelineTrace.record(
                com.gamelingo.mobile.core.diagnostics.PipelineTrace.Event(
                    System.currentTimeMillis(), request.subtitleId,
                    if (rescue != null) "rescued" else "accepted",
                    finalResult.engineId, request.text.length, finalResult.translatedText.length,
                    inspection.issues.map { it.name }, attempt.retried, false,
                    (System.nanoTime() - engineStartNanos) / NANOS_PER_MS,
                    queueWaitMillis = queueWaitMs,
                    totalMillis = (System.currentTimeMillis() - request.capturedAtMillis)
                        .coerceAtLeast(0L),
                ),
            )
            if (settings.cacheEnabled) {
                cache.put(
                    request.text,
                    // A fallback answer is stored under the engine that
                    // PRODUCED it, never under the planned primary: serving
                    // a local fallback as the online answer would pin it
                    // forever and never retry online after the cooldown.
                    cacheContextForResult(cacheContext, finalResult.engineId),
                    CachedTranslation(
                        translatedText = finalResult.translatedText,
                        engineId = finalResult.engineId,
                    ),
                )
            }
            // Mode-change guard: if the user switched Arabic style while
            // this line was in flight, its old-mode result must not appear
            // over the new mode. The cache entry is still stored (keyed by
            // mode, so it only ever serves the mode it belongs to).
            if (isPublishableNow(generation, arabicMode)) {
                publish(
                    request.text, finalResult, request.capturedAtMillis,
                    request.subtitleId, generation,
                )
                contextMemory.add(request.text, request.capturedAtMillis, sourceOf(request.subtitleId), finalResult.translatedText, request.subtitleId, arabicMode.name)
                com.gamelingo.mobile.core.context.SuggestionPool.record(request.text)
                publishEngineNotice(settings.aiMode, finalResult.engineId)
            }
            return ProcessorOutcome(
                engineId = finalResult.engineId,
                usedLocalFallback = isLocalFallback(settings.aiMode, finalResult.engineId),
            )
        } catch (timeout: TimeoutCancellationException) {
            // The provider hit the user's timeout: a visible failure. The
            // worker classifies the state; checked before CancellationException.
            rememberLostReason(
                queued,
                com.gamelingo.mobile.core.diagnostics.LostLineReason.ENGINE_ERROR,
            )
            if (!isStale(generation)) TranslationSessionBus.onTranslationFailed(
                request.text, request.subtitleId, generation,
            )
            throw timeout
        } catch (cancelled: CancellationException) {
            // Session stop or worker recovery: never misreport as a failure.
            throw cancelled
        } catch (error: Exception) {
            // The user sees the line failed; the worker sees the typed error
            // and moves to the next queued line.
            when (error) {
                is OnlineNotConfiguredException ->
                    TranslationSessionBus.onNotice(SessionNotice.ONLINE_NOT_CONFIGURED)
                else -> Unit
            }
            // Remember the specific reason; applied only if finally lost
            // (a quota line parks and may still succeed). Quality was
            // already remembered at its throw point.
            if (error !is RejectedOutputException) {
                rememberLostReason(queued, lostReasonFor(error))
            }
            if (!isStale(generation)) TranslationSessionBus.onTranslationFailed(
                request.text, request.subtitleId, generation,
            )
            throw error
        }
    }

    private class Prepared(
        val queued: QueuedRequest,
        val request: QueuedRequest,
        val generation: Long,
        val contextLines: List<String>,
        val contextPairs: List<DialogueContextLine>,
        val cacheContext: CacheContext,
    )

    /**
     * Translates several waiting lines with ONE provider request.
     *
     * Rules that keep sentences safe:
     * - cached lines are answered from the cache first, in order;
     * - the answer must be exactly one non-blank translation per line, else none of it is used and
     *   every line goes through the normal one-line path;
     * - each translation still passes the quality gate; only actual corruption is redone on its own,
     *   advisory findings and local corrections are accepted without another request;
     * - a line the provider's rate limit deferred is handed back (never dropped here);
     * - in AUTO any other online failure falls back to the on-device engine per line instead of
     *   losing the batch; in ONLINE it is a visible failure, counted as lost.
     * A late translation is saved to the history even when the line has left the screen.
     */
    private suspend fun processBatch(batch: List<QueuedRequest>): BatchResult {
        val settings = settingsRepository.settings.first().withActiveProfile()
        val arabicMode = settings.arabicTranslationMode
        if (lastContextMode != null && lastContextMode != arabicMode) contextMemory.clear()
        lastContextMode = arabicMode
        val plannedEngine = hybridEngine.plannedEngineId()
        val pending = ArrayList<Prepared>()
        var lastOutcome: ProcessorOutcome? = null
        for (queued in batch) {
            val cleaned = com.gamelingo.mobile.core.text.OcrPreprocessor.clean(queued.text).text
            val request = if (cleaned.isNotBlank() && cleaned != queued.text) queued.copy(text = cleaned) else queued
            val generation = if (request.generation != TranslationSessionBus.NO_ID) {
                request.generation
            } else {
                TranslationSessionBus.currentGeneration()
            }
            if (isStale(generation)) {
                recordLostLine(
                    com.gamelingo.mobile.core.diagnostics.LostLineReason.SUPERSEDED, queued,
                )
                continue
            }
            val contextEntries = contextMemory.selectEntries(request.text, settings.contextLines, MAX_CONTEXT_CHARS, sourceOf(request.subtitleId))
            val contextLines = contextEntries.map { it.original }
            val cacheContext = cacheContextFor(settings, arabicMode, plannedEngine, contextLines)
            val hit = if (settings.cacheEnabled) cache.get(request.text, cacheContext) else null
            if (hit != null) {
                if (isPublishableNow(generation, arabicMode)) {
                    publish(
                        original = request.text,
                        result = TranslationResult(hit.translatedText, hit.engineId, fromCache = true),
                        capturedAtMillis = request.capturedAtMillis,
                        subtitleId = request.subtitleId,
                        generation = generation,
                    )
                    contextMemory.add(request.text, request.capturedAtMillis, sourceOf(request.subtitleId), hit.translatedText, request.subtitleId, arabicMode.name)
                }
                lastOutcome = ProcessorOutcome(hit.engineId, isLocalFallback(settings.aiMode, hit.engineId))
            } else {
                pending.add(Prepared(queued, request, generation, contextLines, contextPairsOf(contextEntries), cacheContext))
            }
        }
        if (pending.isEmpty()) return BatchResult(lastOutcome ?: ProcessorOutcome("skipped-stale", false))
        lastKnownTimeoutMs = settings.requestTimeoutSec * MILLIS_PER_SECOND

        val retry = ArrayList<QueuedRequest>()
        val lost = ArrayList<QueuedRequest>()
        var firstError: Exception? = null

        /**
         * One line through the normal path; classifies its failure for the
         * batch result. [forceLocal] is the AUTO batch fallback: the line is
         * answered on-device and Gemini is NOT re-asked for it.
         */
        suspend fun single(item: Prepared, forceLocal: Boolean = false) {
            try {
                lastOutcome = processRequest(item.queued, includeOffscreen = true, forceLocal = forceLocal)
            } catch (timeout: TimeoutCancellationException) {
                lost.add(item.queued)
                if (firstError == null) firstError = timeout
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is QuotaExceededException && !forceLocal) retry.add(item.queued)
                else lost.add(item.queued)
                if (firstError == null || error is QuotaExceededException) firstError = error
            }
        }

        /** AUTO after an online batch failure: every line still gets a local answer. */
        suspend fun fallbackLocal(error: Exception): BatchResult {
            pending.forEach { single(it, forceLocal = true) }
            // Every line answered locally: that is a local-fallback success,
            // not a network error state. Only real losses report an error.
            val reported = if (lost.isEmpty() && retry.isEmpty()) null else firstError ?: error
            return BatchResult(lastOutcome, retry, lost.toList(), reported)
        }

        // Quota cooldown already active and these lines would go online:
        // they wait for the provider (parked by the worker) instead of
        // being answered locally or refused one by one. Cache hits above
        // already passed; LOCAL/offline lines never reach this branch.
        val gateWaitMs = OnlineRequestGate.shared.remainingMs()
        if (gateWaitMs > 0L && !RetryAfter.isIndefinite(gateWaitMs) &&
            hybridEngine.willUseOnline(settings, ignoreCooldown = true)
        ) {
            return BatchResult(
                lastOutcome,
                pending.map { it.queued },
                emptyList(),
                QuotaExceededException(
                    "online requests paused after a rate limit",
                    retryAfterMs = gateWaitMs,
                    fromCooldown = true,
                ),
            )
        }

        if (pending.size == 1) {
            single(pending.first())
            return BatchResult(lastOutcome, retry, lost.toList(), firstError)
        }

        val requests = pending.map { item ->
            TranslationRequest(
                text = item.request.text,
                contextLines = item.contextLines,
                contextPairs = item.contextPairs,
                characterNames = mergeCharacterNames(
                    settings.profileCharacterNames,
                    SpeakerNameExtractor.forRequest(item.contextLines, item.request.text),
                ),
                glossary = mergedGlossary(item.request.text, arabicMode, settings),
                arabicMode = arabicMode,
                understandingHints = understandingHolder.get().promptHints(item.request.text, arabicMode),
            )
        }
        val batchStartNanos = System.nanoTime()
        val answers: List<String?>? = try {
            withTimeout(settings.requestTimeoutSec * BATCH_TIMEOUT_FACTOR_MS) { hybridEngine.translateBatch(requests) }
        } catch (timeout: TimeoutCancellationException) {
            // A hanging provider must not lose the whole batch in AUTO:
            // cool the online engine down and answer on-device.
            if (settings.aiMode == AiMode.AUTO) {
                hybridEngine.noteOnlineTimeout()
                return fallbackLocal(timeout)
            }
            pending.forEach {
                failVisibly(it)
                rememberLostReason(
                    it.queued,
                    com.gamelingo.mobile.core.diagnostics.LostLineReason.ENGINE_ERROR,
                )
            }
            return BatchResult(lastOutcome, emptyList(), pending.map { it.queued }, timeout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (misaligned: BatchMisalignedException) {
            null
        } catch (error: Exception) {
            when {
                // Quota is the one failure that waits: the lines park until
                // the provider's time and go out together again.
                error is QuotaExceededException ->
                    return BatchResult(lastOutcome, pending.map { it.queued }, emptyList(), error)
                // AUTO: network/timeout/5xx/refusal/truncation/400/auth all
                // degrade to the on-device engine instead of losing every
                // queued line. The hybrid engine already cooled the online
                // path down where that is warranted, and the fallback is
                // forced local, so Gemini is not re-asked immediately.
                settings.aiMode == AiMode.AUTO -> return fallbackLocal(error)
                else -> {
                    pending.forEach {
                        failVisibly(it)
                        rememberLostReason(it.queued, lostReasonFor(error))
                    }
                    if (error is OnlineNotConfiguredException) {
                        TranslationSessionBus.onNotice(SessionNotice.ONLINE_NOT_CONFIGURED)
                    }
                    return BatchResult(lastOutcome, emptyList(), pending.map { it.queued }, error)
                }
            }
        }
        if (answers == null) {
            // No batch path (local mode, offline, active cooldown) or a
            // misaligned answer: one line at a time through the normal path.
            pending.forEach { single(it) }
            return BatchResult(lastOutcome, retry, lost.toList(), firstError)
        }
        for ((index, item) in pending.withIndex()) {
            val translated = answers.getOrNull(index)
            if (translated.isNullOrBlank()) {
                // Missing, duplicate, mislabeled or echo-mismatched entry: this line alone, never a guess.
                single(item)
                continue
            }
            val inspection = com.gamelingo.mobile.core.quality.TranslationQualityGate
                .inspect(item.request.text, translated, arabicMode)
            if (com.gamelingo.mobile.core.quality.TranslationQualityGate.isCorrupt(inspection)) {
                // Actual corruption (loop, leaked instructions, empty,
                // runaway/foreign text): redo this line on its own.
                single(item)
                continue
            }
            // Advisory findings (a lost number or negation, register leak)
            // and the gate's own local correction do NOT cost another
            // online request: accept the answer, corrected where the gate
            // could fix it, with a known whole-line rendering swapped in
            // locally exactly like the single-line path.
            val knownRendering = if (inspection.issues.any { it in REPLACEABLE_ISSUES }) {
                understandingHolder.get().exactLineRendering(item.request.text, arabicMode)
            } else {
                null
            }
            val result = when {
                knownRendering != null -> TranslationResult(
                    knownRendering, "${GeminiTranslationEngine.ENGINE_ID}+idiom",
                )
                inspection.corrected -> TranslationResult(
                    inspection.text, "${GeminiTranslationEngine.ENGINE_ID}+qc",
                )
                else -> TranslationResult(translated, GeminiTranslationEngine.ENGINE_ID)
            }
            // Batch lines were invisible in the latency trace; record them
            // with the batch's engine time and each line's own queue wait.
            com.gamelingo.mobile.core.diagnostics.PipelineTrace.record(
                com.gamelingo.mobile.core.diagnostics.PipelineTrace.Event(
                    System.currentTimeMillis(), item.request.subtitleId, "accepted",
                    result.engineId, item.request.text.length, result.translatedText.length,
                    inspection.issues.map { it.name }, false, false,
                    (System.nanoTime() - batchStartNanos) / NANOS_PER_MS,
                    queueWaitMillis = (System.currentTimeMillis() - item.queued.enqueuedAtMillis)
                        .coerceAtLeast(0L),
                    totalMillis = (System.currentTimeMillis() - item.request.capturedAtMillis)
                        .coerceAtLeast(0L),
                    batchSize = pending.size,
                ),
            )
            if (settings.cacheEnabled) {
                cache.put(
                    item.request.text,
                    cacheContextForResult(item.cacheContext, result.engineId),
                    CachedTranslation(result.translatedText, result.engineId),
                )
            }
            if (isPublishableNow(item.generation, arabicMode)) {
                publish(item.request.text, result, item.request.capturedAtMillis, item.request.subtitleId, item.generation)
                contextMemory.add(item.request.text, item.request.capturedAtMillis, sourceOf(item.request.subtitleId), result.translatedText, item.request.subtitleId, arabicMode.name)
                com.gamelingo.mobile.core.context.SuggestionPool.record(item.request.text)
                publishEngineNotice(settings.aiMode, result.engineId)
            }
            lastOutcome = ProcessorOutcome(result.engineId, false)
        }
        return BatchResult(lastOutcome, retry, lost.toList(), firstError)
    }

    /**
     * A captured line that ended without a translation keeps its ORIGINAL in the history, with the
     * reason as status. Runs outside the session scope so a session stop cannot cancel the save.
     */
    /**
     * Most specific failure reason seen for a line that may still be
     * retried (quota parking, batch fallback). Recording it in the ledger
     * at throw time would pre-decide a line that later succeeds; instead
     * it is applied only if the line is finally lost in [keepOriginal].
     * Bounded; keyed by appearance.
     */
    private val pendingLostReasons =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<Long, com.gamelingo.mobile.core.diagnostics.LostLineReason>() {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<Long, com.gamelingo.mobile.core.diagnostics.LostLineReason>,
                ): Boolean = size > 256
            },
        )

    private fun rememberLostReason(
        queued: QueuedRequest,
        reason: com.gamelingo.mobile.core.diagnostics.LostLineReason,
    ) {
        if (queued.subtitleId != TranslationSessionBus.NO_ID) {
            pendingLostReasons[queued.subtitleId * 1_000_003L + queued.capturedAtMillis] = reason
        }
    }

    private fun recordLostLine(
        reason: com.gamelingo.mobile.core.diagnostics.LostLineReason,
        queued: QueuedRequest,
    ) {
        com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.recordLost(
            reason = reason,
            subtitleId = queued.subtitleId,
            capturedAtMillis = queued.capturedAtMillis,
            enqueuedAtMillis = queued.enqueuedAtMillis,
            sourceChars = queued.text.length,
        )
    }

    private fun keepOriginal(queued: QueuedRequest, reason: String) {
        // Every worker-lost line lands here with its reason: the single
        // recording point for queue/overflow/expiry/stop losses. A more
        // specific reason remembered at throw time (quality, quota,
        // offline) wins over the worker's generic "failed".
        val specific = pendingLostReasons.remove(
            queued.subtitleId * 1_000_003L + queued.capturedAtMillis,
        )
        com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.recordLost(
            reason = specific
                ?: com.gamelingo.mobile.core.diagnostics.LostLineReason.fromWorkerReason(reason),
            subtitleId = queued.subtitleId,
            capturedAtMillis = queued.capturedAtMillis,
            enqueuedAtMillis = queued.enqueuedAtMillis,
            sourceChars = queued.text.length,
        )
        historyScope.launch {
            runCatching {
                historyRecorder.recordUntranslated(
                    queued.subtitleId, TranslationSessionBus.NO_ID, queued.text, reason, queued.capturedAtMillis,
                )
            }
        }
    }

    private fun failVisibly(item: Prepared) {
        if (!isStale(item.generation)) {
            TranslationSessionBus.onTranslationFailed(item.request.text, item.request.subtitleId, item.generation)
        }
    }

    /**
     * True when this line would really call the online engine: not LOCAL,
     * not AUTO answering on-device (local model, no key/consent, offline,
     * cooling down) and not already in the cache. The worker waits for the
     * provider only for such lines.
     */
    private suspend fun goesOnline(queued: QueuedRequest): Boolean {
        val settings = settingsRepository.settings.first().withActiveProfile()
        if (!hybridEngine.willUseOnline(settings)) return false
        if (!settings.cacheEnabled) return true
        val cleaned = com.gamelingo.mobile.core.text.OcrPreprocessor.clean(queued.text).text
        val text = if (cleaned.isNotBlank()) cleaned else queued.text
        val contextLines = contextMemory.select(
            text, settings.contextLines, MAX_CONTEXT_CHARS, sourceOf(queued.subtitleId),
        )
        val context = cacheContextFor(
            settings, settings.arabicTranslationMode,
            hybridEngine.plannedEngineId(), contextLines,
        )
        return cache.get(text, context) == null
    }

    /**
     * The context a result may be cached under: its own engine's. When the
     * answering engine differs from the planned one (an AUTO fallback), the
     * entry lives under the fallback engine, so the next request under the
     * primary plan misses and retries online once the cooldown is over.
     */
    private fun cacheContextForResult(context: CacheContext, engineId: String): CacheContext {
        val base = baseEngineId(engineId)
        if (base == context.plannedEngineId) return context
        return context.copy(
            plannedEngineId = base,
            modelVersion = installedVersionFor(base),
            // A local fallback answer was produced under the local prompt,
            // not the online one it was planned under.
            promptVersion = promptVersionForEngine(base, context.arabicMode),
        )
    }

    private fun cacheContextFor(
        settings: com.gamelingo.mobile.data.settings.AppSettings,
        arabicMode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
        plannedEngine: String,
        contextLines: List<String>,
    ) = CacheContext(
        aiMode = settings.aiMode,
        plannedEngineId = plannedEngine,
        arabicMode = arabicMode,
        promptVersion = promptVersionForEngine(plannedEngine, arabicMode),
        promptModulesVersion = PromptComposer.MODULES_VERSION,
        contextSignature = CacheContext.signatureOf(contextLines),
        modelVersion = installedVersionFor(plannedEngine),
        dictionaryVersion = dictionaryHolder.get().version,
        understandingVersion = understandingHolder.get().version,
        glossarySignature = CacheContext.glossarySignatureOf(
            settings.userGlossaryTerms.map { it.en to it.ar },
        ),
    )

    /** One engine call under the user's timeout, plus the quality inspection of its output. */
    private suspend fun translateOnce(
        request: TranslationRequest,
        timeoutSec: Int,
        mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
        sourceText: String,
        forceLocal: Boolean = false,
    ): Pair<TranslationResult, com.gamelingo.mobile.core.quality.TranslationQualityGate.Inspection> {
        val result = withTimeout(timeoutSec * MILLIS_PER_SECOND) {
            if (forceLocal) hybridEngine.translateLocalOnly(request)
            else hybridEngine.translate(request)
        }
        val inspection = com.gamelingo.mobile.core.quality.TranslationQualityGate
            .inspect(sourceText, result.translatedText, mode)
        return result to inspection
    }

    /**
     * True when the session that queued this request is no longer the
     * running one: its results and failures must not reach the overlay or
     * the failure banner of the new session.
     */
    private fun isStale(generation: Long): Boolean =
        TranslationSessionBus.state.value != SessionState.RUNNING ||
            TranslationSessionBus.currentGeneration() != generation

    /** Live form of the pure gate [isPublishable]: session and mode still current. */
    private suspend fun isPublishableNow(
        generation: Long,
        mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
    ): Boolean = isPublishable(
        sessionRunning = TranslationSessionBus.state.value == SessionState.RUNNING,
        capturedGeneration = generation,
        currentGeneration = TranslationSessionBus.currentGeneration(),
        requestMode = mode,
        // A fresh settings read is cheap (DataStore caches its state) and
        // needs no extra observer.
        currentMode = settingsRepository.settings.first().withActiveProfile().arabicTranslationMode,
    )

    /** Installed version of the model backing [plannedEngine], or 0 for engines without one. */
    private fun installedVersionFor(plannedEngine: String): Int = when (plannedEngine) {
        com.gamelingo.mobile.translate.local.LocalAiTranslationEngine.ENGINE_ID ->
            modelManager.installedVersion(com.gamelingo.mobile.translate.local.LocalModelManager.MODEL_MARIAN) ?: 0
        com.gamelingo.mobile.translate.local.TranslateGemmaEngine.ENGINE_ID ->
            modelManager.installedVersion(com.gamelingo.mobile.translate.local.LocalModelManager.MODEL_TRANSLATEGEMMA) ?: 0
        else -> 0
    }

    private fun isLocalFallback(mode: AiMode, actualEngineId: String): Boolean =
        mode != AiMode.LOCAL && baseEngineId(actualEngineId) == MlKitTranslationEngine.ENGINE_ID

    /** Tell the user when the engine that answered is not the one they picked. */
    private fun publishEngineNotice(mode: AiMode, actualEngineId: String) {
        if (isLocalFallback(mode, actualEngineId)) {
            TranslationSessionBus.onNotice(SessionNotice.FELL_BACK_TO_LOCAL)
        }
    }

    private suspend fun publish(
        original: String,
        result: TranslationResult,
        capturedAtMillis: Long,
        subtitleId: Long = TranslationSessionBus.NO_ID,
        generation: Long = TranslationSessionBus.NO_ID,
    ) {
        val shown = TranslationSessionBus.onTranslated(
            original = original,
            translated = result.translatedText,
            engineId = result.engineId,
            fromCache = result.fromCache,
            capturedAtMillis = capturedAtMillis,
            subtitleId = subtitleId,
            generation = generation,
        )
        // Diagnostics: a translation that never reached the screen counts
        // as superseded, so the lost-line rate matches what the user saw.
        if (shown) {
            com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics
                .recordShown(subtitleId, capturedAtMillis)
        } else {
            com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.recordLost(
                reason = com.gamelingo.mobile.core.diagnostics.LostLineReason.SUPERSEDED,
                subtitleId = subtitleId,
                capturedAtMillis = capturedAtMillis,
                sourceChars = original.length,
            )
        }
        // History is best-effort: a Room failure must never crash the app or
        // swallow a translation the user is waiting for.
        runCatching {
            historyRecorder.record(
                subtitleId,
                TranslationSessionBus.NO_ID,
                TranslationHistoryEntity(
                    sourceText = original,
                    translatedText = result.translatedText,
                    engine = result.engineId,
                    wasCached = result.fromCache,
                    createdAt = capturedAtMillis,
                ),
            )
        }
    }

    /**
     * Bundled dictionary terms found in this line, overlaid with the user's
     * own pinned terms: a user term WINS over the bundled rendering of the
     * same source term, because a name the user pinned is a promise.
     */
    private fun mergedGlossary(
        text: String,
        mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
        settings: com.gamelingo.mobile.data.settings.AppSettings,
    ): Map<String, String> {
        val bundled = dictionaryHolder.get().glossaryTerms(text, mode)
        if (settings.userGlossaryTerms.isEmpty()) return bundled
        val dictionary = dictionaryHolder.get()
        val normalized = com.gamelingo.mobile.translate.local.EgyptianDictionary
            .normalizeEn(text)
        val merged = LinkedHashMap(bundled)
        for (term in settings.userGlossaryTerms) {
            val key = term.en.trim()
            if (key.isEmpty()) continue
            // A pinned common word ("And"/"You"/"This" from a stray
            // suggestion) would corrupt every prompt; never a term.
            if (com.gamelingo.mobile.translate.local.LocalTerminologyEnforcer.isCommonWord(key)) continue
            if (dictionary.containsEnPhrase(
                    normalized,
                    com.gamelingo.mobile.translate.local.EgyptianDictionary.normalizeEn(key),
                )
            ) {
                merged[key] = term.ar.trim()
            }
        }
        return merged
    }

    internal companion object {
        const val MAX_CONTEXT_LINES = 20

        /** Most lines kept waiting while the provider's wait is active; beyond this the oldest is dropped and counted. */
        const val BACKLOG_CAPACITY = 40

        /** A waiting line older than this is dropped and counted (visible in the diagnostics). */
        const val BACKLOG_MAX_AGE_MS = 180_000L

        /** Window of the "requests in the last minute" figure. */
        const val RECENT_WINDOW_MS = 60_000L

        /** A batch gets this much more time than one line (milliseconds per configured timeout second). */
        const val BATCH_TIMEOUT_FACTOR_MS = 1_500L

        /** Character budget for the context sent with one line: keeps the local model fast. */
        const val MAX_CONTEXT_CHARS = 400

        /** Gate findings that justify swapping in a known whole-line rendering. */
        val REPLACEABLE_ISSUES = setOf(
            com.gamelingo.mobile.core.quality.TranslationQualityGate.Issue.PRONOUN_US_MISREAD,
            com.gamelingo.mobile.core.quality.TranslationQualityGate.Issue.NEGATION_LOST,
            com.gamelingo.mobile.core.quality.TranslationQualityGate.Issue.UNTRANSLATED,
            com.gamelingo.mobile.core.quality.TranslationQualityGate.Issue.REGISTER_LEAK,
        )
        const val MILLIS_PER_SECOND = 1_000L
        const val NANOS_PER_MS = 1_000_000L

        /**
         * Pure publish gate, unit-tested: an in-flight result appears only
         * when the session that queued it is still current AND the Arabic
         * style it was built for is still the user's choice. A mode switch
         * mid-flight drops the old-mode result here instead of showing it
         * over the new mode.
         */
        /** Diagnostics reason for an engine failure; unit-tested. */
        internal fun lostReasonFor(
            error: Exception,
        ): com.gamelingo.mobile.core.diagnostics.LostLineReason = when {
            error is QuotaExceededException ->
                com.gamelingo.mobile.core.diagnostics.LostLineReason.QUOTA
            error is OnlineNotConfiguredException ->
                com.gamelingo.mobile.core.diagnostics.LostLineReason.OFFLINE_NO_LOCAL
            error is java.io.IOException &&
                error.message?.contains("no network", ignoreCase = true) == true ->
                com.gamelingo.mobile.core.diagnostics.LostLineReason.OFFLINE_NO_LOCAL
            error is RejectedOutputException ->
                com.gamelingo.mobile.core.diagnostics.LostLineReason.QUALITY_REJECTED
            else -> com.gamelingo.mobile.core.diagnostics.LostLineReason.ENGINE_ERROR
        }

        internal fun isPublishable(
            sessionRunning: Boolean,
            capturedGeneration: Long,
            currentGeneration: Long,
            requestMode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
            currentMode: com.gamelingo.mobile.data.settings.ArabicTranslationMode,
        ): Boolean =
            sessionRunning &&
                capturedGeneration == currentGeneration &&
                requestMode == currentMode
    }
}
