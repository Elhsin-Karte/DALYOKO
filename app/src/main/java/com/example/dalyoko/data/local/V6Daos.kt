package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ContextPinDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ContextPinEntity)

    @Query("SELECT * FROM context_pins WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC")
    fun observeByConversation(conversationId: String): Flow<List<ContextPinEntity>>

    @Query("SELECT * FROM context_pins WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC")
    suspend fun getByConversation(conversationId: String): List<ContextPinEntity>

    @Query("DELETE FROM context_pins WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM context_pins WHERE conversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
}

@Dao
interface ContextReferenceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ContextReferenceEntity)

    @Query("SELECT * FROM context_references WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC")
    fun observeByConversation(conversationId: String): Flow<List<ContextReferenceEntity>>

    @Query("SELECT * FROM context_references WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC")
    suspend fun getByConversation(conversationId: String): List<ContextReferenceEntity>

    @Query("SELECT * FROM context_references WHERE conversationId = :conversationId AND kind = :kind ORDER BY createdAt ASC")
    suspend fun getByKind(conversationId: String, kind: String): List<ContextReferenceEntity>

    @Query("DELETE FROM context_references WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM context_references WHERE conversationId = :conversationId AND kind = :kind")
    suspend fun deleteByKind(conversationId: String, kind: String)
}

@Dao
interface SegmentSummaryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SegmentSummaryEntity)

    @Query("SELECT * FROM segment_summaries WHERE segmentKey = :segmentKey LIMIT 1")
    suspend fun getByKey(segmentKey: String): SegmentSummaryEntity?

    @Query("SELECT * FROM segment_summaries WHERE segmentKey IN (:keys)")
    suspend fun getByKeys(keys: List<String>): List<SegmentSummaryEntity>

    @Query("SELECT COUNT(*) FROM segment_summaries")
    suspend fun countAll(): Int
}

@Dao
interface ContextCheckpointMetaDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ContextCheckpointMetaEntity)

    @Query("SELECT * FROM context_checkpoints WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ContextCheckpointMetaEntity?

    @Query("SELECT * FROM context_checkpoints WHERE rootMessageId = :rootMessageId LIMIT 1")
    suspend fun getByRootMessageId(rootMessageId: String): ContextCheckpointMetaEntity?

    @Query("SELECT * FROM context_checkpoints WHERE conversationId = :conversationId ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestForConversation(conversationId: String): ContextCheckpointMetaEntity?

    @Query("SELECT * FROM context_checkpoints WHERE conversationId = :conversationId ORDER BY createdAt DESC")
    fun observeByConversation(conversationId: String): Flow<List<ContextCheckpointMetaEntity>>
}

@Dao
interface PersistentDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PersistentDraftEntity)

    @Query("SELECT * FROM persistent_drafts WHERE conversationId = :conversationId LIMIT 1")
    suspend fun get(conversationId: String): PersistentDraftEntity?

    @Query("SELECT * FROM persistent_drafts WHERE conversationId = :conversationId LIMIT 1")
    fun observe(conversationId: String): Flow<PersistentDraftEntity?>

    @Query("SELECT * FROM persistent_drafts ORDER BY updatedAt DESC")
    suspend fun getAll(): List<PersistentDraftEntity>

    @Query("DELETE FROM persistent_drafts WHERE conversationId = :conversationId")
    suspend fun delete(conversationId: String)

    @Transaction
    suspend fun deleteIfRowMatches(conversationId: String, text: String, stagedJson: String, updatedAt: Long): Int {
        val cur = get(conversationId) ?: return 0
        if (cur.text != text || cur.stagedJson != stagedJson || cur.updatedAt != updatedAt) return 0
        delete(conversationId)
        return 1
    }
}

@Dao
interface ScheduledTaskDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ScheduledTaskEntity)

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id LIMIT 1")
    suspend fun get(id: String): ScheduledTaskEntity?

    @Query("SELECT * FROM scheduled_tasks ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks ORDER BY createdAt ASC, id ASC")
    suspend fun getAll(): List<ScheduledTaskEntity>

    @Query("SELECT * FROM scheduled_tasks WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC")
    fun observeByConversation(conversationId: String): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks WHERE state IN (:states)")
    suspend fun getByStates(states: List<String>): List<ScheduledTaskEntity>

    @Query(
        "UPDATE scheduled_tasks SET state = :state, reason = :reason, lastRunId = :lastRunId, lastResultNodeId = :lastResultNodeId, updatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun updateState(
        id: String,
        state: String,
        reason: String?,
        lastRunId: String?,
        lastResultNodeId: String?,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun deleteById(id: String)
}
