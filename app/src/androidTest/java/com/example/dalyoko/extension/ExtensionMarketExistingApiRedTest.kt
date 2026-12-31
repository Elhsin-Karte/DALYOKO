package com.example.dalyoko.extension

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.ui.chat.ChatViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExtensionMarketExistingApiRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Env(
        val db: AppDatabase,
        val container: AppContainer,
        val scope: CoroutineScope,
        val coord: TaskCoordinator,
        val modelCalls: AtomicInteger,
        val lastPrompt: MutableList<String>,
        val prevDemo: Boolean,
        val prevPerm: AgentPermissionMode,
    )

    private suspend fun newEnv(id: String): Pair<Env, ChatViewModel> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        val prevPerm = c.settingsStore.permissionMode.first()
        c.settingsStore.setDemoMode(true)
        c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
        withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = AtomicInteger(0)
        val prompts = mutableListOf<String>()
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                calls.incrementAndGet()
                synchronized(prompts) { prompts.add(request.messages.lastOrNull { it.role.name == "USER" }?.content.orEmpty()) }
                return ModelResponse(content = "假模型回复完成")
            }
        }
        val coord = TaskCoordinator(
            container = c,
            scope = scope,
            provider = { _, _ -> provider },
            loadKey = { "sk-fake" },
            loadKeyForProfile = { "sk-fake" },
            tools = { emptyList() },
        )
        val vm = ChatViewModel(c, id, fresh = true, coordinatorOverride = coord)
        return Env(db, c, scope, coord, calls, prompts, prevDemo, prevPerm) to vm
    }

    private suspend fun cleanup(e: Env, vm: ChatViewModel) {
        runCatching { e.coord.stop(vmConversationId(vm)) }
        runCatching { vm.viewModelScope.cancel() }
        runCatching { e.scope.cancel() }
        runCatching { e.container.settingsStore.setDemoMode(e.prevDemo) }
        runCatching { e.container.settingsStore.setPermissionMode(e.prevPerm) }
        runCatching { e.db.close() }
    }

    private fun vmConversationId(vm: ChatViewModel): String =
        vm.conversation.value?.id ?: "unknown-test-conversation"

    private suspend fun countSnapshotsForNewChats(db: AppDatabase): Int {
        return db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM send_snapshots WHERE status = 'QUEUED'").use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Test
    fun slashDkCommandMustNotBeSentAsPlainTextByPrepare(): Unit = runBlocking {
        val cmdText = "/dk-handoff 只交接手机端"
        val (e, vm) = newEnv("c-red-ext-prepare")
        try {
            vm.draft.value = cmdText
            vm.prepare()
            withTimeout(5_000) {
                while (e.modelCalls.get() == 0 && (vm.busy.value || e.coord.busy(vmConversationId(vm)))) delay(25)
            }
            delay(400)
            assertEquals("以 /dk- 开头的市场命令不得落入普通模型发送", 0, e.modelCalls.get())
            assertEquals("未确认前原命令输入必须保留在草稿中", cmdText, vm.draft.value)
        } finally {
            runCatching { e.coord.stop("c-red-ext-prepare") }
            cleanup(e, vm)
        }
    }

    @Test
    fun disabledOrUnknownDkCommandMustNotBeEnqueuedOrClearDraft(): Unit = runBlocking {
        val cmdText = "/dk-notenabled 参数甲"
        val (e, vm) = newEnv("c-red-ext-queue")
        try {
            vm.draft.value = cmdText
            vm.enqueueDraft()
            assertEquals("市场命令入队入口不得静默清空输入框草稿", cmdText, vm.draft.value)
            delay(600)
            assertTrue("市场命令不得进入排队列表", vm.queued.value.none { it.text.contains("dk-notenabled") })
            assertEquals("市场命令不得写入 QUEUED 快照", 0, countSnapshotsForNewChats(e.db))
            assertEquals(0, e.modelCalls.get())
        } finally {
            cleanup(e, vm)
        }
    }

    @Test
    fun busySteerDraftWithMarketCommandMustKeepDraftAndNotSteer(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        c.settingsStore.setDemoMode(true)
        withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-red-ext-steer-busy"
        val coord = TaskCoordinator(
            container = c, scope = scope,
            provider = { _, _ ->
                object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        calls.incrementAndGet()
                        gate.await()
                        return ModelResponse(content = "慢任务完成")
                    }
                }
            },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
        )
        val vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
        try {
            vm.draft.value = "先跑一个慢任务"
            vm.prepare()
            withTimeout(8_000) { while (calls.get() == 0 || !coord.busy(cid)) delay(25) }
            val cmd = "/dk-handoff 运行中命令"
            vm.draft.value = cmd
            vm.steerDraft()
            delay(400)
            assertEquals("运行中输入市场命令不得作为插话发出或清空输入框", cmd, vm.draft.value)
        } finally {
            gate.complete(Unit)
            runCatching { coord.stop(cid) }
            runCatching { vm.viewModelScope.cancel() }
            runCatching { scope.cancel() }
            runCatching { c.settingsStore.setDemoMode(prevDemo) }
            runCatching { db.close() }
        }
    }

    @Test
    fun busyInterruptAndSendDraftWithMarketCommandMustNotStopOrClearDraft(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        c.settingsStore.setDemoMode(true)
        withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-red-ext-interrupt-busy"
        val coord = TaskCoordinator(
            container = c, scope = scope,
            provider = { _, _ ->
                object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        calls.incrementAndGet()
                        gate.await()
                        return ModelResponse(content = "慢任务完成")
                    }
                }
            },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
        )
        val vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
        try {
            vm.draft.value = "先跑一个慢任务"
            vm.prepare()
            withTimeout(8_000) { while (calls.get() == 0 || !coord.busy(cid)) delay(25) }
            val cmd = "/dk-study 运行中不要打断"
            vm.draft.value = cmd
            vm.interruptAndSendDraft()
            delay(400)
            assertEquals("市场命令不得清空输入框草稿", cmd, vm.draft.value)
            assertTrue("市场命令不得打断正在运行的任务", coord.busy(cid))
        } finally {
            gate.complete(Unit)
            runCatching { coord.stop(cid) }
            runCatching { vm.viewModelScope.cancel() }
            runCatching { scope.cancel() }
            runCatching { c.settingsStore.setDemoMode(prevDemo) }
            runCatching { db.close() }
        }
    }

    @Test
    fun bundledCatalogAssetReadableFromApkAndValid() {
        val bytes = try {
            context.assets.open("extensions/bundled_extensions_v1.json").use { it.readBytes() }
        } catch (t: Throwable) {
            fail("APK 内缺少内置扩展目录资产 extensions/bundled_extensions_v1.json：${t.javaClass.simpleName}")
            throw t
        }
        assertTrue(bytes.size <= 512 * 1024)
        val root = Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        assertEquals("1", root["schemaVersion"]?.jsonPrimitive?.content)
        val items = root["items"] as? JsonArray ?: error("items 必须是数组")
        assertEquals(3, items.size)
        val map = items.associate { el -> el.jsonObject["id"]!!.jsonPrimitive.content to el.jsonObject["command"]!!.jsonPrimitive.content }
        assertEquals(mapOf("dalyoko.handoff" to "dk-handoff", "dalyoko.study" to "dk-study", "dalyoko.check" to "dk-check"), map)
        for (el in items) {
            val obj = el.jsonObject
            assertEquals("prompt", obj["kind"]?.jsonPrimitive?.content)
            assertEquals(1, obj["minHostApi"]?.jsonPrimitive?.intOrNull)
            assertTrue(obj["body"]!!.jsonPrimitive.content.length in 1..12_000)
        }
    }
}
