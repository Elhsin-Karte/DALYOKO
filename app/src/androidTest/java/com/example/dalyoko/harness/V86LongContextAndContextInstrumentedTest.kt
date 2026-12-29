package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.RestoreMode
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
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

private data class V86HttpRec(val method: String, val path: String, val contentType: String, val bytes: ByteArray) {
    val body: String get() = String(bytes, Charsets.UTF_8)
}

private class V86LoopbackServer {
    private val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val openSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val requests = CopyOnWriteArrayList<V86HttpRec>()
    val baseUrl: String get() = "http://127.0.0.1:${ss.localPort}/"

    @Volatile
    var onRequest: ((V86HttpRec) -> Triple<Int, String, String>)? = null

    private val acceptThread = thread(name = "v86-http-accept", isDaemon = true) {
        while (running.get()) {
            val s = try { ss.accept() } catch (_: Exception) { break }
            openSockets.add(s)
            thread(name = "v86-http-conn", isDaemon = true) {
                try { handle(s) } catch (_: Exception) {} finally {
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
        val rec = V86HttpRec(method, path, contentType, bodyBytes.toByteArray())
        requests.add(rec)
        val (code, ctype, body) = onRequest?.invoke(rec) ?: run {
            if (path.substringBefore('?').endsWith("/files")) {
                Triple(200, "application/json", """{"id":"file-default"}""")
            } else {
                Triple(200, "text/event-stream", v86Sse("ok"))
            }
        }
        val outBytes = body.toByteArray(Charsets.UTF_8)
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

private fun v86Sse(text: String): String {
    val q = kotlinx.serialization.json.JsonPrimitive(text).toString()
    return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$q},\"finish_reason\":null}]}\n\n" +
        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":20,\"total_tokens\":140}}\n\n" +
        "data: [DONE]\n\n"
}

private fun extractMultipartFilePart(body: ByteArray, contentType: String): Pair<String, ByteArray>? {
    val boundary = contentType.split(";").map { it.trim() }.firstOrNull { it.startsWith("boundary=") }?.substringAfter("boundary=")?.trim('"') ?: return null
    val iso = String(body, Charsets.ISO_8859_1)
    val fileIdx = iso.indexOf("filename=\"")
    if (fileIdx < 0) return null
    val fileName = iso.substring(fileIdx + 10).substringBefore("\"")
    val dataStartMarker = "\r\n\r\n"
    val dataStart = iso.indexOf(dataStartMarker, fileIdx).let { if (it < 0) return null else it + dataStartMarker.length }
    val tailMarker = "\r\n--$boundary"
    val dataEnd = iso.indexOf(tailMarker, dataStart).let { if (it < 0) body.size else it }
    if (dataEnd < dataStart || dataEnd > body.size) return null
    return fileName to body.copyOfRange(dataStart, dataEnd)
}

@RunWith(AndroidJUnit4::class)
class V86LongContextAndContextInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun d01_100AttachmentsOnly93And97ReachModelUploadHashBudgetAndSnapshot(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = V86LoopbackServer()
        val settings = c.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevPerm = settings.permissionMode.first()
        val prevStrict = settings.strictBudgetMode.first()
        val prevTaskBudget = settings.budgetConfigSnapshot().limits.taskLimitMicros
        val prevProvider = settings.activeProviderId.first()
        val prevModel = settings.defaultModel.first()
        val cid = "d01-c-" + UUID.randomUUID().toString().take(8)
        var vm: ChatViewModel? = null
        val tempFiles = mutableListOf<File>()
        try {
            c.recovered.await()
            settings.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            settings.setStrictBudgetMode(false)
            settings.setTaskBudgetMicros(50_000_000L)
            settings.selectActiveProvider(DEEPSEEK_PROFILE_ID, "deepseek-chat")
            c.apiKeyStore.save("sk-fake-d01", DEEPSEEK_PROFILE_ID)

            val api = DeepSeekApi(OkHttpClient(), server.baseUrl.toHttpUrl(), WireDialect.DEEPSEEK, c.budgetGate)
            val field = AppContainer::class.java.getDeclaredField("deepSeekApi\$delegate")
            field.isAccessible = true
            field.set(c, lazyOf(api))

            val uploadedSha = Collections.synchronizedMap(HashMap<String, String>())
            val uploadedSizes = Collections.synchronizedMap(HashMap<String, Long>())
            server.onRequest = { rec ->
                if (rec.path.substringBefore('?').endsWith("/files")) {
                    val part = extractMultipartFilePart(rec.bytes, rec.contentType)
                    if (part != null) {
                        uploadedSha[part.first] = sha256HexBytes(part.second)
                        uploadedSizes[part.first] = part.second.size.toLong()
                        Triple(200, "application/json", """{"id":"fid_${part.first.removeSuffix(".pdf")}"}""")
                    } else {
                        Triple(400, "application/json", """{"error":"missing file part"}""")
                    }
                } else {
                    Triple(200, "text/event-stream", v86Sse("已根据勾选附件回答"))
                }
            }

            val msgs = ArrayList<MessageEntity>()
            val atts = ArrayList<AttachmentEntity>()
            var prevId: String? = null
            var leafId = ""
            for (i in 1..100) {
                val uId = "u$i"
                val aId = "a$i"
                val u = MessageEntity(uId, cid, prevId, MessageRoles.USER, "第 $i 轮关于附件 $i 的提问", createdAt = 100L + i * 2)
                val a = MessageEntity(aId, cid, uId, MessageRoles.ASSISTANT, "第 $i 轮回答", createdAt = 101L + i * 2)
                msgs += u; msgs += a
                prevId = aId
                leafId = aId
                val f = File(File(context.cacheDir, "d01-files").apply { mkdirs() }, "att-$i-doc-$i.pdf").apply {
                    writeText("%PDF-1.4 ATTACHMENT_PAYLOAD_#$i\n" + "z".repeat(40 + i))
                }
                tempFiles += f
                atts += AttachmentEntity(
                    id = "att-$i", conversationId = cid, messageId = uId, fileId = "file-doc-$i.pdf",
                    fileName = "doc_$i.pdf", mimeType = "application/pdf", sizeBytes = f.length(),
                    localPath = f.absolutePath, isImage = false, createdAt = 200L + i,
                )
            }
            db.conversationDao().insert(ConversationEntity(cid, "D01百附件", leafId, "deepseek-chat", 1L, 50L))
            db.messageDao().insertAll(msgs)
            db.attachmentDao().insertAll(atts)

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, plan -> DeepSeekModelProvider(api, "sk-fake-d01", plan.actualModel, plan.thinking) },
                loadKey = { "sk-fake-d01" },
                loadKeyForProfile = { "sk-fake-d01" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = false, coordinatorOverride = coord)
            vm = model
            withTimeout(5_000) { while (!model.demoMode.value) delay(25) }

            val att93 = atts.single { it.id == "att-93" }
            val att97 = atts.single { it.id == "att-97" }
            model.toggleAttachmentInEditor(att93.id)
            model.toggleAttachmentInEditor(att97.id)
            assertEquals(setOf("att-93", "att-97"), model.contextEditorDraft.value.selectedAttachmentIds)

            model.runEditableCompact()
            withTimeout(30_000) {
                while (model.compacting.value || db.contextCheckpointMetaDao().getLatestForConversation(cid) == null) delay(80)
            }
            val ckMeta = db.contextCheckpointMetaDao().getLatestForConversation(cid)!!
            val afterCompactLeaf = db.conversationDao().get(cid)!!.currentLeafId
            assertEquals("可编辑压缩后 currentLeafId 应切到新检查点 ack", ckMeta.rootMessageId, reconstructPath(db.messageDao().getByConversation(cid), afterCompactLeaf).first().id)
            val savedSel = Json.parseToJsonElement(ckMeta.selectedAttachmentIdsJson).jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals(setOf("att-93", "att-97"), savedSel)

            settings.setDemoMode(false)
            withTimeout(5_000) {
                while (c.isDemoModeActive() || model.demoMode.value || model.permissionMode.value != AgentPermissionMode.CHAT) delay(30)
            }
            server.requests.clear()

            model.draft.value = "请阅读我勾选的两个附件并对比来源"
            model.prepare(reviewConfirmed = true)
            withTimeout(45_000) {
                while (
                    model.busy.value || coord.busy(cid) || coord.tasks.value[cid]?.outcome == null ||
                    server.requests.none { it.path.endsWith("/chat/completions") }
                ) delay(80)
            }
            assertEquals("运行应成功完成，error=${model.localError.value} runErr=${coord.tasks.value[cid]?.error}", RunStatuses.COMPLETED, coord.tasks.value[cid]?.outcome)

            assertEquals("只有 #93 与 #97 两个附件发生真实 HTTP 上传，其余 98 个绝不上传", setOf("doc_93.pdf", "doc_97.pdf"), uploadedSha.keys.toSet())
            assertEquals(2, server.requests.count { it.path.substringBefore('?').endsWith("/files") })
            assertEquals(sha256Hex(File(att93.localPath!!)), uploadedSha["doc_93.pdf"])
            assertEquals(sha256Hex(File(att97.localPath!!)), uploadedSha["doc_97.pdf"])
            assertEquals(att93.sizeBytes, uploadedSizes["doc_93.pdf"])
            assertEquals(att97.sizeBytes, uploadedSizes["doc_97.pdf"])

            val dbAtts = db.attachmentDao().getByConversation(cid).associateBy { it.id }
            assertEquals("fid_doc_93", dbAtts["att-93"]!!.remoteFileId)
            assertEquals("fid_doc_97", dbAtts["att-97"]!!.remoteFileId)
            val unselectedWithRemote = dbAtts.values.filter { it.id != "att-93" && it.id != "att-97" && it.remoteFileId != null }
            assertTrue("未勾选附件不得写入远端 ID：${unselectedWithRemote.map { it.id }}", unselectedWithRemote.isEmpty())

            val chatReq = server.requests.last { it.path.endsWith("/chat/completions") }
            val fileIds = Regex("""\"file_id\"\s*:\s*\"([^\"]+)\"""").findAll(chatReq.body).map { it.groupValues[1] }.toList()
            assertEquals("模型实际收到的 file_id 块必须恰好是 #93 与 #97：$fileIds", listOf("fid_doc_93", "fid_doc_97"), fileIds.sorted())
            assertTrue(chatReq.body.contains("请阅读我勾选的两个附件并对比来源"))

            // Snapshot rebuild path (queue/retry) must preserve exactly the frozen checkpoint attachments.
            val snapId = db.openHelper.writableDatabase.query("SELECT id FROM send_snapshots WHERE conversationId = ? ORDER BY createdAt DESC LIMIT 1", arrayOf(cid)).use { cur ->
                if (cur.moveToFirst()) cur.getString(0) else error("未找到发送快照")
            }
            val sentSnap = db.sendSnapshotDao().get(snapId)!!
            val rebuilt = c.sendSnapshotManager.buildPlanForSnapshot(sentSnap)
            assertEquals(setOf("att-93", "att-97"), rebuilt.selectedFiles.map { it.id }.toSet())

            // Budget inputs: selected checkpoint attachments increase attachmentTokens vs text-only control.
            val projSelected = buildReadOnlyRequestProjection(c, rebuilt)
            val estSelected = c.budgetGate.previewEstimate(
                projSelected.first, projSelected.second, rebuilt.actualModel, DEEPSEEK_PROFILE_ID, "127.0.0.1", "DEEPSEEK",
            )
            val selectedIdsSet = rebuilt.selected.map { it.id }.toSet()
            val controlPlan = rebuilt.copy(
                selectedAttachmentIds = emptySet(),
                files = rebuilt.files.filter { it.messageId in selectedIdsSet },
            )
            val projControl = buildReadOnlyRequestProjection(c, controlPlan)
            val estControl = c.budgetGate.previewEstimate(
                projControl.first, projControl.second, controlPlan.actualModel, DEEPSEEK_PROFILE_ID, "127.0.0.1", "DEEPSEEK",
            )
            assertEquals(att93.sizeBytes + att97.sizeBytes, rebuilt.selectedFiles.sumOf { it.sizeBytes })
            assertTrue("勾选 file 块必须计入预算输入估算（selectedBody=${estSelected.estimate.bodyTokens} controlBody=${estControl.estimate.bodyTokens} selectedUpper=${estSelected.estimate.upperInputTokens} controlUpper=${estControl.estimate.upperInputTokens}）",
                estSelected.estimate.bodyTokens > estControl.estimate.bodyTokens && estSelected.estimate.upperInputTokens > estControl.estimate.upperInputTokens)
            assertTrue(com.example.dalyoko.data.budget.InputEstimator.hasUnboundedInput(projSelected.first))
            assertFalse(com.example.dalyoko.data.budget.InputEstimator.hasUnboundedInput(projControl.first))
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { server.close() }
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { settings.setPermissionMode(prevPerm) }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { settings.setTaskBudgetMicros(prevTaskBudget) }
            runCatching { settings.selectActiveProvider(prevProvider, prevModel) }
            runCatching { c.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            tempFiles.forEach { runCatching { it.delete() } }
            delay(200)
            db.close()
        }
        Unit
    }

    @Test
    fun d02_normalAndEditableCompactInheritToolScopeAttachmentsSummarySourcesAndUnrestrictedSafe(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings = c.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            settings.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            val cid = "d02-c"
            db.conversationDao().insert(ConversationEntity(cid, "D02继承", "a5", "offline", 1L, 1L))
            val rows = ArrayList<MessageEntity>()
            var prev: String? = null
            for (i in 1..5) {
                val u = MessageEntity("u$i", cid, prev, MessageRoles.USER, "第 $i 轮提问 约束值 $i", createdAt = i * 2L)
                val a = MessageEntity("a$i", cid, u.id, MessageRoles.ASSISTANT, "第 $i 轮回答内容", createdAt = i * 2L + 1)
                rows += u; rows += a; prev = a.id
            }
            db.messageDao().insertAll(rows)
            db.contextPinDao().upsert(ContextPinEntity("p-d02", cid, "固定约束：代号 ALWAYS_KEEP_99", "u1", "a5", 5L))
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "u1", conversationId = cid, sourceLeafId = "a4", rootMessageId = "u1",
                    summaryItemsJson = "[]", selectedToolGroupsJson = "[\"planning\"]",
                    selectedAttachmentIdsJson = "[\"att-d02-x\"]", recentTurns = 3,
                    v4InputTokens = 100, v6InputTokens = 50, createdAt = 10L,
                ),
            )

            val model = ChatViewModel(c, cid, fresh = false)
            vm = model
            model.compactContext()
            withTimeout(20_000) {
                while (model.compacting.value || db.contextCheckpointMetaDao().getLatestForConversation(cid)?.rootMessageId == "u1") delay(60)
            }
            val meta1 = db.contextCheckpointMetaDao().getLatestForConversation(cid)!!
            assertEquals("[\"planning\"]", meta1.selectedToolGroupsJson)
            assertEquals("[\"att-d02-x\"]", meta1.selectedAttachmentIdsJson)
            val sumArr = JSONArray(meta1.summaryItemsJson)
            assertTrue("summaryItemsJson 必须是非空 JSON 数组", sumArr.length() > 0)
            val firstItem = sumArr.getJSONObject(0)
            assertNotNull(firstItem.optString("sourceBranchLeafId").takeIf { it.isNotBlank() })
            val srcIds = firstItem.getJSONArray("sourceMessageIds")
            assertTrue(srcIds.length() > 0)
            assertEquals(cid, db.messageDao().get(srcIds.getString(0))!!.conversationId)
            val root1Text = db.messageDao().get(meta1.rootMessageId)!!.content
            assertTrue("普通压缩根消息须保留固定约束内容", root1Text.contains("ALWAYS_KEEP_99"))

            suspend fun runToolsOnBranch(tag: String): Set<String> {
                val seen = kotlinx.coroutines.CompletableDeferred<ModelRequest>()
                val fake = object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        seen.complete(request)
                        return ModelResponse("done")
                    }
                }
                val coord = TaskCoordinator(c, scope, { _, _ -> fake }, { "synthetic" })
                val all = c.repository.getAllMessages(cid)
                val chat = c.repository.getConversation(cid)
                val p = planTurn(cid, chat, all, emptyList(), "工具范围验证 $tag", emptyList(), "offline", "off", true)
                val runId = requireNotNull(coord.startWithRunId(p))
                assertTrue(coord.awaitRun(runId, 12_000))
                return seen.await().tools.map { it.name }.toSet()
            }
            assertEquals("普通压缩继承上一检查点的 planning 工具范围，不得清零也不得放宽", setOf("todo_write"), runToolsOnBranch("restricted"))

