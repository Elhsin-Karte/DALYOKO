package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExecutionPolicyInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings get() = com.example.dalyoko.data.SettingsStore(context)

    @After
    fun tearDown() = runBlocking {
        settings.setDemoMode(false)
        settings.setPermissionMode(AgentPermissionMode.CHAT)
        settings.setSubagentEnabled(false)
        settings.setToolEnabled("files_write", true)
        settings.setToolEnabled("files_list", true)
        settings.setToolEnabled("files_read", true)
        settings.setActiveWorkspace("default")
    }

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
            f(request)
    }

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) kotlinx.coroutines.yield()
        return result
    }

    @Test
    fun ordinaryChatWithLegacyModesExecutesZeroToolsAndInjectsNoWorkspacePrompt() = runBlocking {
        val agentsFile = java.io.File(WorkspaceFiles.appWorkspace().root, "AGENTS.md")
        val hadAgents = agentsFile.exists()
        val oldAgents = if (hadAgents) agentsFile.readBytes() else null
        agentsFile.writeText("CHAT_POLICY_MARKER_MUST_NOT_LEAK")
        val savedMode = settings.permissionModeSnapshot().first
        try {
            for (legacy in listOf(AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT, AgentPermissionMode.PLAN, AgentPermissionMode.CHAT)) {
                val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                try {
                    settings.setPermissionMode(legacy)
                    val container = AppContainer(context, db)
                    container.recovered.await()
                    val path = "chat-policy-${newId().take(8)}.txt"
                    val target = resolveWorkspaceFile(path)
                    target.delete()
                    val calls = AtomicInteger(0)
                    var sawTools = false
                    var sawSystem = false
                    val provider = fakeProvider { req ->
                        sawTools = sawTools || req.tools.isNotEmpty()
                        sawSystem = sawSystem || req.messages.any { it.role == AgentRole.SYSTEM }
                        if (calls.incrementAndGet() == 1) {
                            ModelResponse("", toolCalls = listOf(ToolCall("w_$legacy", "files_write", """{"path":"$path","content":"bad"}""")))
                        } else ModelResponse("聊天回复")
                    }
                    val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { listOf(FileWriteTool()) })
                    val id = newId()
                    assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "普通聊天", emptyList(), "mock", "auto", false, permissionMode = legacy)))
                    assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
                    assertEquals(2, calls.get())
                    assertFalse("普通聊天不得下发工具 ($legacy)", sawTools)
                    assertFalse("普通聊天不得注入系统提示 ($legacy)", sawSystem)
                    assertFalse(target.exists())
                    val toolRows = db.messageDao().getByConversation(id).filter { it.role == MessageRoles.TOOL }
                    assertEquals(1, toolRows.size)
                    assertTrue(toolRows.single().content.startsWith("ERROR:"))
                    assertTrue(coordinator.pendingApprovals.value.isEmpty())
                } finally {
                    scope.cancel()
                    db.close()
                }
            }
        } finally {
            settings.setPermissionMode(savedMode)
            if (hadAgents && oldAgents != null) agentsFile.writeBytes(oldAgents) else agentsFile.delete()
        }
    }

    @Test
    fun subagentDefaultOffAndParentDisabledReadToolsNeverFallBack() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            settings.setPermissionMode(AgentPermissionMode.ASK)
            settings.setSubagentEnabled(false)

            val parentCalls = AtomicInteger(0)
            var childToolSpecs: List<String>? = null
            var childExecutions = 0
            val provider = fakeProvider { req ->
                val isChild = req.messages.any { it.role == AgentRole.SYSTEM && it.content.startsWith(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER) }
                if (isChild) {
                    if (req.messages.last().role == AgentRole.TOOL) {
                        childExecutions++
                    }
                    childToolSpecs = req.tools.map { it.name }
                    if (req.tools.isNotEmpty()) {
                        ModelResponse("", toolCalls = listOf(ToolCall("child_ls", "files_list", """{"path":"."}""")))
                    } else {
                        ModelResponse("子代理无可用读工具")
                    }
                } else if (parentCalls.incrementAndGet() == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("p_task", "task", """{"description":"探查","prompt":"列目录"}""")))
                } else ModelResponse("父任务结束")
            }

            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileListTool(), FileReadTool()) },
            )
            val id1 = newId()
            assertTrue(coordinator.start(planTurn(id1, null, emptyList(), emptyList(), "子代理默认关闭", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            assertEquals("COMPLETED", coordinator.awaitDone(id1).outcome)
            assertEquals("子代理默认关闭时 task 不应下发", 2, parentCalls.get())
            assertEquals("默认关闭时不得启动子代理模型调用", null, childToolSpecs)
            assertTrue(coordinator.pendingApprovals.value.isEmpty())

            settings.setSubagentEnabled(true)
            settings.setToolEnabled("files_list", false)
            settings.setToolEnabled("files_read", false)
            parentCalls.set(0)
            childToolSpecs = null
            val id2 = newId()
            assertTrue(coordinator.start(planTurn(id2, null, emptyList(), emptyList(), "交集为空的子代理", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.AUTO_EDIT)))
            assertEquals("COMPLETED", coordinator.awaitDone(id2).outcome)
            assertEquals(emptyList<String>(), childToolSpecs)
            assertEquals("子代理不得执行任何被父任务禁用的文件工具", 0, childExecutions)
        } finally {
            settings.setSubagentEnabled(false)
            settings.setToolEnabled("files_list", true)
            settings.setToolEnabled("files_read", true)
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun pendingApprovalInvalidatedByModeSwitchToolRevokeOrWorkspaceChange() = runBlocking {
        for (cause in listOf("MODE", "TOOL", "WORKSPACE")) {
            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val path = "stale-policy-${cause}-${newId().take(6)}.txt"
            val target = resolveWorkspaceFile(path)
            target.delete()
            try {
                settings.setPermissionMode(AgentPermissionMode.ASK)
                settings.setToolEnabled("files_write", true)
                settings.setActiveWorkspace("default")
                val container = AppContainer(context, db)
                container.recovered.await()

                val executions = AtomicInteger(0)
                val writeTool = FileWriteTool()
                val countedWrite = object : Tool {
                    override val spec = writeTool.spec
                    override suspend fun execute(argumentsJson: String): String {
                        executions.incrementAndGet()
                        return writeTool.execute(argumentsJson)
                    }
                }
                val calls = AtomicInteger(0)
                val provider = fakeProvider { req ->
                    if (calls.incrementAndGet() == 1) {
                        ModelResponse("", toolCalls = listOf(ToolCall("call_stale_$cause", "files_write", """{"path":"$path","content":"must-not-write"}""")))
                    } else {
                        assertTrue(req.messages.last().content.startsWith("ERROR:"))
                        ModelResponse("已跳过过期审批")
                    }
                }
                val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { listOf(countedWrite) })
                val id = newId()
                assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "写文件", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
                val prompt = withTimeout(10_000) { coordinator.pendingApprovals.first { list -> list.any { it.conversationId == id } }.first { it.conversationId == id } }

                when (cause) {
                    "MODE" -> settings.setPermissionMode(AgentPermissionMode.CHAT)
                    "TOOL" -> settings.setToolEnabled("files_write", false)
                    "WORKSPACE" -> settings.setActiveWorkspace("other-ws-${newId().take(6)}")
                }
                coordinator.resolveApproval(prompt.id, ApprovalDecision.ALLOW_ONCE)
                val done = coordinator.awaitDone(id)
                assertEquals(RunStatuses.COMPLETED, done.outcome)
                assertEquals("场景 $cause：旧审批放行后工具实际执行次数必须为 0", 0, executions.get())
                assertFalse("场景 $cause：文件不得被写入", target.exists())
                val auditRows = db.approvalDao().observeByConversation(id).first()
                assertTrue("场景 $cause：必须记录 STALE_APPROVAL 审计，实际 $auditRows", auditRows.any { it.decision == "STALE_APPROVAL" })
            } finally {
                target.delete()
                settings.setToolEnabled("files_write", true)
                settings.setActiveWorkspace("default")
                settings.setPermissionMode(AgentPermissionMode.CHAT)
                scope.cancel()
                db.close()
            }
        }
    }
}
