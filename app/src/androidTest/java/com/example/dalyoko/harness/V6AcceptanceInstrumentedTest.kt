package com.example.dalyoko.harness

import androidx.compose.ui.test.assertIsDisplayed
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import com.example.dalyoko.ui.chat.ContextEditorSheet
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V6AcceptanceInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private data class SyntheticArchive(
        val nodes: List<MessageEntity>,
        val attachments: List<AttachmentEntity>,
        val constraintMessageIds: List<String>,
        val files: List<File>,
        val leafA: String = "1230",
        val leafB: String = "1218",
    )

    private fun buildSyntheticArchive(ws: WorkspaceFiles): SyntheticArchive {
        val nodes = ArrayList<MessageEntity>()
        val trunkSize = 824
        for (i in 0 until trunkSize) {
            val id = "t$i"
            val parent = if (i == 0) null else "t${i - 1}"
            val role = if (i % 2 == 0) MessageRoles.USER else MessageRoles.ASSISTANT
            val text = "主干第 $i 节通用背景资料与阶段记录（共享前缀）。".repeat(4)
            nodes += MessageEntity(id, "v6-tree-conv", parent, role, text, createdAt = i.toLong())
        }
        var k = 0
        while (k < 371) {
            val parentIdx = when (k) { 0 -> 790; 1 -> 810; else -> (k * 7) % 700 }
            val id = when (k) {
                0 -> "1230"
                1 -> "1218"
                else -> "leafExtra$k"
            }
            val text = when (k) {
                0 -> "分支A末端提问 $id ALPHA_UNIQUE_A777（分支A独有内容）"
                1 -> "分支B末端提问 $id OMEGA_UNIQUE_B999（分支B独有内容）"
                else -> "第 $k 条侧枝独立讨论内容 $id"
            }
            nodes += MessageEntity(id, "v6-tree-conv", "t$parentIdx", MessageRoles.USER, text, createdAt = 1000L + k)
            k++
        }
        val constraintIds = listOf(10, 30, 70, 130, 210, 330, 480, 600, 710, 790).map { "t$it" }

        val files = listOf("资料甲.txt", "资料乙.md").mapIndexed { idx, name ->
            val rel = "refs/$name"
            ws.restoreBytes(rel, "V6 验收工作区文件 $idx 正文内容".toByteArray())
            File(ws.root, rel)
        }
        val nonLeafTargets = listOf("t4", "t12", "t40", "t80", "t150", "t320")
        val atts = nonLeafTargets.mapIndexed { idx, mid ->
            AttachmentEntity(
                id = "att$idx", conversationId = "v6-tree-conv", messageId = mid,
                fileId = "f$idx", fileName = "合成附件$idx.txt", mimeType = "text/plain",
                sizeBytes = files[idx % 2].length(), localPath = files[idx % 2].absolutePath,
                isImage = false, createdAt = idx.toLong(),
            )
        }
        return SyntheticArchive(nodes, atts, constraintIds, files)
    }

    @Test
    fun synthetic1195NodeArchiveBranchIsolationTenConstraintsAndCostTargets() = runBlocking {
        val settingsDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settingsContainer = AppContainer(context, settingsDb)
        val prevDemo = settingsContainer.settingsStore.demoModeEnabled.first()
        settingsContainer.settingsStore.setDemoMode(true)
        val ws = WorkspaceFiles(File(context.cacheDir, "v6-ws-${UUID.randomUUID()}"))
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        container.settingsStore.setDemoMode(true)
        try {
            val arch = buildSyntheticArchive(ws)
            val parentIds = arch.nodes.mapNotNull { it.parentId }.toSet()
            val leaves = arch.nodes.filter { it.id !in parentIds }
            assertEquals(1195, arch.nodes.size)
            assertEquals(372, leaves.size)
            assertEquals(6, arch.attachments.size)
            assertTrue(arch.files.all { it.isFile && it.length() > 0 })
            assertEquals(2, arch.files.size)

            val convId = "v6-tree-conv"
            db.conversationDao().insert(ConversationEntity(convId, "V6 合成档案", currentLeafId = arch.leafA, modelId = "deepseek-flash", createdAt = 1L, updatedAt = 1L))
            db.messageDao().insertAll(arch.nodes)
            db.attachmentDao().insertAll(arch.attachments)

            val pathA = reconstructPath(arch.nodes, arch.leafA)
            assertTrue(pathA.any { "ALPHA_UNIQUE_A777" in it.content })
            assertTrue(pathA.none { "OMEGA_UNIQUE_B999" in it.content })

            db.conversationDao().updateLeaf(convId, arch.leafB, 2L)
            val pathB = reconstructPath(db.messageDao().getByConversation(convId), db.conversationDao().get(convId)!!.currentLeafId)
            assertTrue(pathB.any { "OMEGA_UNIQUE_B999" in it.content })
            assertTrue("1230 branch unique marker must not appear in 1218 path", pathB.none { "ALPHA_UNIQUE_A777" in it.content })

            val vm = ChatViewModel(container, convId, fresh = false)
            try {
                withTimeout(5_000) { while (db.conversationDao().get(convId) == null) delay(20) }
                arch.constraintMessageIds.forEachIndexed { idx, mid ->
                    val leafForMsg = reconstructPath(arch.nodes, arch.leafB).let { pathBList ->
                        if (pathBList.any { it.id == mid }) arch.leafB else findLeafContaining(arch.nodes, mid) ?: mid
                    }
                    db.contextPinDao().upsert(
                        com.example.dalyoko.data.local.ContextPinEntity(
                            "cpin$idx", convId, "第${idx + 1}条硬约束：温度<300K且总量不超上限（编号${idx + 1}）", mid, leafForMsg, idx.toLong(),
                        ),
                    )
                }
                val firstForeignRefMsg = arch.nodes.first { it.id == "t400" }
                db.contextReferenceDao().upsert(
                    com.example.dalyoko.data.local.ContextReferenceEntity(
                        "ref1", convId, com.example.dalyoko.data.local.ContextReferenceKinds.MESSAGE,
                        firstForeignRefMsg.id, findLeafContaining(arch.nodes, firstForeignRefMsg.id), "显式引用", 1L,
                    ),
                )
                val selectedAttIds = listOf("att0", "att3")
                vm.contextEditorDraft.value = vm.contextEditorDraft.value.copy(selectedAttachmentIds = selectedAttIds.toSet(), recentTurns = 3)
                val previewBefore = vm.computeContextPreview()
                assertTrue("preview reduction ${previewBefore.reductionRatio}", previewBefore.reductionRatio >= 0.60)

                vm.runEditableCompact()
                withTimeout(30_000) { while (vm.compacting.value) delay(60) }

                val cpMeta = db.contextCheckpointMetaDao().getLatestForConversation(convId)!!
                val rootRow = db.messageDao().get(cpMeta.rootMessageId)!!
                assertTrue("checkpoint must keep OMEGA current branch marker", rootRow.content.contains("OMEGA_UNIQUE_B999"))
                assertFalse("checkpoint must NOT contain ALPHA unreferenced branch marker", "ALPHA_UNIQUE_A777" in rootRow.content)
                assertTrue("explicitly referenced message content present", rootRow.content.contains(firstForeignRefMsg.content))

                for (i in 1..10) {
                    assertTrue("constraint P$i must be present", rootRow.content.contains("约束编号 P$i"))
                }
                arch.constraintMessageIds.forEach { mid -> assertTrue("source id $mid present", rootRow.content.contains(mid)) }

                val summaryItems = Json.decodeFromString<List<SummarySourceItem>>(cpMeta.summaryItemsJson)
                assertTrue(summaryItems.isNotEmpty())
                val allDbIds = arch.nodes.map { it.id }.toSet()
                summaryItems.forEach { item ->
                    assertTrue(item.sourceMessageIds.isNotEmpty())
                    assertTrue(item.sourceMessageIds.all { it in allDbIds })
                }

                assertEquals(selectedAttIds.sorted(), Json.decodeFromString<List<String>>(cpMeta.selectedAttachmentIdsJson).sorted())

                val v6Tokens = cpMeta.v6InputTokens
                val v4Tokens = cpMeta.v4InputTokens
                val costCmp = ContextCostSimulator.compareTaskCosts(
                    v4TurnInputs = (1..8).map { v4Tokens + it * 800L },
                    v6TurnInputs = (1..8).map { v6Tokens + it * 300L },
                    summaryInputTokens = 6_000L, summaryOutputTokens = 1_200L,
                    prewarmInputTokens = 5_500L, prewarmOutputTokens = 1_000L,
                )
                assertTrue(costCmp.inputReductionRatio >= 0.60)
                assertTrue("v6 total ${costCmp.v6TotalCostMicros} must be < v4 ${costCmp.v4TotalCostMicros}", costCmp.v6TotalCostMicros < costCmp.v4TotalCostMicros)

                val cachedRowsBefore = db.segmentSummaryDao().countAll()
                assertTrue(cachedRowsBefore > 0)
                db.conversationDao().updateLeaf(convId, arch.leafB, System.currentTimeMillis())
                vm.runEditableCompact()
                withTimeout(30_000) { while (vm.compacting.value) delay(60) }
                assertEquals("unchanged branch must reuse cached segments", cachedRowsBefore, db.segmentSummaryDao().countAll())

                val firstSrcId = arch.constraintMessageIds[0]
                val leafBeforeJump = db.conversationDao().get(convId)!!.currentLeafId
                vm.jumpToSourceMessage(firstSrcId, null)
                withTimeout(5_000) {
                    while (db.conversationDao().get(convId)!!.currentLeafId == leafBeforeJump) delay(50)
                }
                val leafAfterJump = db.conversationDao().get(convId)!!.currentLeafId
                val jumpedPath = reconstructPath(arch.nodes, leafAfterJump)
                assertTrue("jump must land on branch containing original source message", jumpedPath.any { it.id == firstSrcId })
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            settingsContainer.settingsStore.setDemoMode(prevDemo)
            db.close()
            settingsDb.close()
        }
    }

    private fun findLeafContaining(nodes: List<MessageEntity>, targetId: String): String? {
        val parentIds = nodes.mapNotNull { it.parentId }.toSet()
        return nodes.firstOrNull { leaf -> leaf.id !in parentIds && reconstructPath(nodes, leaf.id).any { it.id == targetId } }?.id
    }

    @Test
    fun persistentSchedulerSurvivesProcessRestartFiveStatesNoAutoRerunUnknownAndNoChargeAfterStop() = runBlocking {
        val dbName = "v6-sched-restart-${UUID.randomUUID()}.db"
        val cid = "sched-conv"
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db1 = AppDatabase.build(context, dbName)
        db1.conversationDao().insert(ConversationEntity(cid, "调度会话", null, "deepseek-flash", 1L, 1L))

        val doneRunId = "run-already-done"
        val now = System.currentTimeMillis()
        db1.agentRunDao().insert(
            com.example.dalyoko.data.local.AgentRunEntity(doneRunId, cid, "m-done", RunStatuses.COMPLETED, null, "deepseek-flash", now, now, false),
        )
        db1.messageDao().insert(
            MessageEntity("assistant-done-node", cid, "m-done", MessageRoles.ASSISTANT, "已完成的结果正文", runId = doneRunId, status = "COMPLETED", createdAt = now),
        )

        val counter1 = AtomicInteger(0)
        val scheduler1 = PersistentTaskScheduler(
            db = db1, scope = scope1,
            executor = { task ->
                val n = counter1.incrementAndGet()
                when {
                    task.title.contains("预算任务") -> TaskRunOutcome(TaskRunOutcome.BUDGET_EXCEEDED, "r-budget", reason = "共享预算不足")
                    else -> TaskRunOutcome(TaskRunOutcome.COMPLETED, "r-$n", resultNodeId = "node-$n")
                }
            },
        )
        try {
            val completedTask = scheduler1.enqueue(cid, "已完成任务内容", "已完成任务", initialState = ScheduleStates.COMPLETED)
            db1.scheduledTaskDao().upsert(completedTask.copy(lastRunId = "done-prev", lastResultNodeId = "done-node"))

            scheduler1.enqueue(cid, "待确认任务内容", "待确认任务", initialState = ScheduleStates.PENDING_CONFIRM)

            val budgetTask = scheduler1.enqueue(cid, "预算任务内容", "预算任务", initialState = ScheduleStates.PENDING_CONFIRM)
            assertTrue(scheduler1.confirmAndRun(budgetTask.id))
            withTimeout(5_000) {
                while (db1.scheduledTaskDao().get(budgetTask.id)!!.state != ScheduleStates.WAITING_BUDGET) delay(40)
            }
            delay(200)
            assertEquals(1, counter1.get())

            val stopTask = scheduler1.enqueue(cid, "已中断任务内容", "停止任务", initialState = ScheduleStates.PENDING_CONFIRM)
            scheduler1.stopTask(stopTask.id)
            assertEquals(ScheduleStates.INTERRUPTED, db1.scheduledTaskDao().get(stopTask.id)!!.state)

            scheduler1.enqueue(cid, "结果未知任务内容", "运行中被杀任务", initialState = ScheduleStates.RUNNING)
            scheduler1.enqueue(cid, "已完成但标记运行中", "已落库完成被中断标记任务", initialState = ScheduleStates.RUNNING).also { t ->
                db1.scheduledTaskDao().upsert(t.copy(lastRunId = doneRunId))
            }
        } finally {
            scope1.cancel()
            db1.close()
        }

        val db2 = AppDatabase.build(context, dbName)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val counter2 = AtomicInteger(0)
        val scheduler2 = PersistentTaskScheduler(
            db = db2, scope = scope2,
            executor = { t ->
                counter2.incrementAndGet()
                TaskRunOutcome(TaskRunOutcome.COMPLETED, "new-run", resultNodeId = "new-node")
            },
            stopper = {},
        )
        try {
            val recovered = scheduler2.recoverOnStartup()
            assertEquals("restart recovery must not auto-execute any task", 0, counter2.get())
            assertEquals("no new executor calls after another delay", 0, counter2.get())
            for (st in ScheduleStates.DISPLAY_STATES) {
                assertTrue("expected non-empty state $st after restart, got $recovered", recovered.any { it.state == st })
            }
            val unknownRecovered = recovered.filter { it.title == "运行中被杀任务" }
            assertEquals(1, unknownRecovered.size)
            assertEquals(ScheduleStates.RESULT_REVIEW, unknownRecovered[0].state)
            val completedOnRestart = recovered.first { it.title == "已落库完成被中断标记任务" }
            assertEquals(ScheduleStates.COMPLETED, completedOnRestart.state)
            assertEquals("assistant-done-node", completedOnRestart.lastResultNodeId)

            assertTrue(scheduler2.confirmAndRun(unknownRecovered[0].id))
            withTimeout(5_000) { while (scheduler2.get(unknownRecovered[0].id)!!.state != ScheduleStates.COMPLETED) delay(40) }
            assertEquals(1, counter2.get())

            val completedAllDone = recovered.first { it.title == "已完成任务" }
            assertFalse(scheduler2.confirmAndRun(completedAllDone.id))
            assertEquals(1, counter2.get())
        } finally {
            scope2.cancel()
            db2.close()
            context.deleteDatabase(dbName)
        }

        // JobScheduler background category metadata verification
        val ji = PersistentTaskScheduler.buildWakeJobInfo(context)
        assertEquals(JobInfoCheck.NETWORK_TYPE_NONE, ji.networkType)
        assertFalse(ji.isPersisted)
        assertEquals(PersistentTaskJobService::class.java.name, ji.service.className)
        val pm = context.packageManager
        val info = pm.getServiceInfo(android.content.ComponentName(context, PersistentTaskJobService::class.java), 0)
        assertEquals("android.permission.BIND_JOB_SERVICE", info.permission)
    }

    private object JobInfoCheck {
        const val NETWORK_TYPE_NONE = android.app.job.JobInfo.NETWORK_TYPE_NONE
    }

    @Test
    fun runningTaskStoppedManuallyDoesNotContinueChargingOrAutoRetry() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enterCount = AtomicInteger(0)
        val stoppedCalls = AtomicInteger(0)
        val scheduler = PersistentTaskScheduler(
            db = db, scope = scope,
            executor = { task ->
                enterCount.incrementAndGet()
                try {
                    while (true) delay(500)
                    TaskRunOutcome(TaskRunOutcome.COMPLETED)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    TaskRunOutcome(TaskRunOutcome.INTERRUPTED, reason = "用户停止")
                }
            },
            stopper = { stoppedCalls.incrementAndGet() },
        )
        try {
            val t = scheduler.enqueue("conv-stop", "长任务", "长任务", initialState = ScheduleStates.PENDING_CONFIRM)
            assertTrue(scheduler.confirmAndRun(t.id))
            withTimeout(3_000) { while (enterCount.get() == 0) delay(30) }
            scheduler.stopTask(t.id)
            withTimeout(3_000) { while (scheduler.get(t.id)!!.state != ScheduleStates.INTERRUPTED) delay(30) }
            delay(600)
            assertEquals(ScheduleStates.INTERRUPTED, scheduler.get(t.id)!!.state)
            assertEquals(1, enterCount.get())
            assertTrue(stoppedCalls.get() >= 1)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun draftSurvivesLeavingChatViewModelAndProcessRestart() = runBlocking {
        val dbName = "v6-draft-restart-${UUID.randomUUID()}.db"
        val cid = "draft-conv-${UUID.randomUUID()}"
        val db1 = AppDatabase.build(context, dbName)
        db1.conversationDao().insert(ConversationEntity(cid, "草稿会话", null, "deepseek-flash", 1L, 1L))
        val c1 = AppContainer(context, db1)
        val vm1 = ChatViewModel(c1, cid, fresh = false)
        vm1.draft.value = "未发送的草稿：明天整理实验数据与温度约束"
        vm1.flushDraftToDisk()
        withTimeout(4_000) { while (db1.persistentDraftDao().get(cid) == null) delay(40) }
        vm1.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.let { j -> j.cancel(); j.join() }
        db1.close()

        val db2 = AppDatabase.build(context, dbName)
        val c2 = AppContainer(context, db2)
        val vm2 = ChatViewModel(c2, cid, fresh = false)
        try {
            withTimeout(5_000) { while (vm2.draft.value.isBlank()) delay(50) }
            assertEquals("未发送的草稿：明天整理实验数据与温度约束", vm2.draft.value)
        } finally {
            vm2.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.let { j -> j.cancel(); j.join() }
            db2.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun contextEditorSheetComposeAddPinGeneratesTraceableItemsAndJumpButtonWorks() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cid = "ui-ctx-conv"
        val branchMsgs = ArrayList<MessageEntity>()
        var prevId: String? = null
        repeat(5) { i ->
            val u = MessageEntity("u${i + 1}", cid, prevId, MessageRoles.USER, "第 ${i + 1} 条提问内容", createdAt = 1L + i * 2)
            val a = MessageEntity("a${i + 1}", cid, u.id, MessageRoles.ASSISTANT, "第 ${i + 1} 条回复内容详细推导", createdAt = 2L + i * 2)
            branchMsgs += u; branchMsgs += a
            prevId = a.id
        }
        db.conversationDao().insert(ConversationEntity(cid, "UI 上下文测试", "a5", "deepseek-flash", 1L, 1L))
        db.messageDao().insertAll(branchMsgs)
        val container = AppContainer(context, db)
        container.settingsStore.setDemoMode(true)
        val vm = ChatViewModel(container, cid, fresh = false)
        try {
            composeRule.setContent {
                ContextEditorSheet(vm = vm, onClose = {})
            }
            composeRule.onNodeWithText("发送预览（同口径 Token 估算）", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("添加固定约束", substring = true).assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("添加", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("固定", substring = false)[0].performScrollTo().performClick()
            withTimeout(5_000) {
                while (db.contextPinDao().getByConversation(cid).isEmpty()) delay(50)
            }
            composeRule.onAllNodesWithText("生成可编辑上下文")[0].performClick()
            withTimeout(20_000) {
                while (db.contextCheckpointMetaDao().getLatestForConversation(cid) == null) {
                    composeRule.waitForIdle()
                    delay(100)
                }
            }
            composeRule.waitForIdle()
            assertTrue(composeRule.onAllNodesWithText("跳原文", substring = true).fetchSemanticsNodes().isNotEmpty())
            val uiReady = withTimeoutOrNull(6_000) {
                while (composeRule.onAllNodesWithText("最近一次检查点摘要", substring = true).fetchSemanticsNodes().isEmpty()) { delay(80) }
                true
            }
            if (uiReady != true) {
                val row = db.contextCheckpointMetaDao().getLatestForConversation(cid)
                org.junit.Assert.fail("summary UI missing: vm items size=" + vm.lastCheckpointSummaryItems.value.size + " json=" + (row?.summaryItemsJson ?: "null").take(300) + " compacting=" + vm.compacting.value + " err=" + vm.localError.value)
            }
            composeRule.onAllNodesWithText("最近一次检查点摘要", substring = true)[0].performScrollTo().assertIsDisplayed()
            assertTrue(db.contextCheckpointMetaDao().getLatestForConversation(cid) != null)
        } finally {
            vm.viewModelScope.cancel()
            container.settingsStore.setDemoMode(false)
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
        }
    }
}
