package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.budget.AttemptContextElement
import com.example.dalyoko.data.budget.PriceCalculator
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.budget.isBudgetRelatedErrorText
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.trial.BranchExecResult
import com.example.dalyoko.harness.trial.TrialManager
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private data class V84HttpRec(val method: String, val path: String, val body: String)

private class V84LoopbackServer {
    private val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val openSockets = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    val requests = CopyOnWriteArrayList<V84HttpRec>()
    val baseUrl: String get() = "http://127.0.0.1:${ss.localPort}/"

    private val acceptThread = thread(name = "v84-http-accept", isDaemon = true) {
        while (running.get()) {
            val s = try { ss.accept() } catch (_: Exception) { break }
            openSockets.add(s)
            thread(name = "v84-http-conn", isDaemon = true) {
                try { handle(s) } catch (_: Exception) {
                } finally {
                    openSockets.remove(s)
                    runCatching { s.close() }
                }
            }
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 20_000
        val input = s.getInputStream()
        val head = ByteArrayOutputStream()
        val win = IntArray(4) { -1 }
        while (true) {
            val b = input.read()
            if (b < 0) return
            head.write(b)
            win[0] = win[1]; win[1] = win[2]; win[2] = win[3]; win[3] = b
            if (win[0] == '\r'.code && win[1] == '\n'.code && win[2] == '\r'.code && win[3] == '\n'.code) break
            if (head.size() > 64 * 1024) return
        }
        val lines = head.toString(Charsets.ISO_8859_1.name()).split("\r\n")
        val first = lines.firstOrNull().orEmpty().split(" ")
        val method = first.getOrElse(0) { "GET" }
        val path = first.getOrElse(1) { "/" }
        var len = 0L
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx <= 0) continue
            if (lines[i].substring(0, idx).trim().equals("content-length", ignoreCase = true)) {
                len = lines[i].substring(idx + 1).trim().toLongOrNull() ?: 0L
            }
        }
        val bodyBytes = ByteArrayOutputStream()
        var rem = len
        val buf = ByteArray(16 * 1024)
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n < 0) break
            bodyBytes.write(buf, 0, n)
            rem -= n
        }
        requests.add(V84HttpRec(method, path, bodyBytes.toByteArray().toString(Charsets.UTF_8)))
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"收到\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":4,\"total_tokens\":16}}\n\n" +
            "data: [DONE]\n\n"
        val outBytes = sse.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(outBytes)
        out.flush()
    }

    fun close() {
        running.set(false)
        runCatching { ss.close() }
        synchronized(openSockets) { openSockets.toList().forEach { runCatching { it.close() } } }
    }
}

