package com.example.dalyoko.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "trial_baselines")
data class TrialBaselineEntity(
    @PrimaryKey val groupId: String,
    val rootPath: String,
    val versionTag: String,
    val sourceWorkspaceKey: String,
    val fileCount: Int,
    val skippedCount: Int,
    val skippedSummaryJson: String = "[]",
    val frozenAt: Long,
)

@Entity(
    tableName = "trial_baseline_files",
    indices = [Index(value = ["groupId", "relativePath"], unique = true)],
)
data class TrialBaselineFileEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val relativePath: String,
    val sha256: String? = null,
    val sizeBytes: Long = 0L,
    val included: Boolean,
    val skipReason: String? = null,
)

@Entity(
    tableName = "trial_attempts",
    indices = [Index(value = ["branchId"]), Index(value = ["groupId"])],
)
data class TrialAttemptEntity(
    @PrimaryKey val id: String,
    val branchId: String,
    val groupId: String,
    val runId: String? = null,
    val status: String,
    val resultSummary: String = "",
    val error: String? = null,
    val costMicros: Long = 0L,
    val deltaApplied: Boolean = false,
    val deltaError: String? = null,
    val skippedJson: String = "[]",
    val createdAt: Long,
    val finishedAt: Long? = null,
)
