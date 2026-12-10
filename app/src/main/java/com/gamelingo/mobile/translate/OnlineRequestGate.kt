package com.gamelingo.mobile.translate

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Every online request goes through one gate, whichever entry point made it
 * (live subtitles, the connection test, any retry path):
 *
 * - at most [maxConcurrent] requests are in flight;
 * - after a rate limit (429) the gate refuses further calls locally, without
 *   touching the network, until the cooldown ends;
 * - the cooldown is the provider's Retry-After (or retry delay) when it gave
 *   one, otherwise exponential backoff with jitter, capped;
 * - a success clears the cooldown and the backoff.
 *
 * Cancellation is never a failure here: a cancelled caller releases its
 * permit and changes nothing.
 */
class OnlineRequestGate(
    maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    /** Injectable for tests. */
    var now: () -> Long = { System.currentTimeMillis() },
    /** Extra random delay in [0, bound]; tests inject { 0 }. */
    var jitter: (Long) -> Long = DEFAULT_JITTER,
    /**
     * Admission budget: real network attempts allowed per rolling minute, for EVERY caller (batch,
     * single line, redo, retry, connection test). Provisional and conservative, not a verified quota.
     */
    private val maxRequestsPerMinute: Int = DEFAULT_MAX_REQUESTS_PER_MINUTE,
) {
    private val permits = Semaphore(maxConcurrent)
    private val cooldownUntil = AtomicLong(0L)
    private val consecutive = AtomicInteger(0)
    private val inFlight = AtomicInteger(0)

    /** Provider fields of the last REAL 429 (not a local refusal); kept so a refusal can still name them. */
    @Volatile private var lastRealProvider: ProviderErrorInfo = ProviderErrorInfo()

    /** Start times of real network attempts, newest last; pruned to the last [START_WINDOW_MS]. */
    private val starts = java.util.ArrayDeque<Long>()

    /** Network attempts started in the last [windowMs] (retries included; local refusals are not). */
    fun startsInLast(windowMs: Long): Int = synchronized(starts) {
        val cutoff = now() - windowMs
        while (starts.isNotEmpty() && starts.peekFirst() < now() - START_WINDOW_MS) starts.pollFirst()
        starts.count { it >= cutoff }
    }

    /**
     * Atomic admission: counts the attempt in the same step that checks the budget, so concurrent
     * callers can never both take the last slot. Returns 0 when admitted, else the milliseconds
     * until the oldest attempt leaves the minute.
     */
    private fun admit(): Long = synchronized(starts) {
        val t = now()
        while (starts.isNotEmpty() && starts.peekFirst() < t - START_WINDOW_MS) starts.pollFirst()
        val inMinute = starts.count { it >= t - BUDGET_WINDOW_MS }
        if (inMinute >= maxRequestsPerMinute) {
            val oldest = starts.first { it >= t - BUDGET_WINDOW_MS }
            return@synchronized (oldest + BUDGET_WINDOW_MS - t).coerceAtLeast(1L)
        }
        starts.addLast(t)
        0L
    }

    /** Highest number of simultaneous requests seen (diagnostics and tests). */
    val peakInFlight = AtomicInteger(0)

    /** Milliseconds until requests are allowed again; 0 when not cooling down. */
    fun remainingMs(): Long = (cooldownUntil.get() - now()).coerceAtLeast(0L)

    /** Epoch millis the cooldown ends at, or 0 when none is active. */
    fun cooldownEndsAtMillis(): Long = if (remainingMs() > 0L) cooldownUntil.get() else 0L

    /** Consecutive rate limits since the last success. */
    fun consecutiveRateLimits(): Int = consecutive.get()

    suspend fun <T> run(block: suspend () -> T): T {
        throwIfCoolingDown()
        return permits.withPermit {
            // A request that waited for a permit must re-check: the call ahead
            // of it may just have been rate limited.
            throwIfCoolingDown()
            val budgetWait = admit()
            if (budgetWait > 0L) {
                throw QuotaExceededException(
                    "request budget for this minute is used up",
                    retryAfterMs = budgetWait,
                    fromCooldown = true,
                    localBudget = true,
                )
            }
            val running = inFlight.incrementAndGet()
            peakInFlight.accumulateAndGet(running) { a, b -> maxOf(a, b) }
            try {
                val result = block()
                consecutive.set(0)
                cooldownUntil.set(0L)
                result
            } catch (quota: QuotaExceededException) {
                if (!quota.fromCooldown) onRateLimited(quota)
                throw quota
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    /** True when the provider's hint could not be represented: no automatic retry, ever. */
    fun isBlockedIndefinitely(): Boolean = cooldownUntil.get() == Long.MAX_VALUE

    /** Deliberate recovery (the user starts a new session): clears an indefinite block. */
    fun clearIndefiniteBlock() {
        if (cooldownUntil.get() == Long.MAX_VALUE) {
            cooldownUntil.set(0L)
            consecutive.set(0)
        }
    }

    /**
     * Test support: forget cooldown, backoff, peak and request-start
     * history, and restore the default jitter. Classes that need
     * deterministic backoff set jitter = { 0 } in @Before AFTER this
     * reset, so restoring it here cannot break their determinism;
     * it only stops a zero jitter leaking into other test classes
     * that share this gate and expect production behaviour.
     */
    internal fun resetForTest() {
        cooldownUntil.set(0L)
        consecutive.set(0)
        peakInFlight.set(0)
        synchronized(starts) { starts.clear() }
        lastRealProvider = ProviderErrorInfo()
        jitter = DEFAULT_JITTER
    }

    private fun throwIfCoolingDown() {
        val remaining = remainingMs()
        if (remaining > 0L) {
            throw QuotaExceededException(
                "online requests paused after a rate limit",
                retryAfterMs = remaining,
                provider = lastRealProvider,
                fromCooldown = true,
            )
        }
    }

    private fun onRateLimited(quota: QuotaExceededException) {
        val attempt = consecutive.incrementAndGet()
        lastRealProvider = quota.provider
        val hint = quota.retryAfterMs ?: quota.provider.retryDelayMs
        val base = hint ?: backoffMs(attempt)
        val until = if (RetryAfter.isIndefinite(base)) {
            Long.MAX_VALUE
        } else {
            val delayMs = base + jitter(base / JITTER_DIVISOR)
            val sum = now() + delayMs
            // Overflow means the hint cannot be represented: blocked, never shortened.
            if (sum < 0L) Long.MAX_VALUE else sum
        }
        cooldownUntil.accumulateAndGet(until) { a, b -> maxOf(a, b) }
    }

    private fun backoffMs(attempt: Int): Long {
        var value = BASE_BACKOFF_MS
        repeat((attempt - 1).coerceAtLeast(0)) {
            value = minOf(value * 2L, MAX_BACKOFF_MS)
        }
        return minOf(value, MAX_BACKOFF_MS)
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 1
        const val BASE_BACKOFF_MS = 15_000L
        const val MAX_BACKOFF_MS = 300_000L
        private const val START_WINDOW_MS = 120_000L
        private const val BUDGET_WINDOW_MS = 60_000L

        /** Provisional, conservative choice under the assumed free-tier 15 per minute; not verified. */
        const val DEFAULT_MAX_REQUESTS_PER_MINUTE = 12
        private const val JITTER_DIVISOR = 10L

        /** Production jitter: a uniform extra delay in [0, bound]. */
        val DEFAULT_JITTER: (Long) -> Long = { bound ->
            if (bound <= 0L) 0L else (0L..bound).random()
        }

        /** The process-wide gate the real engine uses. */
        val shared = OnlineRequestGate()
    }
}