@RunWith(AndroidJUnit4::class)
class V84SendSafetyAndBudgetInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun newTextAtt(cid: String, name: String, text: String): Pair<File, AttachmentEntity> {
        val f = File(File(context.cacheDir, "drafts").apply { mkdirs() }, "$name-${UUID.randomUUID().toString().take(6)}.txt")
        f.writeText(text, Charsets.UTF_8)
        val att = AttachmentEntity(
            id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "local",
            fileName = name, mimeType = "text/plain", sizeBytes = f.length(), localPath = f.absolutePath,
            createdAt = System.currentTimeMillis(),
        )
        return f to att
    }

    private suspend fun restoreSharedSettings(
        c: AppContainer,
        prevDemo: Boolean,
        prevPerm: AgentPermissionMode,
        prevProvider: String,
        prevModel: String,
        prevTaskBudget: Long? = null,
        prevStrict: Boolean? = null,
    ) {
        val s = c.settingsStore
        runCatching { s.setDemoMode(prevDemo) }
        runCatching { s.setPermissionMode(prevPerm) }
        runCatching { s.selectActiveProvider(prevProvider, prevModel) }
        if (prevTaskBudget != null) runCatching { s.setTaskBudgetMicros(prevTaskBudget) }
        if (prevStrict != null) runCatching { s.setStrictBudgetMode(prevStrict) }
    }

    @Test
    fun a03_shortTextDirectWhileAttachmentAutoEditAndRetryShowReviewAndConfirmCancel() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        var vm: ChatViewModel? = null
        var tmp: File? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                        ModelResponse("离线合成回复")
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            suspend fun awaitIdle() {
                withTimeout(8_000) { while (model.busy.value || coord.busy(cid)) delay(40) }
                delay(100)
            }

            withTimeout(5_000) { while (model.permissionMode.value != AgentPermissionMode.CHAT) delay(30) }

            model.draft.value = "普通短聊天直接发"
            model.prepare()
            withTimeout(15_000) {
                while (db.messageDao().getByConversation(cid).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 1) delay(60)
            }
            awaitIdle()
            assertNull(model.pendingReview.value)
            assertNull(model.localError.value)
            assertEquals(1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })

            val (f, att) = newTextAtt(cid, "复核附件", "附件内容用于复核卡测试")
            tmp = f
            model.draft.value = "带附件提问"
            model.staged.value = listOf(att)
            awaitIdle()
            model.prepare()
            withTimeout(5_000) { while (model.pendingReview.value == null) delay(40) }
            awaitIdle()
            val rev1 = model.pendingReview.value!!
            assertTrue(rev1.reasons.any { it.contains("附件") })
            assertEquals("复核前不得提交用户消息", 1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
            assertEquals("带附件提问", model.draft.value)
            assertEquals(1, model.staged.value.size)
            model.cancelPendingReview()
            withTimeout(5_000) { while (db.sendSnapshotDao().get(rev1.snapshotId) != null || model.pendingReview.value != null) delay(40) }
            assertEquals("取消复核后草稿保留", "带附件提问", model.draft.value)
            assertEquals("取消复核后附件保留", 1, model.staged.value.size)

            awaitIdle()
            model.prepare()
            withTimeout(5_000) { while (model.pendingReview.value == null) delay(40) }
            awaitIdle()
            model.confirmPendingReview()
            withTimeout(15_000) {
                while (
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } < 2 ||
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 2
                ) delay(60)
            }
            awaitIdle()
            assertNull(model.pendingReview.value)
            assertEquals("", model.draft.value)
            assertTrue(model.staged.value.isEmpty())

            s.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            withTimeout(5_000) { while (model.permissionMode.value != AgentPermissionMode.AUTO_EDIT) delay(30) }
            model.draft.value = "自动权限短文本"
            awaitIdle()
            model.prepare()
            withTimeout(5_000) { while (model.pendingReview.value == null) delay(40) }
            awaitIdle()
            assertTrue(model.pendingReview.value!!.reasons.any { it.contains("自动编辑") })
            model.cancelPendingReview()
            withTimeout(5_000) { while (model.pendingReview.value != null) delay(20) }

            val u1 = db.messageDao().getByConversation(cid).first { it.role == MessageRoles.USER }
            awaitIdle()
            model.prepare(retry = u1)
            withTimeout(5_000) { while (model.pendingReview.value == null) delay(40) }
            assertTrue(model.pendingReview.value!!.reasons.any { it.contains("重试") })
            model.cancelPendingReview()
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel)
            runCatching { tmp?.delete() }
            delay(200)
            db.close()
        }
        Unit
    }

    @Test
    fun b01_b02_readOnlyProjectionHasAttachmentsSystemAndToolsAndSnapshotFreezesBudgetPool() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val s = c.settingsStore
        val prevTaskBudget = s.budgetConfigSnapshot().limits.taskLimitMicros
        var tmp: File? = null
        try {
            c.recovered.await()
            val cid = UUID.randomUUID().toString()
            val (f, att) = newTextAtt(cid, "预算附件.txt", "催化实验数据段落。".repeat(300))
            tmp = f
            val planWith = planTurn(
                cid, null, emptyList(), emptyList(), "总结附件", listOf(att), "deepseek-flash", "off", true,
                permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val planNo = planTurn(
                cid, null, emptyList(), emptyList(), "总结附件", emptyList(), "deepseek-flash", "off", true,
                permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            assertTrue(planWith.selectedFiles.isNotEmpty())
            val (msgsWith, specsWith) = buildReadOnlyRequestProjection(c, planWith)
            val (msgsNo, _) = buildReadOnlyRequestProjection(c, planNo)
            assertTrue("任务模式只读投影须包含完整系统提示", msgsWith.first().role == AgentRole.SYSTEM && msgsWith.first().content.isNotBlank())
            assertTrue(specsWith.isNotEmpty())
            assertTrue("只读投影须把附件纳入实际请求消息差异", msgsWith != msgsNo)

            val prevWith = c.budgetGate.previewEstimate(
                messages = msgsWith, tools = specsWith, model = planWith.actualModel,
                providerProfileId = DEEPSEEK_PROFILE_ID, host = "api.deepseek.com",
                providerType = "DEEPSEEK", defaultMaxTokens = 4096, poolKey = null,
            )
            assertTrue(prevWith.estimate.upperInputTokens > 0L)

            val snap = c.sendSnapshotManager.createFromPlan(planWith)
            assertNotNull(snap.budgetLimitMicros)
            assertEquals(prevTaskBudget, snap.budgetLimitMicros)
            assertTrue(snap.estimatedInputTokens > 0L)
            val poolSummaryBefore = c.budgetGate.getPoolSummary("task:user:${planWith.user.id}")
            assertEquals(snap.budgetLimitMicros, poolSummaryBefore.limitMicros)

            s.setTaskBudgetMicros(prevTaskBudget * 5)
            val poolSummaryAfterRaise = c.budgetGate.getPoolSummary("task:user:${planWith.user.id}")
            assertEquals("已创建任务池的限额不得随后调高全局预算自动膨胀", snap.budgetLimitMicros, poolSummaryAfterRaise.limitMicros)
        } finally {
            runCatching { s.setTaskBudgetMicros(prevTaskBudget) }
            runCatching { tmp?.delete() }
            db.close()
        }
        Unit
    }

    @Test
    fun a05_persistentTaskDemoSwitchBlockedWithZeroRunsAndExplicitRebindRefreshesEnv() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        var vm: ChatViewModel? = null
        var taskId: String? = null
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "持久任务演示测试会话", null, "deepseek-flash", 1L, 1L))
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            val model = ChatViewModel(c, cid, fresh = true)
            vm = model
            model.draft.value = "离线演示里排入的持久任务"
            model.enqueueCurrentDraftToPersistentSchedule()
            var task = withTimeout(10_000) {
                var found = c.database.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid && it.snapshotId != null }
                while (found == null) {
                    delay(80)
                    found = c.database.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid && it.snapshotId != null }
                }
                found
            }
            taskId = task.id
            assertEquals(ScheduleStates.PENDING_CONFIRM, task.state)

            // Exact review A05 scenario: demo enqueue -> demo off -> confirm must NOT hit real API.
            s.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(30) }
            assertTrue(c.persistentTaskScheduler.confirmAndRun(task.id))
            task = withTimeout(15_000) {
                var t = c.database.scheduledTaskDao().get(task.id)!!
                while (t.state == ScheduleStates.RUNNING || t.state == ScheduleStates.PENDING_CONFIRM) {
                    delay(80)
                    t = c.database.scheduledTaskDao().get(task.id)!!
                }
                t
            }
            assertEquals(ScheduleStates.RESULT_REVIEW, task.state)
            assertTrue("原因须说明环境变化：${task.reason}", task.reason.orEmpty().contains("环境") || task.reason.orEmpty().contains("演示"))
            assertEquals("演示切真实后确认持久任务绝不能产生任何运行记录", 0, db.agentRunDao().observeAll().first().count { it.conversationId == cid })
            assertEquals(0, db.messageDao().getByConversation(cid).size)

            val rebound = c.rebindScheduledTaskSnapshot(task.id)
            assertTrue(rebound)
            val taskAfterRebind = db.scheduledTaskDao().get(task.id)!!
            assertEquals(ScheduleStates.PENDING_CONFIRM, taskAfterRebind.state)
            assertTrue(taskAfterRebind.reason.orEmpty().contains("重新绑定"))
            assertEquals(false, db.sendSnapshotDao().get(taskAfterRebind.snapshotId!!)!!.demoMode)

            // Provider/model record mismatch guard.
            db.scheduledTaskDao().upsert(taskAfterRebind.copy(model = "different-model-from-snapshot"))
            assertTrue(c.persistentTaskScheduler.confirmAndRun(task.id))
            val taskAfterMismatch = withTimeout(15_000) {
                var t = db.scheduledTaskDao().get(task.id)!!
                while (t.state == ScheduleStates.RUNNING || t.state == ScheduleStates.PENDING_CONFIRM) {
                    delay(80)
                    t = db.scheduledTaskDao().get(task.id)!!
                }
                t
            }
            assertEquals(ScheduleStates.RESULT_REVIEW, taskAfterMismatch.state)
            assertTrue(taskAfterMismatch.reason.orEmpty().contains("不一致") || taskAfterMismatch.reason.orEmpty().contains("模型"))
            assertEquals(0, db.agentRunDao().observeAll().first().count { it.conversationId == cid })
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            taskId?.let { tid -> runCatching { c.persistentTaskScheduler.deleteTask(tid) } }
            runCatching { File(c.context.filesDir, "scheduled-drafts").listFiles()?.forEach { dir -> dir.deleteRecursively() } }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel)
            delay(200)
            db.close()
        }
        Unit
    }

    @Test
    fun a06_trialFreezesModelProfileAndDemoAndRefusesDemoFlipWithoutModelCall() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val wsDir = File(context.cacheDir, "v84-trial-ws-$tag")
        val workDir = File(context.cacheDir, "v84-trial-work-$tag")
        val resDir = File(context.cacheDir, "v84-trial-res-$tag")
        val ws = WorkspaceFiles(wsDir)
        val demoFlag = AtomicBoolean(true)
        val prof = AtomicReference("profA")
        val mdl = AtomicReference("modelA")
        data class ExecRec(val side: String, val model: String, val pid: String, val demo: Boolean?)
        val recs = CopyOnWriteArrayList<ExecRec>()
        try {
            db.conversationDao().insert(ConversationEntity("src-$tag", "来源会话", "m1-$tag", "modelA", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1-$tag", "src-$tag", null, MessageRoles.USER, "共同起点", createdAt = 1L, status = "COMPLETED"))
            ws.restoreBytes("base.txt", "基准内容".toByteArray(Charsets.UTF_8))

            val manager = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { branch, plan, _ ->
                    recs.add(ExecRec(branch.side, plan.preferredModel, plan.providerProfileId, plan.expectedDemoMode))
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "r-${branch.side}", summary = "done")
                },
                trialWorkRootProvider = { workDir },
                trialResultRootProvider = { resDir },
                profileIdProvider = { prof.get() },
                modelProvider = { mdl.get() },
                demoWorkspaceProvider = { ws },
                demoModeProvider = { demoFlag.get() },
                baseUrlProvider = { pid -> if (pid == "profA") "https://a.example.com/v1/" else "https://b.example.com/v1/" },
                credentialVersionProvider = { pid -> "cv-$pid" },
            )
            val (group, branches) = manager.createTrialGroup("src-$tag", "m1-$tag", "冻结对比", 5_000_000L, "A 指令", "B 指令")
            prof.set("profB")
            mdl.set("modelB")

            manager.executeBranch(group.id, branches.first { it.side == "A" }.id)
            assertEquals(1, recs.size)
            assertEquals("modelA", recs.single().model)
            assertEquals("profA", recs.single().pid)
            assertEquals(true, recs.single().demo)

            demoFlag.set(false)
            val failedB = manager.executeBranch(group.id, branches.first { it.side == "B" }.id)
            assertEquals(TrialStatuses.FAILED, failedB.status)
            assertTrue(failedB.error.orEmpty().contains("演示环境"))
            assertEquals("演示状态翻转后分支 B 不得发起任何模型执行（0 次调用）", 1, recs.size)
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
            workDir.deleteRecursively()
            resDir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun a07_runEnvStepPersistedAndGapFillUsesOriginalPermissionNotLaterLoosenedGlobal() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val cid = "c-a07-$tag"
        val wsDir = File(context.cacheDir, "v84-a07-ws-$tag")
        val ws = WorkspaceFiles(wsDir)
        val globalMode = AtomicReference(AgentPermissionMode.AUTO_EDIT)
        val demoFlagForProvider = AtomicBoolean(true)
        var coord: TaskCoordinator? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            s.setPermissionMode(AgentPermissionMode.ASK)
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            wsDir.mkdirs()

            val tc = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                        ModelResponse("原任务已完成，仅生成一半文件")
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            coord = tc
            val origPlan = planTurn(
                cid, null, emptyList(), emptyList(), "生成报告文件", emptyList(), "deepseek-flash", "off", true,
                permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(expectedDemoMode = true, budgetPoolKey = "pool-a07-$tag")
            assertTrue(tc.start(origPlan))
            val origRun = withTimeout(15_000) {
                var r = db.agentRunDao().getLatestForConversation(cid)
                while (r == null || r.status == RunStatuses.RUNNING || tc.busy(cid)) {
                    delay(60)
                    r = db.agentRunDao().getLatestForConversation(cid)
                }
                r
            }!!
            assertEquals(RunStatuses.COMPLETED, origRun.status)
            val runEnvStep = db.agentRunDao().getSteps(origRun.id).lastOrNull { it.kind == "RUN_ENV" }
            assertNotNull("原任务启动时必须持久化 RUN_ENV 权限快照", runEnvStep)
            assertEquals("ask", JSONObject(runEnvStep!!.detail).getString("permissionMode"))
            assertEquals(true, JSONObject(runEnvStep.detail).getBoolean("demoMode"))

            // Later global permission loosened to AUTO_EDIT; declareExpectations must still bind original ASK from RUN_ENV.
            s.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            val capturedPlans = CopyOnWriteArrayList<TurnPlan>()
            val manager = RunAcceptanceManager(
                db = db,
                workspaceProvider = { ws },
                runMissingExecutor = { plan ->
                    capturedPlans.add(plan)
                    MissingRunExecOutcome("COMPLETED", "retry-${capturedPlans.size}")
                },
                currentPermissionModeProvider = { globalMode.get() },
                demoModeActiveProvider = { demoFlagForProvider.get() },
            )
            val declared = manager.declareExpectations(
                origRun.id, listOf(ExpectedArtifactSpec("缺失报告", "missing-a07.md", "MD", listOf("催化剂"))),
            )
            assertEquals("ask", declared.spec.permissionMode)
            assertEquals("原任务演示环境须随 RUN_ENV 保留", true, declared.spec.preferDemo)

            val r1 = manager.retryMissingItems(origRun.id, userTriggered = true)
            assertTrue(r1.executed)
            assertEquals(1, capturedPlans.size)
            assertEquals(AgentPermissionMode.ASK, capturedPlans.single().permissionMode)
            assertEquals(AgentPermissionMode.ASK, capturedPlans.single().permissionCeiling)
            assertEquals(true, capturedPlans.single().expectedDemoMode)

            // Tightened current global permission (PLAN) intersects original ASK -> PLAN, refuse without model call or failure count.
            globalMode.set(AgentPermissionMode.PLAN)
            val beforeCount = db.runAcceptanceDao().getItems(origRun.id).single().consecutiveFailures
            val r2 = manager.retryMissingItems(origRun.id, userTriggered = true)
            assertFalse(r2.executed)
            assertTrue(r2.reason.contains("交集"))
            assertEquals(1, capturedPlans.size)
            assertEquals(beforeCount, db.runAcceptanceDao().getItems(origRun.id).single().consecutiveFailures)

            // Demo environment flip must force review (refuse without model call), even in AUTO_EDIT global.
            globalMode.set(AgentPermissionMode.AUTO_EDIT)
            demoFlagForProvider.set(false)
            val r3 = manager.retryMissingItems(origRun.id, userTriggered = true)
            assertFalse(r3.executed)
            assertTrue(r3.reason.contains("环境"))
            assertEquals(1, capturedPlans.size)

            // Missing historical authorization defaults to ASK, never AUTO_EDIT.
            val legacyRunId = "legacy-run-$tag"
            val legacyCid = "legacy-conv-$tag"
            db.conversationDao().insert(ConversationEntity(legacyCid, "旧任务", "u-leg-$tag", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("u-leg-$tag", legacyCid, null, MessageRoles.USER, "旧提问", createdAt = 1L, status = "COMPLETED"))
            db.agentRunDao().insert(AgentRunEntity(legacyRunId, legacyCid, "u-leg-$tag", "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            val legacySpec = manager.declareExpectations(legacyRunId, listOf(ExpectedArtifactSpec("旧缺失", "legacy.md", "MD")))
            assertEquals(AgentPermissionMode.ASK.storageKey, legacySpec.spec.permissionMode)
        } finally {
            runCatching { coord?.clearError(cid) }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel)
            wsDir.deleteRecursively()
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun b06_b07_b08_maxRequestsStructuredCodeCorruptSnapshotAndConfirmedAmountAndCacheTokens() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val prevStrict = s.budgetConfigSnapshot().limits.strictMode
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val cid = "c-b06-$tag"
        val wsDir = File(context.cacheDir, "v84-b06-ws-$tag")
        val ws = WorkspaceFiles(wsDir)
        val modelCalls = AtomicInteger(0)
        var coord: TaskCoordinator? = null
        try {
            c.recovered.await()
            s.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(30) }
            s.setStrictBudgetMode(false)
            s.setPermissionMode(AgentPermissionMode.ASK)
            wsDir.mkdirs()

            val poolKey = "pool-maxreq-$tag"
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity(poolKey, 50_000_000L, 1, 1L, 1L))
            val fakeModel = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    return c.budgetGate.withAttempt(
                        baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                        model = "deepseek-flash", messages = request.messages, tools = request.tools,
                        defaultMaxTokens = 0, minOutputTokens = 64,
                    ) {
                        val callNo = modelCalls.incrementAndGet()
                        val resp = if (callNo == 1) {
                            ModelResponse("", listOf(ToolCall("tc-$tag", "files_list", "{}")))
                        } else {
                            ModelResponse("第二次模型回复不应到达")
                        }
                        com.example.dalyoko.data.budget.AttemptResult(resp, """{"prompt_tokens":10,"completion_tokens":5}""", false)
                    }
                }
            }
            val tc = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> fakeModel },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { listOf(FileListTool { ws }) },
            )
            coord = tc
            val plan = planTurn(
                cid, null, emptyList(), emptyList(), "列出文件并总结", emptyList(), "deepseek-flash", "off", true,
                permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(budgetPoolKey = poolKey, expectedDemoMode = false)
            assertTrue(tc.start(plan))
            val run = withTimeout(15_000) {
                var r = db.agentRunDao().getLatestForConversation(cid)
                while (r == null || r.status == RunStatuses.RUNNING || tc.busy(cid)) {
                    delay(60)
                    r = db.agentRunDao().getLatestForConversation(cid)
                }
                r
            }!!
            assertEquals(RunStatuses.FAILED, run.status)
            assertEquals("请求次数上限阻断第二次模型调用前不得进入模型", 1, modelCalls.get())
            assertTrue("错误须带结构化预算码：${run.error}", run.error.orEmpty().contains("[BUDGET:MAX_REQUESTS]"))
            assertTrue(isBudgetRelatedErrorText(run.error))

            // B07 corrupt price snapshot stays PENDING_REVIEW; confirmed amount settles and preserves reservation.
            val rule = PriceRule(
                ruleId = "r-$tag", providerMatch = "deepseek", modelPattern = "deepseek-*", currency = "CNY",
                cacheHitMicrosPerMillion = 200_000L, cacheMissMicrosPerMillion = 2_000_000L,
                cacheWriteMicrosPerMillion = 0L, outputMicrosPerMillion = 8_000_000L,
            )
            fun entry(id: String, snapJson: String) = UsageLedgerEntryEntity(
                attemptId = id, logicalRequestId = "lr-$id", parentAttemptId = null, poolKey = poolKey,
                runId = run.id, conversationId = cid, workspaceKey = "default", kind = "MAIN",
                providerProfileId = "deepseek", providerLabel = "DeepSeek", baseUrl = "https://api.deepseek.com/",
                endpointHost = "api.deepseek.com", model = "deepseek-flash", currency = "CNY",
                pricingStatus = PricingStatuses.PRICED, settlementState = SettlementStates.PENDING_REVIEW,
                promptTokens = 100L, cacheHitTokens = 10L, cacheMissTokens = 90L, cacheWriteTokens = 0L,
                completionTokens = 20L, reasoningTokens = 0L, originalAmountMicros = null, settledCostMicros = null,
                reservedCostMicros = 50_000L, maxTokensReserved = 512, dayKey = today(),
                priceSnapshotJson = snapJson, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = null,
            )
            db.budgetDao().insertEntryIgnore(entry("att-corrupt-$tag", "{broken-json"))
            assertFalse(c.budgetGate.reconcileAttempt("att-corrupt-$tag", """{"prompt_tokens":100,"completion_tokens":20}"""))
            val stillPending = db.budgetDao().getEntry("att-corrupt-$tag")!!
            assertEquals(SettlementStates.PENDING_REVIEW, stillPending.settlementState)
            assertEquals(50_000L, stillPending.reservedCostMicros)

            assertTrue(c.budgetGate.reconcileConfirmedAmount("att-corrupt-$tag", 1_234_500L, null))
            val confirmed = db.budgetDao().getEntry("att-corrupt-$tag")!!
            assertEquals(SettlementStates.SETTLED, confirmed.settlementState)
            assertEquals(1_234_500L, confirmed.settledCostMicros)
            assertEquals("原预留金额字段须保留", 50_000L, confirmed.reservedCostMicros)

            // B08 cache breakdown token fields priced from snapshot.
            db.budgetDao().insertEntryIgnore(entry("att-cache-$tag", PriceCalculator.snapshotJson(rule)))
            val okCache = c.budgetGate.reconcileAttempt(
                "att-cache-$tag",
                """{"prompt_tokens":350,"prompt_cache_hit_tokens":100,"prompt_cache_miss_tokens":200,"prompt_cache_write_tokens":50,"completion_tokens":40}""",
            )
            assertTrue(okCache)
            val settled = db.budgetDao().getEntry("att-cache-$tag")!!
            assertEquals(100L, settled.cacheHitTokens)
            assertEquals(200L, settled.cacheMissTokens)
            assertEquals(50L, settled.cacheWriteTokens)
            assertEquals(40L, settled.completionTokens)
            assertEquals(350L, settled.promptTokens)
            assertEquals(PriceCalculator.cnyMicros(rule, com.example.dalyoko.data.budget.ParsedUsage(100L, 200L, 50L, 40L, 0L)), settled.settledCostMicros)
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel, prevStrict = prevStrict)
            wsDir.deleteRecursively()
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun a10_demoAndFormalSkillListAndSlashBodyAreIsolatedAcrossDemoToggle() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val tag = UUID.randomUUID().toString().replace("-", "").take(6).lowercase(Locale.US)
        val skillName = "v84sk$tag"
        val appWs = WorkspaceFiles.appWorkspace()
        val demoWs = WorkspaceFiles.demoWorkspace()
        val cid = "c-a10-$tag"
        var vm: ChatViewModel? = null
        val capturedPrompts = CopyOnWriteArrayList<String>()
        try {
            c.recovered.await()
            appWs.restoreBytes("skills/$skillName/SKILL.md", "---\ndescription: 正式区技能描述$tag\n---\n正式区技能正文REAL_ONLY_$tag\n".toByteArray(Charsets.UTF_8))
            demoWs.restoreBytes("skills/$skillName/SKILL.md", "---\ndescription: 演示区技能描述$tag\n---\n演示区技能正文DEMO_ONLY_$tag\n".toByteArray(Charsets.UTF_8))

            s.setPermissionMode(AgentPermissionMode.CHAT)
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, plan ->
                    capturedPrompts.add(plan.user.content)
                    object : ModelProvider {
                        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                            ModelResponse("技能已处理")
                    }
                },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            withTimeout(8_000) {
                while (model.skills.value.firstOrNull { it.name == skillName }?.description != "演示区技能描述$tag") {
                    delay(60)
                }
            }
            assertEquals("演示区技能描述$tag", WorkspaceSkills { c.resolveWorkspaceFor(true) }.listSkills().first { it.name == skillName }.description)
            assertEquals("正式区技能描述$tag", WorkspaceSkills { c.resolveWorkspaceFor(false) }.listSkills().first { it.name == skillName }.description)

            // Slash command in demo mode must inject demo skill body, never real body.
            model.runSkillCommand(skillName, "参数一")
            withTimeout(10_000) { while (capturedPrompts.isEmpty()) delay(50) }
            assertTrue(capturedPrompts.last().contains("DEMO_ONLY_$tag"))
            assertFalse(capturedPrompts.last().contains("REAL_ONLY_$tag"))
            withTimeout(10_000) { while (model.busy.value || coord.busy(cid)) delay(50) }

            // Switch demo off -> skill list refreshes to formal workspace skill.
            s.setDemoMode(false)
            withTimeout(8_000) {
                while (model.skills.value.firstOrNull { it.name == skillName }?.description != "正式区技能描述$tag") {
                    delay(60)
                }
            }
            assertEquals("正式区技能描述$tag", WorkspaceSkills { c.resolveWorkspaceFor(false) }.listSkills().first { it.name == skillName }.description)
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel)
            runCatching { File(appWs.root, "skills/$skillName").deleteRecursively() }
            runCatching { File(demoWs.root, "skills/$skillName").deleteRecursively() }
            delay(200)
            db.close()
        }
        Unit
    }

    @Test
    fun c07_newUnsavedChatModelSwitchMatchesActualHttpRequestModelField() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = V84LoopbackServer()
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val prevTaskBudget = s.budgetConfigSnapshot().limits.taskLimitMicros
        val cid = UUID.randomUUID().toString()
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            s.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            s.setDefaultModel("deepseek-flash")
            s.setTaskBudgetMicros(50_000_000L)
            c.apiKeyStore.save("sk-synthetic-c07", DEEPSEEK_PROFILE_ID)

            val api = DeepSeekApi(OkHttpClient(), server.baseUrl.toHttpUrl(), WireDialect.DEEPSEEK, c.budgetGate)
            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, plan -> DeepSeekModelProvider(api, "sk-synthetic-c07", plan.actualModel, plan.thinking) },
                loadKey = { "sk-synthetic-c07" },
                loadKeyForProfile = { "sk-synthetic-c07" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            // Fresh unsaved chat: user switches default model manually then sends first message.
            s.setDefaultModel("deepseek-reasoner")
            withTimeout(5_000) { while (model.defaultModel.value != "deepseek-reasoner") delay(30) }
            model.draft.value = "新会话切换模型后的第一条消息"
            model.prepare()
            withTimeout(15_000) {
                while (server.requests.isEmpty() || model.busy.value || db.messageDao().getByConversation(cid).none { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" }) delay(60)
            }
            val chatReq = server.requests.first { it.path.contains("chat/completions") }
            assertEquals("deepseek-reasoner", JSONObject(chatReq.body).getString("model"))
            val msgs = db.messageDao().getByConversation(cid)
            val userRow = msgs.first { it.role == MessageRoles.USER }
            assertEquals("deepseek-reasoner", userRow.model)
            assertEquals("deepseek-reasoner", db.agentRunDao().getLatestForConversation(cid)!!.modelId)
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { server.close() }
            runCatching { c.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel, prevTaskBudget)
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun a04_enqueueCapturesProviderAndModelAtClickAndB03_manualRetryReusesLogicalTaskPool() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        val cid2 = UUID.randomUUID().toString()
        var vm1: ChatViewModel? = null
        var vm2: ChatViewModel? = null
        var bigFile: File? = null
        val profileBId = "prof_b_a04_${UUID.randomUUID().toString().take(6)}"
        val poolKeys = CopyOnWriteArrayList<String?>()
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            s.setPermissionMode(AgentPermissionMode.CHAT)
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setDefaultModel("captured-model-at-click")

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, plan -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        poolKeys.add(currentCoroutineContext()[AttemptContextElement]?.meta?.poolKey)
                        return ModelResponse("回复-${plan.user.content.take(6)}")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )

            // A04: click enqueue on profile A with staged large-ish attachment, switch to profile B immediately after click.
            val vmA = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm1 = vmA
            withTimeout(5_000) { while (vmA.defaultModel.value != "captured-model-at-click") delay(30) }
            val (bf, batt) = newTextAtt(cid, "排队大附件", "q".repeat(1_500_000))
            bigFile = bf
            vmA.draft.value = "排队消息捕获点击时服务商"
            vmA.staged.value = listOf(batt)
            // Force the provider switch before the environment recheck, even on fast devices.
            val profB = ProviderProfile(profileBId, ProviderType.OPENAI_COMPAT, "切换目标B", "https://b-a04.example.com/v1/", "model-from-B")
            val switched = kotlinx.coroutines.CompletableDeferred<Unit>()
            com.example.dalyoko.ui.chat.afterEnqueueCopyBeforeRecheckHookForTest = { switched.await() }
            try {
                vmA.enqueueDraft()
                c.saveProfile(profB)
                c.selectProfile(profileBId)
                withTimeout(5_000) { vmA.activeProfile.first { it.id == profileBId } }
            } finally {
                switched.complete(Unit)
                com.example.dalyoko.ui.chat.afterEnqueueCopyBeforeRecheckHookForTest = null
            }

            val queuedSnapRow = withTimeout(10_000) {
                db.sendSnapshotDao().observeQueuedSnapshots(cid).first { list -> list.isNotEmpty() }.first()
            }
            val snapA = db.sendSnapshotDao().get(queuedSnapRow.id)!!
            assertEquals("排队快照必须绑定点击瞬间的服务商 A，绝不能混入稍后切换的服务商 B", DEEPSEEK_PROFILE_ID, snapA.providerProfileId)
            assertEquals("排队快照模型也必须是点击瞬间捕获的模型", "captured-model-at-click", snapA.model)

            // B03: manual retry of same user message must reuse logical task budget pool (isolated coordinator).
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            val poolKeysB = CopyOnWriteArrayList<String?>()
            val coordB = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        poolKeysB.add(currentCoroutineContext()[AttemptContextElement]?.meta?.poolKey)
                        return ModelResponse("独立预算池回复")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val vmB = ChatViewModel(c, cid2, fresh = true, coordinatorOverride = coordB)
            vm2 = vmB
            suspend fun awaitBIdle() {
                withTimeout(8_000) { while (vmB.busy.value || coordB.busy(cid2)) delay(40) }
                delay(100)
            }
            withTimeout(5_000) { while (vmB.activeProfile.value.id != DEEPSEEK_PROFILE_ID || vmB.permissionMode.value != AgentPermissionMode.CHAT) delay(30) }
            awaitBIdle()
            vmB.draft.value = "第一轮用户问题"
            vmB.prepare()
            withTimeoutOrNull(15_000) {
                while (db.messageDao().getByConversation(cid2).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 1) delay(60)
            }
            awaitBIdle()
            val turn1Msgs = db.messageDao().getByConversation(cid2)
            assertTrue(
                "B03 第一轮须完成：err=${vmB.localError.value} msgs=${turn1Msgs.map { "${it.role}:${it.status}" }}",
                turn1Msgs.count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } >= 1,
            )
            val firstUser = turn1Msgs.first { it.role == MessageRoles.USER }
            awaitBIdle()
            vmB.prepare(retry = firstUser, reviewConfirmed = true)
            withTimeoutOrNull(15_000) {
                while (db.messageDao().getByConversation(cid2).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 2) delay(60)
            }
            awaitBIdle()
            assertTrue(
                "B03 重试须完成：err=${vmB.localError.value} poolKeys=$poolKeysB",
                db.messageDao().getByConversation(cid2).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } >= 2,
            )
            assertTrue(poolKeysB.isNotEmpty())
            assertEquals("手动重试须沿用原逻辑任务预算池而非新 run 池", "task:user:${firstUser.id}", poolKeysB.first())
            assertTrue("B03 所有模型尝试均应沿用同一逻辑任务预算池：$poolKeysB", poolKeysB.all { it == "task:user:${firstUser.id}" })
        } finally {
            runCatching { vm1?.viewModelScope?.cancel() }
            runCatching { vm2?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.deleteProfile(profileBId) }
            runCatching { bigFile?.delete() }
            restoreSharedSettings(c, prevDemo, prevPerm, prevProvider, prevModel)
            delay(200)
            db.close()
        }
        Unit
    }
}
