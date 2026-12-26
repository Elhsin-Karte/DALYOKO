package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.listLeafSummaries
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PermissionAndCompactInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = f(request)
    }

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) yield()
        return result
    }

    @Test
    fun planModeFiltersWriteToolsAndInjectsPlanPrompt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            var sawWriteTool = true
            var sawPlanMarker = false
            val provider = fakeProvider { req ->
                sawWriteTool = req.tools.any { it.name == "files_write" }
                sawPlanMarker = req.messages.any { it.role == AgentRole.SYSTEM && it.content.contains(AgentSystemPrompts.PLAN_MARKER) }
                ModelResponse("只读计划输出")
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileWriteTool(), TodoWriteTool()) },
            )
            val id = newId()
            val plan = planTurn(
                id, null, emptyList(), emptyList(), "帮我规划目录重构", emptyList(), "mock", "auto", true,
                permissionMode = AgentPermissionMode.PLAN,
            )
            assertTrue(coordinator.start(plan))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertFalse("PLAN mode must not advertise files_write", sawWriteTool)
            assertTrue("PLAN system prompt must contain marker", sawPlanMarker)
            assertTrue(container.repository.observeApprovals(id).first().isEmpty())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun autoEditModeAutoAllowsFileWriteAndRecordsAuditRow() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val path = "auto-edit-${newId().take(8)}.txt"
        val output = resolveWorkspaceFile(path)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            var calls = 0
            val call = ToolCall("w1", "files_write", """{"path":"$path","content":"auto-edit-body"}""")
            val provider = fakeProvider { req ->
                calls++
                if (calls == 1) ModelResponse("", listOf(call)) else {
                    assertTrue(req.tools.any { it.name == "files_write" })
                    ModelResponse("已写入文件")
                }
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileWriteTool()) },
            )
            val plan = planTurn(
                newId(), null, emptyList(), emptyList(), "写入一个文件", emptyList(), "mock", "auto", true,
                permissionMode = AgentPermissionMode.AUTO_EDIT,
            )
            assertTrue(coordinator.start(plan))
            assertEquals("COMPLETED", coordinator.awaitDone(plan.conversationId).outcome)
            assertTrue("AUTO_EDIT must not wait on user approval", coordinator.pendingApprovals.value.isEmpty())
            assertEquals("auto-edit-body", output.readText())
            val approvals = container.repository.observeApprovals(plan.conversationId).first()
            assertEquals(1, approvals.size)
            assertEquals("AUTO_ALLOW", approvals.single().decision)
            assertEquals("AUTO_EDIT", approvals.single().scope)
            assertEquals(2, calls)
        } finally {
            if (output.exists()) output.delete()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun demoTodoChainCompletesAndPersistsFinalPlanState() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val coordinator = TaskCoordinator(
                container = container,
                scope = scope,
                provider = { _, _ -> DemoChatModelProvider(chunkDelayMillis = 0L) },
                loadKey = { "offline-demo" },
                tools = { listOf(TodoWriteTool(), DemoShowcaseTool) },
            )
            val id = newId()
            val plan = planTurn(id, null, emptyList(), emptyList(), "梳理 N4 演示笔记", emptyList(), "mock", "auto", true)
            assertTrue(coordinator.start(plan))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)

            val rows = db.messageDao().getByConversation(id)
            val todoToolResults = rows.filter { it.role == MessageRoles.TOOL && it.content.contains("Todo list updated") }
            assertTrue("expected at least 2 todo_write results, got ${todoToolResults.size}", todoToolResults.size >= 2)
            assertTrue(rows.any { it.role == MessageRoles.TOOL && it.content.contains("演示工作区扫描") })
            val todos = TodoPlanCodec.latestFromPath(reconstructPath(rows, container.repository.getConversation(id)?.currentLeafId))
            assertEquals(3, todos.size)
            assertTrue(todos.all { it.status == TodoStatus.COMPLETED })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun compactContextForksSummaryBranchAndKeepsOldBranch() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            container.settingsStore.setDemoMode(true)
            withTimeout(5_000) { container.settingsStore.demoModeEnabled.first { it } }
            delay(400)

            val repo = container.repository
            val id = repo.createConversation("mock")
            var parent: String? = null
            repeat(4) { turn ->
                val u = MessageEntity(newId(), id, parent, MessageRoles.USER, "第 $turn 轮问题：研究 N4 键长", createdAt = 1000L + turn * 10)
                repo.appendMessage(u)
                val a = MessageEntity(newId(), id, u.id, MessageRoles.ASSISTANT, "第 $turn 轮回答：构型参数", createdAt = 1005L + turn * 10)
                repo.appendMessage(a)
                parent = a.id
            }
            val oldLeaf = repo.getConversation(id)?.currentLeafId
            val oldPath = repo.getPathMessages(id)
            assertEquals(8, oldPath.size)

            val vm = ChatViewModel(container, id, fresh = false)
            try {
                vm.compactContext("保留 N4 键长参数")
                withTimeout(20_000) {
                    while (vm.compacting.value || vm.localError.value == null && repo.getConversation(id)?.currentLeafId == oldLeaf) {
                        if (vm.localError.value != null) throw AssertionError("compact failed: ${vm.localError.value}")
                        delay(100)
                    }
                }
                val newLeaf = repo.getConversation(id)?.currentLeafId
                assertNotEquals(oldLeaf, newLeaf)
                assertEquals(null, vm.localError.value)

                val all = repo.getAllMessages(id)
                val newPath = reconstructPath(all, newLeaf)
                assertEquals(2, newPath.size)
                assertEquals(MessageRoles.USER, newPath[0].role)
                assertTrue(newPath[0].content.contains("上下文压缩检查点 · 已接续前序 8 条对话"))
                assertTrue(newPath[0].content.contains("## 1. 用户目标与约束"))
                assertTrue(newPath[0].content.contains(oldLeaf!!.take(8)))
                assertEquals(ContextCompactor.CHECKPOINT_ACK, newPath[1].content)

                assertEquals(oldPath.map { it.id }.toSet(), all.map { it.id }.toSet().intersect(oldPath.map { it.id }.toSet()))
                assertTrue(all.containsAll(oldPath))
                val leaves = listLeafSummaries(all, newLeaf)
                assertTrue(leaves.size >= 2)
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            db.close()
        }
    }
}
