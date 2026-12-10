package com.gamelingo.mobile.core.diagnostics

/**
 * Bounded in-memory trace of translation outcomes. METADATA ONLY: stage,
 * engine id, text LENGTHS, issue names, retry/reject flags and timings.
 * It never stores source or translated text, never touches disk and is
 * never uploaded. Lost when the process ends.
 */
object PipelineTrace {

    data class Event(
        val atMillis: Long,
        val subtitleId: Long,
        val outcome: String,
        val engineId: String,
        val sourceChars: Int,
        val outputChars: Int,
        val issues: List<String>,
        val retried: Boolean,
        val fromCache: Boolean,
        val engineMillis: Long,
        /** Time the line waited in the worker queue before processing; -1 unknown. */
        val queueWaitMillis: Long = -1L,
        /** Capture-to-result latency for this line; -1 unknown. */
        val totalMillis: Long = -1L,
        /** Lines carried by the request that answered this line (1 = single). */
        val batchSize: Int = 1,
    )

    /**
     * OCR stage, METADATA ONLY: sizes, counts and timings, never text, token ids or pixels.
     * [meanConfidence] is null when the recogniser reported none (shown as "unavailable", never as 0).
     */
    data class OcrEvent(
        val atMillis: Long,
        val frameW: Int,
        val frameH: Int,
        val cropW: Int,
        val cropH: Int,
        /** Active custom region in frame pixels as "l,t,r,b", or null when none. */
        val regionPx: String?,
        val blocks: Int,
        val meanConfidence: Float?,
        val rawChars: Int,
        val normalizedChars: Int,
        val preprocess: String,
        val ocrMillis: Long,
    )

    const val CAPACITY = 200
    const val OCR_CAPACITY = 60

    private val ocrEvents = ArrayDeque<OcrEvent>()

    fun recordOcr(event: OcrEvent) = synchronized(ocrEvents) {
        ocrEvents.addLast(event)
        while (ocrEvents.size > OCR_CAPACITY) ocrEvents.removeFirst()
    }

    fun ocrSnapshot(): List<OcrEvent> = synchronized(ocrEvents) { ocrEvents.toList() }

    private val events = ArrayDeque<Event>()

    fun record(event: Event) = synchronized(events) {
        events.addLast(event)
        while (events.size > CAPACITY) events.removeFirst()
    }

    fun snapshot(): List<Event> = synchronized(events) { events.toList() }

    /**
     * Stage-latency aggregates over the recorded events, so speed work is
     * measured (queue wait vs engine vs total, batch sizes) instead of
     * guessed. Percentiles are nearest-rank; -1 when nothing was recorded.
     */
    data class LatencySummary(
        val events: Int,
        val queueWaitP50Ms: Long,
        val queueWaitP95Ms: Long,
        val engineP50Ms: Long,
        val engineP95Ms: Long,
        val totalP50Ms: Long,
        val totalP95Ms: Long,
        val batchedEvents: Int,
        val maxBatchSize: Int,
    )

