package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.PersistentDraftDao
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.harness.PersistentDraftStore
import com.example.dalyoko.harness.decodeAttachmentStamps
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveIDraftQueueRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private suspend fun failedRows(db: AppDatabase, cid: String): List<PersistentDraftEntity> =
        db.persistentDraftDao().getAll().filter {
            it.conversationId.startsWith("$cid#failed_enqueue") || it.conversationId.startsWith("new:$cid#failed_enqueue")
        }

    private fun countSnapshots(db: AppDatabase, cid: String, text: String): Long =
        db.openHelper.writableDatabase.query(
            "SELECT COUNT(*) FROM send_snapshots WHERE conversationId = ? AND draftText = ?",
            arrayOf(cid, text),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

    private fun countQueueRows(db: AppDatabase, cid: String): Long =
        db.openHelper.writableDatabase.query(
            "SELECT COUNT(*) FROM queued_sends WHERE conversationId = ?", arrayOf(cid),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

    private fun makeAtt(cid: String, tag: String, file: File): AttachmentEntity = AttachmentEntity(
        id = "att-$tag-$cid-${UUID.randomUUID().toString().take(4)}", conversationId = cid, messageId = "", fileId = "f-$tag-$cid",
        fileName = file.name, mimeType = "text/plain", sizeBytes = file.length(),
        localPath = file.absolutePath, createdAt = 1L,
    )

    private fun tempFile(tag: String, content: String): File =
        File(context.cacheDir, "wi-$tag-${UUID.randomUUID().toString().take(8)}.txt").apply { writeText(content, Charsets.UTF_8) }

    private suspend fun setupEnv(cid: String): Pair<AppDatabase, AppContainer> {
        val db = newDb()
        val c = AppContainer(context, db)
        c.recovered.await()
        db.conversationDao().insert(ConversationEntity(cid, "第五轮队列测试", "m0", "deepseek-chat", 1L, 1L))
        db.messageDao().insert(MessageEntity("m0", cid, null, com.example.dalyoko.data.local.MessageRoles.USER, "起点", createdAt = 1L))
        return db to c
    }

    @Test
    fun n63PureTextCancellationAfterQueueCommitDoesNotDuplicateIntoFailedDrafts(): Unit = runBlocking {
        val cid = "c-wi-n63-text"
        val (db, c) = setupEnv(cid)
        val text = "纯文本提交后取消测试N63_731"
        val vm = ChatViewModel(c, cid, fresh = false)
        try {
            c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = { vm.viewModelScope.cancel() }
            vm.draft.value = text
            vm.staged.value = emptyList()
            vm.enqueueDraft()
            withTimeout(6_000) { while (countSnapshots(db, cid, text) == 0L) delay(25) }
            delay(1_000)
            assertEquals("队列中应恰好 1 个已提交快照", 1L, countSnapshots(db, cid, text))
            val dup = failedRows(db, cid).count { it.text == text }
            assertEquals("纯文本已提交入队后取消绝不能重复写入失败草稿（N63）", 0, dup)
            Unit
        } finally {
            c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = null
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n60RetryWithMissingOneAttachmentBlocksAndKeepsDraft(): Unit = runBlocking {
        val cid = "c-wi-n60-part"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "请对比 A.pdf 和 B.pdf 的实验方法"
        val fa = tempFile("n60a", "A_CONTENT")
        val fb = tempFile("n60b", "B_CONTENT")
        val store = PersistentDraftStore(db.persistentDraftDao())
        store.save(key, text, listOf(makeAtt(cid, "a", fa), makeAtt(cid, "b", fb)), null)
        fb.delete()
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
        try {
            vm.retryFailedDraft(key)
            withTimeoutOrNull(3_000) { while (vm.localError.value == null) delay(40) }
            delay(300)
            assertEquals("部分附件缺失时禁止创建发送快照", 0L, countSnapshots(db, cid, text))
            assertEquals("部分附件缺失时禁止写入发送队列", 0L, countQueueRows(db, cid))
            assertNotNull("附件缺失暂停重试时必须保留失败草稿", store.load(key))
            val err = vm.localError.value.orEmpty()
            assertTrue("必须给出附件缺失的明确提示而非假报已入队，实际：$err", err.contains("附件") && (err.contains("缺失") || err.contains("无法读取") || err.contains("损坏")))
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
            fa.delete()
        }
        Unit
    }

    @Test
    fun n60RetryWithAllAttachmentsMissingBlocksAndKeepsDraft(): Unit = runBlocking {
        val cid = "c-wi-n60-allmiss"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "正文在但两个附件都没了"
        val fa = tempFile("n60all1", "A")
        val fb = tempFile("n60all2", "B")
        val store = PersistentDraftStore(db.persistentDraftDao())
        store.save(key, text, listOf(makeAtt(cid, "a1", fa), makeAtt(cid, "b1", fb)), null)
        fa.delete()
        fb.delete()
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
        try {
            vm.retryFailedDraft(key)
            withTimeoutOrNull(3_000) { while (vm.localError.value == null) delay(40) }
            delay(300)
            assertEquals(0L, countSnapshots(db, cid, text))
            assertEquals(0L, countQueueRows(db, cid))
            assertNotNull(store.load(key))
            assertNotNull("全部附件缺失必须提示用户而非静默发送纯文本", vm.localError.value)
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n60RetryWithCorruptStagedJsonBlocksAndKeepsDraft(): Unit = runBlocking {
        val cid = "c-wi-n60-corrupt"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "附件清单JSON已损坏的正文"
        db.persistentDraftDao().upsert(PersistentDraftEntity(key, text, "{broken-json-array", null, System.currentTimeMillis()))
        val store = PersistentDraftStore(db.persistentDraftDao())
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
        try {
            vm.retryFailedDraft(key)
            withTimeoutOrNull(3_000) { while (vm.localError.value == null) delay(40) }
            delay(300)
            assertEquals("JSON 损坏时绝不能静默丢掉附件直接重试", 0L, countSnapshots(db, cid, text))
            assertEquals(0L, countQueueRows(db, cid))
            assertNotNull("JSON 损坏时失败草稿记录必须保留", store.load(key))
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n60SuccessfulRetryCopiesAttachmentsSoCacheCleanupKeepsThemReadable(): Unit = runBlocking {
        val cid = "c-wi-n60-copy"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "附件完整可读后重试必须复制到队列目录"
        val orig = tempFile("n60cache", "CACHE_ORIGINAL_BYTES_456")
        val store = PersistentDraftStore(db.persistentDraftDao())
        store.save(key, text, listOf(makeAtt(cid, "cp", orig)), null)
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
        try {
            vm.retryFailedDraft(key)
            withTimeout(6_000) { while (countSnapshots(db, cid, text) == 0L) delay(30) }
            withTimeoutOrNull(3_000) { while (store.load(key) != null) delay(30) }
            val manifest = db.openHelper.writableDatabase.query(
                "SELECT attachmentManifestJson FROM send_snapshots WHERE conversationId = ? AND draftText = ? LIMIT 1",
                arrayOf(cid, text),
            ).use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
            assertNotNull(manifest)
            val stamps = decodeAttachmentStamps(manifest!!)
            assertEquals(1, stamps.size)
            val qPath = stamps[0].localPath
            assertNotNull(qPath)
            orig.delete()
            assertTrue("重试成功后即使原缓存被清理，队列快照附件副本仍必须可读（说明重试走了队列复制）", qPath != null && File(qPath).isFile)
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
            orig.delete()
        }
        Unit
    }

    @Test
    fun n61ConcurrentTwentyRetriesCreateExactlyOneTask(): Unit = runBlocking {
        val cid = "c-wi-n61-conc"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "N61并发重试唯一性验证正文"
        val realDao = db.persistentDraftDao()
        val store = PersistentDraftStore(realDao)
        store.save(key, text, emptyList(), null)
        val gate = CompletableDeferred<Unit>()
        val getCalls = AtomicInteger(0)
        val gatedDao = object : PersistentDraftDao by realDao {
            override suspend fun get(conversationId: String): PersistentDraftEntity? {
                val row = realDao.get(conversationId)
                if (conversationId == key) {
                    val n = getCalls.incrementAndGet()
                    if (n >= 20) gate.complete(Unit)
                    withTimeoutOrNull(600) { gate.await() }
                }
                return row
            }
        }
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(gatedDao))
        try {
            repeat(20) { vm.retryFailedDraft(key) }
            withTimeout(10_000) { while (realDao.get(key) != null) delay(30) }
            delay(2_000)
            assertEquals("并发 20 次重试同一失败草稿最终只能产生 1 个发送快照", 1L, countSnapshots(db, cid, text))
            assertEquals("并发 20 次重试只能产生 1 条有效队列记录", 1L, countQueueRows(db, cid))
            assertNull("重试后失败草稿记录不应再存在", realDao.get(key))
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n61FailureAtDraftDeleteRollsBackQueueInsertSoRetryDoesNotDuplicate(): Unit = runBlocking {
        val cid = "c-wi-n61-tx"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val text = "N61入队后删除草稿失败原子性验证正文"
        val realDao = db.persistentDraftDao()
        PersistentDraftStore(realDao).save(key, text, emptyList(), null)
        val failOnce = AtomicBoolean(true)
        val dao = object : PersistentDraftDao by realDao {
            override suspend fun delete(conversationId: String) {
                if (conversationId == key && failOnce.compareAndSet(true, false)) {
                    throw IOException("simulated process/DB failure before failed-draft delete")
                }
                realDao.delete(conversationId)
            }
        }
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(dao))
        try {
            vm.retryFailedDraft(key)
            withTimeoutOrNull(4_000) { while (failOnce.get()) delay(20) }
            delay(600)
            assertNotNull("首次删除失败时失败草稿必须保留", realDao.get(key))
            vm.retryFailedDraft(key)
            withTimeout(6_000) { while (realDao.get(key) != null) delay(30) }
            delay(400)
            assertEquals("首次入队后清理失败不得残留半提交队列，重试后总快照数必须恰为 1", 1L, countSnapshots(db, cid, text))
            assertEquals("有效队列记录总数必须恰为 1", 1L, countQueueRows(db, cid))
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n62RestoreDraftWhileUserTypesMustSaveTargetBeforeDeletingSource(): Unit = runBlocking {
        val cid = "c-wi-n62-type"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val textA = "失败草稿A：帮我检查实验报告误差分析"
        val realDao = db.persistentDraftDao()
        PersistentDraftStore(realDao).save(key, textA, emptyList(), null)
        val deletedBeforeSafe = AtomicBoolean(false)
        var vmRef: ChatViewModel? = null
        val dao = object : PersistentDraftDao by realDao {
            override suspend fun delete(conversationId: String) {
                if (conversationId == key) {
                    // Check BEFORE deleting source: is A already durably persisted in composer draft row?
                    val persistedComposer = realDao.get(cid)?.text == textA
                    if (!persistedComposer) deletedBeforeSafe.set(true)
                    realDao.delete(conversationId)
                    // User types B right after DB clear (or leaves screen) — must never lose A
                    instrumentation.runOnMainSync { vmRef?.draft?.value = "B：等一下，我想先问另一个问题" }
                    return
                }
                realDao.delete(conversationId)
            }
        }
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(dao))
        vmRef = vm
        try {
            vm.restoreFailedDraft(key)
            delay(800)
            assertFalse("N62/T13: 未先把原草稿 A 可靠写入持久草稿/输入框就删除失败来源，构成直接丢失窗口", deletedBeforeSafe.get())
            assertTrue("A 至少仍存在于失败草稿或持久草稿中", realDao.get(key)?.text == textA || realDao.get(cid)?.text == textA)
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n62LeavingScreenCancellingVmDuringRestoreMustNotLoseOriginal(): Unit = runBlocking {
        val cid = "c-wi-n62-cancel"
        val (db, c) = setupEnv(cid)
        val key = "$cid#failed_enqueue"
        val textA = "失败草稿A：离开页面取消恢复也不能丢"
        val realDao = db.persistentDraftDao()
        PersistentDraftStore(realDao).save(key, textA, emptyList(), null)
        val deletedBeforeSafe = AtomicBoolean(false)
        var vmRef: ChatViewModel? = null
        val dao = object : PersistentDraftDao by realDao {
            override suspend fun delete(conversationId: String) {
                if (conversationId == key) {
                    val persistedComposer = realDao.get(cid)?.text == textA
                    if (!persistedComposer) deletedBeforeSafe.set(true)
                    realDao.delete(conversationId)
                    instrumentation.runOnMainSync { vmRef?.viewModelScope?.cancel() }
                    return
                }
                realDao.delete(conversationId)
            }
        }
        val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(dao))
        vmRef = vm
        try {
            vm.restoreFailedDraft(key)
            delay(500)
            assertFalse("N62/T14: 页面退出取消前必须先可靠保存目标草稿再删来源", deletedBeforeSafe.get())
            assertTrue("取消后 A 必须仍存在于失败记录或已持久化草稿之一", realDao.get(key)?.text == textA || realDao.get(cid)?.text == textA)
            Unit
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
