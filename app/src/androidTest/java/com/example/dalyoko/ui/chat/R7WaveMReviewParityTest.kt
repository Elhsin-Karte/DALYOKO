package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveMReviewParityTest {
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

    @Test
    fun n78bConfirm_nonDemoInterruptHighRiskReviewConfirmStopsOriginalAndSends(): Unit = runBlocking {
        runScenario("cb") { viewModel, _, db, tc, cid ->
            withTimeoutOrNull(5_000) { while (viewModel.pendingReview.value == null) delay(30) }
            val review = viewModel.pendingReview.value
            assertNotNull("非演示环境带附件打断发送应弹出与普通 prepare 一致的高风险复核", review)
            assertTrue("复核理由必须包含附件项：${review?.reasons}", review!!.reasons.any { it.contains("附件") })
            assertTrue("用户确认复核之前原任务不得被停止", tc.busy(cid))

            viewModel.confirmPendingReview()
            withTimeoutOrNull(15_000) {
                while (db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER && it.content == "带附件打断复核正文" } || tc.busy(cid)) delay(60)
            }
            val userRows = db.messageDao().getByConversation(cid).filter { it.role == MessageRoles.USER }
            assertEquals(listOf("非演示纯文本原任务", "带附件打断复核正文"), userRows.map { it.content })
            val newUser = userRows.last()
            val savedAtts = db.attachmentDao().getByConversation(cid).filter { it.messageId == newUser.id }
            assertTrue("确认打断发送后附件必须落库", savedAtts.any { it.fileName == "parity-att.png" })
            assertEquals("确认发送完成后输入框草稿应清空", "", viewModel.draft.value)
            assertTrue(viewModel.staged.value.isEmpty())
            assertNull("发送成功不应残留 localError：${viewModel.localError.value}", viewModel.localError.value)
        }
    }

    @Test
    fun n78cCancel_nonDemoInterruptHighRiskReviewCancelKeepsOriginalRunning(): Unit = runBlocking {
        runScenario("cx") { viewModel, _, db, tc, cid ->
            withTimeoutOrNull(5_000) { while (viewModel.pendingReview.value == null) delay(30) }
            val review = viewModel.pendingReview.value
            assertNotNull("非演示环境带附件打断发送应弹出高风险复核", review)
            assertTrue(tc.busy(cid))

            viewModel.cancelPendingReview()
            withTimeoutOrNull(5_000) {
                while (db.sendSnapshotDao().get(review!!.snapshotId) != null) delay(40)
            }
            assertNull("取消复核后临时发送快照应清理", db.sendSnapshotDao().get(review!!.snapshotId))
            assertTrue("取消复核后原任务必须仍在运行", tc.busy(cid))
            assertEquals("取消复核后草稿正文应保留", "带附件打断复核正文", viewModel.draft.value)
            assertEquals(listOf("parity-att.png"), viewModel.staged.value.map { it.fileName })
        }
    }

    private suspend fun runScenario(
        tag: String,
        body: suspend (ChatViewModel, AppContainer, AppDatabase, TaskCoordinator, String) -> Unit,
    ) {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val modelCalls = AtomicInteger(0)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r7rp$tag$suffix"
        val fakeKey = "sk-synthetic-rp-$suffix"
        val cid = "c-rp-$tag"
        var vm: ChatViewModel? = null
        var attFile: File? = null
        try {
            c.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            val prof = ProviderProfile(id = profId, type = ProviderType.OPENAI_COMPAT, label = "回环兼容图片商", baseUrl = "https://rp-$suffix.invalid/v1/", defaultModel = "model-rp")
            c.saveProfile(prof)
            c.apiKeyStore.save(fakeKey, profId)
            withTimeout(5_000) { while (c.profileForIdOrNull(profId) == null) delay(20) }
            c.selectProfile(profId)
            withTimeout(5_000) { while (c.activeProfile.value.id != profId) delay(20) }

            val slow = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls.incrementAndGet()
                    if (request.messages.none { it.content.contains("带附件打断复核正文") }) {
                        gate.await()
                        return ModelResponse(content = "原任务回复")
                    }
                    return ModelResponse(content = "打断复核后回复")
                }
            }
            val tc = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slow },
                loadKey = { fakeKey }, loadKeyForProfile = { fakeKey }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = tc)
            vm = viewModel
            withContext(Dispatchers.Main) { viewModel.draft.value = "非演示纯文本原任务" }
            viewModel.prepare()
            withTimeout(8_000) { while (modelCalls.get() == 0 || !tc.busy(cid)) delay(30) }

            val f = File(File(context.cacheDir, "drafts"), "rp-att-${UUID.randomUUID().toString().take(6)}.png")
            f.parentFile?.mkdirs()
            val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
            java.io.ByteArrayOutputStream().use { bos ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
                f.writeBytes(bos.toByteArray())
            }
            bmp.recycle()
            attFile = f
            val att = AttachmentEntity(
                id = "att-rp-$suffix", conversationId = cid, messageId = "", fileId = "local-rp",
                fileName = "parity-att.png", mimeType = "image/png", sizeBytes = f.length(), localPath = f.absolutePath,
                isImage = true, createdAt = System.currentTimeMillis(),
            )
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "带附件打断复核正文"
                viewModel.staged.value = listOf(att)
            }
            viewModel.interruptAndSendDraft()

            body(viewModel, c, db, tc, cid)
        } finally {
            gate.complete(Unit)
            runCatching { withTimeout(5_000) { vm?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin() } }
            scope.coroutineContext[Job]?.cancelAndJoin()
            runCatching { c.appScope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { attFile?.delete() }
            runCatching { c.apiKeyStore.clear(profId) }
            runCatching { c.deleteProfile(profId) }
            g.restore()
            db.close()
        }
    }
}
