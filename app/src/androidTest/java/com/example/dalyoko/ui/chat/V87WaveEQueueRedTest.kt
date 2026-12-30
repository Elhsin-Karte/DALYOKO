package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.PersistentDraftStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveEQueueRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private suspend fun failedDraftRows(db: AppDatabase, cid: String): List<PersistentDraftEntity> =
        db.persistentDraftDao().getAll().filter {
            it.conversationId == "$cid#failed_enqueue" ||
                it.conversationId.startsWith("$cid#failed_enqueue:") ||
                it.conversationId == "new:$cid#failed_enqueue" ||
                it.conversationId.startsWith("new:$cid#failed_enqueue:")
        }

    private fun makeAtt(cid: String, tag: String, file: File): AttachmentEntity = AttachmentEntity(
        id = "att-$tag-$cid", conversationId = cid, messageId = "", fileId = "f-$tag-$cid",
        fileName = "附件-$tag.txt", mimeType = "text/plain", sizeBytes = file.length(),
        localPath = file.absolutePath, createdAt = 1L,
    )

    @Test
    fun n43TenConsecutiveEnqueueFailuresNeverOverwriteOrClearPriorFailedDrafts(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n43-ten"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N43十连败会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "起点", createdAt = 1L))
            val store = PersistentDraftStore(db.persistentDraftDao())
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_wE_queue BEFORE INSERT ON queued_sends BEGIN SELECT RAISE(ABORT, 'injected enqueue failure'); END",
                )
                try {
                    for (i in 1..10) {
                        val f = File(context.cacheDir, "n43-att-$i-${UUID.randomUUID().toString().take(4)}.txt").apply { writeText("CONTENT_$i") }
                        vm.draft.value = "第${i}条失败消息正文"
                        vm.staged.value = listOf(makeAtt(cid, "n43-$i", f))
                        vm.enqueueDraft()
                        if (i % 2 == 0) {
                            // Even iterations: user types new text while async failure handling runs (overwrite risk path)
                            vm.draft.value = "用户在途新输入-$i"
                        }
                        // Odd iterations: composer left untouched (blank after submit clear -> old code's clear-failed-key branch!)
                        delay(90)
                    }
                } finally {
                    db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_wE_queue")
                }

                withTimeoutOrNull(4_000) {
                    while (failedDraftRows(db, cid).size < 10) delay(40)
                }
                val rows = failedDraftRows(db, cid)
                assertEquals("连续 10 次入队失败必须保留 10 条独立失败草稿记录，不能互相覆盖或被清空", 10, rows.size)
                val texts = rows.map { it.text }.toSet()
                for (i in 1..10) {
                    assertTrue("第 $i 条失败正文必须仍在独立记录中（实际键/正文=${rows.map { it.text }}）", texts.contains("第${i}条失败消息正文"))
                }
                assertEquals("10 条记录的主键必须互不相同", 10, rows.map { it.conversationId }.toSet().size)
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_wE_queue")
                vm.viewModelScope.cancel()
            }
        } finally {
            kotlinx.coroutines.delay(150)
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n44DeleteConversationRemovesAllFailedDraftKeysAndUnreferencedFiles(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val db = newDb()
        val repo = HarnessRepository(db)
        val cid = "c-n44-del-$tag"
        val otherCid = "c-other-$tag"
        val failedOnlyFile = File(context.filesDir, "chat-files/n44-$tag/failed-only.bin").apply {
            parentFile?.mkdirs(); writeBytes("FAILED_DRAFT_ATTACHMENT".toByteArray())
        }
        val otherFile = File(context.filesDir, "chat-files/n44-$tag/other.bin").apply {
            parentFile?.mkdirs(); writeBytes("OTHER_CONV_DRAFT".toByteArray())
        }
        try {
            db.conversationDao().insert(ConversationEntity(cid, "待删会话", null, "deepseek-chat", 1L, 1L))
            db.conversationDao().insert(ConversationEntity(otherCid, "保留会话", null, "deepseek-chat", 1L, 1L))
            val store = PersistentDraftStore(db.persistentDraftDao())
            store.save(cid, "普通草稿", emptyList(), null)
            store.save("new:$cid", "new草稿", emptyList(), null)
            val keys = listOf(
                "$cid#failed_enqueue",
                "$cid#failed_enqueue:${UUID.randomUUID()}",
                "new:$cid#failed_enqueue",
                "new:$cid#failed_enqueue:${UUID.randomUUID()}",
            )
            for (k in keys) {
                store.save(k, "敏感成绩单失败草稿正文", listOf(makeAtt(cid, "f1", failedOnlyFile)), null)
            }
            store.save(otherCid, "别会话草稿", listOf(makeAtt(otherCid, "o1", otherFile)), null)

            repo.deleteConversation(cid)
            delay(300)

            val remainingKeys = db.persistentDraftDao().getAll().map { it.conversationId }
            val leftovers = remainingKeys.filter { it.contains(cid) }
            assertTrue("删除会话后所有普通草稿与 #failed_enqueue 失败草稿键都不得残留（残留=$leftovers）", leftovers.isEmpty())
            assertFalse("仅被已删除会话失败草稿引用的附件文件也应被清理", failedOnlyFile.exists())
            assertTrue("别会话的正常草稿不能误删", remainingKeys.contains(otherCid))
            assertTrue("别会话的草稿附件不能误删", otherFile.exists())
            Unit
        } finally {
            failedOnlyFile.delete()
            otherFile.delete()
            failedOnlyFile.parentFile?.delete()
            db.close()
        }
        Unit
    }

    private class GateDraftDao(
        private val real: PersistentDraftDao,
        private val watchKey: String,
        val started: CompletableDeferred<Unit>,
        val release: CompletableDeferred<Unit>,
        val returned: CompletableDeferred<Unit>,
    ) : PersistentDraftDao by real {
        override suspend fun get(conversationId: String): PersistentDraftEntity? {
            if (conversationId == watchKey) {
                started.complete(Unit)
                release.await()
            }
            val r = real.get(conversationId)
            if (conversationId == watchKey) returned.complete(Unit)
            return r
        }
    }

    @Test
    fun n45aOldDraftAttachmentNeverMergesIntoUserNewlyTypedText(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n45-real"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N45真实会话", "m0", "deepseek-chat", 1L, 1L))
            val oldFile = File(context.cacheDir, "report-n45-${UUID.randomUUID()}.pdf").apply { writeBytes("REPORT".toByteArray()) }
            val oldAtt = makeAtt(cid, "r1", oldFile)
            db.persistentDraftDao().upsert(
                PersistentDraftEntity(cid, "帮我处理这份报告", PersistentDraftStore.serializeStaged(listOf(oldAtt)), "m0", 1L),
            )
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(GateDraftDao(db.persistentDraftDao(), cid, started, release, returned)))
            try {
                withTimeoutOrNull(5_000) { started.await() }
                assertTrue(started.isCompleted)
                withContext(Dispatchers.Main) { vm.draft.value = "帮我解释一下 BFS" }
                release.complete(Unit)
                withTimeoutOrNull(5_000) { returned.await() }
                delay(400)
                assertEquals("用户加载期间输入的新正文不能被旧草稿覆盖", "帮我解释一下 BFS", vm.draft.value)
                assertTrue("旧草稿附件绝不能混入用户新输入的正文（N45）", vm.staged.value.isEmpty())
            } finally {
                release.complete(Unit)
                vm.viewModelScope.cancel()
                oldFile.delete()
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n45bUserTypedThenDeletedDuringLoadStillCountsAsEdit(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n45-del"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N45删空会话", "m0", "deepseek-chat", 1L, 1L))
            val oldFile = File(context.cacheDir, "del-report-${UUID.randomUUID()}.pdf").apply { writeBytes("R".toByteArray()) }
            val oldAtt = makeAtt(cid, "d1", oldFile)
            db.persistentDraftDao().upsert(
                PersistentDraftEntity(cid, "旧草稿正文不应回填", PersistentDraftStore.serializeStaged(listOf(oldAtt)), "m0", 1L),
            )
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(GateDraftDao(db.persistentDraftDao(), cid, started, release, returned)))
            try {
                withTimeoutOrNull(5_000) { started.await() }
                assertTrue(started.isCompleted)
                withContext(Dispatchers.Main) {
                    vm.draft.value = "用户先打了一段字"
                    vm.draft.value = ""
                }
                release.complete(Unit)
                withTimeoutOrNull(5_000) { returned.await() }
                delay(400)
                assertEquals("用户输入后又删空仍属明确编辑行为，旧正文不应自动填回覆盖用户意图", "", vm.draft.value)
                assertTrue(vm.staged.value.isEmpty())
            } finally {
                release.complete(Unit)
                vm.viewModelScope.cancel()
                oldFile.delete()
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n49CancellationWhileWaitingForEnqueueMutexKeepsBothDraftsRecoverable(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n49-lockwait"
        val attFileA = File(context.cacheDir, "lock-a-${UUID.randomUUID()}.txt").apply { writeText("A-ATT") }
        val mutexField = ChatViewModel::class.java.getDeclaredField("enqueueMutex").apply { isAccessible = true }
        var locked = false
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N49会话", null, "deepseek-chat", 1L, 1L))
            val vm = ChatViewModel(c, cid, fresh = false)
            try {
                val mutex = mutexField.get(vm) as Mutex
                mutex.lock()
                locked = true
                vm.draft.value = "锁外等待消息A"
                vm.staged.value = listOf(makeAtt(cid, "n49a", attFileA))
                vm.enqueueDraft()
                vm.draft.value = "锁外等待消息B"
                vm.staged.value = emptyList()
                vm.enqueueDraft()
                delay(250)
                // Cancel ViewModel scope while BOTH coroutines are still suspended at enqueueMutex.withLock entry
                vm.viewModelScope.cancel()
                mutex.unlock()
                locked = false
                delay(600)

                withTimeoutOrNull(4_000) {
                    val rows = failedDraftRows(db, cid).map { it.text }.toSet()
                    while (!(rows.contains("锁外等待消息A") || vm.draft.value == "锁外等待消息A") ||
                        !(rows.contains("锁外等待消息B") || vm.draft.value == "锁外等待消息B")) {
                        kotlinx.coroutines.delay(40)
                    }
                }
                val failedTexts = failedDraftRows(db, cid).map { it.text }.toSet()
                val allRecoverable = failedTexts + listOfNotNull(vm.draft.value.takeIf { it.isNotBlank() })
                assertTrue("等待互斥锁期间取消后消息 A 必须可恢复（实际 draft='${vm.draft.value}' failed=$failedTexts err='${vm.localError.value}'）", allRecoverable.contains("锁外等待消息A"))
                assertTrue("等待互斥锁期间取消后消息 B 也必须可恢复（不能与 A 合并丢失，实际 failed=$failedTexts）", allRecoverable.contains("锁外等待消息B"))
            } finally {
                if (locked) runCatching { mutexField.get(vm).let { (it as Mutex).unlock() } }
                vm.viewModelScope.cancel()
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
