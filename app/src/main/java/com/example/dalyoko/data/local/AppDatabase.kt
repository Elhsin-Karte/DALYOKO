package com.example.dalyoko.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
    ],
    version = 6,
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
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_1_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .addCallback(defaultWorkspaceCallback)
                .build()
    }
}
