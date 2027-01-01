package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query(
        """
        SELECT c.id AS id, c.title AS title, c.modelId AS modelId, c.updatedAt AS updatedAt,
               COALESCE(
                   (SELECT content FROM messages WHERE id = c.currentLeafId),
                   (SELECT content FROM messages WHERE conversationId = c.id ORDER BY createdAt DESC LIMIT 1)
               ) AS lastMessage
        FROM conversations c
        ORDER BY c.updatedAt DESC
        """,
    )
    fun observeSummaries(): Flow<List<ConversationSummary>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observe(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC, id DESC")
    suspend fun getAll(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE workspaceId = :workspaceId ORDER BY updatedAt DESC, id DESC")
    suspend fun getByWorkspace(workspaceId: String): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE workspaceId = :workspaceId ORDER BY updatedAt DESC, id DESC")
    fun observeByWorkspace(workspaceId: String): Flow<List<ConversationEntity>>

    @Query(
        "SELECT * FROM conversations WHERE sourceConversationId = :sourceConversationId ORDER BY createdAt ASC, id ASC",
    )
    suspend fun getBySourceConversationId(sourceConversationId: String): List<ConversationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(conversation: ConversationEntity)

    @Query("UPDATE conversations SET currentLeafId = :leafId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateLeaf(id: String, leafId: String?, updatedAt: Long)

    @Query(
        "UPDATE conversations SET currentLeafId = :leafId, updatedAt = :updatedAt WHERE id = :id " +
            "AND ((currentLeafId IS NULL AND :expectedCurrentLeafId IS NULL) OR currentLeafId = :expectedCurrentLeafId)",
    )
    suspend fun updateLeafIfCurrent(id: String, leafId: String?, expectedCurrentLeafId: String?, updatedAt: Long): Int

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, updatedAt: Long)

    @Query("UPDATE conversations SET modelId = :modelId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateModel(id: String, modelId: String, updatedAt: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId")
    fun observeByConversation(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId")
    fun observeAllByConversation(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId")
    suspend fun getByConversation(conversationId: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: String): MessageEntity?

    @Query(
        """
        SELECT * FROM messages
        WHERE trim(:query) <> ''
          AND (
              instr(lower(content), lower(trim(:query))) > 0
              OR instr(lower(COALESCE(reasoningContent, '')), lower(trim(:query))) > 0
          )
        ORDER BY createdAt DESC, id DESC
        LIMIT 200
        """,
    )
    fun search(query: String): Flow<List<MessageEntity>>

    @Query(
        """
        SELECT * FROM messages
        WHERE conversationId = :conversationId AND sourceMessageId = :sourceMessageId
        ORDER BY createdAt ASC, id ASC
        LIMIT 1
        """,
    )
    suspend fun getBySourceMessageId(conversationId: String, sourceMessageId: String): MessageEntity?

    @Query(
        """
        SELECT * FROM messages
        WHERE conversationId = :conversationId AND sourceMessageId IS NOT NULL
        ORDER BY createdAt ASC, id ASC
        """,
    )
    suspend fun getBySourceMessageIds(conversationId: String): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    @Update
    suspend fun update(message: MessageEntity)

    @Query("UPDATE messages SET status = 'INTERRUPTED' WHERE status = 'STREAMING'")
    suspend fun interruptStreaming(): Int
}

@Dao
interface AgentRunDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: AgentRunEntity)

    @Query("SELECT * FROM agent_runs ORDER BY startedAt DESC, id DESC")
    fun observeAll(): Flow<List<AgentRunEntity>>

    @Query("SELECT * FROM agent_runs WHERE id = :id")
    fun observe(id: String): Flow<AgentRunEntity?>

    @Query("SELECT * FROM agent_runs WHERE id = :id")
    suspend fun get(id: String): AgentRunEntity?

    @Query("SELECT * FROM agent_runs WHERE conversationId = :conversationId ORDER BY startedAt DESC, id DESC LIMIT 1")
    suspend fun getLatestForConversation(conversationId: String): AgentRunEntity?

    @Query("SELECT * FROM agent_runs WHERE conversationId = :conversationId ORDER BY startedAt DESC, id DESC LIMIT 1")
    fun observeLatestForConversation(conversationId: String): Flow<AgentRunEntity?>

    @Query("SELECT * FROM agent_runs WHERE conversationId = :conversationId AND status = 'FAILED' ORDER BY startedAt DESC, id DESC LIMIT 1")
    suspend fun getLatestFailedForConversation(conversationId: String): AgentRunEntity?

    @Query(
        "UPDATE agent_runs SET status = :status, error = :error, finishedAt = :finishedAt WHERE id = :id",
    )
    suspend fun finish(id: String, status: String, error: String?, finishedAt: Long)

    @Query("UPDATE agent_runs SET status = :status WHERE id = :id")
    suspend fun setStatus(id: String, status: String)

    @Query("UPDATE agent_runs SET status = :status WHERE status = :fromStatus")
    suspend fun replaceStatus(fromStatus: String, status: String)

    @Query(
        "UPDATE agent_runs SET status = 'INTERRUPTED', finishedAt = :now WHERE status IN ('WAITING', 'RUNNING')",
    )
    suspend fun interruptActive(now: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addStep(step: RunStepEntity)

    @Query("SELECT * FROM run_steps WHERE runId = :runId ORDER BY createdAt ASC, id ASC")
    fun observeSteps(runId: String): Flow<List<RunStepEntity>>

    @Query("SELECT * FROM run_steps WHERE runId = :runId ORDER BY createdAt ASC, id ASC")
    suspend fun getSteps(runId: String): List<RunStepEntity>

    @Query("SELECT s.* FROM run_steps s INNER JOIN agent_runs r ON s.runId = r.id WHERE r.conversationId = :conversationId AND s.kind = :kind ORDER BY s.createdAt ASC, s.id ASC")
    suspend fun getStepsByKindForConversation(conversationId: String, kind: String): List<RunStepEntity>
}

@Dao
interface ApprovalDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(approval: ApprovalEntity)

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM approvals
            WHERE conversationId = :conversationId
              AND toolName = :toolName
              AND decision = :decision
        )
        """,
    )
    suspend fun hasDecision(
        conversationId: String,
        toolName: String,
        decision: String,
    ): Boolean

    @Query("SELECT * FROM approvals WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    fun observeByConversation(conversationId: String): Flow<List<ApprovalEntity>>

    @Query(
        """
        DELETE FROM approvals
        WHERE conversationId = :conversationId
          AND decision = 'ALLOW_CONVERSATION'
          AND toolName IN ('web_fetch', 'web_search', 'http_fetch', 'fetch_url', 'http_request')
        """,
    )
    suspend fun revokeNetwork(conversationId: String)

    @Query(
        """
        DELETE FROM approvals
        WHERE conversationId = :conversationId
          AND decision = 'ALLOW_CONVERSATION'
          AND toolName IN (:toolNames)
        """,
    )
    suspend fun revokeToolGrants(conversationId: String, toolNames: List<String>)
}

@Dao
interface AttachmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(attachment: AttachmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(attachments: List<AttachmentEntity>)

    @Update
    suspend fun update(attachment: AttachmentEntity)

    @Query(
        "SELECT * FROM attachments WHERE conversationId = :conversationId ORDER BY createdAt ASC, id ASC",
    )
    suspend fun getByConversation(conversationId: String): List<AttachmentEntity>

    @Query("SELECT * FROM attachments WHERE messageId = :messageId ORDER BY createdAt ASC, id ASC")
    suspend fun getByMessage(messageId: String): List<AttachmentEntity>

    @Query("SELECT * FROM attachments WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    fun observeByConversation(conversationId: String): Flow<List<AttachmentEntity>>

    @Query("SELECT localPath FROM attachments WHERE localPath IS NOT NULL")
    suspend fun getAllLocalPaths(): List<String>
}

@Dao
interface WorkspaceDao {
    @Query("SELECT * FROM workspaces WHERE id = :id")
    suspend fun get(id: String): WorkspaceEntity?

    @Query("SELECT * FROM workspaces ORDER BY createdAt ASC, id ASC")
    suspend fun getAll(): List<WorkspaceEntity>

    @Query("SELECT * FROM workspaces ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<WorkspaceEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(workspace: WorkspaceEntity)
}

@Dao
interface OutputFileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(file: OutputFileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(files: List<OutputFileEntity>)

    @Query("SELECT * FROM output_files WHERE runId = :runId ORDER BY createdAt ASC, id ASC")
    fun observeByRun(runId: String): Flow<List<OutputFileEntity>>

    @Query("SELECT * FROM output_files WHERE runId = :runId ORDER BY createdAt ASC, id ASC")
    suspend fun getByRun(runId: String): List<OutputFileEntity>

    @Query("SELECT * FROM output_files WHERE workspaceId = :workspaceId ORDER BY createdAt ASC, id ASC")
    suspend fun getByWorkspace(workspaceId: String): List<OutputFileEntity>

    @Query("SELECT * FROM output_files WHERE workspaceId = :workspaceId ORDER BY createdAt ASC, id ASC")
    fun observeByWorkspace(workspaceId: String): Flow<List<OutputFileEntity>>
}

@Dao
interface FileSnapshotDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(snapshot: FileSnapshotEntity): Long

    @Query("SELECT * FROM file_snapshots WHERE runId = :runId ORDER BY createdAt ASC, id ASC")
    fun observeByRun(runId: String): Flow<List<FileSnapshotEntity>>

    @Query("SELECT * FROM file_snapshots WHERE runId = :runId ORDER BY createdAt DESC, id DESC")
    suspend fun getByRun(runId: String): List<FileSnapshotEntity>

    @Query("SELECT * FROM file_snapshots WHERE runId = :runId AND relativePath = :relativePath LIMIT 1")
    suspend fun getForPath(runId: String, relativePath: String): FileSnapshotEntity?

    @Query("UPDATE file_snapshots SET rolledBackAt = :rolledBackAt WHERE id IN (:ids) AND rolledBackAt IS NULL")
    suspend fun markRolledBack(ids: List<String>, rolledBackAt: Long): Int
}

@Dao
interface SendSnapshotDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(snapshot: SendSnapshotEntity)

    @Query("SELECT * FROM send_snapshots WHERE id = :id")
    suspend fun get(id: String): SendSnapshotEntity?

    @Query("UPDATE send_snapshots SET status = :status, pauseReason = :pauseReason, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, pauseReason: String?, updatedAt: Long)

    @Query("UPDATE send_snapshots SET status = :status, pauseReason = :pauseReason, updatedAt = :updatedAt WHERE id = :id AND status != 'CANCELLED'")
    suspend fun updateStatusIfNotCancelled(id: String, status: String, pauseReason: String?, updatedAt: Long): Int

    @Query("UPDATE send_snapshots SET status = :status, pauseReason = :pauseReason, updatedAt = :updatedAt WHERE id = :id AND status IN (:fromStatuses)")
    suspend fun updateStatusFrom(id: String, status: String, pauseReason: String?, updatedAt: Long, fromStatuses: List<String>): Int

    @Query("UPDATE send_snapshots SET status = 'ADMITTED', pauseReason = NULL, updatedAt = :updatedAt WHERE id = :id AND status != 'CANCELLED'")
    suspend fun admitUnlessCancelled(id: String, updatedAt: Long): Int

    @Query(
        """
        UPDATE send_snapshots SET status = 'ADMITTED', pauseReason = NULL, updatedAt = :updatedAt
        WHERE id = :id AND status = 'QUEUED'
          AND EXISTS (SELECT 1 FROM queued_sends WHERE snapshotId = :id)
        """,
    )
    suspend fun admitQueuedIfPresent(id: String, updatedAt: Long): Int

    @Query("UPDATE send_snapshots SET status = 'CONSUMED', pauseReason = NULL, updatedAt = :updatedAt WHERE id = :id AND status = 'ADMITTED' AND EXISTS (SELECT 1 FROM queued_sends WHERE snapshotId = :id)")
    suspend fun claimQueuedSnapshotForCommit(id: String, updatedAt: Long): Int

    @Query(
        """
        UPDATE send_snapshots SET previousRunId = :previousRunId, resultLeafId = :resultLeafId, expectedLeaf = :expectedLeaf, updatedAt = :updatedAt
        WHERE id = :id AND status = 'QUEUED'
          AND EXISTS (SELECT 1 FROM queued_sends WHERE snapshotId = :id)
        """,
    )
    suspend fun updateChainAnchorIfQueued(id: String, previousRunId: String?, resultLeafId: String?, expectedLeaf: String?, updatedAt: Long): Int

    @Query("UPDATE send_snapshots SET resultLeafId = :resultLeafId, expectedLeaf = :expectedLeaf, updatedAt = :updatedAt WHERE id = :id AND status != 'CANCELLED'")
    suspend fun updateChainLeafIfNotCancelled(id: String, resultLeafId: String?, expectedLeaf: String?, updatedAt: Long): Int

    @Query("UPDATE send_snapshots SET resultLeafId = :resultLeafId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateResultLeaf(id: String, resultLeafId: String?, updatedAt: Long)

    @Query(
        """
        SELECT s.* FROM send_snapshots s
        INNER JOIN queued_sends q ON s.id = q.snapshotId
        WHERE q.conversationId = :conversationId
        ORDER BY q.position ASC, q.createdAt ASC, q.id ASC
        """,
    )
    fun observeQueuedSnapshots(conversationId: String): Flow<List<SendSnapshotEntity>>

    @Query("SELECT * FROM send_snapshots WHERE status = 'ADMITTED'")
    suspend fun getAdmitted(): List<SendSnapshotEntity>

    @Query("DELETE FROM send_snapshots WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface QueuedSendDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: QueuedSendEntity)

    @Query("SELECT * FROM queued_sends WHERE id = :id")
    suspend fun get(id: String): QueuedSendEntity?

    @Query("SELECT * FROM queued_sends WHERE snapshotId = :snapshotId LIMIT 1")
    suspend fun getBySnapshot(snapshotId: String): QueuedSendEntity?

    @Query("SELECT * FROM queued_sends WHERE conversationId = :conversationId ORDER BY position ASC, createdAt ASC, id ASC")
    suspend fun getByConversation(conversationId: String): List<QueuedSendEntity>

    @Query("SELECT * FROM queued_sends ORDER BY position ASC, createdAt ASC, id ASC")
    fun observeAllQueueRows(): Flow<List<QueuedSendEntity>>

    @Query("SELECT MAX(position) FROM queued_sends WHERE conversationId = :conversationId")
    suspend fun maxPosition(conversationId: String): Long?

    @Query("DELETE FROM queued_sends WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM queued_sends WHERE snapshotId = :snapshotId")
    suspend fun deleteBySnapshot(snapshotId: String)

    @Query("DELETE FROM queued_sends WHERE conversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
}

@Dao
interface FileOperationDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: FileOperationEntity): Long

    @Update
    suspend fun update(entity: FileOperationEntity)

    @Query("SELECT * FROM file_operations WHERE id = :id")
    suspend fun get(id: String): FileOperationEntity?

    @Query("SELECT * FROM file_operations WHERE runId = :runId ORDER BY rowid ASC")
    suspend fun getByRun(runId: String): List<FileOperationEntity>

    @Query("SELECT * FROM file_operations WHERE runId = :runId AND relativePath = :relativePath ORDER BY rowid DESC LIMIT 1")
    suspend fun getLatestForPath(runId: String, relativePath: String): FileOperationEntity?

    @Query("SELECT * FROM file_operations WHERE runId = :runId AND relativePath = :relativePath ORDER BY rowid ASC")
    suspend fun getAllForPath(runId: String, relativePath: String): List<FileOperationEntity>

    @Query("SELECT * FROM file_operations WHERE runId = :runId ORDER BY createdAt ASC, rowid ASC")
    fun observeByRun(runId: String): Flow<List<FileOperationEntity>>

    @Query("UPDATE file_operations SET commitState = 'ROLLED_BACK', updatedAt = :updatedAt WHERE runId = :runId AND relativePath = :relativePath AND commitState IN ('COMMITTED', 'ROLLED_BACK')")
    suspend fun markRolledBackForPath(runId: String, relativePath: String, updatedAt: Long): Int

    @Query("SELECT * FROM file_operations WHERE commitState = 'PENDING_REVIEW' ORDER BY createdAt ASC")
    suspend fun getPendingReview(): List<FileOperationEntity>

    @Query("SELECT * FROM file_operations WHERE commitState != 'COMMITTED' AND commitState != 'ROLLED_BACK' AND commitState != 'CONFLICT'")
    suspend fun getUnsettled(): List<FileOperationEntity>
}
