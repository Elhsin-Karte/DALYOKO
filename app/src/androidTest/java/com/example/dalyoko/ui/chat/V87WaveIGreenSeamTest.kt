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
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.PersistentDraftDao
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.PersistentDraftStore
import com.example.dalyoko.harness.SendSnapshotStatuses
import com.example.dalyoko.harness.decodeAttachmentStamps
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveIGreenSeamTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    @Test
    fun n61TwoSeparateViewModelsConcurrentRetrySameDraftCreatesOnlyOneSnapshot(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wi-seam-crossvm"
        val key = "$cid#failed_enqueue"
        val text = "跨实例并发重试只能入队一次_992"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "跨VM幂等", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "起点", createdAt = 1L))
            val realDao = db.persistentDraftDao()
            PersistentDraftStore(realDao).save(key, text, emptyList(), null)
            val gate = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val wrapDao = object : PersistentDraftDao by realDao {
                override suspend fun get(conversationId: String): PersistentDraftEntity? {
                    val row = realDao.get(conversationId)
                    if (conversationId == key && row != null) {
                        if (calls.incrementAndGet() >= 2) gate.complete(Unit)
                        withTimeoutOrNull(500) { gate.await() }
                    }
                    return row
                }
            }
            val vm1 = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(wrapDao))
            val vm2 = ChatViewModel(c, cid, fresh = false, draftStoreOverride = PersistentDraftStore(wrapDao))
            try {
                vm1.retryFailedDraft(key)
                delay(10)
                vm2.retryFailedDraft(key)
                withTimeout(10_000) { while (realDao.get(key) != null) delay(30) }
                delay(800)
                val snapCnt = db.openHelper.writableDatabase.query(
                    "SELECT COUNT(*) FROM send_snapshots WHERE conversationId = ? AND draftText = ?", arrayOf(cid, text),
                ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
                val qCnt = db.openHelper.writableDatabase.query(
                    "SELECT COUNT(*) FROM queued_sends WHERE conversationId = ?", arrayOf(cid),
                ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
                assertEquals("不同 ViewModel 实例（各自独立内存锁）并发重试也必须在 DB 事务层幂等：快照数 == 1", 1L, snapCnt)
                assertEquals("队列行数 == 1", 1L, qCnt)
                assertNull(realDao.get(key))
                Unit
            } finally {
                runCatching { vm1.viewModelScope.cancel() }
                runCatching { vm2.viewModelScope.cancel() }
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n60RetryEnvChangeDuringCopyPausesWithoutEnqueueingOrLosingDraft(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wi-seam-envchg"
        val key = "$cid#failed_enqueue"
        val f = File(context.cacheDir, "wi-env-${UUID.randomUUID().toString().take(8)}.txt").apply { writeText("X".repeat(64 * 1024)) }
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "环境切换会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            val att = AttachmentEntity("ae", cid, "", "fe", f.name, "text/plain", f.length(), f.absolutePath, createdAt = 1L)
            val store = PersistentDraftStore(db.persistentDraftDao())
            store.save(key, "环境切换时不得用错环境发送", listOf(att), null)
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                val origMode = c.settingsStore.permissionMode.first()
                afterRetryCopyHookForTest = {
                    c.settingsStore.setPermissionMode(if (origMode == AgentPermissionMode.CHAT) AgentPermissionMode.ASK else AgentPermissionMode.CHAT)
                }
                vm.retryFailedDraft(key)
                withTimeout(8_000) { while (vm.localError.value == null) delay(30) }
                delay(200)
                assertTrue("环境变化时应提示已暂停未入队，实际 ${vm.localError.value}", vm.localError.value.orEmpty().contains("环境") && vm.localError.value.orEmpty().contains("暂停"))
                assertNotNull("环境变化时失败草稿必须完整保留", store.load(key))
                val snapCnt = db.openHelper.writableDatabase.query(
                    "SELECT COUNT(*) FROM send_snapshots WHERE conversationId = ? AND draftText = ?",
                    arrayOf(cid, "环境切换时不得用错环境发送"),
                ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
                assertEquals(0L, snapCnt)
                Unit
            } finally {
                afterRetryCopyHookForTest = null
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
            f.delete()
        }
        Unit
    }

    @Test
    fun n60ExplicitConfirmPartialRetryCreatesPausedSnapshotWithOnlyReadableCopies(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wi-seam-partial-ok"
        val key = "$cid#failed_enqueue"
        val fa = File(context.cacheDir, "wi-pa-${UUID.randomUUID().toString().take(8)}.txt").apply { writeText("READABLE_A_BYTES") }
        val fb = File(context.cacheDir, "wi-pb-${UUID.randomUUID().toString().take(8)}.txt").apply { writeText("MISSING_B_BYTES") }
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "明确确认部分附件", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            val aa = AttachmentEntity("apa", cid, "", "fpa", fa.name, "text/plain", fa.length(), fa.absolutePath, createdAt = 1L)
            val ab = AttachmentEntity("apb", cid, "", "fpb", fb.name, "text/plain", fb.length(), fb.absolutePath, createdAt = 1L)
            val store = PersistentDraftStore(db.persistentDraftDao())
            store.save(key, "用户明确确认仅发送剩余可读附件", listOf(aa, ab), null)
            fb.delete()
            val vm = ChatViewModel(c, cid, fresh = false, draftStoreOverride = store)
            try {
                vm.retryFailedDraftAllowMissing(key)
                withTimeout(6_000) { while (store.load(key) != null) delay(30) }
                delay(200)
                val sid = db.openHelper.writableDatabase.query(
                    "SELECT id FROM send_snapshots WHERE conversationId = ? AND draftText = ? ORDER BY createdAt DESC LIMIT 1",
                    arrayOf(cid, "用户明确确认仅发送剩余可读附件"),
                ).use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
                assertNotNull(sid)
                val row = db.sendSnapshotDao().get(sid!!)
                assertNotNull(row)
                assertEquals("明确确认部分附件后也必须 PAUSED 待用户手动确认，绝不自动发送", SendSnapshotStatuses.PAUSED, row!!.status)
                assertNotNull(row.pauseReason)
                val stamps = decodeAttachmentStamps(row.attachmentManifestJson)
                assertEquals(1, stamps.size)
                val p = stamps[0].localPath!!
                assertTrue("剩余附件副本已落队列暂存目录且可读", File(p).isFile && File(p).readText() == "READABLE_A_BYTES")
                Unit
            } finally {
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
            fa.delete()
            fb.delete()
        }
        Unit
    }
}
