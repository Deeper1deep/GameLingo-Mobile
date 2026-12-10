package com.gamelingo.mobile.core.diagnostics

/**
 * Why a captured line never produced a SHOWN translation.
 *
 * Two families, kept apart on purpose:
 * - line-level reasons: a real subtitle appearance was accepted for
 *   translation and then lost. These feed the lost-line rate.
 * - reading-level reasons ([OCR_REJECTED], [OCR_UNSTABLE], [DEDUPED]): an
 *   OCR reading was held back before it ever became a line. The same
 *   subtitle is usually read again a frame later, so counting these as
 *   lost lines would wildly overstate the rate; they are reported as
 *   their own counts instead.
 */
enum class LostLineReason(val lineLevel: Boolean) {
    /** Smart detection read text but the subtitle scorer rejected every block. */
    OCR_REJECTED(false),

    /** Short text held back because it was not seen in consecutive captures. */
    OCR_UNSTABLE(false),

    /** Same text as the line already delivered; suppressed as a duplicate. */
    DEDUPED(false),

    /** Credits/name-run/fragment reading filtered before translation. */
    NON_DIALOGUE(false),

    /** Waited in the worker queue past the maximum queue age. */
    QUEUE_EXPIRED(true),

    /** Queue was full; the oldest waiting line was shed for a fresher one. */
    QUEUE_OVERFLOW(true),

    /** Provider rate limit parked the line until its attempts ran out. */
    RATE_LIMIT_PARKED(true),

    /** The engine/provider failed (network, auth, refusal, timeout, ...). */
    ENGINE_ERROR(true),

    /** Provider quota exhausted and no fallback answered. */
    QUOTA(true),

    /** Offline (or online not configured) and no local engine answered. */
    OFFLINE_NO_LOCAL(true),

    /** Output rejected by the quality gate even after the bounded retry. */
    QUALITY_REJECTED(true),

    /** Translated (or queued) but its appearance was replaced/gone before showing. */
    SUPERSEDED(true),

    /** Session stopped with the line still waiting. */
    SESSION_STOPPED(true),

    /** Retry budget exhausted for a non-rate-limit reason. */
    RETRIES_EXHAUSTED(true),

    UNKNOWN(true),
    ;

    companion object {
        /** Maps the worker's stable lost-reason strings; anything else is [UNKNOWN]. */
        fun fromWorkerReason(reason: String): LostLineReason = when (reason) {
            "overflow" -> QUEUE_OVERFLOW
            "expired" -> QUEUE_EXPIRED
            "retries" -> RETRIES_EXHAUSTED
            "rate_limited" -> RATE_LIMIT_PARKED
            "stopped" -> SESSION_STOPPED
            "failed" -> ENGINE_ERROR
            else -> UNKNOWN
        }
    }
}

/**
 * Bounded, metadata-only ledger of lines that never showed a translation.
 *
 * METADATA ONLY, like [PipelineTrace]: reason codes, stage timestamps and
 * text LENGTHS. It never stores source or translated text, never touches
 * disk and is never uploaded; the export is safe to share. Lost when the
 * process ends.
 *
 * A line is counted ONCE: the first terminal outcome recorded for an
 * appearance (shown or lost, with its most specific reason) wins, so a
 * quality rejection that later also fails in the worker is one lost line
 * with reason [LostLineReason.QUALITY_REJECTED], not two. Appearances are
 * keyed by (subtitleId, capturedAtMillis); untracked lines (id 0) cannot
 * be deduplicated and are counted per event.
 */
class LostLineLedger(private val capacity: Int = DEFAULT_CAPACITY) {

    data class Event(
        val atMillis: Long,
        val subtitleId: Long,
        val reason: LostLineReason,
        /** When the line was captured; -1 for reading-level events. */
        val capturedAtMillis: Long = -1L,
        /** When the line entered the worker queue; -1 when it never did. */
        val enqueuedAtMillis: Long = -1L,
        /** Source text length in chars; never the text itself. */
        val sourceChars: Int = 0,
    )

    data class Summary(
        val shown: Int,
        val lost: Int,
        val byReason: Map<LostLineReason, Int>,
        val readingLevel: Map<LostLineReason, Int>,
    ) {
        /** Lost share of decided lines, 0..1; -1 when nothing was decided yet. */
        val lostRate: Double
            get() {
                val decided = shown + lost
                return if (decided == 0) -1.0 else lost.toDouble() / decided
            }
    }

    private val lock = Any()
    private val events = ArrayDeque<Event>()
    private val decidedKeys = LinkedHashSet<Long>()

    // Session counters survive event-ring eviction: the summary must stay
    // exact even when the bounded event list sheds old entries.
    private var shownCount = 0
    private var lostCount = 0
    private val reasonCounts = mutableMapOf<LostLineReason, Int>()
    private val readingCounts = mutableMapOf<LostLineReason, Int>()
    private var lastSession: Summary? = null

    /** Starts a fresh session tally; the previous one becomes [lastSessionSummary]. */
    fun beginSession() = synchronized(lock) {
        if (shownCount + lostCount > 0 || readingCounts.isNotEmpty()) {
            lastSession = summaryLocked()
        }
        shownCount = 0
        lostCount = 0
        reasonCounts.clear()
        readingCounts.clear()
        decidedKeys.clear()
        events.clear()
    }

