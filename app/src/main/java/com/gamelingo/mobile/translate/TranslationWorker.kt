package com.gamelingo.mobile.translate

import android.util.Log
import com.gamelingo.mobile.core.session.RequestState
import com.gamelingo.mobile.core.session.TranslationSessionBus
import com.gamelingo.mobile.core.session.WorkerStatus
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel

/** One subtitle line waiting for or undergoing translation. */
data class QueuedRequest(
    val id: Long,
    val text: String,
    val capturedAtMillis: Long,
    val enqueuedAtMillis: Long,
    /** The subtitle appearance this request was made for (0 = untracked). */
    val subtitleId: Long = 0L,
    /** The session generation it was captured in (0 = untracked). */
    val generation: Long = 0L,
    /** How many times this line was sent back to the queue after a provider rate limit. */
    val attempts: Int = 0,
)

/** What a batch processor reports back to the worker. It never throws for a single bad line. */
data class BatchResult(
    val outcome: ProcessorOutcome?,
    /** Lines the provider's rate limit deferred, oldest first: the worker queues them again. */
    val retry: List<QueuedRequest> = emptyList(),
    /** Lines that ended without a translation (already shown as a visible failure). */
    val lost: List<QueuedRequest> = emptyList(),
    /** The failure that decided the worker state, or null when everything was translated. */
    val error: Exception? = null,
)

/** What the per-request processor reports back to the worker. */
data class ProcessorOutcome(
    val engineId: String,
    val usedLocalFallback: Boolean,
)

/**
 * The persistent translation worker: one bounded queue, exactly one consumer
 * coroutine, explicit per-request states, and a watchdog that recovers a
 * stalled pipeline without touching capture, OCR or the overlay.
 *
 * Design rules (from the persistent-pipeline brief):
 * - A failed request never stops the loop: the failure is classified into a
 *   [RequestState], reported, and the next queued line is processed.
 * - The queue is a mutex-guarded deque bounded at [queueCapacity]; when
 *   full, the OLDEST line is dropped so a stale subtitle never blocks a
 *   fresh one, and identical lines inside [dedupWindowMs] are enqueued
 *   once. A plain deque plus a short poll interval is used instead of a
 *   Channel on purpose: a channel handoff cancelled mid-resume can lose
 *   the element and strand the pipeline, which is exactly the failure
 *   class this worker exists to survive.
 * - The watchdog notices "queue non-empty but no progress" and restarts
 *   the consumer exactly once per stall; it never spawns a second
 *   consumer, and a request stuck in the processor is dropped (logged)
 *   rather than re-run, so a poison line cannot loop the recovery.
 * - No API keys or full texts are logged: Request ID, lengths, states and
 *   millisecond timings only.
 */
