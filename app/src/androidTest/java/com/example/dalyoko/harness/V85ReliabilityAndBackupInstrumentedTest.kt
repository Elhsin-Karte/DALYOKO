package com.example.dalyoko.harness

import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.importer.DeepSeekExportImporter
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.QueuedSendEntity
import com.example.dalyoko.data.local.RunAcceptanceSpecEntity
import com.example.dalyoko.data.local.RunExpectedArtifactEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.harness.trial.BranchExecResult
import com.example.dalyoko.harness.trial.TrialManager
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V85ReliabilityAndBackupInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256Bytes(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private suspend fun countWhere(db: AppDatabase, table: String, where: String, args: Array<Any?>): Int =
        withContext(Dispatchers.IO) {
            db.query("SELECT COUNT(*) FROM $table WHERE $where", args).use { c -> c.moveToFirst(); c.getInt(0) }
        }

    private fun ledgerRow(attemptId: String, poolKey: String, convId: String?, settled: Long): UsageLedgerEntryEntity {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return UsageLedgerEntryEntity(
            attemptId = attemptId, logicalRequestId = "lr-$attemptId", parentAttemptId = null, poolKey = poolKey,
            runId = null, conversationId = convId, workspaceKey = "default", kind = "MAIN",
            providerProfileId = DEEPSEEK_PROFILE_ID, providerLabel = "DeepSeek", baseUrl = "https://api.deepseek.com/",
            endpointHost = "api.deepseek.com", model = "deepseek-flash", currency = "CNY",
            pricingStatus = PricingStatuses.PRICED, settlementState = SettlementStates.SETTLED,
            promptTokens = 100L, cacheHitTokens = 0L, cacheMissTokens = 100L, cacheWriteTokens = 0L,
            completionTokens = 50L, reasoningTokens = 0L, originalAmountMicros = settled, settledCostMicros = settled,
            reservedCostMicros = 0L, maxTokensReserved = 512, dayKey = today,
            priceSnapshotJson = null, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = 1L,
        )
    }

    private fun simpleReplyCoord(c: AppContainer, scope: CoroutineScope, modelCalls: MutableList<String>? = null): TaskCoordinator =
        TaskCoordinator(
            container = c, scope = scope,
            provider = { _, plan -> object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls?.add(request.messages.lastOrNull { it.role == AgentRole.USER }?.content ?: plan.user.content)
                    return ModelResponse("合成回复")
                }
            } },
            loadKey = { "sk-fake" },
            loadKeyForProfile = { "sk-fake" },
            tools = { emptyList() },
        )

    @Test
    fun a02_importTrialRealCoordinatorFullBackupRestoreEmptyDbContinueBothAndCheckTreeAndOrigin() = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val srcContainer = AppContainer(context, srcDb)
        val dstContainer = AppContainer(context, dstDb)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = srcContainer.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val wsDir = File(context.cacheDir, "v85-a02-ws-$tag")
        val workDir = File(context.cacheDir, "v85-a02-work-$tag")
        val resDir = File(context.cacheDir, "v85-a02-res-$tag")
        val zipFile = File(context.cacheDir, "v85-a02-imp-$tag.zip")
        val backupFile = File(context.cacheDir, "v85-a02-bak-$tag.dalyoko")
        val vms = mutableListOf<ChatViewModel>()
        val trialScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            srcContainer.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!srcContainer.isDemoModeActive()) delay(30) }
            srcContainer.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)

            // 1. Real DeepSeek export import ("导入长聊天").
            InstrumentationRegistry.getInstrumentation().context.assets.open("sample-deepseek-export.zip").use { input ->
                zipFile.outputStream().use { input.copyTo(it) }
            }
            val importer = DeepSeekExportImporter(context, srcDb, s)
            val impSummary = importer.importFromUri(Uri.fromFile(zipFile))
            assertEquals(0, impSummary.failed)
            assertTrue(impSummary.conversations >= 1)

            val srcConvRow = srcDb.conversationDao().getAll().maxByOrNull { srcDb.messageDao().getByConversation(it.id).size }!!
            val srcMsgsBefore = srcDb.messageDao().getByConversation(srcConvRow.id)
            val baseNode = reconstructPath(srcMsgsBefore, srcConvRow.currentLeafId).lastOrNull { it.role == MessageRoles.USER }?.id
                ?: srcMsgsBefore.first { it.role == MessageRoles.USER }.id
            val originPrefixExpected = reconstructPath(srcMsgsBefore, baseNode)
            assertTrue(originPrefixExpected.isNotEmpty())
            val originMarker = originPrefixExpected.filter { it.role == MessageRoles.USER }.joinToString(" ") { it.content }.let { full ->
                // Pick a distinctive non-blank 10-char slice that survives join formatting.
                full.trim().take(12).ifBlank { "来源共同前缀" }
            }

            // 2. Create A/B trial and run both through REAL TaskCoordinator + fake model (not simulated diff stub).
            wsDir.mkdirs()
            File(wsDir, "base-note.txt").writeText("试做共同文件基准", Charsets.UTF_8)
            val trialCoord = simpleReplyCoord(srcContainer, trialScope)
            val trialManager = TrialManager(
                db = srcDb, scope = trialScope, baseWorkspaceProvider = { WorkspaceFiles(wsDir) },
                runBranchExecutor = { _, plan, _ ->
                    val runId = trialCoord.startWithRunId(plan)
                        ?: return@TrialManager BranchExecResult(TrialStatuses.FAILED, error = "真实协调器拒绝启动")
                    trialCoord.awaitRun(runId, 30_000L)
                    val runRow = srcDb.agentRunDao().get(runId)
                    BranchExecResult(
                        if (runRow?.status == RunStatuses.COMPLETED) TrialStatuses.COMPLETED else TrialStatuses.FAILED,
                        runId = runId, summary = runRow?.let { "" } ?: "", error = runRow?.error,
                    )
                },
                trialWorkRootProvider = { workDir },
                trialResultRootProvider = { resDir },
                profileIdProvider = { DEEPSEEK_PROFILE_ID },
                modelProvider = { "deepseek-flash" },
                demoWorkspaceProvider = { WorkspaceFiles(wsDir) },
                demoModeProvider = { srcContainer.isDemoModeActive() },
            )
            val (group, branches) = trialManager.createTrialGroup(srcConvRow.id, baseNode, "A02 全链路试做", 5_000_000L, "分支A分析方案", "分支B分析方案")
            val branchA = branches.first { it.side == "A" }
            val branchB = branches.first { it.side == "B" }
            val executedA = trialManager.executeBranch(group.id, branchA.id)
            val executedB = trialManager.executeBranch(group.id, branchB.id)
            assertEquals("分支A真实协调器执行须成功：${executedA.error}", TrialStatuses.COMPLETED, executedA.status)
            assertEquals("分支B真实协调器执行须成功：${executedB.error}", TrialStatuses.COMPLETED, executedB.status)
            assertTrue(dbAgentRunsForConv(srcDb, branchA.trialConversationId).any { it.status == RunStatuses.COMPLETED })
            assertTrue(dbAgentRunsForConv(srcDb, branchB.trialConversationId).any { it.status == RunStatuses.COMPLETED })

            // Message tree has ZERO cross-conversation parent pointers after A02.
            val allSrcMessages = srcDb.query("SELECT id, conversationId, parentId FROM messages", emptyArray<Any?>()).use { cur ->
                buildList {
                    while (cur.moveToNext()) add(Triple(cur.getString(0), cur.getString(1), if (cur.isNull(2)) null else cur.getString(2)))
                }
            }
            val msgConvMap = allSrcMessages.associate { it.first to it.second }
            for ((_, convId, parentId) in allSrcMessages) {
                if (parentId != null) assertEquals("消息父节点必须与消息同会话（A02）", convId, msgConvMap[parentId])
            }

            // 3. Full .dalyoko backup + verify must succeed after trial.
            val engine = com.example.dalyoko.data.backup.DalyokoBackupEngine(srcDb, context)
            val exp = engine.exportBackup(backupFile)
            assertTrue("试做后完整备份导出失败：${exp.error}", exp.ok)
            val verify = engine.verifyBackup(backupFile)
            assertTrue("试做后完整备份自校验失败：${verify.reason}", verify.ok)

            // 4. Restore into brand-new EMPTY database.
            assertEquals(0, dstDb.conversationDao().getAll().size)
            assertEquals(0, dstDb.trialGroupDao().getAll().size)
            val dstEngine = com.example.dalyoko.data.backup.DalyokoBackupEngine(dstDb, context)
            val restored = dstEngine.restoreBackup(backupFile, com.example.dalyoko.data.backup.RestoreMode.INDEPENDENT_COPY)
            assertTrue("恢复到空库失败：${restored.reason}", restored.ok)

            val restoredGroups = dstDb.query("SELECT id, sourceConversationId, baseNodeId FROM trial_groups", emptyArray<Any?>()).use { c ->
                buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) }
            }
            assertEquals("来源试做组关系必须随备份恢复到空库", 1, restoredGroups.size)
            val rg = restoredGroups.single()
            assertNotNull("恢复后试做组来源会话存在", dstDb.conversationDao().get(rg.second))
            assertEquals("恢复后 baseNodeId 重映射到恢复后来源会话内消息", rg.second, dstDb.messageDao().get(rg.third)?.conversationId)

            val restoredBranches = dstDb.query("SELECT side, trialConversationId, groupId FROM trial_branches", emptyArray<Any?>()).use { c ->
                buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) }
            }
            assertEquals(2, restoredBranches.size)
            val allDstConvIds = dstDb.conversationDao().getAll().map { it.id }.toSet()

            // 5. Open BOTH restored trial branches and continue chatting through real ChatViewModel + real TaskCoordinator.
            val dstS = dstContainer.settingsStore
            dstS.setDemoMode(true)
            withTimeout(5_000) { while (!dstContainer.isDemoModeActive()) delay(30) }
            dstContainer.selectProfile(DEEPSEEK_PROFILE_ID)
            dstS.setPermissionMode(AgentPermissionMode.CHAT)
            val modelRequests = CopyOnWriteArrayList<List<String>>()
            val dstCoord = TaskCoordinator(
                container = dstContainer, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        modelRequests.add(request.messages.map { it.content })
                        return ModelResponse("恢复后真实续聊回复")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )

            for (br in restoredBranches) {
                val tCid = br.second
                assertTrue(tCid in allDstConvIds)
                val localBefore = dstDb.messageDao().getByConversation(tCid)
                for (m in localBefore) {
                    if (m.parentId != null) assertEquals("恢复后试做会话内消息 parentId 只允许指向同会话节点", tCid, dstDb.messageDao().get(m.parentId)?.conversationId)
                }
                val reqCountBefore = modelRequests.size
                val vm = ChatViewModel(dstContainer, tCid, fresh = false, coordinatorOverride = dstCoord)
                vms.add(vm)
                val promptText = "恢复后打开分支${br.first}继续聊天-${UUID.randomUUID().toString().take(4)}"
                vm.draft.value = promptText
                vm.prepare()
                withTimeout(15_000) {
                    while (
                        modelRequests.size <= reqCountBefore || vm.busy.value || dstCoord.busy(tCid) ||
                        dstDb.messageDao().getByConversation(tCid).none { it.role == MessageRoles.USER && it.content == promptText }
                    ) delay(60)
                }
                withTimeout(10_000) { while (vm.busy.value || dstCoord.busy(tCid)) delay(50) }

                val localAfter = dstDb.messageDao().getByConversation(tCid)
                val convAfter = dstDb.conversationDao().get(tCid)!!
                val localChain = reconstructPath(localAfter, convAfter.currentLeafId)
                assertEquals("本地链末位应为助手回复", MessageRoles.ASSISTANT, localChain.lastOrNull()?.role)
                assertEquals("本地消息树 parentId 链可完整回溯且最后一个用户提问为新提问", promptText, localChain.lastOrNull { it.role == MessageRoles.USER }?.content)
                assertTrue(localChain.all { it.conversationId == tCid })

                val reqContents = modelRequests.last()
                assertTrue("恢复后续聊模型上下文须包含来源共同前缀内容（独立来源关系字段拼接）", reqContents.any { it.contains(originMarker) })
                assertTrue("续聊模型上下文须包含本地试做指令", reqContents.any { it.contains(br.first) || it.contains("分支") || it.contains("方案") })
                assertTrue(originContextPrefixForConversation(dstDb, tCid).isNotEmpty())
            }

            // 6. Delete original source conversation: trial branches never left with cross-conv/dangling parents.
            val srcRestoredCid = rg.second
            dstContainer.deleteConversationData(srcRestoredCid)
            assertNull(dstDb.conversationDao().get(srcRestoredCid))
            for (br in restoredBranches) {
                val rows = dstDb.messageDao().getByConversation(br.second)
                assertTrue(rows.isNotEmpty())
                for (m in rows) {
                    if (m.parentId != null) assertEquals(trialSameConvAssertMsg(), br.second, dstDb.messageDao().get(m.parentId)?.conversationId)
                }
                assertTrue(originContextPrefixForConversation(dstDb, br.second).isEmpty())
            }
        } finally {
            vms.forEach { runCatching { it.viewModelScope.cancel() } }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { trialScope.cancel() }
            runCatching { srcContainer.appScope.cancel() }
            runCatching { dstContainer.appScope.cancel() }
            val s = srcContainer.settingsStore
            runCatching { s.setDemoMode(prevDemo) }
            runCatching { s.setPermissionMode(prevPerm) }
            runCatching { s.selectActiveProvider(prevProvider, prevModel) }
            runCatching { wsDir.deleteRecursively() }
            runCatching { workDir.deleteRecursively() }
            runCatching { resDir.deleteRecursively() }
            runCatching { zipFile.delete() }
            runCatching { backupFile.delete() }
            delay(200)
            srcDb.close()
            dstDb.close()
        }
        Unit
    }

    private fun trialSameConvAssertMsg() = "删除源会话后试做消息不得有悬空/跨会话父指针"

    private suspend fun dbAgentRunsForConv(db: AppDatabase, cid: String): List<AgentRunEntity> =
        db.agentRunDao().observeAll().first().filter { it.conversationId == cid }

    @Test
    fun c01_threeQueuedMessagesChainAtoBtoCtoDLinearlyAndNoLossBeforeCommit() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        val gateA = CompletableDeferred<Unit>()
        val modelUserOrder = CopyOnWriteArrayList<String>()
        val callNo = AtomicInteger(0)
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, plan -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        val q = request.messages.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
                        modelUserOrder.add(q)
                        if (callNo.incrementAndGet() == 1) gateA.await()
                        return ModelResponse("答案：$q")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            withTimeout(5_000) { while (model.permissionMode.value != AgentPermissionMode.CHAT) delay(30) }
            model.draft.value = "A问题"
            model.prepare()
            withTimeout(8_000) { while (!coord.busy(cid)) delay(30) }

            for (q in listOf("B问题", "C问题", "D问题")) {
                model.draft.value = q
                model.enqueueDraft()
            }
            // While A is still running, all three queue items and snapshots must still exist (C04 not prematurely dropped).
            withTimeout(5_000) {
                while (db.queuedSendDao().getByConversation(cid).size < 3) delay(40)
            }
            assertEquals(3, db.queuedSendDao().getByConversation(cid).size)
            assertEquals(1, modelUserOrder.size)

            gateA.complete(Unit)
            withTimeout(25_000) {
                while (
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } < 4 ||
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 4 ||
                    db.queuedSendDao().getByConversation(cid).isNotEmpty() || coord.busy(cid)
                ) delay(80)
            }
            delay(300)
            assertEquals(listOf("A问题", "B问题", "C问题", "D问题"), modelUserOrder)
            val conv = db.conversationDao().get(cid)!!
            val chain = reconstructPath(db.messageDao().getByConversation(cid), conv.currentLeafId)
            val userChain = chain.filter { it.role == MessageRoles.USER }.map { it.content }
            assertEquals("链式队列须线性串行推进在上一轮结果节点之后（A→B→C→D），而非全部挂在 A 下分叉", listOf("A问题", "B问题", "C问题", "D问题"), userChain)
            assertEquals(8, chain.size)
            // Snapshot statuses all CONSUMED after commit.
            assertEquals(0, countWhere(db, "send_snapshots", "conversationId = ? AND status != 'CONSUMED'", arrayOf(cid)))
        } finally {
            gateA.complete(Unit)
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            s.selectActiveProvider(prevProvider, prevModel)
            delay(200)
            db.close()
        }
        Unit
    }

    @Test
    fun c03_appLevelDrainerContinuesPersistedQueueWithZeroViewModelAlive() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val appLikeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        val gateFirst = CompletableDeferred<Unit>()
        val callNo = AtomicInteger(0)
        val modelOrder = CopyOnWriteArrayList<String>()
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            db.conversationDao().insert(ConversationEntity(cid, "App级队列会话", null, "deepseek-flash", 1L, 1L))

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        val q = request.messages.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
                        modelOrder.add(q)
                        if (callNo.incrementAndGet() == 1) gateFirst.await()
                        return ModelResponse("答:$q")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )

            // Start first running message directly on coordinator (no snapshot), queue B & C purely in DB snapshots (no VM anywhere).
            val planA = planTurn(cid, db.conversationDao().get(cid), emptyList(), emptyList(), "在跑任务A", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
                .copy(expectedDemoMode = true, budgetPoolKey = "task:queue-test-a-$cid")
            assertTrue(coord.start(planA))
            withTimeout(5_000) { while (!coord.busy(cid)) delay(20) }

            val snapMgr = c.sendSnapshotManager
            for (q in listOf("离页队列B", "离页队列C")) {
                val leafNow = db.conversationDao().get(cid)!!.currentLeafId
                snapMgr.createQueuedSnapshot(
                    conversationId = cid, draftText = q, draftAttachments = emptyList(),
                    model = "deepseek-flash", thinking = "off", permissionMode = AgentPermissionMode.CHAT,
                    profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = leafNow,
                )
            }

            // App-level scheduler on appLikeScope (outlives any chat ViewModel). Never create a ChatViewModel at all.
            val drainer = ChatQueueDrainer(c, appLikeScope) { coord }
            drainer.start()
            delay(600) // allow startup collectors to subscribe after recovered.await()
            gateFirst.complete(Unit)

            withTimeout(25_000) {
                while (
                    modelOrder.size < 3 ||
                    db.queuedSendDao().getByConversation(cid).isNotEmpty() || coord.busy(cid) ||
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 3
                ) delay(100)
            }
            assertEquals(listOf("在跑任务A", "离页队列B", "离页队列C"), modelOrder)
            assertEquals(0, countWhere(db, "send_snapshots", "conversationId = ? AND status != 'CONSUMED'", arrayOf(cid)))
        } finally {
            gateFirst.complete(Unit)
            runCatching { appLikeScope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            s.selectActiveProvider(prevProvider, prevModel)
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun c04_startupOrphanAdmittedRecoverySeparatesCommittedVsUncommittedAndNeverAutoResends() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val cid = UUID.randomUUID().toString()
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "孤儿恢复会话", null, "deepseek-flash", 1L, 1L))
            val now = System.currentTimeMillis()

            // 1) Committed ADMITTED snapshot: RUN_ENV step + run row + user message exist -> CONSUMED + no queue row.
            val snapCommitted = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "已提交正文", emptyList(), "deepseek-flash", "off", AgentPermissionMode.CHAT,
                DEEPSEEK_PROFILE_ID, null, null,
            )
            db.sendSnapshotDao().updateStatus(snapCommitted.id, SendSnapshotStatuses.ADMITTED, null, now)
            db.messageDao().insert(MessageEntity("u-committed-orphan", cid, null, MessageRoles.USER, "已提交正文", createdAt = now))
            db.agentRunDao().insert(AgentRunEntity("run-committed-orphan", cid, "u-committed-orphan", RunStatuses.COMPLETED, null, "deepseek-flash", now, now + 1, false))
            db.agentRunDao().addStep(
                RunStepEntity("st-env-orphan", "run-committed-orphan", "RUN_ENV", "运行环境快照", """{"sendSnapshotId":"${snapCommitted.id}"}""", now),
            )

            // 2) Uncommitted ADMITTED snapshot: queue row LOST (legacy bug) and no run -> must restore queue row and PAUSE.
            val snapLost = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "未提交队列原文不能丢", emptyList(), "deepseek-flash", "off", AgentPermissionMode.CHAT,
                DEEPSEEK_PROFILE_ID, null, null,
            )
            db.queuedSendDao().deleteBySnapshot(snapLost.id)
            db.sendSnapshotDao().updateStatus(snapLost.id, SendSnapshotStatuses.ADMITTED, null, now)
            assertEquals(0, countWhere(db, "queued_sends", "snapshotId = ?", arrayOf(snapLost.id)))

            val drainer = ChatQueueDrainer(c, CoroutineScope(SupervisorJob() + Dispatchers.IO))
            val handled = drainer.recoverOrphanAdmittedSnapshots()
            assertTrue(handled >= 2)

            assertEquals(SendSnapshotStatuses.CONSUMED, db.sendSnapshotDao().get(snapCommitted.id)!!.status)
            assertEquals(0, countWhere(db, "queued_sends", "snapshotId = ?", arrayOf(snapCommitted.id)))

            val afterLost = db.sendSnapshotDao().get(snapLost.id)!!
            assertEquals(SendSnapshotStatuses.PAUSED, afterLost.status)
            assertTrue(afterLost.pauseReason.orEmpty().contains("进程重启恢复"))
            assertEquals(1, countWhere(db, "queued_sends", "snapshotId = ?", arrayOf(snapLost.id)))
            // Never auto-committed as a user message on startup recovery.
            assertEquals(1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
        } finally {
            runCatching { c.appScope.cancel() }
            delay(100)
            db.close()
        }
        Unit
    }

    @Test
    fun c02_sendSnapshotNowUsesConversationIdNotSnapshotIdAndC08DraftKeyIsolationMigration() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val c1 = UUID.randomUUID().toString()
        val c2 = UUID.randomUUID().toString()
        val vms = mutableListOf<ChatViewModel>()
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)

            val coord = simpleReplyCoord(c, scope)
            // Snapshot belongs to conversation c1; enqueue while busy? Create directly and pause it to test manual send.
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                c1, "属于c1的队列消息正文", emptyList(), "deepseek-flash", "off", AgentPermissionMode.CHAT,
                DEEPSEEK_PROFILE_ID, null, null,
            )
            c.sendSnapshotManager.markPaused(snap.id, "测试前暂停待手动发送")

            // ViewModel bound to DIFFERENT conversation c2 invokes sendQueuedNow(snapshotId) — must act on c1, never c2.
            val vmOther = ChatViewModel(c, c2, fresh = true, coordinatorOverride = coord)
            vms.add(vmOther)
            vmOther.sendQueuedNow(snap.id)
            withTimeout(15_000) {
                while (coord.busy(c1) || db.messageDao().getByConversation(c1).none { it.role == MessageRoles.USER && it.content == "属于c1的队列消息正文" }) delay(60)
            }
            withTimeout(10_000) { while (db.messageDao().getByConversation(c1).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 1) delay(50) }
            assertEquals("c2 绝不能混入 c1 的快照消息", 0, db.messageDao().getByConversation(c2).size)
            withTimeout(5_000) { while (db.queuedSendDao().getByConversation(c1).isNotEmpty()) delay(50) }
            assertEquals(0, db.queuedSendDao().getByConversation(c1).size)

            // C08: two fresh new-chat VMs must NOT share draft storage keys; commit migrates temp key -> real conversation id.
            val vmA = ChatViewModel(c, c1, fresh = true)
            val vmB = ChatViewModel(c, UUID.randomUUID().toString(), fresh = true)
            vms.add(vmA); vms.add(vmB)
            vmA.draft.value = "只属于临时A的草稿内容"
            vmA.flushDraftToDisk()
            delay(400)
            vmB.draft.value = ""
            // Force fresh load check via separate store read: temp keys differ and persisted under own temp key.
            val store = c.persistentDraftStore
            val legacyKeyRow = store.load("__new_chat_draft__")
            assertNull("不同新会话不得共用或写入 __new_chat_draft__ 全局键", legacyKeyRow)

            // Legacy fallback once: pre-seed legacy global key then fresh VM migrates & clears it.
            store.save("__new_chat_draft__", "旧版遗留全局草稿迁移测试", emptyList(), null)
            val legacyCid = UUID.randomUUID().toString()
            val vmLegacy = ChatViewModel(c, legacyCid, fresh = true)
            vms.add(vmLegacy)
            withTimeout(5_000) { while (vmLegacy.draft.value != "旧版遗留全局草稿迁移测试") delay(50) }
            withTimeout(5_000) { while (store.load("__new_chat_draft__") != null) delay(40) }
            assertNull("旧全局草稿迁移后原全局键必须清理，防止泄漏到下一个新会话", store.load("__new_chat_draft__"))

            // First successful commit migrates temp key to formal conversation id key.
            val freshCid = UUID.randomUUID().toString()
            val vmFirst = ChatViewModel(c, freshCid, fresh = true, coordinatorOverride = coord)
            vms.add(vmFirst)
            vmFirst.draft.value = "首条消息落库迁移草稿键"
            vmFirst.prepare()
            withTimeout(15_000) {
                while (vmFirst.busy.value || coord.busy(freshCid) || db.messageDao().getByConversation(freshCid).none { it.role == MessageRoles.USER }) delay(60)
            }
            // Sent draft is cleared; subsequent typing must persist under formal conversation id (temp key retired).
            vmFirst.draft.value = "首条之后的续写草稿"
            vmFirst.flushDraftToDisk()
            withTimeout(5_000) {
                while (store.load(freshCid)?.text != "首条之后的续写草稿") delay(60)
            }
            assertEquals("首条之后的续写草稿", store.load(freshCid)?.text)
            assertNull("迁移后旧临时键不得再被写入", store.load("new:$freshCid"))
        } finally {
            vms.forEach { runCatching { it.viewModelScope.cancel() } }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            s.selectActiveProvider(prevProvider, prevModel)
            runCatching { c.database.persistentDraftDao().delete("__new_chat_draft__") }
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun c05_lastStepSteerPersistedAsPausedQueueAndNeverSilentlyDroppedOrAutoCharged() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = UUID.randomUUID().toString()
        val calls = AtomicInteger(0)
        val toolExecs = AtomicInteger(0)
        val steerAccepted = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            c.recovered.await()
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            lateinit var coordRef: TaskCoordinator
            val pingTool = object : Tool {
                override val spec = ToolSpec("ping_step", "只读步进工具", "{}", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String): String {
                    val execN = toolExecs.incrementAndGet()
                    if (execN == 12) {
                        // During tool execution no steerDeferred exists; steer stays in inbox until MAX_STEPS leftover drain.
                        steerAccepted.set(coordRef.steer(cid, "最后一步插话内容不能丢XYZ"))
                    }
                    return "pong"
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        val n = calls.incrementAndGet()
                        return ModelResponse("", listOf(ToolCall("call-$n", "ping_step", "{}")))
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { listOf(pingTool) },
            )
            coordRef = coord
            val plan = planTurn(cid, null, emptyList(), emptyList(), "跑满12步任务", emptyList(), "deepseek-flash", "off", true, permissionMode = AgentPermissionMode.ASK)
                .copy(expectedDemoMode = true, budgetPoolKey = "pool-c05-$cid")
            assertTrue(coord.start(plan))
            withTimeout(25_000) {
                while (coord.busy(cid)) delay(80)
            }
            withTimeout(8_000) {
                while (countWhere(db, "queued_sends", "conversationId = ?", arrayOf(cid)) == 0) delay(60)
            }
            assertTrue("第12步工具执行期间协调器应接受插话入收件箱", steerAccepted.get())
            assertEquals(12, calls.get())
            assertEquals(RunStatuses.MAX_STEPS, db.agentRunDao().getLatestForConversation(cid)!!.status)

            val qRows = db.queuedSendDao().getByConversation(cid)
            assertEquals(1, qRows.size)
            val snap = db.sendSnapshotDao().get(qRows.single().snapshotId)!!
            assertEquals(SendSnapshotStatuses.PAUSED, snap.status)
            assertTrue(snap.draftText.contains("最后一步插话内容不能丢XYZ"))
            assertTrue(snap.pauseReason.orEmpty().contains("插话"))
            // Not auto-executed as a user turn (no extra user message committed for the leftover steer).
            assertEquals(1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
            assertFalse("回合结束后 steer 必须返回 false 让 UI 走队列兜底", coord.steer(cid, "结束后新插话"))
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            delay(100)
            db.close()
        }
        Unit
    }

    @Test
    fun c06_truncatedRunStatusContentKeptAndQueuedItemsPausedNotAutoAdvanced() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val cid = UUID.randomUUID().toString()
        val calls = AtomicInteger(0)
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        calls.incrementAndGet()
                        return ModelResponse("长报告被截断的前半段正文", finishReason = "length")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            // Pre-seed one QUEUED item in queue to ensure TRUNCATED never triggers auto-drain.
            val qSnap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "后续排队不应自动发出", emptyList(), "deepseek-flash", "off", AgentPermissionMode.CHAT,
                DEEPSEEK_PROFILE_ID, null, null,
            )
            // Enqueue directly as QUEUED (createQueuedSnapshot already QUEUED) without triggerDrain.
            model.draft.value = "写一份超长报告"
            model.prepare()
            withTimeout(15_000) {
                while (db.agentRunDao().getLatestForConversation(cid)?.status.let { it == null || it == RunStatuses.RUNNING } || model.busy.value) delay(60)
            }
            delay(400)

            val run = db.agentRunDao().getLatestForConversation(cid)!!
            assertEquals(RunStatuses.TRUNCATED, run.status)
            assertNull("截断不应写入红色错误文本", run.error)
            assertEquals(1, calls.get())
            val assistants = db.messageDao().getByConversation(cid).filter { it.role == MessageRoles.ASSISTANT }
            assertEquals(1, assistants.size)
            assertEquals("COMPLETED", assistants.single().status)
            assertTrue(assistants.single().content.contains("长报告被截断的前半段正文"))
            assertTrue("截断后队列后续项不得自动续发（仅 1 条用户提问落库）", db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } == 1)
            val stAfter = db.sendSnapshotDao().get(qSnap.id)!!.status
            assertTrue("截断后队列后续项不得被自动消费（实际 $stAfter）", stAfter == "PAUSED" || stAfter == "QUEUED")
            assertEquals(0, countWhere(db, "send_snapshots", "id = ? AND status = 'CONSUMED'", arrayOf(qSnap.id)))
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            delay(100)
            db.close()
        }
        Unit
    }

    @Test
    fun a08_adoptUsesSharedPathLockCasAndNeverOverwritesThirdPartyDuringFailureRestore() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val wsDir = File(context.cacheDir, "v85-a08-ws-$tag")
        val workRoot = File(context.cacheDir, "v85-a08-wk-$tag")
        val resRoot = File(context.cacheDir, "v85-a08-res-$tag")
        val ws = WorkspaceFiles(wsDir)
        val rel = "shared-doc.txt"
        val preBytes = "原始正文V1".toByteArray(Charsets.UTF_8)
        val afterBytes = "分支试做后V2".toByteArray(Charsets.UTF_8)
        try {
            db.conversationDao().insert(ConversationEntity("c-$tag", "源", "m-$tag", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m-$tag", "c-$tag", null, MessageRoles.USER, "改文件", createdAt = 1L))
            ws.restoreBytes(rel, preBytes)

            fun makeMgr(beforeHook: ((String) -> Unit)? = null, afterHook: ((String) -> Unit)? = null) = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, trialWs ->
                    trialWs.restoreBytes(rel, afterBytes)
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "分支修改完成")
                },
                trialWorkRootProvider = { workRoot },
                trialResultRootProvider = { resRoot },
                adoptBeforeWriteHook = beforeHook,
                adoptAfterWriteBeforeCommitHook = afterHook,
            )

            // Case 1: third party writes between pre-read and write lock (simulated in beforeWrite hook) -> CAS refuses.
            val thirdPartyV2 = "第三方在采用窗口内写入的新版本V2".toByteArray(Charsets.UTF_8)
            val mgr1 = makeMgr(beforeHook = { _ -> ws.restoreBytes(rel, thirdPartyV2) })
            val (g1, b1) = mgr1.createTrialGroup("c-$tag", "m-$tag", "锁与CAS1", 5_000_000L, "A", "B")
            val bA1 = b1.first { it.side == "A" }
            mgr1.executeBranch(g1.id, bA1.id)
            val out1 = mgr1.adopt(bA1.id, null, rel, segmentIndices = null)
            assertFalse("第三方已改目标时采用不得成功", out1.success)
            assertTrue(out1.message.contains("待核对") || out1.message.contains("拒绝"))
            assertTrue("第三方新版本绝不能被采用覆盖", thirdPartyV2.contentEquals(ws.readBytesIfExists(rel)!!))
            val adopts1 = db.trialAdoptionDao().getByGroup(g1.id)
            assertEquals(1, adopts1.size)
            assertEquals(com.example.dalyoko.data.local.TrialAdoptionStatuses.RESULT_REVIEW, adopts1.first().status)

            // Reset baseline for isolated case 2 in a fresh workspace root/group id by restoring baseline content then third-party V3 after write.
            ws.restoreBytes(rel, preBytes)
            val thirdPartyV3 = "失败恢复窗口第三方写入V3".toByteArray(Charsets.UTF_8)
            val mgr2 = makeMgr(afterHook = { _ -> ws.restoreBytes(rel, thirdPartyV3); throw IllegalStateException("模拟写后提交前中断") })
            val (g2, b2) = mgr2.createTrialGroup("c-$tag", "m-$tag", "锁与CAS2", 5_000_000L, "A", "B")
            val bA2 = b2.first { it.side == "A" }
            mgr2.executeBranch(g2.id, bA2.id)
            val out2 = mgr2.adopt(bA2.id, null, rel, segmentIndices = null)
            assertFalse(out2.success)
            assertTrue("自动失败恢复发现文件已非本次写出版本时必须保留当前文件并转待核对：${out2.message}", out2.message.contains("待核对"))
            assertTrue("失败恢复绝不能把第三方 V3 覆盖回旧版或分支版", thirdPartyV3.contentEquals(ws.readBytesIfExists(rel)!!))
            val adopts2 = db.trialAdoptionDao().getByGroup(g2.id)
            assertEquals(1, adopts2.size)
            assertEquals(com.example.dalyoko.data.local.TrialAdoptionStatuses.RESULT_REVIEW, adopts2.first().status)

            // Case 3: holding the shared WorkspacePathLocks mutex blocks adopt until released (proves same lock as SnapshottingTool).
            ws.restoreBytes(rel, preBytes)
            val mgr3 = makeMgr()
            val (g3, b3) = mgr3.createTrialGroup("c-$tag", "m-$tag", "共享锁等待", 5_000_000L, "A", "B")
            val bA3 = b3.first { it.side == "A" }
            mgr3.executeBranch(g3.id, bA3.id)
            val canonical = ws.canonicalRelativePath(rel)
            val sharedLock = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical)
            sharedLock.lock()
            val deferredAdopt = async(Dispatchers.IO) { mgr3.adopt(bA3.id, null, rel, segmentIndices = null) }
            var okOut: com.example.dalyoko.harness.trial.AdoptOutcome? = null
            try {
                delay(350)
                assertFalse("持有共享路径锁期间采用必须等待同一把锁释放，不得并发写原件", deferredAdopt.isCompleted)
                sharedLock.unlock()
                okOut = withTimeout(10_000) { deferredAdopt.await() }
            } finally {
                if (sharedLock.isLocked) runCatching { sharedLock.unlock() }
                if (deferredAdopt.isActive) deferredAdopt.cancelAndJoin()
            }
            val okOutNonNull = okOut ?: throw AssertionError("adopt 未返回结果")
            assertTrue("锁释放且原件未变时采用正常完成：${okOutNonNull.message}", okOutNonNull.success)
            assertTrue(afterBytes.contentEquals(ws.readBytesIfExists(rel)!!))
        } finally {
            scope.cancel()
            delay(100)
            db.close()
            wsDir.deleteRecursively()
            workDirSafeDelete(workRoot)
            resDirSafeDelete(resRoot)
        }
        Unit
    }

    private fun workDirSafeDelete(f: File) { runCatching { f.deleteRecursively() } }
    private fun resDirSafeDelete(f: File) { runCatching { f.deleteRecursively() } }

    @Test
    fun a09_deleteConversationDataRemovesAllTablesAndFilesKeepsLedgerSharedAndWorkspace() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val cid = "del-c1-$tag"
        val keepCid = "del-c2-$tag"
        val runId = "del-run-$tag"
        val poolKey = "del-pool-$tag"
        val attemptId = "del-att-ledger-$tag"
        val filesDir = context.filesDir
        val restoredDir = File(filesDir, "restored-attachments").apply { mkdirs() }
        val exclFile = File(restoredDir, "excl-$tag.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val sharedFile = File(restoredDir, "shared-$tag.bin").apply { writeBytes(byteArrayOf(5, 6, 7)) }
        val workspaceRoot = File(filesDir, "workspace").apply { mkdirs() }
        val wsFile = File(workspaceRoot, "user-work-keep-$tag.txt").apply { writeText("用户工作区原件") }
        val schedBatchDir = File(filesDir, "scheduled-drafts/batch-$tag").apply { mkdirs() }
        val schedFile = File(schedBatchDir, "s.txt").apply { writeText("持久任务暂存附件") }
        val queueDir = File(filesDir, "queued-drafts/qbatch-$tag").apply { mkdirs() }
        val queueFile = File(queueDir, "q.txt").apply { writeText("排队暂存附件") }

        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "待删会话", "m1-$tag", "deepseek-flash", 1L, 1L))
            db.conversationDao().insert(ConversationEntity(keepCid, "保留会话", "m2-$tag", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1-$tag", cid, null, com.example.dalyoko.data.local.MessageRoles.USER, "原文机密内容", createdAt = 1L))
            db.messageDao().insert(MessageEntity("m2-$tag", keepCid, null, com.example.dalyoko.data.local.MessageRoles.USER, "另一会话原文", createdAt = 1L))
            db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("att-excl-$tag", cid, "m1-$tag", "f1", "excl.bin", "application/octet-stream", exclFile.length(), exclFile.absolutePath, createdAt = 1L),
                    AttachmentEntity("att-shr1-$tag", cid, "m1-$tag", "fsh", "shared.bin", "application/octet-stream", sharedFile.length(), sharedFile.absolutePath, createdAt = 1L),
                    AttachmentEntity("att-shr2-$tag", keepCid, "m2-$tag", "fsh2", "shared.bin", "application/octet-stream", sharedFile.length(), sharedFile.absolutePath, createdAt = 1L),
                    AttachmentEntity("att-ws-$tag", cid, "m1-$tag", "fws", "ws.txt", "text/plain", wsFile.length(), wsFile.absolutePath, createdAt = 1L),
                ),
            )
            db.contextPinDao().upsert(ContextPinEntity("pin-$tag", cid, "固定事实秘密", "m1-$tag", "m1-$tag", 1L))
            db.contextReferenceDao().upsert(ContextReferenceEntity("ref-$tag", cid, ContextReferenceKinds.MESSAGE, "m1-$tag", "m1-$tag", "label", 1L))
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ck-$tag", conversationId = cid, sourceLeafId = "m1-$tag", rootMessageId = "m1-$tag",
                    summaryItemsJson = "[]", selectedToolGroupsJson = "[]", selectedAttachmentIdsJson = "[]",
                    recentTurns = 2, v4InputTokens = 100L, v6InputTokens = 50L, createdAt = 1L,
                ),
            )
            c.persistentDraftStore.save(cid, "持久草稿原文", emptyList(), null)
            c.persistentDraftStore.save("new:$cid", "新会话临时草稿原文", emptyList(), null)
            c.persistentDraftStore.save(keepCid, "保留会话草稿", emptyList(), null)

            // Queued snapshot referencing queued-drafts staging file.
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "排队草稿原文", listOf(
                    AttachmentEntity("qa-$tag", cid, "", "qf", "q.txt", "text/plain", queueFile.length(), queueFile.absolutePath, createdAt = 1L),
                ),
                "deepseek-flash", "off", AgentPermissionMode.CHAT, DEEPSEEK_PROFILE_ID, null, null,
            )
            assertNotNull(snap)
            assertTrue(countWhere(db, "queued_sends", "conversationId = ?", arrayOf(cid)) == 1)

            // Scheduled task + spec + expected artifact + durable file.
            db.scheduledTaskDao().upsert(
                ScheduledTaskEntity(
                    id = "st-$tag", conversationId = cid, snapshotId = null, state = ScheduleStates.PENDING_CONFIRM,
                    title = "持久任务秘密", draftText = "持久任务草稿", attachmentRefsJson = JSONArray().put(JSONObject().put("localPath", schedFile.absolutePath)).toString(),
                    providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-flash", permissionMode = "ask", createdAt = 1L, updatedAt = 1L,
                ),
            )
            db.agentRunDao().insert(AgentRunEntity(runId, cid, "m1-$tag", "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            db.runAcceptanceDao().upsertSpec(
                RunAcceptanceSpecEntity(
                    runId = runId, conversationId = cid, status = "NO_EXPECTATIONS", statusLabel = "核验", expectedCount = 1, deliveredCount = 0,
                    providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-flash", permissionMode = "ask", budgetPoolKey = poolKey,
                    inputSeed = "原始输入机密", preferDemo = false, workspaceRootPath = null, createdAt = 1L, updatedAt = 1L,
                ),
            )
            db.runAcceptanceDao().upsertItems(
                listOf(
                    RunExpectedArtifactEntity(
                        id = "item-$tag", runId = runId, label = "文件", relativePath = "a.txt", format = "TXT",
                        conditionJson = "{}", deliveryChannel = "WORKSPACE_FILE", status = "MISSING", detail = "缺失细节",
                        actualSha256 = null, actualSizeBytes = 0L, consecutiveFailures = 0, lastAttemptFingerprint = null,
                        externalOpenedAt = null, userConfirmedAt = null, evidenceJson = "[]", updatedAt = 1L,
                    ),
                ),
            )
            // Keep another conversation's spec/artifact intact.
            val keepRunId = "del-keep-run-$tag"
            db.agentRunDao().insert(AgentRunEntity(keepRunId, keepCid, "m2-$tag", "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            db.runAcceptanceDao().upsertSpec(
                RunAcceptanceSpecEntity(
                    runId = keepRunId, conversationId = keepCid, status = "NO_EXPECTATIONS", statusLabel = "核验", expectedCount = 0, deliveredCount = 0,
                    providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-flash", permissionMode = "ask", budgetPoolKey = "pool-other-$tag",
                    inputSeed = "", preferDemo = false, workspaceRootPath = null, createdAt = 1L, updatedAt = 1L,
                ),
            )
            // Ledger row must survive with conversationId NULL and budget pool intact.
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity(poolKey, 50_000_000L, 50, 1L, 1L))
            db.budgetDao().insertEntryIgnore(ledgerRow(attemptId, poolKey, cid, 12_345L))
            val poolBefore = c.budgetGate.getPoolSummary(poolKey)

            // Other conversation's pin & draft & snapshot intact.
            db.contextPinDao().upsert(ContextPinEntity("pin-keep-$tag", keepCid, "保留固定事实", "m2-$tag", null, 1L))

            // Execute unified deletion via container (same path used by ChatViewModel and HomeViewModel).
            c.deleteConversationData(cid)
            delay(200)

            assertNull(db.conversationDao().get(cid))
            assertNotNull(db.conversationDao().get(keepCid))
            for (tbl in listOf("messages", "attachments", "queued_sends", "send_snapshots", "context_pins", "context_references", "context_checkpoints", "scheduled_tasks", "run_acceptance_specs", "agent_runs")) {
                assertEquals("$tbl 残留行必须为 0", 0, countWhere(db, tbl, "conversationId = ?", arrayOf(cid)))
            }
            assertEquals(0, countWhere(db, "run_expected_artifacts", "id = ?", arrayOf("item-$tag")))
            assertEquals(0, countWhere(db, "persistent_drafts", "conversationId IN (?, ?)", arrayOf(cid, "new:$cid")))
            assertEquals(1, countWhere(db, "persistent_drafts", "conversationId = ?", arrayOf(keepCid)))
            assertEquals(1, countWhere(db, "context_pins", "conversationId = ?", arrayOf(keepCid)))
            assertEquals(1, countWhere(db, "run_acceptance_specs", "conversationId = ?", arrayOf(keepCid)))
            assertEquals(1, countWhere(db, "messages", "conversationId = ?", arrayOf(keepCid)))

            val ledgerAfter = db.budgetDao().getEntry(attemptId)
            assertNotNull("费用账本记录必须保留（防删会话重置预算）", ledgerAfter)
            assertNull("账本只解绑 conversationId，不保留会话关联", ledgerAfter!!.conversationId)
            assertEquals(12_345L, ledgerAfter.settledCostMicros)
            assertEquals(poolBefore.settledMicros, c.budgetGate.getPoolSummary(poolKey).settledMicros)

            assertFalse("独占 restored-attachments 附件文件应清理", exclFile.exists())
            assertFalse("排队暂存快照附件文件应清理", queueFile.exists())
            assertFalse("持久任务暂存批次目录应清理", schedBatchDir.exists())
            assertTrue("仍被其他会话引用的共享文件绝不能删除", sharedFile.exists())
            assertTrue("工作区用户文件绝不能删除", wsFile.exists())
        } finally {
            runCatching { c.appScope.cancel() }
            exclFile.delete(); sharedFile.delete(); wsFile.delete()
            schedBatchDir.deleteRecursively(); queueDir.deleteRecursively()
            delay(100)
            db.close()
        }
        Unit
    }

    private fun shaHexStr(b: ByteArray) = sha256Bytes(b)

    private fun rewriteZipWithChecks(src: File, dst: File, transform: (String, ByteArray) -> ByteArray) {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(src.inputStream().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name != "checksums.json") entries[e.name] = zin.readBytes()
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        val out = LinkedHashMap<String, ByteArray>()
        for ((k, v) in entries) out[k] = transform(k, v)
        val checks = JSONObject()
        for ((k, v) in out) checks.put(k, JSONObject().put("sha256", shaHexStr(v)).put("sizeBytes", v.size.toLong()))
        ZipOutputStream(dst.outputStream().buffered()).use { zip ->
            for ((k, v) in out) {
                zip.putNextEntry(ZipEntry(k))
                zip.write(v)
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("checksums.json"))
            zip.write(checks.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private fun readZipEntryBytes(file: File, name: String): ByteArray? {
        ZipInputStream(file.inputStream().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == name) return zin.readBytes()
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        return null
    }

    @Test
    fun g01_g02_g03_mergeConflictKeepBothIdenticalSkipMissingFileRepairAndStrictVerify() = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val tag = UUID.randomUUID().toString().replace("-", "").take(8)
        val cid = "g-c1-$tag"
        val otherCid = "g-c2-$tag"
        val outDir = File(context.cacheDir, "g-bak-$tag").apply { mkdirs() }
        try {
            srcDb.conversationDao().insert(ConversationEntity(cid, "G 测试会话", "mA", "deepseek-flash", 1L, 10L))
            srcDb.conversationDao().insert(ConversationEntity(otherCid, "其他会话", "mX", "deepseek-flash", 1L, 10L))
            srcDb.messageDao().insert(MessageEntity("mA", cid, null, com.example.dalyoko.data.local.MessageRoles.USER, "版本A正文", createdAt = 1L))
            srcDb.messageDao().insert(MessageEntity("uSame", cid, "mA", com.example.dalyoko.data.local.MessageRoles.USER, "双方完全一致消息", createdAt = 2L))
            srcDb.messageDao().insert(MessageEntity("mX", otherCid, null, com.example.dalyoko.data.local.MessageRoles.USER, "其他会话消息", createdAt = 1L))
            val blobBytes = "原始附件字节内容".repeat(20).toByteArray(Charsets.UTF_8)
            val srcBlobFile = File(outDir, "orig-att.bin").apply { writeBytes(blobBytes) }
            srcDb.attachmentDao().insert(AttachmentEntity("attG1", cid, "mA", "fG1", "报告.txt", "text/plain", blobBytes.size.toLong(), srcBlobFile.absolutePath, createdAt = 3L))
            srcDb.attachmentDao().insert(AttachmentEntity("attOther", otherCid, "mX", "fO", "other.txt", "text/plain", 3L, null, createdAt = 4L))

            val engine = com.example.dalyoko.data.backup.DalyokoBackupEngine(srcDb, context)
            val goodZip = File(outDir, "good.dalyoko")
            assertTrue(engine.exportBackup(goodZip).ok)
            assertTrue(engine.verifyBackup(goodZip).ok)

            // --- G01 conflict keep both + identical skip; idempotent identical merge into clean DB twice ---
            val dstG01 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                dstG01.conversationDao().insert(ConversationEntity(cid, "G 测试会话（本地）", "mA", "deepseek-flash", 1L, 99L))
                dstG01.messageDao().insert(MessageEntity("mA", cid, null, com.example.dalyoko.data.local.MessageRoles.USER, "版本B本地正文（与备份同ID不同内容）", createdAt = 50L))
                dstG01.messageDao().insert(MessageEntity("uSame", cid, "mA", com.example.dalyoko.data.local.MessageRoles.USER, "双方完全一致消息", createdAt = 2L))
                val rMerge = engine.restoreBackupIntoTarget(goodZip, dstG01, com.example.dalyoko.data.backup.RestoreMode.MERGE_ORIGINAL_IDS)
                assertTrue("冲突合并本身应成功：${rMerge.reason}", rMerge.ok)
                assertTrue("必须检测到同 ID 内容冲突", rMerge.conflictCount >= 1)
                assertTrue("冲突明细字段应说明保留双方", rMerge.conflictDetails.isNotEmpty())
                assertTrue(rMerge.reason.contains("同 ID 内容冲突"))
                assertTrue(rMerge.reason.contains("完全相同，已跳过"))
                assertTrue(rMerge.reason.contains("未恢复附件"))
                assertTrue(rMerge.reason.contains("需人工选择"))
                assertTrue(rMerge.skippedIdenticalCount >= 1)

                val dstMsgs = dstG01.messageDao().getByConversation(cid)
                assertTrue("原版本 B 必须保留", dstMsgs.any { it.id == "mA" && it.content.contains("版本B本地正文") })
                assertTrue("备份版本 A 也必须恢复（以新分支节点 ID）", dstMsgs.any { it.content == "版本A正文" })
                val newConflictNode = dstMsgs.single { it.content == "版本A正文" }
                assertNotEquals("mA", newConflictNode.id)
                assertEquals(cid, newConflictNode.conversationId)
                assertEquals("双方一致消息不得被重复插入或重复跳过计数错乱", 1, dstMsgs.count { it.id == "uSame" })
                // Original tree from currentLeafId still intact.
                val convRow = dstG01.conversationDao().get(cid)!!
                assertTrue(reconstructPath(dstMsgs, convRow.currentLeafId).isNotEmpty())

                // Identical merge twice on clean target -> second merge imports 0 and no conflicts.
                val cleanDst = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
                try {
                    assertTrue(engine.restoreBackupIntoTarget(goodZip, cleanDst, com.example.dalyoko.data.backup.RestoreMode.MERGE_ORIGINAL_IDS).ok)
                    val totalBefore = cleanDst.messageDao().observeAllByConversation(cid).first().size
                    val r2 = engine.restoreBackupIntoTarget(goodZip, cleanDst, com.example.dalyoko.data.backup.RestoreMode.MERGE_ORIGINAL_IDS)
                    assertTrue(r2.ok)
                    assertEquals(0, r2.importedMessages)
                    assertEquals(0, r2.conflictCount)
                    assertTrue(r2.skippedIdenticalCount >= 1)
                    assertEquals(totalBefore, cleanDst.messageDao().observeAllByConversation(cid).first().size)
                } finally {
                    cleanDst.close()
                }
            } finally {
                dstG01.close()
            }

            // --- G02 missing local file row repaired from backup; corrupt hash file repaired too ---
            val dstG02 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                dstG02.conversationDao().insert(ConversationEntity(cid, "G 测试会话", "uSame", "deepseek-flash", 1L, 10L))
                dstG02.messageDao().insert(MessageEntity("mA", cid, null, com.example.dalyoko.data.local.MessageRoles.USER, "版本A正文", createdAt = 1L))
                dstG02.messageDao().insert(MessageEntity("uSame", cid, "mA", com.example.dalyoko.data.local.MessageRoles.USER, "双方完全一致消息", createdAt = 2L))
                val missingLocal = File(outDir, "nonexistent-local-missing.bin") // intentionally never created
                dstG02.attachmentDao().insert(AttachmentEntity("attG1", cid, "mA", "fG1", "报告.txt", "text/plain", blobBytes.size.toLong(), missingLocal.absolutePath, createdAt = 3L))
                val rG2 = engine.restoreBackupIntoTarget(goodZip, dstG02, com.example.dalyoko.data.backup.RestoreMode.MERGE_ORIGINAL_IDS)
                assertTrue("G02 恢复失败：${rG2.reason}", rG2.ok)
                assertEquals("缺失本地文件应从备份修复 1 个附件", 1, rG2.repairedAttachments)
                assertEquals(0, rG2.restoredAttachments)
                val rowAfter = dstG02.attachmentDao().getByConversation(cid).single { it.id == "attG1" }
                assertNotNull(rowAfter.localPath)
                assertTrue(File(rowAfter.localPath!!).isFile)
                assertTrue(blobBytes.contentEquals(File(rowAfter.localPath!!).readBytes()))
                assertTrue("修复后的附件行不能被 A09 清理逻辑误删（文件真实存在且被引用）", sha256Bytes(File(rowAfter.localPath!!).readBytes()) == sha256Bytes(blobBytes))
            } finally {
                dstG02.close()
            }

            // --- G03 strict verify: duplicates, cross-conv selectedAttachmentIds, dangling summary ref, counts mismatch ---
            // 1) duplicate message ID in messages.json
            val dupMsgZip = File(outDir, "dup-msg.dalyoko")
            rewriteZipWithChecks(goodZip, dupMsgZip) { name, bytes ->
                if (name != "tables/messages.json") bytes
                else {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    arr.put(arr.getJSONObject(0)) // duplicate exact message object (same id!)
                    arr.toString().toByteArray(Charsets.UTF_8)
                }
            }
            val vDupMsg = engine.verifyBackup(dupMsgZip)
            assertFalse(vDupMsg.ok)
            assertTrue("重复消息 ID 必须指明原因：${vDupMsg.reason}", vDupMsg.reason.contains("重复"))

            // 2) duplicate attachment ID
            val dupAttZip = File(outDir, "dup-att.dalyoko")
            rewriteZipWithChecks(goodZip, dupAttZip) { name, bytes ->
                if (name != "tables/attachments.json") bytes
                else {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    val first = arr.getJSONObject(0)
                    arr.put(JSONObject(first.toString()))
                    arr.toString().toByteArray(Charsets.UTF_8)
                }
            }
            assertTrue(engine.verifyBackup(dupAttZip).let { !it.ok && it.reason.contains("重复") })

            // 3) duplicate conversation ID
            val dupConvZip = File(outDir, "dup-conv.dalyoko")
            rewriteZipWithChecks(goodZip, dupConvZip) { name, bytes ->
                if (name != "tables/conversations.json") bytes
                else {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    arr.put(arr.getJSONObject(0))
                    arr.toString().toByteArray(Charsets.UTF_8)
                }
            }
            assertTrue(!engine.verifyBackup(dupConvZip).ok)

            // 4) checkpoint selectedAttachmentIds cross-conversation reference (ck in cid -> attOther in otherCid)
            val crossAttCkZip = File(outDir, "cross-att-ck.dalyoko")
            rewriteZipWithChecks(goodZip, crossAttCkZip) { name, bytes ->
                when (name) {
                    "tables/context_checkpoints.json" -> {
                        val arr = JSONArray()
                        arr.put(
                            JSONObject()
                                .put("id", "ck-cross-test").put("conversationId", cid).put("sourceLeafId", "mA").put("rootMessageId", "mA")
                                .put("summaryItemsJson", "[]").put("selectedToolGroupsJson", "[]")
                                .put("selectedAttachmentIdsJson", JSONArray(listOf("attOther")).toString())
                                .put("recentTurns", 2).put("v4InputTokens", 10).put("v6InputTokens", 5).put("createdAt", 10),
                        )
                        arr.toString().toByteArray(Charsets.UTF_8)
                    }
                    "manifest.json" -> {
                        val m = JSONObject(String(bytes, Charsets.UTF_8))
                        val counts = m.getJSONObject("counts")
                        counts.put("contextCheckpoints", 1)
                        m.toString().toByteArray(Charsets.UTF_8)
                    }
                    else -> bytes
                }
            }
            val vCrossCk = engine.verifyBackup(crossAttCkZip)
            assertFalse(vCrossCk.ok)
            assertTrue(vCrossCk.reason.contains("跨会话") || vCrossCk.reason.contains("附件"))

            // 5) checkpoint summaryItemsJson sourceMessageIds dangling ref
            val danglingSummaryZip = File(outDir, "dangling-sum.dalyoko")
            rewriteZipWithChecks(goodZip, danglingSummaryZip) { name, bytes ->
                when (name) {
                    "tables/context_checkpoints.json" -> {
                        val arr = JSONArray()
                        arr.put(
                            JSONObject()
                                .put("id", "ck-dangle-test").put("conversationId", cid).put("sourceLeafId", "mA").put("rootMessageId", "mA")
                                .put("summaryItemsJson", JSONArray().put(JSONObject().put("label", "x").put("text", "y").put("sourceMessageIds", JSONArray(listOf("missing-msg-xyz")))).toString())
                                .put("selectedToolGroupsJson", "[]").put("selectedAttachmentIdsJson", "[]")
                                .put("recentTurns", 2).put("v4InputTokens", 10).put("v6InputTokens", 5).put("createdAt", 10),
                        )
                        arr.toString().toByteArray(Charsets.UTF_8)
                    }
                    "manifest.json" -> {
                        val m = JSONObject(String(bytes, Charsets.UTF_8))
                        m.getJSONObject("counts").put("contextCheckpoints", 1)
                        m.toString().toByteArray(Charsets.UTF_8)
                    }
                    else -> bytes
                }
            }
            val vDangle = engine.verifyBackup(danglingSummaryZip)
            assertFalse(vDangle.ok)

            // 6) manifest.counts mismatch with untouched valid tables -> rejected.
            val countMismatchZip = File(outDir, "count-mismatch.dalyoko")
            rewriteZipWithChecks(goodZip, countMismatchZip) { name, bytes ->
                if (name != "manifest.json") bytes
                else {
                    val m = JSONObject(String(bytes, Charsets.UTF_8))
                    m.getJSONObject("counts").put("messages", 9999)
                    m.toString().toByteArray(Charsets.UTF_8)
                }
            }
            val vCount = engine.verifyBackup(countMismatchZip)
            assertFalse(vCount.ok)
            assertTrue(vCount.reason.contains("数量") || vCount.reason.contains("不一致"))

            // Control still passes.
            assertTrue(engine.verifyBackup(goodZip).ok)
        } finally {
            srcDb.close()
            outDir.deleteRecursively()
            runCatching { File(context.filesDir, "restored-attachments").listFiles()?.filter { it.name.startsWith("attG1-repair") }?.forEach { it.delete() } }
        }
        Unit
    }
}