    fun latencySummary(): LatencySummary {
        val all = snapshot()
        fun percentile(values: List<Long>, fraction: Double): Long {
            if (values.isEmpty()) return -1L
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(fraction * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
        val queueWaits = all.map { it.queueWaitMillis }.filter { it >= 0L }
        val engines = all.map { it.engineMillis }.filter { it >= 0L }
        val totals = all.map { it.totalMillis }.filter { it >= 0L }
        return LatencySummary(
            events = all.size,
            queueWaitP50Ms = percentile(queueWaits, 0.50),
            queueWaitP95Ms = percentile(queueWaits, 0.95),
            engineP50Ms = percentile(engines, 0.50),
            engineP95Ms = percentile(engines, 0.95),
            totalP50Ms = percentile(totals, 0.50),
            totalP95Ms = percentile(totals, 0.95),
            batchedEvents = all.count { it.batchSize > 1 },
            maxBatchSize = all.maxOfOrNull { it.batchSize } ?: 0,
        )
    }

    /** Per-engine latency, so local vs online timing compares on one screen. */
    data class EngineLatency(
        val engineId: String,
        val events: Int,
        val engineP50Ms: Long,
        val engineP95Ms: Long,
        val totalP50Ms: Long,
        val lastEngineMs: Long,
    )

    /**
     * Latency grouped by base engine id (tags stripped), most recent
     * engine first. Recorded in release builds too: metadata only
     * (engine id + timings), never text.
     */
    fun latencyByEngine(): List<EngineLatency> {
        val all = snapshot().filter { it.outcome == "accepted" || it.outcome == "rescued" }
        fun percentile(values: List<Long>, fraction: Double): Long {
            if (values.isEmpty()) return -1L
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(fraction * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
        return all.groupBy { it.engineId.substringBefore('+') }
            .map { (engine, events) ->
                EngineLatency(
                    engineId = engine,
                    events = events.size,
                    engineP50Ms = percentile(events.map { it.engineMillis }.filter { it >= 0L }, 0.50),
                    engineP95Ms = percentile(events.map { it.engineMillis }.filter { it >= 0L }, 0.95),
                    totalP50Ms = percentile(events.map { it.totalMillis }.filter { it >= 0L }, 0.50),
                    lastEngineMs = events.last().engineMillis,
                )
            }
            .sortedByDescending { engine ->
                all.lastIndexOfFirst { it.engineId.substringBefore('+') == engine.engineId }
            }
    }

    fun clear() {
        synchronized(events) { events.clear() }
        synchronized(ocrEvents) { ocrEvents.clear() }
    }

    /** Plain-text summary for sharing. Contains no subtitle content. */
    fun export(): String = buildString {
        appendLine("GameLingo pipeline trace (metadata only, no subtitle text)")
        append(LostLineDiagnostics.export())
        appendLine("not recorded: token ids, attention masks, model-internal tensors, raw OCR text (opt-in not implemented)")
        for (o in ocrSnapshot()) {
            appendLine(
                "t=${o.atMillis} ocr frame=${o.frameW}x${o.frameH} crop=${o.cropW}x${o.cropH} " +
                    "region=${o.regionPx ?: "none"} blocks=${o.blocks} " +
                    "conf=${o.meanConfidence?.let { "%.2f".format(java.util.Locale.ROOT, it) } ?: "unavailable"} " +
                    "raw=${o.rawChars}c norm=${o.normalizedChars}c pre=${o.preprocess} ms=${o.ocrMillis}",
            )
        }
        val summary = latencySummary()
        appendLine(
            "latency events=${summary.events} queueWait p50=${summary.queueWaitP50Ms}ms " +
                "p95=${summary.queueWaitP95Ms}ms engine p50=${summary.engineP50Ms}ms " +
                "p95=${summary.engineP95Ms}ms total p50=${summary.totalP50Ms}ms " +
                "p95=${summary.totalP95Ms}ms batched=${summary.batchedEvents} " +
                "maxBatch=${summary.maxBatchSize}",
        )
        for (engine in latencyByEngine()) {
            appendLine(
                "engineLatency ${engine.engineId} events=${engine.events} " +
                    "engine p50=${engine.engineP50Ms}ms p95=${engine.engineP95Ms}ms " +
                    "total p50=${engine.totalP50Ms}ms last=${engine.lastEngineMs}ms",
            )
        }
        for (e in snapshot()) {
            appendLine(
                "t=${e.atMillis} id=${e.subtitleId} ${e.outcome} engine=${e.engineId} " +
                    "src=${e.sourceChars}c out=${e.outputChars}c ms=${e.engineMillis} " +
                    "qw=${e.queueWaitMillis} total=${e.totalMillis} batch=${e.batchSize} " +
                    "retry=${e.retried} cache=${e.fromCache} issues=${e.issues.joinToString(",")}",
            )
        }
    }
}