            // Editable compact defaults loaded from prior checkpoint meta then re-compacted.
            val model2 = ChatViewModel(c, cid, fresh = false)
            model2.loadContextEditorDefaults()
            assertEquals(setOf("planning"), model2.contextEditorDraft.value.selectedToolGroups)
            assertEquals(setOf("att-d02-x"), model2.contextEditorDraft.value.selectedAttachmentIds)
            model2.runEditableCompact()
            withTimeout(20_000) {
                while (model2.compacting.value || db.contextCheckpointMetaDao().getLatestForConversation(cid)!!.id == meta1.id) delay(80)
            }
            model2.viewModelScope.cancel()
            val meta2 = db.contextCheckpointMetaDao().getLatestForConversation(cid)!!
            assertEquals(meta1.selectedToolGroupsJson, meta2.selectedToolGroupsJson)
            assertEquals(meta1.selectedAttachmentIdsJson, meta2.selectedAttachmentIdsJson)
            assertTrue(JSONArray(meta2.summaryItemsJson).length() > 0)

            // Branch with NO prior meta: compactContext must NOT write "[]" that zeroes tools.
            val cid2 = "d02-free"
            db.conversationDao().insert(ConversationEntity(cid2, "无限制分支", "a5", "offline", 1L, 1L))
            db.messageDao().insertAll(rows.map { it.copy(conversationId = cid2) })
            val vmFree = ChatViewModel(c, cid2, fresh = false)
            vmFree.compactContext()
            withTimeout(20_000) { while (vmFree.compacting.value || vmFree.localError.value != null && db.contextCheckpointMetaDao().getLatestForConversation(cid2) == null) delay(60) }
            withTimeout(20_000) { while (db.contextCheckpointMetaDao().getLatestForConversation(cid2) == null) delay(60) }
            val freeMeta = db.contextCheckpointMetaDao().getLatestForConversation(cid2)!!
            assertNotEquals("[]", freeMeta.selectedToolGroupsJson)
            assertEquals(ContextToolGroups.UNRESTRICTED_SENTINEL_JSON, freeMeta.selectedToolGroupsJson)
            vmFree.viewModelScope.cancel()

