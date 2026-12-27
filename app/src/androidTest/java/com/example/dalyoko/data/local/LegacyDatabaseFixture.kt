package com.example.dalyoko.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/**
 * Creates databases with the exact Room v1 and v2 schemas used by DALYOKO before the
 * v3 upgrade, filled with synthetic rows only. The SQL below mirrors the v2 schema
 * that Room generated for AppDatabase (v1 is the same schema without
 * `messages.fragmentsJson` and without the `attachments` table).
 */
internal object LegacyDatabaseFixture {
    const val V1_CONVERSATION_TITLE = "旧版会话"
    const val V1_MESSAGE_CONTENT = "旧版提问"
    const val V1_ANSWER_CONTENT = "旧版回答"
    const val V1_ANSWER_REASONING = "旧版思考"
    const val V1_RUN_ERROR = "旧错误"

    const val V2_CONVERSATION_TITLE = "旧会话"
    const val V2_MESSAGE_CONTENT = "旧提问"
    const val V2_ANSWER_CONTENT = "旧回答"
    const val V2_ANSWER_REASONING = "旧思考"
    const val V2_ANSWER_FRAGMENTS = """[{"type":"RESPONSE"}]"""
    const val V2_ATTACHMENT_FILE_NAME = "report.pdf"
    const val V2_ATTACHMENT_LOCAL_PATH = "/data/imports/report.pdf"
    const val V2_ATTACHMENT_EXPORT_PATH = "files/report.pdf"

    fun createV1(context: Context, name: String) {
        val db = open(context, name)
        try {
            db.execSQL(CONVERSATIONS_DDL)
            db.execSQL(MESSAGES_V1_DDL)
            db.execSQL(AGENT_RUNS_DDL)
            db.execSQL(APPROVALS_DDL)
            createBaseIndices(db)
            insertV1Rows(db)
            db.version = 1
        } finally {
            db.close()
        }
    }

    fun createV2(context: Context, name: String) {
        val db = open(context, name)
        try {
            db.execSQL(CONVERSATIONS_DDL)
            db.execSQL(MESSAGES_V2_DDL)
            db.execSQL(AGENT_RUNS_DDL)
            db.execSQL(APPROVALS_DDL)
            db.execSQL(ATTACHMENTS_DDL)
            createBaseIndices(db)
            db.execSQL(INDEX_ATTACHMENTS_MESSAGE_ID)
            db.execSQL(INDEX_ATTACHMENTS_CONVERSATION_ID)
            insertV2Rows(db)
            db.version = 2
        } finally {
            db.close()
        }
    }

    fun createV3(context: Context, name: String) {
        createV2(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_2_3.migrate(db)
            db.execSQL("PRAGMA user_version = 3")
        } finally {
            helper.close()
        }
    }

    fun createV4(context: Context, name: String) {
        createV2(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_2_3.migrate(db)
            AppDatabase.MIGRATION_3_4.migrate(db)
            db.execSQL("PRAGMA user_version = 4")
        } finally {
            helper.close()
        }
    }

    fun createV5(context: Context, name: String) {
        createV4(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_4_5.migrate(db)
            db.execSQL("PRAGMA user_version = 5")
        } finally {
            helper.close()
        }
    }

    fun createV6(context: Context, name: String) {
        createV5(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_5_6.migrate(db)
            db.execSQL("PRAGMA user_version = 6")
        } finally {
            helper.close()
        }
    }

    fun createV7(context: Context, name: String) {
        createV6(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_6_7.migrate(db)
            db.execSQL("PRAGMA user_version = 7")
        } finally {
            helper.close()
        }
    }

    fun createV8(context: Context, name: String) {
        createV7(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(8) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_7_8.migrate(db)
            db.execSQL("PRAGMA user_version = 8")
        } finally {
            helper.close()
        }
    }

    fun createV9(context: Context, name: String) {
        createV8(context, name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_8_9.migrate(db)
            db.execSQL("PRAGMA user_version = 9")
        } finally {
            helper.close()
        }
    }

