package com.example.dalyoko.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "trial_groups",
    indices = [Index("sourceConversationId")],
)
data class TrialGroupEntity(
    @PrimaryKey val id: String,
    val sourceConversationId: String,
    val baseNodeId: String,
    val sharedPoolKey: String,
    val sharedBudgetLimitMicros: Long,
    val sharedMaxRequests: Int,
    val title: String,
    val createdAt: Long,
)

object TrialStatuses {
    const val CREATED = "CREATED"
    const val RUNNING = "RUNNING"
    const val COMPLETED = "COMPLETED"
    const val BUDGET_STOPPED = "BUDGET_STOPPED"
    const val STOPPED = "STOPPED"
    const val FAILED = "FAILED"
    const val RESULT_REVIEW = "RESULT_REVIEW"
}

@Entity(
    tableName = "trial_branches",
    indices = [Index("groupId")],
)
data class TrialBranchEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val side: String,
    val trialConversationId: String,
    val instruction: String,
    val status: String,
    val runId: String? = null,
    val resultSummary: String = "",
    val resultMessageId: String? = null,
    val costMicros: Long = 0L,
    val error: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "trial_file_changes",
    indices = [Index("branchId")],
)
data class TrialFileChangeEntity(
    @PrimaryKey val id: String,
    val branchId: String,
    val relativePath: String,
    val changeType: String,
    val baseHash: String? = null,
    val segmentsJson: String,
    val updatedAt: Long,
)

object TrialChangeTypes {
    const val MODIFIED = "MODIFIED"
    const val CREATED = "CREATED"
    const val DELETED = "DELETED"
    const val BINARY_MODIFIED = "BINARY_MODIFIED"
    const val BINARY_CREATED = "BINARY_CREATED"

    fun isBinary(changeType: String): Boolean = changeType == BINARY_MODIFIED || changeType == BINARY_CREATED
}

@Entity(
    tableName = "trial_adoptions",
    indices = [Index("groupId")],
)
data class TrialAdoptionEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val sourceBranchId: String,
    val targetBranchId: String? = null,
    val targetLabel: String,
    val relativePath: String,
    val baseHashAtAdopt: String? = null,
    val preHash: String? = null,
    val postHash: String? = null,
    val preHunksJson: String = "[]",
    val preBytes: ByteArray? = null,
    val appliedIndicesJson: String = "ALL",
    val status: String = "ACTIVE",
    val createdAt: Long,
    val undoneAt: Long? = null,
)

object TrialAdoptionStatuses {
    const val ACTIVE = "ACTIVE"
    const val UNDONE = "UNDONE"
    const val PREPARED = "PREPARED"
    const val RESULT_REVIEW = "RESULT_REVIEW"
}

@Entity(
    tableName = "trial_result_cards",
    indices = [Index("branchId")],
)
data class TrialResultCardEntity(
    @PrimaryKey val id: String,
    val branchId: String,
    val format: String,
    val filePath: String,
    val fileExists: Boolean,
    val readable: Boolean,
    val formatValid: Boolean,
    val checkDetail: String,
    val statusLabel: String,
    val sourceConversationId: String,
    val sourceMessageId: String? = null,
    val createdAt: Long,
)

object TrialResultFormats {
    const val MD = "MD"
    const val TXT = "TXT"
    const val CSV = "CSV"
    const val PDF = "PDF"
}
