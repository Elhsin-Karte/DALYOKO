package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import com.example.dalyoko.ui.chat.afterEnqueueCopyBeforeRecheckHookForTest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7EnqueueBranchRaceRedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private suspend fun readSnap(db: AppDatabase, cid: String, text: String): Pair<String, String?>? =
        withContext(Dispatchers.IO) {
            db.query(
                "SELECT status, pauseReason FROM send_snapshots WHERE conversationId = ? AND draftText = ?",
                arrayOf(cid, text),
            ).use { c ->
                if (c.moveToFirst()) (c.getString(0) ?: "") to (if (c.isNull(1)) null else c.getString(1)) else null
            }
        }

    @Test
    fun enqueueWhileRunningRunCommitsCompletionLeafMustNotPauseNewQueueItem() = runBlocking {
        val dbName = "r7-enq-race-1-" + UUID.randomUUID().toString().take(8) + ".db"
        val db = AppDatabase.build(context, dbName)
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        val gateA = CompletableDeferred<Unit>()
        val modelUserOrder = CopyOnWriteArrayList<String>()
        val callNo = AtomicInteger(0)
        val hookEntered = CompletableDeferred<Unit>()
        val releaseBHook = CompletableDeferred<Unit>()
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            db.conversationDao().insert(ConversationEntity(cid, "分支推进竞态", null, "deepseek-chat", 1L, 1L))

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        val q = request.messages.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
                        modelUserOrder.add(q)
                        if (callNo.incrementAndGet() == 1) gateA.await()
                        return ModelResponse("答案：$q")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            withTimeout(5_000) { while (model.permissionMode.value != AgentPermissionMode.CHAT) delay(30) }
            model.draft.value = "A问题"
            model.prepare()
            withTimeout(8_000) { while (!coord.busy(cid)) delay(20) }
            withTimeout(8_000) {
                while (db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER } ||
                    db.conversationDao().get(cid)?.currentLeafId == null
                ) delay(20)
            }
            val userLeaf = db.conversationDao().get(cid)?.currentLeafId

            afterEnqueueCopyBeforeRecheckHookForTest = { _ ->
                afterEnqueueCopyBeforeRecheckHookForTest = null
                hookEntered.complete(Unit)
                releaseBHook.await()
            }
            model.draft.value = "B问题"
            model.enqueueDraft()
            withTimeout(8_000) { hookEntered.await() }

            assertEquals("钩子触发点必须在 B 快照落库之前（确保 before 已捕获且尚未重读）", null, readSnap(db, cid, "B问题"))
            assertEquals("gateA 未放行前 currentLeafId 必须仍是 A 的用户消息节点", userLeaf, db.conversationDao().get(cid)?.currentLeafId)

            gateA.complete(Unit)
            withTimeout(10_000) {
                while (
                    db.conversationDao().get(cid)?.currentLeafId == userLeaf ||
                    db.agentRunDao().getLatestForConversation(cid)?.status != RunStatuses.COMPLETED ||
                    coord.busy(cid)
                ) delay(30)
            }
            val leafAfterAComplete = db.conversationDao().get(cid)?.currentLeafId
            assertTrue("前置条件：A 完成后 currentLeafId 必须已从用户消息推进到结果节点", leafAfterAComplete != null && leafAfterAComplete != userLeaf)

            // Observe the committed row before triggerDrain can advance it to ADMITTED.
            val committed = kotlinx.coroutines.CompletableDeferred<Pair<String, String?>>()
            c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = {
                committed.complete(checkNotNull(readSnap(db, cid, "B问题")))
            }
            releaseBHook.complete(Unit)
            val bAtInsert = withTimeout(8_000) { committed.await() }
            assertEquals(
                "运行中任务自身完成推进 currentLeafId 不得把排队项误判为“分支位置已变化”而暂停（否则阻塞整个队列链）",
                SendSnapshotStatuses.QUEUED,
                bAtInsert.first,
            )
            assertNull("未暂停时 pauseReason 应为 null", bAtInsert.second)

            withTimeout(20_000) {
                while (
                    modelUserOrder.size < 2 ||
                    db.queuedSendDao().getByConversation(cid).isNotEmpty() ||
                    coord.busy(cid) ||
                    db.messageDao().getByConversation(cid).count { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" } < 2
                ) delay(50)
            }
            assertEquals(listOf("A问题", "B问题"), modelUserOrder.toList())
            withTimeout(5_000) { while (readSnap(db, cid, "B问题")?.first != SendSnapshotStatuses.CONSUMED) delay(30) }
            val conv = db.conversationDao().get(cid)!!
            val path = reconstructPath(db.messageDao().getByConversation(cid), conv.currentLeafId)
            assertEquals(listOf("A问题", "B问题"), path.filter { it.role == MessageRoles.USER }.map { it.content })
            assertEquals(4, path.size)
            Unit
        } finally {
            afterEnqueueCopyBeforeRecheckHookForTest = null
            c.sendSnapshotManager.afterCreateQueuedSnapshotCommitHookForTest = null
            gateA.complete(Unit)
            releaseBHook.complete(Unit)
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            s.selectActiveProvider(prevProvider, prevModel)
            delay(200)
            runCatching { db.close() }
            context.deleteDatabase(dbName)
        }
        Unit
    }

    @Test
    fun enqueueDuringRealManualBranchSwitchStillPausesItemPositiveControl() = runBlocking {
        val dbName = "r7-enq-race-2-" + UUID.randomUUID().toString().take(8) + ".db"
        val db = AppDatabase.build(context, dbName)
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        val prevProvider = s.activeProviderId.first()
        val prevModel = s.defaultModel.first()
        val cid = UUID.randomUUID().toString()
        val modelCalls = AtomicInteger(0)
        var vm: ChatViewModel? = null
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)
            s.setPermissionMode(AgentPermissionMode.CHAT)
            db.conversationDao().insert(ConversationEntity(cid, "切分支对照", "m2", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m1", cid, null, MessageRoles.USER, "根问题", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("m2", cid, "m1", MessageRoles.ASSISTANT, "分支1回答", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("m3", cid, "m1", MessageRoles.USER, "分支2问题", createdAt = 3L, status = "COMPLETED"),
                ),
            )

            val coord = TaskCoordinator(
                container = c, scope = scope,
                provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        modelCalls.incrementAndGet()
                        return ModelResponse("不应在切分支暂停后自动执行")
                    }
                } },
                loadKey = { "sk-fake" },
                loadKeyForProfile = { "sk-fake" },
                tools = { emptyList() },
            )
            val model = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = model
            withTimeout(5_000) { while (model.permissionMode.value != AgentPermissionMode.CHAT) delay(30) }

            afterEnqueueCopyBeforeRecheckHookForTest = { _ ->
                afterEnqueueCopyBeforeRecheckHookForTest = null
                model.select("m3")
                withTimeout(5_000) {
                    while (db.conversationDao().get(cid)?.currentLeafId != "m3") delay(20)
                }
            }
            model.draft.value = "入队期间手动切分支"
            model.enqueueDraft()
            withTimeout(8_000) { while (readSnap(db, cid, "入队期间手动切分支") == null) delay(25) }
            delay(300)
            val b = readSnap(db, cid, "入队期间手动切分支")!!
            assertEquals("入队复制期间用户真实手动切换分支仍必须暂停以防误发", SendSnapshotStatuses.PAUSED, b.first)
            assertTrue("暂停原因应明确为分支位置变化，实际=${b.second}", b.second?.contains("分支位置已变化") == true)
            assertEquals("暂停后不得自动调用模型", 0, modelCalls.get())
            Unit
        } finally {
            afterEnqueueCopyBeforeRecheckHookForTest = null
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.cancel() }
            s.setDemoMode(prevDemo)
            s.setPermissionMode(prevPerm)
            s.selectActiveProvider(prevProvider, prevModel)
            delay(200)
            runCatching { db.close() }
            context.deleteDatabase(dbName)
        }
        Unit
    }
}
