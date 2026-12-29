package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private data class RecordedHttp(val method: String, val path: String, val body: String, val contentType: String)

private fun sseBodyText(text: String, promptTokens: Long = 120, completionTokens: Long = 20): String {
    val q = JsonPrimitive(text).toString()
    return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$q},\"finish_reason\":null}]}\n\n" +
        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":$promptTokens,\"completion_tokens\":$completionTokens,\"total_tokens\":${promptTokens + completionTokens}}}\n\n" +
        "data: [DONE]\n\n"
}

private class LocalHttpServer {
    private val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val openSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val requests = CopyOnWriteArrayList<RecordedHttp>()
    val baseUrl: String get() = "http://127.0.0.1:${ss.localPort}/"
    val requestCount: Int get() = requests.size

    @Volatile
    var onRequest: ((RecordedHttp) -> Triple<Int, String, String>)? = null

    private val acceptThread = thread(name = "a01-http-accept", isDaemon = true) {
        while (running.get()) {
            val s = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            openSockets.add(s)
            thread(name = "a01-http-conn", isDaemon = true) {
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
        var contentType = ""
        for (i in 1 until lines.size) {
            val l = lines[i]
            val idx = l.indexOf(':')
            if (idx <= 0) continue
            val k = l.substring(0, idx).trim().lowercase(Locale.ROOT)
            val v = l.substring(idx + 1).trim()
            if (k == "content-length") contentLength = v.toLongOrNull() ?: 0L
            if (k == "transfer-encoding" && v.lowercase(Locale.ROOT).contains("chunked")) chunked = true
            if (k == "content-type") contentType = v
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
        val rec = RecordedHttp(method, path, bodyBytes.toByteArray().toString(Charsets.UTF_8), contentType)
        requests.add(rec)
        val (code, ctype, body) = onRequest?.invoke(rec) ?: defaultResponse(path)
        val outBytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: $ctype\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(hdr.toByteArray(Charsets.ISO_8859_1))
        out.write(outBytes)
        out.flush()
    }

    private fun defaultResponse(path: String): Triple<Int, String, String> =
        if (path.substringBefore('?').endsWith("/files")) {
            Triple(200, "application/json", """{"id":"file-local-default"}""")
        } else {
            Triple(200, "text/event-stream", sseBodyText("默认回复"))
        }

    fun close() {
        running.set(false)
        runCatching { ss.close() }
        synchronized(openSockets) { openSockets.toList().forEach { runCatching { it.close() } } }
    }
}

@RunWith(AndroidJUnit4::class)
class StrictAttachmentBudgetInstrumentedTest {
    private class Env {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = LocalHttpServer()
        val providerCalls = AtomicInteger(0)
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val blockEvents = Collections.synchronizedList(mutableListOf<String>())
        val tempFiles = mutableListOf<File>()
        val conversationIds = mutableListOf<String>()
        val remoteIds = mutableListOf<String>()
        var vm: ChatViewModel? = null
        var mockApi: DeepSeekApi? = null
        private val collectorJobs = mutableListOf<Job>()
        private val settings = container.settingsStore
        private var prevStrict = false
        private var prevDemo = false
        private var prevDaily = 0L
        private var prevProviderId = DEEPSEEK_PROFILE_ID
        private var prevModel = "deepseek-chat"
        private var prevPermission: AgentPermissionMode = AgentPermissionMode.CHAT
        private val ruleId = "a01-rule-" + UUID.randomUUID().toString().take(8)

        suspend fun open(strictMode: Boolean) {
            container.recovered.await()
            prevStrict = settings.strictBudgetMode.first()
            prevDemo = settings.demoModeEnabled.first()
            prevDaily = settings.budgetConfigSnapshot().limits.dailyLimitMicros
            prevProviderId = settings.activeProviderId.first()
            prevModel = settings.defaultModel.first()
            prevPermission = settings.permissionMode.first()

            settings.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(25) }
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            settings.setStrictBudgetMode(strictMode)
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
            mockApi = api
            val field = AppContainer::class.java.getDeclaredField("deepSeekApi\$delegate")
            field.isAccessible = true
            field.set(container, lazyOf(api))

            collectorJobs += scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                container.budgetGate.attachmentCostWarnings.collect { warnings.add(it) }
            }
            collectorJobs += scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                container.budgetGate.budgetBlocks.collect { blockEvents.add(it.reasonCode) }
            }
        }

        fun newCid(tag: String): String = "a01-$tag-${UUID.randomUUID().toString().take(8)}".also { conversationIds.add(it) }

        fun makeDocFile(name: String, content: String): File {
            val f = File(File(context.cacheDir, "drafts"), "a01-${UUID.randomUUID().toString().take(8)}-$name").apply {
                parentFile?.mkdirs()
                writeText(content)
            }
            tempFiles += f
            return f
        }

        fun draftAtt(cid: String, f: File, name: String) = com.example.dalyoko.data.local.AttachmentEntity(
            id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "file-$name",
            fileName = name, mimeType = "application/pdf", sizeBytes = f.length(),
            localPath = f.absolutePath, isImage = false, createdAt = System.currentTimeMillis(),
        )

        fun coordinator(fakeModelOnly: Boolean): TaskCoordinator = TaskCoordinator(
            container = container, scope = scope,
            provider = { _, plan ->
                object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        providerCalls.incrementAndGet()
                        if (fakeModelOnly) return ModelResponse("不应到达模型")
                        return DeepSeekModelProvider(mockApi!!, "sk-fake-budget-test", plan.actualModel, plan.thinking).complete(request, onDelta)
                    }
                }
            },
            loadKey = { "sk-fake-budget-test" },
            loadKeyForProfile = { "sk-fake-budget-test" },
            tools = { emptyList() },
        )

        suspend fun close() {
            vm?.let { runCatching { it.viewModelScope.cancel() } }
            collectorJobs.forEach { it.cancel() }
            runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
            runCatching { server.close() }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { settings.setDailyBudgetMicros(prevDaily) }
            runCatching { settings.setPermissionMode(prevPermission) }
            runCatching { settings.selectActiveProvider(prevProviderId, prevModel) }
            runCatching { settings.deleteCustomPriceRule(ruleId) }
            runCatching { container.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            val scopeReg = RemoteFileScopeRegistry(context)
            remoteIds.forEach { scopeReg.clear(it) }
            for (cid in conversationIds) {
                runCatching { db.attachmentDao().getByConversation(cid).forEach { att -> att.localPath?.let { File(it).delete() } } }
            }
            tempFiles.forEach { runCatching { it.delete() } }
            delay(150)
            db.close()
        }
    }

    @Test
    fun strictModeBlocksNewDocumentBeforeUploadAndRestoresDraftAndAttachments(): Unit = runBlocking {
        val env = Env()
        try {
            env.open(strictMode = true)
            val cid = env.newCid("strict-doc")
            val now = System.currentTimeMillis()
            env.db.conversationDao().insert(ConversationEntity(id = cid, title = "严格预算文档测试", currentLeafId = null, modelId = "deepseek-chat", createdAt = now, updatedAt = now))
            val f = env.makeDocFile("大报告.pdf", "%PDF-1.4 synthetic large document body\n".repeat(500))
            val att = env.draftAtt(cid, f, "大报告.pdf")
            val coord = env.coordinator(fakeModelOnly = true)
            val vm = ChatViewModel(env.container, cid, fresh = false, coordinatorOverride = coord)
            env.vm = vm
            withTimeout(5_000) { while (vm.activeProfile.value.id != DEEPSEEK_PROFILE_ID) delay(30) }
            delay(300)
            val draftText = "请总结这份大型 PDF 报告的核心结论"
            vm.draft.value = draftText
            vm.staged.value = listOf(att)
            vm.prepare(reviewConfirmed = true)

            withTimeout(15_000) {
                while (
                    coord.busy(cid) || vm.busy.value || coord.tasks.value[cid]?.outcome == null ||
                    vm.draft.value != draftText || vm.staged.value.size != 1
                ) delay(60)
            }
            delay(250)

            assertEquals("严格模式发送无法估算文档时本地 HTTP 服务器收到的请求数必须为 0", 0, env.server.requestCount)
            assertEquals(0, env.providerCalls.get())
            assertEquals(draftText, vm.draft.value)
            assertEquals(1, vm.staged.value.size)
            assertEquals("大报告.pdf", vm.staged.value.first().fileName)
            val restoredPath = vm.staged.value.first().localPath
            assertNotNull(restoredPath)
            assertTrue("暂存附件文件必须仍在磁盘上", File(restoredPath!!).isFile)
            assertTrue(env.db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER })
            assertNull(env.db.agentRunDao().getLatestForConversation(cid))

            val shownError = listOfNotNull(vm.localError.value, coord.tasks.value[cid]?.error).joinToString(" | ")
            assertTrue("提示需说明严格预算暂停原因，实际：$shownError", shownError.contains("严格预算") && shownError.contains("暂停"))
            assertTrue(shownError.contains("草稿") && shownError.contains("附件"))
            assertTrue(env.blockEvents.contains("NO_UPPER_BOUND_STRICT"))
        } finally {
            env.close()
        }
    }

    @Test
    fun strictModeBlocksHistoricalRemoteFileReuseBeforeAnyModelCall(): Unit = runBlocking {
        val env = Env()
        try {
            env.open(strictMode = true)
            val cid = env.newCid("reuse")
            val now = System.currentTimeMillis()
            env.db.conversationDao().insert(ConversationEntity(id = cid, title = "复用远程文件测试", currentLeafId = "u0-a01", modelId = "deepseek-chat", createdAt = now, updatedAt = now))
            val u0 = MessageEntity("u0-a01", cid, null, MessageRoles.USER, "之前上传过报告", createdAt = now)
            env.db.messageDao().insert(u0)
            val f = env.makeDocFile("历史文档.pdf", "historical synthetic document")
            val att0 = env.draftAtt(cid, f, "历史文档.pdf").copy(
                id = "att0-a01", messageId = "u0-a01", remoteFileId = "file-remote-existing-a01",
            )
            env.db.attachmentDao().insertAll(listOf(att0))
            RemoteFileScopeRegistry(env.context).record("file-remote-existing-a01", DEEPSEEK_PROFILE_ID, "sk-fake-budget-test")
            env.remoteIds.add("file-remote-existing-a01")

            val chat = env.db.conversationDao().get(cid)
            val all = env.db.messageDao().getByConversation(cid)
            val files = env.db.attachmentDao().getByConversation(cid)
            val plan = planTurn(
                cid, chat, all, files, "基于之前上传的报告继续分析",
                emptyList(), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            assertTrue(plan.selectedFiles.any { it.remoteFileId == "file-remote-existing-a01" })
            val coord = env.coordinator(fakeModelOnly = true)
            assertTrue(coord.start(plan))
            withTimeout(12_000) {
                while (coord.busy(cid) || coord.tasks.value[cid]?.outcome == null) delay(50)
            }
            assertNotNull(coord.tasks.value[cid]?.outcome)
            assertEquals(0, env.server.requestCount)
            assertEquals(0, env.providerCalls.get())
            assertEquals("file-remote-existing-a01", env.db.attachmentDao().getByConversation(cid).first { it.id == "att0-a01" }.remoteFileId)

            val directErr = runCatching {
                env.mockApi!!.completeWithToolsStreaming(
                    "sk-fake-budget-test", "deepseek-chat",
                    listOf(AgentMessage(AgentRole.USER, "继续", contentBlocks = JsonArray(listOf(buildJsonObject { put("type", "file"); put("file_id", "file-remote-existing-a01") })))),
                    emptyList(),
                ) {}
            }.exceptionOrNull()
            assertEquals("NO_UPPER_BOUND_STRICT", (directErr as? BudgetExceededException)?.reasonCode)
            assertEquals("模型请求层复用 file_id 也必须 0 HTTP", 0, env.server.requestCount)
        } finally {
            env.close()
        }
    }

    @Test
    fun strictModeAllowsPlainTextWhenPriceAndBudgetSufficient(): Unit = runBlocking {
        val env = Env()
        try {
            env.open(strictMode = true)
            env.server.onRequest = { Triple(200, "text/event-stream", sseBodyText("拉乌尔定律纯文本回复成功")) }
            val cid = env.newCid("plain")
            val now = System.currentTimeMillis()
            env.db.conversationDao().insert(ConversationEntity(id = cid, title = "严格预算纯文本", currentLeafId = null, modelId = "deepseek-chat", createdAt = now, updatedAt = now))
            val chat = env.db.conversationDao().get(cid)
            val plan = planTurn(
                cid, chat, emptyList(), emptyList(), "什么是拉乌尔定律？",
                emptyList(), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val coord = env.coordinator(fakeModelOnly = false)
            assertTrue(coord.start(plan))
            withTimeout(12_000) {
                while (coord.busy(cid) || coord.tasks.value[cid]?.outcome == null) delay(50)
            }
            assertEquals(RunStatuses.COMPLETED, coord.tasks.value[cid]?.outcome)
            assertEquals(1, env.server.requestCount)
            val req = env.server.requests.first()
            assertTrue(req.path.endsWith("/chat/completions"))
            assertTrue(req.body.contains("拉乌尔定律"))
            val rows = env.db.messageDao().getByConversation(cid)
            assertTrue(rows.any { it.role == MessageRoles.ASSISTANT && it.content.contains("拉乌尔定律纯文本回复成功") })
            assertTrue(env.warnings.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun normalModeUploadsDocumentSendsAndShowsAttachmentCostRiskWarning(): Unit = runBlocking {
        val env = Env()
        try {
            env.open(strictMode = false)
            env.server.onRequest = { rec ->
                if (rec.path.substringBefore('?').endsWith("/files")) {
                    Triple(200, "application/json", """{"id":"file-a01-uploaded-1"}""")
                } else {
                    Triple(200, "text/event-stream", sseBodyText("文档总结完成", promptTokens = 2_500, completionTokens = 30))
                }
            }
            val cid = env.newCid("normal-doc")
            val now = System.currentTimeMillis()
            env.db.conversationDao().insert(ConversationEntity(id = cid, title = "普通模式附件测试", currentLeafId = null, modelId = "deepseek-chat", createdAt = now, updatedAt = now))
            val f = env.makeDocFile("普通文档.pdf", "%PDF-1.4 normal mode synthetic body\n".repeat(100))
            val draftAtt = env.draftAtt(cid, f, "普通文档.pdf")
            val chat = env.db.conversationDao().get(cid)
            val plan = planTurn(
                cid, chat, emptyList(), listOf(draftAtt), "请阅读附件并总结",
                listOf(draftAtt), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val coord = env.coordinator(fakeModelOnly = false)
            assertTrue(coord.start(plan))
            withTimeout(15_000) {
                while (coord.busy(cid) || coord.tasks.value[cid]?.outcome == null) delay(50)
            }
            assertEquals(RunStatuses.COMPLETED, coord.tasks.value[cid]?.outcome)
            assertEquals("普通模式应完成 1 次上传 + 1 次模型请求", 2, env.server.requestCount)
            val uploadReq = env.server.requests.first { it.path.endsWith("/files") }
            val modelReq = env.server.requests.first { it.path.endsWith("/chat/completions") }
            assertTrue(uploadReq.body.contains("name=\"purpose\""))
            assertTrue(modelReq.body.contains("file-a01-uploaded-1"))

            val savedAtt = env.db.attachmentDao().getByConversation(cid)
            assertTrue(savedAtt.any { it.remoteFileId == "file-a01-uploaded-1" })
            val runId = coord.tasks.value[cid]!!.runId
            val steps = env.db.agentRunDao().getSteps(runId)
            assertTrue("应有附件费用风险提示步骤，实际：$steps", steps.any { it.title == "附件费用风险提示" && it.detail.contains("可能超出") })
            withTimeout(3_000) {
                while (env.warnings.none { it.contains("超出") && it.contains("费用") }) delay(30)
            }
            assertFalse("普通模式附件提示不得作为预算中断弹窗事件发出", "NO_UPPER_BOUND_STRICT" in env.blockEvents)
        } finally {
            env.close()
        }
    }

    @Test
    fun budgetFailureInNormalModePreservesDraftStagedAttachmentsAndDiskFile(): Unit = runBlocking {
        val env = Env()
        try {
            env.open(strictMode = false)
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            env.db.budgetDao().insertEntryIgnore(
                UsageLedgerEntryEntity(
                    attemptId = "a01-used-attempt", logicalRequestId = "lr-a01", parentAttemptId = null,
                    poolKey = "run:other-pool", runId = "other-run", conversationId = "other-conv",
                    workspaceKey = "default", kind = "MAIN", providerProfileId = DEEPSEEK_PROFILE_ID,
                    providerLabel = "DeepSeek", baseUrl = "https://api.deepseek.com/", endpointHost = "api.deepseek.com",
                    model = "deepseek-chat", currency = "CNY", pricingStatus = PricingStatuses.PRICED,
                    settlementState = SettlementStates.SETTLED, promptTokens = 100, cacheHitTokens = 0,
                    cacheMissTokens = 100, cacheWriteTokens = 0, completionTokens = 10, reasoningTokens = 0,
                    originalAmountMicros = 2_000_000L, settledCostMicros = 2_000_000L, reservedCostMicros = 2_000_000L,
                    maxTokensReserved = 500, dayKey = today, priceSnapshotJson = null, estimateBreakdownJson = null,
                    createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis(), settledAt = System.currentTimeMillis(),
                ),
            )
            env.container.settingsStore.setDailyBudgetMicros(1_000_000L)

            val cid = env.newCid("daily-out")
            val now = System.currentTimeMillis()
            env.db.conversationDao().insert(ConversationEntity(id = cid, title = "日预算耗尽保护", currentLeafId = null, modelId = "deepseek-chat", createdAt = now, updatedAt = now))
            val f = env.makeDocFile("预算耗尽附件.pdf", "synthetic attachment that must survive budget block")
            val att = env.draftAtt(cid, f, "预算耗尽附件.pdf")
            val coord = env.coordinator(fakeModelOnly = true)
            val vm = ChatViewModel(env.container, cid, fresh = false, coordinatorOverride = coord)
            env.vm = vm
            withTimeout(5_000) { while (vm.activeProfile.value.id != DEEPSEEK_PROFILE_ID) delay(30) }
            delay(300)
            val draftText = "预算耗尽时也不能丢失的草稿文字"
            vm.draft.value = draftText
            vm.staged.value = listOf(att)
            vm.prepare(reviewConfirmed = true)

            withTimeout(15_000) {
                while (
                    coord.busy(cid) || vm.busy.value || coord.tasks.value[cid]?.outcome == null ||
                    vm.draft.value != draftText || vm.staged.value.size != 1
                ) delay(60)
            }
            delay(250)

            assertEquals(0, env.server.requestCount)
            assertEquals(0, env.providerCalls.get())
            assertEquals(draftText, vm.draft.value)
            assertEquals(1, vm.staged.value.size)
            assertEquals("预算耗尽附件.pdf", vm.staged.value.first().fileName)
            assertTrue(File(vm.staged.value.first().localPath!!).isFile)
            assertTrue(env.db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER })
            val shownError = listOfNotNull(vm.localError.value, coord.tasks.value[cid]?.error).joinToString(" | ")
            assertTrue("日预算耗尽提示需明确预算原因，实际：$shownError", shownError.contains("预算"))
            assertTrue(env.blockEvents.contains("DAILY_LIMIT"))
        } finally {
            env.close()
        }
    }
}
