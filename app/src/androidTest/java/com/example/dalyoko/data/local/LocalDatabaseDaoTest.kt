package com.example.dalyoko.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalDatabaseDaoTest {
    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(AppDatabase.defaultWorkspaceCallback)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun workspaceDefaultIsSeededAndWorkspaceQueriesWork() = runBlocking {
        val dao = database.workspaceDao()
        val seeded = dao.get(WorkspaceEntity.DEFAULT_ID)
        assertNotNull(seeded)
        val defaultWorkspace = requireNotNull(seeded)
        assertEquals("default", defaultWorkspace.id)
        assertEquals(WorkspaceEntity.DEFAULT_NAME, defaultWorkspace.name)
        assertTrue(defaultWorkspace.createdAt > 0L)

        dao.insert(
            WorkspaceEntity(
                id = "ws-2",
                name = "第二工作区",
                createdAt = defaultWorkspace.createdAt + 1000L,
            ),
        )

        assertEquals(listOf("default", "ws-2"), dao.getAll().map { it.id })
        assertEquals(listOf("default", "ws-2"), dao.observeAll().first().map { it.id })
        assertNull(dao.get("missing"))
    }

    @Test
    fun conversationQueriesFilterByWorkspaceAndSourceConversation() = runBlocking {
        val dao = database.conversationDao()
        dao.insert(
            ConversationEntity(
                id = "c1",
                title = "A",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 10L,
                updatedAt = 100L,
            ),
        )
        dao.insert(
            ConversationEntity(
                id = "c2",
                title = "B",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 20L,
                updatedAt = 300L,
                workspaceId = "ws-2",
            ),
        )
        dao.insert(
            ConversationEntity(
                id = "c3",
                title = "C",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 30L,
                updatedAt = 200L,
                workspaceId = "ws-2",
            ),
        )
        dao.insert(
            ConversationEntity(
                id = "c4",
                title = "D",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 40L,
                updatedAt = 50L,
                sourceConversationId = "src-1",
            ),
        )
        dao.insert(
            ConversationEntity(
                id = "c5",
                title = "E",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 35L,
                updatedAt = 60L,
                sourceConversationId = "src-1",
            ),
        )

        val c1 = requireNotNull(dao.get("c1"))
        assertEquals("default", c1.workspaceId)
        assertNull(c1.sourceConversationId)

        assertEquals(
            listOf("c2", "c3", "c1", "c5", "c4"),
            dao.getAll().map { it.id },
        )
        assertEquals(listOf("c2", "c3"), dao.getByWorkspace("ws-2").map { it.id })
        assertEquals(listOf("c2", "c3"), dao.observeByWorkspace("ws-2").first().map { it.id })
        assertEquals(listOf("c5", "c4"), dao.getBySourceConversationId("src-1").map { it.id })
        assertTrue(dao.getBySourceConversationId("missing").isEmpty())
    }

    @Test
    fun newEntityFieldsRoundTripWithDefaultsForOlderCallers() = runBlocking {
        createConversation(
            id = "c1",
            workspaceId = "ws-9",
            sourceConversationId = "source-1",
        )
        database.messageDao().insert(
            message(
                id = "m1",
                content = "hi",
                createdAt = 10L,
                usageJson = """{"total_tokens":12}""",
                sourceMessageId = "src-m1",
            ),
        )
        createRun("r1", "c1", taskMode = true, startedAt = 10L, finishedAt = 20L)
        database.attachmentDao().insert(
            AttachmentEntity(
                id = "att-1",
                conversationId = "c1",
                messageId = "m1",
                fileId = "file-1",
                fileName = "a.txt",
                sizeBytes = 4L,
                createdAt = 10L,
                remoteFileId = "remote-1",
            ),
        )

        val conversation = requireNotNull(database.conversationDao().get("c1"))
        assertEquals("ws-9", conversation.workspaceId)
        assertEquals("source-1", conversation.sourceConversationId)
        val storedMessage = requireNotNull(database.messageDao().get("m1"))
        assertEquals("""{"total_tokens":12}""", storedMessage.usageJson)
        assertEquals("src-m1", storedMessage.sourceMessageId)
        val run = requireNotNull(database.agentRunDao().get("r1"))
        assertTrue(run.taskMode)
        val attachment = database.attachmentDao().getByConversation("c1").single()
        assertEquals("remote-1", attachment.remoteFileId)

        createConversation("c2")
        database.messageDao().insert(
            message(
                id = "m2",
                conversationId = "c2",
                role = MessageRoles.ASSISTANT,
                content = "answer",
                createdAt = 30L,
            ),
        )
        createRun("r2", "c2", startedAt = 30L)
        database.attachmentDao().insert(
            AttachmentEntity(
                id = "att-2",
                conversationId = "c2",
                messageId = "m2",
                fileId = "file-2",
                fileName = "b.txt",
                createdAt = 30L,
            ),
        )

        val legacyConversation = requireNotNull(database.conversationDao().get("c2"))
        assertEquals("default", legacyConversation.workspaceId)
        assertNull(legacyConversation.sourceConversationId)
        val legacyMessage = requireNotNull(database.messageDao().get("m2"))
        assertNull(legacyMessage.usageJson)
        assertNull(legacyMessage.sourceMessageId)
        val legacyRun = requireNotNull(database.agentRunDao().get("r2"))
        assertFalse(legacyRun.taskMode)
        val legacyAttachment = database.attachmentDao().getByConversation("c2").single()
        assertNull(legacyAttachment.remoteFileId)
        assertEquals(0L, legacyAttachment.sizeBytes)
        assertFalse(legacyAttachment.isImage)
    }

    @Test
    fun messageSearchMatchesContentAndReasoningCaseInsensitively() = runBlocking {
        createConversation("c1")
        createConversation("c2")
        val messageDao = database.messageDao()
        messageDao.insertAll(
            listOf(
                message(
                    id = "m1",
                    conversationId = "c1",
                    content = "Hello World",
                    createdAt = 100L,
                    sourceMessageId = "src-1",
                ),
                message(
                    id = "m2",
                    conversationId = "c1",
                    content = "plain",
                    reasoningContent = "Deep THINKING about Room",
                    createdAt = 200L,
                    sourceMessageId = "src-2",
                ),
                message(
                    id = "m3",
                    conversationId = "c2",
                    content = "100% literal value",
                    createdAt = 300L,
                ),
                message(
                    id = "m4",
                    conversationId = "c2",
                    content = "under_score test",
                    createdAt = 400L,
                ),
                message(
                    id = "m5",
                    conversationId = "c2",
                    content = "HELLO again",
                    createdAt = 500L,
                    sourceMessageId = "src-3",
                ),
                message(
                    id = "m6",
                    conversationId = "c1",
                    content = "你好，世界",
                    createdAt = 250L,
                ),
            ),
        )

        assertEquals(listOf("m5", "m1"), messageDao.search("hello").first().map { it.id })
        assertEquals(listOf("m5", "m1"), messageDao.search("  HeLLo  ").first().map { it.id })
        assertEquals(listOf("m2"), messageDao.search("thinking").first().map { it.id })
        assertEquals(listOf("m3"), messageDao.search("%").first().map { it.id })
        assertEquals(listOf("m4"), messageDao.search("_").first().map { it.id })
        assertEquals(listOf("m6"), messageDao.search("世界").first().map { it.id })
        assertTrue(messageDao.search("").first().isEmpty())
        assertTrue(messageDao.search("   ").first().isEmpty())
        assertTrue(messageDao.search("absent").first().isEmpty())

        assertEquals("m1", messageDao.getBySourceMessageId("c1", "src-1")?.id)
        assertNull(messageDao.getBySourceMessageId("c2", "src-1"))
        assertEquals(listOf("m1", "m2"), messageDao.getBySourceMessageIds("c1").map { it.id })
    }

    @Test
    fun messageUpdatePersistsNewAttachmentIndependentFields() = runBlocking {
        createConversation("c1")
        val messageDao = database.messageDao()
        messageDao.insert(
            message(
                id = "m1",
                content = "before",
                reasoningContent = "old reasoning",
                status = "STREAMING",
                createdAt = 100L,
            ),
        )

        val updated = requireNotNull(messageDao.get("m1")).copy(
            content = "after",
            reasoningContent = null,
            status = "COMPLETED",
            usageJson = """{"total_tokens":42}""",
            sourceMessageId = "src-2b",
        )
        messageDao.update(updated)

        val reloaded = requireNotNull(messageDao.get("m1"))
        assertEquals("after", reloaded.content)
        assertNull(reloaded.reasoningContent)
        assertEquals("COMPLETED", reloaded.status)
        assertEquals("""{"total_tokens":42}""", reloaded.usageJson)
        assertEquals("src-2b", reloaded.sourceMessageId)
        assertEquals(100L, reloaded.createdAt)
    }

    @Test
    fun searchReturnsAtMostTwoHundredNewestMatches() = runBlocking {
        createConversation("c1")
        val messageDao = database.messageDao()
        val messages = (1..205).map { index ->
            MessageEntity(
                id = "limit-${index.toString().padStart(3, '0')}",
                conversationId = "c1",
                parentId = null,
                role = MessageRoles.USER,
                content = "limit marker $index",
                createdAt = 1000L + index,
            )
        }
        messageDao.insertAll(messages)

        val results = messageDao.search("limit marker").first()
        assertEquals(200, results.size)
        assertEquals("limit-205", results.first().id)
        assertEquals("limit-006", results.last().id)
    }

    @Test
    fun interruptStreamingMarksOnlyStreamingMessages() = runBlocking {
        createConversation("c1")
        val messageDao = database.messageDao()
        messageDao.insertAll(
            listOf(
                message(id = "s1", content = "streaming 1", status = "STREAMING", createdAt = 100L),
                message(id = "s2", content = "streaming 2", status = "STREAMING", createdAt = 200L),
                message(id = "done", content = "done", status = "COMPLETED", createdAt = 300L),
                message(id = "failed", content = "failed", status = "FAILED", createdAt = 400L),
                message(id = "cancelled", content = "cancelled", status = "CANCELLED", createdAt = 500L),
                message(id = "partial", content = "interrupted", status = "INTERRUPTED", createdAt = 600L),
            ),
        )

        assertEquals(2, messageDao.interruptStreaming())

        val byId = messageDao.getByConversation("c1").associateBy { it.id }
        assertEquals("INTERRUPTED", byId.getValue("s1").status)
        assertEquals("INTERRUPTED", byId.getValue("s2").status)
        assertEquals("COMPLETED", byId.getValue("done").status)
        assertEquals("FAILED", byId.getValue("failed").status)
        assertEquals("CANCELLED", byId.getValue("cancelled").status)
        assertEquals("INTERRUPTED", byId.getValue("partial").status)
        assertEquals(0, messageDao.interruptStreaming())
    }

    @Test
    fun interruptActiveRunsMarksWaitingAndRunningWithFinishedAt() = runBlocking {
        createConversation("c1")
        val runDao = database.agentRunDao()
        createRun("r-running", "c1", status = RunStatuses.RUNNING, startedAt = 100L)
        createRun("r-waiting", "c1", status = RunStatuses.WAITING, startedAt = 200L)
        createRun(
            "r-completed",
            "c1",
            status = RunStatuses.COMPLETED,
            startedAt = 300L,
            finishedAt = 350L,
        )
        createRun(
            "r-failed",
            "c1",
            status = RunStatuses.FAILED,
            startedAt = 400L,
            finishedAt = 450L,
            error = "boom",
        )
        createRun(
            "r-cancelled",
            "c1",
            status = RunStatuses.CANCELLED,
            startedAt = 500L,
            finishedAt = 550L,
        )
        createRun(
            "r-interrupted",
            "c1",
            status = RunStatuses.INTERRUPTED,
            startedAt = 600L,
            finishedAt = 650L,
        )

        assertEquals(
            listOf(
                "r-interrupted",
                "r-cancelled",
                "r-failed",
                "r-completed",
                "r-waiting",
                "r-running",
            ),
            runDao.observeAll().first().map { it.id },
        )

        val now = 9_999L
        assertEquals(2, runDao.interruptActive(now))

        val running = requireNotNull(runDao.get("r-running"))
        assertEquals(RunStatuses.INTERRUPTED, running.status)
        assertEquals(now, requireNotNull(running.finishedAt))
        assertEquals(100L, running.startedAt)
        assertNull(running.error)

        val waiting = requireNotNull(runDao.get("r-waiting"))
        assertEquals(RunStatuses.INTERRUPTED, waiting.status)
        assertEquals(now, requireNotNull(waiting.finishedAt))
        assertEquals(200L, waiting.startedAt)

        val completed = requireNotNull(runDao.get("r-completed"))
        assertEquals(RunStatuses.COMPLETED, completed.status)
        assertEquals(350L, requireNotNull(completed.finishedAt))

        val failed = requireNotNull(runDao.get("r-failed"))
        assertEquals(RunStatuses.FAILED, failed.status)
        assertEquals(450L, requireNotNull(failed.finishedAt))
        assertEquals("boom", failed.error)

        val cancelled = requireNotNull(runDao.get("r-cancelled"))
        assertEquals(RunStatuses.CANCELLED, cancelled.status)
        assertEquals(550L, requireNotNull(cancelled.finishedAt))

        val alreadyInterrupted = requireNotNull(runDao.get("r-interrupted"))
        assertEquals(RunStatuses.INTERRUPTED, alreadyInterrupted.status)
        assertEquals(650L, requireNotNull(alreadyInterrupted.finishedAt))

        assertEquals(0, runDao.interruptActive(now + 1L))

        runDao.setStatus("r-completed", RunStatuses.WAITING)
        val reopened = requireNotNull(runDao.get("r-completed"))
        assertEquals(RunStatuses.WAITING, reopened.status)
        assertEquals(350L, requireNotNull(reopened.finishedAt))

        assertEquals(1, runDao.interruptActive(now + 2L))
        val reopenedInterrupted = requireNotNull(runDao.get("r-completed"))
        assertEquals(RunStatuses.INTERRUPTED, reopenedInterrupted.status)
        assertEquals(now + 2L, requireNotNull(reopenedInterrupted.finishedAt))
    }

    @Test
    fun runStepsAndOutputFilesAreOrderedAndCascadeWithConversation() = runBlocking {
        createConversation("c1")
        createConversation("c2")
        createRun("r1", "c1", startedAt = 100L)
        createRun("r2", "c2", startedAt = 200L)

        val runDao = database.agentRunDao()
        val outputDao = database.outputFileDao()

        runDao.addStep(
            RunStepEntity(
                id = "step-2",
                runId = "r1",
                kind = "MODEL",
                title = "second",
                detail = "d2",
                createdAt = 200L,
            ),
        )
        runDao.addStep(
            RunStepEntity(
                id = "step-1",
                runId = "r1",
                kind = "TOOL_CALL",
                title = "first",
                createdAt = 100L,
            ),
        )
        runDao.addStep(
            RunStepEntity(
                id = "step-3",
                runId = "r2",
                kind = "FINAL",
                title = "other",
                createdAt = 300L,
            ),
        )

        assertEquals(listOf("step-1", "step-2"), runDao.getSteps("r1").map { it.id })
        assertEquals(listOf("step-1", "step-2"), runDao.observeSteps("r1").first().map { it.id })
        assertEquals("", runDao.getSteps("r1").first { it.id == "step-1" }.detail)
        assertTrue(runDao.getSteps("missing").isEmpty())

        outputDao.upsert(
            OutputFileEntity(
                id = "file-2",
                runId = "r1",
                relativePath = "b.txt",
                sizeBytes = 20L,
                createdAt = 200L,
            ),
        )
        outputDao.upsertAll(
            listOf(
                OutputFileEntity(
                    id = "file-1",
                    runId = "r1",
                    relativePath = "a.txt",
                    sizeBytes = 10L,
                    createdAt = 100L,
                ),
                OutputFileEntity(
                    id = "file-3",
                    runId = "r2",
                    workspaceId = "ws-2",
                    relativePath = "c.txt",
                    sizeBytes = 30L,
                    createdAt = 300L,
                ),
            ),
        )

        assertEquals(listOf("file-1", "file-2"), outputDao.getByRun("r1").map { it.id })
        assertEquals(listOf("file-1", "file-2"), outputDao.observeByRun("r1").first().map { it.id })
        assertEquals(listOf("file-1", "file-2"), outputDao.getByWorkspace("default").map { it.id })
        assertEquals(listOf("file-1", "file-2"), outputDao.observeByWorkspace("default").first().map { it.id })
        assertEquals(listOf("file-3"), outputDao.getByWorkspace("ws-2").map { it.id })

        val stored = outputDao.getByRun("r1").first { it.id == "file-2" }
        assertEquals("default", stored.workspaceId)
        assertEquals("b.txt", stored.relativePath)
        assertEquals(20L, stored.sizeBytes)

        outputDao.upsert(stored.copy(relativePath = "b-renamed.txt", sizeBytes = 21L))
        val renamed = outputDao.getByRun("r1").first { it.id == "file-2" }
        assertEquals("b-renamed.txt", renamed.relativePath)
        assertEquals(21L, renamed.sizeBytes)

        database.conversationDao().delete("c1")

        assertNull(runDao.get("r1"))
        assertTrue(runDao.getSteps("r1").isEmpty())
        assertTrue(outputDao.getByRun("r1").isEmpty())
        assertNull(runDao.observe("r1").first())

        assertNotNull(runDao.get("r2"))
        assertEquals(1, runDao.getSteps("r2").size)
        assertEquals(listOf("file-3"), outputDao.getByRun("r2").map { it.id })
    }

    @Test
    fun attachmentQueriesAndUpdatePersistRemoteFileId() = runBlocking {
        createConversation("c1")
        createConversation("c2")
        val messageDao = database.messageDao()
        messageDao.insertAll(
            listOf(
                message(id = "m1", conversationId = "c1", content = "one", createdAt = 10L),
                message(id = "m2", conversationId = "c2", content = "two", createdAt = 20L),
            ),
        )

        val attachmentDao = database.attachmentDao()
        attachmentDao.insert(
            AttachmentEntity(
                id = "att-2",
                conversationId = "c1",
                messageId = "m1",
                fileId = "f2",
                fileName = "two.txt",
                sizeBytes = 2L,
                createdAt = 200L,
            ),
        )
        attachmentDao.insertAll(
            listOf(
                AttachmentEntity(
                    id = "att-1",
                    conversationId = "c1",
                    messageId = "m1",
                    fileId = "f1",
                    fileName = "one.txt",
                    sizeBytes = 1L,
                    createdAt = 100L,
                ),
                AttachmentEntity(
                    id = "att-3",
                    conversationId = "c2",
                    messageId = "m2",
                    fileId = "f3",
                    fileName = "three.txt",
                    sizeBytes = 3L,
                    createdAt = 300L,
                ),
            ),
        )

        assertEquals(listOf("att-1", "att-2"), attachmentDao.getByConversation("c1").map { it.id })
        assertEquals(listOf("att-1", "att-2"), attachmentDao.getByMessage("m1").map { it.id })
        assertEquals(listOf("att-1", "att-2"), attachmentDao.observeByConversation("c1").first().map { it.id })
        assertEquals(listOf("att-3"), attachmentDao.getByConversation("c2").map { it.id })
        assertNull(attachmentDao.getByConversation("c1").first { it.id == "att-1" }.remoteFileId)

        val updated = attachmentDao.getByConversation("c1").first { it.id == "att-1" }.copy(
            remoteFileId = "remote-file-1",
            localPath = "/data/new/one.txt",
            sizeBytes = 11L,
        )
        attachmentDao.update(updated)

        val reloaded = attachmentDao.getByConversation("c1").first { it.id == "att-1" }
        assertEquals("remote-file-1", reloaded.remoteFileId)
        assertEquals("/data/new/one.txt", reloaded.localPath)
        assertEquals(11L, reloaded.sizeBytes)
        assertEquals("one.txt", reloaded.fileName)
        assertNull(attachmentDao.getByConversation("c1").first { it.id == "att-2" }.remoteFileId)
    }

    @Test
    fun revokeNetworkDeletesOnlyConversationNetworkGrants() = runBlocking {
        createConversation("c1")
        createConversation("c2")
        createRun("r1", "c1", startedAt = 100L)
        createRun("r2", "c2", startedAt = 200L)

        val approvalDao = database.approvalDao()
        approvalDao.insert(
            approval(
                id = "a1",
                runId = "r1",
                conversationId = "c1",
                toolName = "web_fetch",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "CONVERSATION",
                createdAt = 100L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a2",
                runId = "r1",
                conversationId = "c1",
                toolName = "web_search",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "CONVERSATION",
                createdAt = 200L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a3",
                runId = "r1",
                conversationId = "c1",
                toolName = "web_fetch",
                decision = ApprovalDecision.ALLOW_ONCE,
                scope = "ONCE",
                createdAt = 300L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a4",
                runId = "r1",
                conversationId = "c1",
                toolName = "files_write",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "CONVERSATION",
                createdAt = 400L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a5",
                runId = "r2",
                conversationId = "c2",
                toolName = "web_fetch",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "CONVERSATION",
                createdAt = 500L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a6",
                runId = "r1",
                conversationId = "c1",
                toolName = "terminal_run",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "CONVERSATION",
                createdAt = 600L,
            ),
        )
        approvalDao.insert(
            approval(
                id = "a7",
                runId = "r1",
                conversationId = "c1",
                toolName = "web_fetch",
                decision = ApprovalDecision.ALLOW_CONVERSATION,
                scope = "SITE:example.com",
                createdAt = 700L,
            ),
        )

        assertEquals(
            listOf("a1", "a2", "a3", "a4", "a6", "a7"),
            approvalDao.observeByConversation("c1").first().map { it.id },
        )

        approvalDao.revokeNetwork("c1")

        assertEquals(
            listOf("a3", "a4", "a6"),
            approvalDao.observeByConversation("c1").first().map { it.id },
        )
        assertFalse(
            approvalDao.hasDecision(
                "c1",
                "web_fetch",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        assertFalse(
            approvalDao.hasDecision(
                "c1",
                "web_search",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        assertTrue(
            approvalDao.hasDecision(
                "c1",
                "web_fetch",
                ApprovalDecision.ALLOW_ONCE.name,
            ),
        )
        assertTrue(
            approvalDao.hasDecision(
                "c1",
                "files_write",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        assertTrue(
            approvalDao.hasDecision(
                "c1",
                "terminal_run",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        assertTrue(
            approvalDao.hasDecision(
                "c2",
                "web_fetch",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )

        approvalDao.revokeToolGrants("c1", listOf("files_write"))
        assertEquals(
            listOf("a3", "a6"),
            approvalDao.observeByConversation("c1").first().map { it.id },
        )
        assertTrue(
            approvalDao.hasDecision(
                "c1",
                "terminal_run",
                ApprovalDecision.ALLOW_CONVERSATION.name,
            ),
        )
        approvalDao.revokeNetwork("missing")
    }

    private suspend fun createConversation(
        id: String,
        title: String = "会话 $id",
        workspaceId: String = "default",
        sourceConversationId: String? = null,
        createdAt: Long = 1L,
        updatedAt: Long = createdAt,
        currentLeafId: String? = null,
    ) {
        database.conversationDao().insert(
            ConversationEntity(
                id = id,
                title = title,
                currentLeafId = currentLeafId,
                modelId = "deepseek-flash",
                createdAt = createdAt,
                updatedAt = updatedAt,
                workspaceId = workspaceId,
                sourceConversationId = sourceConversationId,
            ),
        )
    }

    private suspend fun createRun(
        id: String,
        conversationId: String,
        status: String = RunStatuses.COMPLETED,
        startedAt: Long = 1L,
        finishedAt: Long? = null,
        error: String? = null,
        taskMode: Boolean = false,
    ) {
        database.agentRunDao().insert(
            AgentRunEntity(
                id = id,
                conversationId = conversationId,
                userMessageId = "user-$id",
                status = status,
                error = error,
                modelId = "deepseek-flash",
                startedAt = startedAt,
                finishedAt = finishedAt,
                taskMode = taskMode,
            ),
        )
    }

    private fun message(
        id: String,
        conversationId: String = "c1",
        parentId: String? = null,
        role: String = MessageRoles.USER,
        content: String,
        reasoningContent: String? = null,
        status: String = "COMPLETED",
        createdAt: Long,
        usageJson: String? = null,
        sourceMessageId: String? = null,
    ): MessageEntity = MessageEntity(
        id = id,
        conversationId = conversationId,
        parentId = parentId,
        role = role,
        content = content,
        reasoningContent = reasoningContent,
        status = status,
        createdAt = createdAt,
        usageJson = usageJson,
        sourceMessageId = sourceMessageId,
    )

    private fun approval(
        id: String,
        runId: String,
        conversationId: String,
        toolName: String,
        decision: ApprovalDecision,
        scope: String,
        createdAt: Long,
    ): ApprovalEntity = ApprovalEntity(
        id = id,
        runId = runId,
        conversationId = conversationId,
        messageId = null,
        toolName = toolName,
        argumentsJson = "{}",
        decision = decision.name,
        scope = scope,
        createdAt = createdAt,
    )
}