    fun delete(context: Context, name: String) {
        context.deleteDatabase(name)
    }

    private fun open(context: Context, name: String): SQLiteDatabase {
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file, null)
    }

    private fun createBaseIndices(db: SQLiteDatabase) {
        db.execSQL(INDEX_MESSAGES_CONVERSATION_ID)
        db.execSQL(INDEX_MESSAGES_PARENT_ID)
        db.execSQL(INDEX_MESSAGES_RUN_ID)
        db.execSQL(INDEX_AGENT_RUNS_CONVERSATION_ID)
        db.execSQL(INDEX_AGENT_RUNS_USER_MESSAGE_ID)
        db.execSQL(INDEX_APPROVALS_RUN_ID)
        db.execSQL(INDEX_APPROVALS_CONVERSATION_ID)
        db.execSQL(INDEX_APPROVALS_TOOL_NAME)
    }

    private fun insertV1Rows(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO `conversations` (`id`, `title`, `currentLeafId`, `modelId`, `createdAt`, `updatedAt`) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("c1", V1_CONVERSATION_TITLE, "m2", "deepseek-flash", 100L, 200L),
        )
        db.execSQL(
            "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "m1", "c1", null, "USER", V1_MESSAGE_CONTENT, null, null, null, "r1",
                "HARNESS", "COMPLETED", "deepseek", "deepseek-flash", 100L,
            ),
        )
        db.execSQL(
            "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "m2", "c1", "m1", "ASSISTANT", V1_ANSWER_CONTENT, V1_ANSWER_REASONING, null, null,
                "r1", "HARNESS", "COMPLETED", "deepseek", "deepseek-flash", 110L,
            ),
        )
        insertV1ImportedConversation(db)
        db.execSQL(
            "INSERT INTO `agent_runs` (`id`, `conversationId`, `userMessageId`, `status`, `error`, `modelId`, `startedAt`, `finishedAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("r1", "c1", "m1", "FAILED", V1_RUN_ERROR, "deepseek-flash", 100L, 150L),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a1", "r1", "c1", "m1", "web_fetch", "{}", "ALLOW_CONVERSATION", "CONVERSATION", 120L,
            ),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a2", "r1", "c1", "m1", "web_fetch", "{}", "ALLOW_ONCE", "ONCE", 150L,
            ),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a3", "r1", "c1", "m1", "files_write", "{}", "ALLOW_CONVERSATION", "CONVERSATION", 160L,
            ),
        )
    }

    private fun insertV2Rows(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO `conversations` (`id`, `title`, `currentLeafId`, `modelId`, `createdAt`, `updatedAt`) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("c1", V2_CONVERSATION_TITLE, "m2", "deepseek-flash", 1000L, 2000L),
        )
        db.execSQL(
            "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `fragmentsJson`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "m1", "c1", null, "USER", V2_MESSAGE_CONTENT, null, "[]", null, null, "r1",
                "HARNESS", "COMPLETED", "deepseek", "deepseek-flash", 1000L,
            ),
        )
        db.execSQL(
            "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `fragmentsJson`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "m2", "c1", "m1", "ASSISTANT", V2_ANSWER_CONTENT, V2_ANSWER_REASONING,
                V2_ANSWER_FRAGMENTS, null, null, "r1", "HARNESS", "COMPLETED", "deepseek",
                "deepseek-flash", 1100L,
            ),
        )
        insertV2ImportedConversation(db)
        db.execSQL(
            "INSERT INTO `agent_runs` (`id`, `conversationId`, `userMessageId`, `status`, `error`, `modelId`, `startedAt`, `finishedAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("r1", "c1", "m1", "COMPLETED", null, "deepseek-flash", 1000L, 1500L),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a1", "r1", "c1", "m1", "web_fetch", "{}", "ALLOW_CONVERSATION",
                "CONVERSATION", 1200L,
            ),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a2", "r1", "c1", "m1", "web_fetch", "{}", "ALLOW_ONCE", "ONCE", 1250L,
            ),
        )
        db.execSQL(
            "INSERT INTO `approvals` (`id`, `runId`, `conversationId`, `messageId`, `toolName`, `argumentsJson`, `decision`, `scope`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "a3", "r1", "c1", "m1", "files_write", "{}", "ALLOW_CONVERSATION",
                "CONVERSATION", 1300L,
            ),
        )
        db.execSQL(
            "INSERT INTO `attachments` (`id`, `conversationId`, `messageId`, `fileId`, `fileName`, `mimeType`, `sizeBytes`, `localPath`, `exportPath`, `isImage`, `width`, `height`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                "att-1", "c1", "m2", "file-1", V2_ATTACHMENT_FILE_NAME, "application/pdf", 1234L,
                V2_ATTACHMENT_LOCAL_PATH, V2_ATTACHMENT_EXPORT_PATH, 0, null, null, 1100L,
            ),
        )
    }

    private fun insertV1ImportedConversation(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO `conversations` (`id`, `title`, `currentLeafId`, `modelId`, `createdAt`, `updatedAt`) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("imp", "导入会话", "imp:102", "deepseek-flash", 3000L, 3500L),
        )
        val insert = "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:101", "imp", null, "USER", "导入提问", null, null, null, null,
                "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3000L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:102", "imp", "imp:101", "ASSISTANT", "导入回答", "导入思考", null, null, null,
                "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3100L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:103", "imp", "imp:101", "ASSISTANT", "手动消息", null, null, null, null,
                "HARNESS", "COMPLETED", "deepseek", "deepseek-flash", 3200L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "import-custom-id", "imp", null, "USER", "非前缀消息", null, null, null, null,
                "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3300L,
            ),
        )
    }

    private fun insertV2ImportedConversation(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO `conversations` (`id`, `title`, `currentLeafId`, `modelId`, `createdAt`, `updatedAt`) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("imp", "导入会话", "imp:102", "deepseek-flash", 3000L, 3500L),
        )
        val insert = "INSERT INTO `messages` (`id`, `conversationId`, `parentId`, `role`, `content`, `reasoningContent`, `fragmentsJson`, `toolCallsJson`, `toolCallId`, `runId`, `source`, `status`, `provider`, `model`, `createdAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:101", "imp", null, "USER", "导入提问", null, "[]", null, null, null,
                "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3000L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:102", "imp", "imp:101", "ASSISTANT", "导入回答", "导入思考", "[]", null, null,
                null, "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3100L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "imp:103", "imp", "imp:101", "ASSISTANT", "手动消息", null, "[]", null, null, null,
                "HARNESS", "COMPLETED", "deepseek", "deepseek-flash", 3200L,
            ),
        )
        db.execSQL(
            insert,
            arrayOf<Any?>(
                "import-custom-id", "imp", null, "USER", "非前缀消息", null, "[]", null, null, null,
                "IMPORT", "COMPLETED", "deepseek", "deepseek-flash", 3300L,
            ),
        )
    }

    private val CONVERSATIONS_DDL = """
        CREATE TABLE IF NOT EXISTS `conversations` (
            `id` TEXT NOT NULL,
            `title` TEXT NOT NULL,
            `currentLeafId` TEXT,
            `modelId` TEXT NOT NULL,
            `createdAt` INTEGER NOT NULL,
            `updatedAt` INTEGER NOT NULL,
            PRIMARY KEY(`id`)
        )
    """.trimIndent()

    private val MESSAGES_V1_DDL = """
        CREATE TABLE IF NOT EXISTS `messages` (
            `id` TEXT NOT NULL,
            `conversationId` TEXT NOT NULL,
            `parentId` TEXT,
            `role` TEXT NOT NULL,
            `content` TEXT NOT NULL,
            `reasoningContent` TEXT,
            `toolCallsJson` TEXT,
            `toolCallId` TEXT,
            `runId` TEXT,
            `source` TEXT NOT NULL,
            `status` TEXT NOT NULL,
            `provider` TEXT,
            `model` TEXT,
            `createdAt` INTEGER NOT NULL,
            PRIMARY KEY(`id`),
            FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent()

    private val MESSAGES_V2_DDL = """
        CREATE TABLE IF NOT EXISTS `messages` (
            `id` TEXT NOT NULL,
            `conversationId` TEXT NOT NULL,
            `parentId` TEXT,
            `role` TEXT NOT NULL,
            `content` TEXT NOT NULL,
            `reasoningContent` TEXT,
            `fragmentsJson` TEXT,
            `toolCallsJson` TEXT,
            `toolCallId` TEXT,
            `runId` TEXT,
            `source` TEXT NOT NULL,
            `status` TEXT NOT NULL,
            `provider` TEXT,
            `model` TEXT,
            `createdAt` INTEGER NOT NULL,
            PRIMARY KEY(`id`),
            FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent()

    private val AGENT_RUNS_DDL = """
        CREATE TABLE IF NOT EXISTS `agent_runs` (
            `id` TEXT NOT NULL,
            `conversationId` TEXT NOT NULL,
            `userMessageId` TEXT NOT NULL,
            `status` TEXT NOT NULL,
            `error` TEXT,
            `modelId` TEXT NOT NULL,
            `startedAt` INTEGER NOT NULL,
            `finishedAt` INTEGER,
            PRIMARY KEY(`id`),
            FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent()

    private val APPROVALS_DDL = """
        CREATE TABLE IF NOT EXISTS `approvals` (
            `id` TEXT NOT NULL,
            `runId` TEXT NOT NULL,
            `conversationId` TEXT NOT NULL,
            `messageId` TEXT,
            `toolName` TEXT NOT NULL,
            `argumentsJson` TEXT NOT NULL,
            `decision` TEXT NOT NULL,
            `scope` TEXT NOT NULL,
            `createdAt` INTEGER NOT NULL,
            PRIMARY KEY(`id`),
            FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
    """.trimIndent()

    private val ATTACHMENTS_DDL = """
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
    """.trimIndent()

    private const val INDEX_MESSAGES_CONVERSATION_ID =
        "CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)"
    private const val INDEX_MESSAGES_PARENT_ID =
        "CREATE INDEX IF NOT EXISTS `index_messages_parentId` ON `messages` (`parentId`)"
    private const val INDEX_MESSAGES_RUN_ID =
        "CREATE INDEX IF NOT EXISTS `index_messages_runId` ON `messages` (`runId`)"
    private const val INDEX_AGENT_RUNS_CONVERSATION_ID =
        "CREATE INDEX IF NOT EXISTS `index_agent_runs_conversationId` ON `agent_runs` (`conversationId`)"
    private const val INDEX_AGENT_RUNS_USER_MESSAGE_ID =
        "CREATE INDEX IF NOT EXISTS `index_agent_runs_userMessageId` ON `agent_runs` (`userMessageId`)"
    private const val INDEX_APPROVALS_RUN_ID =
        "CREATE INDEX IF NOT EXISTS `index_approvals_runId` ON `approvals` (`runId`)"
    private const val INDEX_APPROVALS_CONVERSATION_ID =
        "CREATE INDEX IF NOT EXISTS `index_approvals_conversationId` ON `approvals` (`conversationId`)"
    private const val INDEX_APPROVALS_TOOL_NAME =
        "CREATE INDEX IF NOT EXISTS `index_approvals_toolName` ON `approvals` (`toolName`)"
    private const val INDEX_ATTACHMENTS_MESSAGE_ID =
        "CREATE INDEX IF NOT EXISTS `index_attachments_messageId` ON `attachments` (`messageId`)"
    private const val INDEX_ATTACHMENTS_CONVERSATION_ID =
        "CREATE INDEX IF NOT EXISTS `index_attachments_conversationId` ON `attachments` (`conversationId`)"
}
