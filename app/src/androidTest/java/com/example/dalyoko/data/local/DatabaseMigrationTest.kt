package com.example.dalyoko.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseMigrationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
    }

    @Test
    fun migratesV2ToV5PreservingDataAndAddingTaskStorage() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v2-${UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV2(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            verifyDefaultWorkspace(database)
            verifyV2Rows(database)
            verifyImportedSourceMessageBackfill(database)
            verifyTaskStorage(database, runId = "r1", stepId = "step-v2", fileId = "out-v2")
            verifyUpdatesAndRevoke(database, keepAttachment = true)
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV1ToV5PreservingDataThroughAdditivePath() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v1-${UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV1(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            verifyDefaultWorkspace(database)
            verifyV1Rows(database)
            verifyImportedSourceMessageBackfill(database)
            verifyTaskStorage(database, runId = "r1", stepId = "step-v1", fileId = "out-v1")
            verifyUpdatesAndRevoke(database, keepAttachment = false)
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun freshDatabaseIsVersionTenAndSeedsDefaultWorkspace() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-fresh-${UUID.randomUUID()}.db"
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            verifyDefaultWorkspace(database)

            database.conversationDao().insert(
                ConversationEntity(
                    id = "fresh-c",
                    title = "新会话",
                    currentLeafId = "fresh-m",
                    modelId = "deepseek-flash",
                    createdAt = 1L,
                    updatedAt = 2L,
                    workspaceId = "default",
                    sourceConversationId = "src-fresh",
                ),
            )
            database.messageDao().insert(
                MessageEntity(
                    id = "fresh-m",
                    conversationId = "fresh-c",
                    parentId = null,
                    role = MessageRoles.USER,
                    content = "你好",
                    createdAt = 2L,
                    usageJson = """{"total_tokens":1}""",
                    sourceMessageId = "src-fresh-m",
                ),
            )
            database.agentRunDao().insert(
                AgentRunEntity(
                    id = "fresh-r",
                    conversationId = "fresh-c",
                    userMessageId = "fresh-m",
                    status = RunStatuses.WAITING,
                    modelId = "deepseek-flash",
                    startedAt = 3L,
                    taskMode = true,
                ),
            )
            verifyTaskStorage(database, runId = "fresh-r", stepId = "fresh-step", fileId = "fresh-file")

            val conversation = requireNotNull(database.conversationDao().get("fresh-c"))
            assertEquals("default", conversation.workspaceId)
            assertEquals("src-fresh", conversation.sourceConversationId)
            val message = requireNotNull(database.messageDao().get("fresh-m"))
            assertEquals("""{"total_tokens":1}""", message.usageJson)
            assertEquals("src-fresh-m", message.sourceMessageId)
            val run = requireNotNull(database.agentRunDao().get("fresh-r"))
            assertTrue(run.taskMode)

            assertEquals(1, database.agentRunDao().interruptActive(777L))
            val interrupted = requireNotNull(database.agentRunDao().get("fresh-r"))
            assertEquals(RunStatuses.INTERRUPTED, interrupted.status)
            assertEquals(777L, requireNotNull(interrupted.finishedAt))

            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV3ToV5AndEnforcesSnapshotUniquenessAndCascade() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v3-${UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV3(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            verifyDefaultWorkspace(database)
            verifyV2Rows(database)
            val dao = database.fileSnapshotDao()
            val first = FileSnapshotEntity(
                id = "snap-1",
                runId = "r1",
                relativePath = "notes/a.txt",
                existedBefore = true,
                content = byteArrayOf(1, 2, 3),
                createdAt = 10L,
            )
            assertEquals(1L, dao.insertIgnore(first))
            assertEquals(
                -1L,
                dao.insertIgnore(first.copy(id = "snap-2", content = byteArrayOf(9))),
            )
            assertEquals(1, dao.getByRun("r1").size)
            assertTrue(dao.getByRun("r1").first().content!!.contentEquals(byteArrayOf(1, 2, 3)))
            assertEquals(1, dao.markRolledBack(listOf("snap-1"), 20L))
            assertEquals(0, dao.markRolledBack(listOf("snap-1"), 30L))

            database.openHelper.writableDatabase.execSQL("DELETE FROM agent_runs WHERE id = 'r1'")
            assertTrue(dao.getByRun("r1").isEmpty())

            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV4ToV5PreservesRowsAndCreatesSnapshotQueueOperationTables() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v4-${UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV4(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            verifyDefaultWorkspace(database)
            verifyV2Rows(database)
            database.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity("snap-v4", "r1", "keep.txt", true, byteArrayOf(7), 10L),
            )
            assertEquals(1, database.fileSnapshotDao().getByRun("r1").size)

            val snap = SendSnapshotEntity(
                id = "ss-1",
                conversationId = "c1",
                providerProfileId = "deepseek",
                providerLabel = "DeepSeek",
                baseUrl = "https://api.deepseek.com/",
                endpointHost = "api.deepseek.com",
                credentialVersion = "0",
                model = "deepseek-flash",
                thinking = "auto",
                expectedLeaf = "m2",
                permissionMode = "chat",
                taskMode = false,
                policyRevision = 0L,
                attachmentManifestJson = "[]",
                demoMode = false,
                draftText = "hello",
                status = "QUEUED",
                createdAt = 1L,
                updatedAt = 1L,
            )
            database.sendSnapshotDao().upsert(snap)
            database.queuedSendDao().insert(
                QueuedSendEntity("ss-1", "ss-1", "c1", 1L, 1L, 1L),
            )
            assertEquals(listOf("ss-1"), database.sendSnapshotDao().observeQueuedSnapshots("c1").first().map { it.id })

            database.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = "op-1",
                    runId = "r1",
                    conversationId = "c1",
                    workspaceKey = "default",
                    relativePath = "keep.txt",
                    toolName = "files_write",
                    existedBefore = true,
                    preHash = "aa",
                    expectedPostHash = null,
                    actualPostHash = null,
                    commitState = "PREPARED",
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
            assertEquals(listOf("op-1"), database.fileOperationDao().getByRun("r1").map { it.id })

            // V5 tables intentionally do not cascade send snapshots on conversation delete
            // unless explicitly removed by the queue manager.
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV5ToV6KeepsOldUsageMessagesWithoutBackfillingLedger() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v5-${UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV5(context, name)
        val legacyDb = android.database.sqlite.SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        legacyDb.execSQL("UPDATE messages SET usageJson = ? WHERE id = 'm2'", arrayOf<Any?>("{\"prompt_tokens\":9999,\"completion_tokens\":888}"))
        legacyDb.close()
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            assertEquals(LegacyDatabaseFixture.V2_CONVERSATION_TITLE, database.conversationDao().get("c1")!!.title)
            assertEquals(LegacyDatabaseFixture.V2_ANSWER_CONTENT, database.messageDao().get("m2")!!.content)
            assertEquals(2, database.messageDao().getByConversation("c1").size)
            assertEquals("{\"prompt_tokens\":9999,\"completion_tokens\":888}", database.messageDao().get("m2")!!.usageJson)
            assertTrue(database.budgetDao().getAll().isEmpty())
            assertTrue(database.budgetDao().getAllPools().isEmpty())
            assertTrue(database.budgetDao().getReservationsByPool("run:r1").isEmpty())
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    private suspend fun verifyDefaultWorkspace(database: AppDatabase) {
        val workspace = requireNotNull(database.workspaceDao().get(WorkspaceEntity.DEFAULT_ID))
        assertEquals("default", workspace.id)
        assertEquals(WorkspaceEntity.DEFAULT_NAME, workspace.name)
        assertTrue(workspace.createdAt > 0L)
    }

    private suspend fun verifyV1Rows(database: AppDatabase) {
        val conversation = requireNotNull(database.conversationDao().get("c1"))
        assertEquals(LegacyDatabaseFixture.V1_CONVERSATION_TITLE, conversation.title)
        assertEquals("m2", conversation.currentLeafId)
        assertEquals("deepseek-flash", conversation.modelId)
        assertEquals(100L, conversation.createdAt)
        assertEquals(200L, conversation.updatedAt)
        assertEquals("default", conversation.workspaceId)
        assertNull(conversation.sourceConversationId)

        val messages = database.messageDao().getByConversation("c1").associateBy { it.id }
        assertEquals(setOf("m1", "m2"), messages.keys)
        val user = requireNotNull(messages["m1"])
        assertEquals(MessageRoles.USER, user.role)
        assertEquals(LegacyDatabaseFixture.V1_MESSAGE_CONTENT, user.content)
        assertNull(user.parentId)
        assertNull(user.reasoningContent)
        assertNull(user.fragmentsJson)
        assertEquals("r1", user.runId)
        assertEquals("HARNESS", user.source)
        assertEquals("COMPLETED", user.status)
        assertEquals(100L, user.createdAt)
        assertNull(user.usageJson)
        assertNull(user.sourceMessageId)

        val assistant = requireNotNull(messages["m2"])
        assertEquals("m1", assistant.parentId)
        assertEquals(LegacyDatabaseFixture.V1_ANSWER_CONTENT, assistant.content)
        assertEquals(LegacyDatabaseFixture.V1_ANSWER_REASONING, assistant.reasoningContent)
        assertNull(assistant.fragmentsJson)
        assertNull(assistant.usageJson)
        assertNull(assistant.sourceMessageId)
        assertEquals(110L, assistant.createdAt)

        val run = requireNotNull(database.agentRunDao().get("r1"))
        assertEquals(RunStatuses.FAILED, run.status)
        assertEquals(LegacyDatabaseFixture.V1_RUN_ERROR, run.error)
        assertFalse(run.taskMode)
        assertEquals(100L, run.startedAt)
        assertEquals(150L, requireNotNull(run.finishedAt))

        assertTrue(database.attachmentDao().getByConversation("c1").isEmpty())
        assertEquals(
            listOf("a1", "a2", "a3"),
            database.approvalDao().observeByConversation("c1").first().map { it.id },
        )

        // Existing v1 queries still work after the upgrade.
        assertEquals(listOf("imp", "c1"), database.conversationDao().getAll().map { it.id })
        assertEquals(
            listOf("m2", "m1"),
            database.messageDao().search("旧版").first().map { it.id },
        )
    }

    private suspend fun verifyImportedSourceMessageBackfill(database: AppDatabase) {
        val conversation = requireNotNull(database.conversationDao().get("imp"))
        assertEquals("导入会话", conversation.title)
        assertEquals("imp:102", conversation.currentLeafId)
        assertEquals("default", conversation.workspaceId)
        assertNull(conversation.sourceConversationId)

        val imported = database.messageDao().getByConversation("imp").associateBy { it.id }
        assertEquals(
            setOf("imp:101", "imp:102", "imp:103", "import-custom-id"),
            imported.keys,
        )
        // IMPORT rows whose id is "<conversationId>:<sourceMessageId>" get the suffix backfilled.
        assertEquals("101", imported.getValue("imp:101").sourceMessageId)
        assertEquals("102", imported.getValue("imp:102").sourceMessageId)
        assertEquals("IMPORT", imported.getValue("imp:101").source)
        // A non-IMPORT row keeps its null source id even though its id has the prefix form.
        assertNull(imported.getValue("imp:103").sourceMessageId)
        assertEquals("HARNESS", imported.getValue("imp:103").source)
        // An IMPORT row whose id does not start with "<conversationId>:" is left alone.
        assertNull(imported.getValue("import-custom-id").sourceMessageId)
        assertEquals("IMPORT", imported.getValue("import-custom-id").source)

        assertEquals(
            "imp:102",
            database.messageDao().getBySourceMessageId("imp", "102")?.id,
        )
        assertNull(database.messageDao().getBySourceMessageId("imp", "103"))
        assertEquals(
            listOf("imp:101", "imp:102"),
            database.messageDao().getBySourceMessageIds("imp").map { it.id },
        )
        assertEquals(
            listOf("imp:102", "imp:101"),
            database.messageDao().search("导入").first().map { it.id },
        )
    }

    private suspend fun verifyV2Rows(database: AppDatabase) {
        val conversation = requireNotNull(database.conversationDao().get("c1"))
        assertEquals(LegacyDatabaseFixture.V2_CONVERSATION_TITLE, conversation.title)
        assertEquals("m2", conversation.currentLeafId)
        assertEquals("deepseek-flash", conversation.modelId)
        assertEquals(1000L, conversation.createdAt)
        assertEquals(2000L, conversation.updatedAt)
        assertEquals("default", conversation.workspaceId)
        assertNull(conversation.sourceConversationId)

        val messages = database.messageDao().getByConversation("c1").associateBy { it.id }
        assertEquals(setOf("m1", "m2"), messages.keys)
        val user = requireNotNull(messages["m1"])
        assertEquals(MessageRoles.USER, user.role)
        assertEquals(LegacyDatabaseFixture.V2_MESSAGE_CONTENT, user.content)
        assertNull(user.parentId)
        assertNull(user.reasoningContent)
        assertEquals("[]", user.fragmentsJson)
        assertEquals("r1", user.runId)
        assertEquals("HARNESS", user.source)
        assertEquals("COMPLETED", user.status)
        assertEquals("deepseek", user.provider)
        assertEquals("deepseek-flash", user.model)
        assertEquals(1000L, user.createdAt)
        assertNull(user.usageJson)
        assertNull(user.sourceMessageId)

        val assistant = requireNotNull(messages["m2"])
        assertEquals("m1", assistant.parentId)
        assertEquals(LegacyDatabaseFixture.V2_ANSWER_CONTENT, assistant.content)
        assertEquals(LegacyDatabaseFixture.V2_ANSWER_REASONING, assistant.reasoningContent)
        assertEquals(LegacyDatabaseFixture.V2_ANSWER_FRAGMENTS, assistant.fragmentsJson)
        assertEquals(1100L, assistant.createdAt)
        assertNull(assistant.usageJson)
        assertNull(assistant.sourceMessageId)

        val run = requireNotNull(database.agentRunDao().get("r1"))
        assertEquals(RunStatuses.COMPLETED, run.status)
        assertNull(run.error)
        assertEquals("deepseek-flash", run.modelId)
        assertEquals(1000L, run.startedAt)
        assertEquals(1500L, requireNotNull(run.finishedAt))
        assertFalse(run.taskMode)

        val attachment = database.attachmentDao().getByConversation("c1").single()
        assertEquals("att-1", attachment.id)
        assertEquals("c1", attachment.conversationId)
        assertEquals("m2", attachment.messageId)
        assertEquals("file-1", attachment.fileId)
        assertEquals(LegacyDatabaseFixture.V2_ATTACHMENT_FILE_NAME, attachment.fileName)
        assertEquals("application/pdf", attachment.mimeType)
        assertEquals(1234L, attachment.sizeBytes)
        assertEquals(LegacyDatabaseFixture.V2_ATTACHMENT_LOCAL_PATH, attachment.localPath)
        assertEquals(LegacyDatabaseFixture.V2_ATTACHMENT_EXPORT_PATH, attachment.exportPath)
        assertFalse(attachment.isImage)
        assertNull(attachment.width)
        assertNull(attachment.height)
        assertEquals(1100L, attachment.createdAt)
        assertNull(attachment.remoteFileId)

        assertEquals(
            listOf("a1", "a2", "a3"),
            database.approvalDao().observeByConversation("c1").first().map { it.id },
        )
    }

    private suspend fun verifyTaskStorage(
        database: AppDatabase,
        runId: String,
        stepId: String,
        fileId: String,
    ) {
        val runDao = database.agentRunDao()
        val outputDao = database.outputFileDao()

        runDao.addStep(
            RunStepEntity(
                id = stepId,
                runId = runId,
                kind = "MODEL",
                title = "迁移后步骤",
                detail = "detail",
                createdAt = 5000L,
            ),
        )
        assertEquals(listOf(stepId), runDao.getSteps(runId).map { it.id })
        assertEquals(listOf(stepId), runDao.observeSteps(runId).first().map { it.id })

        outputDao.upsert(
            OutputFileEntity(
                id = fileId,
                runId = runId,
                relativePath = "result.md",
                sizeBytes = 12L,
                createdAt = 5001L,
            ),
        )
        val file = outputDao.getByRun(runId).single()
        assertEquals(fileId, file.id)
        assertEquals("default", file.workspaceId)
        assertEquals("result.md", file.relativePath)
        assertEquals(12L, file.sizeBytes)
        assertEquals(listOf(fileId), outputDao.observeByRun(runId).first().map { it.id })
    }

    private suspend fun verifyUpdatesAndRevoke(database: AppDatabase, keepAttachment: Boolean) {
        val message = requireNotNull(database.messageDao().get("m1"))
        database.messageDao().update(
            message.copy(
                usageJson = """{"total_tokens":5}""",
                sourceMessageId = "src-m1",
                fragmentsJson = message.fragmentsJson ?: "[]",
            ),
        )
        val updatedMessage = requireNotNull(database.messageDao().get("m1"))
        assertEquals("""{"total_tokens":5}""", updatedMessage.usageJson)
        assertEquals("src-m1", updatedMessage.sourceMessageId)
        assertEquals("[]", updatedMessage.fragmentsJson)

        if (keepAttachment) {
            val attachment = database.attachmentDao().getByConversation("c1").single()
            database.attachmentDao().update(
                attachment.copy(
                    remoteFileId = "remote-42",
                    localPath = "/data/updated/report.pdf",
                ),
            )
            val updatedAttachment = database.attachmentDao().getByConversation("c1").single()
            assertEquals("remote-42", updatedAttachment.remoteFileId)
            assertEquals("/data/updated/report.pdf", updatedAttachment.localPath)
            assertEquals(1234L, updatedAttachment.sizeBytes)
        } else {
            database.attachmentDao().insert(
                AttachmentEntity(
                    id = "att-v1",
                    conversationId = "c1",
                    messageId = "m2",
                    fileId = "file-v1",
                    fileName = "new.txt",
                    mimeType = "text/plain",
                    sizeBytes = 3L,
                    localPath = "/data/imports/new.txt",
                    createdAt = 200L,
                    remoteFileId = "remote-new",
                ),
            )
            val inserted = database.attachmentDao().getByConversation("c1").single()
            assertEquals("att-v1", inserted.id)
            assertEquals("remote-new", inserted.remoteFileId)
            assertEquals("new.txt", inserted.fileName)
        }

        database.approvalDao().revokeNetwork("c1")
        val remaining = database.approvalDao().observeByConversation("c1").first()
        assertEquals(
            listOf("a2", "a3"),
            remaining.map { it.id },
        )
        assertFalse(
            database.approvalDao().hasDecision(
                "c1",
                "web_fetch",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        assertTrue(
            database.approvalDao().hasDecision(
                "c1",
                "web_fetch",
                ApprovalDecision.ALLOW_ONCE.name,
            ),
        )
        assertTrue(
            database.approvalDao().hasDecision(
                "c1",
                "files_write",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
    }

    @Test
    fun migratesV6ToV7KeepsLedgerAndAddsContextAndScheduleTables() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v6-${'$'}{UUID.randomUUID()}.db"
        LegacyDatabaseFixture.createV6(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            assertEquals(LegacyDatabaseFixture.V2_CONVERSATION_TITLE, database.conversationDao().get("c1")!!.title)
            database.budgetDao().insertPoolIgnore(
                BudgetPoolEntity(poolKey = "keep-pool", limitMicros = 500000L, maxRequests = 20, createdAt = 1L, updatedAt = 1L),
            )
            database.contextPinDao().upsert(ContextPinEntity("pin1", "c1", "约束一", "m1", null, 10L))
            assertEquals(1, database.contextPinDao().getByConversation("c1").size)
            database.persistentDraftDao().upsert(PersistentDraftEntity("c1", "草稿内容", "[]", null, 20L))
            assertEquals("草稿内容", database.persistentDraftDao().get("c1")!!.text)
            database.scheduledTaskDao().upsert(
                ScheduledTaskEntity(
                    "t1", "c1", null, ScheduleStates.PENDING_CONFIRM, "任务", "内容", "[]", null,
                    "deepseek", "deepseek-flash", "CHAT", null, null, null, 1L, 1L,
                ),
            )
            assertEquals(ScheduleStates.PENDING_CONFIRM, database.scheduledTaskDao().get("t1")!!.state)
            assertEquals(500000L, database.budgetDao().getPool("keep-pool")!!.limitMicros)
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV7ToV8KeepsLedgerAndTrialTables() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v7-" + UUID.randomUUID().toString() + ".db"
        LegacyDatabaseFixture.createV7(context, name)
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            assertEquals(LegacyDatabaseFixture.V2_CONVERSATION_TITLE, database.conversationDao().get("c1")!!.title)
            database.budgetDao().insertPoolIgnore(
                BudgetPoolEntity(poolKey = "keep-pool-8", limitMicros = 300000L, maxRequests = 10, createdAt = 1L, updatedAt = 1L),
            )
            database.trialGroupDao().upsert(
                TrialGroupEntity("g1", "c1", "m1", "trial:g1", 1000000L, 40, "试做组", 1L),
            )
            database.trialBranchDao().upsert(
                TrialBranchEntity("bA", "g1", "A", "tcA", "改文件", TrialStatuses.COMPLETED, null, "A结果", null, 100L, null, 1L, 1L),
            )
            database.trialFileChangeDao().upsert(
                TrialFileChangeEntity("fc1", "bA", "a.txt", TrialChangeTypes.MODIFIED, "hash", "[]", 1L),
            )
            database.trialResultCardDao().upsert(
                TrialResultCardEntity("rc1", "bA", TrialResultFormats.MD, "/tmp/x.md", true, true, true, "ok", "已生成", "tcA", null, 1L),
            )
            assertEquals(1, database.trialBranchDao().getByGroup("g1").size)
            assertEquals("已生成", database.trialResultCardDao().getByBranch("bA")[0].statusLabel)
            assertEquals(300000L, database.budgetDao().getPool("keep-pool-8")!!.limitMicros)
            database.close()
            database = null
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test
    fun migratesV8ToV9KeepsLegacyTrialsAndProtectsWriteBackWhileAllowingExport() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v8-" + UUID.randomUUID().toString() + ".db"
        LegacyDatabaseFixture.createV8(context, name)
        val rawDb = android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath(name).absolutePath, null, 0)
        try {
            rawDb.execSQL("INSERT INTO budget_pools (poolKey, limitMicros, maxRequests, createdAt, updatedAt) VALUES ('trial:g8', 2000000, 40, 1, 1)")
            rawDb.execSQL("INSERT INTO trial_groups (id, sourceConversationId, baseNodeId, sharedPoolKey, sharedBudgetLimitMicros, sharedMaxRequests, title, createdAt) VALUES ('g8', 'c1', 'm1', 'trial:g8', 2000000, 40, 'v8遗留试做组', 1)")
            rawDb.execSQL("INSERT INTO trial_branches (id, groupId, side, trialConversationId, instruction, status, runId, resultSummary, resultMessageId, costMicros, error, createdAt, updatedAt) VALUES ('b8A', 'g8', 'A', 'tc8A', '指令A', 'COMPLETED', NULL, 'v8 分支A的完整成果摘要', NULL, 500, NULL, 1, 1)")
            rawDb.execSQL("INSERT INTO trial_branches (id, groupId, side, trialConversationId, instruction, status, runId, resultSummary, resultMessageId, costMicros, error, createdAt, updatedAt) VALUES ('b8B', 'g8', 'B', 'tc8B', '指令B', 'COMPLETED', NULL, 'v8 分支B成果', NULL, 300, NULL, 1, 1)")
            rawDb.execSQL("INSERT INTO trial_file_changes (id, branchId, relativePath, changeType, baseHash, segmentsJson, updatedAt) VALUES ('fc-mod', 'b8A', 'doc.txt', 'MODIFIED', 'oldhash', '[]', 1)")
            rawDb.execSQL("INSERT INTO trial_file_changes (id, branchId, relativePath, changeType, baseHash, segmentsJson, updatedAt) VALUES ('fc-del', 'b8A', 'keep-real.txt', 'DELETED', 'delhash', '[]', 1)")
            rawDb.execSQL("INSERT INTO trial_result_cards (id, branchId, format, filePath, fileExists, readable, formatValid, checkDetail, statusLabel, sourceConversationId, sourceMessageId, createdAt) VALUES ('rc8', 'b8A', 'MD', '/nonexistent/legacy-card.md', 0, 0, 0, '旧卡文件不存在', '未生成', 'tc8A', NULL, 1)")
        } finally {
            rawDb.close()
        }
        var database: AppDatabase? = null
        val wsDir = java.io.File(context.cacheDir, "v8-legacy-ws-" + UUID.randomUUID().toString()).apply { mkdirs() }
        val ws = com.example.dalyoko.harness.WorkspaceFiles(wsDir)
        ws.restoreBytes("keep-real.txt", "真实原件内容不可被旧 DELETED 删掉".toByteArray(Charsets.UTF_8))
        ws.restoreBytes("doc.txt", "工作区 doc 内容".toByteArray(Charsets.UTF_8))
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            // Old data preserved
            assertEquals("v8遗留试做组", database.trialGroupDao().get("g8")!!.title)
            assertEquals("v8 分支A的完整成果摘要", database.trialBranchDao().get("b8A")!!.resultSummary)
            assertEquals(TrialChangeTypes.DELETED, database.trialFileChangeDao().getForPath("b8A", "keep-real.txt")!!.changeType)
            assertEquals(1, database.trialResultCardDao().getByBranch("b8A").size)
            assertEquals("trial:g8", database.budgetDao().getPool("trial:g8")!!.poolKey)
            assertEquals(2000000L, database.budgetDao().getPool("trial:g8")!!.limitMicros)
            // New v9 tables created and empty for legacy groups (no reliable frozen baseline)
            assertEquals(null, database.trialBaselineDao().get("g8"))
            assertTrue(database.trialBaselineFileDao().getByGroup("g8").isEmpty())
            assertTrue(database.trialAttemptDao().getByGroup("g8").isEmpty())

            val manager = com.example.dalyoko.harness.trial.TrialManager(
                db = database, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, _ -> throw IllegalStateException("旧组迁移后绝不允许自动重跑") },
                trialWorkRootProvider = { java.io.File(context.cacheDir, "v8-leg-work") },
                trialResultRootProvider = { java.io.File(context.cacheDir, "v8-leg-res") },
            )
            // Legacy DELETED adopt blocked and original file intact
            val delAdopt = manager.adopt("b8A", null, "keep-real.txt", segmentIndices = null, confirmConflict = true)
            assertFalse(delAdopt.success)
            assertEquals("真实原件内容不可被旧 DELETED 删掉", ws.readText("keep-real.txt").text)
            // Legacy MODIFIED adopt write-back blocked until re-trial, result card export still works
            val modAdopt = manager.adopt("b8A", null, "doc.txt", segmentIndices = null, confirmConflict = true)
            assertFalse(modAdopt.success)
            assertTrue(modAdopt.message, modAdopt.message.contains("重新"))
            assertEquals("工作区 doc 内容", ws.readText("doc.txt").text)
            val card = manager.generateResultCard("b8A", TrialResultFormats.MD)
            assertEquals("已生成", card.statusLabel)
            assertTrue(java.io.File(card.filePath).isFile)
        } finally {
            scope.cancel()
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun migratesV9ToV10KeepsRunBudgetAndAcceptanceTablesStartEmpty() = runBlocking(Dispatchers.IO) {
        val name = "dalyoko-migration-v9-" + UUID.randomUUID().toString() + ".db"
        LegacyDatabaseFixture.createV9(context, name)
        val rawDb = android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath(name).absolutePath, null, 0)
        try {
            rawDb.execSQL("INSERT INTO conversations (id, title, currentLeafId, modelId, createdAt, updatedAt, workspaceId) VALUES ('c9', 'v9会话保留', 'u9', 'deepseek-flash', 1, 1, 'default')")
            rawDb.execSQL("INSERT INTO messages (id, conversationId, parentId, role, content, source, createdAt, status) VALUES ('u9', 'c9', NULL, 'USER', 'v9 提问正文', 'HARNESS', 1, 'COMPLETED')")
            rawDb.execSQL("INSERT INTO agent_runs (id, conversationId, userMessageId, status, modelId, startedAt, finishedAt, taskMode) VALUES ('r9', 'c9', 'u9', 'COMPLETED', 'deepseek-flash', 1, 2, 1)")
            rawDb.execSQL("INSERT INTO budget_pools (poolKey, limitMicros, maxRequests, createdAt, updatedAt) VALUES ('pool-r9', 3000000, 40, 1, 1)")
            rawDb.execSQL("INSERT INTO usage_ledger_entries (attemptId, logicalRequestId, poolKey, workspaceKey, kind, providerProfileId, providerLabel, baseUrl, endpointHost, model, currency, pricingStatus, settlementState, reservedCostMicros, maxTokensReserved, dayKey, createdAt, updatedAt) VALUES ('att9', 'lr9', 'pool-r9', 'default', 'MAIN', 'deepseek', 'DeepSeek', 'https://api.deepseek.com', 'api.deepseek.com', 'deepseek-flash', 'CNY', 'PRICED', 'SETTLED', 0, 1024, '2026-12-27', 1, 1)")
        } finally {
            rawDb.close()
        }
        var database: AppDatabase? = null
        try {
            database = AppDatabase.build(context, name)
            assertEquals(10, userVersion(database))
            assertEquals("v9会话保留", database.conversationDao().get("c9")!!.title)
            assertEquals("v9 提问正文", database.messageDao().get("u9")!!.content)
            assertEquals("COMPLETED", database.agentRunDao().get("r9")!!.status)
            assertEquals("pool-r9", database.budgetDao().getPool("pool-r9")!!.poolKey)
            assertEquals("SETTLED", database.budgetDao().getEntry("att9")!!.settlementState)
            assertNull(database.runAcceptanceDao().getSpec("r9"))
            assertTrue(database.runAcceptanceDao().getItems("r9").isEmpty())
        } finally {
            database?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    private fun userVersion(database: AppDatabase): Int =
        database.openHelper.writableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }
}
