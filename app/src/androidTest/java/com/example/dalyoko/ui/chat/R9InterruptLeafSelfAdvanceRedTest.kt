package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R9InterruptLeafSelfAdvanceRedTest {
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

    private fun clearHooks() {
        beforeInterruptStopHookForTest = null
        afterInterruptSnapshotBeforeStartHookForTest = null
    }

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase, vm: ChatViewModel?) {
        clearHooks()
        if (vm != null) runCatching { withTimeoutOrNull(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { g.restore() }
        runCatching { db.close() }
    }

    private suspend fun setupRig(): Quadruple {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        c.settingsStore.setDemoMode(true)
        c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
        withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val call2Entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                if (calls.incrementAndGet() == 1) return ModelResponse(content = "第一轮离线合成回答")
                call2Entered.complete(Unit)
                return awaitCancellation()
            }
        }
        val coord = TaskCoordinator(c, scope, { _, _ -> provider }, { "sk-fake" }, { emptyList() })
        val cid = "c-r9i-" + UUID.randomUUID().toString().take(10)
        val vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
        vm.draft.value = "第一轮提问"
        vm.prepare()
        val firstOk = withTimeoutOrNull(8_000) {
            while (coord.busy(cid) || db.messageDao().getByConversation(cid).none { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" }) delay(25)
            true
        } == true
        assertTrue("前置第一轮必须完成", firstOk)

        vm.draft.value = "第二问运行中"
        vm.prepare()
        val entered = withTimeoutOrNull(8_000) { call2Entered.await(); true } == true
        assertTrue("前置第二轮必须已进入模型调用", entered)
        val u2Committed = withTimeoutOrNull(5_000) {
            while (db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER && it.content == "第二问运行中" }) delay(20)
            true
        } == true
        assertTrue("前置第二轮用户消息必须已落库", u2Committed)
        return Quadruple(db, c, scope, g, vm, cid, coord)
    }

    private class Quadruple(
        val db: AppDatabase,
        val c: AppContainer,
        val scope: CoroutineScope,
        val g: Guard,
        val vm: ChatViewModel,
        val cid: String,
        val coord: TaskCoordinator,
    )

    @Test
    fun t79i_interruptOwnRunPartialLeafAdvanceBeforeStopMustStillSend() = runBlocking {
        var rig: Quadruple? = null
        try {
            val r = setupRig()
            rig = r
            val stopRunId = r.coord.tasks.value[r.cid]?.runId
            assertTrue("停止目标 runId 必须存在", stopRunId != null)
            beforeInterruptStopHookForTest = {
                beforeInterruptStopHookForTest = null
                val u2 = r.db.messageDao().getByConversation(r.cid).first { it.role == MessageRoles.USER && it.content == "第二问运行中" }
                val partial = MessageEntity(
                    UUID.randomUUID().toString(), r.cid, u2.id, MessageRoles.ASSISTANT, "第二问已流出的部分正文",
                    runId = stopRunId, model = "deepseek-flash", createdAt = System.currentTimeMillis(), status = "STREAMING",
                )
                r.c.repository.appendMessage(partial)
            }
            r.vm.draft.value = "打断后的新问题"
            r.vm.interruptAndSendDraft()
            withTimeoutOrNull(10_000) {
                while (!r.db.messageDao().getByConversation(r.cid).any { it.role == MessageRoles.USER && it.content == "打断后的新问题" } && r.vm.localError.value == null) delay(40)
            }
            delay(500)
            val msgs = r.db.messageDao().getByConversation(r.cid)
            val sentOk = msgs.any { it.role == MessageRoles.USER && it.content == "打断后的新问题" }
            assertTrue(
                "打断期间原 run 自身部分消息推进叶不得被误判为外部切分支而拒绝打断发送：localError=${r.vm.localError.value} msgs=${msgs.map { it.role + ":" + it.content.take(10) + ":" + it.status }}",
                sentOk && r.vm.localError.value == null,
            )
        } finally {
            clearHooks()
            rig?.let { runCatching { it.coord.stop(it.cid) } }
            if (rig != null) cleanup(rig.c, rig.scope, rig.g, rig.db, rig.vm)
        }
    }

    @Test
    fun t79ib_interruptExternalLeafSwitchBeforeStopMustStillReject() = runBlocking {
        var rig: Quadruple? = null
        try {
            val r = setupRig()
            rig = r
            beforeInterruptStopHookForTest = {
                beforeInterruptStopHookForTest = null
                val a1 = r.db.messageDao().getByConversation(r.cid).first { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" }
                val other = MessageEntity(
                    UUID.randomUUID().toString(), r.cid, a1.id, MessageRoles.USER, "另一分支外部消息",
                    runId = null, model = "deepseek-flash", createdAt = System.currentTimeMillis(), status = "COMPLETED",
                )
                r.db.messageDao().insert(other)
                r.db.conversationDao().updateLeaf(r.cid, other.id, System.currentTimeMillis())
            }
            r.vm.draft.value = "打断后不应发出的问题"
            r.vm.interruptAndSendDraft()
            withTimeoutOrNull(8_000) { while (r.vm.localError.value == null) delay(40) }
            delay(500)
            val msgs = r.db.messageDao().getByConversation(r.cid)
            val leaked = msgs.any { it.content == "打断后不应发出的问题" }
            assertTrue("停止窗口内切到无关分支必须拒绝打断发送且不提交新用户消息（正对照）", !leaked && !r.coord.busy(r.cid))
        } finally {
            clearHooks()
            rig?.let { runCatching { it.coord.stop(it.cid) } }
            if (rig != null) cleanup(rig.c, rig.scope, rig.g, rig.db, rig.vm)
        }
    }
}
