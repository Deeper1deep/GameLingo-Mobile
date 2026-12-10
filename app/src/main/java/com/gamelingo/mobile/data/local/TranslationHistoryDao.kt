package com.gamelingo.mobile.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Result of an atomic history write: the row id (-1 when skipped as a duplicate) and rows pruned. */
data class HistoryWriteResult(val rowId: Long, val prunedRows: Int)

@Dao
interface TranslationHistoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: TranslationHistoryEntity): Long

    @Query("SELECT * FROM translation_history ORDER BY created_at DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<TranslationHistoryEntity>>

    @Query(
        "SELECT * FROM translation_history " +
            "WHERE source_text LIKE '%' || :query || '%' " +
            "OR translated_text LIKE '%' || :query || '%' " +
            "OR character_name LIKE '%' || :query || '%' " +
            "ORDER BY created_at DESC LIMIT :limit",
    )
    fun search(query: String, limit: Int = 200): Flow<List<TranslationHistoryEntity>>

    @Query("SELECT COUNT(*) FROM translation_history")
    fun observeCount(): Flow<Int>

    @Query(
        "UPDATE translation_history SET source_text = :source, translated_text = :translated, " +
            "engine = :engine, was_cached = :cached, created_at = :createdAt, status = :status WHERE id = :id",
    )
    suspend fun updateEntry(
        id: Long,
        source: String,
        translated: String,
        engine: String,
        cached: Boolean,
        createdAt: Long,
        status: String = TranslationHistoryEntity.STATUS_TRANSLATED,
    )

    /** Id of a row with exactly this pair written at or after [since], or null. */
    @Query(
        "SELECT id FROM translation_history WHERE source_text = :source " +
            "AND translated_text = :translated AND created_at >= :since LIMIT 1",
    )
    suspend fun findRecentDuplicate(source: String, translated: String, since: Long): Long?

    @Query("DELETE FROM translation_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM translation_history")
    suspend fun clear()

    // ---- Retention pruning (age + row cap), always inside the write transaction ----

    @Query("DELETE FROM translation_history WHERE created_at < :cutoffMillis")
    suspend fun deleteOlderThan(cutoffMillis: Long): Int

    @Query(
        "DELETE FROM translation_history WHERE id NOT IN " +
            "(SELECT id FROM translation_history ORDER BY created_at DESC, id DESC LIMIT :maxRows)",
    )
    suspend fun deleteBeyondLimit(maxRows: Int): Int

    /** Deletes rows older than [cutoffMillis] and beyond the newest [maxRows]; returns rows deleted. */
    @Transaction
    suspend fun prune(cutoffMillis: Long, maxRows: Int): Int =
        deleteOlderThan(cutoffMillis) + deleteBeyondLimit(maxRows.coerceAtLeast(1))

    /** Insert + prune as one transaction: the table can never grow past the cap between writes. */
    @Transaction
    suspend fun insertAndPrune(
        entry: TranslationHistoryEntity,
        cutoffMillis: Long,
        maxRows: Int,
    ): HistoryWriteResult {
        val id = insert(entry)
        return HistoryWriteResult(rowId = id, prunedRows = deleteOlderThan(cutoffMillis) + deleteBeyondLimit(maxRows.coerceAtLeast(1)))
    }

    /**
     * Duplicate check + insert + prune as one transaction, so two concurrent
     * id-less records of the same pair cannot both pass the check and insert.
     * [HistoryWriteResult.rowId] is -1 when the pair was already present.
     */
    @Transaction
    suspend fun insertUnlessRecentDuplicate(
        entry: TranslationHistoryEntity,
        duplicateSinceMillis: Long,
        cutoffMillis: Long,
        maxRows: Int,
    ): HistoryWriteResult {
        val pruned = deleteOlderThan(cutoffMillis) + deleteBeyondLimit(maxRows.coerceAtLeast(1))
        val duplicate = findRecentDuplicate(entry.sourceText, entry.translatedText, duplicateSinceMillis)
        if (duplicate != null) return HistoryWriteResult(rowId = -1L, prunedRows = pruned)
        val id = insert(entry)
        // The insert itself may push the table one row past the cap.
        return HistoryWriteResult(rowId = id, prunedRows = pruned + deleteBeyondLimit(maxRows.coerceAtLeast(1)))
    }

    /** Update + prune as one transaction; returns rows pruned. */
    @Transaction
    suspend fun updateAndPrune(
        id: Long,
        entry: TranslationHistoryEntity,
        cutoffMillis: Long,
        maxRows: Int,
    ): Int {
        updateEntry(
            id, entry.sourceText, entry.translatedText, entry.engine,
            entry.wasCached, entry.createdAt, entry.status,
        )
        return deleteOlderThan(cutoffMillis) + deleteBeyondLimit(maxRows.coerceAtLeast(1))
    }
}
