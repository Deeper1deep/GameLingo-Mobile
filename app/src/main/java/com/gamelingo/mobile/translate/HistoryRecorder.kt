package com.gamelingo.mobile.translate

import com.gamelingo.mobile.data.local.HistoryWriteResult
import com.gamelingo.mobile.data.local.TranslationHistoryDao
import com.gamelingo.mobile.data.local.TranslationHistoryEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Retention bounds for the translation history: at most [MAX_ROWS] rows and
 * nothing older than [MAX_AGE_MILLIS]. Enforced on every write (inside the
 * same Room transaction) and re-checked periodically on paths that write
 * nothing, so the table cannot grow without bound during long sessions.
 */
object HistoryRetentionPolicy {
    const val MAX_ROWS = 5_000
    const val MAX_AGE_MILLIS = 180L * 24 * 60 * 60 * 1000
    const val PRUNE_INTERVAL_MILLIS = 24L * 60 * 60 * 1000

    /** Rows created before this instant are pruned, relative to [nowMillis]. */
    fun cutoffMillis(nowMillis: Long): Long = nowMillis - MAX_AGE_MILLIS

    fun pruneDue(lastPruneMillis: Long, nowMillis: Long): Boolean =
        lastPruneMillis <= 0L || nowMillis - lastPruneMillis >= PRUNE_INTERVAL_MILLIS
}

/**
 * Diagnostic counters for history writes. Deliberately carries no user text:
 * only counts and the failing exception's type, so a Room failure is visible
 * instead of silently swallowed by the caller's best-effort runCatching.
 */
data class HistoryDiagnostics(
    val successfulWrites: Long = 0,
    val failedWrites: Long = 0,
    val prunedRows: Long = 0,
    val lastFailureType: String? = null,
    val lastFailureAtMillis: Long = 0,
)

/**
 * Writes the final translation of a subtitle to history, once.
 *
 * - The same subtitle appearance ([subtitleId]) that is published again
 *   (better text, a cache hit after a retry) UPDATES its row; it never adds
 *   a second one.
 * - A new subtitle id is a new occurrence and always gets its own row, even
 *   for identical text (the same line shown again later stays a new entry).
 * - Records without a subtitle id: the same source and translation within
 *   [DUPLICATE_WINDOW_MILLIS] is skipped, with the check and the insert in
 *   one Room transaction.
 * - Every write also prunes by age/row cap ([HistoryRetentionPolicy]) in the
 *   same transaction; a daily re-check covers duplicate/no-write paths.
 * - All entry points are serialized on one mutex, so concurrent publishers
 *   cannot race the subtitle-row map or the duplicate check.
 *
 * Only accepted translations reach this class: rejected or failed output
 * throws before publication. A store failure is counted in [diagnostics]
 * (exception type only, never user text) and rethrown to the caller.
 */
class HistoryRecorder(private val store: Store) {

    interface Store {
        /** Insert + retention prune, atomically. */
        suspend fun insert(entry: TranslationHistoryEntity, cutoffMillis: Long, maxRows: Int): HistoryWriteResult

        /** Duplicate check + insert + retention prune, atomically; rowId -1 = skipped duplicate. */
        suspend fun insertUnlessRecentDuplicate(
            entry: TranslationHistoryEntity,
            duplicateSinceMillis: Long,
            cutoffMillis: Long,
            maxRows: Int,
        ): HistoryWriteResult

        /** Update + retention prune, atomically; returns rows pruned. */
        suspend fun update(id: Long, entry: TranslationHistoryEntity, cutoffMillis: Long, maxRows: Int): Int

        /** Retention prune alone; returns rows deleted. */
        suspend fun prune(cutoffMillis: Long, maxRows: Int): Int
    }

    private val mutex = Mutex()
    private var lastPruneMillis = 0L

    private val _diagnostics = MutableStateFlow(HistoryDiagnostics())
    val diagnostics: StateFlow<HistoryDiagnostics> = _diagnostics.asStateFlow()

