package com.example.dalyoko.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

const val DALYOKO_DATABASE_VERSION = 11

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        AgentRunEntity::class,
        ApprovalEntity::class,
        AttachmentEntity::class,
        WorkspaceEntity::class,
        RunStepEntity::class,
        OutputFileEntity::class,
        FileSnapshotEntity::class,
        SendSnapshotEntity::class,
        QueuedSendEntity::class,
        FileOperationEntity::class,
        BudgetPoolEntity::class,
        UsageLedgerEntryEntity::class,
        BudgetReservationEntity::class,
        ContextPinEntity::class,
        ContextReferenceEntity::class,
        SegmentSummaryEntity::class,
        ContextCheckpointMetaEntity::class,
        PersistentDraftEntity::class,
        ScheduledTaskEntity::class,
        TrialGroupEntity::class,
        TrialBranchEntity::class,
        TrialFileChangeEntity::class,
        TrialAdoptionEntity::class,
        TrialResultCardEntity::class,
        TrialBaselineEntity::class,
        TrialBaselineFileEntity::class,
        TrialAttemptEntity::class,
        RunAcceptanceSpecEntity::class,
        RunExpectedArtifactEntity::class,
    ],
    version = DALYOKO_DATABASE_VERSION,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun agentRunDao(): AgentRunDao
    abstract fun approvalDao(): ApprovalDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun workspaceDao(): WorkspaceDao
    abstract fun outputFileDao(): OutputFileDao
    abstract fun fileSnapshotDao(): FileSnapshotDao
    abstract fun sendSnapshotDao(): SendSnapshotDao
    abstract fun queuedSendDao(): QueuedSendDao
    abstract fun fileOperationDao(): FileOperationDao
    abstract fun budgetDao(): BudgetDao
    abstract fun contextPinDao(): ContextPinDao
    abstract fun contextReferenceDao(): ContextReferenceDao
    abstract fun segmentSummaryDao(): SegmentSummaryDao
    abstract fun contextCheckpointMetaDao(): ContextCheckpointMetaDao
    abstract fun persistentDraftDao(): PersistentDraftDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun trialGroupDao(): TrialGroupDao
    abstract fun trialBranchDao(): TrialBranchDao
    abstract fun trialFileChangeDao(): TrialFileChangeDao
    abstract fun trialAdoptionDao(): TrialAdoptionDao
    abstract fun trialResultCardDao(): TrialResultCardDao
    abstract fun trialBaselineDao(): TrialBaselineDao
    abstract fun trialBaselineFileDao(): TrialBaselineFileDao
    abstract fun trialAttemptDao(): TrialAttemptDao
    abstract fun runAcceptanceDao(): RunAcceptanceDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN fragmentsJson TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `attachments` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `messageId` TEXT NOT NULL,
                        `fileId` TEXT NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `mimeType` TEXT,
                        `sizeBytes` INTEGER NOT NULL,
                        `localPath` TEXT,
                        `exportPath` TEXT,
                        `isImage` INTEGER NOT NULL,
                        `width` INTEGER,
                        `height` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_attachments_messageId` ON `attachments` (`messageId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_attachments_conversationId` ON `attachments` (`conversationId`)",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `conversations` ADD COLUMN `workspaceId` TEXT NOT NULL DEFAULT 'default'",
                )
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `sourceConversationId` TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_workspaceId` ON `conversations` (`workspaceId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_sourceConversationId` ON `conversations` (`sourceConversationId`)",
                )
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `usageJson` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `sourceMessageId` TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_sourceMessageId` ON `messages` (`sourceMessageId`)",
                )
                // Legacy imports stored their source message id only inside
                // "<conversationId>:<sourceMessageId>"; recover it for IMPORT rows.
                db.execSQL(
                    """
                    UPDATE `messages`
                    SET `sourceMessageId` = substr(`id`, length(`conversationId`) + 2)
                    WHERE `source` = 'IMPORT'
                      AND `sourceMessageId` IS NULL
                      AND length(`id`) > length(`conversationId`) + 1
                      AND substr(`id`, 1, length(`conversationId`) + 1) = `conversationId` || ':'
                    """.trimIndent(),
                )
                db.execSQL("ALTER TABLE `agent_runs` ADD COLUMN `taskMode` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `attachments` ADD COLUMN `remoteFileId` TEXT")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `workspaces` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `workspaces` (`id`, `name`, `createdAt`) VALUES (?, ?, ?)",
                    arrayOf(
                        WorkspaceEntity.DEFAULT_ID,
                        WorkspaceEntity.DEFAULT_NAME,
                        System.currentTimeMillis(),
                    ),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `run_steps` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `detail` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_run_steps_runId` ON `run_steps` (`runId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `output_files` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `workspaceId` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_output_files_runId` ON `output_files` (`runId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_output_files_workspaceId` ON `output_files` (`workspaceId`)",
                )
            }
        }

        val MIGRATION_1_3 = object : Migration(1, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_1_2.migrate(db)
                MIGRATION_2_3.migrate(db)
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `file_snapshots` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `existedBefore` INTEGER NOT NULL,
                        `content` BLOB,
                        `createdAt` INTEGER NOT NULL,
                        `rolledBackAt` INTEGER,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_file_snapshots_runId` ON `file_snapshots` (`runId`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_file_snapshots_runId_relativePath` ON `file_snapshots` (`runId`, `relativePath`)",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `send_snapshots` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `providerProfileId` TEXT NOT NULL,
                        `providerLabel` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `endpointHost` TEXT NOT NULL,
                        `credentialVersion` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `thinking` TEXT NOT NULL,
                        `expectedLeaf` TEXT,
                        `permissionMode` TEXT NOT NULL,
                        `taskMode` INTEGER NOT NULL,
                        `policyRevision` INTEGER NOT NULL,
                        `attachmentManifestJson` TEXT NOT NULL,
                        `demoMode` INTEGER NOT NULL,
                        `draftText` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `previousRunId` TEXT,
                        `resultLeafId` TEXT,
                        `budgetLimitMicros` INTEGER,
                        `estimatedInputTokens` INTEGER NOT NULL DEFAULT 0,
                        `estimatedCostMicros` INTEGER,
                        `editMessageId` TEXT,
                        `retryMessageId` TEXT,
                        `historyLimit` INTEGER,
                        `includeFiles` INTEGER NOT NULL DEFAULT 1,
                        `pauseReason` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_send_snapshots_conversationId` ON `send_snapshots` (`conversationId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `queued_sends` (
                        `id` TEXT NOT NULL,
                        `snapshotId` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `position` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_queued_sends_conversationId` ON `queued_sends` (`conversationId`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_queued_sends_snapshotId` ON `queued_sends` (`snapshotId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `file_operations` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `workspaceKey` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `toolName` TEXT NOT NULL,
                        `existedBefore` INTEGER NOT NULL,
                        `preHash` TEXT,
                        `expectedPostHash` TEXT,
                        `actualPostHash` TEXT,
                        `commitState` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `snapshotId` TEXT,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_file_operations_runId` ON `file_operations` (`runId`)",
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budget_pools` (
                        `poolKey` TEXT NOT NULL,
                        `limitMicros` INTEGER NOT NULL,
                        `maxRequests` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`poolKey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `usage_ledger_entries` (
                        `attemptId` TEXT NOT NULL,
                        `logicalRequestId` TEXT NOT NULL,
                        `parentAttemptId` TEXT,
                        `poolKey` TEXT NOT NULL,
                        `runId` TEXT,
                        `conversationId` TEXT,
                        `workspaceKey` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `providerProfileId` TEXT NOT NULL,
                        `providerLabel` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `endpointHost` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `currency` TEXT NOT NULL,
                        `pricingStatus` TEXT NOT NULL,
                        `settlementState` TEXT NOT NULL,
                        `promptTokens` INTEGER,
                        `cacheHitTokens` INTEGER,
                        `cacheMissTokens` INTEGER,
                        `cacheWriteTokens` INTEGER,
                        `completionTokens` INTEGER,
                        `reasoningTokens` INTEGER,
                        `originalAmountMicros` INTEGER,
                        `settledCostMicros` INTEGER,
                        `reservedCostMicros` INTEGER NOT NULL,
                        `maxTokensReserved` INTEGER NOT NULL,
                        `dayKey` TEXT NOT NULL,
                        `priceSnapshotJson` TEXT,
                        `estimateBreakdownJson` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `settledAt` INTEGER,
                        PRIMARY KEY(`attemptId`)
                    )
                    """.trimIndent(),
                )
                listOf("dayKey", "poolKey", "runId", "logicalRequestId", "settlementState", "providerProfileId", "model", "workspaceKey").forEach { col ->
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_ledger_entries_$col` ON `usage_ledger_entries` (`$col`)")
                }
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budget_reservations` (
                        `attemptId` TEXT NOT NULL,
                        `poolKey` TEXT NOT NULL,
                        `amountMicros` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`attemptId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_reservations_poolKey` ON `budget_reservations` (`poolKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_reservations_status` ON `budget_reservations` (`status`)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `context_pins` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `sourceMessageId` TEXT,
                        `sourceBranchLeafId` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_context_pins_conversationId` ON `context_pins` (`conversationId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `context_references` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `targetId` TEXT NOT NULL,
                        `branchLeafId` TEXT,
                        `label` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_context_references_conversationId` ON `context_references` (`conversationId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `segment_summaries` (
                        `segmentKey` TEXT NOT NULL,
                        `nodeIdsJson` TEXT NOT NULL,
                        `sourceMessageIdsJson` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `summary` TEXT NOT NULL,
                        `keywords` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`segmentKey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `context_checkpoints` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `sourceLeafId` TEXT,
                        `rootMessageId` TEXT NOT NULL,
                        `summaryItemsJson` TEXT NOT NULL,
                        `selectedToolGroupsJson` TEXT NOT NULL,
                        `selectedAttachmentIdsJson` TEXT NOT NULL,
                        `recentTurns` INTEGER NOT NULL,
                        `v4InputTokens` INTEGER NOT NULL,
                        `v6InputTokens` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_context_checkpoints_conversationId` ON `context_checkpoints` (`conversationId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `persistent_drafts` (
                        `conversationId` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `stagedJson` TEXT NOT NULL,
                        `expectedLeafId` TEXT,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`conversationId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `scheduled_tasks` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `snapshotId` TEXT,
                        `state` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `draftText` TEXT NOT NULL,
                        `attachmentRefsJson` TEXT NOT NULL,
                        `branchLeafId` TEXT,
                        `providerProfileId` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `permissionMode` TEXT NOT NULL,
                        `lastRunId` TEXT,
                        `lastResultNodeId` TEXT,
                        `reason` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `toolGroupsJson` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_tasks_conversationId` ON `scheduled_tasks` (`conversationId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_tasks_state` ON `scheduled_tasks` (`state`)")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_groups` (
                        `id` TEXT NOT NULL,
                        `sourceConversationId` TEXT NOT NULL,
                        `baseNodeId` TEXT NOT NULL,
                        `sharedPoolKey` TEXT NOT NULL,
                        `sharedBudgetLimitMicros` INTEGER NOT NULL,
                        `sharedMaxRequests` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_groups_sourceConversationId` ON `trial_groups` (`sourceConversationId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_branches` (
                        `id` TEXT NOT NULL,
                        `groupId` TEXT NOT NULL,
                        `side` TEXT NOT NULL,
                        `trialConversationId` TEXT NOT NULL,
                        `instruction` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `runId` TEXT,
                        `resultSummary` TEXT NOT NULL,
                        `resultMessageId` TEXT,
                        `costMicros` INTEGER NOT NULL,
                        `error` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_branches_groupId` ON `trial_branches` (`groupId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_file_changes` (
                        `id` TEXT NOT NULL,
                        `branchId` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `changeType` TEXT NOT NULL,
                        `baseHash` TEXT,
                        `segmentsJson` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_file_changes_branchId` ON `trial_file_changes` (`branchId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_adoptions` (
                        `id` TEXT NOT NULL,
                        `groupId` TEXT NOT NULL,
                        `sourceBranchId` TEXT NOT NULL,
                        `targetBranchId` TEXT,
                        `targetLabel` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `baseHashAtAdopt` TEXT,
                        `preHash` TEXT,
                        `postHash` TEXT,
                        `preHunksJson` TEXT NOT NULL,
                        `preBytes` BLOB,
                        `appliedIndicesJson` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `undoneAt` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_adoptions_groupId` ON `trial_adoptions` (`groupId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_result_cards` (
                        `id` TEXT NOT NULL,
                        `branchId` TEXT NOT NULL,
                        `format` TEXT NOT NULL,
                        `filePath` TEXT NOT NULL,
                        `fileExists` INTEGER NOT NULL,
                        `readable` INTEGER NOT NULL,
                        `formatValid` INTEGER NOT NULL,
                        `checkDetail` TEXT NOT NULL,
                        `statusLabel` TEXT NOT NULL,
                        `sourceConversationId` TEXT NOT NULL,
                        `sourceMessageId` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_result_cards_branchId` ON `trial_result_cards` (`branchId`)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_baselines` (
                        `groupId` TEXT NOT NULL,
                        `rootPath` TEXT NOT NULL,
                        `versionTag` TEXT NOT NULL,
                        `sourceWorkspaceKey` TEXT NOT NULL,
                        `fileCount` INTEGER NOT NULL,
                        `skippedCount` INTEGER NOT NULL,
                        `skippedSummaryJson` TEXT NOT NULL,
                        `frozenAt` INTEGER NOT NULL,
                        PRIMARY KEY(`groupId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_baseline_files` (
                        `id` TEXT NOT NULL,
                        `groupId` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `sha256` TEXT,
                        `sizeBytes` INTEGER NOT NULL,
                        `included` INTEGER NOT NULL,
                        `skipReason` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_trial_baseline_files_groupId_relativePath` ON `trial_baseline_files` (`groupId`, `relativePath`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trial_attempts` (
                        `id` TEXT NOT NULL,
                        `branchId` TEXT NOT NULL,
                        `groupId` TEXT NOT NULL,
                        `runId` TEXT,
                        `status` TEXT NOT NULL,
                        `resultSummary` TEXT NOT NULL,
                        `error` TEXT,
                        `costMicros` INTEGER NOT NULL,
                        `deltaApplied` INTEGER NOT NULL,
                        `deltaError` TEXT,
                        `skippedJson` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `finishedAt` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_attempts_branchId` ON `trial_attempts` (`branchId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trial_attempts_groupId` ON `trial_attempts` (`groupId`)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `run_acceptance_specs` (
                        `runId` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `statusLabel` TEXT NOT NULL,
                        `expectedCount` INTEGER NOT NULL,
                        `deliveredCount` INTEGER NOT NULL,
                        `providerProfileId` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `permissionMode` TEXT NOT NULL,
                        `budgetPoolKey` TEXT NOT NULL,
                        `inputSeed` TEXT NOT NULL,
                        `preferDemo` INTEGER NOT NULL,
                        `workspaceRootPath` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`runId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_acceptance_specs_conversationId` ON `run_acceptance_specs` (`conversationId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `run_expected_artifacts` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `label` TEXT NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `format` TEXT NOT NULL,
                        `conditionJson` TEXT NOT NULL,
                        `deliveryChannel` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `detail` TEXT NOT NULL,
                        `actualSha256` TEXT,
                        `actualSizeBytes` INTEGER NOT NULL,
                        `consecutiveFailures` INTEGER NOT NULL,
                        `lastAttemptFingerprint` TEXT,
                        `externalOpenedAt` INTEGER,
                        `userConfirmedAt` INTEGER,
                        `evidenceJson` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_expected_artifacts_runId` ON `run_expected_artifacts` (`runId`)")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE file_snapshots ADD COLUMN originalSha256 TEXT")
                db.execSQL("ALTER TABLE file_snapshots ADD COLUMN originalSizeBytes INTEGER")
                // Non-destructive backfill in bounded keyset pages; cross-check first operation preHash when present.
                var lastId = ""
                while (true) {
                    val page = ArrayList<Array<Any?>>(50)
                    db.query(
                        "SELECT id, runId, relativePath, existedBefore, content FROM file_snapshots WHERE id > ? ORDER BY id ASC LIMIT 50",
                        arrayOf(lastId),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val contentIdx = c.getColumnIndexOrThrow("content")
                            page.add(
                                arrayOf(
                                    c.getString(c.getColumnIndexOrThrow("id")),
                                    c.getString(c.getColumnIndexOrThrow("runId")),
                                    c.getString(c.getColumnIndexOrThrow("relativePath")),
                                    c.getInt(c.getColumnIndexOrThrow("existedBefore")) == 1,
                                    if (c.isNull(contentIdx)) null else c.getBlob(contentIdx),
                                ),
                            )
                        }
                    }
                    if (page.isEmpty()) break
                    for (row in page) {
                        val id = row[0] as String
                        val runId = row[1] as String
                        val rel = row[2] as String
                        val existedBefore = row[3] as Boolean
                        val bytes = row[4] as ByteArray?
                        lastId = id
                        val firstOpPreHash = runCatching {
                            db.query(
                                "SELECT preHash FROM file_operations WHERE runId = ? AND relativePath = ? AND preHash IS NOT NULL ORDER BY createdAt ASC, rowid ASC LIMIT 1",
                                arrayOf(runId, rel),
                            ).use { oc -> if (oc.moveToFirst() && !oc.isNull(0)) oc.getString(0) else null }
                        }.getOrNull()
                        val contentHash = if (bytes != null) {
                            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                        } else null
                        val originalSha = if (existedBefore) (firstOpPreHash ?: contentHash) else null
                        val originalSize: Long? = when {
                            bytes != null -> bytes.size.toLong()
                            !existedBefore -> 0L
                            else -> null
                        }
                        db.execSQL(
                            "UPDATE file_snapshots SET originalSha256 = ?, originalSizeBytes = ? WHERE id = ?",
                            arrayOf(originalSha, originalSize, id),
                        )
                    }
                    if (page.size < 50) break
                }
            }
        }

        val defaultWorkspaceCallback: RoomDatabase.Callback = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                super.onCreate(db)
                db.execSQL(
                    "INSERT OR IGNORE INTO `workspaces` (`id`, `name`, `createdAt`) VALUES (?, ?, ?)",
                    arrayOf(
                        WorkspaceEntity.DEFAULT_ID,
                        WorkspaceEntity.DEFAULT_NAME,
                        System.currentTimeMillis(),
                    ),
                )
            }
        }

        fun build(context: Context, databaseName: String = "dalyoko.db"): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                databaseName,
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_1_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
                .addCallback(defaultWorkspaceCallback)
                .build()
    }
}
