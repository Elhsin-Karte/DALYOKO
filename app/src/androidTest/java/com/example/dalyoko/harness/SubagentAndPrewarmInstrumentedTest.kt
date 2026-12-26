package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SubagentAndPrewarmInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        runBlocking {
            val store = com.example.dalyoko.data.SettingsStore(context)
            store.setDemoMode(false)
            store.setPrewarmSummaryEnabled(false)
            store.setContextWindowTokens(128_000)
            store.setPermissionMode(AgentPermissionMode.ASK)
            store.setSubagentEnabled(false)
        }
    }

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
            f(request)
    }

    private suspend fun TaskCoordinator.awaitIdle(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) kotlinx.coroutines.yield()
        return result
    }

    @Test
    fun taskAutoEditAutoApprovesWithoutPromptAndKeepsChildMessagesOutOfRoom() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            container.settingsStore.setSubagentEnabled(true)
            withTimeout(5_000) { while (container.isDemoModeActive()) kotlinx.coroutines.delay(30) }
            val childCalls = AtomicInteger(0)
            val parentCalls = AtomicInteger(0)
            var toolSummary = ""
            val marker = File(container.context.filesDir, "workspace/should_not_exist.txt").apply { parentFile?.mkdirs(); delete() }
            val provider = fakeProvider { req ->
                val isChild = req.messages.any {
                    it.role == AgentRole.SYSTEM && it.content.startsWith(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER)
                }
                if (isChild) {
                    assertTrue("child must only be offered whitelisted tools", SubagentTaskTool.CHILD_TOOL_NAMES.containsAll(req.tools.map { it.name }))
                    if (childCalls.incrementAndGet() == 1) {
                        ModelResponse(
                            "",
                            toolCalls = listOf(
                                ToolCall("c_list", "files_list", """{"path":"."}"""),
                                ToolCall("c_write", "files_write", """{"path":"should_not_exist.txt","content":"bad"}"""),
                            ),
                        )
                    } else {
                        ModelResponse("子代理探查结论：目录正常")
                    }
                } else {
                    when (parentCalls.incrementAndGet()) {
                        1 -> ModelResponse("", toolCalls = listOf(ToolCall("p_task", "task", """{"description":"检查目录","prompt":"列出根目录文件"}""")))
                        else -> {
                            toolSummary = req.messages.last { it.role == AgentRole.TOOL }.content
                            ModelResponse("父任务已完成")
                        }
                    }
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { listOf(FileListTool()) })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "请使用子代理", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.AUTO_EDIT)))
            val done = coordinator.awaitIdle(id)
            assertEquals("AUTO_EDIT 下只读子代理不应弹窗", RunStatuses.COMPLETED, done.outcome)
            assertFalse("父任务不应产生待审批项", coordinator.pendingApprovals.value.any { it.conversationId == id })

            val runRow = db.agentRunDao().get(done.runId)
            assertEquals(RunStatuses.COMPLETED, runRow?.status)
            val approvals = db.approvalDao().observeByConversation(id).first()
            assertTrue(approvals.any { it.toolName == "task" && it.decision == "AUTO_ALLOW" && it.scope == "READ_ONLY_SUBAGENT" })
            assertFalse(approvals.any { it.toolName == "task" && it.decision == "ALLOW_ONCE" })

            val rows = db.messageDao().getByConversation(id)
            assertTrue(rows.none { it.role == "SYSTEM" })
            val toolRows = rows.filter { it.role == MessageRoles.TOOL }
            assertEquals(1, toolRows.size)
            assertEquals("p_task", toolRows.single().toolCallId)
            assertTrue(toolSummary.contains("子代理探查结论：目录正常"))
            assertFalse(File(marker.parentFile, "should_not_exist.txt").exists())

            val steps = db.agentRunDao().getSteps(done.runId)
            assertTrue(steps.any { it.title.contains("子代理开始") })
            assertTrue(steps.any { it.title.contains("子代理结束") })
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun taskInTaskAskPromptsBeforeSpawningSubagent() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            container.settingsStore.setSubagentEnabled(true)
            val parentCalls = AtomicInteger(0)
            val provider = fakeProvider { req ->
                val isChild = req.messages.any {
                    it.role == AgentRole.SYSTEM && it.content.startsWith(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER)
                }
                if (isChild) {
                    ModelResponse("子代理摘要")
                } else if (parentCalls.incrementAndGet() == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("p_task_ask", "task", """{"description":"子任务","prompt":"探查"}""")))
                } else {
                    ModelResponse("已汇总子代理结果")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { listOf(FileListTool()) })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "用子代理看看", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val approval = withTimeout(5_000) { coordinator.pendingApprovals.first { list -> list.any { it.conversationId == id } }.first { it.conversationId == id } }
            assertEquals("task", approval.call.name)
            coordinator.resolveApproval(approval.id, ApprovalDecision.ALLOW_ONCE)
            val done = coordinator.awaitIdle(id)
            assertEquals(RunStatuses.COMPLETED, done.outcome)
            val toolRows = db.messageDao().getByConversation(id).filter { it.role == MessageRoles.TOOL }
            assertEquals(1, toolRows.size)
            assertEquals("p_task_ask", toolRows.single().toolCallId)
            assertTrue(toolRows.single().content.contains("子代理摘要"))
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun completeOnceDefaultsToThinkingOffAndForwardsProviderProfile() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            var seenThinking: String? = null
            var seenProfile: String? = null
            val coordinator = TaskCoordinator(
                container, scope,
                { _, plan -> seenThinking = plan.thinking; seenProfile = plan.providerProfileId; fakeProvider { ModelResponse("一句话摘要") } },
                { "fake" },
                { emptyList() },
            )
            val out = coordinator.completeOnce("系统", "用户", "mock-model", providerProfileId = "deepseek")
            assertEquals("一句话摘要", out)
            assertEquals("off", seenThinking)
            assertEquals("deepseek", seenProfile)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun prewarmCacheReusedOnlyWhenFocusBlankAndRecentContextIsCurrent() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            container.settingsStore.setContextWindowTokens(128_000)
            container.settingsStore.setPrewarmSummaryEnabled(true)
            container.settingsStore.setDemoMode(true)
            withTimeout(5_000) { container.settingsStore.demoModeEnabled.first { it } }
            delay(500)

            suspend fun seedConversation(): Pair<String, String> {
                val id = container.repository.createConversation("mock")
                var parent: String? = null
                repeat(4) { turn ->
                    val u = MessageEntity(newId(), id, parent, MessageRoles.USER, "第 $turn 轮问题：最新线索$turn", createdAt = 1000L + turn * 10)
                    container.repository.appendMessage(u)
                    val a = MessageEntity(
                        newId(), id, u.id, MessageRoles.ASSISTANT, "第 $turn 轮回答", createdAt = 1005L + turn * 10,
                        usageJson = if (turn == 3) """{"prompt_tokens":100000,"completion_tokens":50}""" else null,
                    )
                    container.repository.appendMessage(a)
                    parent = a.id
                }
                val leaf = container.repository.getConversation(id)!!.currentLeafId!!
                return id to leaf
            }

            val summaryField = ChatViewModel::class.java.getDeclaredField("prewarmedSummary").apply { isAccessible = true }
            val doneKeyField = ChatViewModel::class.java.getDeclaredField("prewarmDoneKey").apply { isAccessible = true }

            suspend fun awaitPrewarm(vm: ChatViewModel) {
                withTimeout(15_000) {
                    while (summaryField.get(vm) == null || doneKeyField.get(vm) == null) {
                        delay(100)
                    }
                }
            }

            // 1) Blank focus reuses prewarmed summary and keeps fresh <recent-context>.
            val (id1, oldLeaf1) = seedConversation()
            val vm1 = ChatViewModel(container, id1, fresh = false)
            val collectJob1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm1.path.collect {} }
                launch { vm1.conversation.collect {} }
            }
            try {
                awaitPrewarm(vm1)
                summaryField.set(vm1, "PREWARM_SENTINEL_REUSED")
                vm1.compactContext(focus = "")
                withTimeout(15_000) {
                    while (vm1.compacting.value || container.repository.getConversation(id1)?.currentLeafId == oldLeaf1) {
                        if (vm1.localError.value != null) throw AssertionError("compact1 failed: ${vm1.localError.value}")
                        delay(100)
                    }
                }
                assertNull(vm1.localError.value)
                val newLeaf1 = container.repository.getConversation(id1)!!.currentLeafId
                assertNotEquals(oldLeaf1, newLeaf1)
                val path1 = reconstructPath(container.repository.getAllMessages(id1), newLeaf1)
                assertEquals(2, path1.size)
                assertTrue(path1[0].content.contains("PREWARM_SENTINEL_REUSED"))
                assertTrue(path1[0].content.contains("<recent-context>"))
                assertTrue(path1[0].content.contains("最新线索3"))
                assertEquals("deepseek", path1[0].provider)
            } finally {
                collectJob1.cancel()
                vm1.viewModelScope.cancel()
            }

            // 2) Non-blank focus must bypass the planted cache and compute a fresh summary.
            val (id2, oldLeaf2) = seedConversation()
            val vm2 = ChatViewModel(container, id2, fresh = false)
            val collectJob2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm2.path.collect {} }
                launch { vm2.conversation.collect {} }
            }
            try {
                awaitPrewarm(vm2)
                summaryField.set(vm2, "PREWARM_SENTINEL_SHOULD_NOT_APPEAR")
                vm2.compactContext(focus = "重点关注键长")
                withTimeout(15_000) {
                    while (vm2.compacting.value || container.repository.getConversation(id2)?.currentLeafId == oldLeaf2) {
                        if (vm2.localError.value != null) throw AssertionError("compact2 failed: ${vm2.localError.value}")
                        delay(100)
                    }
                }
                assertNull(vm2.localError.value)
                val path2 = reconstructPath(container.repository.getAllMessages(id2), container.repository.getConversation(id2)!!.currentLeafId)
                assertEquals(2, path2.size)
                assertFalse(path2[0].content.contains("PREWARM_SENTINEL_SHOULD_NOT_APPEAR"))
                assertTrue(path2[0].content.contains("## 1. 用户目标与约束"))
            } finally {
                collectJob2.cancel()
                vm2.viewModelScope.cancel()
            }
        } finally {
            db.close()
        }
    }
}
