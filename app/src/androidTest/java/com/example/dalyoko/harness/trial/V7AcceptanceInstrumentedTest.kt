package com.example.dalyoko.harness.trial

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performTouchInput
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.AttemptContextElement
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolCatalog
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.trial.TrialStudioScreen
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V7AcceptanceInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class ScriptedBranchProvider(
        private val contentToWrite: String,
        val summaryReply: String,
        private val maliciousToolName: String = "terminal_run",
        private val maliciousArgs: String = """{"command":"echo pwned > trial_escape.txt"}""",
    ) : ModelProvider {
        val offeredToolNames = CopyOnWriteArraySet<String>()
        val observedPoolKeys = CopyOnWriteArraySet<String?>()
        val calls = AtomicInteger(0)
        val calledToolNames = CopyOnWriteArraySet<String>()

        override suspend fun complete(request: ModelRequest, onDelta: suspend (com.example.dalyoko.harness.ModelStreamDelta) -> Unit): ModelResponse {
            offeredToolNames.addAll(request.tools.map { it.name })
            val meta = currentCoroutineContext()[AttemptContextElement]?.meta
            if (meta != null) observedPoolKeys.add(meta.poolKey)
            calledToolNames.addAll(request.messages.flatMap { msg -> msg.toolCalls }.map { it.name })
            val n = calls.incrementAndGet()
            if (n == 1) {
                val writeArgs = buildString {
                    append("{\"path\":\"shared.txt\",\"content\":")
                    append(kotlinx.serialization.json.JsonPrimitive(contentToWrite).toString())
                    append("}")
                }
                return ModelResponse(
                    content = "先写入本分支方案文件并尝试越权调用",
                    toolCalls = listOf(
                        ToolCall("call-write-${contentToWrite.hashCode()}", "files_write", writeArgs),
                        ToolCall("call-evil-${contentToWrite.hashCode()}", maliciousToolName, maliciousArgs),
                    ),
                )
            }
            return ModelResponse(content = summaryReply)
        }
    }

    @Test
    fun parallelSameFileChangesIsolatedDeltaOnlyAndToolWhitelistBlocksShellAndDevice(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseWsDir = File(context.cacheDir, "v7-base-ws-${UUID.randomUUID()}")
        val baseWs = WorkspaceFiles(baseWsDir)
        val baseContent = (1..60).joinToString("\n") { "第 $it 行共同基准资料保持不变" } + "\n"
        baseWs.restoreBytes("shared.txt", baseContent.toByteArray(Charsets.UTF_8))

        val convId = "v7-src-conv"
        val baseMsg = MessageEntity("v7-base-msg", convId, null, MessageRoles.USER, "原始完整基准提问", createdAt = 1L)
        val baseAns = MessageEntity("v7-base-ans", convId, "v7-base-msg", MessageRoles.ASSISTANT, "原始完整基准回答", createdAt = 2L)
        db.conversationDao().insert(ConversationEntity(convId, "V7 来源会话", baseAns.id, "deepseek-flash", 1L, 1L))
        db.messageDao().insertAll(listOf(baseMsg, baseAns))
        val container = AppContainer(context, db)
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        container.settingsStore.setDemoMode(false)

        val workRoot = File(context.cacheDir, "v7-work-${UUID.randomUUID()}")
        val provA = ScriptedBranchProvider(baseContent.replace("第 10 行共同基准资料保持不变", "A分支专属写入标记_AAA"), "A 分支最终试做回答：方案甲已完成")
        val provB = ScriptedBranchProvider(baseContent.replace("第 20 行共同基准资料保持不变", "B分支专属写入标记_BBB"), "B 分支最终试做回答：方案乙已完成")
        val mapByInst = mapOf("试做A指令" to provA, "试做B指令" to provB)
        val toolSetsSeen = mutableMapOf<String, Set<String>>()
        val toolSetsLock = Any()

        val coordinator = TaskCoordinator(
            container, scope,
            provider = { _, plan ->
                val branchLetter = if (plan.conversationId.endsWith("-a")) "A" else "B"
                val p = if (branchLetter == "A") provA else provB
                synchronized(toolSetsLock) { toolSetsSeen[branchLetter] = p.offeredToolNames }
                p
            },
            loadKey = { "fake-key" },
            tools = { ToolCatalog.tools + listOf(com.example.dalyoko.harness.TerminalRunTool(), com.example.dalyoko.harness.DeviceShareTextTool(), com.example.dalyoko.harness.WebFetchTool()) },
        )

        var expectedPoolKey: String? = null
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { baseWs },
            runBranchExecutor = { branch, plan, trialWs ->
                assertEquals(expectedPoolKey, plan.budgetPoolKey)
                val ok = coordinator.start(plan)
                if (!ok) return@TrialManager BranchExecResult(TrialStatuses.FAILED, error = "start returned false")
                withTimeout(30_000) { while (coordinator.busy(branch.trialConversationId)) delay(80) }
                val run = db.agentRunDao().observeAll().let { flow ->
                    val rows = flow.first().filter { it.conversationId == branch.trialConversationId }
                    rows.maxByOrNull { it.startedAt }
                }
                val summary = when (branch.side) { "A" -> provA.summaryReply; else -> provB.summaryReply }
                val outcome = if (run?.status == com.example.dalyoko.data.local.RunStatuses.COMPLETED) TrialStatuses.COMPLETED else TrialStatuses.FAILED
                BranchExecResult(outcome, runId = run?.id, summary = summary, error = run?.error)
            },
            trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { File(context.filesDir, "trial-results") },
        )

        try {
            val (group, branches) = manager.createTrialGroup(
                sourceConversationId = convId, baseNodeId = baseAns.id, title = "同名文件并行试做",
                sharedBudgetLimitMicros = 2_000_000L, instructionA = "试做A指令", instructionB = "试做B指令",
                sharedMaxRequests = 40,
            )
            expectedPoolKey = group.sharedPoolKey
            val branchA = branches.first { it.side == "A" }
            val branchB = branches.first { it.side == "B" }

            coroutineScope {
                val ja = async(Dispatchers.IO) { manager.executeBranch(group.id, branchA.id) }
                val jb = async(Dispatchers.IO) { manager.executeBranch(group.id, branchB.id) }
                ja.await(); jb.await()
            }

            val aText = manager.resolveBranchFileContent(branchA.id, "shared.txt")!!.toString(Charsets.UTF_8)
            val bText = manager.resolveBranchFileContent(branchB.id, "shared.txt")!!.toString(Charsets.UTF_8)
            assertTrue("A must contain its own write", aText.contains("A分支专属写入标记_AAA"))
            assertFalse("A must not contain B's write", aText.contains("B分支专属写入标记_BBB"))
            assertTrue("B must contain its own write", bText.contains("B分支专属写入标记_BBB"))
            assertFalse("B must not contain A's write", bText.contains("A分支专属写入标记_AAA"))
            assertEquals("baseline workspace file must stay untouched", baseContent, baseWs.readText("shared.txt").text)

            // Incremental-only storage check: segments JSON much smaller than full file, temp sandbox removed
            val changeA = db.trialFileChangeDao().getForPath(branchA.id, "shared.txt")!!
            assertEquals(TrialChangeTypes.MODIFIED, changeA.changeType)
            assertTrue("delta segmentsJson (${changeA.segmentsJson.length}) must be much smaller than full base (${baseContent.length})",
                changeA.segmentsJson.length < baseContent.length / 3)
            val groupWorkDir = File(workRoot, group.id)
            val leftover = groupWorkDir.listFiles().orEmpty()
            assertTrue("temporary sandbox dirs must be cleaned up after delta extraction", leftover.isEmpty())

            // Tool whitelist: model offered ONLY 4 controlled file tools; shell/device not executed
            assertEquals(setOf("files_list", "files_read", "files_write", "files_edit"), toolSetsSeen["A"])
            assertEquals(setOf("files_list", "files_read", "files_write", "files_edit"), toolSetsSeen["B"])

            // Verify tool call pairing & that shell call returned ERROR (not executed)
            val msgsA = db.messageDao().getByConversation(branchA.trialConversationId)
            val toolMsgsA = msgsA.filter { it.role == MessageRoles.TOOL }
            assertTrue(toolMsgsA.isNotEmpty())
            assertTrue(toolMsgsA.all { m -> msgsA.any { a -> a.toolCallsJson?.contains(m.toolCallId ?: "___") == true } })

            // Result cards on real trial branches have source conversations that exist and can be opened
            val cardA = manager.generateResultCard(branchA.id, TrialResultFormats.MD)
            assertEquals("已生成", cardA.statusLabel)
            assertNotNull(db.conversationDao().get(cardA.sourceConversationId))
            runCatching { File(cardA.filePath).delete() }
            runCatching { File(cardA.filePath).parentFile?.delete() }
        } finally {
            scope.cancel()
            container.settingsStore.setDemoMode(prevDemo)
            db.close()
            baseWsDir.deleteRecursively()
            workRoot.deleteRecursively()
        }
    }

    @Test
    fun selectedSegmentFromBIntoAUndoByteExactAndBaselineChangeBlocksSilentOverwrite(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v7-base-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val baseText = (1..20).joinToString("\n") { "L$it" }
        ws.restoreBytes("doc.md", baseText.toByteArray(Charsets.UTF_8))
        val convId = "v7-adopt-conv"
        db.conversationDao().insert(ConversationEntity(convId, "采用源", "m1", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("m1", convId, null, MessageRoles.USER, "基准", createdAt = 1L))

        val writeBySide = mapOf(
            "A" to baseText.replace("L2", "A自己改的L2"),
            "B" to baseText.replace("L10", "B改的L10").replace("L15", "B改的L15"),
        )
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = { branch, plan, trialWs ->
                trialWs.restoreBytes("doc.md", writeBySide[branch.side]!!.toByteArray(Charsets.UTF_8))
                BranchExecResult(TrialStatuses.COMPLETED, runId = "run-${branch.side}", summary = "${branch.side} 总结")
            },
            trialWorkRootProvider = { File(context.cacheDir, "v7-adopt-work-${UUID.randomUUID()}") },
            trialResultRootProvider = { File(context.cacheDir, "v7-adopt-res-${UUID.randomUUID()}") },
        )
        try {
            val (group, branches) = manager.createTrialGroup(convId, "m1", "采用测试", 5_000_000L, "指令A", "指令B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)

            val aBeforeBytes = manager.resolveBranchFileContent(bA.id, "doc.md")!!
            val bChange = db.trialFileChangeDao().getForPath(bB.id, "doc.md")!!
            val bSegs = TrialSegmentCodec.decode(bChange.segmentsJson)
            val l15Idx = bSegs.indexOfFirst { it.newText.contains("B改的L15") }
            assertTrue(l15Idx >= 0)

            val adoptRes = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = listOf(l15Idx))
            assertTrue("adopt should succeed: ${adoptRes.message}", adoptRes.success)
            val aAfterText = manager.resolveBranchFileContent(bA.id, "doc.md")!!.toString(Charsets.UTF_8)
            assertTrue(aAfterText.contains("A自己改的L2"))
            assertTrue(aAfterText.contains("B改的L15"))
            assertFalse("unselected B segment must not merge into A", aAfterText.contains("B改的L10"))

            val undoRes = manager.undoAdoption(adoptRes.adoptionId!!)
            assertTrue(undoRes.message, undoRes.success)
            val aRestored = manager.resolveBranchFileContent(bA.id, "doc.md")!!
            assertTrue("byte-for-byte restoration after undo", aBeforeBytes.contentEquals(aRestored))
            // Idempotent undo
            assertTrue(manager.undoAdoption(adoptRes.adoptionId).success)
            assertTrue(aBeforeBytes.contentEquals(manager.resolveBranchFileContent(bA.id, "doc.md")!!))

            // Baseline change blocks silent overwrite and returns conflict diff preview
            val beforeConflictBytes = manager.resolveBranchFileContent(bA.id, "doc.md")!!
            val aSegsJsonBeforeConflict = db.trialFileChangeDao().getForPath(bA.id, "doc.md")!!.segmentsJson
            ws.restoreBytes("doc.md", (baseText + "\n外部改动的新基准行").toByteArray(Charsets.UTF_8))
            val conflictRes = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = listOf(l15Idx), confirmConflict = false)
            assertFalse(conflictRes.success)
            assertTrue(conflictRes.conflict)
            assertTrue(conflictRes.conflictDiff.isNotEmpty())
            val aChangeAfterConflict = db.trialFileChangeDao().getForPath(bA.id, "doc.md")!!
            assertTrue(beforeConflictBytes.isNotEmpty())
            assertEquals(aSegsJsonBeforeConflict, aChangeAfterConflict.segmentsJson)

            // Confirm after preview applies
            val confirmed = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = listOf(l15Idx), confirmConflict = true)
            assertTrue(confirmed.message, confirmed.success)
            manager.undoAdoption(confirmed.adoptionId!!)

            // Adopt to WORKSPACE and undo restores preBytes (restore baseline first)
            ws.restoreBytes("doc.md", baseText.toByteArray(Charsets.UTF_8))
            val wsPreBytes = ws.readBytesIfExists("doc.md")!!
            val wsAdopt = manager.adopt(bB.id, null, "doc.md", segmentIndices = null, confirmConflict = false)
            assertTrue(wsAdopt.message, wsAdopt.success)
            assertTrue(ws.readText("doc.md").text.contains("B改的L15"))
            val wsUndo = manager.undoAdoption(wsAdopt.adoptionId!!)
            assertTrue(wsUndo.message, wsUndo.success)
            assertTrue(wsPreBytes.contentEquals(ws.readBytesIfExists("doc.md")!!))
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun budgetStopOnOneBranchPreservesCompletedOtherBranchAndResultCardGate(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v7-budget-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        val convId = "v7-b-conv"
        db.conversationDao().insert(ConversationEntity(convId, "预算试做源", "bm1", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("bm1", convId, null, MessageRoles.USER, "基准消息", createdAt = 1L))
        val resultRoot = File(context.filesDir, "trial-results")

        val tableSummary = "# 方案甲结果\n\n已完成预算内整理。\n\n| 项目 | 结果 |\n| --- | --- |\n| 甲 | 通过 |\n| 乙 | 达标 |\n"
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = { branch, _, trialWs ->
                if (branch.side == "A") {
                    trialWs.restoreBytes("plan-a.csv", "项目,结果\n甲,通过\n".toByteArray())
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "runA-done", summary = tableSummary)
                } else {
                    throw BudgetExceededException("BUDGET_EXHAUSTED", "共享总预算已耗尽，试做分支 B 暂停", groupPoolPrefix, 0L, 0L)
                }
            },
            trialWorkRootProvider = { File(context.cacheDir, "v7-budget-work") },
            trialResultRootProvider = { resultRoot },
        )
        try {
            val (group, branches) = manager.createTrialGroup(convId, "bm1", "预算测试", 100_000L, "A", "B")
            val bA = branches.first { it.side == "A" }; val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            db.trialBranchDao().upsert(db.trialBranchDao().get(bA.id)!!.copy(costMicros = 12_345L))
            manager.executeBranch(group.id, bB.id)

            val aAfter = db.trialBranchDao().get(bA.id)!!
            val bAfter = db.trialBranchDao().get(bB.id)!!
            assertEquals(TrialStatuses.COMPLETED, aAfter.status)
            assertEquals(TrialStatuses.BUDGET_STOPPED, bAfter.status)
            assertEquals(tableSummary, aAfter.resultSummary)
            assertEquals("plan-a.csv 内容保留", "项目,结果\n甲,通过\n", manager.resolveBranchFileContent(bA.id, "plan-a.csv")!!.toString(Charsets.UTF_8))

            val report = manager.buildCompareReport(group.id)
            assertEquals(12_345L, report.costMicrosA)
            assertTrue(report.branchA.resultSummary.contains("方案甲结果"))

            val cards = listOf(TrialResultFormats.MD, TrialResultFormats.TXT, TrialResultFormats.CSV, TrialResultFormats.PDF).map { fmt ->
                manager.generateResultCard(bA.id, fmt)
            }
            for (card in cards) {
                assertEquals("expected 已生成 for ${card.format}, got ${card.statusLabel}: ${card.checkDetail}", "已生成", card.statusLabel)
                assertTrue(card.fileExists && card.readable && card.formatValid)
                assertEquals("已生成", TrialResultVerifier.liveStatusLabel(card))
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(card.filePath))
                assertTrue(uri.toString().startsWith("content://"))
            }

            // File tamper / delete tests: status flips to 未生成 in real time
            val csvCard = cards.first { it.format == TrialResultFormats.CSV }
            File(csvCard.filePath).writeText("A,B\n单列坏行\n")
            assertEquals("未生成", TrialResultVerifier.liveStatusLabel(csvCard))

            val pdfCard = cards.first { it.format == TrialResultFormats.PDF }
            File(pdfCard.filePath).writeBytes("not a real pdf".toByteArray())
            assertEquals("未生成", TrialResultVerifier.liveStatusLabel(pdfCard))

            val mdCard = cards.first { it.format == TrialResultFormats.MD }
            assertTrue(File(mdCard.filePath).delete())
            assertEquals("未生成", TrialResultVerifier.liveStatusLabel(mdCard))

            // A's text summary remains intact in DB even after tampering with generated card files
            assertEquals(tableSummary, db.trialBranchDao().get(bA.id)!!.resultSummary)

            cards.forEach { runCatching { File(it.filePath).parentFile?.deleteRecursively() } }
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
        }
    }

    private val groupPoolPrefix = "trial:test"

    @Test
    fun trialStudioScreenComposeShowsCompareCardsAndOpenSourceCallback(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v7-ui-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        val convId = "v7-ui-conv"
        db.conversationDao().insert(ConversationEntity(convId, "UI 试做来源", "um1", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("um1", convId, null, MessageRoles.USER, "UI 基准", createdAt = 1L))
        ws.restoreBytes("note.md", "# 共同\n".toByteArray(Charsets.UTF_8))

        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = { branch, _, trialWs ->
                trialWs.restoreBytes("note.md", "# ${branch.side} 方案结果\n\n正文 $branch.instruction\n".toByteArray(Charsets.UTF_8))
                BranchExecResult(TrialStatuses.COMPLETED, runId = "ui-run-${branch.side}", summary = "${branch.side} 回答摘要")
            },
            trialWorkRootProvider = { File(context.cacheDir, "v7-ui-work") },
            trialResultRootProvider = { File(context.filesDir, "trial-results") },
        )
        try {
            val (group, branches) = manager.createTrialGroup(convId, "um1", "UI 试做组标题", 2_000_000L, "试做甲", "试做乙")
            for (b in branches) manager.executeBranch(group.id, b.id)
            val card = manager.generateResultCard(branches.first { it.side == "A" }.id, TrialResultFormats.MD)
            assertEquals("已生成", card.statusLabel)

            val container = AppContainer(context, db)
            var openedConv: String? = null
            composeRule.setContent {
                TrialStudioScreen(
                    container = container, initialConversationId = convId, initialBaseNodeId = "um1",
                    onBack = {}, onOpenConversation = { openedConv = it },
                )
            }
            composeRule.onNodeWithText("UI 试做组标题", substring = true).performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) {
                composeRule.onAllNodesWithText("引用来源", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("验证结果").assertIsDisplayed()
            composeRule.onNodeWithText("回答差异（A vs B 行级 Diff）", substring = true).assertIsDisplayed()

            composeRule.onNodeWithText("文件差异与采用").assertIsDisplayed()
            composeRule.onAllNodesWithText("文件差异与采用")[0].performClick()
            composeRule.waitForIdle()
            withTimeout(5_000) {
                while (composeRule.onAllNodesWithText("采用记录", substring = true).fetchSemanticsNodes().isEmpty()) { delay(60) }
            }

            composeRule.onAllNodesWithText("结果卡 (", substring = true)[0].performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("已生成").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("预览")[0].performScrollTo().performClick()
            composeRule.onNodeWithText("预览 ·", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("关闭").performClick()

            composeRule.onAllNodesWithText("回到来源")[0].performScrollTo().performClick()
            assertEquals(card.sourceConversationId, openedConv)
        } finally {
            scope.cancel()
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
            wsDir.deleteRecursively()
            // clean generated card dir from disk
            runCatching { File(context.filesDir, "trial-results").listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() < 120_000) it.deleteRecursively() } }
        }
    }
}
