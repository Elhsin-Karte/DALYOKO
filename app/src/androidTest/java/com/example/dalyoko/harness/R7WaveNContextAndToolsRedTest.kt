package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveNContextAndToolsRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private class Guard(
        private val s: SettingsStore,
        private val demo: Boolean,
        private val perm: AgentPermissionMode,
        private val provider: String,
        private val model: String,
    ) {
        suspend fun restore() {
            runCatching { s.setDemoMode(demo) }
            runCatching { s.setPermissionMode(perm) }
            runCatching { s.selectActiveProvider(provider, model) }
        }
    }

    private suspend fun guard(c: AppContainer): Guard = Guard(
        c.settingsStore, c.settingsStore.demoModeEnabled.first(), c.settingsStore.permissionMode.first(),
        c.settingsStore.activeProviderId.first(), c.settingsStore.defaultModel.first(),
    )

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase, vms: List<ChatViewModel> = emptyList(), extraFiles: File? = null) {
        vms.forEach { vm -> runCatching { withTimeout(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } } }
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching { withTimeout(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { extraFiles?.deleteRecursively() }
        g.restore()
        db.close()
    }

    private class CtxPack(val root: File, val cid: String)

    private suspend fun seedCheckpointConversation(db: AppDatabase, cid: String, selectedIdsJson: String = """["attA","attC"]"""): CtxPack {
        db.conversationDao().insert(ConversationEntity(cid, "检查点队列会话", "m4", "deepseek-chat", 1L, 1L))
        db.messageDao().insertAll(
            listOf(
                MessageEntity("m0", cid, null, MessageRoles.USER, "根问题带三个附件", createdAt = 1L, status = "COMPLETED"),
                MessageEntity("m1", cid, "m0", MessageRoles.ASSISTANT, "回答1", createdAt = 2L, status = "COMPLETED"),
                MessageEntity("m2", cid, "m1", MessageRoles.USER, "第二轮", createdAt = 3L, status = "COMPLETED"),
                MessageEntity("m3", cid, "m2", MessageRoles.ASSISTANT, "回答3", createdAt = 4L, status = "COMPLETED"),
                MessageEntity("m4", cid, "m3", MessageRoles.USER, "第四轮", createdAt = 5L, status = "COMPLETED"),
            ),
        )
        val rootDir = File(context.cacheDir, "r7n75-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val fa = File(rootDir, "A.pdf").apply { writeText("CONTENT_A_PDF_R7", Charsets.UTF_8) }
        val fb = File(rootDir, "B.pdf").apply { writeText("CONTENT_B_PDF_R7", Charsets.UTF_8) }
        val fc = File(rootDir, "C.pdf").apply { writeText("CONTENT_C_PDF_R7", Charsets.UTF_8) }
        db.attachmentDao().insertAll(
            listOf(
                AttachmentEntity("attA", cid, "m0", "fa", "A.pdf", "application/pdf", fa.length(), fa.absolutePath, isImage = false, createdAt = 1L),
                AttachmentEntity("attB", cid, "m0", "fb", "B.pdf", "application/pdf", fb.length(), fb.absolutePath, isImage = false, createdAt = 1L),
                AttachmentEntity("attC", cid, "m0", "fc", "C.pdf", "application/pdf", fc.length(), fc.absolutePath, isImage = false, createdAt = 1L),
            ),
        )
        db.contextCheckpointMetaDao().upsert(
            ContextCheckpointMetaEntity(
                id = "ck-$cid", conversationId = cid, sourceLeafId = "m4", rootMessageId = "m0",
                summaryItemsJson = "[]", selectedToolGroupsJson = "[]",
                selectedAttachmentIdsJson = selectedIdsJson, recentTurns = 1,
                v4InputTokens = 100, v6InputTokens = 50, createdAt = 10L,
            ),
        )
        return CtxPack(rootDir, cid)
    }

    private fun fileIdsOf(messages: List<AgentMessage>): List<String> =
        messages.flatMap { m -> m.contentBlocks.orEmpty() }
            .mapNotNull { it as? JsonObject }
            .filter { (it["type"] as? JsonPrimitive)?.contentOrNull == "file" }
            .mapNotNull { (it["file_id"] as? JsonPrimitive)?.contentOrNull }

    private inner class QueueHarness(
        val db: AppDatabase,
        val c: AppContainer,
        val g: Guard,
        val scope: CoroutineScope,
        val cid: String,
        val pack: CtxPack,
        val requests: CopyOnWriteArrayList<List<AgentMessage>>,
        val round1Gate: CompletableDeferred<Unit>,
        val round1Started: CompletableDeferred<Unit>,
        val modelCalls: AtomicInteger,
        val coord: TaskCoordinator,
        val vm: ChatViewModel,
    ) {
        suspend fun close() = cleanup(c, scope, g, db, listOf(vm), pack.root)
    }

    private suspend fun setupQueueHarness(tag: String, selectedIdsJson: String = """["attA","attC"]"""): QueueHarness {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r7n75-$tag"
        val pack = seedCheckpointConversation(db, cid, selectedIdsJson)
        c.settingsStore.setDemoMode(true)
        c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
        c.settingsStore.selectActiveProvider(DEEPSEEK_PROFILE_ID, "deepseek-chat")
        withTimeout(5_000) { while (!c.isDemoModeActive() || c.activeProviderIdOrSelf() != DEEPSEEK_PROFILE_ID) delay(20) }

        val requests = CopyOnWriteArrayList<List<AgentMessage>>()
        val round1Gate = CompletableDeferred<Unit>()
        val round1Started = CompletableDeferred<Unit>()
        val modelCalls = AtomicInteger(0)
        val model = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                val isRound1 = request.messages.any { it.role == AgentRole.USER && it.content == "第一轮基线问题" } &&
                    request.messages.none { it.role == AgentRole.USER && it.content.contains("继续比较") }
                requests.add(request.messages)
                if (isRound1 && n == 1) {
                    round1Started.complete(Unit)
                    round1Gate.await()
                    return ModelResponse(content = "第一轮自然完成回答")
                }
                return ModelResponse(content = "后续回答 $n")
            }
        }
        val coord = TaskCoordinator(
            container = c, scope = scope, provider = { _, _ -> model },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
        )
        val vm = ChatViewModel(c, cid, fresh = false, coordinatorOverride = coord)
        withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }

        // Start round 1 directly so conversation is busy; queue item will chain onto round 1's natural completion.
        val chat = c.repository.getConversation(cid)!!
        val p1 = planTurn(
            id = cid, conversation = chat, all = db.messageDao().getByConversation(cid),
            attachments = db.attachmentDao().getByConversation(cid),
            text = "第一轮基线问题", drafts = emptyList(), model = "deepseek-chat", thinking = "auto",
            taskMode = false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
        ).copy(expectedDemoMode = true, budgetPoolKey = "task:user:r7n75-$tag")
        assertTrue("前置第一轮任务必须能启动", coord.start(p1))
        withTimeoutOrNull(8_000) { round1Started.await() }
        assertTrue("第一轮模型调用必须已进入挂起点", round1Started.isCompleted)

        val env = QueueHarness(db, c, g, scope, cid, pack, requests, round1Gate, round1Started, modelCalls, coord, vm)
        try {
            return env
        } catch (t: Throwable) {
            round1Gate.complete(Unit)
            env.close()
            throw t
        }
    }

    private suspend fun AppContainer.activeProviderIdOrSelf(): String? = settingsStore.activeProviderId.first()

    private suspend fun runQueuedRound(h: QueueHarness, draftText: String, stagedAtt: AttachmentEntity?, beforeDrain: suspend () -> Unit = {}) {
        withContext(Dispatchers.Main) {
            h.vm.draft.value = draftText
            h.vm.staged.value = if (stagedAtt != null) listOf(stagedAtt) else emptyList()
            h.vm.enqueueDraft()
        }
        withTimeoutOrNull(8_000) {
            while (h.db.queuedSendDao().getByConversation(h.cid).isEmpty()) delay(30)
            true
        }
        assertTrue("排队项必须已写入 queued_sends", h.db.queuedSendDao().getByConversation(h.cid).isNotEmpty())
        beforeDrain()

        h.round1Gate.complete(Unit)
        // Real product auto-drain path: ChatViewModel observes round 1 natural completion and calls triggerDrain().
        withTimeoutOrNull(20_000) {
            val done = h.requests.any { msgs -> msgs.any { it.role == AgentRole.USER && it.content == draftText } } &&
                !h.coord.busy(h.cid) &&
                h.db.agentRunDao().getLatestForConversation(h.cid)?.status == RunStatuses.COMPLETED &&
                h.db.queuedSendDao().getByConversation(h.cid).isEmpty()
            if (!done) delay(60)
            done
        }
        delay(500)
    }

    @Test
    fun t47_queuePlainTextWithCheckpointACIncludesBothInFinalModelRequest(): Unit = runBlocking {
        val h = setupQueueHarness("t47")
        try {
            // Normal non-queue projection baseline works (proves queue-specific regression).
            val chat = h.c.repository.getConversation(h.cid)!!
            val normalPlan = planTurn(
                h.cid, chat, h.db.messageDao().getByConversation(h.cid), h.db.attachmentDao().getByConversation(h.cid),
                "普通发送对照", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).withCheckpointAttachmentSelection(h.db)
            assertEquals("对照基线：普通发送路径应选中检查点 A、C", setOf("attA", "attC"), normalPlan.selectedFiles.map { it.id }.toSet())

            runQueuedRound(h, "继续比较两篇论文的实验结果", null)
            val qReq = h.requests.lastOrNull { msgs -> msgs.any { it.role == AgentRole.USER && it.content == "继续比较两篇论文的实验结果" } }
            assertNotNull("排队消息最终模型请求必须已发起", qReq)
            val fileIds = fileIdsOf(qReq!!)
            assertEquals(
                "T47: 普通自动队列纯文本消息在最终模型请求中必须携带检查点附件 A、C 且不含未选 B（实际 fileIds=$fileIds）",
                setOf("demo-offline-file-attA", "demo-offline-file-attC"), fileIds.toSet(),
            )
            assertEquals(2, fileIds.size)
        } finally {
            h.round1Gate.complete(Unit)
            h.close()
        }
    }

    @Test
    fun t48_queueNewDraftDWithCheckpointACIncludesACDInFinalModelRequest(): Unit = runBlocking {
        val h = setupQueueHarness("t48")
        try {
            val dFile = File(h.pack.root, "D-new.pdf").apply { writeText("CONTENT_D_NEW_R7", Charsets.UTF_8) }
            val attD = AttachmentEntity(
                id = "attD-staged", conversationId = h.cid, messageId = "", fileId = "fd",
                fileName = "D-new.pdf", mimeType = "application/pdf", sizeBytes = dFile.length(),
                localPath = dFile.absolutePath, isImage = false, createdAt = 20L,
            )
            runQueuedRound(h, "继续比较并参考新附件D", attD)
            val qReq = h.requests.lastOrNull { msgs -> msgs.any { it.role == AgentRole.USER && it.content == "继续比较并参考新附件D" } }
            assertNotNull(qReq)
            val fileIds = fileIdsOf(qReq!!)
            assertEquals("T48: 检查点 A、C 与新附件 D 都应进入最终模型请求（实际=$fileIds）", 3, fileIds.toSet().size)
            assertTrue("A 必须在请求中：$fileIds", "demo-offline-file-attA" in fileIds)
            assertTrue("C 必须在请求中：$fileIds", "demo-offline-file-attC" in fileIds)
            assertFalse("未选中的 B 不得混入：$fileIds", "demo-offline-file-attB" in fileIds)
        } finally {
            h.round1Gate.complete(Unit)
            h.close()
        }
    }

    @Test
    fun t47b_explicitEmptyCheckpointSelectionYieldsZeroFilesInQueueRequest(): Unit = runBlocking {
        val h = setupQueueHarness("t47b", selectedIdsJson = "[]")
        try {
            runQueuedRound(h, "明确禁用附件后的队列消息", null)
            val qReq = h.requests.lastOrNull { msgs -> msgs.any { it.role == AgentRole.USER && it.content == "明确禁用附件后的队列消息" } }
            assertNotNull(qReq)
            val fileIds = fileIdsOf(qReq!!)
            assertEquals("检查点显式选择空集合时队列请求不得自动夹带 A、C 附件", emptySet<String>(), fileIds.toSet())
        } finally {
            h.round1Gate.complete(Unit)
            h.close()
        }
    }

    @Test
    fun n75_queueSnapshotMustNotPickUpCheckpointAttachmentsSelectedAfterEnqueue(): Unit = runBlocking {
        val h = setupQueueHarness("n75late", selectedIdsJson = """["attA"]""")
        try {
            runQueuedRound(h, "入队后才改检查点测试", null, beforeDrain = {
                val meta = h.db.contextCheckpointMetaDao().getByRootMessageId("m0")!!
                h.db.contextCheckpointMetaDao().upsert(meta.copy(selectedAttachmentIdsJson = """["attA","attC"]"""))
            })
            val qReq = h.requests.lastOrNull { msgs -> msgs.any { it.role == AgentRole.USER && it.content == "入队后才改检查点测试" } }
            assertNotNull(qReq)
            val fileIds = fileIdsOf(qReq!!)
            assertTrue("入队时已选的 A 必须在请求中：$fileIds", "demo-offline-file-attA" in fileIds)
            assertFalse("入队后才加入检查点的 C 不得混入旧队列任务：$fileIds", "demo-offline-file-attC" in fileIds)
        } finally {
            h.round1Gate.complete(Unit)
            h.close()
        }
    }

    @Test
    fun t49_rebindFixedNullRootTaskPreservesNullBranchAndDoesNotAbsorbFutureMessages(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r7n79-rebind"
        var vm: ChatViewModel? = null
        val prevKey = c.apiKeyStore.load(DEEPSEEK_PROFILE_ID)
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            c.settingsStore.selectActiveProvider(DEEPSEEK_PROFILE_ID, "deepseek-flash")
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val viewModel = ChatViewModel(c, cid, fresh = true)
            vm = viewModel
            withContext(Dispatchers.Main) { viewModel.draft.value = "明天上午提醒我复习" }
            viewModel.enqueueCurrentDraftToPersistentSchedule()
            var task = withTimeoutOrNull(8_000) {
                var t = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                while (t == null) {
                    delay(30)
                    t = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                }
                t
            }
            assertNotNull("持久任务必须已创建", task)
            assertNull("前置：空根任务 branchLeafId 为 null", task!!.branchLeafId)

            db.messageDao().insert(MessageEntity("mFutN79", cid, null, MessageRoles.USER, "FUTURE_N79_SHOULD_NOT_BE_ABSORBED 未来资料", createdAt = 500L, status = "COMPLETED"))
            db.openHelper.writableDatabase.execSQL("UPDATE conversations SET currentLeafId = ? WHERE id = ?", arrayOf("mFutN79", cid))

            c.apiKeyStore.save("sk-rotated-n79-${UUID.randomUUID().toString().take(6)}", DEEPSEEK_PROFILE_ID)
            val ok = c.rebindScheduledTaskSnapshot(task.id)
            assertTrue("凭据变化后环境重绑应成功", ok)

            val taskAfter = db.scheduledTaskDao().get(task.id)!!
            val snapAfter = db.sendSnapshotDao().get(taskAfter.snapshotId!!)!!
            assertNull("N79: 环境重绑不得改变任务绑定的固定空根 branchLeafId", taskAfter.branchLeafId)
            assertNull("N79: 重绑后快照 expectedLeaf 也必须保持 null 固定空根", snapAfter.expectedLeaf)

            val execPlan = c.buildScheduledExecutionTurnPlan(taskAfter, chosenDrafts = emptyList(), whitelist = null)
            assertFalse(
                "N79: 重绑后执行任务不得吸收创建任务之后新增的历史消息",
                execPlan.selected.any { it.content.contains("FUTURE_N79_SHOULD_NOT_BE_ABSORBED") },
            )
            assertNull("固定空根任务的提问必须挂在 null 根上（parentId=null）", execPlan.user.parentId)
        } finally {
            runCatching { if (prevKey != null) c.apiKeyStore.save(prevKey, DEEPSEEK_PROFILE_ID) else c.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            cleanup(c, scope, g, db, listOfNotNull(vm))
        }
    }

    @Test
    fun t53_toolErrorMetaConsistentAcrossTaskCenterWireReplayAndSimulatedRestart(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r7n82-toolerr"
        val toolExecs = AtomicInteger(0)
        val requests = CopyOnWriteArrayList<List<AgentMessage>>()
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.ASK)

            val logTool = object : Tool {
                override val spec = ToolSpec(
                    "log_reader", "读取渲染日志",
                    """{"type":"object","properties":{},"additionalProperties":false}""",
                    ToolRisk.READ_ONLY,
                )
                override suspend fun execute(argumentsJson: String): String {
                    toolExecs.incrementAndGet()
                    return "ERROR: failed to initialize renderer\nINFO: renderer restarted"
                }
            }
            fun makeModel(sink: MutableList<List<AgentMessage>>) = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    val snap = request.messages.toList()
                    requests.add(snap)
                    sink.add(snap)
                    val hasOurToolResult = snap.any { it.role == AgentRole.TOOL && it.toolCallId == "tc-log-1" }
                    return if (!hasOurToolResult) {
                        ModelResponse(content = "", toolCalls = listOf(ToolCall("tc-log-1", "log_reader", "{}")))
                    } else {
                        ModelResponse(content = "已理解日志并总结完成")
                    }
                }
            }
            val model = makeModel(mutableListOf())
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { listOf(logTool) },
            )

            val p1 = planTurn(
                cid, null, emptyList(), emptyList(), "读取渲染日志", emptyList(), "deepseek-flash", "off",
                taskMode = true, permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(expectedDemoMode = true, budgetPoolKey = "pool-t53-1-$cid")
            assertTrue(coord.start(p1))
            withTimeout(20_000) { while (coord.busy(cid) || db.agentRunDao().getLatestForConversation(cid)?.status != RunStatuses.COMPLETED) delay(60) }
            assertEquals("前置工具必须实际执行 1 次", 1, toolExecs.get())
            assertTrue("工具正文以 ERROR: 开头但执行成功，消息内容本身不改写", db.messageDao().getByConversation(cid).any { it.role == MessageRoles.TOOL && it.content.startsWith("ERROR: failed to initialize renderer") })

            val run1 = db.agentRunDao().getLatestForConversation(cid)!!
            val steps1 = db.agentRunDao().getSteps(run1.id)
            val trStep = steps1.lastOrNull { it.kind == "TOOL_RESULT" && (it.title.contains("已返回") || it.title.contains("未完成")) }
            assertNotNull("任务中心必须有 TOOL_RESULT 步骤", trStep)
            assertTrue("N82: 工具成功返回 ERROR: 开头文本时任务中心必须显示成功（已返回）而非未完成，实际=${trStep!!.title}", trStep.title.contains("已返回") && !trStep.title.contains("未完成"))
            assertTrue("N82: 工具结构化错误标记必须持久化到运行步骤元数据 run_steps", steps1.any { it.kind == "TOOL_RESULT_META" })

            // Next turn history replay (same coordinator).
            val chat1 = c.repository.getConversation(cid)!!
            val p2 = planTurn(
                cid, chat1, db.messageDao().getByConversation(cid), emptyList(), "第二轮追问日志", emptyList(), "deepseek-flash", "off",
                taskMode = true, permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(expectedDemoMode = true, budgetPoolKey = "pool-t53-2-$cid")
            val beforeP2 = requests.size
            assertTrue(coord.start(p2))
            withTimeout(20_000) { while (coord.busy(cid) || requests.size <= beforeP2) delay(50) }
            withTimeout(10_000) { while (coord.busy(cid)) delay(50) }
            val req2 = requests.firstOrNull { msgs -> msgs.any { it.role == AgentRole.USER && it.content == "第二轮追问日志" } }
            assertNotNull("第二轮模型请求必须已发起", req2)
            val toolMsg2 = req2!!.firstOrNull { it.role == AgentRole.TOOL && it.toolCallId == "tc-log-1" }
            assertNotNull("历史回放请求必须包含该 tool 消息", toolMsg2)
            assertEquals("N82: 下一轮历史回放必须恢复 toolIsError=false 而非按正文 ERROR: 前缀猜成失败", false, toolMsg2!!.toolIsError)

            // Simulated restart: brand-new TaskCoordinator with fresh memory over the same persisted Room DB.
            val req3List = CopyOnWriteArrayList<List<AgentMessage>>()
            val coord2 = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ ->
                    object : ModelProvider {
                        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                            req3List.add(request.messages.toList())
                            return ModelResponse(content = "重启后第三轮完成")
                        }
                    }
                },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { listOf(logTool) },
            )
            val chat2 = c.repository.getConversation(cid)!!
            val p3 = planTurn(
                cid, chat2, db.messageDao().getByConversation(cid), emptyList(), "重启后第三轮问题", emptyList(), "deepseek-flash", "off",
                taskMode = true, permissionMode = AgentPermissionMode.ASK, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(expectedDemoMode = true, budgetPoolKey = "pool-t53-3-$cid")
            assertTrue(coord2.start(p3))
            withTimeout(20_000) { while (coord2.busy(cid) || req3List.isEmpty()) delay(50) }
            val toolMsg3 = req3List.first().firstOrNull { it.role == AgentRole.TOOL && it.toolCallId == "tc-log-1" }
            assertNotNull(toolMsg3)
            assertEquals("N82: 模拟重启后从历史回放 toolIsError 仍必须为 false", false, toolMsg3!!.toolIsError)
        } finally {
            cleanup(c, scope, g, db)
        }
    }
}