            val seenFree = kotlinx.coroutines.CompletableDeferred<ModelRequest>()
            val fakeFree = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    seenFree.complete(request); return ModelResponse("ok")
                }
            }
            val coordFree = TaskCoordinator(c, scope, { _, _ -> fakeFree }, { "synthetic" })
            val pFree = planTurn(cid2, c.repository.getConversation(cid2), c.repository.getAllMessages(cid2), emptyList(), "自由工具", emptyList(), "offline", "off", true)
            val runFree = requireNotNull(coordFree.startWithRunId(pFree))
            assertTrue(coordFree.awaitRun(runFree, 12_000))
            val freeTools = seenFree.await().tools.map { it.name }.toSet()
            assertTrue("无历史工具限制的检查点压缩后不得把工具清零，实际 $freeTools", freeTools.size > 1)
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { settings.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun d03_independentCopyRemapsSummarySourceBranchLeafIdAndNoOldIdsRemain(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val workDir = File(context.cacheDir, "d03-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val cid = "d03-src"
            srcDb.conversationDao().insert(ConversationEntity(cid, "D03来源重映射", "a2b", "deepseek-flash", 1L, 50L))
            val msgs = listOf(
                MessageEntity("u1", cid, null, MessageRoles.USER, "D03唯一消息内容-u1", createdAt = 1L),
                MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "D03唯一消息内容-a1", createdAt = 2L),
                MessageEntity("u2b", cid, "a1", MessageRoles.USER, "D03唯一消息内容-u2b", createdAt = 3L),
                MessageEntity("a2b", cid, "u2b", MessageRoles.ASSISTANT, "D03唯一消息内容-a2b", createdAt = 4L),
                MessageEntity("ck-root-d3", cid, null, MessageRoles.USER, "上下文压缩检查点 · D03", createdAt = 7L),
                MessageEntity("ck-ack-d3", cid, "ck-root-d3", MessageRoles.ASSISTANT, ContextCompactor.CHECKPOINT_ACK, createdAt = 8L),
            )
            srcDb.messageDao().insertAll(msgs)
            val f1 = File(workDir, "paper-d3.bin").apply { writeBytes(byteArrayOf(9, 8, 7, 6, 5)) }
            srcDb.attachmentDao().insert(
                AttachmentEntity("att-d3-1", cid, "u2b", "f-d3", "paper-d3.bin", "application/octet-stream", f1.length(), f1.absolutePath, createdAt = 10L),
            )
            val itemsJson = JSONArray()
                .put(JSONObject().put("label", "要点一").put("text", "摘要句一").put("sourceMessageIds", JSONArray(listOf("u1", "u2b"))).put("sourceBranchLeafId", "a2b"))
                .put(JSONObject().put("label", "要点二").put("text", "摘要句二").put("sourceMessageIds", JSONArray(listOf("a1"))).put("sourceBranchLeafId", "a1"))
                .toString()
            srcDb.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ckm-d3", conversationId = cid, sourceLeafId = "a2b", rootMessageId = "ck-root-d3",
                    summaryItemsJson = itemsJson, selectedToolGroupsJson = "[\"planning\"]",
                    selectedAttachmentIdsJson = JSONArray(listOf("att-d3-1")).toString(),
                    recentTurns = 3, v4InputTokens = 1000, v6InputTokens = 300, createdAt = 20L,
                ),
            )
            val engine = DalyokoBackupEngine(srcDb, context)
            val backup = File(workDir, "d3.dalyoko")
            val exp = engine.exportBackup(backup)
            assertTrue("导出失败：${exp.error}", exp.ok)
            assertTrue(engine.verifyBackup(backup).ok)
            assertTrue(engine.restoreBackupIntoTarget(backup, dstDb, RestoreMode.INDEPENDENT_COPY).ok)

            val newConv = dstDb.conversationDao().getAll().single { it.title == "D03来源重映射" }
            val newCid = newConv.id
            assertNotEquals(cid, newCid)
            val newMsgs = dstDb.messageDao().getByConversation(newCid)
            val idMap = HashMap<String, String>()
            for (m in msgs) {
                val nm = newMsgs.single { it.content == m.content }
                idMap[m.id] = nm.id
            }
            val oldAtt = srcDb.attachmentDao().getByConversation(cid).single()
            val newAtts = dstDb.attachmentDao().getByConversation(newCid)
            assertEquals(1, newAtts.size)
            val newAttId = newAtts.single().id

            val ckMetaNew = dstDb.contextCheckpointMetaDao().getLatestForConversation(newCid)!!
            assertEquals(idMap["ck-root-d3"], ckMetaNew.rootMessageId)
            val arr = JSONArray(ckMetaNew.summaryItemsJson)
            assertEquals(2, arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val leaf = o.optString("sourceBranchLeafId", "")
                assertTrue("恢复后 sourceBranchLeafId 不能保留旧 ID，实际 $leaf", leaf != "a2b" && leaf != "a1")
                assertTrue("sourceBranchLeafId 必须真实存在于新会话消息表：$leaf", dstDb.messageDao().get(leaf)?.conversationId == newCid)
            }
            assertEquals(idMap["a2b"], arr.getJSONObject(0).getString("sourceBranchLeafId"))
            assertEquals(idMap["a1"], arr.getJSONObject(1).getString("sourceBranchLeafId"))
            val srcIds0 = arr.getJSONObject(0).getJSONArray("sourceMessageIds")
            assertEquals(idMap["u1"], srcIds0.getString(0))
            assertEquals(idMap["u2b"], srcIds0.getString(1))

            val selAtt = JSONArray(ckMetaNew.selectedAttachmentIdsJson)
            assertEquals(1, selAtt.length())
            assertEquals(newAttId, selAtt.getString(0))
            assertNotEquals(oldAtt.id, selAtt.getString(0))

            val wholeMetaText = ckMetaNew.summaryItemsJson + ckMetaNew.selectedAttachmentIdsJson
            for (oldId in listOf("u1", "u2b", "a1", "a2b", "att-d3-1")) {
                val quoted = "\"$oldId\""
                assertFalse("独立副本嵌套 JSON 不得残留旧引用 $oldId：$wholeMetaText", wholeMetaText.contains(quoted))
            }
        } finally {
            srcDb.close(); dstDb.close()
            workDir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun d04_loadSourcePeekDoesNotMoveLeafAndContinueExplicitlySwitchesBranch(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val settings = c.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        try {
            settings.setDemoMode(true)
            val cid = "d04-c"
            val main = listOf(
                MessageEntity("u1", cid, null, MessageRoles.USER, "主线问题1", createdAt = 1),
                MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "主线回答1", createdAt = 2),
                MessageEntity("u2", cid, "a1", MessageRoles.USER, "主线问题2", createdAt = 3),
                MessageEntity("a2", cid, "u2", MessageRoles.ASSISTANT, "主线回答2", createdAt = 4),
                MessageEntity("u3", cid, "a2", MessageRoles.USER, "当前最新提问", createdAt = 5),
                MessageEntity("a3", cid, "u3", MessageRoles.ASSISTANT, "当前最新回答", createdAt = 6),
                MessageEntity("b1", cid, "a1", MessageRoles.USER, "平行分支早期提问", createdAt = 7),
                MessageEntity("b2", cid, "b1", MessageRoles.ASSISTANT, "平行分支早期回答", createdAt = 8),
            )
            db.conversationDao().insert(ConversationEntity(cid, "D04预览", "a3", "offline", 1L, 1L))
            db.messageDao().insertAll(main)
            val model = ChatViewModel(c, cid, fresh = false)
            vm = model

            val peek1 = model.loadSourcePeek("u2", "a3")
            assertTrue(peek1.any { it.id == "u2" })
            assertEquals("只读查看原文绝不能改变 currentLeafId", "a3", db.conversationDao().get(cid)!!.currentLeafId)
            val peek2 = model.loadSourcePeek("b1", "b2")
            assertTrue(peek2.any { it.id == "b1" })
            assertEquals("查看其他分支原文同样不得改变 currentLeafId", "a3", db.conversationDao().get(cid)!!.currentLeafId)
            assertTrue(model.loadSourcePeek("not-exist-id").isEmpty())
            assertEquals("a3", db.conversationDao().get(cid)!!.currentLeafId)

            model.continueFromSourceMessage("u2", "a3")
            withTimeout(5_000) { while (db.conversationDao().get(cid)?.currentLeafId == "a3") delay(50) }
            val newLeaf = db.conversationDao().get(cid)!!.currentLeafId
            assertNotEquals("点击「从这里继续」必须显式改变续聊叶位置", "a3", newLeaf)
            assertEquals("u2", newLeaf)
        } finally {
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { settings.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
        Unit
    }

    @Test
    fun d07_backupRestoreStateWithRealRoomRoundTripMatchesRaw400QuestionAccuracy(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val roundTripDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val ds = buildLongContextBenchmarkDataset(conversationId = "v86-room-bench", targetChars = 80_000, seed = 99L)
            val convEntity = ConversationEntity("v86-room-bench", "D07回环", ds.mainBranchMessages.last().id, "offline", 1L, 1L)
            db.conversationDao().insert(convEntity)
            roundTripDb.conversationDao().insert(convEntity)
            db.messageDao().insertAll(ds.mainBranchMessages)
            var roundTrips = 0
            val restored = prepareBenchmarkContext(ds, BenchmarkRunState.BACKUP_RESTORE, { s, _ -> s }) { msgs ->
                roundTrips++
                db.withTransaction {
                    roundTripDb.messageDao().insertAll(msgs)
                    roundTripDb.messageDao().getByConversation(ds.mainBranchMessages.first().conversationId).sortedBy { it.createdAt }
                }
            }
            assertEquals(1, roundTrips)
            assertEquals(ds.mainBranchMessages.map { it.id }, restored.map { it.id })
            assertEquals(ds.mainBranchMessages.map { it.content }, restored.map { it.content })

            suspend fun eval400(label: String, ctx: List<MessageEntity>) = runBenchmarkEvaluation(
                questions = ds.questions, contextForQuestion = { ctx }, answerer = benchmarkContextOnlyAnswerer(),
                modelLabel = "offline-room-reader", stateLabel = label,
                tagToMessageId = ds.tagToMessageId, pinnedFacts = ds.pinnedFacts,
            )
            val rawRep = eval400("raw", ds.mainBranchMessages)
            val roomRep = eval400("room-backup", restored)
            assertEquals(400, roomRep.totalQuestions)
            assertEquals(1.0, rawRep.overallAccuracy, 1e-9)
            assertEquals("真实 Room 数据库写入读回后 400 题准确率与原始一致", rawRep.overallAccuracy, roomRep.overallAccuracy, 1e-9)
        } finally {
            db.close()
            roundTripDb.close()
        }
        Unit
    }
}
