package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.reconstructPath
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentClosedLoopInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fakeProvider(f: suspend (ModelRequest, suspend (ModelStreamDelta) -> Unit) -> ModelResponse) =
        object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse = f(request, onDelta)
        }

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) yield()
        return result
    }

    @Test
    fun steerMidTurnPersistsUserMessageInRoomChainAndCompletes() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val firstSampleStarted = CompletableDeferred<Unit>()
            val secondRequestMessages = mutableListOf<AgentMessage>()
            val calls = AtomicInteger(0)
            val provider = fakeProvider { req, onDelta ->
                if (calls.incrementAndGet() == 1) {
                    onDelta(ModelStreamDelta(content = "部分草稿内容"))
                    firstSampleStarted.complete(Unit)
                    awaitCancellation()
                }
                secondRequestMessages.addAll(req.messages)
                ModelResponse("已按插话调整方向后的最终答复")
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(TodoWriteTool()) },
            )
            val id = newId()
            val plan = planTurn(
                id, null, emptyList(), emptyList(), "先写初稿", emptyList(), "mock", "auto", false,
            )
            assertTrue(coordinator.start(plan))
            withTimeout(5_000) { firstSampleStarted.await() }
            // 等待流式草稿首次落库，验证插话会将其保留为独立 COMPLETED 节点而非丢弃
            withTimeout(5_000) {
                while (db.messageDao().getByConversation(id).none { it.content.contains("部分草稿") }) delay(50)
            }

            assertTrue("回合进行中 steer 应返回 true", coordinator.steer(id, "换方向：只给三点结论"))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)

            val rows = db.messageDao().getByConversation(id)
            val partialRow = rows.firstOrNull { it.role == MessageRoles.ASSISTANT && it.content.contains("部分草稿") }
            assertNotNull("插话前的部分输出必须落库保留", partialRow)
            assertEquals("COMPLETED", partialRow!!.status)

            val steerRow = rows.firstOrNull { it.role == MessageRoles.USER && it.content == "换方向：只给三点结论" }
            assertNotNull("插话必须以 USER 消息持久化", steerRow)
            val finalRow = rows.lastOrNull { it.role == MessageRoles.ASSISTANT && it.content.contains("已按插话调整") }
            assertNotNull(finalRow)
            assertEquals(steerRow!!.id, finalRow!!.parentId)

            val all = db.messageDao().getByConversation(id)
            val leaf = container.repository.getConversation(id)?.currentLeafId
            val chain = reconstructPath(all, leaf)
            assertTrue(chain.any { it.id == steerRow.id })
            assertTrue(secondRequestMessages.any { it.role == AgentRole.USER && it.content == "换方向：只给三点结论" })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun stopDuringToolExecutionWritesCancelledToolResultsAndAllowsFollowUp() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val hangStarted = CompletableDeferred<Unit>()
            val slowTool = object : Tool {
                override val spec = ToolSpec("hang_tool", "hang", "{}", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String): String {
                    hangStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            val fastTool = object : Tool {
                override val spec = ToolSpec("fast_tool", "fast", "{}", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String) = "fast-done"
            }
            val provider = fakeProvider { _, _ ->
                ModelResponse(
                    "",
                    listOf(
                        ToolCall("c1", "fast_tool", "{}"),
                        ToolCall("c2", "hang_tool", "{}"),
                        ToolCall("c3", "fast_tool", "{}"),
                    ),
                )
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(slowTool, fastTool) },
            )
            val id = newId()
            val plan = planTurn(id, null, emptyList(), emptyList(), "调用三个工具", emptyList(), "mock", "auto", true)
            assertTrue(coordinator.start(plan))
            withTimeout(5_000) { hangStarted.await() }
            coordinator.stop(id)
            assertEquals("CANCELLED", coordinator.awaitDone(id).outcome)

            val rows = db.messageDao().getByConversation(id)
            val toolRows = rows.filter { it.role == MessageRoles.TOOL }
            assertEquals(3, toolRows.size)
            assertEquals("fast-done", toolRows.first { it.toolCallId == "c1" }.content)
            assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolRows.first { it.toolCallId == "c2" }.content)
            assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolRows.first { it.toolCallId == "c3" }.content)

            val conv = container.repository.getConversation(id)
            val followUp = planTurn(id, conv, rows, emptyList(), "基于刚才的结果换个方式继续", emptyList(), "mock", "auto", true)
            assertEquals(MessageRoles.USER, followUp.user.role)
            assertEquals(3, followUp.path.count { it.role == MessageRoles.TOOL })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun exitPlanModeApproveSwitchesToAutoEditAndExecutesEdit() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relPath = "plan-exit-${newId().take(8)}.txt"
        val output = resolveWorkspaceFile(relPath)
        val settings = AppContainer(context, db).settingsStore
        try {
            containerSetup(settings)
            val container = AppContainer(context, db)
            container.recovered.await()
            val target = resolveWorkspaceFile(relPath)
            target.parentFile?.mkdirs()
            target.writeText("alpha\nold value\nomega\n")

            var calls = 0
            val provider = fakeProvider { req, _ ->
                calls++
                when (calls) {
                    1 -> {
                        assertTrue("PLAN 模式必须下发 exit_plan_mode", req.tools.any { it.name == ExitPlanModeTool.TOOL_NAME })
                        assertFalse("PLAN 模式不得下发 files_edit", req.tools.any { it.name == FileEditTool.TOOL_NAME })
                        ModelResponse(
                            "计划已就绪",
                            listOf(ToolCall("p1", ExitPlanModeTool.TOOL_NAME, """{"plan":"1. 修改 $relPath 的 old value 为 new value"}""")),
                        )
                    }
                    2 -> {
                        assertTrue("批准后下一轮应立即下发 files_edit", req.tools.any { it.name == FileEditTool.TOOL_NAME })
                        assertFalse("批准后不再下发 exit_plan_mode", req.tools.any { it.name == ExitPlanModeTool.TOOL_NAME })
                        assertTrue(req.messages.any { it.role == AgentRole.TOOL && it.content.contains("用户已批准") })
                        ModelResponse(
                            "",
                            listOf(ToolCall("e1", FileEditTool.TOOL_NAME, """{"path":"$relPath","oldText":"old value","newText":"new value"}""")),
                        )
                    }
                    else -> {
                        assertTrue(req.messages.last().content.contains("<<<DALYOKO_DIFF"))
                        ModelResponse("已按计划完成局部修改")
                    }
                }
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileEditTool(), ExitPlanModeTool()) },
            )
            val id = newId()
            val plan = planTurn(
                id, null, emptyList(), emptyList(), "帮我改文件", emptyList(), "mock", "auto", true,
                permissionMode = AgentPermissionMode.PLAN,
            )
            assertTrue(coordinator.start(plan))

            val approval = withTimeout(10_000) {
                coordinator.pendingApprovals.first { list -> list.any { it.exitPlanContent != null } }.first { it.exitPlanContent != null }
            }
            assertEquals(approval.permissionRevision, settings.permissionModeSnapshot().second)
            assertTrue(coordinator.pendingApprovals.value.any { it.id == approval.id })

            coordinator.resolveApproval(approval.id, ApprovalDecision.PLAN_APPROVE_AUTO_EDIT)
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertEquals(3, calls)
            assertEquals("alpha\nnew value\nomega\n", target.readText())
            assertEquals(AgentPermissionMode.AUTO_EDIT, settings.permissionModeSnapshot().first)
            assertEquals(AgentPermissionMode.AUTO_EDIT, container.settingsStore.permissionMode.first())

            val approvals = container.repository.observeApprovals(id).first()
            assertTrue(approvals.any { it.decision == ApprovalDecision.PLAN_APPROVE_AUTO_EDIT.name })
            assertTrue("AUTO_EDIT 模式下 files_edit 应自动放行并记录审计", approvals.any { it.decision == "AUTO_ALLOW" && it.toolName == FileEditTool.TOOL_NAME })
        } finally {
            if (output.exists()) output.delete()
            settings.setPermissionMode(AgentPermissionMode.ASK)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun exitPlanModeRejectsStaleApprovalWhenUserSwitchesMode() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relPath = "stale-plan-${newId().take(8)}.txt"
        val output = resolveWorkspaceFile(relPath)
        val settings = AppContainer(context, db).settingsStore
        try {
            containerSetup(settings)
            val container = AppContainer(context, db)
            container.recovered.await()
            output.writeText("untouched")

            var calls = 0
            val provider = fakeProvider { req, _ ->
                calls++
                when (calls) {
                    1 -> ModelResponse(
                        "",
                        listOf(ToolCall("p1", ExitPlanModeTool.TOOL_NAME, """{"plan":"改文件"}""")),
                    )
                    else -> {
                        assertTrue(req.messages.last().content.startsWith("ERROR: Tool call denied"))
                        ModelResponse("计划批准已过期，保持现状")
                    }
                }
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileWriteTool(), ExitPlanModeTool()) },
            )
            val id = newId()
            val plan = planTurn(
                id, null, emptyList(), emptyList(), "规划", emptyList(), "mock", "auto", true,
                permissionMode = AgentPermissionMode.PLAN,
            )
            assertTrue(coordinator.start(plan))

            val approval = withTimeout(10_000) {
                coordinator.pendingApprovals.first { list -> list.any { it.exitPlanContent != null } }.first { it.exitPlanContent != null }
            }
            // 挂起审批期间用户在设置中手动切换权限模式 -> revision 改变
            settings.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            assertTrue(settings.permissionModeSnapshot().second != approval.permissionRevision)

            coordinator.resolveApproval(approval.id, ApprovalDecision.PLAN_APPROVE_AUTO_EDIT)
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertEquals("untouched", output.readText())
            val approvals = container.repository.observeApprovals(id).first()
            assertTrue(approvals.any { it.decision == "STALE_PLAN_APPROVAL" && it.scope.startsWith("REVISION:") })
        } finally {
            if (output.exists()) output.delete()
            settings.setPermissionMode(AgentPermissionMode.ASK)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun demoProviderPlanApprovalFlowEditsWorkspaceFileEndToEnd() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val output = WorkspaceFiles.demoWorkspace().resolve(DemoChatModelProvider.DEMO_EDIT_FILE)
        try {
            containerSetup(settings)
            settings.setDemoMode(true)
            withTimeout(5_000) {
                while (!container.isDemoModeActive()) kotlinx.coroutines.delay(30)
            }
            container.recovered.await()
            val coordinator = TaskCoordinator(
                container, scope,
                { _, _ -> DemoChatModelProvider(chunkDelayMillis = 0L) },
                { "fake" },
                { listOf(TodoWriteTool(), FileEditTool(), ExitPlanModeTool()) },
            )
            val id = newId()
            val plan = planTurn(
                id, null, emptyList(), emptyList(), "规划并修改演示笔记", emptyList(), "mock", "auto", true,
                permissionMode = AgentPermissionMode.PLAN,
            )
            assertTrue(coordinator.start(plan))
            val approval = withTimeout(10_000) {
                coordinator.pendingApprovals.first { list -> list.any { it.exitPlanContent != null } }.first { it.exitPlanContent != null }
            }
            coordinator.resolveApproval(approval.id, ApprovalDecision.PLAN_APPROVE_AUTO_EDIT)
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            val toolDump = db.messageDao().getByConversation(id)
                .filter { it.role == MessageRoles.TOOL }
                .joinToString("\n") { it.toolCallId + ": " + it.content.take(200) }
            assertTrue("missing demo output; tool results:\n$toolDump", output.exists() && output.readText().contains("状态：已按批准计划更新"))
            assertEquals(AgentPermissionMode.AUTO_EDIT, settings.permissionModeSnapshot().first)
        } finally {
            settings.setDemoMode(false)
            settings.setPermissionMode(AgentPermissionMode.ASK)
            if (output.exists()) output.delete()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    private suspend fun containerSetup(settings: com.example.dalyoko.data.SettingsStore) {
        settings.setPermissionMode(AgentPermissionMode.PLAN)
        assertEquals(AgentPermissionMode.PLAN, settings.permissionMode.first())
    }
}
