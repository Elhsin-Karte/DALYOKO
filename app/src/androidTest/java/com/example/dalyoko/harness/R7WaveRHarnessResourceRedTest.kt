package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.ui.chat.ChatViewModel
import com.example.dalyoko.ui.chat.beforePersistFailedDraftHookForTest
import java.io.IOException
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveRHarnessResourceRedTest {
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

    private fun clearHooks() {
        beforePersistFailedDraftHookForTest = null
        afterAdmitForExecutionBeforeCommitHookForTest = null
    }

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        clearHooks()
        cleanupVms.forEach { vm -> runCatching { withTimeoutOrNull(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } } }
        cleanupVms.clear()
        runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { withTimeoutOrNull(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { g.restore() }
        runCatching { db.close() }
    }

    private fun uncommittedSize(vm: ChatViewModel): Int {
        val f = ChatViewModel::class.java.getDeclaredField("uncommittedSends")
        f.isAccessible = true
        return (f.get(vm) as Map<*, *>).size
    }

    @Test
    fun t71_uncommittedSendsMustBeClearedAfterSuccess(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r9r-t71"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                    ModelResponse(content = "合成正常回复")
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(vm)
            for (i in 1..30) {
                withContext(Dispatchers.Main) { vm.draft.value = "短消息第${i}条" }
                vm.prepare()
                withTimeoutOrNull(10_000) {
                    while (vm.busy.value || coord.busy(cid) || db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } < i) {
                        delay(25)
                    }
                }
            }
            delay(800)
            val userCount = db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER }
            assertEquals("前置 30 条短消息必须全部成功提交", 30, userCount)
            assertEquals("T71: 成功提交的消息不得长期滞留在未提交集合（应清空）", 0, uncommittedSize(vm))
        } finally {
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t72_draftPersistFailureMustNotClaimDraftSaved(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r9r-t72"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                    ModelResponse(content = "不应走到模型")
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(vm)
            beforePersistFailedDraftHookForTest = { throw IOException("injected disk full on draft save") }
            afterAdmitForExecutionBeforeCommitHookForTest = {
                afterAdmitForExecutionBeforeCommitHookForTest = null
                withContext(Dispatchers.Main) { vm.draft.value = "用户刚输入的新正文B" }
                throw IllegalStateException("injected pre-commit failure after admission")
            }
            withContext(Dispatchers.Main) { vm.draft.value = "A原发送正文" }
            vm.prepare()
            withTimeoutOrNull(8_000) { while (vm.localError.value == null) delay(30) }
            delay(500)
            val err = vm.localError.value.orEmpty()
            assertTrue("草稿落库失败时必须如实告知保存失败，不得谎报已单独保存，实际提示='$err'", err.isNotBlank() && !err.contains("原草稿已单独保存"))
        } finally {
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }
}
