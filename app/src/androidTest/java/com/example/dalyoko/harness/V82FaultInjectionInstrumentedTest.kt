package com.example.dalyoko.harness

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunArtifactStatuses
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** V8.2 fault-injection cross-module tests (Bugs 23-32). Zero real API calls: fake ModelProvider or absent API key asserted. */
@RunWith(AndroidJUnit4::class)
class V82FaultInjectionInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun newDb(): AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    private fun newWs(tag: String): WorkspaceFiles =
        WorkspaceFiles(File(context.cacheDir, "v82-$tag-${UUID.randomUUID()}").apply { mkdirs() })

    private suspend fun seedConversation(db: AppDatabase, cid: String, leafId: String = "m-$cid") {
        db.conversationDao().insert(ConversationEntity(cid, "故障注入会话", leafId, "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity(leafId, cid, null, MessageRoles.USER, "初始问题", model = "deepseek-flash", createdAt = 1L, status = "COMPLETED"))
    }

    private suspend fun seedRunWithUser(db: AppDatabase, runId: String, cid: String, userMsgId: String, userText: String, status: String = RunStatuses.COMPLETED) {
        val conv = db.conversationDao().get(cid)
        if (conv == null) {
            db.conversationDao().insert(ConversationEntity(cid, "运行会话", userMsgId, "deepseek-flash", 1L, 1L))
        }
        db.messageDao().insert(MessageEntity(userMsgId, cid, null, MessageRoles.USER, userText, model = "deepseek-flash", provider = "deepseek", createdAt = 2L, status = "COMPLETED"))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, userMsgId, status, null, "deepseek-flash", 1L, 2L, true))
    }

    private fun fakeCoordinator(
        container: AppContainer, scope: CoroutineScope,
        modelCalls: AtomicInteger,
        behavior: suspend (ModelRequest, Int) -> ModelResponse,
    ): TaskCoordinator {
        val fake = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return behavior(request, n)
            }
        }
        return TaskCoordinator(
            container = container, scope = scope,
            provider = { _, _ -> fake },
            loadKey = { "sk-synthetic-offline-fake" },
            loadKeyForProfile = { "sk-synthetic-offline-fake" },
            tools = { emptyList() },
        )
    }

    private fun writePdf(file: File, text: String) {
        val doc = PdfDocument()
        val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 300, 1).create())
        page.canvas.drawText(text, 20f, 100f, Paint())
        doc.finishPage(page)
        FileOutputStream(file).use { doc.writeTo(it) }
        doc.close()
    }

    @Test
    fun bug23_demoEnvConstraintBlocksStartOnCoordinatorAndZeroModelCalls(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }

            seedConversation(db, "b23-c1")
            val conv1 = db.conversationDao().get("b23-c1")!!
            val msgs1 = db.messageDao().getByConversation("b23-c1")
            val plan1 = planTurn("b23-c1", conv1, msgs1, emptyList(), "离线创建的后续", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
                .copy(expectedDemoMode = true)

            val calls = AtomicInteger(0)
            val tc = fakeCoordinator(container, scope, calls) { _, _ -> ModelResponse("假模型回复") }
            val startedRunId = tc.startTracked(plan1)
            if (startedRunId != null) tc.awaitRun(startedRunId, 8_000)

            assertNull("expectedDemoMode=true 但当前演示模式已关闭时必须拒绝启动", startedRunId)
            assertEquals("演示环境不匹配时模型调用次数必须为 0（绝不调用真实付费 API）", 0, calls.get())
            assertNull("环境不匹配拒绝启动不得产生持久化 run 行", db.agentRunDao().getLatestForConversation("b23-c1"))

            // Reverse: expectedDemoMode=false while current demo ON
            settings.setDemoMode(true)
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(30) }
            seedConversation(db, "b23-c2")
            val conv2 = db.conversationDao().get("b23-c2")!!
            val plan2 = planTurn("b23-c2", conv2, db.messageDao().getByConversation("b23-c2"), emptyList(), "真实模式计划", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
                .copy(expectedDemoMode = false)
            val tc2 = fakeCoordinator(container, scope, calls) { _, _ -> ModelResponse("不应执行") }
            val started2 = tc2.startTracked(plan2)
            assertNull("expectedDemoMode=false 但当前演示模式开启时也必须拒绝", started2)
            assertEquals(0, calls.get())
        } finally {
            scope.cancel()
            settings.setDemoMode(prevDemo)
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug23_retryPlanCarriesExpectedDemoModeConstraint(): Unit = runBlocking {
        val db = newDb()
        val ws = newWs("b23-retry")
        try {
            seedRunWithUser(db, "run-b23", "c-b23", "u-b23", "离线生成报告")
            var captured: TurnPlan? = null
            val manager = RunAcceptanceManager(
                db = db, workspaceProvider = { _ -> ws },
                runMissingExecutor = { plan -> captured = plan; MissingRunExecOutcome("START_REJECTED", null, "capture") },
            )
            val s = manager.declareExpectations(
                "run-b23", listOf(ExpectedArtifactSpec("报告", "missing-report.md", "MD", listOf("关键词"))),
                preferDemo = true, workspaceRootPath = null,
            )
            assertTrue("前提：spec 应保存 preferDemo=true", s.spec.preferDemo)
            manager.retryMissingItems("run-b23", userTriggered = true)
            assertNotNull("补缺应构建执行计划", captured)
            assertEquals("补缺 TurnPlan 必须携带 expectedDemoMode = spec.preferDemo（true）", true, captured!!.expectedDemoMode)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug24_retryUsesOriginalBranchContextAttachmentsAndSeedNotCurrentBranchB(): Unit = runBlocking {
        val db = newDb()
        val ws = newWs("b24-branch")
        try {
            val cid = "c-branch-ab"
            db.conversationDao().insert(ConversationEntity(cid, "分支会话", "asst-b", "deepseek-flash", 1L, 1L))
            val msgs = listOf(
                MessageEntity("u-root", cid, null, MessageRoles.USER, "共同历史资料", createdAt = 1L, status = "COMPLETED"),
                MessageEntity("a-1", cid, "u-root", MessageRoles.ASSISTANT, "共同助手回复", createdAt = 2L, status = "COMPLETED"),
                MessageEntity("u-a", cid, "a-1", MessageRoles.USER, "任务A生成化学报告", createdAt = 3L, status = "COMPLETED"),
                MessageEntity("asst-a", cid, "u-a", MessageRoles.ASSISTANT, "分支A化学报告初稿", runId = "run-A", createdAt = 4L, status = "COMPLETED"),
                MessageEntity("u-b", cid, "a-1", MessageRoles.USER, "分支B私人问题绝不外发", createdAt = 5L, status = "COMPLETED"),
                MessageEntity("asst-b", cid, "u-b", MessageRoles.ASSISTANT, "分支B私密回答", createdAt = 6L, status = "COMPLETED"),
            )
            db.messageDao().insertAll(msgs)
            db.agentRunDao().insert(AgentRunEntity("run-A", cid, "u-a", RunStatuses.COMPLETED, null, "deepseek-flash", 3L, 4L, true))

            val fa = File(ws.root, "orig-task-paper.txt").apply { writeText("A 的原始论文附件") }
            val fb = File(ws.root, "branchB-private.txt").apply { writeText("分支B私人附件") }
            db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("att-a", cid, "u-a", "att-a", "orig-task-paper.txt", "text/plain", fa.length(), fa.absolutePath, isImage = false, createdAt = 3L),
                    AttachmentEntity("att-b", cid, "u-b", "att-b", "branchB-private.txt", "text/plain", fb.length(), fb.absolutePath, isImage = false, createdAt = 5L),
                ),
            )

            var captured: TurnPlan? = null
            val manager = RunAcceptanceManager(
                db = db, workspaceProvider = { _ -> ws },
                runMissingExecutor = { plan -> captured = plan; MissingRunExecOutcome("COMPLETED", "stub-retry") },
            )
            manager.declareExpectations(
                "run-A", listOf(ExpectedArtifactSpec("分支A缺失表", "branch-a-missing.csv", "CSV", listOf("稀土"))),
                workspaceRootPath = ws.root.absolutePath,
            )
            manager.retryMissingItems("run-A", userTriggered = true)

            val plan = captured ?: throw AssertionError("补缺应构建 TurnPlan")
            val selectedTexts = plan.selected.map { it.content }
            assertFalse("补缺上下文绝不能携带当前浏览分支 B 的私人消息：$selectedTexts", selectedTexts.any { it.contains("分支B私人问题") || it.contains("分支B私密回答") })
            assertTrue("补缺上下文必须包含原任务分支 A 的历史消息：$selectedTexts", selectedTexts.any { it.contains("分支A化学报告初稿") })
            assertTrue("补缺提示词必须恢复原始任务内容 inputSeed：${plan.path.last().content}", plan.path.last().content.contains("任务A生成化学报告"))

            val fileNames = plan.selectedFiles.map { it.fileName }
            assertTrue("原任务附件应纳入原上下文：$fileNames", fileNames.contains("orig-task-paper.txt"))
            assertFalse("当前浏览分支 B 的私人附件绝不能混入补缺请求：$fileNames", fileNames.contains("branchB-private.txt"))
            assertEquals("只构建补缺计划不应改变用户当前浏览分支", "asst-b", db.conversationDao().get(cid)!!.currentLeafId)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug24_preserveBrowserLeafExecutionNeverMovesUserBrowsingLeaf(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            container.recovered.await()
            val cid = "c-preserve-leaf"
            seedConversation(db, cid, "m-root")
            val conv = db.conversationDao().get(cid)!!
            val plan = planTurn(cid, conv, db.messageDao().getByConversation(cid), emptyList(), "补缺后台执行提示", emptyList(), "deepseek-flash", "off", true, permissionMode = AgentPermissionMode.AUTO_EDIT)
                .copy(preserveBrowserLeaf = true, customWorkspaceRoot = newWs("b24-preserve-ws").root.absolutePath)
            val wsDir = File(plan.customWorkspaceRoot!!)
            try {
                val calls = AtomicInteger(0)
                val tc = fakeCoordinator(container, scope, calls) { _, _ -> ModelResponse("后台任务已完成") }
                val runId = tc.startTracked(plan)!!
                assertTrue(tc.awaitRun(runId, 15_000))
                withTimeout(5_000) { while (tc.busy(cid)) delay(30) }
                assertEquals("任务必须真正执行过模型（非提交失败空跑）", 1, calls.get())
                assertEquals("preserveBrowserLeaf=true 的后台任务执行后不得改变用户当前浏览分支", "m-root", db.conversationDao().get(cid)!!.currentLeafId)
                assertTrue("后台任务消息仍应持久化到消息树中", db.messageDao().getByConversation(cid).any { it.runId == runId && it.role == MessageRoles.ASSISTANT })
            } finally {
                wsDir.deleteRecursively()
            }
        } finally {
            scope.cancel()
            container.appScope.cancel()
            db.close()
        }
    }

    private suspend fun runScheduledAndAwait(container: AppContainer, t: com.example.dalyoko.data.local.ScheduledTaskEntity): com.example.dalyoko.data.local.ScheduledTaskEntity {
        val ok = container.persistentTaskScheduler.confirmAndRun(t.id)
        assertTrue("定时任务应从可确认状态进入执行流程", ok)
        val settled = withTimeoutOrNull(15_000) {
            while (true) {
                val cur = container.database.scheduledTaskDao().get(t.id)
                // Must observe transition out of initial PENDING_CONFIRM AND completion of RUNNING (never exits on initial PENDING_CONFIRM).
                if (cur == null) break
                if (cur.state != ScheduleStates.PENDING_CONFIRM && cur.state != ScheduleStates.RUNNING) break
                delay(25)
            }
            true
        }
        assertTrue("定时任务执行应在超时前结束（无挂起）", settled == true)
        return container.database.scheduledTaskDao().get(t.id)!!
    }

    @Test
    fun bug25_scheduledTaskCorruptAttachmentRefsNeverStartsTaskAndReasonExplicit(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        try {
            container.recovered.await()
            assertNull("安全前提：隔离测试包不得存在真实 API Key", container.apiKeyStore.load())
            settings.setDemoMode(false)

            val badList = listOf("{broken-json", "{\"not\":\"array\"}", "\"string-root\"", "", "[\"missing-id\", 123]")
            for ((i, badJson) in badList.withIndex()) {
                val cid = "b25-c-$i"
                seedConversation(db, cid)
                val t = container.persistentTaskScheduler.enqueue(
                    conversationId = cid, draftText = "阅读论文附件并总结", title = "测试$i",
                    attachmentRefsJson = badJson, toolGroupsJson = "[]",
                )
                val after = runScheduledAndAwait(container, t)
                assertTrue("损坏附件清单 ($badJson) 原因必须明确指出附件清单问题：${after.reason}", after.reason.orEmpty().contains("附件清单"))
                assertNull("附件清单损坏时绝不能调用 taskCoordinator.start（tasks 状态表不得出现该会话）", container.taskCoordinator.tasks.value[cid])
                assertNotEquals("损坏附件清单绝不判 COMPLETED", ScheduleStates.COMPLETED, after.state)
            }

            // Positive control: valid "[]" passes attachment validation and proceeds to normal start path.
            val cidOk = "b25-c-ok"
            seedConversation(db, cidOk)
            val tOk = container.persistentTaskScheduler.enqueue(cidOk, "无附件正常任务", "对照", attachmentRefsJson = "[]", toolGroupsJson = "[]")
            val afterOk = runScheduledAndAwait(container, tOk)
            assertFalse("合法空数组 [] 不得被误判为附件清单损坏：${afterOk.reason}", afterOk.reason.orEmpty().contains("附件清单 JSON"))
            assertNotNull("合法 [] 应进入正常任务启动路径", container.taskCoordinator.tasks.value[cidOk])
        } finally {
            settings.setDemoMode(prevDemo)
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug26_scheduledTaskCorruptToolGroupsRejectedNotExpandedToAllTools(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        try {
            container.recovered.await()
            assertNull(container.apiKeyStore.load())
            settings.setDemoMode(false)

            val badGroups = listOf("{corrupt-groups", "{\"group\":\"workspace_files\"}", "\"abc\"", "[123, \"workspace_files\"]", "[\"unknown_group_xyz\"]")
            for ((i, bad) in badGroups.withIndex()) {
                val cid = "b26-c-$i"
                seedConversation(db, cid)
                val t = container.persistentTaskScheduler.enqueue(
                    conversationId = cid, draftText = "整理资料", title = "工具组$i",
                    attachmentRefsJson = "[]", toolGroupsJson = bad,
                )
                val after = runScheduledAndAwait(container, t)
                assertTrue("工具组配置非法 ($bad) 原因必须明确指出工具组错误：${after.reason}", after.reason.orEmpty().contains("工具组"))
                assertNull("工具组非法时不得退化为 whitelist=null 启动任务", container.taskCoordinator.tasks.value[cid])
            }

            for ((j, valid) in listOf("[]", "[\"workspace_files\"]").withIndex()) {
                val cid = "b26-ok-$j"
                seedConversation(db, cid)
                val t = container.persistentTaskScheduler.enqueue(cid, "正常工具组任务", "对照", attachmentRefsJson = "[]", toolGroupsJson = valid)
                val after = runScheduledAndAwait(container, t)
                assertFalse("合法工具组 ($valid) 不应被判工具组非法：${after.reason}", after.reason.orEmpty().contains("工具组配置") || after.reason.orEmpty().contains("工具组 JSON"))
            }
        } finally {
            settings.setDemoMode(prevDemo)
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug28_scheduledTaskFailureNeverChangesUserCurrentBranch(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        try {
            container.recovered.await()
            assertNull(container.apiKeyStore.load())
            settings.setDemoMode(false)

            // Case A: missing attachment ref on branchLeafId=m-leafA while user views m-leafB
            val cid1 = "b28-c1"
            db.conversationDao().insert(ConversationEntity(cid1, "分支保持1", "m-leafB1", "deepseek-flash", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m-root1", cid1, null, MessageRoles.USER, "根问题", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("m-leafA1", cid1, "m-root1", MessageRoles.USER, "分支A提问", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("m-leafB1", cid1, "m-root1", MessageRoles.USER, "分支B提问", createdAt = 3L, status = "COMPLETED"),
                ),
            )
            val t1 = container.persistentTaskScheduler.enqueue(
                conversationId = cid1, draftText = "阅读附件", title = "缺附件任务",
                attachmentRefsJson = """["nonexistent-attachment-id-xyz"]""", branchLeafId = "m-leafA1",
            )
            runScheduledAndAwait(container, t1)
            assertEquals("附件缺失启动失败时用户当前分支必须保持 m-leafB1 不变", "m-leafB1", db.conversationDao().get(cid1)!!.currentLeafId)
            assertNull("未启动的定时任务不得写入 TaskCoordinator 运行状态", container.taskCoordinator.tasks.value[cid1])

            // Case B: empty draft + no attachments -> planTurn fails validation
            val cid2 = "b28-c2"
            db.conversationDao().insert(ConversationEntity(cid2, "分支保持2", "m-leafB2", "deepseek-flash", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m-root2", cid2, null, MessageRoles.USER, "根问题", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("m-leafA2", cid2, "m-root2", MessageRoles.USER, "分支A提问", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("m-leafB2", cid2, "m-root2", MessageRoles.USER, "分支B提问", createdAt = 3L, status = "COMPLETED"),
                ),
            )
            val t2 = container.persistentTaskScheduler.enqueue(
                conversationId = cid2, draftText = "", title = "空草稿任务",
                attachmentRefsJson = "[]", branchLeafId = "m-leafA2",
            )
            runScheduledAndAwait(container, t2)
            assertEquals("构建计划失败时用户当前分支必须保持 m-leafB2 不变", "m-leafB2", db.conversationDao().get(cid2)!!.currentLeafId)
        } finally {
            settings.setDemoMode(prevDemo)
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug27_startRejectedAndBudgetBlockedDoNotCountAsExecutionFailures(): Unit = runBlocking {
        val db = newDb()
        val ws = newWs("b27-count")
        var executorCalls = 0
        try {
            seedRunWithUser(db, "run-b27", "c-b27", "u-b27", "补缺原任务")
            var stubStatus = "START_REJECTED"
            val manager = RunAcceptanceManager(
                db = db, workspaceProvider = { _ -> ws },
                runMissingExecutor = { _ -> executorCalls++; MissingRunExecOutcome(stubStatus, null, "未真正发起模型执行") },
            )
            manager.declareExpectations(
                "run-b27", listOf(ExpectedArtifactSpec("缺失报告", "never.md", "MD", listOf("必填词"))),
                workspaceRootPath = ws.root.absolutePath,
            )
            val r1 = manager.retryMissingItems("run-b27")
            assertFalse("START_REJECTED 未启动补缺，executed 必须为 false", r1.executed)
            assertEquals("未真正运行的尝试不得增加连续失败计数", 0, r1.summary.items.single().consecutiveFailures)

            stubStatus = "BUDGET_BLOCKED"
            val r2 = manager.retryMissingItems("run-b27")
            assertFalse("BUDGET_BLOCKED 未发起模型调用也不计执行失败", r2.executed)
            assertEquals(0, r2.summary.items.single().consecutiveFailures)

            // Not circuit-broken: third user trigger still allowed to attempt (reaches executor stub, not blocked by phantom count).
            stubStatus = "START_REJECTED"
            manager.retryMissingItems("run-b27")
            assertEquals("连续未启动拒绝不得触发失败熔断屏蔽后续用户重试", 3, executorCalls)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug29_staleRunCancelNeverStopsNewRunOnSameConversation(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            container.recovered.await()
            val cid = "c-race-ab"
            seedConversation(db, cid, "m-root")
            val gateA = CompletableDeferred<Unit>()
            val modelAStarted = CompletableDeferred<Unit>()
            val modelBStarted = CompletableDeferred<Unit>()
            val bCancelled = AtomicBoolean(false)
            val calls = AtomicInteger(0)
            val tc = fakeCoordinator(container, scope, calls) { _, n ->
                when (n) {
                    1 -> {
                        modelAStarted.complete(Unit)
                        gateA.await()
                        ModelResponse("任务 A 已完成回复")
                    }
                    else -> {
                        modelBStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (ce: CancellationException) {
                            bCancelled.set(true)
                            throw ce
                        }
                    }
                }
            }
            val conv0 = db.conversationDao().get(cid)!!
            val planA = planTurn(cid, conv0, db.messageDao().getByConversation(cid), emptyList(), "任务A内容", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
            val runA = tc.startTracked(planA) ?: throw AssertionError("A 应成功启动")
            withTimeout(5_000) { modelAStarted.await() }
            gateA.complete(Unit)
            assertTrue("任务 A 应正常完成", tc.awaitRun(runA, 15_000))
            withTimeout(5_000) { while (tc.busy(cid)) delay(20) }

            val convB = db.conversationDao().get(cid)!!
            val planB = planTurn(cid, convB, db.messageDao().getByConversation(cid), emptyList(), "任务B内容", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
            val runB = tc.startTracked(planB) ?: throw AssertionError("B 应成功启动")
            assertNotEquals(runA, runB)
            withTimeout(5_000) { modelBStarted.await() }
            assertTrue("B 正在运行中", tc.busy(cid))

            // Delayed cancellation/timeout belonging to ALREADY COMPLETED run A arrives now:
            val staleResult = tc.stopIfCurrent(cid, runA)
            delay(300)
            assertFalse("属于已结束任务 A 的取消操作必须返回 false 且不得作用于新任务 B", staleResult)
            assertFalse("新任务 B 的模型协程绝不能被旧任务 A 的取消打断", bCancelled.get())
            assertTrue("任务 B 必须继续保持运行状态", tc.busy(cid))

            // Sanity check: stopIfCurrent with B's OWN runId DOES stop B (handle works when intended).
            assertTrue("携带 B 自身 runId 的停止应命中 B", tc.stopIfCurrent(cid, runB))
            withTimeout(5_000) { while (tc.busy(cid)) delay(30) }
        } finally {
            scope.cancel()
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug30_pdfConfirmationRefusesVersionReplacedSinceDisplayed(): Unit = runBlocking {
        val db = newDb()
        val ws = newWs("b30-pdf")
        try {
            seedRunWithUser(db, "run-b30", "c-b30", "u-b30", "生成 PDF 报告")
            val pdf = File(ws.root, "report.pdf")
            writePdf(pdf, "Version A read by the user with lanthanide content")
            val manager = RunAcceptanceManager(db = db, workspaceProvider = { _ -> ws }, runMissingExecutor = { MissingRunExecOutcome("COMPLETED") })
            val s = manager.declareExpectations(
                "run-b30", listOf(ExpectedArtifactSpec("报告 PDF", "report.pdf", "PDF", listOf("镧系收缩"))),
                workspaceRootPath = ws.root.absolutePath,
            )
            val item0 = s.items.single()
            assertEquals("CONTENT_UNVERIFIED", item0.status)
            assertNotNull(item0.actualSha256)

            // Background task replaces PDF with version B AFTER item was verified/displayed to user, before user clicks confirm.
            writePdf(pdf, "Version B replaced behind the user's back completely different bytes")
            val res = runCatching { manager.confirmWorkspaceContentItem(item0.id, true) }
            assertTrue("PDF 自展示/查看版本后已被替换时必须拒绝确认（不能重读当前哈希直接确认新版本）", res.isFailure)
            val row = db.runAcceptanceDao().getItem(item0.id)!!
            assertNull("拒绝确认后 userConfirmedAt 必须保持为空", row.userConfirmedAt)
            assertNotEquals(RunArtifactStatuses.DELIVERED, row.status)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }

    @Test
    fun bug31_draftRestoreMissingAttachmentShowsExplicitWarningAndKeepsAvailable(): Unit = runBlocking {
        val db = newDb()
        val container = AppContainer(context, db)
        var vm: ChatViewModel? = null
        val createdFiles = mutableListOf<File>()
        try {
            container.recovered.await()
            val cid = "draft-missing-conv"
            val keepFiles = (1..2).map { File(context.cacheDir, "paper$it-real-${UUID.randomUUID()}.txt").apply { writeText("real file $it") } }
            val toDeleteFiles = listOf(
                File(context.cacheDir, "paper3-missing-${UUID.randomUUID()}.pdf").apply { writeText("del3") },
                File(context.cacheDir, "paper4-missing-${UUID.randomUUID()}.pdf").apply { writeText("del4") },
                File(context.cacheDir, "paper5-missing-${UUID.randomUUID()}.pdf").apply { writeText("del5") },
            )
            createdFiles.addAll(keepFiles)
            createdFiles.addAll(toDeleteFiles)
            val all = (keepFiles + toDeleteFiles).mapIndexed { idx, f ->
                AttachmentEntity(
                    id = "draft-att-$idx", conversationId = "", messageId = "", fileId = "draft-att-$idx",
                    fileName = if (idx < 2) "keep$idx.txt" else "paper${idx + 1}.pdf",
                    sizeBytes = f.length(), localPath = f.absolutePath, isImage = false, createdAt = 1L,
                )
            }
            container.persistentDraftStore.save(cid, "已保存的草稿正文内容", all, null)
            toDeleteFiles.forEach { it.delete() }

            vm = ChatViewModel(container, cid, fresh = false)
            withTimeout(5_000) { while (vm.draft.value != "已保存的草稿正文内容") delay(30) }
            delay(250)
            assertEquals("存在的 2 个草稿附件应正常恢复", 2, vm.staged.value.size)
            val warn = vm.localError.value.orEmpty()
            assertTrue("发送前必须显式提示草稿缺失附件及文件名（不能静默只剩 2 个）：warn=$warn", warn.contains("paper3.pdf") && warn.contains("3"))
        } finally {
            vm?.viewModelScope?.cancel()
            container.appScope.cancel()
            db.close()
            createdFiles.forEach { it.delete() }
        }
    }

    @Test
    fun bug32_redeclareIdenticalExpectationsPreservesPdfConfirmationWhenFileUnchanged(): Unit = runBlocking {
        val db = newDb()
        val ws = newWs("b32-redeclare")
        try {
            seedRunWithUser(db, "run-b32", "c-b32", "u-b32", "生成 PDF")
            val pdf = File(ws.root, "report.pdf")
            writePdf(pdf, "PDF version that user confirmed")
            val spec = ExpectedArtifactSpec("PDF 报告", "report.pdf", "PDF", listOf("正文要求"))
            val manager = RunAcceptanceManager(db = db, workspaceProvider = { _ -> ws }, runMissingExecutor = { MissingRunExecOutcome("COMPLETED") })
            manager.declareExpectations("run-b32", listOf(spec), workspaceRootPath = ws.root.absolutePath)

            val row = db.runAcceptanceDao().getItems("run-b32").single()
            val sha = sha(pdf.readBytes())
            db.runAcceptanceDao().updateItem(row.copy(userConfirmedAt = System.currentTimeMillis(), actualSha256 = sha))
            val confirmed = manager.verifyRun("run-b32")
            assertEquals(RunArtifactStatuses.DELIVERED, confirmed.items.single().status)

            val redeclared = manager.declareExpectations("run-b32", listOf(spec), workspaceRootPath = ws.root.absolutePath)
            assertEquals("文件哈希与验收条件均未变化时重声明不得清除 PDF 人工确认结果", RunArtifactStatuses.DELIVERED, redeclared.items.single().status)
            assertNotNull(redeclared.items.single().actualSha256)
            assertNotNull(redeclared.items.single().userConfirmedAt)
        } finally {
            db.close()
            ws.root.deleteRecursively()
        }
    }
}
