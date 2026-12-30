package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.PersistentDraftStore
import com.example.dalyoko.harness.decodeAttachmentStamps
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveEGreenSeamTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    @Test
    fun n50CancellationAfterQueueCommitKeepsCommittedFilesAndSkipsDuplicateRestore(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n50-commit-cancel"
        val src = File(context.cacheDir, "n50-src-${UUID.randomUUID()}.txt").apply { writeText("N50 attachment bytes") }
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N50会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            val att = AttachmentEntity("att-n50", cid, "m0", "fn50", "n50.txt", "text/plain", src.length(), src.absolutePath, createdAt = 1L)
            val vm = ChatViewModel(c, cid, fresh = false)
            c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = {
                // Simulate caller cancellation landing right after snapshot+queue transaction committed
                vm.viewModelScope.cancel()
            }
            try {
                vm.draft.value = "事务提交后取消附件也不能删"
                vm.staged.value = listOf(att)
                vm.enqueueDraft()
                var manifestJson: String? = null
                withTimeout(5_000) {
                    while (manifestJson == null) {
                        manifestJson = db.openHelper.writableDatabase.query(
                            "SELECT attachmentManifestJson FROM send_snapshots WHERE conversationId = ? AND draftText LIKE ? LIMIT 1",
                            arrayOf(cid, "%事务提交后取消%"),
                        ).use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
                        if (manifestJson == null) delay(30)
                    }
                }
                // Allow handleFailedEnqueueOutcome async check to complete (if buggy it would delete dirId)
                delay(800)
                val stamps = decodeAttachmentStamps(manifestJson!!)
                assertEquals(1, stamps.size)
                val committedFile = File(stamps[0].localPath!!)
                assertTrue("已提交到队列的快照附件文件绝不能被取消清理删除：$committedFile", committedFile.isFile)
                val failedDupCount = PersistentDraftStore(db.persistentDraftDao()).let { s ->
                    db.persistentDraftDao().getAll().count { it.conversationId.contains("#failed_enqueue") && it.text.contains("事务提交后取消") }
                }
                assertEquals("已安全入队的消息不应又作为失败草稿重复保存", 0, failedDupCount)
            } finally {
                c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = null
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n42PerItemRestoreRetryDeleteAndOverwriteProtection(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n42-actions"
        val realFile = File(context.cacheDir, "retry-att-${UUID.randomUUID()}.txt").apply { writeText("RETRY_BYTES") }
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "动作会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            val att = AttachmentEntity("att-r", cid, "m0", "fr", "r.txt", "text/plain", realFile.length(), realFile.absolutePath, createdAt = 1L)
            val store = PersistentDraftStore(db.persistentDraftDao())
            val key = "$cid#failed_enqueue"
            store.save(key, "失败草稿正文R", listOf(att), null)

            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                vm.refreshFailedDrafts()
                withTimeout(3_000) { while (vm.failedDrafts.value.isEmpty()) delay(30) }
                assertEquals(1, vm.failedDrafts.value.size)

                // 1. Restore must not overwrite non-empty composer
                withContext(Dispatchers.Main) { vm.draft.value = "当前输入框新内容" }
                vm.restoreFailedDraft(key)
                delay(300)
                assertEquals("输入框非空时恢复不得直接覆盖新内容", "当前输入框新内容", vm.draft.value)
                assertNotNull("未覆盖恢复时失败记录必须保留", store.load(key))

                // 2. Retry while queue insert fails -> failed record kept
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_wE_retry BEFORE INSERT ON queued_sends BEGIN SELECT RAISE(ABORT, 'retry fail'); END",
                )
                try {
                    vm.retryFailedDraft(key)
                    withTimeoutOrNull(4_000) {
                        while (vm.localError.value?.contains("重试入队失败") != true) delay(30)
                    }
                    assertNotNull("重试入队失败时失败草稿必须完整保留（不能丢两次）", store.load(key))
                } finally {
                    db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_wE_retry")
                }

                // 3. Retry after clearing composer -> succeeds and removes failed record
                withContext(Dispatchers.Main) { vm.draft.value = ""; vm.staged.value = emptyList() }
                vm.retryFailedDraft(key)
                withTimeout(5_000) { while (store.load(key) != null) delay(40) }
                val qCount = db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM queued_sends WHERE conversationId = ?", arrayOf(cid)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
                assertTrue("重试入队成功后必须确有队列记录", qCount >= 1L)

                // 4. Multiple items + delete one + restore one
                val k1 = "$cid#failed_enqueue"
                val k2 = "$cid#failed_enqueue:${UUID.randomUUID()}"
                store.save(k1, "草稿一", emptyList(), null)
                store.save(k2, "草稿二", emptyList(), null)
                vm.refreshFailedDrafts()
                withTimeout(3_000) { while (vm.failedDrafts.value.size < 2) delay(30) }
                vm.deleteFailedDraft(k2)
                withTimeout(3_000) { while (store.load(k2) != null) delay(30) }
                assertNotNull(store.load(k1))

                withContext(Dispatchers.Main) { vm.draft.value = ""; vm.staged.value = emptyList() }
                vm.restoreFailedDraft(k1)
                withTimeout(3_000) { while (vm.draft.value != "草稿一") delay(30) }
                assertNull("手动恢复成功后对应失败键应消费清除", store.load(k1))
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
            realFile.delete()
        }
        Unit
    }

    @Test
    fun n44LateAsyncFailedSaveAfterConversationDeleteCannotResurrect(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n44-race"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "竞态删除会话", "m0", "deepseek-chat", 1L, 1L))
            val vm = ChatViewModel(c, cid, fresh = false)
            // Block enqueue to fail after delete; first delete conversation from repository (VM.deleted flag not set -> tests DB tombstone guard)
            HarnessRepository(db).deleteConversation(cid)
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_n44_q BEFORE INSERT ON queued_sends BEGIN SELECT RAISE(ABORT, 'late fail'); END",
            )
            try {
                withContext(Dispatchers.Main) { vm.draft.value = "删除会话后异步才失败的草稿绝不能复活"; vm.staged.value = emptyList() }
                vm.enqueueDraft()
                delay(800)
                val rows = db.persistentDraftDao().getAll().filter { it.conversationId.contains(cid) }
                assertTrue("会话删除完成后迟到的异步失败保存绝不能把草稿写回数据库（残留=$rows）", rows.isEmpty())
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_n44_q")
                vm.viewModelScope.cancel()
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
