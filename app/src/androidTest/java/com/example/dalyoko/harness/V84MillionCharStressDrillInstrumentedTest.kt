package com.example.dalyoko.harness

import android.content.Context
import android.graphics.Bitmap
import android.os.Debug
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.backup.BackupStatus
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.RestoreMode
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
class V84MillionCharStressDrillInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun millionCharFullChainSyntheticDrill() = runBlocking {
        val drill = MillionCharDrill(context)
        drill.runWithCleanup()
    }
}

private class MillionCharDrill(private val context: Context) {
    private val metrics = LinkedHashMap<String, Any?>()
    private val tStart = System.currentTimeMillis()
    private val cid = "conv-million-char"
    private val spineCount = 3_000
    private val allSentinels = (1..200).map { "PLOT_SENTINEL_%04d".format(it) }

    private val dbName1 = "v84-mc-src-${UUID.randomUUID()}.db"
    private val dbNameCopy = "v84-mc-copy-${UUID.randomUUID()}.db"
    private val dbNameMerge = "v84-mc-merge-${UUID.randomUUID()}.db"
    private var db1: AppDatabase? = null
    private var dbCopy: AppDatabase? = null
    private var dbMerge: AppDatabase? = null
    private var container1: AppContainer? = null
    private var container2: AppContainer? = null
    private var vm: ChatViewModel? = null

    private val workDir = File(context.cacheDir, "v84-mc-att-${UUID.randomUUID()}").apply { mkdirs() }
    private val outDir = File(context.cacheDir, "v84-mc-backup-${UUID.randomUUID()}").apply { mkdirs() }
    private val restoredRoot = File(context.filesDir, "restored-attachments")
    private val restoredBefore = restoredRoot.list()?.toSet() ?: emptySet()
    private val coordScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var collectJob: Job? = null
    private var samplerJob: Job? = null
    private val peakPssKb = AtomicLong(0L)
    private val peakJavaHeapBytes = AtomicLong(0L)

    private val spineIds = ArrayList<String>(spineCount)
    private val subBranchLeaves = ArrayList<String>()
    private val editLeafIds = ArrayList<String>()
    private val ckRoots = ArrayList<String>()
    private val atts = ArrayList<AttachmentEntity>()
    private val attSourceFiles = LinkedHashMap<String, File>()
    private var editedBranchChars = 0L
    private var leafAfterEdit = ""
    private var newCkLeaf = ""

    private val phase = AtomicReference("init")
    private val summaryPartInputs = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val prewarmWindowInputs = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val callSeq = AtomicLong(0L)
    private val sentinelRegex = Regex("PLOT_SENTINEL_\\d{4}")

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun padExact(prefix: String, targetLen: Int): String {
        if (targetLen <= 0) return ""
        if (prefix.length >= targetLen) return prefix.substring(0, targetLen)
        val filler = "，稀土配位键长与溶剂热温度约束参数记录"
        val sb = StringBuilder(prefix)
        while (sb.length < targetLen) sb.append(filler)
        return sb.substring(0, targetLen)
    }