    private val rowBySubtitle = object : LinkedHashMap<Long, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean =
            size > MAX_TRACKED
    }

    suspend fun record(subtitleId: Long, noId: Long, entry: TranslationHistoryEntity) {
        mutex.withLock {
            try {
                val cutoff = HistoryRetentionPolicy.cutoffMillis(entry.createdAt)
                val known = if (subtitleId != noId) rowBySubtitle[subtitleId] else null
                when {
                    known != null -> {
                        val pruned = store.update(known, entry, cutoff, HistoryRetentionPolicy.MAX_ROWS)
                        noteWrite(pruned, entry.createdAt)
                    }
                    subtitleId == noId -> {
                        // Id-less records are de-duplicated inside the store
                        // transaction: check and insert cannot be raced.
                        val result = store.insertUnlessRecentDuplicate(
                            entry,
                            entry.createdAt - DUPLICATE_WINDOW_MILLIS,
                            cutoff,
                            HistoryRetentionPolicy.MAX_ROWS,
                        )
                        noteWrite(result.prunedRows, entry.createdAt)
                    }
                    else -> {
                        // A distinct subtitle id is a distinct occurrence:
                        // always its own entry, even for identical text.
                        val result = store.insert(entry, cutoff, HistoryRetentionPolicy.MAX_ROWS)
                        if (result.rowId > 0) rowBySubtitle[subtitleId] = result.rowId
                        noteWrite(result.prunedRows, entry.createdAt)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                noteFailure(error, entry.createdAt)
                throw error
            }
        }
    }

    /**
     * Keeps the ORIGINAL of a captured line that was never translated, with the reason in its status.
     * It never overwrites a row this subtitle already has (a translated row stays, a saved original is
     * not duplicated), and it is never a translation: the text is empty and nothing reads it as one.
     * A later real translation of the same subtitle upgrades the row through [record].
     */
    suspend fun recordUntranslated(subtitleId: Long, noId: Long, original: String, reason: String, capturedAt: Long) {
        if (original.isBlank()) return
        mutex.withLock {
            try {
                val cutoff = HistoryRetentionPolicy.cutoffMillis(capturedAt)
                if (subtitleId != noId && rowBySubtitle.containsKey(subtitleId)) {
                    // No write on this path: still run the periodic prune so
                    // retention does not depend on new rows arriving.
                    if (HistoryRetentionPolicy.pruneDue(lastPruneMillis, capturedAt)) {
                        val pruned = store.prune(cutoff, HistoryRetentionPolicy.MAX_ROWS)
                        noteWrite(pruned, capturedAt)
                    }
                    return
                }
                val result = store.insert(
                    TranslationHistoryEntity(
                        sourceText = original,
                        translatedText = "",
                        engine = "none",
                        wasCached = false,
                        createdAt = capturedAt,
                        status = TranslationHistoryEntity.untranslatedStatus(reason),
                    ),
                    cutoff,
                    HistoryRetentionPolicy.MAX_ROWS,
                )
                if (subtitleId != noId && result.rowId > 0) rowBySubtitle[subtitleId] = result.rowId
                noteWrite(result.prunedRows, capturedAt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                noteFailure(error, capturedAt)
                throw error
            }
        }
    }

    private fun noteWrite(prunedRows: Int, atMillis: Long) {
        lastPruneMillis = atMillis
        _diagnostics.update {
            it.copy(
                successfulWrites = it.successfulWrites + 1,
                prunedRows = it.prunedRows + prunedRows.coerceAtLeast(0),
            )
        }
    }

    private fun noteFailure(error: Exception, atMillis: Long) {
        _diagnostics.update {
            it.copy(
                failedWrites = it.failedWrites + 1,
                lastFailureType = error.javaClass.simpleName,
                lastFailureAtMillis = atMillis,
            )
        }
    }

    companion object {
        const val DUPLICATE_WINDOW_MILLIS = 20_000L
        const val MAX_TRACKED = 64

        fun over(dao: TranslationHistoryDao): HistoryRecorder = HistoryRecorder(
            object : Store {
                override suspend fun insert(entry: TranslationHistoryEntity, cutoffMillis: Long, maxRows: Int) =
                    dao.insertAndPrune(entry, cutoffMillis, maxRows)

                override suspend fun insertUnlessRecentDuplicate(
                    entry: TranslationHistoryEntity,
                    duplicateSinceMillis: Long,
                    cutoffMillis: Long,
                    maxRows: Int,
                ) = dao.insertUnlessRecentDuplicate(entry, duplicateSinceMillis, cutoffMillis, maxRows)

                override suspend fun update(
                    id: Long,
                    entry: TranslationHistoryEntity,
                    cutoffMillis: Long,
                    maxRows: Int,
                ) = dao.updateAndPrune(id, entry, cutoffMillis, maxRows)

                override suspend fun prune(cutoffMillis: Long, maxRows: Int) =
                    dao.prune(cutoffMillis, maxRows)
            },
        )
    }
}
