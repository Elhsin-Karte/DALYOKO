package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class V87WaveBExecRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun n25IdenticalCommittedMessageDoesNotConsumeUncommittedAdmittedSnapshot(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n25-same"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "相同消息队列", "mA", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("mA", cid, null, MessageRoles.USER, "继续", createdAt = 5_000L, status = "COMPLETED"))

            // Legitimately committed snapshot A (has run row + RUN_ENV step with sendSnapshotId=A.id)
            db.agentRunDao().insert(AgentRunEntity("runA", cid, "mA", "COMPLETED", null, "deepseek-chat", 4_900L, 5_100L))
            val snapA = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = cid, draftText = "继续", draftAttachments = emptyList(), model = "deepseek-chat",
                thinking = "auto", permissionMode = AgentPermissionMode.CHAT, profileId = DEEPSEEK_PROFILE_ID,
                previousRunId = null, expectedLeaf = "mA",
            )
            db.agentRunDao().addStep(RunStepEntity("rsA", "runA", "RUN_ENV", "运行环境快照", "{\"sendSnapshotId\":\"" + snapA.id + "\"}", 5_001L))
            db.sendSnapshotDao().upsert(snapA.copy(status = SendSnapshotStatuses.ADMITTED, createdAt = 4_800L))

            // Snapshot B created at t=2,000, admitted then process killed BEFORE commit; A committed at t=5,000 with identical text "继续"
            val snapB = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = cid, draftText = "继续", draftAttachments = emptyList(), model = "deepseek-chat",
                thinking = "auto", permissionMode = AgentPermissionMode.CHAT, profileId = DEEPSEEK_PROFILE_ID,
                previousRunId = null, expectedLeaf = "mA",
            )
            db.sendSnapshotDao().upsert(snapB.copy(status = SendSnapshotStatuses.ADMITTED, createdAt = 2_000L, updatedAt = 2_000L))

            c.chatQueueDrainer.recoverOrphanAdmittedSnapshots()

            val bAfter = db.sendSnapshotDao().get(snapB.id)!!
            assertEquals("B 尚未提交，绝不能因 A 正文相同被误判已消费而丢弃", SendSnapshotStatuses.PAUSED, bAfter.status)
            assertNotNull("B 的队列行必须保留供用户确认后手动发送", db.queuedSendDao().getBySnapshot(snapB.id))

            val aAfter = db.sendSnapshotDao().get(snapA.id)!!
            assertEquals("确有精确 run 证据的快照 A 仍应正常标记消费并清理队列行", SendSnapshotStatuses.CONSUMED, aAfter.status)
            assertNull(db.queuedSendDao().getBySnapshot(snapA.id))
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n25EmptyTextDifferentAttachmentSnapshotsNeverMistakenForEachOther(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n25-empty"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "空正文附件队列", "mE", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("mE", cid, null, MessageRoles.USER, "", createdAt = 5_000L, status = "COMPLETED"))
            val fA = java.io.File(context.cacheDir, "exp1-${UUID.randomUUID()}.txt").apply { writeText("FILE_A_CONTENT") }
            val fB = java.io.File(context.cacheDir, "exp2-${UUID.randomUUID()}.txt").apply { writeText("FILE_B_CONTENT") }
            val attA = AttachmentEntity(
                id = "att-eA", conversationId = cid, messageId = "mE", fileId = "fsEA",
                fileName = "实验报告1.txt", mimeType = "text/plain", sizeBytes = fA.length(),
                localPath = fA.absolutePath, createdAt = 5_000L,
            )
            val attB = AttachmentEntity(
                id = "att-eB", conversationId = cid, messageId = "", fileId = "fsEB",
                fileName = "实验报告2.txt", mimeType = "text/plain", sizeBytes = fB.length(),
                localPath = fB.absolutePath, createdAt = 2_000L,
            )
            db.attachmentDao().insert(attA)
            val snapC = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = cid, draftText = "", draftAttachments = listOf(attB), model = "deepseek-chat",
                thinking = "auto", permissionMode = AgentPermissionMode.CHAT, profileId = DEEPSEEK_PROFILE_ID,
                previousRunId = null, expectedLeaf = "mE",
            )
            db.sendSnapshotDao().upsert(snapC.copy(status = SendSnapshotStatuses.ADMITTED, createdAt = 2_000L))

            c.chatQueueDrainer.recoverOrphanAdmittedSnapshots()
            val cAfter = db.sendSnapshotDao().get(snapC.id)!!
            assertEquals("空正文但附件不同的 B 不能被 A 的消息吞掉（A 带实验报告1，B 带实验报告2）", SendSnapshotStatuses.PAUSED, cAfter.status)
            assertNotNull(db.queuedSendDao().getBySnapshot(snapC.id))
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n28ScheduledPoolFailureLeavesNoCommittedTaskWithDeletedAttachments(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n28-poolfail"
        val schedRoot = java.io.File(context.filesDir, "scheduled-drafts")
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "持久任务会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "基准问题", createdAt = 1_000L, status = "COMPLETED"))
            db.conversationDao().updateLeaf(cid, "m0", 1_001L)
            val src = java.io.File(context.cacheDir, "rep-${UUID.randomUUID()}.txt").apply { writeText("实验报告附件内容") }
            val att = AttachmentEntity(
                id = "att-sched-a", conversationId = cid, messageId = "m0", fileId = "fsA",
                fileName = "实验报告.pdf", mimeType = "application/pdf", sizeBytes = src.length(),
                localPath = src.absolutePath, exportPath = null, isImage = false, createdAt = 1L,
            )

            // Inject fault only on scheduled-task budget pool insert
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_pool BEFORE INSERT ON budget_pools WHEN NEW.poolKey LIKE 'task:scheduled:%' BEGIN SELECT RAISE(ABORT, 'injected task pool failure'); END",
            )
            val vm = ChatViewModel(c, cid, fresh = false)
            try {
                vm.draft.value = "明天下午三点分析这份实验报告"
                vm.staged.value = listOf(att)
                vm.enqueueCurrentDraftToPersistentSchedule()
                withTimeoutOrNull(8_000) {
                    while (vm.localError.value == null) delay(30)
                }
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_pool")
                vm.viewModelScope.cancel()
            }

            val tasks = db.scheduledTaskDao().getAll()
            val mine = tasks.filter { it.conversationId == cid }
            // Invariant: either task rolled back completely (0 rows and batch cleaned) OR committed task with all attachment files intact
            if (mine.isEmpty()) {
                val leftovers: List<java.io.File> = schedRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()
                assertTrue("事务回滚后不应留下孤儿批次目录", leftovers.isEmpty())
            } else {
                for (t in mine) {
                    val refs = kotlinx.serialization.json.Json.parseToJsonElement(t.attachmentRefsJson) as kotlinx.serialization.json.JsonArray
                    refs.forEach { el ->
                        val lp = (el as kotlinx.serialization.json.JsonObject)["localPath"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
                        assertNotNull("已提交任务绝不能引用已删附件路径", lp)
                        assertTrue("任务存在但其附件文件已被异常清理删除（N28）: $lp", java.io.File(lp!!).isFile)
                    }
                }
            }
            // Stronger boss criterion: budget pool write failure must not leave half-created task rows
            assertEquals("预算池写入失败后不应残留半完成任务行", 0, mine.size)
        } finally {
            runCatching { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_task_pool") }
            schedRoot.listFiles()?.forEach { if (it.isDirectory) it.deleteRecursively() }
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n29RebindRefreshesPoolLimitsAndKeepsHistoryConsumption(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n29-pool"
        val s = c.settingsStore
        val prevDaily = s.dailyBudgetMicros.first()
        val prevTask = s.taskBudgetMicros.first()
        val prevMaxReq = s.taskMaxRequests.first()
        val prevStrict = s.strictBudgetMode.first()
        try {
            c.recovered.await()
            s.setDailyBudgetMicros(50_000_000L)
            s.setTaskBudgetMicros(5_000_000L)
            s.setTaskMaxRequests(10)
            s.setStrictBudgetMode(false)

            db.conversationDao().insert(ConversationEntity(cid, "预算重绑会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "问题", createdAt = 1_000L, status = "COMPLETED"))
            val convRow = db.conversationDao().get(cid)!!
            val plan = planTurn(cid, convRow, listOf(db.messageDao().get("m0")!!), emptyList(), "任务提问", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
            val snap = c.sendSnapshotManager.createFromPlan(plan)
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "任务提问", title = "预算任务", attachmentRefsJson = "[]",
                branchLeafId = convRow.currentLeafId, providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val poolKey = "task:scheduled:${task.id}"
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity(poolKey, 5_000_000L, 10, 1L, 1L))
            // Insert 2 historical ledger rows (settled 0.3 + 0.5 CNY -> 0.8 CNY consumed history)
            for (i in 0 until 2) {
                db.budgetDao().insertEntryIgnore(
                    UsageLedgerEntryEntity(
                        attemptId = "led-$i", logicalRequestId = "lr-$i", parentAttemptId = null,
                        poolKey = poolKey, runId = null, conversationId = cid, workspaceKey = "default",
                        kind = "CHAT", providerProfileId = "deepseek", providerLabel = "DeepSeek",
                        baseUrl = "https://api.deepseek.com", endpointHost = "api.deepseek.com", model = "deepseek-chat",
                        currency = "CNY", pricingStatus = PricingStatuses.PRICED, settlementState = SettlementStates.SETTLED,
                        promptTokens = 100, cacheHitTokens = 0, cacheMissTokens = 100, cacheWriteTokens = 0,
                        completionTokens = 50, reasoningTokens = 0, originalAmountMicros = 300_000L + i * 200_000L, settledCostMicros = 300_000L + i * 200_000L,
                        reservedCostMicros = 0L, maxTokensReserved = 1024, dayKey = "2026-12-30",
                        priceSnapshotJson = null, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = 1L,
                    ),
                )
            }
            val occBefore = db.budgetDao().sumOccupiedByPool(poolKey)

            // User updates budget settings: 5 CNY -> 1 CNY, maxRequests 10 -> 2, then clicks rebind
            s.setTaskBudgetMicros(1_000_000L)
            s.setTaskMaxRequests(2)
            val ok = c.rebindScheduledTaskSnapshot(task.id)
            assertTrue("满足条件任务的重绑定应成功", ok)
            val pool = db.budgetDao().getPool(poolKey)!!
            assertEquals("重新绑定后预算池金额上限必须真实刷新为 1 元（5_000_000 -> 1_000_000 micros）", 1_000_000L, pool.limitMicros)
            assertEquals("重新绑定后最大请求次数必须真实刷新为 2", 2, pool.maxRequests)
            assertEquals("刷新上限绝不能清零历史消耗", occBefore, db.budgetDao().sumOccupiedByPool(poolKey))

            // Already 2 historical entries >= new maxRequests=2 -> budget gate must block next request with MAX_REQUESTS
            val err = runCatching { c.budgetGate.precheckUnboundedAttachments(poolKey, 0, "预算上限校验", 1_000_000L) }.exceptionOrNull()
            assertTrue("请求次数上限刷新为 2 后第 3 次请求必须被拦截，实际 $err", err is BudgetExceededException && err.reasonCode == "MAX_REQUESTS")
        } finally {
            runCatching { s.setDailyBudgetMicros(prevDaily) }
            runCatching { s.setTaskBudgetMicros(prevTask) }
            runCatching { s.setTaskMaxRequests(prevMaxReq) }
            runCatching { s.setStrictBudgetMode(prevStrict) }
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n30RebindKeepsTaskBoundBranchInSnapshotEvenWhenUserBrowsingAnotherBranch(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n30-branch"
        try {
            c.recovered.await()
            // Root m0 with two branch leaves mA and mB; user currently browsing B
            db.conversationDao().insert(ConversationEntity(cid, "双分支任务会话", "mB", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "共同起点", createdAt = 1_000L, status = "COMPLETED"),
                    MessageEntity("mA", cid, "m0", MessageRoles.USER, "分支 A：项目 ALPHA", createdAt = 2_000L, status = "COMPLETED"),
                    MessageEntity("mB", cid, "m0", MessageRoles.USER, "分支 B：项目 BETA", createdAt = 3_000L, status = "COMPLETED"),
                ),
            )
            val convA = db.conversationDao().get(cid)!!.copy(currentLeafId = "mA")
            val planA = planTurn(cid, convA, listOf(db.messageDao().get("m0")!!, db.messageDao().get("mA")!!), emptyList(), "任务问题", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
            val snap = c.sendSnapshotManager.createFromPlan(planA)
            assertEquals("mA", snap.expectedLeaf)
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "任务问题", title = "分支任务", attachmentRefsJson = "[]",
                branchLeafId = "mA", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val poolKey = "task:scheduled:${task.id}"
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity(poolKey, 1_000_000L, 5, 1L, 1L))

            val ok = c.rebindScheduledTaskSnapshot(task.id)
            assertTrue("合法分支任务重绑应成功", ok)
            val snapAfter = db.sendSnapshotDao().get(snap.id)!!
            val taskAfter = db.scheduledTaskDao().get(task.id)!!
            assertEquals("重绑后快照 expectedLeaf 必须与任务绑定分支一致（不能变成用户正在浏览的 B）", taskAfter.branchLeafId, snapAfter.expectedLeaf)
            assertEquals("mA", snapAfter.expectedLeaf)
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n31UndeliveredSteerAcceptedIntoInboxSurvivesRunStopWithoutAutoResend(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        val cid = "c-n31-steer"
        val toolEntered = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val slowTool = object : Tool {
            override val spec = ToolSpec("slow_steer_tool", "阻塞工具", "{}", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String {
                toolEntered.complete(Unit)
                releaseTool.await()
                return "tool-finished"
            }
        }
        val fakeProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                if (calls.incrementAndGet() == 1) {
                    return ModelResponse("", listOf(ToolCall("tc-hang-1", "slow_steer_tool", "{}")))
                }
                return ModelResponse("第二轮模型回复")
            }
        }
        val coord = TaskCoordinator(
            container = c, scope = scope, provider = { _, _ -> fakeProvider },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { listOf(slowTool) },
        )
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "插话停止会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "先读取资料", createdAt = 1L, status = "COMPLETED"))
            val conv = db.conversationDao().get(cid)!!
            val plan = planTurn(cid, conv, listOf(db.messageDao().get("m0")!!), emptyList(), "执行长工具任务", emptyList(), "deepseek-chat", "auto", true, permissionMode = AgentPermissionMode.PLAN, providerProfileId = DEEPSEEK_PROFILE_ID)
            val runId = coord.startWithRunId(plan)
            assertNotNull(runId)
            assertTrue("工具应进入执行并阻塞：", withTimeoutOrNull(6_000) { toolEntered.await(); true } == true)

            // Steer arrives while tool is blocked -> accepted into inbox, model has NOT read it
            val accepted = coord.steer(cid, "插话：不要覆盖原始文件，请另存一份")
            assertTrue("工具阻塞期间插话应被收件箱接收", accepted)

            // User clicks stop BEFORE next model call -> steer in inbox is still undelivered
            coord.stopIfCurrent(cid, runId!!)
            releaseTool.complete(Unit)
            assertTrue("停止后任务应在超时内退出 busy：", withTimeoutOrNull(6_000) { while (coord.busy(cid)) delay(30); true } == true)
            delay(500)

            // Steer text must be durably preserved in a PAUSED snapshot with queue row (never auto-sent to model)
            val rows = withContext(Dispatchers.IO) {
                db.query("SELECT id, draftText, status FROM send_snapshots WHERE conversationId = ? AND status = ?", arrayOf(cid, SendSnapshotStatuses.PAUSED)).use { cur ->
                    val out = ArrayList<Triple<String, String, String>>()
                    while (cur.moveToNext()) out.add(Triple(cur.getString(0), cur.getString(1), cur.getString(2)))
                    out
                }
            }
            val found = rows.firstOrNull { it.second.contains("不要覆盖原始文件") }
            assertNotNull("已确认接收但尚未送达模型的插话在停止后绝不能凭空丢失：实际 PAUSED 快照=$rows", found)
            assertNotNull("保留的插话应有对应队列记录供用户决定后续发送", db.queuedSendDao().getBySnapshot(found!!.first))
            assertEquals("停止后插话绝不能被自动发成新请求", 1, calls.get())

            // After inbox closed, further direct inbox steer offers are rejected cleanly (not silently accepted and lost)
            assertFalse("已结束回合不再接受直投收件箱插话", coord.steer(cid, "迟到插话"))
        } finally {
            releaseTool.complete(Unit)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun r1RebindDoesNotOverwriteConcurrentlyChangedRunningTaskBackToPendingConfirm(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        try {
            c.recovered.await()
            var overwritten = 0
            repeat(6) { round ->
                val cid = "c-r1-$round"
                db.conversationDao().insert(ConversationEntity(cid, "R1 会话 $round", "m0-$round", "deepseek-chat", 1L, 1L))
                db.messageDao().insert(MessageEntity("m0-$round", cid, null, MessageRoles.USER, "基础消息 $round", createdAt = 1_000L, status = "COMPLETED"))
                // extra rows to make plan build take measurable IO time so concurrent state change lands mid-rebind
                db.messageDao().insertAll((1..80).map { k ->
                    MessageEntity("mx-$round-$k", cid, "m0-$round", MessageRoles.USER, "上下文 $k", createdAt = 1_000L + k, status = "COMPLETED")
                })
                val convRow = db.conversationDao().get(cid)!!
                val plan = planTurn(cid, convRow.copy(currentLeafId = "m0-$round"), listOf(db.messageDao().get("m0-$round")!!), emptyList(), "重绑任务", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
                val snap = c.sendSnapshotManager.createFromPlan(plan)
                val task = c.persistentTaskScheduler.enqueue(
                    conversationId = cid, draftText = "重绑任务", title = "R1 任务", attachmentRefsJson = "[]",
                    branchLeafId = "m0-$round", providerProfileId = DEEPSEEK_PROFILE_ID,
                    model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
                )
                db.budgetDao().insertPoolIgnore(BudgetPoolEntity("task:scheduled:${task.id}", 1_000_000L, 5, 1L, 1L))

                val rebindDef = async(Dispatchers.IO) { c.rebindScheduledTaskSnapshot(task.id) }
                // Concurrent state transition (user confirmed / scheduler marked RUNNING) while rebind is reading/rebuilding plan
                withContext(Dispatchers.IO) {
                    val cur = db.scheduledTaskDao().get(task.id)!!
                    db.scheduledTaskDao().upsert(cur.copy(state = ScheduleStates.RUNNING, updatedAt = System.currentTimeMillis()))
                }
                rebindDef.await()
                val finalState = db.scheduledTaskDao().get(task.id)!!.state
                if (finalState != ScheduleStates.RUNNING) overwritten++
            }
            assertEquals("并发重绑绝不能把已变为 RUNNING 的任务写回 PENDING_CONFIRM（发生轮数）", 0, overwritten)
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }
}
