package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TaskCoordinatorTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun verify(block: suspend (AppContainer, CoroutineScope) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            withTimeout(15_000) { block(container, scope) }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }
    private fun plan(id: String = newId(), task: Boolean = true) = planTurn(id,null,emptyList(),emptyList(),"测试",emptyList(),"mock","auto",task)
    private fun fake(f: suspend (ModelRequest, suspend (ModelStreamDelta) -> Unit) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit) = f(request, onDelta)
    }
    private suspend fun TaskCoordinator.done(id: String): TaskState {
        val result = tasks.first { it[id]?.running == false }.getValue(id)
        while (busy(id)) yield()
        return result
    }
    @Test fun workspaceRejectsLinkedDirectoryAndFiles() {
        val temp = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "workspace-test")
        val root = temp.resolve("unit")
        val outside = java.nio.file.Files.createDirectory(temp.resolve("outside"))
        val sandbox = WorkspaceFiles(root.toFile())
        val child = java.nio.file.Files.createSymbolicLink(root.resolve("ref"), outside)
        try {
            assertTrue(runCatching { sandbox.resolve("ref/secret.txt") }.isFailure)
            assertTrue(runCatching { WorkspaceFiles(child.toFile()) }.isFailure)
            assertTrue(sandbox.list().entries.isEmpty())
        } finally {
            java.nio.file.Files.delete(child)
            java.nio.file.Files.delete(root)
            java.nio.file.Files.delete(outside)
            java.nio.file.Files.delete(temp)
        }
    }

    @Test fun approveFromTaskListExactlyOnceAndRecordResult() = verify { c, scope ->
        val plan = plan()
        val path = "validation-${newId()}.txt"
        val call = ToolCall("one", "files_write", """{"path":"$path","content":"saved"}""")
        val count = AtomicInteger()
        val provider = fake { req, _ ->
            if (count.incrementAndGet() == 1) ModelResponse("", listOf(call), "tool request")
            else {
                check(req.messages.last().role == AgentRole.TOOL)
                ModelResponse("完成", usageJson = "{\"total_tokens\":32}")
            }
        }
        val coordinator = TaskCoordinator(c, scope, { _, _ -> provider }, { "fake" }, { listOf(FileWriteTool()) })
        val id = plan.conversationId
        val output = resolveWorkspaceFile(path)
        try {
            assertTrue(coordinator.start(plan))
            assertFalse(coordinator.start(plan))
            val prompt = coordinator.pendingApprovals.first { it.isNotEmpty() }.single()
            assertEquals("WAITING", c.database.agentRunDao().get(prompt.runId)?.status)
            assertFalse(output.exists())
            coordinator.resolveApproval(prompt.id, ApprovalDecision.ALLOW_ONCE)
            coordinator.resolveApproval(prompt.id, ApprovalDecision.DENY)
            assertEquals("COMPLETED", coordinator.done(id).outcome)
            assertEquals(2, count.get())
            assertEquals("saved", output.readText())
            assertEquals(path, c.database.outputFileDao().getByRun(prompt.runId).single().relativePath)
            assertEquals("ALLOW_ONCE", c.repository.observeApprovals(id).first().single().decision)
            assertTrue(c.repository.getPathMessages(id).last().usageJson!!.contains("32"))
            assertTrue(c.database.agentRunDao().getSteps(prompt.runId).any { it.kind == "APPROVAL" })
        } finally { if (output.name == path && output.parentFile == workspaceDirectory()) output.delete() }
    }
    @Test fun stoppedStreamPreservesPartialAnswerAndRetryForks() = verify { c, scope ->
        val p = plan(task = false)
        val id = p.conversationId
        val provider = fake { req, delta ->
            check(req.tools.isEmpty())
            delta(ModelStreamDelta("部分回答", "合成思考")); awaitCancellation()
        }
        val coordinator = TaskCoordinator(c, scope, { _, _ -> provider }, { "fake" })
        coordinator.start(p)
        coordinator.tasks.first { it[id]?.streamingContent == "部分回答" }
        coordinator.stop(id)
        assertEquals("CANCELLED", coordinator.done(id).outcome)
        val rows = c.repository.getPathMessages(id)
        assertEquals("部分回答", rows.last().content)
        assertEquals("CANCELLED", rows.last().status)
        val retry = planTurn(id, c.repository.getConversation(id), rows, emptyList(), "", emptyList(), "mock", "auto", false, retryId = rows.last().id)
        val second = TaskCoordinator(c, scope, { _, _ -> fake { request, _ ->
            check(request.messages.size == 1 && request.messages.single().role == AgentRole.USER)
            ModelResponse("新回答")
        } }, { "fake" })
        second.start(retry)
        assertEquals("COMPLETED", second.done(id).outcome)
        assertEquals(2, c.repository.getAllMessages(id).count { it.parentId == p.user.id })
    }
    @Test fun missingKeyDoesNotCreateBlankSession() = verify { c, scope ->
        val p = plan()
        val coordinator = TaskCoordinator(c, scope, loadKey = { null })
        coordinator.start(p)
        assertEquals("FAILED", coordinator.done(p.conversationId).outcome)
        assertTrue(c.database.conversationDao().getAll().isEmpty())
    }
    @Test fun siteGrantNeverAppliesToAnotherSiteOrAfterRevocation() = verify { c, scope ->
        val p = plan()
        val id = p.conversationId
        val calls = AtomicInteger()
        val tool = object : Tool {
            override val spec = ToolSpec("web_fetch", "synthetic test", "{}", ToolRisk.NETWORK)
            override suspend fun execute(argumentsJson: String): String { calls.incrementAndGet(); return "synthetic" }
        }
        var index = 0
        val provider = fake { _, _ ->
            val site = listOf("example.org", "example.org", "example.net", "example.org").getOrNull(index++)
            if (site == null) ModelResponse("done") else ModelResponse("", listOf(ToolCall("call$index", "web_fetch", """{"url":"https://$site/$index"}""")))
        }
        val coordinator = TaskCoordinator(c, scope, { _, _ -> provider }, { "fake" }, { listOf(tool) })
        coordinator.start(p)
        suspend fun request(site: String, n: Int) = coordinator.pendingApprovals.first { list -> list.any { it.call.id == "call$n" } }.single().also {
            assertEquals("https://$site:443", it.site)
        }
        coordinator.resolveApproval(request("example.org", 1).id, ApprovalDecision.ALLOW_CONVERSATION)
        val different = request("example.net", 3)
        assertEquals(2, calls.get())
        c.database.approvalDao().revokeNetwork(id)
        coordinator.resolveApproval(different.id, ApprovalDecision.DENY)
        val revoked = request("example.org", 4)
        coordinator.stop(id)
        assertEquals("CANCELLED", coordinator.done(id).outcome)
        coordinator.resolveApproval(revoked.id, ApprovalDecision.ALLOW_ONCE)
        assertEquals(2, calls.get())
        assertTrue(coordinator.pendingApprovals.value.isEmpty())
    }
    @Test fun branchProjectionDoesNotLeakOtherAttachmentsOrThinking() = verify { _, _ ->
        val id = "example"
        val root = MessageEntity("1",id,null,"USER","question",createdAt=0)
        val a = MessageEntity("2",id,"1","ASSISTANT","left", reasoningContent="private", createdAt=1)
        val b = a.copy(id="3", content="right")
        val file = AttachmentEntity("a",id,"3","a","other",localPath="missing",createdAt=1)
        val chat = ConversationEntity(id,"demo","2","mock",0,1)
        val plan = planTurn(id,chat,listOf(root,a,b),listOf(file),"next",emptyList(),"mock","auto",false)
        assertTrue(plan.files.isEmpty())
        val request = plan.toRequestMessages { _, _ -> error("unexpected upload") }
        assertEquals(listOf("question", "left", "next"), request.map { it.content })
        assertTrue(request.all { it.reasoningContent.isEmpty() })
    }
}
