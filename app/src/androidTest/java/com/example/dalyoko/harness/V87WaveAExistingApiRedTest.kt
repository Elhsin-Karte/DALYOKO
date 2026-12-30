package com.example.dalyoko.harness

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.ReservationStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.importer.DeepSeekExportImporter
import com.example.dalyoko.data.importer.ImportDuplicatePolicy
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveAExistingApiRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun buildImportZip(convId: String, fileSpecs: List<Pair<String, String>>, contents: List<ByteArray>): File {
        val zipFile = File(context.cacheDir, "wa-imp-${UUID.randomUUID()}.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zout ->
            fun entry(name: String, bytes: ByteArray) {
                zout.putNextEntry(ZipEntry(name))
                zout.write(bytes)
                zout.closeEntry()
            }
            entry("manifest.json", JSONObject().put("export_format_version", 3).toString().toByteArray(Charsets.UTF_8))
            entry("chat_session_index.json", JSONArray().put(JSONObject().put("id", convId).put("title", "WA 测试会话")).toString().toByteArray(Charsets.UTF_8))
            val filesArr = JSONArray()
            fileSpecs.forEachIndexed { idx, spec ->
                val zipPath = "chat_sessions/${convId}_files/item-$idx.dat"
                val fObj = JSONObject()
                    .put("id", spec.first)
                    .put("file_name", spec.second)
                    .put("file_size", contents[idx].size)
                    .put("export_path", zipPath)
                filesArr.put(fObj)
            }
            val fragments = JSONArray().put(JSONObject().put("type", "FILE").put("files", filesArr))
            val msg = JSONObject()
                .put("id", 1L)
                .put("parent_id", JSONObject.NULL)
                .put("role", "USER")
                .put("content", "导入附件测试")
                .put("inserted_at", "2026-01-01T00:00:00Z")
                .put("fragments", fragments)
            val convJson = JSONObject()
                .put("id", convId)
                .put("title", "WA 测试会话")
                .put("current_message_id", 1L)
                .put("inserted_at", "2026-01-01T00:00:00Z")
                .put("updated_at", "2026-01-01T00:00:00Z")
                .put("messages", JSONArray().put(msg))
            entry("chat_sessions/$convId.json", convJson.toString().toByteArray(Charsets.UTF_8))
            fileSpecs.forEachIndexed { idx, _ ->
                entry("chat_sessions/${convId}_files/item-$idx.dat", contents[idx])
            }
        }
        return zipFile
    }

    private fun importsRoot(): File = File(context.filesDir, "imports")

    private fun cleanImportsFor(convIds: List<String>) {
        for (cid in convIds) {
            importsRoot().listFiles()?.filter { it.isDirectory && (it.name == cid || it.name.startsWith(cid.take(20) + "-")) }?.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun n20CleanUnderscoreJoinCollisionNeverMixesContentsAndOrderIndependent(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val convId1 = "c-n20-1"
        val convId2 = "c-n20-2"
        try {
            val importer = DeepSeekExportImporter(context, db, SettingsStore(context))
            val specs = listOf(
                "a_b" to "c.txt",
                "a" to "b_c.txt",
            )
            val f1 = buildImportZip(convId1, specs, listOf("FIRST-AAA".toByteArray(), "SECOND-BBB".toByteArray()))
            val s1 = importer.importSelected(Uri.fromFile(f1), setOf(convId1), ImportDuplicatePolicy.SKIP)
            assertEquals("first import failed: ${s1.failures}", 0, s1.failed)
            val rows1 = db.attachmentDao().getByConversation(convId1)
            assertEquals(2, rows1.size)
            val a1 = rows1.first { it.fileId == "a_b" }
            val b1 = rows1.first { it.fileId == "a" }
            assertNotNull("碰撞附件 A 的 localPath 不应为空/丢失（N20）", a1.localPath)
            assertNotNull("碰撞附件 B 的 localPath 不应为空/丢失（N20）", b1.localPath)
            assertNotEquals("两个不同附件绝不能共用同一个物理路径", a1.localPath, b1.localPath)
            assertEquals("FIRST-AAA", File(a1.localPath!!).readText())
            assertEquals("SECOND-BBB", File(b1.localPath!!).readText())

            // Swapped import order must produce identical per-attachment contents
            val f2 = buildImportZip(convId2, listOf(specs[1], specs[0]), listOf("SECOND-BBB".toByteArray(), "FIRST-AAA".toByteArray()))
            val s2 = importer.importSelected(Uri.fromFile(f2), setOf(convId2), ImportDuplicatePolicy.SKIP)
            assertEquals(0, s2.failed)
            val rows2 = db.attachmentDao().getByConversation(convId2)
            assertEquals("FIRST-AAA", File(rows2.first { it.fileId == "a_b" }.localPath!!).readText())
            assertEquals("SECOND-BBB", File(rows2.first { it.fileId == "a" }.localPath!!).readText())
        } finally {
            cleanImportsFor(listOf(convId1, convId2))
            db.close()
        }
        Unit
    }

    @Test
    fun n20SameFileNameDistinctIdsAndRepairRestoresDeletedFileWithoutDuplicates(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val convId = "c-n20-dup"
        try {
            val importer = DeepSeekExportImporter(context, db, SettingsStore(context))
            val specs = listOf(
                "same-name-a" to "report.txt",
                "same-name-b" to "report.txt",
            )
            val f1 = buildImportZip(convId, specs, listOf("VER-ONE".toByteArray(), "VER-TWO".toByteArray()))
            val s1 = importer.importSelected(Uri.fromFile(f1), setOf(convId), ImportDuplicatePolicy.SKIP)
            assertEquals(0, s1.failed)
            val rows = db.attachmentDao().getByConversation(convId)
            assertEquals(2, rows.size)
            val contents = rows.map { File(it.localPath!!).readText() }.sorted()
            assertEquals(listOf("VER-ONE", "VER-TWO"), contents)

            val dir = File(context.filesDir, "imports").let { root -> root.listFiles()?.firstOrNull { it.isDirectory && it.name == convId } }
            assertNotNull("会话导入目录应存在", dir)
            val fileCountBefore = dir!!.walkTopDown().filter { it.isFile }.count()
            val bRow = rows.first { it.fileId == "same-name-b" }
            assertTrue(File(bRow.localPath!!).delete())
            val repair = importer.importSelected(Uri.fromFile(f1), setOf(convId), ImportDuplicatePolicy.REPAIR)
            assertEquals(0, repair.failed)
            val afterRows = db.attachmentDao().getByConversation(convId)
            assertEquals("VER-ONE", File(afterRows.first { it.fileId == "same-name-a" }.localPath!!).readText())
            assertEquals("VER-TWO", File(afterRows.first { it.fileId == "same-name-b" }.localPath!!).readText())
            val fileCountAfter = dir.walkTopDown().filter { it.isFile }.count()
            assertEquals("修复丢失文件不应额外产生重复物理副本", fileCountBefore, fileCountAfter)
        } finally {
            cleanImportsFor(listOf(convId))
            db.close()
        }
        Unit
    }

    @Test
    fun n34LongChineseAndEmojiNamesImportSuccessfullyWithOriginalDisplayName(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val convId = "c-n34-utf8"
        try {
            val importer = DeepSeekExportImporter(context, db, SettingsStore(context))
            val cnName = "测".repeat(90) + ".txt"
            val emojiName = "😀".repeat(60) + ".txt"
            val specs = listOf(
                "utf8-cn" to cnName,
                "utf8-em" to emojiName,
            )
            val f = buildImportZip(convId, specs, listOf("中文内容OK".toByteArray(), "EMOJI内容OK".toByteArray()))
            val summary = runCatching { importer.importSelected(Uri.fromFile(f), setOf(convId), ImportDuplicatePolicy.SKIP) }.getOrNull()
            assertNotNull("长中文/Emoji 文件名导入不应抛异常", summary)
            assertEquals("导入附件失败列表不应非空：${summary!!.failures}", 0, summary.failed)
            val rows = db.attachmentDao().getByConversation(convId)
            assertEquals(2, rows.size)
            val cnRow = rows.first { it.fileId == "utf8-cn" }
            assertEquals("数据库展示名必须完整保留原始长文件名", cnName, cnRow.fileName)
            val emojiRow = rows.first { it.fileId == "utf8-em" }
            assertEquals(emojiName, emojiRow.fileName)
            assertFalse(emojiRow.fileName.contains('\uFFFD'))
            for (r in rows) {
                assertNotNull("导入后附件 localPath 不得为空（文件名超字节上限导致附件丢失）", r.localPath)
                val disk = File(r.localPath!!)
                assertTrue("本地存储文件必须存在：$disk", disk.isFile)
                assertTrue("单个文件磁盘名 UTF-8 字节数必须 <= 255，实测 ${disk.name.toByteArray(Charsets.UTF_8).size}", disk.name.toByteArray(Charsets.UTF_8).size <= 255)
            }
        } finally {
            cleanImportsFor(listOf(convId))
            db.close()
        }
        Unit
    }

    private fun ledgerEntry(attemptId: String, poolKey: String, pricing: String, snapJson: String?): UsageLedgerEntryEntity =
        UsageLedgerEntryEntity(
            attemptId = attemptId, logicalRequestId = "lr-$attemptId", parentAttemptId = null,
            poolKey = poolKey, runId = null, conversationId = null, workspaceKey = "default",
            kind = "CHAT", providerProfileId = "deepseek", providerLabel = "DeepSeek",
            baseUrl = "https://api.deepseek.com", endpointHost = "api.deepseek.com", model = "deepseek-chat",
            currency = "CNY", pricingStatus = pricing, settlementState = SettlementStates.PENDING_REVIEW,
            promptTokens = null, cacheHitTokens = null, cacheMissTokens = null, cacheWriteTokens = null,
            completionTokens = null, reasoningTokens = null, originalAmountMicros = null, settledCostMicros = null,
            reservedCostMicros = 500_000L, maxTokensReserved = 1024, dayKey = "2026-12-30",
            priceSnapshotJson = snapJson, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = null,
        )

    @Test
    fun n32PricedEntryMissingPriceSnapshotNeverZeroSettlesAndUnpricedStillWorks(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        try {
            c.recovered.await()
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity("pool-wA", 10_000_000L, 20, 1L, 1L))
            val usage = "{\"prompt_tokens\":1200,\"completion_tokens\":300}"
            val badCases = listOf<String?>(null, "", "   ", "{broken-json")
            var idx = 0
            for (snap in badCases) {
                val id = "att-priced-$idx"
                idx++
                db.budgetDao().insertEntryIgnore(ledgerEntry(id, "pool-wA", PricingStatuses.PRICED, snap))
                db.budgetDao().upsertReservation(BudgetReservationEntity(id, "pool-wA", 500_000L, ReservationStatuses.ACTIVE, 1L, 1L))
                val ok = c.budgetGate.reconcileAttempt(id, usage)
                assertFalse("PRICED 但快照为 $snap 时绝不许结算成功", ok)
                val after = db.budgetDao().getEntry(id)!!
                assertEquals(SettlementStates.PENDING_REVIEW, after.settlementState)
                assertEquals(ReservationStatuses.ACTIVE, db.budgetDao().getReservation(id)!!.status)
            }
            val unpricedId = "att-unpriced-ok"
            db.budgetDao().insertEntryIgnore(ledgerEntry(unpricedId, "pool-wA", PricingStatuses.UNPRICED, null))
            val okUn = c.budgetGate.reconcileAttempt(unpricedId, usage)
            assertTrue("显式 UNPRICED 原有处理契约必须保留", okUn)
            val unAfter = db.budgetDao().getEntry(unpricedId)!!
            assertEquals(SettlementStates.SETTLED, unAfter.settlementState)
            assertEquals(PricingStatuses.UNPRICED, unAfter.pricingStatus)
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n27SnapshotAndQueueRowRollbackTogetherUnderSqliteFault(): Unit = runBlocking {
        val dbName = "wa-n27-${UUID.randomUUID().toString().take(8)}.db"
        val dbFile = context.getDatabasePath(dbName)
        var db: AppDatabase? = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        var c: AppContainer? = null
        try {
            val d = db!!
            c = AppContainer(context, d)
            c.recovered.await()
            d.conversationDao().insert(ConversationEntity("conv-n27", "N27 会话", null, "deepseek-chat", 1L, 1L))
            d.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_qs_insert BEFORE INSERT ON queued_sends BEGIN SELECT RAISE(ABORT, 'injected queue insert failure'); END",
            )
            var threw = false
            try {
                c.sendSnapshotManager.createQueuedSnapshot(
                    conversationId = "conv-n27", draftText = "原子入队测试消息", draftAttachments = emptyList(),
                    model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                    profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = null,
                )
            } catch (t: Throwable) {
                threw = true
            } finally {
                d.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_qs_insert")
            }
            assertTrue("注入队列写入故障后 createQueuedSnapshot 必须抛出异常", threw)
            val snapCount = withContext(Dispatchers.IO) {
                d.query("SELECT COUNT(*) FROM send_snapshots WHERE status = ?", arrayOf("QUEUED")).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            }
            val qCount = withContext(Dispatchers.IO) {
                d.query("SELECT COUNT(*) FROM queued_sends", emptyArray<Any?>()).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            }
            assertEquals("事务提交失败后绝不允许留下孤儿 QUEUED 快照", 0L, snapCount)
            assertEquals(0L, qCount)

            // Also verify on disk after close & reopen
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            d.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            val snapCount2 = withContext(Dispatchers.IO) {
                db!!.query("SELECT COUNT(*) FROM send_snapshots", emptyArray<Any?>()).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            }
            assertEquals(0L, snapCount2)
        } finally {
            runCatching { c?.appScope?.coroutineContext?.get(kotlinx.coroutines.Job)?.cancel() }
            runCatching { db?.close() }
            context.deleteDatabase(dbName)
        }
        Unit
    }

    @Test
    fun n27ConcurrentQueueInsertsProduceUniquePositions(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity("conv-conc", "并发入队", null, "deepseek-chat", 1L, 1L))
            val jobs = (1..16).map { i ->
                async(Dispatchers.IO) {
                    c.sendSnapshotManager.createQueuedSnapshot(
                        conversationId = "conv-conc", draftText = "并发消息 $i", draftAttachments = emptyList(),
                        model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                        profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = null,
                    )
                }
            }
            jobs.forEach { it.await() }
            val rows = db.queuedSendDao().getByConversation("conv-conc")
            assertEquals(16, rows.size)
            assertEquals("16 个并发入队位置 position 不得重复", 16, rows.map { it.position }.toSet().size)
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n26FailedEnqueueDoesNotMixOldAttachmentIntoNewComposerText(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "conv-n26-mix"
        val qRoot = File(context.filesDir, "queued-drafts")
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N26 会话", "mA", "deepseek-chat", 1L, 1L))
            val srcFile = File(context.cacheDir, "score-${UUID.randomUUID()}.pdf").apply { writeText("PDF-DATA") }
            val attA = AttachmentEntity(
                id = "att-a-pdf", conversationId = cid, messageId = "mA", fileId = "fa-pdf",
                fileName = "成绩单.pdf", mimeType = "application/pdf", sizeBytes = srcFile.length(),
                localPath = srcFile.absolutePath, exportPath = null, isImage = false, createdAt = 1L,
            )
            qRoot.deleteRecursively()
            qRoot.writeText("blocker-not-dir")
            val store = PersistentDraftStore(db.persistentDraftDao())
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                vm.draft.value = "A 请分析成绩单"
                vm.staged.value = listOf(attA)
                vm.enqueueDraft()
                // Simulate user typing new message B (no attachment) immediately while A's IO copy is about to fail
                vm.draft.value = "B 帮我写 C++ BFS 模板"
                withTimeout(8_000) { while (vm.localError.value == null) delay(20) }
                assertEquals("用户已输入的新正文必须原样保留", "B 帮我写 C++ BFS 模板", vm.draft.value)
                assertTrue("旧消息的附件绝不能混入新输入框的附件列表", vm.staged.value.isEmpty())
                val savedFailed = store.load("$cid#failed_enqueue")
                assertNotNull("失败的原草稿 A（正文+附件）必须作为独立失败草稿持久保留", savedFailed)
                assertEquals("A 请分析成绩单", savedFailed!!.text)
                val stagedFailed = PersistentDraftStore.deserializeStagedDetailed(savedFailed.stagedJson).available
                assertEquals(1, stagedFailed.size)
                assertEquals("成绩单.pdf", stagedFailed[0].fileName)
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            qRoot.deleteRecursively()
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n26UntouchedComposerRestoresWholeDraftOnFailureAndOnCancellation(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "conv-n26-restore"
        val qRoot = File(context.filesDir, "queued-drafts")
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N26 恢复会话", "mA", "deepseek-chat", 1L, 1L))
            val srcFile = File(context.cacheDir, "note-${UUID.randomUUID()}.txt").apply { writeText("ATTACH-BYTES") }
            val att = AttachmentEntity(
                id = "att-note", conversationId = cid, messageId = "mA", fileId = "fnote",
                fileName = "note.txt", mimeType = "text/plain", sizeBytes = srcFile.length(),
                localPath = srcFile.absolutePath, exportPath = null, isImage = false, createdAt = 1L,
            )
            val store = PersistentDraftStore(db.persistentDraftDao())

            // Case 1: untouched composer on failure -> full restore of text + attachments together
            qRoot.deleteRecursively()
            qRoot.writeText("blocker-not-dir")
            val vm1 = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                vm1.draft.value = "完整恢复草稿正文"
                vm1.staged.value = listOf(att)
                vm1.enqueueDraft()
                withTimeout(8_000) { while (vm1.localError.value == null) delay(20) }
                assertEquals("完整恢复草稿正文", vm1.draft.value)
                assertEquals(1, vm1.staged.value.size)
                assertEquals("note.txt", vm1.staged.value[0].fileName)
            } finally {
                vm1.viewModelScope.cancel()
            }

            // Case 2: cancellation during in-flight enqueue -> must preserve draft bundle (restore to composer or persist)
            qRoot.deleteRecursively()
            val cid2 = "conv-n26-cancel"
            db.conversationDao().insert(ConversationEntity(cid2, "取消会话", null, "deepseek-chat", 1L, 1L))
            val vm2 = ChatViewModel(c, cid2, fresh = false, draftStoreOverride = store)
            vm2.draft.value = "取消途中绝不能丢的正文"
            vm2.staged.value = listOf(att)
            vm2.enqueueDraft()
            vm2.viewModelScope.cancel()
            kotlinx.coroutines.withTimeoutOrNull(4_000) {
                while (vm2.draft.value != "取消途中绝不能丢的正文" && store.load("$cid2#failed_enqueue") == null && store.load(cid2)?.text != "取消途中绝不能丢的正文") {
                    delay(20)
                }
            }
            val preservedInComposer = vm2.draft.value == "取消途中绝不能丢的正文" && vm2.staged.value.isNotEmpty()
            val failedRow = store.load("$cid2#failed_enqueue") ?: store.load(cid2)
            assertTrue("取消途中的草稿与附件必须可恢复：实际 draft=" + vm2.draft.value + " staged=" + vm2.staged.value.size + " err=" + vm2.localError.value + " failedRowText=" + failedRow?.text, preservedInComposer || (failedRow != null && failedRow.text == "取消途中绝不能丢的正文"))
        } finally {
            qRoot.deleteRecursively()
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }
}
