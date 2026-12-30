package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveJFrozenContextRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private class CtxPack(val root: File, val cid: String, val fA: File, val fB: File, val fC: File)

    private suspend fun populateCheckpointConversation(db: AppDatabase, cid: String): CtxPack {
        db.conversationDao().insert(ConversationEntity(cid, "检查点会话", "m4", "deepseek-chat", 1L, 1L))
        db.messageDao().insertAll(
            listOf(
                MessageEntity("m0", cid, null, MessageRoles.USER, "根问题带三个附件", createdAt = 1L, status = "COMPLETED"),
                MessageEntity("m1", cid, "m0", MessageRoles.ASSISTANT, "回答1", createdAt = 2L, status = "COMPLETED"),
                MessageEntity("m2", cid, "m1", MessageRoles.USER, "第二轮", createdAt = 3L, status = "COMPLETED"),
                MessageEntity("m3", cid, "m2", MessageRoles.ASSISTANT, "回答3", createdAt = 4L, status = "COMPLETED"),
                MessageEntity("m4", cid, "m3", MessageRoles.USER, "第四轮", createdAt = 5L, status = "COMPLETED"),
            ),
        )
        val rootDir = File(context.cacheDir, "wj-ck-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val fa = File(rootDir, "A.pdf").apply { writeText("CONTENT_A_PDF", Charsets.UTF_8) }
        val fb = File(rootDir, "B.pdf").apply { writeText("CONTENT_B_PDF", Charsets.UTF_8) }
        val fc = File(rootDir, "C.pdf").apply { writeText("CONTENT_C_PDF", Charsets.UTF_8) }
        db.attachmentDao().insertAll(
            listOf(
                AttachmentEntity("attA", cid, "m0", "fa", "A.pdf", "application/pdf", fa.length(), fa.absolutePath, createdAt = 1L),
                AttachmentEntity("attB", cid, "m0", "fb", "B.pdf", "application/pdf", fb.length(), fb.absolutePath, createdAt = 1L),
                AttachmentEntity("attC", cid, "m0", "fc", "C.pdf", "application/pdf", fc.length(), fc.absolutePath, createdAt = 1L),
            ),
        )
        db.contextCheckpointMetaDao().upsert(
            ContextCheckpointMetaEntity(
                id = "ck-$cid", conversationId = cid, sourceLeafId = "m4", rootMessageId = "m0",
                summaryItemsJson = "[]", selectedToolGroupsJson = "[]",
                selectedAttachmentIdsJson = """["attA","attC"]""", recentTurns = 1,
                v4InputTokens = 100, v6InputTokens = 50, createdAt = 10L,
            ),
        )
        return CtxPack(rootDir, cid, fa, fb, fc)
    }

    @Test
    fun n64EmptyBranchTaskDoesNotAbsorbFutureMessagesOrAttachments(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wj-n64-empty"
        val settings = c.settingsStore
        val prevPerm = settings.permissionMode.first()
        val prevDemo = settings.demoModeEnabled.first()
        val fLate = File(context.cacheDir, "late-att-${UUID.randomUUID().toString().take(8)}.pdf").apply { writeText("LATE_PDF_BODY") }
        try {
            c.recovered.await()
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            settings.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            val vm = ChatViewModel(c, cid, fresh = true)
            try {
                withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }
                vm.draft.value = "请帮我整理普通复习计划"
                vm.staged.value = emptyList()
                vm.enqueueCurrentDraftToPersistentSchedule()
                var task: ScheduledTaskEntity? = null
                withTimeout(8_000) {
                    while (task == null) {
                        task = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                        if (task == null) delay(30)
                    }
                }
                val t0 = task!!
                assertNull("前置条件：空会话创建时任务绑定 branchLeafId 为 null", t0.branchLeafId)

                // User subsequently sends new message with unique marker + new PDF in same conversation
                db.messageDao().insert(MessageEntity("mFut", cid, null, MessageRoles.USER, "ONLY_B_731 后来补充的实验数据", createdAt = 100L, status = "COMPLETED"))
                db.attachmentDao().insert(AttachmentEntity("attLate", cid, "mFut", "fl", "late.pdf", "application/pdf", fLate.length(), fLate.absolutePath, createdAt = 101L))
                db.openHelper.writableDatabase.execSQL("UPDATE conversations SET currentLeafId = ? WHERE id = ?", arrayOf("mFut", cid))

                val taskFresh = db.scheduledTaskDao().get(t0.id)!!
                val execPlan = c.buildScheduledExecutionTurnPlan(taskFresh, chosenDrafts = emptyList(), whitelist = null)
                val uploaded = ArrayList<String>()
                val req = execPlan.toRequestMessages(
                    canReuseRemoteFileId = { false },
                    upload = { a, _ -> uploaded.add(a.fileName); "fid_${a.id}" },
                )
                val reqBodyText = req.joinToString("\n") { m -> m.content + " " + (m.contentBlocks?.toString() ?: "") }
                assertFalse("N64: 空根创建的任务绝不能在请求中吸收后续 ONLY_B_731 消息", reqBodyText.contains("ONLY_B_731"))
                assertFalse("N64: 后续新增的 late.pdf 不得进入执行附件或被上传", "late.pdf" in uploaded || execPlan.selectedFiles.any { it.fileName == "late.pdf" })
                assertNull("N64: 固定空根任务的提示消息应接在空根（parentId=null）而非后来新增的 mFut 上", execPlan.user.parentId)
                assertEquals(0, uploaded.size)
                Unit
            } finally {
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { settings.setPermissionMode(prevPerm) }
            runCatching { c.appScope.cancel() }
            db.close()
            fLate.delete()
        }
        Unit
    }

    @Test
    fun n65CheckpointSelectionReachesTaskRequestAndExcludesBInBothHistoryModes(): Unit = runBlocking {
        val cid = "c-wj-n65-ctx"
        val db = newDb()
        val c = AppContainer(context, db)
        val settings = c.settingsStore
        val prevPerm = settings.permissionMode.first()
        var pack: CtxPack? = null
        try {
            c.recovered.await()
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            pack = populateCheckpointConversation(db, cid)
            val vm = ChatViewModel(c, cid, fresh = false)
            try {
                withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }
                vm.draft.value = "执行检查点附件任务"
                vm.staged.value = emptyList()
                vm.enqueueCurrentDraftToPersistentSchedule()
                var task: ScheduledTaskEntity? = null
                withTimeout(8_000) {
                    while (task == null) {
                        task = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                        if (task == null) delay(30)
                    }
                }
                val tRow = db.scheduledTaskDao().get(task!!.id)!!
                // Case 1: default full history includes m0 - checkpoint still governs: A & C in, B out
                val execPlan1 = c.buildScheduledExecutionTurnPlan(tRow, chosenDrafts = emptyList(), whitelist = null)
                assertEquals("CTX-01: 检查点选中 A/C 时即使原消息可见也不得把未选中的 B.pdf 混入", setOf("A.pdf", "C.pdf"), execPlan1.selectedFiles.map { it.fileName }.toSet())
                assertEquals(2, execPlan1.selectedFiles.size)
                val uploaded1 = ArrayList<String>()
                val req1 = execPlan1.toRequestMessages(canReuseRemoteFileId = { false }, upload = { a, _ -> uploaded1.add(a.fileName); "fid_" + a.fileName })
                assertEquals(setOf("A.pdf", "C.pdf"), uploaded1.toSet())
                assertEquals(2, uploaded1.size)
                assertEquals(2, req1.joinToString("\n") { m -> m.contentBlocks?.toString().orEmpty() }.split("file_id").size - 1)

                // Case 2 (CTX-02): historyLimit narrows so origin m0 outside visible window - A & C must still come from snapshot/checkpoint
                val sid = tRow.snapshotId!!
                val snap0 = db.sendSnapshotDao().get(sid)!!
                db.sendSnapshotDao().upsert(snap0.copy(historyLimit = 3))
                val execPlan2 = c.buildScheduledExecutionTurnPlan(db.scheduledTaskDao().get(tRow.id)!!, chosenDrafts = emptyList(), whitelist = null)
                assertTrue("前置说明 m0 已被 historyLimit 排除在 selected 之外", execPlan2.selected.none { it.id == "m0" })
                assertEquals("CTX-02: 原消息不在普通历史窗口内时检查点选中的 A/C 仍须按快照进入执行", setOf("A.pdf", "C.pdf"), execPlan2.selectedFiles.map { it.fileName }.toSet())
                assertEquals(2, execPlan2.selectedFiles.size)
                Unit
            } finally {
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            runCatching { settings.setPermissionMode(prevPerm) }
            runCatching { c.appScope.cancel() }
            db.close()
            pack?.root?.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n65CheckpointAttachmentMissingCBlocksExecutionWithoutStartingRun(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wj-n65-ctx04"
        val settings = c.settingsStore
        val prevPerm = settings.permissionMode.first()
        val prevDemo = settings.demoModeEnabled.first()
        try {
            c.recovered.await()
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            settings.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            db.conversationDao().insert(ConversationEntity(cid, "CTX04会话", "m4", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "根问题", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("m1", cid, "m0", MessageRoles.ASSISTANT, "答1", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("m2", cid, "m1", MessageRoles.USER, "问2", createdAt = 3L, status = "COMPLETED"),
                    MessageEntity("m3", cid, "m2", MessageRoles.ASSISTANT, "答3", createdAt = 4L, status = "COMPLETED"),
                    MessageEntity("m4", cid, "m3", MessageRoles.USER, "问4", createdAt = 5L, status = "COMPLETED"),
                ),
            )
            val dir = File(context.cacheDir, "ctx04-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            val fa = File(dir, "A.pdf").apply { writeText("A_BYTES") }
            val fc = File(dir, "C.pdf").apply { writeText("C_BYTES") }
            val attA = AttachmentEntity("attA", cid, "m0", "fa", "A.pdf", "application/pdf", fa.length(), fa.absolutePath, createdAt = 1L)
            val attC = AttachmentEntity("attC", cid, "m0", "fc", "C.pdf", "application/pdf", fc.length(), fc.absolutePath, createdAt = 1L)
            db.attachmentDao().insertAll(listOf(attA, attC))
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ck04", conversationId = cid, sourceLeafId = "m4", rootMessageId = "m0",
                    summaryItemsJson = "[]", selectedToolGroupsJson = "[]",
                    selectedAttachmentIdsJson = """["attA","attC"]""", recentTurns = 1,
                    v4InputTokens = 10, v6InputTokens = 5, createdAt = 10L,
                ),
            )
            val vm = ChatViewModel(c, cid, fresh = false)
            try {
                withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }
                vm.draft.value = "基于检查点附件执行任务"
                vm.staged.value = emptyList()
                vm.enqueueCurrentDraftToPersistentSchedule()
                var task: ScheduledTaskEntity? = null
                withTimeout(8_000) {
                    while (task == null) {
                        task = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                        if (task == null) delay(30)
                    }
                }
                // After snapshot froze checkpoint A & C, C's local file disappears
                fc.delete()
                val runsBefore = countAgentRuns(db, cid)
                val outcome = c.executeScheduledTask(db.scheduledTaskDao().get(task!!.id)!!)
                assertEquals("CTX-04: 检查点选中的 C 文件已丢失时必须明确暂停/结果待核对，绝不能静默只用 A 执行成功", TaskRunOutcome.RESULT_UNKNOWN, outcome.kind)
                assertEquals("CTX-04: 拦截后不得启动模型运行或产生扣费记录", runsBefore, countAgentRuns(db, cid))
                Unit
            } finally {
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { settings.setPermissionMode(prevPerm) }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n69SameLengthContentChangeMustReuploadInsteadOfReusingStaleRemoteFileId(): Unit = runBlocking {
        val ctx = context
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
        val container = AppContainer(ctx, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = WjLoopbackHttpServer()
        val settings = container.settingsStore
        val ruleId = "n69-rule-" + UUID.randomUUID().toString().take(8)
        val prevDemo = settings.demoModeEnabled.first()
        val prevDaily = settings.budgetConfigSnapshot().limits.dailyLimitMicros
        val prevProvider = settings.activeProviderId.first()
        val prevModel = settings.defaultModel.first()
        val prevStrict = settings.strictBudgetMode.first()
        val collectorJobs = ArrayList<Job>()
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            settings.setStrictBudgetMode(false)
            settings.setDailyBudgetMicros(20_000_000L)
            settings.selectActiveProvider(DEEPSEEK_PROFILE_ID, "deepseek-chat")
            settings.upsertCustomPriceRule(
                PriceRule(
                    ruleId = ruleId, providerMatch = DEEPSEEK_PROFILE_ID, modelPattern = "deepseek*",
                    cacheHitMicrosPerMillion = 500_000L, cacheMissMicrosPerMillion = 2_000_000L,
                    cacheWriteMicrosPerMillion = 2_000_000L, outputMicrosPerMillion = 3_000_000L,
                    isCustom = true,
                ),
            )
            container.apiKeyStore.save("sk-fake-budget-test", DEEPSEEK_PROFILE_ID)
            val api = DeepSeekApi(OkHttpClient(), server.baseUrl.toHttpUrl(), WireDialect.DEEPSEEK, container.budgetGate)
            val field = AppContainer::class.java.getDeclaredField("deepSeekApi\$delegate")
            field.isAccessible = true
            field.set(container, lazyOf(api))

            val cid = "c-wj-n69-remote"
            db.conversationDao().insert(ConversationEntity(cid, "远程附件复用", "m1", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1", cid, null, MessageRoles.USER, "请分析附件 report.txt", createdAt = 1L, status = "COMPLETED"))
            val f = File(ctx.cacheDir, "report-n69-${UUID.randomUUID().toString().take(6)}.txt").apply { writeText("FIRST", Charsets.UTF_8) }
            val att = AttachmentEntity("att-n69", cid, "m1", "fn69", "report.txt", "text/plain", f.length(), f.absolutePath, createdAt = 1L)
            db.attachmentDao().insert(att)

            val coord = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, plan -> DeepSeekModelProvider(api, "sk-fake-budget-test", plan.actualModel, plan.thinking) },
                loadKey = { "sk-fake-budget-test" },
                loadKeyForProfile = { "sk-fake-budget-test" },
                tools = { emptyList() },
            )

            val plan1 = planTurn(
                id = cid, conversation = db.conversationDao().get(cid), all = listOf(db.messageDao().get("m1")!!),
                attachments = listOf(att), text = "分析当前版本内容", drafts = emptyList(), model = "deepseek-chat",
                thinking = "auto", taskMode = false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val r1 = coord.startWithRunId(plan1)
            assertNotNull("首次运行必须启动", r1)
            assertTrue("首次运行必须完成", coord.awaitRun(r1!!, 25_000L))
            assertEquals("首次必须上传 1 次文件", 1, server.fileUploads.size)
            val remote1 = db.attachmentDao().getByConversation(cid).single().remoteFileId
            assertNotNull("首次上传后远程 ID 应已持久化", remote1)

            // Same length (5 bytes vs 5 bytes), different content: FIRST -> OTHER
            f.writeText("OTHER", Charsets.UTF_8)
            assertEquals(5L, f.length())
            val att2 = db.attachmentDao().getByConversation(cid).single()
            val conv2 = db.conversationDao().get(cid)
            val all2 = db.messageDao().getByConversation(cid)
            val plan2 = planTurn(
                id = cid, conversation = conv2, all = all2,
                attachments = listOf(att2), text = "再次分析该文件最新内容", drafts = emptyList(), model = "deepseek-chat",
                thinking = "auto", taskMode = false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val r2 = coord.startWithRunId(plan2)
            assertNotNull("第二次运行必须启动", r2)
            assertTrue("第二次运行必须完成", coord.awaitRun(r2!!, 25_000L))

            assertEquals("N69/T27: 本地内容改变但长度相同时绝不能复用旧远程文件 ID，必须重新上传（期望 2 次上传）", 2, server.fileUploads.size)
            assertTrue("第二次上传体必须包含新内容 OTHER", server.fileUploads.last().contains("OTHER"))
            assertFalse("第二次上传体不应仍是旧内容 FIRST", server.fileUploads.last().contains("FIRST"))
            val lastChat = server.chatBodies.lastOrNull().orEmpty()
            assertTrue("模型最终请求必须使用第二次新上传的文件 ID：$lastChat", lastChat.contains("file_remote_2"))
            runCatching { RemoteFileScopeRegistry(ctx).clear("file_remote_1") }
            runCatching { RemoteFileScopeRegistry(ctx).clear("file_remote_2") }
            f.delete()
            Unit
        } finally {
            collectorJobs.forEach { it.cancel() }
            runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
            runCatching { server.close() }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { settings.setDailyBudgetMicros(prevDaily) }
            runCatching { settings.selectActiveProvider(prevProvider, prevModel) }
            runCatching { settings.deleteCustomPriceRule(ruleId) }
            runCatching { container.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            runCatching { RemoteFileScopeRegistry(ctx).clear("file_remote_1") }
            runCatching { RemoteFileScopeRegistry(ctx).clear("file_remote_2") }
            runCatching { container.appScope.cancel() }
            runCatching { db.close() }
        }
        Unit
    }

    private fun countAgentRuns(db: AppDatabase, cid: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM agent_runs WHERE conversationId = ?", arrayOf(cid)).use {
            if (it.moveToFirst()) it.getLong(0) else -1L
        }
}

private class WjLoopbackHttpServer {
    private val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val openSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val fileUploads = CopyOnWriteArrayList<String>()
    val chatBodies = CopyOnWriteArrayList<String>()
    private val uploadCounter = AtomicInteger(0)
    val baseUrl: String get() = "http://127.0.0.1:${ss.localPort}/"

    init {
        thread(name = "wj-http-accept", isDaemon = true) {
            while (running.get()) {
                val s = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets.add(s)
                thread(name = "wj-http-conn", isDaemon = true) {
                    try {
                        handle(s)
                    } catch (_: Exception) {
                    } finally {
                        openSockets.remove(s)
                        runCatching { s.close() }
                    }
                }
            }
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 20_000
        val input = s.getInputStream()
        val headBytes = ByteArrayOutputStream()
        val window = IntArray(4) { -1 }
        while (true) {
            val b = input.read()
            if (b < 0) return
            headBytes.write(b)
            window[0] = window[1]; window[1] = window[2]; window[2] = window[3]; window[3] = b
            if (window[0] == '\r'.code && window[1] == '\n'.code && window[2] == '\r'.code && window[3] == '\n'.code) break
            if (headBytes.size() > 64 * 1024) return
        }
        val lines = headBytes.toString(Charsets.ISO_8859_1.name()).split("\r\n")
        val first = lines.firstOrNull().orEmpty().split(" ")
        val method = first.getOrElse(0) { "GET" }
        val path = first.getOrElse(1) { "/" }
        var contentLength = 0L
        var chunked = false
        for (i in 1 until lines.size) {
            val l = lines[i]
            val idx = l.indexOf(':')
            if (idx <= 0) continue
            val k = l.substring(0, idx).trim().lowercase(Locale.ROOT)
            val v = l.substring(idx + 1).trim()
            if (k == "content-length") contentLength = v.toLongOrNull() ?: 0L
            if (k == "transfer-encoding" && v.lowercase(Locale.ROOT).contains("chunked")) chunked = true
        }
        val bodyBytes = ByteArrayOutputStream()
        if (chunked) {
            while (true) {
                val sizeSb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b < 0 || b == '\n'.code) break
                    if (b != '\r'.code) sizeSb.append(b.toChar())
                }
                val size = sizeSb.toString().substringBefore(';').trim().toIntOrNull(16) ?: 0
                if (size <= 0) {
                    runCatching { input.read(); input.read() }
                    break
                }
                val chunk = ByteArray(size)
                var off = 0
                while (off < size) {
                    val n = input.read(chunk, off, size - off)
                    if (n < 0) break
                    off += n
                }
                bodyBytes.write(chunk, 0, off)
                runCatching { input.read(); input.read() }
            }
        } else if (contentLength > 0) {
            var remaining = contentLength.coerceAtMost(32L * 1024 * 1024)
            val buf = ByteArray(16 * 1024)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) break
                bodyBytes.write(buf, 0, n)
                remaining -= n
            }
        }
        val bodyStr = bodyBytes.toByteArray().toString(Charsets.UTF_8)
        val (code, ctype, respBody) = if (path.substringBefore('?').endsWith("/files")) {
            val n = uploadCounter.incrementAndGet()
            fileUploads.add(bodyStr)
            Triple(200, "application/json", "{\"id\":\"file_remote_$n\"}")
        } else {
            chatBodies.add(bodyStr)
            val q = JsonPrimitive("收到分析结果").toString()
            Triple(
                200, "text/event-stream",
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$q},\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":20,\"total_tokens\":140}}\n\n" +
                    "data: [DONE]\n\n",
            )
        }
        val outBytes = respBody.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: $ctype\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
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