    private fun makePngBytes(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    suspend fun runWithCleanup() {
        try {
            startSampler()
            step1BuildAndImport()
            step2BranchesAndEditRegen()
            step3CompactWithPrewarmGuard()
            step4ExportRestoreAndVerify()
            step5AuditAndResend()
            metrics["status"] = "ALL_STEPS_PASSED"
        } catch (t: Throwable) {
            metrics["status"] = "FAILED"
            metrics["errorClass"] = t.javaClass.name
            metrics["errorMessage"] = t.message
            throw t
        } finally {
            metrics["totalMs"] = System.currentTimeMillis() - tStart
            metrics["peakPssMb"] = peakPssKb.get() / 1024.0
            metrics["peakJavaHeapMb"] = peakJavaHeapBytes.get() / (1024.0 * 1024.0)
            metrics["maxHeapMbLimit"] = Runtime.getRuntime().maxMemory() / (1024 * 1024)
            cleanupResources()
            writeMetricsFile()
        }
    }

    private fun startSampler() {
        val sScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        samplerJob = sScope.launch {
            while (isActive) {
                peakPssKb.updateAndGet { prev -> maxOf(prev, Debug.getPss()) }
                val rt = Runtime.getRuntime()
                peakJavaHeapBytes.updateAndGet { prev -> maxOf(prev, rt.totalMemory() - rt.freeMemory()) }
                delay(120)
            }
        }
    }

    private suspend fun step1BuildAndImport() {
        val allInitial = buildFiveThousandMessages()
        metrics["initialMessages"] = allInitial.size
        metrics["initialContentChars"] = allInitial.sumOf { it.content.length }
        metrics["subBranchCount"] = 80
        metrics["historyEditNodeCount"] = 200
        metrics["sentinelCount"] = allSentinels.size

        val database = AppDatabase.build(context, dbName1).also { db1 = it }
        val c1 = AppContainer(context, database).also { container1 = it }
        c1.recovered.await()
        c1.settingsStore.setDemoMode(false)
        withTimeout(5_000) { while (c1.isDemoModeActive()) delay(20) }

        val tImport0 = System.currentTimeMillis()
        database.withTransaction {
            database.conversationDao().insert(ConversationEntity(cid, "百万字全链路合成演练会话", spineIds.last(), "deepseek-flash", 1L, 5_000_000L))
            allInitial.chunked(250).forEach { chunk -> database.messageDao().insertAll(chunk) }
        }

        buildAttachmentEntities()
        val pins = (0 until 50).map { p ->
            ContextPinEntity("pin-mc-$p", cid, "固定事实约束 #$p：铈/镨价态与收率红线 $p%", spineIds[(p * 29) % spineCount], spineIds.last(), 7_000_000L + p)
        }
        val refs = ArrayList<ContextReferenceEntity>()
        for (i in 0 until 70) {
            val target = spineIds[(i * 41 + 11) % spineCount]
            refs += ContextReferenceEntity("ref-mc-$i", cid, ContextReferenceKinds.MESSAGE, target, target, "ref-label-$i", 8_000_000L + i)
        }
        for (i in 70 until 100) {
            val att = atts[i - 70]
            refs += ContextReferenceEntity("ref-mc-$i", cid, ContextReferenceKinds.ATTACHMENT, att.id, att.messageId, "ref-label-$i", 8_000_000L + i)
        }
        val ckMetas = (0 until 20).map { c ->
            val sourceLeaf = spineIds[(c * 120) % spineCount]
            ContextCheckpointMetaEntity(
                id = "ckm-mc-$c", conversationId = cid, sourceLeafId = sourceLeaf, rootMessageId = ckRoots[c],
                summaryItemsJson = JSONArray().put(
                    JSONObject().put("label", "检查点${c}来源").put("text", "合成检查点要点$c")
                        .put("sourceMessageIds", JSONArray(listOf(spineIds[0], sourceLeaf))).put("segmentKey", "seg-mc-$c"),
                ).toString(),
                selectedToolGroupsJson = "[]",
                selectedAttachmentIdsJson = JSONArray(listOf("att-img-${c % 100}", "att-doc-${c % 30}")).toString(),
                recentTurns = 3, v4InputTokens = 100_000L, v6InputTokens = 20_000L, createdAt = 9_000_000L + c,
            )
        }
        database.withTransaction {
            atts.chunked(50).forEach { database.attachmentDao().insertAll(it) }
            pins.chunked(50).forEach { list -> list.forEach { database.contextPinDao().upsert(it) } }
            refs.chunked(50).forEach { list -> list.forEach { database.contextReferenceDao().upsert(it) } }
            ckMetas.forEach { database.contextCheckpointMetaDao().upsert(it) }
        }
        metrics["importMs"] = System.currentTimeMillis() - tImport0
        metrics["attachmentImageCount"] = 100
        metrics["attachmentDocCount"] = 30
        metrics["pinCount"] = 50
        metrics["refCount"] = 100
        metrics["checkpointMetaCount"] = 20
    }

    private fun buildFiveThousandMessages(): List<MessageEntity> {
        val msgs = ArrayList<MessageEntity>(5_000)
        var prevSpineId: String? = null
        for (i in 0 until spineCount) {
            val role = if (i % 2 == 0) MessageRoles.USER else MessageRoles.ASSISTANT
            val sentinel = if (i % 15 == 0) allSentinels[i / 15] + " " else ""
            val prefix = "[MID_$i] $sentinel" + (if (role == MessageRoles.USER) "第${i / 2 + 1}轮提问：" else "第${i / 2 + 1}轮回答与实验约束：")
            val m = MessageEntity(
                id = "mc-spine-$i", conversationId = cid, parentId = prevSpineId, role = role,
                content = padExact(prefix, 345), model = "deepseek-flash", createdAt = 10_000L + i * 2L, status = "COMPLETED",
            )
            msgs += m
            spineIds += m.id
            prevSpineId = m.id
        }

        val nonSpineBase = ArrayList<MessageEntity>(2_000)
        var bidCounter = 0
        for (b in 0 until 80) {
            val anchorIdx = 2 + (b * 18) % 2900
            var bParent = spineIds[anchorIdx]
            var lastBId = bParent
            for (j in 0 until 22) {
                val role = if (j % 2 == 0) MessageRoles.USER else MessageRoles.ASSISTANT
                val id = "mc-branch-$b-$j"
                val content = padExact("[BID_${bidCounter++}] 子分支${b}第${j}节点约束与剧情分支标记，稀土配体实验分支${b}数据：", 30)
                nonSpineBase += MessageEntity(
                    id = id, conversationId = cid, parentId = bParent, role = role, content = content,
                    model = "deepseek-flash", createdAt = 2_000_000L + (b * 100 + j) * 3L, status = "COMPLETED",
                )
                bParent = id
                lastBId = id
            }
            subBranchLeaves += lastBId
        }
        for (e in 0 until 200) {
            val anchorSpineIdx = 2 * ((e * 7) % 1_490) + 1
            val parentId = spineIds[anchorSpineIdx]
            val id = "mc-edit-$e"
            val content = padExact("[BID_${bidCounter++}] 历史编辑节点$e：修正后的提问措辞与补充约束。", 30)
            nonSpineBase += MessageEntity(
                id = id, conversationId = cid, parentId = parentId, role = MessageRoles.USER, content = content,
                sourceMessageId = parentId, model = "deepseek-flash",
                createdAt = 3_000_000L + e * 5L, status = "COMPLETED",
            )
            editLeafIds += id
        }
        for (c in 0 until 20) {
            val rootId = "mc-ck-root-$c"
            val ackId = "mc-ck-ack-$c"
            ckRoots += rootId
            nonSpineBase += MessageEntity(
                id = rootId, conversationId = cid, parentId = null, role = MessageRoles.USER,
                content = "上下文压缩检查点 · 合成预置检查点 $c · 保留约束参数" + (c * 7),
                model = "deepseek-flash", createdAt = 4_000_000L + c * 10L, status = "COMPLETED",
            )
            nonSpineBase += MessageEntity(
                id = ackId, conversationId = cid, parentId = rootId, role = MessageRoles.ASSISTANT,
                content = padExact("检查点确认接续-$c：已读取上述检查点约束。", 40),
                model = "deepseek-flash", createdAt = 4_000_000L + c * 10L + 1, status = "COMPLETED",
            )
        }
        assertEquals(2_000, nonSpineBase.size)
        assertEquals(1_035_000, msgs.sumOf { it.content.length })
        val nonSpineTarget = 65_000
        val extraTotal = nonSpineTarget - nonSpineBase.sumOf { it.content.length }
        assertTrue("非主链基础文本长度不能超过配额", extraTotal >= 0)
        val q = extraTotal / nonSpineBase.size
        val r = extraTotal % nonSpineBase.size
        val nonSpinePadded = nonSpineBase.mapIndexed { idx, m ->
            m.copy(content = padExact(m.content, m.content.length + q + (if (idx < r) 1 else 0)))
        }
        val all = msgs + nonSpinePadded
        assertEquals("初始消息总数精确 5000", 5_000, all.size)
        assertEquals("中文正文总字数精确 1,100,000", 1_100_000, all.sumOf { it.content.length })
        return all
    }

    private fun buildAttachmentEntities() {
        for (k in 0 until 100) {
            val png = makePngBytes(0xFF000000.toInt() or ((k * 37 % 255) shl 16) or ((k * 73 % 255) shl 8) or (k * 19 % 255))
            val f = File(workDir, "img_%03d.png".format(k)).apply { writeBytes(png) }
            val id = "att-img-$k"
            attSourceFiles[id] = f
            atts += AttachmentEntity(id, cid, spineIds[(k * 20) % spineCount], "fimg-$k", f.name, "image/png", png.size.toLong(), f.absolutePath, isImage = true, width = 16, height = 16, createdAt = 6_000_000L + k)
        }
        for (d in 0 until 30) {
            val text = "合成实验报告文档 #$d：" + ("稀土萃取分离流程与收率平衡数据记录。".repeat(90)) + " 编号$d"
            val bytes = text.toByteArray(Charsets.UTF_8)
            val f = File(workDir, "doc_%02d.txt".format(d)).apply { writeBytes(bytes) }
            val id = "att-doc-$d"
            attSourceFiles[id] = f
            atts += AttachmentEntity(id, cid, spineIds[(d * 31 + 5) % spineCount], "fdoc-$d", f.name, "text/plain", bytes.size.toLong(), f.absolutePath, isImage = false, createdAt = 6_100_000L + d)
        }
    }

    private fun coordinatorFor(c: AppContainer, p: ModelProvider) = TaskCoordinator(
        container = c, scope = coordScope,
        provider = { _, _ -> p },
        loadKey = { "sk-synthetic-offline-fake" },
        loadKeyForProfile = { "sk-synthetic-offline-fake" },
        tools = { emptyList() },
    )

    private val summaryFakeProvider = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
            val sys = request.messages.firstOrNull { it.role == AgentRole.SYSTEM }?.content.orEmpty()
            val usr = request.messages.filter { it.role == AgentRole.USER }.joinToString("\n") { it.content }
            val n = callSeq.incrementAndGet()
            when (phase.get()) {
                "prewarm-window" -> prewarmWindowInputs += usr
                "compact" -> if (sys.contains("上下文压缩器")) summaryPartInputs += usr
                else -> Unit
            }
            fun found() = sentinelRegex.findAll(usr).map { it.value }.distinct().toList()
            return when {
                sys.contains("连续片段要点提炼") -> ModelResponse("片段要点：" + (found().joinToString(" ").ifBlank { "常规片段约束" }))
                sys.contains("上下文压缩器") -> ModelResponse(
                    "## 1. 用户目标与约束\n" + (found().joinToString("、").ifBlank { "合成长期目标" }) +
                        "\n## 2. 已确认的关键事实、数据与参数\n- 收率红线 86%，键长 1.98 Å\n## 3. 已完成的工作与产物\n- 合成演练已完成\n## 4. 未完成事项与下一步计划\n- 继续后续任务\n## 5. 关键文件、代码或公式引用\n- 无外部文件",
                )
                else -> ModelResponse("合成代理回答-调用序号$n-已接续分支上下文并确认约束")
            }
        }
    }

    private suspend fun step2BranchesAndEditRegen() {
        val database = db1!!
        val tBranch0 = System.currentTimeMillis()
        val rand = java.util.Random(20261228L)
        val allRowsNow = database.messageDao().getByConversation(cid)
        val sampledLeaves = (subBranchLeaves.shuffled(rand).take(20) + editLeafIds.shuffled(rand).take(10) + listOf(spineIds.last()))
        for (leaf in sampledLeaves) {
            val chain = reconstructPath(allRowsNow, leaf)
            assertTrue("随机分支 $leaf 可重建且非空", chain.isNotEmpty() && chain.last().id == leaf)
        }
        metrics["branchRebuildMs"] = System.currentTimeMillis() - tBranch0
        metrics["initialSampledBranchesRebuilt"] = sampledLeaves.size

        val tEdit0 = System.currentTimeMillis()
        phase.set("edit")
        val uLastId = spineIds[spineCount - 2]
        val convBeforeEdit = database.conversationDao().get(cid)!!
        val planEdit = planTurn(cid, convBeforeEdit, allRowsNow, emptyList(), "【编辑后的问题】补充条件：产物收率需稳定在 86% 以上", emptyList(), "deepseek-flash", "off", false, editId = uLastId, permissionMode = AgentPermissionMode.AUTO_EDIT)
            .copy(historyLimit = 80, expectedDemoMode = false)
        val tc1 = coordinatorFor(container1!!, summaryFakeProvider)
        val editRunId = tc1.startWithRunId(planEdit)
        assertNotNull("编辑后重新生成任务必须启动", editRunId)
        assertTrue("编辑后重新生成应在超时前结束", tc1.awaitRun(editRunId!!, 60_000))
        withTimeout(10_000) { while (tc1.busy(cid)) delay(30) }
        assertEquals(RunStatuses.COMPLETED, database.agentRunDao().get(editRunId)?.status)
        leafAfterEdit = database.conversationDao().get(cid)!!.currentLeafId!!
        assertNotEquals("编辑重生成后当前叶推进到新分支叶", convBeforeEdit.currentLeafId, leafAfterEdit)
        assertNotNull("原分支历史节点仍完整保留", database.messageDao().get(uLastId))
        val editedBranchPath = reconstructPath(database.messageDao().getByConversation(cid), leafAfterEdit)
        assertTrue(editedBranchPath.any { it.content.contains("【编辑后的问题】") })
        editedBranchChars = editedBranchPath.sumOf { it.content.length.toLong() }
        assertTrue("活动分支长度应超过百万字符（实际=$editedBranchChars）", editedBranchChars >= 1_000_000)
        metrics["editRegenMs"] = System.currentTimeMillis() - tEdit0
        metrics["activeBranchCharsBeforeCompact"] = editedBranchChars
        metrics["activeBranchMessageCountBeforeCompact"] = editedBranchPath.size
    }

    private suspend fun step3CompactWithPrewarmGuard() {
        val database = db1!!
        val c1 = container1!!
        c1.settingsStore.setContextWindowTokens(200_000)
        c1.settingsStore.setPrewarmSummaryEnabled(true)
        withTimeout(5_000) { c1.settingsStore.prewarmSummaryEnabled.first { it } }
        val leafRow = database.messageDao().get(leafAfterEdit)!!
        database.messageDao().update(leafRow.copy(usageJson = """{"prompt_tokens":190000,"completion_tokens":120}"""))

        val viewModel = ChatViewModel(c1, cid, fresh = false, coordinatorOverride = coordinatorFor(c1, summaryFakeProvider))
        vm = viewModel
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        collectJob = collectScope.launch {
            launch { viewModel.path.collect {} }
            launch { viewModel.conversation.collect {} }
            launch { viewModel.contextRatio.collect {} }
        }

        phase.set("prewarm-window")
        delay(1_200)
        assertEquals("百万字多分片对话不得自动发起截断预热模型调用", 0, prewarmWindowInputs.size)

        phase.set("compact")
        val tCompact0 = System.currentTimeMillis()
        viewModel.compactContext(focus = "")
        withTimeout(60_000) {
            while (viewModel.compacting.value || database.conversationDao().get(cid)?.currentLeafId == leafAfterEdit) {
                viewModel.localError.value?.let { throw AssertionError("压缩失败：$it") }
                delay(60)
            }
        }
        assertNull("压缩不应有 localError：${viewModel.localError.value}", viewModel.localError.value)
        metrics["compactMs"] = System.currentTimeMillis() - tCompact0
        phase.set("after-compact")

        newCkLeaf = database.conversationDao().get(cid)!!.currentLeafId!!
        assertNotEquals(leafAfterEdit, newCkLeaf)
        val ckPath = reconstructPath(database.messageDao().getByConversation(cid), newCkLeaf)
        val ckRootRow = ckPath.first { it.content.startsWith("上下文压缩检查点") }
        val summarySection = ckRootRow.content.substringBefore("<recent-context>")
        val recentBlock = ckRootRow.content.substringAfter("<recent-context>", "").substringBefore("</recent-context>", "")
        assertTrue("recent-context 必须逐字保留压缩前最后助手回答", recentBlock.contains(leafRow.content.take(24)))

        val partModelInputsText = synchronized(summaryPartInputs) { summaryPartInputs.toList().joinToString("\n") }
        val sentinelsInInputs = allSentinels.count { partModelInputsText.contains(it) }
        val sentinelsInSummary = allSentinels.count { summarySection.contains(it) }
        val inputCoverage = sentinelsInInputs.toDouble() / allSentinels.size
        val summaryRetention = sentinelsInSummary.toDouble() / allSentinels.size
        assertEquals("200 个剧情哨兵全部进入压缩分片模型输入（覆盖率 100%）", 1.0, inputCoverage, 0.0)
        assertEquals("合并摘要保留全部 200 个剧情哨兵（Fake 回显度量下保留率 100%）", 1.0, summaryRetention, 0.0)
        metrics["summaryPartModelCallCount"] = summaryPartInputs.size
        metrics["contextSummaryInputSentinelCoverage"] = inputCoverage
        metrics["contextFinalSummarySentinelRetention"] = summaryRetention
        metrics["messagesBeforeExport"] = database.messageDao().getByConversation(cid).size
    }

    private suspend fun step4ExportRestoreAndVerify() {
        val database = db1!!
        val engine1 = DalyokoBackupEngine(database, context)
        val backupFile = File(outDir, "million-char-backup.dalyoko")
        val tExport0 = System.currentTimeMillis()
        val exp = engine1.exportBackup(backupFile)
        metrics["exportMs"] = System.currentTimeMillis() - tExport0
        assertTrue("备份导出应成功：${exp.error}", exp.ok)
        assertEquals(BackupStatus.COMPLETE, exp.status)
        assertEquals(130, exp.coverage.includedFiles)
        metrics["backupFileBytes"] = backupFile.length()
        assertTrue(engine1.verifyBackup(backupFile).ok)

        val dbC = AppDatabase.build(context, dbNameCopy).also { dbCopy = it }
        val dbM = AppDatabase.build(context, dbNameMerge).also { dbMerge = it }
        val tCopy0 = System.currentTimeMillis()
        val resCopy = engine1.restoreBackupIntoTarget(backupFile, dbC, RestoreMode.INDEPENDENT_COPY)
        metrics["restoreCopyMs"] = System.currentTimeMillis() - tCopy0
        assertTrue("独立副本恢复应成功：${resCopy.reason}", resCopy.ok)

        val tMerge0 = System.currentTimeMillis()
        val resMerge = engine1.restoreBackupIntoTarget(backupFile, dbM, RestoreMode.MERGE_ORIGINAL_IDS)
        metrics["restoreMergeMs"] = System.currentTimeMillis() - tMerge0
        assertTrue("合并原 ID 恢复到空库应成功：${resMerge.reason}", resMerge.ok)

        val tVerify0 = System.currentTimeMillis()
        verifyGraphIsomorphism(database, dbC, dbM)
        metrics["verifyAllMs"] = System.currentTimeMillis() - tVerify0
    }

    private suspend fun verifyGraphIsomorphism(srcDb: AppDatabase, copyDb: AppDatabase, mergeDb: AppDatabase) {
        val srcConvs = srcDb.conversationDao().getAll()
        assertEquals(1, srcConvs.size)
        val srcConv = srcConvs.single()
        val srcMsgs = srcDb.messageDao().getByConversation(cid)
        val srcAtts = srcDb.attachmentDao().getByConversation(cid)
        val srcPins = srcDb.contextPinDao().getByConversation(cid)
        val srcRefs = srcDb.contextReferenceDao().getByConversation(cid)
        val srcCkMetas = srcDb.contextCheckpointMetaDao().observeByConversation(cid).first()

        val mergeConv = mergeDb.conversationDao().getAll().single()
        assertEquals(cid, mergeConv.id)
        assertEquals(srcConv.currentLeafId, mergeConv.currentLeafId)
        val mergeMsgs = mergeDb.messageDao().getByConversation(cid)
        assertEquals(srcMsgs.size, mergeMsgs.size)
        assertEquals(srcMsgs.map { it.id }.toSet(), mergeMsgs.map { it.id }.toSet())
        assertEquals(
            srcMsgs.associate { it.id to sha256Hex(it.content.toByteArray(Charsets.UTF_8)) },
            mergeMsgs.associate { it.id to sha256Hex(it.content.toByteArray(Charsets.UTF_8)) },
        )
        val mergeCkMetaSize = mergeDb.contextCheckpointMetaDao().observeByConversation(cid).first().size
        assertTrue("D02 后检查点元数据不少于 20 条：${srcCkMetas.size}", srcCkMetas.size >= 20)
        assertEquals("恢复后检查点元数据必须与源库同构一致", srcCkMetas.size, mergeCkMetaSize)
        metrics["restoredMergeMessages"] = mergeMsgs.size

        val newConv = copyDb.conversationDao().getAll().single { it.title == srcConv.title }
        val newCid = newConv.id
        assertNotEquals(cid, newCid)
        val newMsgs = copyDb.messageDao().getByConversation(newCid)
        assertEquals("恢复消息数量与源库完全一致", srcMsgs.size, newMsgs.size)
        metrics["restoredCopyMessages"] = newMsgs.size

        val newByContent = HashMap<String, MessageEntity>(newMsgs.size * 2)
        for (m in newMsgs) assertNull("每条消息正文在合成数据集中唯一", newByContent.put(m.content, m))
        val idMap = HashMap<String, String>(srcMsgs.size * 2)
        for (m in srcMsgs) idMap[m.id] = newByContent[m.content]?.id ?: throw AssertionError("缺少映射消息：${m.id}")

        val newById = newMsgs.associateBy { it.id }
        var messageHashMatches = 0
        var parentLinkMatches = 0
        for (old in srcMsgs) {
            val n = newById[idMap[old.id]]!!
            if (sha256Hex(old.content.toByteArray(Charsets.UTF_8)) == sha256Hex(n.content.toByteArray(Charsets.UTF_8))) messageHashMatches++
            if (n.parentId == old.parentId?.let { idMap[it] } && n.conversationId == newCid) parentLinkMatches++
        }
        assertEquals(srcMsgs.size, messageHashMatches)
        assertEquals(srcMsgs.size, parentLinkMatches)
        assertEquals("currentLeafId 映射正确", idMap[srcConv.currentLeafId], newConv.currentLeafId)
        metrics["messageBodyHashMatchedCount"] = messageHashMatches
        metrics["parentChildLinkMatchedCount"] = parentLinkMatches

        val reachabilityLeaves = (subBranchLeaves + editLeafIds.shuffled(java.util.Random(99L)).take(20) + listOf(leafAfterEdit, newCkLeaf))
        for (oldLeaf in reachabilityLeaves) {
            val mappedLeaf = idMap[oldLeaf] ?: throw AssertionError("叶节点未映射：$oldLeaf")
            val srcChainIds = reconstructPath(srcMsgs, oldLeaf).map { it.id }
            val newChainIds = reconstructPath(newMsgs, mappedLeaf).map { it.id }
            assertEquals("分支 $oldLeaf 在恢复库中的父子链必须逐节点同构可达", srcChainIds.map { idMap[it] }, newChainIds)
        }
        metrics["branchesReachableVerifiedCount"] = reachabilityLeaves.size
        val longChainRestoredChars = reconstructPath(newMsgs, idMap[leafAfterEdit]).sumOf { it.content.length.toLong() }
        assertEquals("长主分支恢复后逐字重建字数与压缩前一致", editedBranchChars, longChainRestoredChars)

        val newAtts = copyDb.attachmentDao().getByConversation(newCid)
        assertEquals(130, newAtts.size)
        val newAttByName = newAtts.associateBy { it.fileName }
        val attIdMap = HashMap<String, String>()
        var attHashMatches = 0
        for (oldA in srcAtts) {
            val nA = newAttByName[oldA.fileName] ?: throw AssertionError("恢复后缺少附件 ${oldA.fileName}")
            assertNull("独立副本恢复后 remoteFileId 必须清空", nA.remoteFileId)
            assertNotNull(nA.localPath)
            val fNew = File(nA.localPath!!)
            assertTrue("恢复附件文件存在：$fNew", fNew.isFile)
            if (sha256Hex(fNew.readBytes()) == sha256Hex(attSourceFiles[oldA.id]!!.readBytes())) attHashMatches++
            assertEquals(idMap[oldA.messageId], nA.messageId)
            assertEquals(newCid, nA.conversationId)
            attIdMap[oldA.id] = nA.id
        }
        assertEquals(130, attHashMatches)
        metrics["attachmentSha256MatchedCount"] = attHashMatches

        val newPins = copyDb.contextPinDao().getByConversation(newCid)
        assertEquals(50, newPins.size)
        val newPinsByText = newPins.associateBy { it.text }
        for (oldP in srcPins) {
            val np = newPinsByText[oldP.text]!!
            assertEquals(idMap[oldP.sourceMessageId], np.sourceMessageId)
            assertEquals(idMap[oldP.sourceBranchLeafId], np.sourceBranchLeafId)
        }

        val newRefs = copyDb.contextReferenceDao().getByConversation(newCid)
        assertEquals(100, newRefs.size)
        val newRefsByLabel = newRefs.associateBy { it.label }
        for (oldR in srcRefs) {
            val nr = newRefsByLabel[oldR.label]!!
            val expectedTarget = when (oldR.kind) {
                ContextReferenceKinds.MESSAGE -> idMap[oldR.targetId]
                ContextReferenceKinds.ATTACHMENT -> attIdMap[oldR.targetId]
                else -> oldR.targetId
            }
            assertEquals("引用 targetId 映射重建一致", expectedTarget, nr.targetId)
            assertEquals(oldR.branchLeafId?.let { idMap[it] }, nr.branchLeafId)
            assertEquals(newCid, nr.conversationId)
        }

        val newCkMetas = copyDb.contextCheckpointMetaDao().observeByConversation(newCid).first()
        assertEquals("检查点元数据全部恢复（源库与独立副本同构）", srcCkMetas.size, newCkMetas.size)
        val newCkByCreated = newCkMetas.associateBy { it.createdAt }
        for (oldCk in srcCkMetas) {
            val nck = newCkByCreated[oldCk.createdAt] ?: throw AssertionError("缺少检查点元数据 ${oldCk.id}")
            assertEquals(idMap[oldCk.rootMessageId], nck.rootMessageId)
            assertEquals(idMap[oldCk.sourceLeafId], nck.sourceLeafId)
            val selIds = JSONArray(nck.selectedAttachmentIdsJson)
            for (i in 0 until selIds.length()) {
                assertTrue("检查点选择的附件 ID 已映射到恢复后的真实附件记录", newAtts.any { it.id == selIds.getString(i) })
            }
        }
        metrics["checkpointMetaRestoredCount"] = newCkMetas.size
    }

    private suspend fun step5AuditAndResend() {
        val copyDb = dbCopy!!
        val tAudit0 = System.currentTimeMillis()
        val audit = DataIntegrityAudit(copyDb).runAudit(deepSnapshotHashCheck = true)
        metrics["deepAuditMs"] = System.currentTimeMillis() - tAudit0
        metrics["deepAuditDimensionCount"] = audit.results.size
        metrics["deepAuditIssues"] = audit.hasIssues
        metrics["deepAuditSummaries"] = audit.results.map { "${it.key}:${it.severity}(${it.count})" }
        assertEquals(8, audit.results.size)
        assertTrue("一致性读事务执行", audit.consistentReadTransaction)
        assertFalse("恢复后深度数据自检不得有任何 ISSUE：${audit.toPlainText()}", audit.hasIssues)

        val c2 = AppContainer(context, copyDb).also { container2 = it }
        c2.recovered.await()
        val resendInputs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val resendProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                resendInputs += request.messages.joinToString("\n") { it.content }
                return ModelResponse("RESEND_AFTER_RESTORE_OK_已恢复后续聊成功")
            }
        }
        val tc2 = TaskCoordinator(
            container = c2, scope = coordScope,
            provider = { _, _ -> resendProvider },
            loadKey = { "sk-synthetic-offline-fake" },
            loadKeyForProfile = { "sk-synthetic-offline-fake" },
            tools = { emptyList() },
        )
        val tResend0 = System.currentTimeMillis()
        val newCid = copyDb.conversationDao().getAll().single().id
        val convRestored = copyDb.conversationDao().get(newCid)!!
        val newMsgs = copyDb.messageDao().getByConversation(newCid)
        val planResend = planTurn(newCid, convRestored, newMsgs, emptyList(), "恢复后再次发送：请确认前序约束已接续", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.AUTO_EDIT)
            .copy(expectedDemoMode = false, historyLimit = 80)
        val resendRunId = tc2.startWithRunId(planResend)
        assertNotNull("恢复后再次发送任务必须启动", resendRunId)
        assertTrue(tc2.awaitRun(resendRunId!!, 60_000))
        withTimeout(10_000) { while (tc2.busy(newCid)) delay(30) }
        assertEquals(RunStatuses.COMPLETED, copyDb.agentRunDao().get(resendRunId)?.status)
        val afterResendConv = copyDb.conversationDao().get(newCid)!!
        val afterResendMsg = copyDb.messageDao().get(afterResendConv.currentLeafId!!)
        assertEquals("RESEND_AFTER_RESTORE_OK_已恢复后续聊成功", afterResendMsg?.content)
        val resendAllInput = synchronized(resendInputs) { resendInputs.joinToString("\n") }
        assertTrue("恢复后发送的模型输入包含恢复的压缩检查点上下文", resendAllInput.contains("上下文压缩检查点"))
        assertTrue("恢复后发送的模型输入包含新提问", resendAllInput.contains("恢复后再次发送：请确认前序约束已接续"))
        metrics["resendAfterRestoreMs"] = System.currentTimeMillis() - tResend0
        metrics["resendSuccess"] = true
    }

    private suspend fun cleanupResources() {
        runCatching { samplerJob?.cancelAndJoin() }
        runCatching { collectJob?.cancelAndJoin() }
        runCatching { vm?.let { v -> v.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() } } }
        runCatching { coordScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() } }
        runCatching { container1?.appScope?.coroutineContext?.get(Job)?.let { j -> j.cancelAndJoin() } }
        runCatching { container2?.appScope?.coroutineContext?.get(Job)?.let { j -> j.cancelAndJoin() } }
        runCatching { db1?.close() }
        runCatching { dbCopy?.close() }
        runCatching { dbMerge?.close() }
        context.deleteDatabase(dbName1)
        context.deleteDatabase(dbNameCopy)
        context.deleteDatabase(dbNameMerge)
        runCatching { workDir.deleteRecursively() }
        runCatching { outDir.deleteRecursively() }
        runCatching {
            restoredRoot.listFiles()?.forEach { f -> if (f.name !in restoredBefore) f.deleteRecursively() }
        }
        runCatching {
            val store = SettingsStore(context)
            store.setDemoMode(false)
            store.setPrewarmSummaryEnabled(false)
            store.setContextWindowTokens(128_000)
        }
    }

    private fun writeMetricsFile() {
        val jsonObj = JSONObject()
        for ((k, v) in metrics) {
            when (v) {
                null -> jsonObj.put(k, JSONObject.NULL)
                is List<*> -> jsonObj.put(k, JSONArray(v))
                is String, is Number, is Boolean -> jsonObj.put(k, v)
                else -> jsonObj.put(k, v.toString())
            }
        }
        val jsonText = jsonObj.toString(2)
        File(context.filesDir, "v84-e2e-metrics.json").writeText(jsonText, Charsets.UTF_8)
        println("V84_E2E_METRICS_WRITTEN bytes=${jsonText.length} status=${metrics["status"]}")
    }
}
