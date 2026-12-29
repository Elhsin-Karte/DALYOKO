package com.example.dalyoko.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

object MessageRoles {
    const val USER = "USER"
    const val ASSISTANT = "ASSISTANT"
    const val TOOL = "TOOL"
    const val SYSTEM = "SYSTEM"
    const val SOURCE_IMPORT_UNKNOWN_ROLE = "IMPORT_UNKNOWN_ROLE"
}

object RunStatuses {
    const val RUNNING = "RUNNING"
    const val WAITING = "WAITING"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
    const val INTERRUPTED = "INTERRUPTED"
    const val MAX_STEPS = "MAX_STEPS"
    const val TRUNCATED = "TRUNCATED"
}

enum class ApprovalDecision {
    ALLOW_ONCE,
    ALLOW_CONVERSATION,
    DENY,
    PLAN_APPROVE_ASK,
    PLAN_APPROVE_AUTO_EDIT,
    PLAN_CONTINUE,
}

@Entity(
    tableName = "conversations",
    indices = [
        Index("workspaceId"),
        Index("sourceConversationId"),
    ],
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val currentLeafId: String? = null,
    val modelId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val workspaceId: String = "default",
    val sourceConversationId: String? = null,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("conversationId"),
        Index("parentId"),
        Index("runId"),
        Index("sourceMessageId"),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val parentId: String?,
    val role: String,
    val content: String,
    val reasoningContent: String? = null,
    val fragmentsJson: String? = null,
    val toolCallsJson: String? = null,
    val toolCallId: String? = null,
    val runId: String? = null,
    val source: String = "HARNESS",
    val status: String = "COMPLETED",
    val provider: String? = null,
    val model: String? = null,
    val createdAt: Long,
    val usageJson: String? = null,
    val sourceMessageId: String? = null,
)

@Entity(
    tableName = "agent_runs",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("conversationId"),
        Index("userMessageId"),
    ],
)
data class AgentRunEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val userMessageId: String,
    val status: String,
    val error: String? = null,
    val modelId: String,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val taskMode: Boolean = false,
)

@Entity(
    tableName = "approvals",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("runId"),
        Index("conversationId"),
        Index("toolName"),
    ],
)
data class ApprovalEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val conversationId: String,
    val messageId: String?,
    val toolName: String,
    val argumentsJson: String,
    val decision: String,
    val scope: String,
    val createdAt: Long,
)

data class ConversationSummary(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "modelId") val modelId: String,
    @ColumnInfo(name = "updatedAt") val updatedAt: Long,
    @ColumnInfo(name = "lastMessage") val lastMessage: String?,
)

@Entity(
    tableName = "attachments",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("messageId"),
        Index("conversationId"),
    ],
)
data class AttachmentEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val messageId: String,
    val fileId: String,
    val fileName: String,
    val mimeType: String? = null,
    val sizeBytes: Long = 0,
    val localPath: String? = null,
    val exportPath: String? = null,
    val isImage: Boolean = false,
    val width: Int? = null,
    val height: Int? = null,
    val createdAt: Long,
    val remoteFileId: String? = null,
)

@Entity(tableName = "workspaces")
data class WorkspaceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long,
) {
    companion object {
        const val DEFAULT_ID = "default"
        const val DEFAULT_NAME = "默认工作区"
    }
}

@Entity(
    tableName = "run_steps",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("runId"),
    ],
)
data class RunStepEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val kind: String,
    val title: String,
    val detail: String = "",
    val createdAt: Long,
)

@Entity(
    tableName = "output_files",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("runId"),
        Index("workspaceId"),
    ],
)
data class OutputFileEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val workspaceId: String = "default",
    val relativePath: String,
    val sizeBytes: Long = 0,
    val createdAt: Long,
)

@Entity(
    tableName = "file_snapshots",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["runId"]),
        Index(value = ["runId", "relativePath"], unique = true),
    ],
)
data class FileSnapshotEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val relativePath: String,
    val existedBefore: Boolean,
    val content: ByteArray? = null,
    val createdAt: Long,
    val rolledBackAt: Long? = null,
    val originalSha256: String? = null,
    val originalSizeBytes: Long? = null,
)

@Entity(
    tableName = "send_snapshots",
    indices = [Index("conversationId")],
)
data class SendSnapshotEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val providerProfileId: String,
    val providerLabel: String,
    val baseUrl: String,
    val endpointHost: String,
    val credentialVersion: String,
    val model: String,
    val thinking: String,
    val expectedLeaf: String?,
    val permissionMode: String,
    val taskMode: Boolean,
    val policyRevision: Long,
    val attachmentManifestJson: String,
    val demoMode: Boolean,
    val draftText: String,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long,
    val previousRunId: String? = null,
    val resultLeafId: String? = null,
    val budgetLimitMicros: Long? = null,
    val estimatedInputTokens: Long = 0L,
    val estimatedCostMicros: Long? = null,
    val editMessageId: String? = null,
    val retryMessageId: String? = null,
    val historyLimit: Int? = null,
    val includeFiles: Boolean = true,
    val pauseReason: String? = null,
)

@Entity(
    tableName = "queued_sends",
    indices = [
        Index("conversationId"),
        Index(value = ["snapshotId"], unique = true),
    ],
)
data class QueuedSendEntity(
    @PrimaryKey val id: String,
    val snapshotId: String,
    val conversationId: String,
    val position: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "file_operations",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("runId")],
)
data class FileOperationEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val conversationId: String,
    val workspaceKey: String,
    val relativePath: String,
    val toolName: String,
    val existedBefore: Boolean,
    val preHash: String?,
    val expectedPostHash: String?,
    val actualPostHash: String?,
    val commitState: String,
    val createdAt: Long,
    val updatedAt: Long,
    val snapshotId: String? = null,
)

@Entity(tableName = "budget_pools")
data class BudgetPoolEntity(
    @PrimaryKey val poolKey: String,
    val limitMicros: Long,
    val maxRequests: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "usage_ledger_entries",
    indices = [
        Index("dayKey"),
        Index("poolKey"),
        Index("runId"),
        Index("logicalRequestId"),
        Index("settlementState"),
        Index("providerProfileId"),
        Index("model"),
        Index("workspaceKey"),
    ],
)
data class UsageLedgerEntryEntity(
    @PrimaryKey val attemptId: String,
    val logicalRequestId: String,
    val parentAttemptId: String?,
    val poolKey: String,
    val runId: String?,
    val conversationId: String?,
    val workspaceKey: String,
    val kind: String,
    val providerProfileId: String,
    val providerLabel: String,
    val baseUrl: String,
    val endpointHost: String,
    val model: String,
    val currency: String,
    val pricingStatus: String,
    val settlementState: String,
    val promptTokens: Long?,
    val cacheHitTokens: Long?,
    val cacheMissTokens: Long?,
    val cacheWriteTokens: Long?,
    val completionTokens: Long?,
    val reasoningTokens: Long?,
    val originalAmountMicros: Long?,
    val settledCostMicros: Long?,
    val reservedCostMicros: Long,
    val maxTokensReserved: Int,
    val dayKey: String,
    val priceSnapshotJson: String?,
    val estimateBreakdownJson: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val settledAt: Long?,
)

@Entity(
    tableName = "budget_reservations",
    indices = [Index("poolKey"), Index("status")],
)
data class BudgetReservationEntity(
    @PrimaryKey val attemptId: String,
    val poolKey: String,
    val amountMicros: Long,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long,
)