class TranslationWorker(
    private val processor: suspend (QueuedRequest) -> ProcessorOutcome,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val dedupWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
    private val watchdogIntervalMs: Long = DEFAULT_WATCHDOG_INTERVAL_MS,
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
    private val maxQueueAgeMs: Long = DEFAULT_MAX_QUEUE_AGE_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String) -> Unit = { Log.d(TAG, it) },
    // Tests drive virtual time: an infinite watchdog loop under a test
    // scheduler never lets the scheduler idle, so they disable it.
    private val enableWatchdog: Boolean = true,
    /** Milliseconds until the online gate lets requests through again (0 = open). */
    private val cooldownRemainingMs: () -> Long = { 0L },
    /** True while a queued line still belongs on screen (same session, subtitle still shown). */
    private val isRelevant: (QueuedRequest) -> Boolean = { true },
    private val maxAutoResumes: Int = DEFAULT_MAX_AUTO_RESUMES,
    /**
     * Translates several waiting lines in one provider request (null = one line per request).
     * Only called with two or more lines.
     */
    private val batchProcessor: (suspend (List<QueuedRequest>) -> BatchResult)? = null,
    /** Real network attempts to the provider in the last minute (retries included). */
    private val recentOnlineRequests: () -> Int = { 0 },
    /** Above this many requests per minute, lines are gathered for [coalesceWindowMs] before each send. */
    private val softRequestsPerMinute: Int = DEFAULT_SOFT_REQUESTS_PER_MINUTE,
    private val coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
    /**
     * Hard budget: at or above this many real requests in the last minute nothing is sent; lines keep
     * queueing (bounded) and go out together as soon as the minute has room. Delay only, nothing skipped.
     */
    private val hardRequestsPerMinute: Int = OnlineRequestGate.DEFAULT_MAX_REQUESTS_PER_MINUTE,
    private val maxBatchLines: Int = BatchFormat.MAX_LINES,
    private val maxBatchChars: Int = BatchFormat.MAX_CHARS,
    /**
     * A line that ends without a translation: its ORIGINAL goes to the history with this reason
     * (overflow, expired, failed, retries, stopped), so no captured sentence is silently discarded.
     */
    private val onLost: (QueuedRequest, String) -> Unit = { _, _ -> },
) {
    @Volatile private var inFlight: List<QueuedRequest> = emptyList()


    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // A plain lock-guarded deque holds the data; the conflated channel is
    // only a wakeup signal and carries nothing, so a cancelled receive can
    // never lose a request. This is deliberately NOT a data channel: a
    // channel handoff cancelled mid-resume can lose the element and strand
    // the pipeline - exactly the failure this worker exists to survive.
    private val queueLock = Any()
    private val queue = ArrayDeque<QueuedRequest>()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    private val running = AtomicBoolean(false)
    private val recovering = AtomicBoolean(false)
    private val nextRequestId = AtomicLong(0)

    @Volatile
    private var workerJob: Job? = null

    @Volatile
    private var watchdogJob: Job? = null

    /** The request the consumer is currently translating, if any. */
    @Volatile
    private var activeRequest: QueuedRequest? = null

    @Volatile
    private var status = WorkerStatus()

    @Volatile
    private var lastProgressAtMillis: Long = -1

    /** The newest line that failed on a rate limit; re-sent once when the cooldown ends. */
    @Volatile
    private var resumeCandidate: QueuedRequest? = null

    @Volatile
    private var resumeJob: Job? = null
    private var batchesSent: Int = 0
    private var batchedLines: Int = 0
    private val autoResumes = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var lastEnqueuedText: String? = null
    private var lastEnqueuedSubtitleId: Long = 0L

    @Volatile
    private var lastEnqueuedAtMillis: Long = -1

    /** Starts the consumer and the watchdog. Idempotent: never two workers. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        lastProgressAtMillis = now()
        workerJob = scope.launch { consumeLoop() }
        if (enableWatchdog) {
            watchdogJob = scope.launch { watchdogLoop() }
        }
        log("worker started")
    }

    /**
     * Stops the consumer and watchdog and drains the queue. The session is
     * over: queued lines belong to it and must not leak into the next one.
     */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val inFlightAtStop = inFlight
        workerJob?.cancel()
        watchdogJob?.cancel()
        workerJob = null
        watchdogJob = null
        activeRequest = null
        // Stopping is deliberate: waiting and in-flight lines are kept in the history as untranslated
        // originals (no loss notice, the user stopped the session).
        val leftovers = ArrayList<QueuedRequest>(inFlightAtStop)
        inFlight = emptyList()
        synchronized(queueLock) { leftovers.addAll(queue); queue.clear() }
        leftovers.forEach { runCatching { onLost(it, REASON_STOPPED) } }
        lastEnqueuedText = null
        lastEnqueuedSubtitleId = 0L
        updateStatus(RequestState.IDLE, activeRequestId = null)
        log("worker stopped")
    }

    /**
     * Enqueues a freshly accepted OCR line. Identical text inside the dedup
     * window is skipped; a full queue drops its oldest line, never the new
     * one. Safe to call from any thread; never blocks the caller.
     */
    fun enqueue(
        text: String,
        capturedAtMillis: Long,
        subtitleId: Long = 0L,
        generation: Long = 0L,
    ) {
        if (!running.get()) return
        val at = now()
        // The same sentence appearing again is a NEW appearance (different
        // subtitleId) and must be translated; only a repeat of the same
        // appearance (or an untracked repeat) is a duplicate.
        val sameAppearance = subtitleId == 0L || subtitleId == lastEnqueuedSubtitleId
        if (sameAppearance && text == lastEnqueuedText && at - lastEnqueuedAtMillis < dedupWindowMs) {
            return
        }
        val request = QueuedRequest(
            id = nextRequestId.incrementAndGet(),
            text = text,
            capturedAtMillis = capturedAtMillis,
            enqueuedAtMillis = at,
            subtitleId = subtitleId,
            generation = generation,
        )
        synchronized(queueLock) {
            while (queue.size >= queueCapacity) {
                // Full: the oldest queued line is the most stale one.
                // Drop it so the fresh subtitle gets in. Never silent: counted
                // in the diagnostics and announced once as a notice.
                val dropped = queue.pollFirst()
                log("queue full: dropped #${dropped?.id}, enqueued #${request.id}")
                if (dropped != null) markLost(listOf(dropped), REASON_OVERFLOW)
            }
            queue.addLast(request)
        }
        wakeup.trySend(Unit)
        log("enqueued #${request.id} len=${text.length} depth=${queueSize()}")
        lastEnqueuedText = text
        lastEnqueuedSubtitleId = subtitleId
        lastEnqueuedAtMillis = at
        updateStatus(RequestState.QUEUED, activeRequestId = activeRequest?.id)
    }

    fun currentStatus(): WorkerStatus = status

    private suspend fun consumeLoop() {
        try {
            while (currentCoroutineContext().isActive) {
                val request = synchronized(queueLock) { queue.pollFirst() }
                if (request != null && now() - request.capturedAtMillis > maxQueueAgeMs) {
                    // Max Queue Age: a line this old waited too long for the
                    // provider. It is counted and announced, never silent.
                    log("dropped #${request.id}: older than maxQueueAgeMs=$maxQueueAgeMs")
                    markLost(listOf(request), REASON_EXPIRED)
                    continue
                }
                if (request == null) {
                    // Wait for the next enqueue's wakeup. The deque is
                    // re-checked before every wait, so a lost or conflated
                    // wakeup can never strand a queued line.
                    wakeup.receive()
                    continue
                }
                val batching = batchProcessor != null
                if (batching) {
                    // While the provider's wait is active nothing is sent and
                    // nothing is dropped: lines keep queueing (bounded) and go
                    // out together once the wait has passed.
                    val coolMs = cooldownRemainingMs()
                    if (coolMs > 0L && !RetryAfter.isIndefinite(coolMs)) {
                        synchronized(queueLock) { queue.addFirst(request) }
                        lastProgressAtMillis = now()
                        updateStatus(
                            RequestState.RATE_LIMITED,
                            activeRequestId = null,
                            cooldownUntilMillis = now() + coolMs,
                        )
                        delay(minOf(coolMs, WAIT_SLICE_MS))
                        continue
                    }
                    // The wait is over (or there never was one): the state must not keep claiming a rate limit.
                    if (status.state == RequestState.RATE_LIMITED) {
                        updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L)
                    }
                    // Hard budget: stay under the provider's per-minute request limit instead of finding it
                    // with a rejection. The line goes back to the front and the queue keeps filling.
                    if (recentOnlineRequests() >= hardRequestsPerMinute) {
                        synchronized(queueLock) { queue.addFirst(request) }
                        lastProgressAtMillis = now()
                        delay(WAIT_SLICE_MS)
                        continue
                    }
                    // Close to the request budget: gather waiting lines for a moment so
                    // one request carries more of them (delay only, nothing skipped).
                    if (recentOnlineRequests() >= softRequestsPerMinute) {
                        delay(coalesceWindowMs)
                        lastProgressAtMillis = now()
                    }
                    val batch = takeBatch(request)
                    if (batch.size >= 2) {
                        runBatch(batch)
                        continue
                    }
                }
                activeRequest = request
                inFlight = listOf(request)
                lastProgressAtMillis = now()
                updateStatus(RequestState.TRANSLATING, activeRequestId = request.id)
                log(
                    "started #${request.id} waited=${now() - request.enqueuedAtMillis}ms " +
                        "depth=${queueSize()}",
                )
                val startedAt = now()
                try {
                    val outcome = processor(request)
                    lastProgressAtMillis = now()
                    val state = if (outcome.usedLocalFallback) {
                        RequestState.LOCAL_FALLBACK
                    } else {
                        RequestState.SUCCESS
                    }
                    log(
                        "finished #${request.id} state=$state engine=${outcome.engineId} " +
                            "took=${now() - startedAt}ms depth=${queueSize()}",
                    )
                    autoResumes.set(0)
                    updateStatus(state, activeRequestId = null, clearError = true)
                } catch (timeout: TimeoutCancellationException) {
                    // A timeout is a failed request, not a cancellation:
                    // classify it and keep the loop alive. Checked before
                    // CancellationException because it subclasses it.
                    lastProgressAtMillis = now()
                    log("failed #${request.id} state=TIMEOUT took=${now() - startedAt}ms")
                    updateStatus(
                        RequestState.TIMEOUT,
                        activeRequestId = null,
                        error = TranslationErrorCode.of(timeout),
                    )
                    markLost(listOf(request), REASON_FAILED)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastProgressAtMillis = now()
                    val state = classify(error)
                    val code = TranslationErrorCode.of(error)
                    // One failed request changes nothing about the loop: the
                    // next queued line is processed right after.
                    log(
                        "failed #${request.id} state=$state code=$code " +
                            "took=${now() - startedAt}ms depth=${queueSize()}",
                    )
                    val waitMs = (error as? QuotaExceededException)?.let {
                        maxOf(cooldownRemainingMs(), it.retryAfterMs ?: 0L)
                    } ?: 0L
                    if (error is QuotaExceededException && !error.fromCooldown) {
                        val hint = error.retryAfterMs?.takeIf { !RetryAfter.isIndefinite(it) }
                            ?.let { "/wait=${it / 1_000L}s" }.orEmpty()
                        status = status.copy(
                            lastProviderLimit = code + hint,
                            lastProviderLimitAtMillis = now(),
                        )
                    }
                    val ownBudget = (error as? QuotaExceededException)?.localBudget == true
                    if (ownBudget) {
                        // Our own per-minute pacing, not a provider limit: wait without a rate-limit state.
                        updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L, clearError = true)
                        requeueFront(listOf(request), countAttempt = false)
                        delay(minOf(maxOf(error.retryAfterMs ?: WAIT_SLICE_MS, 1L), WAIT_SLICE_MS))
                        continue
                    }
                    updateStatus(
                        state,
                        activeRequestId = null,
                        error = code,
                        cooldownUntilMillis = when {
                            waitMs <= 0L -> null
                            RetryAfter.isIndefinite(waitMs) -> Long.MAX_VALUE
                            else -> now() + waitMs
                        },
                    )
                    // An unrepresentable provider hint is a block that needs deliberate recovery:
                    // no automatic resume is scheduled for it.
                    if (error is QuotaExceededException && !RetryAfter.isIndefinite(waitMs)) {
                        if (batchProcessor != null) requeueFront(listOf(request)) else scheduleResume(request, waitMs)
                    } else {
                        markLost(listOf(request), REASON_FAILED)
                    }
                } finally {
                    activeRequest = null
                    inFlight = emptyList()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The loop itself broke (processor threw an Error, deque broken):
            // the watchdog sees no progress and recovers the worker.
            log("worker loop crashed: ${error.javaClass.simpleName}")
        }
    }

    /** The first line plus the lines already waiting, in order, within the batch limits. */
    private fun takeBatch(first: QueuedRequest): List<QueuedRequest> {
        val batch = ArrayList<QueuedRequest>()
        batch.add(first)
        var chars = first.text.length
        synchronized(queueLock) {
            while (batch.size < maxBatchLines) {
                val next = queue.peekFirst() ?: break
                if (chars + next.text.length > maxBatchChars) break
                queue.pollFirst()
                if (now() - next.capturedAtMillis > maxQueueAgeMs) {
                    markLost(listOf(next), REASON_EXPIRED)
                    continue
                }
                batch.add(next)
                chars += next.text.length
            }
        }
        return batch
    }

    private suspend fun runBatch(batch: List<QueuedRequest>) {
        val lead = batch.first()
        activeRequest = lead
        inFlight = batch
        lastProgressAtMillis = now()
        updateStatus(RequestState.TRANSLATING, activeRequestId = lead.id)
        log("started batch #${lead.id} size=${batch.size} depth=${queueSize()}")
        val startedAt = now()
        try {
            val result = batchProcessor!!(batch)
            lastProgressAtMillis = now()
            val error = result.error
            if (error == null) {
                val outcome = result.outcome
                val state = if (outcome?.usedLocalFallback == true) RequestState.LOCAL_FALLBACK else RequestState.SUCCESS
                batchesSent += 1
                batchedLines += batch.size
                log("finished batch #${lead.id} size=${batch.size} took=${now() - startedAt}ms depth=${queueSize()}")
                autoResumes.set(0)
                updateStatus(state, activeRequestId = null, clearError = true)
            } else {
                val state = classify(error)
                val code = TranslationErrorCode.of(error)
                log("failed batch #${lead.id} state=$state code=$code size=${batch.size} took=${now() - startedAt}ms")
                val waitMs = (error as? QuotaExceededException)?.let {
                    maxOf(cooldownRemainingMs(), it.retryAfterMs ?: 0L)
                } ?: 0L
                if (error is QuotaExceededException) recordRealLimit(error, code)
                if (!((error as? QuotaExceededException)?.localBudget == true)) updateStatus(
                    state,
                    activeRequestId = null,
                    error = code,
                    cooldownUntilMillis = when {
                        waitMs <= 0L -> null
                        RetryAfter.isIndefinite(waitMs) -> Long.MAX_VALUE
                        else -> now() + waitMs
                    },
                )
                val localBudget = (error as? QuotaExceededException)?.localBudget == true
                if (localBudget) {
                    // Our own pacing, not a provider limit: the lines wait again, no attempt is used up and no
                    // rate-limit state is shown. The budget check at the top of the loop holds them.
                    updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L, clearError = true)
                    requeueFront(result.retry, countAttempt = false)
                    delay(minOf(maxOf((error as QuotaExceededException).retryAfterMs ?: WAIT_SLICE_MS, 1L), WAIT_SLICE_MS))
                } else if (result.retry.isNotEmpty() && RetryAfter.isIndefinite(waitMs)) markLost(result.retry, REASON_FAILED)
                else if (result.retry.isNotEmpty()) requeueFront(result.retry)
            }
            if (result.lost.isNotEmpty()) markLost(result.lost, REASON_FAILED)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            activeRequest = null
            inFlight = emptyList()
        }
    }

    /** Puts lines deferred by a rate limit back at the FRONT, in order. A line is retried a bounded number of times. */
    private fun requeueFront(lines: List<QueuedRequest>, countAttempt: Boolean = true) {
        val keep = ArrayList<QueuedRequest>()
        for (line in lines) {
            if (!countAttempt) keep.add(line)
            else if (line.attempts + 1 >= MAX_LINE_ATTEMPTS) markLost(listOf(line), REASON_RETRIES) else keep.add(line.copy(attempts = line.attempts + 1))
        }
        synchronized(queueLock) { keep.asReversed().forEach { queue.addFirst(it) } }
        wakeup.trySend(Unit)
    }

    /** Lines that ended without a translation: counted in the diagnostics and announced once as a notice. */
    private fun markLost(lines: List<QueuedRequest>, reason: String) {
        if (lines.isEmpty()) return
        lines.forEach { runCatching { onLost(it, reason) } }
        status = status.copy(lostLines = status.lostLines + lines.size)
        TranslationSessionBus.onNotice(com.gamelingo.mobile.core.session.SessionNotice.TRANSLATION_LINES_LOST)
        TranslationSessionBus.onWorkerStatus(status)
    }

    private fun recordRealLimit(error: QuotaExceededException, code: String) {
        if (error.fromCooldown || error.localBudget) return
        val hint = error.retryAfterMs?.takeIf { !RetryAfter.isIndefinite(it) }?.let { "/wait=${it / 1_000L}s" }.orEmpty()
        status = status.copy(lastProviderLimit = code + hint, lastProviderLimitAtMillis = now())
    }

    /**
     * A rate limit pauses only the online requests: capture and OCR keep
     * running and new lines keep queueing (oldest dropped when full). When
     * the cooldown ends, the NEWEST line that failed on the limit is sent
     * once more, but only if it is still on screen in the same session, and
     * without waiting for the text to change. Bounded by [maxAutoResumes] in
     * a row; a success resets the count.
     */
    private fun scheduleResume(request: QueuedRequest, waitMs: Long) {
        if (waitMs <= 0L || autoResumes.get() >= maxAutoResumes) return
        resumeCandidate = request
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(waitMs + RESUME_SLACK_MS)
            resumeAfterCooldown()
        }
    }

    private fun resumeAfterCooldown() {
        val candidate = resumeCandidate ?: return
        resumeCandidate = null
        // The wait is over: the state no longer reads as "waiting" even if the line is dropped below.
        updateStatus(RequestState.RATE_LIMITED, activeRequestId = null, cooldownUntilMillis = -1L)
        if (!running.get()) return
        if (!isRelevant(candidate)) {
            log("resume skipped #${candidate.id}: no longer on screen or session changed")
            return
        }
        // A newer line is already queued or translating: it supersedes this one.
        if (activeRequest != null || queueSize() > 0) return
        val at = now()
        val retry = QueuedRequest(
            id = nextRequestId.incrementAndGet(),
            text = candidate.text,
            capturedAtMillis = at,
            enqueuedAtMillis = at,
            subtitleId = candidate.subtitleId,
            generation = candidate.generation,
        )
        autoResumes.incrementAndGet()
        synchronized(queueLock) { queue.addLast(retry) }
        wakeup.trySend(Unit)
        log("resumed after cooldown as #${retry.id} (auto-resume ${autoResumes.get()}/$maxAutoResumes)")
        updateStatus(RequestState.QUEUED, activeRequestId = null)
    }

    private suspend fun watchdogLoop() {
        while (true) {
            delay(watchdogIntervalMs)
            val pending = activeRequest != null || queueSize() > 0
            val silentFor = now() - lastProgressAtMillis
            // A dead consumer with the worker still running is itself a
            // stall: restart it even when the queue happens to be empty.
            val consumerDead = workerJob?.isActive == false
            when {
                consumerDead -> recoverOnce("consumer coroutine died")
                pending && silentFor > stallThresholdMs ->
                    recoverOnce("no progress for ${silentFor}ms")
            }
        }
    }

    /**
     * Restarts the consumer exactly once per stall. Capture, OCR, the
     * overlay and the queue contents are untouched; only the stalled
     * consumer coroutine is replaced. The request it was stuck on is
     * dropped with a log line: re-running a poison line would loop the
     * recovery forever.
     */
    private suspend fun recoverOnce(reason: String) {
        if (!running.get()) return
        if (!recovering.compareAndSet(false, true)) return
        try {
            log("WATCHDOG RECOVERING: $reason")
            val dropped = activeRequest
            activeRequest = null
            if (dropped != null) {
                log("dropped stuck request #${dropped.id} during recovery")
            }
            // Never run two consumers: a consumer stuck in a non-cancellable
            // native op (ONNX decode) keeps running after cancel(), so the
            // replacement is launched only after the old one has actually
            // finished. If it will not finish, the engine is wedged: stop
            // the worker and surface it instead of splitting the engine.
            val oldJob = workerJob
            workerJob = null
            val joined = withTimeoutOrNull(RECOVERY_JOIN_TIMEOUT_MS) {
                oldJob?.cancelAndJoin()
            }
            if (oldJob != null && joined == null) {
                log("consumer did not stop within ${RECOVERY_JOIN_TIMEOUT_MS}ms; engine wedged, worker stopped")
                running.set(false)
                synchronized(queueLock) { queue.clear() }
                updateStatus(
                    RequestState.ENGINE_STUCK,
                    activeRequestId = null,
                    error = "consumer_wedged",
                )
                return
            }
            workerJob = scope.launch { consumeLoop() }
            lastProgressAtMillis = now()
            status = status.copy(recoveryCount = status.recoveryCount + 1)
            updateStatus(RequestState.RECOVERING, activeRequestId = null)
            log("recovered: count=${status.recoveryCount} lastSuccess=${status.lastSuccessAtMillis}")
        } finally {
            recovering.set(false)
        }
    }

    private fun classify(error: Exception): RequestState = when (error) {
        is QuotaExceededException -> RequestState.RATE_LIMITED
        is ApiAuthException, is OnlineNotConfiguredException -> RequestState.AUTH_ERROR
        is ProviderRefusedException -> RequestState.PROVIDER_REFUSED
        is ProviderUnavailableException, is IOException -> RequestState.NETWORK_ERROR
        is com.gamelingo.mobile.translate.local.LocalAiTranslationEngine.ModelNotInstalledException,
        is com.gamelingo.mobile.translate.local.TranslateGemmaEngine.ModelNotInstalledException,
        -> RequestState.MODEL_MISSING
        is com.gamelingo.mobile.translate.local.LocalAiTranslationEngine.EngineInitException,
        is com.gamelingo.mobile.translate.local.TranslateGemmaEngine.EngineInitException,
        -> RequestState.ENGINE_INIT_FAILED
        is com.gamelingo.mobile.translate.local.LocalAiTranslationEngine.EmptyModelOutputException,
        is RejectedOutputException,
        -> RequestState.EMPTY_RESULT
        else -> RequestState.UNKNOWN
    }

    private fun updateStatus(
        state: RequestState,
        activeRequestId: Long?,
        error: String? = null,
        clearError: Boolean = false,
        cooldownUntilMillis: Long? = null,
    ) {
        status = status.copy(
            cooldownUntilMillis = when {
                state == RequestState.SUCCESS || state == RequestState.LOCAL_FALLBACK -> -1L
                cooldownUntilMillis != null -> cooldownUntilMillis
                else -> status.cooldownUntilMillis
            },
            state = state,
            activeRequestId = activeRequestId,
            queueDepth = queueSize(),
            batchesSent = batchesSent,
            batchedLines = batchedLines,
            onlineRequestsLastMinute = recentOnlineRequests(),
            lastSuccessAtMillis =
                if (state == RequestState.SUCCESS || state == RequestState.LOCAL_FALLBACK) {
                    now()
                } else {
                    status.lastSuccessAtMillis
                },
            lastError = if (clearError) null else error ?: status.lastError,
        )
        TranslationSessionBus.onWorkerStatus(status)
    }

    private fun queueSize(): Int = synchronized(queueLock) { queue.size }

    private fun log(message: String) {
        logger(
            "req[lastSuccess=${status.lastSuccessAtMillis} recoveries=${status.recoveryCount}] $message",
        )
    }

    companion object {
        private const val TAG = "GameLingoWorker"
        const val DEFAULT_MAX_AUTO_RESUMES = 5
        const val RESUME_SLACK_MS = 250L

        /** A queued line is sent back after a rate limit at most this many times before it counts as lost. */
        const val REASON_OVERFLOW = "overflow"
        const val REASON_EXPIRED = "expired"
        const val REASON_FAILED = "failed"
        const val REASON_RETRIES = "retries"
        const val REASON_STOPPED = "stopped"
        const val MAX_LINE_ATTEMPTS = 6
        const val WAIT_SLICE_MS = 1_000L

        // Assumption, not a provider guarantee: tuned to the free-tier 15 requests per minute seen in
        // the user's AI Studio for gemini-3.5-flash-lite. Above this many requests in the last minute,
        // lines are gathered for the window below before each send.
        const val DEFAULT_SOFT_REQUESTS_PER_MINUTE = 10
        const val DEFAULT_COALESCE_WINDOW_MS = 5_000L

        const val DEFAULT_QUEUE_CAPACITY = 16
        const val DEFAULT_DEDUP_WINDOW_MS = 2_000L
        const val DEFAULT_WATCHDOG_INTERVAL_MS = 5_000L
        const val DEFAULT_STALL_THRESHOLD_MS = 60_000L

        /** A queued line older than this is dropped at dequeue time. */
        const val DEFAULT_MAX_QUEUE_AGE_MS = 10_000L

        /** How long recovery waits for a cancelled consumer before giving up. */
        const val RECOVERY_JOIN_TIMEOUT_MS = 15_000L
    }
}
