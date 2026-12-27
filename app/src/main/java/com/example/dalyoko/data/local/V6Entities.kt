package com.example.dalyoko.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "context_pins",
    indices = [Index("conversationId")],
)
data class ContextPinEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val text: String,
    val sourceMessageId: String? = null,
    val sourceBranchLeafId: String? = null,
    val createdAt: Long,
)

@Entity(
    tableName = "context_references",
    indices = [Index("conversationId")],
)
data class ContextReferenceEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val kind: String,
    val targetId: String,
    val branchLeafId: String? = null,
    val label: String = "",
    val createdAt: Long,
)

object ContextReferenceKinds {
    const val MESSAGE = "MESSAGE"
    const val ATTACHMENT = "ATTACHMENT"
    const val TOOL_GROUP = "TOOL_GROUP"
}

@Entity(tableName = "segment_summaries")
data class SegmentSummaryEntity(
    @PrimaryKey val segmentKey: String,
    val nodeIdsJson: String,
    val sourceMessageIdsJson: String,
    val title: String,
    val summary: String,
    val keywords: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "context_checkpoints",
    indices = [Index("conversationId")],
)
data class ContextCheckpointMetaEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val sourceLeafId: String?,
    val rootMessageId: String,
    val summaryItemsJson: String,
    val selectedToolGroupsJson: String,
    val selectedAttachmentIdsJson: String,
    val recentTurns: Int,
    val v4InputTokens: Long,
    val v6InputTokens: Long,
    val createdAt: Long,
)

@Entity(tableName = "persistent_drafts")
data class PersistentDraftEntity(
    @PrimaryKey val conversationId: String,
    val text: String,
    val stagedJson: String,
    val expectedLeafId: String? = null,
    val updatedAt: Long,
)

object ScheduleStates {
    const val PENDING_CONFIRM = "PENDING_CONFIRM"
    const val WAITING_BUDGET = "WAITING_BUDGET"
    const val RESULT_REVIEW = "RESULT_REVIEW"
    const val INTERRUPTED = "INTERRUPTED"
    const val COMPLETED = "COMPLETED"
    const val RUNNING = "RUNNING"

    val DISPLAY_STATES = listOf(PENDING_CONFIRM, WAITING_BUDGET, RESULT_REVIEW, INTERRUPTED, COMPLETED)

    fun label(state: String): String = when (state) {
        PENDING_CONFIRM -> "待确认"
        WAITING_BUDGET -> "等待预算"
        RESULT_REVIEW -> "结果待核对"
        INTERRUPTED -> "已中断"
        COMPLETED -> "已完成"
        RUNNING -> "运行中"
        else -> state
    }
}

@Entity(
    tableName = "scheduled_tasks",
    indices = [Index("conversationId"), Index("state")],
)
data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val snapshotId: String? = null,
    val state: String,
    val title: String,
    val draftText: String,
    val attachmentRefsJson: String = "[]",
    val branchLeafId: String? = null,
    val providerProfileId: String,
    val model: String,
    val permissionMode: String,
    val lastRunId: String? = null,
    val lastResultNodeId: String? = null,
    val reason: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val toolGroupsJson: String = "[]",
)
