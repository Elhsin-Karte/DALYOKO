package com.example.dalyoko.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object RunAcceptanceStatuses {
    const val VERIFIED_ALL = "VERIFIED_ALL"
    const val PARTIAL = "PARTIAL"
    const val NOT_DELIVERED = "NOT_DELIVERED"
    const val PENDING_USER_CONFIRM = "PENDING_USER_CONFIRM"
    const val NO_EXPECTATIONS = "NO_EXPECTATIONS"
}

object RunArtifactStatuses {
    const val DELIVERED = "DELIVERED"
    const val MISSING = "MISSING"
    const val FORMAT_INVALID = "FORMAT_INVALID"
    const val CONTENT_UNQUALIFIED = "CONTENT_UNQUALIFIED"
    const val PENDING_USER_CONFIRM = "PENDING_USER_CONFIRM"
    const val CONTENT_UNVERIFIED = "CONTENT_UNVERIFIED"
    const val INVALID_CONDITION = "INVALID_CONDITION"
}

object ArtifactDeliveryChannels {
    const val WORKSPACE_FILE = "WORKSPACE_FILE"
    const val EXTERNAL_APP = "EXTERNAL_APP"
}

@Entity(
    tableName = "run_acceptance_specs",
    indices = [Index("conversationId")],
)
data class RunAcceptanceSpecEntity(
    @PrimaryKey val runId: String,
    val conversationId: String,
    val status: String,
    val statusLabel: String,
    val expectedCount: Int,
    val deliveredCount: Int,
    val providerProfileId: String,
    val model: String,
    val permissionMode: String,
    val budgetPoolKey: String,
    val inputSeed: String,
    val preferDemo: Boolean,
    val workspaceRootPath: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(
    tableName = "run_expected_artifacts",
    indices = [Index("runId")],
)
data class RunExpectedArtifactEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val label: String,
    val relativePath: String,
    val format: String,
    val conditionJson: String,
    val deliveryChannel: String,
    val status: String,
    val detail: String,
    val actualSha256: String?,
    val actualSizeBytes: Long,
    val consecutiveFailures: Int,
    val lastAttemptFingerprint: String?,
    val externalOpenedAt: Long?,
    val userConfirmedAt: Long?,
    val evidenceJson: String,
    val updatedAt: Long,
)
