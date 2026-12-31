package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.ui.chat.ChatViewModel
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
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveSQueueRedTest {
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

    private val cleanupVms = mutableListOf<ChatViewModel>()
    private val cleanupFiles = mutableListOf<File>()
    private val cleanupProfiles = mutableListOf<String>()

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        afterAdmitForExecutionBeforeCommitHookForTest = null
        cleanupVms.forEach { vm -> runCatching { withTimeoutOrNull(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } } }
        cleanupVms.clear()
        runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { withTimeoutOrNull(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        cleanupFiles.forEach { runCatching { it.delete() } }
        cleanupFiles.clear()
        cleanupProfiles.forEach { pid -> runCatching { c.apiKeyStore.clear(pid) }; runCatching { c.deleteProfile(pid) } }
        cleanupProfiles.clear()
        runCatching { g.restore() }
        runCatching { db.close() }
    }

    private fun countingModel(counter: AtomicInteger): ModelProvider = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
            counter.incrementAndGet()
            return ModelResponse(content = "ok")
        }
    }

    private suspend fun enableDemoChat(c: AppContainer) {
        c.settingsStore.setDemoMode(true)
        c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
        withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
    }

    @Test
    fun t64_cancelAfterAdmitForExecutionBeforeCommitCommitsZeroRowsAndRequests(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val hookCalls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cid = "c-r9s-t64"
        try {
            enableDemoChat(c)
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "队列消息N88", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val drainer = ChatQueueDrainer(c, scope)
            afterAdmitForExecutionBeforeCommitHookForTest = {
                afterAdmitForExecutionBeforeCommitHookForTest = null
                hookCalls.incrementAndGet()
                entered.complete(Unit)
                release.await()
            }
            drainer.drain(cid, coord)
            withTimeoutOrNull(5_000) { entered.await() }
            assertTrue("admitForExecution 后 commit 前钩子必须命中", entered.isCompleted && hookCalls.get() == 1)
            assertTrue("暂停点快照应为 ADMITTED", db.sendSnapshotDao().get(snap.id)?.status == SendSnapshotStatuses.ADMITTED)

            c.sendSnapshotManager.removeFromQueue(snap.id)
            assertTrue("取消后状态应立即为 CANCELLED", db.sendSnapshotDao().get(snap.id)?.status == SendSnapshotStatuses.CANCELLED)
            release.complete(Unit)
            withTimeoutOrNull(8_000) { while (coord.busy(cid)) delay(40) }
            delay(600)

            val userRows = db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER && it.content == "队列消息N88" }
            assertEquals("已取消队列项不得写入用户消息", 0, userRows)
            val runRows = db.query("SELECT COUNT(*) FROM agent_runs WHERE conversationId = ?", arrayOf(cid)).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
            assertEquals("已取消队列项不得新增 agent_runs 记录", 0, runRows)
            assertEquals("已取消队列项模型请求必须为 0", 0, modelCalls.get())
            assertTrue("快照必须保持 CANCELLED，不得被标 CONSUMED 或 PAUSED", db.sendSnapshotDao().get(snap.id)?.status == SendSnapshotStatuses.CANCELLED)
            assertNull("已删除队列行不得重新出现", db.queuedSendDao().getBySnapshot(snap.id))
        } finally {
            release.complete(Unit)
            afterAdmitForExecutionBeforeCommitHookForTest = null
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t65_secondSameSizeAttachmentChangeBetweenDialogAndConfirmMustReReview(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val cid = "c-r9s-t65"
        val f = File(File(context.cacheDir, "drafts"), "r9s-t65-${UUID.randomUUID().toString().take(6)}-report.txt")
        try {
            enableDemoChat(c)
            f.parentFile?.mkdirs()
            f.writeText("AAA", Charsets.UTF_8)
            cleanupFiles.add(f)
            val att = AttachmentEntity(
                id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "f-${f.name}",
                fileName = "report.txt", mimeType = "text/plain", sizeBytes = 3L, localPath = f.absolutePath,
                isImage = false, createdAt = System.currentTimeMillis(),
            )
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "附件二次修改队列消息", listOf(att), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val drainer = c.chatQueueDrainer
            drainer.cancelManualSnapshotDiff()
            f.writeText("BBB", Charsets.UTF_8)
            val firstStarted = drainer.sendSnapshotNow(snap.id, coord)
            val review1 = drainer.pendingManualDiffReview.value
            assertFalse("BBB 修改应触发手动差异确认而非直接发送", firstStarted)
            assertTrue("第一次修改应弹出差异确认框", review1 != null)

            f.writeText("CCC", Charsets.UTF_8)
            val confirmed = drainer.confirmManualSnapshotDiffAndSend(coord)
            withTimeoutOrNull(2_500) { while (modelCalls.get() == 0) delay(40) }
            delay(300)
            assertTrue("BBB 确认框弹出后文件又改为 CCC，不得直接确认发送", !confirmed)
            assertEquals("二次内容变化时模型调用必须为 0", 0, modelCalls.get())
            val review2 = drainer.pendingManualDiffReview.value
            assertTrue("CCC 与 BBB 不同必须生成新的确认框，不能为 null", review2 != null)
            assertTrue("新确认框必须生成新 reviewId", review2!!.reviewId != review1!!.reviewId)
            val sent = db.messageDao().getByConversation(cid).count { it.content == "附件二次修改队列消息" }
            assertEquals("二次变化后不得写入用户消息", 0, sent)
        } finally {
            c.chatQueueDrainer.cancelManualSnapshotDiff()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t66_manualSendWithPreviousRunMustShowBranchDiffAndPreserveChosenBranchHistory(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val requests = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val cid = "c-r9s-t66"
        try {
            enableDemoChat(c)
            val now = System.currentTimeMillis()
            val mA1 = MessageEntity("ma1-$cid", cid, null, MessageRoles.USER, "分支A设计问题", createdAt = now - 3000)
            val mA2 = MessageEntity("ma2-$cid", cid, mA1.id, MessageRoles.ASSISTANT, "分支A方案细节", runId = "runA-$cid", status = "COMPLETED", createdAt = now - 2000)
            val mB1 = MessageEntity("mb1-$cid", cid, null, MessageRoles.USER, "分支B完全不同话题", createdAt = now - 1500)
            val mB2 = MessageEntity("mb2-$cid", cid, mB1.id, MessageRoles.ASSISTANT, "分支B回答", status = "COMPLETED", createdAt = now - 1000)
            db.conversationDao().insert(ConversationEntity(id = cid, title = "分支测试", currentLeafId = mA2.id, modelId = "deepseek-flash", createdAt = now - 4000, updatedAt = now - 1000))
            db.messageDao().insert(mA1)
            db.messageDao().insert(mA2)
            db.messageDao().insert(mB1)
            db.messageDao().insert(mB2)
            val runA = "runA-$cid"
            db.agentRunDao().insert(AgentRunEntity(id = runA, conversationId = cid, userMessageId = mA1.id, status = RunStatuses.COMPLETED, modelId = "deepseek-flash", startedAt = now - 3000, finishedAt = now - 2000))

            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "继续按照上面的方案修改", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", runA, mA2.id,
            )
            db.conversationDao().updateLeaf(cid, mB2.id, now + 500)
            assertTrue("前置条件：浏览叶已切到分支 B", db.conversationDao().get(cid)?.currentLeafId == mB2.id)

            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    requests.add(request.messages.map { it.content })
                    return ModelResponse(content = "ok")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val drainer = c.chatQueueDrainer
            drainer.cancelManualSnapshotDiff()
            val startedWithoutPrompt = drainer.sendSnapshotNow(snap.id, coord)
            delay(800)
            val review = drainer.pendingManualDiffReview.value
            assertTrue(
                "previousRunId 队列跨分支手动发送必须先提示原分支 A 与当前分支 B 差异（review=$review, started=$startedWithoutPrompt）",
                review != null && review.diffs.any { it.field == "branch" },
            )
            assertEquals("提示分支差异前模型调用必须为 0", 0, requests.size)

            val confirmed = drainer.confirmManualSnapshotDiffAndSend(coord)
            assertTrue("确认在原分支继续后应能启动发送", confirmed)
            withTimeoutOrNull(12_000) { while (requests.isEmpty() || coord.busy(cid)) delay(40) }
            delay(400)
            val lastReq = requests.lastOrNull().orEmpty()
            assertTrue("最终模型请求历史必须包含原分支 A 内容，实际=$lastReq", lastReq.any { it.contains("分支A设计问题") })
            assertTrue("最终模型请求历史不得混入当前分支 B 内容，实际=$lastReq", lastReq.none { it.contains("分支B完全不同话题") })
        } finally {
            c.chatQueueDrainer.cancelManualSnapshotDiff()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t77_manualDiffReviewMustBeScopedToConversationAndNotConfirmedFromOtherVm(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r9st77$suffix"
        val cidA = "c-r9s-t77-a"
        val cidB = "c-r9s-t77-b"
        try {
            enableDemoChat(c)
            val urlA = "https://a-$suffix.invalid/"
            val urlB = "https://b-$suffix.invalid/"
            val prof = ProviderProfile(id = profId, type = ProviderType.OPENAI_COMPAT, label = "接缝测试商", baseUrl = urlA, defaultModel = "model-cf")
            c.saveProfile(prof)
            cleanupProfiles.add(profId)
            c.selectProfile(profId)
            withTimeoutOrNull(5_000) { while (c.activeProfile.value.id != profId) delay(20) }

            val snapA = c.sendSnapshotManager.createQueuedSnapshot(
                cidA, "会话A排队消息", emptyList(), "model-cf", "auto", AgentPermissionMode.CHAT, profId, null, null,
            )
            val snapB = c.sendSnapshotManager.createQueuedSnapshot(
                cidB, "会话B排队消息", emptyList(), "model-cf", "auto", AgentPermissionMode.CHAT, profId, null, null,
            )
            c.saveProfile(prof.copy(baseUrl = urlB))
            withTimeoutOrNull(5_000) { while (c.profileForIdOrNull(profId)?.baseUrl != urlB) delay(20) }

            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val vmA = ChatViewModel(c, cidA, fresh = true, coordinatorOverride = coord)
            val vmB = ChatViewModel(c, cidB, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(vmA)
            cleanupVms.add(vmB)

            assertFalse(c.chatQueueDrainer.sendSnapshotNow(snapA.id, coord))
            withTimeoutOrNull(4_000) { while (vmA.manualSnapshotDiffReview.value == null) delay(20) }
            assertTrue("vmA 应看到本会话的差异确认框", vmA.manualSnapshotDiffReview.value?.snapshotId == snapA.id)
            assertTrue("vmB 不应看到属于会话 A 的手动差异确认框，实际=${vmB.manualSnapshotDiffReview.value?.draftPreview}", vmB.manualSnapshotDiffReview.value == null)

            assertFalse(c.chatQueueDrainer.sendSnapshotNow(snapB.id, coord))
            withTimeoutOrNull(4_000) { while (vmB.manualSnapshotDiffReview.value?.snapshotId != snapB.id) delay(20) }
            vmA.confirmManualSnapshotDiffSend()
            delay(2_000)
            assertEquals("会话 A 的确认调用不得消费并发送会话 B 的确认对象（模型调用应为 0）", 0, modelCalls.get())
            assertTrue("会话 B 的队列项不得因会话 A 的旧确认被移除", db.queuedSendDao().getBySnapshot(snapB.id) != null)
        } finally {
            c.chatQueueDrainer.cancelManualSnapshotDiff()
            cleanup(c, scope, g, db)
        }
    }
}