    /** Ends the session: its tally becomes the last-session summary. */
    fun endSession() = synchronized(lock) {
        if (shownCount + lostCount > 0 || readingCounts.isNotEmpty()) {
            lastSession = summaryLocked()
        }
    }

    fun lastSessionSummary(): Summary? = synchronized(lock) { lastSession }

    fun summary(): Summary = synchronized(lock) { summaryLocked() }

    private fun summaryLocked(): Summary = Summary(
        shown = shownCount,
        lost = lostCount,
        byReason = reasonCounts.toMap(),
        readingLevel = readingCounts.toMap(),
    )

    fun snapshot(): List<Event> = synchronized(lock) { events.toList() }

    /**
     * Records a shown translation. Returns false when this appearance was
     * already decided (e.g. counted lost, then a late copy showed).
     */
    fun recordShown(subtitleId: Long, capturedAtMillis: Long): Boolean = synchronized(lock) {
        if (!claimLocked(subtitleId, capturedAtMillis)) return false
        shownCount++
        true
    }

    /**
     * Records a lost line (or, for reading-level reasons, a held-back OCR
     * reading). Returns false when the appearance was already decided.
     */
    fun recordLost(event: Event): Boolean = synchronized(lock) {
        if (!event.reason.lineLevel) {
            readingCounts[event.reason] = (readingCounts[event.reason] ?: 0) + 1
            appendLocked(event)
            return true
        }
        if (!claimLocked(event.subtitleId, event.capturedAtMillis)) return false
        lostCount++
        reasonCounts[event.reason] = (reasonCounts[event.reason] ?: 0) + 1
        appendLocked(event)
        true
    }

    fun clear() = synchronized(lock) {
        events.clear()
        decidedKeys.clear()
        shownCount = 0
        lostCount = 0
        reasonCounts.clear()
        readingCounts.clear()
        lastSession = null
    }

    private fun claimLocked(subtitleId: Long, capturedAtMillis: Long): Boolean {
        if (subtitleId == 0L) return true // untracked: cannot dedupe, count the event
        val key = subtitleId * 1_000_003L + capturedAtMillis
        if (!decidedKeys.add(key)) return false
        while (decidedKeys.size > capacity * 4) {
            decidedKeys.remove(decidedKeys.first())
        }
        return true
    }

    private fun appendLocked(event: Event) {
        events.addLast(event)
        while (events.size > capacity) events.removeFirst()
    }

    /** Plain-text summary for sharing. Reason codes and counts only, no text. */
    fun export(): String = buildString {
        appendLine("GameLingo untranslated-line diagnostics (metadata only, no subtitle text)")
        appendSummary("current session", summary())
        lastSessionSummary()?.let { appendSummary("last session", it) }
        for (e in snapshot()) {
            appendLine(
                "t=${e.atMillis} id=${e.subtitleId} reason=${e.reason.name} " +
                    "captured=${e.capturedAtMillis} enqueued=${e.enqueuedAtMillis} src=${e.sourceChars}c",
            )
        }
    }

    private fun StringBuilder.appendSummary(label: String, s: Summary) {
        val rate = if (s.lostRate < 0) "n/a" else "%.1f%%".format(java.util.Locale.ROOT, s.lostRate * 100)
        appendLine("$label: shown=${s.shown} lost=${s.lost} lostRate=$rate")
        for ((reason, count) in s.byReason.entries.sortedByDescending { it.value }) {
            appendLine("  lost ${reason.name}=$count")
        }
        for ((reason, count) in s.readingLevel.entries.sortedByDescending { it.value }) {
            appendLine("  reading ${reason.name}=$count")
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 200
    }
}

/** Process-wide ledger the pipeline records into; the diagnostics UI reads it. */
object LostLineDiagnostics {
    private val ledger = LostLineLedger()

    fun beginSession() = ledger.beginSession()
    fun endSession() = ledger.endSession()
    fun summary(): LostLineLedger.Summary = ledger.summary()
    fun lastSessionSummary(): LostLineLedger.Summary? = ledger.lastSessionSummary()
    fun snapshot(): List<LostLineLedger.Event> = ledger.snapshot()
    fun export(): String = ledger.export()
    fun clear() = ledger.clear()

    fun recordShown(subtitleId: Long, capturedAtMillis: Long) =
        ledger.recordShown(subtitleId, capturedAtMillis)

    fun recordLost(
        reason: LostLineReason,
        subtitleId: Long = 0L,
        capturedAtMillis: Long = -1L,
        enqueuedAtMillis: Long = -1L,
        sourceChars: Int = 0,
        atMillis: Long = System.currentTimeMillis(),
    ) = ledger.recordLost(
        LostLineLedger.Event(
            atMillis = atMillis,
            subtitleId = subtitleId,
            reason = reason,
            capturedAtMillis = capturedAtMillis,
            enqueuedAtMillis = enqueuedAtMillis,
            sourceChars = sourceChars,
        ),
    )
}
