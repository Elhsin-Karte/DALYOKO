package com.example.dalyoko.harness

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.AskUserQuestionDialog
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AskUserQuestionInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        runBlocking { context.settingsForTest().setPermissionMode(AgentPermissionMode.ASK) }
    }

    private suspend fun android.content.Context.settingsForTest() =
        com.example.dalyoko.data.SettingsStore(this)

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = f(request)
    }

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) kotlinx.coroutines.yield()
        return result
    }

    private val sampleArgs = """
        {"questions":[
          {"question":"选哪个方案？","header":"方案","multiSelect":false,"options":[{"label":"方案A"},{"label":"方案B"}]},
          {"question":"需要哪些功能？","multiSelect":true,"options":[{"label":"功能1"},{"label":"功能2"},{"label":"功能3"}]}
        ]}
    """.trimIndent()

    @Test
    fun askToolPromptsInPlanAndTaskModesAndDeliversAnswers() = runBlocking {
        for (mode in listOf(AgentPermissionMode.PLAN, AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT)) {
            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val container = AppContainer(context, db)
                container.recovered.await()
                val count = AtomicInteger(0)
                var toolResultSeen = ""
                val provider = fakeProvider { req ->
                    if (count.incrementAndGet() == 1) {
                        ModelResponse("", toolCalls = listOf(ToolCall("call_q", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                    } else {
                        toolResultSeen = req.messages.last { it.role == AgentRole.TOOL }.content
                        ModelResponse("已根据回答继续")
                    }
                }
                val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { emptyList() })
                val id = newId()
                assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "测试提问", emptyList(), "mock", "auto", true, permissionMode = mode)))
                val approval = withTimeout(5_000) { coordinator.pendingApprovals.first { it.isNotEmpty() }.first() }
                assertEquals(AskUserQuestionTool.TOOL_NAME, approval.call.name)
                val answers = AskQuestionCodec.buildResultJson(
                    listOf(AskAnswer("选哪个方案？", listOf("方案B"), "因为快"), AskAnswer("需要哪些功能？", listOf("功能1", "功能3"), "")),
                )
                coordinator.resolveQuestionAnswers(approval.id, answers)
                assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
                val parsed = Json.parseToJsonElement(toolResultSeen).jsonObject["answers"]!!.jsonArray
                assertEquals("方案B", parsed[0].jsonObject["selected"]!!.jsonArray[0].jsonPrimitive.content)
                val rows = db.messageDao().getByConversation(id)
                val toolRows = rows.filter { it.role == MessageRoles.TOOL }
                assertEquals(1, toolRows.size)
                assertEquals("call_q", toolRows.first().toolCallId)
            } finally {
                scope.cancel()
                db.close()
            }
        }
    }

    @Test
    fun nonTaskAskHidesAskToolAndDenyPathPairsToolResult() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            var advertised = emptySet<String>()
            val calls = AtomicInteger(0)
            val provider = fakeProvider { req ->
                advertised = req.tools.map { it.name }.toSet()
                if (calls.incrementAndGet() == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("c1", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                } else ModelResponse("结束")
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "普通聊天", emptyList(), "mock", "auto", false, permissionMode = AgentPermissionMode.ASK)))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertFalse(AskUserQuestionTool.TOOL_NAME in advertised)
            assertTrue(coordinator.pendingApprovals.value.isEmpty())
            val toolRows = db.messageDao().getByConversation(id).filter { it.role == MessageRoles.TOOL }
            assertEquals(1, toolRows.size)
            assertTrue(toolRows.first().content.startsWith("ERROR:"))
        } finally {
            scope.cancel()
            db.close()
        }

        val db2 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container2 = AppContainer(context, db2)
            container2.recovered.await()
            val calls = AtomicInteger(0)
            val provider2 = fakeProvider { _ ->
                if (calls.incrementAndGet() == 1) ModelResponse("", toolCalls = listOf(ToolCall("c2", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                else ModelResponse("已跳过")
            }
            val coordinator2 = TaskCoordinator(container2, scope2, { _, _ -> provider2 }, { "fake" }, { emptyList() })
            val id2 = newId()
            assertTrue(coordinator2.start(planTurn(id2, null, emptyList(), emptyList(), "任务聊天", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val prompt = withTimeout(5_000) { coordinator2.pendingApprovals.first { it.isNotEmpty() }.first() }
            coordinator2.resolveApproval(prompt.id, ApprovalDecision.DENY)
            assertEquals("COMPLETED", coordinator2.awaitDone(id2).outcome)
            val toolRows = db2.messageDao().getByConversation(id2).filter { it.role == MessageRoles.TOOL }
            assertEquals(1, toolRows.size)
            assertTrue(toolRows[0].content.startsWith("ERROR:"))
        } finally {
            scope2.cancel()
            db2.close()
        }
    }

    @Test
    fun askDialogEnablesSubmitAfterSelectionAndCustomText() {
        val questions = AskQuestionCodec.parse(sampleArgs)
        var submitted: String? = null
        var denied = false
        composeRule.setContent {
            AskUserQuestionDialog(
                questions = questions,
                onSubmit = { submitted = it },
                onDeny = { denied = true },
                dismiss = {},
            )
        }
        composeRule.onNodeWithText("提交回答").assertIsNotEnabled()
        composeRule.onNodeWithText("方案B").performClick()
        composeRule.onNodeWithText("提交回答").assertIsNotEnabled()
        composeRule.onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0].performTextInput("选B的理由")
        composeRule.onNodeWithText("功能2").performScrollTo().performClick()
        composeRule.onNodeWithText("提交回答").performScrollTo().assertIsEnabled().performClick()
        assertTrue(submitted != null)
        assertFalse(denied)
        val arr = Json.parseToJsonElement(submitted!!).jsonObject["answers"]!!.jsonArray
        assertEquals("方案B", arr[0].jsonObject["selected"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("选B的理由", arr[0].jsonObject["custom"]?.jsonPrimitive?.content)
    }

    @Test
    fun askDialogDenyButtonInvokesDenyAndDismiss() {
        val questions = AskQuestionCodec.parse(sampleArgs)
        var deniedCount = 0
        var dismissCount = 0
        composeRule.setContent {
            AskUserQuestionDialog(
                questions = questions,
                onSubmit = {},
                onDeny = { deniedCount++ },
                dismiss = { dismissCount++ },
            )
        }
        composeRule.onNodeWithText("拒绝并跳过").performScrollTo().performClick()
        assertEquals(1, deniedCount)
        assertEquals(1, dismissCount)
    }

    @Test
    fun denyingQuestionBlocksRepeatPopupsInSameRunAndCompletesQuickly() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            val seenToolResults = mutableListOf<List<String>>()
            val provider = fakeProvider { req ->
                val n = calls.incrementAndGet()
                if (n == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("call_q1", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                } else if (n == 2) {
                    seenToolResults += listOf(req.messages.last { it.role == AgentRole.TOOL }.content)
                    ModelResponse("", toolCalls = listOf(ToolCall("call_q2", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                } else {
                    seenToolResults += req.messages.filter { it.role == AgentRole.TOOL }.takeLast(2).map { it.content }
                    ModelResponse("好的，不再提问，直接给出默认结论。")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })
            val id = newId()
            val seenPromptIds = java.util.Collections.synchronizedList(mutableListOf<String>())
            val collector = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                coordinator.pendingApprovals.collect { list ->
                    list.forEach { p -> if (p.id !in seenPromptIds) seenPromptIds += p.id }
                }
            }
            try {
                assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "提问演示", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
                val first = withTimeout(5_000) { coordinator.pendingApprovals.first { it.isNotEmpty() }.first() }
                assertEquals("call_q1", first.call.id)
                val t0 = System.currentTimeMillis()
                coordinator.resolveApproval(first.id, ApprovalDecision.DENY)
                assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
                val elapsed = System.currentTimeMillis() - t0
                assertTrue("deny should finish promptly, took ${elapsed}ms", elapsed < 5_000L)
                assertEquals("only one prompt must ever be shown after user denies", 1, seenPromptIds.size)
                assertEquals(3, calls.get())
                val firstResult = seenToolResults.first().single()
                assertTrue(firstResult.startsWith("ERROR:"))
                assertTrue(firstResult.contains("Do NOT call ask_user_question again"))
                assertEquals(2, seenToolResults.last().size)
                assertFalse(coordinator.busy(id))
                assertTrue(coordinator.pendingApprovals.value.isEmpty())
                assertTrue(coordinator.deferredApprovalIds.value.isEmpty())
                val toolRows = db.messageDao().getByConversation(id).filter { it.role == MessageRoles.TOOL }
                assertEquals(setOf("call_q1", "call_q2"), toolRows.map { it.toolCallId }.toSet())
                val steps = withTimeout(3_000) { db.agentRunDao().observeSteps(first.runId).first() }
                assertTrue(steps.any { it.detail.contains("本轮不再重复弹卡") || it.title.contains("本轮不再重复弹卡") })
            } finally {
                collector.cancel()
            }
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun deferredQuestionCanBeReopenedDeniedOrStoppedWithoutStuckBusy() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val provider = fakeProvider { req ->
                if (req.messages.none { it.role == AgentRole.TOOL }) {
                    ModelResponse("", toolCalls = listOf(ToolCall("c_defer_${newId().take(6)}", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                } else {
                    ModelResponse("已收到跳过，直接结束。")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })

            val id1 = newId()
            assertTrue(coordinator.start(planTurn(id1, null, emptyList(), emptyList(), "提问1", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val p1 = withTimeout(5_000) { coordinator.pendingApprovals.first { it.isNotEmpty() }.first() }
            coordinator.deferApproval(p1.id)
            assertTrue(p1.id in coordinator.deferredApprovalIds.value)
            assertTrue(coordinator.pendingApprovals.value.any { it.id == p1.id })
            assertTrue(coordinator.busy(id1))
            coordinator.reopenApproval(p1.id)
            assertFalse(p1.id in coordinator.deferredApprovalIds.value)
            coordinator.deferApproval(p1.id)
            coordinator.resolveApproval(p1.id, ApprovalDecision.DENY)
            assertFalse(p1.id in coordinator.deferredApprovalIds.value)
            assertEquals("COMPLETED", coordinator.awaitDone(id1).outcome)
            withTimeout(5_000) { coordinator.pendingApprovals.first { it.isEmpty() } }
            assertTrue(coordinator.deferredApprovalIds.value.isEmpty())

            val id2 = newId()
            assertTrue(coordinator.start(planTurn(id2, null, emptyList(), emptyList(), "提问2", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val p2 = withTimeout(5_000) { coordinator.pendingApprovals.first { list -> list.any { it.runId != p1.runId } }.first { it.runId != p1.runId } }
            coordinator.deferApproval(p2.id)
            assertTrue(p2.id in coordinator.deferredApprovalIds.value)
            val t0 = System.currentTimeMillis()
            coordinator.stop(id2)
            withTimeout(5_000) { coordinator.tasks.first { it[id2]?.running == false } }
            withTimeout(5_000) { coordinator.pendingApprovals.first { list -> list.none { it.id == p2.id } } }
            assertTrue("stop must cancel promptly", System.currentTimeMillis() - t0 < 5_000L)
            assertFalse(coordinator.busy(id2))
            assertFalse(p2.id in coordinator.deferredApprovalIds.value)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun steerWhileQuestionWaitingSkipsCardAndInjectsUserTextBeforeNextModelCall() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            val seenUserSteer = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val provider = fakeProvider { req ->
                if (calls.incrementAndGet() == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("call_sq", AskUserQuestionTool.TOOL_NAME, sampleArgs)))
                } else {
                    seenUserSteer.set(req.messages.lastOrNull { it.role == AgentRole.USER && it.content.contains("直接帮我写结论") }?.content)
                    val toolResult = req.messages.first { it.role == AgentRole.TOOL && it.toolCallId == "call_sq" }.content
                    assertTrue(toolResult.startsWith("ERROR:"))
                    ModelResponse("好的，按你的要求直接给结论。")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { ToolCatalog.tools })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "提问演示", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            val prompt = withTimeout(5_000) { coordinator.pendingApprovals.first { it.isNotEmpty() }.first() }
            assertTrue(coordinator.hasPendingApproval(id))
            assertTrue(coordinator.steer(id, "别问了，直接帮我写结论：选方案B"))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertEquals("别问了，直接帮我写结论：选方案B", seenUserSteer.get())
            assertFalse(coordinator.hasPendingApproval(id))
            assertTrue(coordinator.pendingApprovals.value.isEmpty())
            assertTrue(coordinator.deferredApprovalIds.value.isEmpty())
            val rows = db.messageDao().getByConversation(id)
            val toolIdx = rows.indexOfFirst { it.role == MessageRoles.TOOL && it.toolCallId == "call_sq" }
            val steerIdx = rows.indexOfFirst { it.role == MessageRoles.USER && it.content.contains("别问了，直接帮我写结论") }
            assertTrue(toolIdx >= 0 && steerIdx > toolIdx)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun steerWhileWriteApprovalWaitingDeniesWriteWithoutExecutingFile() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rel = "steer-deny-never-${newId().take(8)}.txt"
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            val provider = fakeProvider { req ->
                if (calls.incrementAndGet() == 1) {
                    ModelResponse("", toolCalls = listOf(ToolCall("w1", "files_write", """{"path":"$rel","content":"SHOULD_NEVER_BE_WRITTEN"}""")))
                } else {
                    assertTrue(req.messages.first { it.role == AgentRole.TOOL }.content.startsWith("ERROR:"))
                    ModelResponse("好的，不写入文件，改为口头说明。")
                }
            }
            val coordinator = TaskCoordinator(container, scope, { _, _ -> provider }, { "fake" }, { listOf(FileWriteTool()) })
            val id = newId()
            assertTrue(coordinator.start(planTurn(id, null, emptyList(), emptyList(), "写文件测试", emptyList(), "mock", "auto", true, permissionMode = AgentPermissionMode.ASK)))
            withTimeout(5_000) { coordinator.pendingApprovals.first { it.isNotEmpty() } }
            assertTrue(coordinator.steer(id, "别写文件了，口头说明就行"))
            assertEquals("COMPLETED", coordinator.awaitDone(id).outcome)
            assertEquals(null, WorkspaceFiles.appWorkspace().readBytesIfExists(rel))
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
            db.close()
            runCatching { WorkspaceFiles.appWorkspace().deleteFile(rel) }
        }
    }
}
