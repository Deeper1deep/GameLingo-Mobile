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
    /**
     * Snapshot of the worker's forced-wait total (provider cooldown / request
     * budget) when this line queued. Forced waiting after that point does
     * not count against the line's queue age: the provider made it wait,
     * the line did not go stale by choice.
     */
    val forcedWaitBaseMs: Long = 0L,
    /**
     * How many times this line was deferred behind a fresher on-screen line
     * (see the fresh-first rule in the consumer). Bounded so a superseded
     * line still reaches the history instead of starving under fast dialogue.
     */
    val deferrals: Int = 0,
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
    /**
     * True when this line would actually go to the online engine (not LOCAL,
     * not an AUTO on-device answer, not a cache hit). Cooldown, budget and
     * coalesce waits apply only to those lines; everything else passes at
     * once even while the provider is cooling down.
     */
    private val goesOnline: suspend (QueuedRequest) -> Boolean = { true },
    /**
     * The user's per-request timeout, when known (0 = unknown): the watchdog
     * derives its stall deadline from the work actually in flight instead of
     * a fixed guess that can kill a legitimately slow batch.
     */
    private val requestTimeoutMs: () -> Long = { 0L },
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

    /**
     * Lines a rate limit deferred, oldest first, parked OUTSIDE the queue:
     * while they wait for the provider, cache hits and local lines behind
     * them keep flowing instead of queueing behind a cooldown.
     */
    private val parked = ArrayDeque<QueuedRequest>()

    @Volatile
    private var parkJob: Job? = null

    /**
     * When the current parked lines' provider wait actually ends. The
     * gate cooldown alone cannot say this: a retry-after hint or the
     * local budget can park lines longer than the cooldown, and using
     * cooldown==0 as "wait over" would unpark them immediately.
     */
    @Volatile
    private var parkUntilMs: Long = 0L

    /** Accumulated forced-wait time (cooldown/budget); see [QueuedRequest.forcedWaitBaseMs]. */
    @Volatile
    private var forcedWaitTotalMs: Long = 0L

    @Volatile
    private var forcedWaitSinceMs: Long = -1L

    /** Overlapping forced waits (park timer + consumer slice) count once. */
    private var forcedWaitDepth = 0

    /** How long the in-flight work may legitimately take; the watchdog waits at least this. */
    @Volatile
    private var activeExpectedMs: Long = 0L

    /** Enqueue counter: the bypass scan only reruns when the queue changed. */
    private val enqueueSeq = AtomicLong(0)
    private var lastBypassScanSeq: Long = -1L

    private val lifecycleLock = Any()
    private var stopInProgress = false
    private var pendingStart = false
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
        synchronized(lifecycleLock) {
            if (running.get()) return
            if (stopInProgress) {
                // A stop is still joining the old consumer: starting now
                // would run two consumers over one engine. Start right
                // after the stop completes instead.
                pendingStart = true
                return
            }
            startLocked()
        }
    }

    private fun startLocked() {
        running.set(true)
        // A wedged recovery leaves the old watchdog alive with running=false;
        // never run two of them.
        watchdogJob?.cancel()
        watchdogJob = null
        lastProgressAtMillis = now()
        workerJob = scope.launch { consumeLoop() }
        if (enableWatchdog) {
            watchdogJob = scope.launch { watchdogLoop() }
        }
        log("worker started")
    }

    /**
     * Stops the consumer, watchdog, resume and park timers and drains the
     * queue, WAITING for the cancelled coroutines to actually finish: a
     * fire-and-forget cancel let a dying consumer publish into the next
     * session and let a pending resume resurrect a stopped line. The wait
     * is bounded so a wedged native call cannot hang the session stop
     * forever; the session is over either way and queued lines belong to
     * it, never to the next one.
     */
    suspend fun stop() {
        val jobs: List<Job>
        val leftovers: List<QueuedRequest>
        synchronized(lifecycleLock) {
            if (stopInProgress) return
            val anyJobAlive = listOfNotNull(workerJob, watchdogJob, resumeJob, parkJob)
                .any { it.isActive }
            if (!running.get() && !anyJobAlive) return
            stopInProgress = true
            running.set(false)
            jobs = listOfNotNull(workerJob, watchdogJob, resumeJob, parkJob)
            workerJob = null
            watchdogJob = null
            resumeJob = null
            parkJob = null
            resumeCandidate = null
            activeRequest = null
            activeExpectedMs = 0L
            // Stopping is deliberate: waiting, parked and in-flight lines are
            // kept in the history as untranslated originals (no loss notice,
            // the user stopped the session).
            val all = ArrayList<QueuedRequest>(inFlight)
            inFlight = emptyList()
            synchronized(queueLock) {
                all.addAll(parked)
                parked.clear()
                all.addAll(queue)
                queue.clear()
            }
            leftovers = all
        }
        jobs.forEach { it.cancel() }
        // Join outside the lock: a finishing consumer may still touch the
        // queue/status, and start() must be able to register a pending start.
        val joined = withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) {
            jobs.forEach { it.join() }
        }
        if (joined == null) log("stop: a worker coroutine did not finish within ${STOP_JOIN_TIMEOUT_MS}ms")
        leftovers.forEach { runCatching { onLost(it, REASON_STOPPED) } }
        lastEnqueuedText = null
        lastEnqueuedSubtitleId = 0L
        updateStatus(RequestState.IDLE, activeRequestId = null)
        log("worker stopped")
        synchronized(lifecycleLock) {
            stopInProgress = false
            if (pendingStart) {
                pendingStart = false
                startLocked()
            }
        }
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
            forcedWaitBaseMs = forcedWaitNowMs(),
        )
        synchronized(queueLock) {
            // Parked lines count against the same bound: a long cooldown
            // must not let the backlog grow past the queue capacity.
            while (queue.size + parked.size >= queueCapacity) {
                // Full: the oldest waiting line is the most stale one.
                // Drop it so the fresh subtitle gets in. Never silent: counted
                // in the diagnostics and announced once as a notice.
                val dropped = if (parked.isNotEmpty()) parked.pollFirst() else queue.pollFirst()
                log("queue full: dropped #${dropped?.id}, enqueued #${request.id}")
                if (dropped != null) markLost(listOf(dropped), REASON_OVERFLOW)
                if (dropped == null) break
            }
            queue.addLast(request)
        }
        enqueueSeq.incrementAndGet()
        wakeup.trySend(Unit)
        log("enqueued #${request.id} len=${text.length} depth=${queueSize()}")
        lastEnqueuedText = text
        lastEnqueuedSubtitleId = subtitleId
        lastEnqueuedAtMillis = at
        updateStatus(RequestState.QUEUED, activeRequestId = activeRequest?.id)
    }

    fun currentStatus(): WorkerStatus = status

    /** Total forced-wait time up to now, including a wait still in progress. */
    private fun forcedWaitNowMs(): Long {
        val since = forcedWaitSinceMs
        return forcedWaitTotalMs + if (since >= 0L) (now() - since).coerceAtLeast(0L) else 0L
    }

    /**
     * Age that counts against [maxQueueAgeMs]: time spent in a provider
     * cooldown or the request budget is not the line's fault and is
     * credited back, up to [MAX_FORCED_WAIT_CREDIT_MS] so a day-long quota
     * block still eventually expires lines instead of holding them forever.
     */
    private fun effectiveAgeMs(request: QueuedRequest): Long {
        val credit = (forcedWaitNowMs() - request.forcedWaitBaseMs)
            .coerceIn(0L, MAX_FORCED_WAIT_CREDIT_MS)
        return now() - request.capturedAtMillis - credit
    }

    private fun isExpired(request: QueuedRequest): Boolean = effectiveAgeMs(request) > maxQueueAgeMs

    private fun beginForcedWait() {
        synchronized(queueLock) {
            if (forcedWaitDepth == 0) forcedWaitSinceMs = now()
            forcedWaitDepth++
        }
    }

    private fun endForcedWait() {
        synchronized(queueLock) {
            forcedWaitDepth = (forcedWaitDepth - 1).coerceAtLeast(0)
            if (forcedWaitDepth == 0 && forcedWaitSinceMs >= 0L) {
                forcedWaitTotalMs += (now() - forcedWaitSinceMs).coerceAtLeast(0L)
                forcedWaitSinceMs = -1L
            }
        }
        lastProgressAtMillis = now()
    }

    /** A forced wait slice: progress for the watchdog, credit for the lines. */
    private suspend fun forcedWaitSlice(ms: Long) {
        beginForcedWait()
        try {
            delay(ms)
        } finally {
            endForcedWait()
        }
    }

    /**
     * Parks rate-limited lines outside the queue until the provider allows
     * requests again, then returns them to the FRONT in order. While parked
     * they block nothing: cache hits and local lines keep flowing.
     */
    private fun parkLines(lines: List<QueuedRequest>, waitMs: Long, countAttempt: Boolean = true) {
        if (lines.isEmpty()) return
        val keep = ArrayList<QueuedRequest>()
        for (line in lines) {
            if (!countAttempt) keep.add(line)
            else if (line.attempts + 1 >= MAX_LINE_ATTEMPTS) markLost(listOf(line), REASON_RATE_LIMITED)
            else keep.add(line.copy(attempts = line.attempts + 1))
        }
        if (keep.isEmpty()) return
        parkUntilMs = now() + waitMs.coerceAtLeast(0L)
        synchronized(queueLock) { parked.addAll(keep) }
        lastProgressAtMillis = now()
        scheduleUnpark(waitMs)
    }

    private fun scheduleUnpark(waitMs: Long) {
        if (!running.get()) return
        parkJob?.cancel()
        parkJob = scope.launch {
            // The parked lines are in a forced wait the whole time: credit it.
            beginForcedWait()
            try {
                delay(waitMs.coerceAtLeast(1L) + RESUME_SLACK_MS)
            } finally {
                endForcedWait()
            }
            unpark()
        }
    }

    /** Returns parked lines to the front of the queue once the wait is over. */
    private fun unpark() {
        if (!running.get()) return
        val remaining = cooldownRemainingMs()
        if (remaining > 0L && !RetryAfter.isIndefinite(remaining)) {
            scheduleUnpark(remaining)
            return
        }
        val lines = synchronized(queueLock) {
            val all = ArrayList(parked)
            parked.clear()
            all.asReversed().forEach { queue.addFirst(it) }
            all
        }
        if (lines.isNotEmpty()) {
            lastProgressAtMillis = now()
            wakeup.trySend(Unit)
            log("unparked ${lines.size} line(s) after the provider wait")
        }
    }

    private suspend fun consumeLoop() {
        try {
            while (currentCoroutineContext().isActive) {
                val request = synchronized(queueLock) { queue.pollFirst() }
                if (request != null && isExpired(request)) {
                    // Max Queue Age: a line this old waited too long. It is
                    // counted and announced, never silent.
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
                // Fresh-first, deep backlog only: when more lines are
                // waiting than one batch can carry, a line that already
                // left the screen must not spend the next provider request
                // ahead of the line the user is looking at now; under fast
                // dialogue strict FIFO translated gone lines while the
                // live one expired behind them. Within one batch the live
                // line is NOT delayed by its predecessors (same request),
                // so normal bursts keep dialogue order and context. The
                // superseded line is deferred to the back (it still
                // reaches the history), bounded by MAX_DEFERRALS so
                // continuous dialogue cannot starve it forever. When every
                // waiting line is superseded, FIFO order is kept.
                if (request.deferrals < MAX_DEFERRALS && !isRelevant(request)) {
                    val freshBeyondBatch = synchronized(queueLock) {
                        queue.size >= maxBatchLines && queue.any { isRelevant(it) }
                    }
                    if (freshBeyondBatch) {
                        synchronized(queueLock) {
                            queue.addLast(request.copy(deferrals = request.deferrals + 1))
                        }
                        log("deferred superseded #${request.id} behind the live line")
                        continue
                    }
                }
                val batching = batchProcessor != null
                if (batching) {
                    // Waits apply only to lines that will actually go online:
                    // a LOCAL line or a cache hit passes at once, even in the
                    // middle of a provider cooldown.
                    val online = try {
                        goesOnline(request)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        true // unknown destination: keep the provider waits
                    }
                    val coolMs = if (online) cooldownRemainingMs() else 0L
                    val budgetFull = online && recentOnlineRequests() >= hardRequestsPerMinute
                    if ((coolMs > 0L && !RetryAfter.isIndefinite(coolMs)) || budgetFull) {
                        // A cache/local line behind this one must not wait for
                        // the provider either: serve the first such line now.
                        var bypass: QueuedRequest? = null
                        val seq = enqueueSeq.get()
                        val candidates = if (seq != lastBypassScanSeq) {
                            lastBypassScanSeq = seq
                            synchronized(queueLock) { queue.toList() }
                        } else {
                            emptyList()
                        }
                        for (candidate in candidates) {
                            if (isExpired(candidate)) continue
                            val candidateOnline = try {
                                goesOnline(candidate)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                true
                            }
                            if (!candidateOnline) {
                                bypass = candidate
                                break
                            }
                        }
                        if (bypass != null) {
                            synchronized(queueLock) {
                                queue.remove(bypass)
                                queue.addFirst(request)
                            }
                            lastBypassScanSeq = -1L // more bypass lines may follow
                            runSingle(bypass)
                            continue
                        }
                        synchronized(queueLock) { queue.addFirst(request) }
                        lastProgressAtMillis = now()
                        if (coolMs > 0L) {
                            updateStatus(
                                RequestState.RATE_LIMITED,
                                activeRequestId = null,
                                cooldownUntilMillis = now() + coolMs,
                            )
                        } else if (status.state == RequestState.RATE_LIMITED) {
                            // Cooldown ended but our own minute budget is
                            // still full: waiting for budget is queueing,
                            // not a provider rate limit.
                            updateStatus(
                                RequestState.QUEUED,
                                activeRequestId = null,
                                cooldownUntilMillis = -1L,
                            )
                        }
                        forcedWaitSlice(
                            if (coolMs > 0L) minOf(coolMs, WAIT_SLICE_MS) else WAIT_SLICE_MS,
                        )
                        continue
                    }
                    // The wait is over (or there never was one): the state must not keep claiming a rate limit.
                    if (status.state == RequestState.RATE_LIMITED) {
                        updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L)
                    }
                    // Parked lines are older than this one. If their
                    // provider wait has ended, return them to the front
                    // BEFORE the coalesce delay and batch formation;
                    // otherwise this consumer sends the newer lines first
                    // and the parked line trails as a single request after
                    // the unpark slack, reversing their order. The wait
                    // that counts is the park deadline itself, not the
                    // gate cooldown (a retry-after or local-budget park
                    // can outlast a zero cooldown).
                    val hasParked = synchronized(queueLock) { parked.isNotEmpty() }
                    if (online && hasParked && now() >= parkUntilMs - RESUME_SLACK_MS) {
                        synchronized(queueLock) { queue.addFirst(request) }
                        unpark()
                        continue
                    }
                    // Adaptive gathering: the closer the minute budget, the
                    // longer lines are gathered so one request carries more
                    // of them; with lines already waiting there is nothing
                    // to gather FOR, so a backlog batches at once instead of
                    // paying a delay that buys nothing. Short throughout: a
                    // subtitle cannot wait seconds for batching efficiency.
                    if (online) {
                        val windowMs = coalesceWindowFor(
                            recentRequests = recentOnlineRequests(),
                            softRequestsPerMinute = softRequestsPerMinute,
                            fullWindowMs = coalesceWindowMs,
                            queueWaiting = synchronized(queueLock) { queue.isNotEmpty() },
                        )
                        if (windowMs > 0L) {
                            delay(windowMs)
                            lastProgressAtMillis = now()
                        }
                    }
                    val batch = takeBatch(request)
                    if (batch.size >= 2) {
                        runBatch(batch)
                        continue
                    }
                }
                runSingle(request)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The loop itself broke (processor threw an Error, deque broken):
            // the watchdog sees no progress and recovers the worker.
            log("worker loop crashed: ${error.javaClass.simpleName}")
        }
    }

    /** One line through the processor; every failure is classified, none kills the loop. */
    private suspend fun runSingle(request: QueuedRequest) {
        activeRequest = request
        inFlight = listOf(request)
        // One engine call plus the quality-gate redo, each under the user's
        // timeout: the watchdog must not call that a stall.
        activeExpectedMs = requestTimeoutMs() * 2L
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
            if (error is QuotaExceededException) recordRealLimit(error, code)
            val ownBudget = (error as? QuotaExceededException)?.localBudget == true
            if (ownBudget) {
                // Our own per-minute pacing, not a provider limit: park the
                // line without a rate-limit state and keep serving others.
                updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L, clearError = true)
                if (batchProcessor != null) {
                    parkLines(
                        listOf(request),
                        waitMs = maxOf(error.retryAfterMs ?: WAIT_SLICE_MS, 1L),
                        countAttempt = false,
                    )
                } else {
                    requeueFront(listOf(request), countAttempt = false)
                    forcedWaitSlice(minOf(maxOf(error.retryAfterMs ?: WAIT_SLICE_MS, 1L), WAIT_SLICE_MS))
                }
                return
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
                if (batchProcessor != null) parkLines(listOf(request), waitMs)
                else scheduleResume(request, waitMs)
            } else {
                markLost(listOf(request), REASON_FAILED)
            }
        } finally {
            activeRequest = null
            inFlight = emptyList()
            activeExpectedMs = 0L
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
                if (isExpired(next)) {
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
        // Batch call (1.5x the line timeout) plus a possible one-line redo
        // per line (call + quality retry): the watchdog deadline follows
        // the work, not a fixed guess.
        activeExpectedMs = requestTimeoutMs() * (3L + batch.size * 4L) / 2L
        lastProgressAtMillis = now()
        updateStatus(RequestState.TRANSLATING, activeRequestId = lead.id)
        log("started batch #${lead.id} size=${batch.size} depth=${queueSize()}")
        val startedAt = now()
        try {
            // A batch processor that throws instead of reporting must not
            // kill the consumer loop: its failure becomes a batch result
            // (quota lines retryable, everything else lost and counted).
            val result = try {
                batchProcessor!!(batch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is QuotaExceededException) {
                    BatchResult(null, retry = batch, error = error)
                } else {
                    BatchResult(null, lost = batch, error = error)
                }
            }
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
                    // Our own pacing, not a provider limit: the lines park
                    // without using an attempt or showing a rate-limit state,
                    // and other lines keep flowing meanwhile.
                    updateStatus(RequestState.QUEUED, activeRequestId = null, cooldownUntilMillis = -1L, clearError = true)
                    parkLines(
                        result.retry,
                        waitMs = maxOf((error as QuotaExceededException).retryAfterMs ?: WAIT_SLICE_MS, 1L),
                        countAttempt = false,
                    )
                } else if (result.retry.isNotEmpty() && RetryAfter.isIndefinite(waitMs)) markLost(result.retry, REASON_FAILED)
                else if (result.retry.isNotEmpty()) parkLines(result.retry, waitMs)
            }
            if (result.lost.isNotEmpty()) markLost(result.lost, REASON_FAILED)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            activeRequest = null
            inFlight = emptyList()
            activeExpectedMs = 0L
        }
    }

    /** Puts lines deferred by a rate limit back at the FRONT, in order. A line is retried a bounded number of times. */
    private fun requeueFront(lines: List<QueuedRequest>, countAttempt: Boolean = true) {
        val keep = ArrayList<QueuedRequest>()
        for (line in lines) {
            if (!countAttempt) keep.add(line)
            else if (line.attempts + 1 >= MAX_LINE_ATTEMPTS) markLost(listOf(line), REASON_RATE_LIMITED) else keep.add(line.copy(attempts = line.attempts + 1))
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
        updateStatus(RequestState.IDLE, activeRequestId = null, cooldownUntilMillis = -1L)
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
            if (!running.get()) continue
            // Parked lines whose timer died (or whose wait already ended)
            // go back to the queue instead of stranding until the next line.
            val parkedWaiting = synchronized(queueLock) { parked.isNotEmpty() }
            if (parkedWaiting && parkJob?.isActive != true && cooldownRemainingMs() <= 0L) {
                unpark()
            }
            // Parked lines are waiting on the provider by design, not a stall.
            val pending = activeRequest != null || synchronized(queueLock) { queue.isNotEmpty() }
            val silentFor = now() - lastProgressAtMillis
            // The deadline follows the work in flight: a batch under a 60s
            // user timeout may legitimately run far past the fixed stall
            // threshold, and killing it mid-flight loses every line in it.
            // Forced waits and finished work heartbeat lastProgress, so
            // silence past BOTH bounds is a real stall.
            val deadlineMs = maxOf(
                stallThresholdMs,
                if (activeExpectedMs > 0L) activeExpectedMs + WATCHDOG_SLACK_MS else 0L,
            )
            // A dead consumer with the worker still running is itself a
            // stall: restart it even when the queue happens to be empty.
            val consumerDead = workerJob?.isActive == false
            when {
                consumerDead -> recoverOnce("consumer coroutine died")
                pending && silentFor > deadlineMs ->
                    recoverOnce("no progress for ${silentFor}ms (deadline ${deadlineMs}ms)")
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
            val dropped = inFlight
            activeRequest = null
            inFlight = emptyList()
            activeExpectedMs = 0L
            if (dropped.isNotEmpty()) {
                log("dropped ${dropped.size} stuck line(s) during recovery")
                // Kept as untranslated originals, never silently discarded.
                markLost(dropped, REASON_FAILED)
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
                resumeJob?.cancel()
                parkJob?.cancel()
                val leftovers = synchronized(queueLock) {
                    val all = ArrayList<QueuedRequest>(parked)
                    parked.clear()
                    all.addAll(queue)
                    queue.clear()
                    all
                }
                if (leftovers.isNotEmpty()) markLost(leftovers, REASON_FAILED)
                updateStatus(
                    RequestState.ENGINE_STUCK,
                    activeRequestId = null,
                    error = "consumer_wedged",
                )
                return
            }
            if (!running.get()) return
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
        is ProviderBadRequestException -> RequestState.UNKNOWN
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

    private fun queueSize(): Int = synchronized(queueLock) { queue.size + parked.size }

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
        const val REASON_RATE_LIMITED = "rate_limited"
        const val REASON_STOPPED = "stopped"
        const val MAX_LINE_ATTEMPTS = 6
        const val WAIT_SLICE_MS = 1_000L

        // Assumption, not a provider guarantee: tuned to the free-tier 15 requests per minute seen in
        // the user's AI Studio for gemini-3.5-flash-lite. Above this many requests in the last minute,
        // lines are gathered for the window below before each send.
        const val DEFAULT_SOFT_REQUESTS_PER_MINUTE = 10

        /**
         * Gathering window near the request budget. A subtitle lives for a
         * few seconds: 5s of coalescing showed translations after the line
         * left the screen, so the window is a fraction of a second.
         */
        const val DEFAULT_COALESCE_WINDOW_MS = 500L

        /** Request rate (per minute) where a short gathering window starts. */
        const val GATHER_FROM_REQUESTS_PER_MINUTE = 6

        /** Gathering window between [GATHER_FROM_REQUESTS_PER_MINUTE] and the soft budget. */
        const val SHORT_COALESCE_WINDOW_MS = 250L

        /** Most times a superseded line may be deferred behind the live line. */
        const val MAX_DEFERRALS = 4

        /**
         * Gathering window for the next online send. Pure, so the policy is
         * unit-tested without virtual time:
         * - lines already waiting: 0 (batch them now; delay buys nothing);
         * - at/above the soft budget: the full window;
         * - sustained dialogue ([GATHER_FROM_REQUESTS_PER_MINUTE]+ requests
         *   in the last minute): a short window, so pairs of fast lines
         *   share one request before the budget forces a hard wait;
         * - otherwise 0: an isolated line never pays for batching.
         */
        fun coalesceWindowFor(
            recentRequests: Int,
            softRequestsPerMinute: Int,
            fullWindowMs: Long,
            queueWaiting: Boolean,
        ): Long = when {
            queueWaiting -> 0L
            recentRequests >= softRequestsPerMinute -> fullWindowMs
            recentRequests >= GATHER_FROM_REQUESTS_PER_MINUTE -> SHORT_COALESCE_WINDOW_MS
            else -> 0L
        }

        /** Most forced-wait credit a line can earn against its queue age. */
        const val MAX_FORCED_WAIT_CREDIT_MS = 600_000L

        /** Slack past the in-flight work's own deadline before recovery. */
        const val WATCHDOG_SLACK_MS = 15_000L

        /** How long stop() waits for cancelled worker coroutines to finish. */
        const val STOP_JOIN_TIMEOUT_MS = 15_000L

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
