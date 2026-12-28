package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.SegmentSummaryEntity
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V82CrossEnvSummaryConsistencyInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newId() = UUID.randomUUID().toString()

    private fun fakeProvider(body: String = "REAL_SUMMARY_OK") = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
            ModelResponse(content = body)
    }

    private suspend fun awaitDemo(container: AppContainer, target: Boolean) {
        withTimeout(10_000) {
            while (container.isDemoModeActive() != target) delay(20)
        }
    }

    private suspend fun setDemoAndAwait(container: AppContainer, target: Boolean) {
        container.settingsStore.setDemoMode(target)
        awaitDemo(container, target)
    }

    private fun flipDemoFromBlockingThread(container: AppContainer, target: Boolean) {
        val t = Thread {
            runBlocking { container.settingsStore.setDemoMode(target) }
        }
        t.start()
        t.join(8_000)
        val deadline = System.currentTimeMillis() + 8_000
        while (container.isDemoModeActive() != target && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
    }

    private suspend fun expectIllegalState(label: String, block: suspend () -> Any?) {
        try {
            val r = block()
            fail("$label：预期抛出 IllegalStateException 拒绝跨环境执行，实际正常返回（前80字：${r.toString().take(80)}）")
        } catch (e: IllegalStateException) {
            assertTrue("$label 异常信息应说明环境切换：${e.message}", e.message.orEmpty().contains("环境"))
        }
    }

    @Test
    fun completeOnceHonorsExpectedDemoSnapshotAndRefusesEnvFlip(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val calls = AtomicInteger(0)
            val stubExpectedDemo = java.util.Collections.synchronizedList(mutableListOf<Boolean?>())
            val flipOnKeyLoad = AtomicBoolean(false)
            val coordinator = TaskCoordinator(
                container, scope,
                { _, plan ->
                    calls.incrementAndGet()
                    stubExpectedDemo.add(plan.expectedDemoMode)
                    fakeProvider()
                },
                { "sk-synthetic-offline-key" },
                { emptyList() },
                { "sk-synthetic-offline-key" },
            )
            try {
                // 1. Demo expected + demo active: local summary, zero provider calls.
                setDemoAndAwait(container, true)
                val demoOut = coordinator.completeOnce("sys", "用户目标测试", "model-x", expectedDemoMode = true)
                assertTrue(demoOut.contains("## 1."))
                assertEquals(0, calls.get())

                // 2. Demo expected true but current demo switched OFF: must refuse, never touch provider/key.
                setDemoAndAwait(container, false)
                expectIllegalState("demo=true 快照在 demo=false 当前环境") {
                    coordinator.completeOnce("sys", "用户目标测试", "model-x", expectedDemoMode = true)
                }
                assertEquals("环境不匹配时严禁调用 provider", 0, calls.get())

                // 3. Real expected false while current demo switched ON: must refuse (never silently return fake local summary).
                setDemoAndAwait(container, true)
                expectIllegalState("demo=false 快照在 demo=true 当前环境") {
                    coordinator.completeOnce("sys", "用户目标测试", "model-x", expectedDemoMode = false)
                }
                assertEquals("真实压缩遇演示环境不得退化为本地假摘要", 0, calls.get())

                // 4. Real expected false in real env: calls provider with pinned expectedDemoMode=false on stub.
                setDemoAndAwait(container, false)
                val realOut = withContext(Dispatchers.IO) {
                    coordinator.completeOnce("sys", "用户目标测试", "model-x", expectedDemoMode = false)
                }
                assertEquals("REAL_SUMMARY_OK", realOut)
                assertEquals(1, calls.get())
                assertEquals(listOf(false), stubExpectedDemo.toList())

                // 5. Legacy caller (expectedDemoMode omitted/null): effective demo snapshot pinned onto stub.expectedDemoMode too.
                setDemoAndAwait(container, false)
                withContext(Dispatchers.IO) {
                    coordinator.completeOnce("sys", "legacy call", "model-x")
                }
                assertEquals(listOf(false, false), stubExpectedDemo.toList())

                // 6. TOCTOU: demo flips false -> true DURING key load for a real-mode completeOnce(expectedDemoMode=false).
                setDemoAndAwait(container, false)
                calls.set(0)
                flipOnKeyLoad.set(true)
                val toctouCoordinator = TaskCoordinator(
                    container, scope,
                    { _, _ -> calls.incrementAndGet(); fakeProvider() },
                    { "sk-synthetic-offline-key" },
                    { emptyList() },
                    {
                        if (flipOnKeyLoad.compareAndSet(true, false)) {
                            flipDemoFromBlockingThread(container, true)
                        }
                        "sk-synthetic-offline-key"
                    },
                )
                withContext(Dispatchers.IO) {
                    expectIllegalState("读取 key 期间 demo false->true 翻转") {
                        toctouCoordinator.completeOnce("sys", "toctou", "model-x", providerProfileId = DEEPSEEK_PROFILE_ID, expectedDemoMode = false)
                    }
                }
                assertEquals("环境在取 key 过程中已翻转时严禁再发起 provider 请求", 0, calls.get())
            } finally {
                setDemoAndAwait(container, false)
                scope.cancel()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun containerTaskCoordinatorBindsProviderToolsAndKeyToPlanSnapshot(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val profileId = "v82syn" + UUID.randomUUID().toString().replace("-", "").take(6)
        val syntheticKey = "sk-synthetic-v82-" + UUID.randomUUID().toString().replace("-", "").take(12)
        var container: AppContainer? = null
        try {
            val c = AppContainer(context, db)
            container = c
            val container = c
            container.recovered.await()
            container.apiKeyStore.save(syntheticKey, profileId)
            val tc = container.taskCoordinator

            val providerField = TaskCoordinator::class.java.getDeclaredField("provider").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val providerFn = providerField.get(tc) as (String, TurnPlan) -> ModelProvider
            val loadKeyForProfileField = TaskCoordinator::class.java.getDeclaredField("loadKeyForProfile").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val loadKeyForProfileFn = loadKeyForProfileField.get(tc) as ((String) -> String?)?
            val loadKeyField = TaskCoordinator::class.java.getDeclaredField("loadKey").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val loadKeyFn = loadKeyField.get(tc) as () -> String?
            val toolsField = TaskCoordinator::class.java.getDeclaredField("tools").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val toolsFn = toolsField.get(tc) as () -> List<Tool>

            val basePlan = TurnPlan(
                conversationId = "c-v82", expectedLeaf = null, isNew = true,
                preferredModel = "model-a", thinking = "off", taskMode = false,
                path = listOf(MessageEntity("m-v82", "c-v82", null, MessageRoles.USER, "hi", createdAt = 1L)),
                files = emptyList(), insertUser = true, providerProfileId = "deepseek",
            )

            // demo=false current, but plan.expectedDemoMode = true -> must produce DemoChatModelProvider
            setDemoAndAwait(container, false)
            val demoPlannedProvider = providerFn("k", basePlan.copy(expectedDemoMode = true))
            assertTrue("plan.expectedDemoMode=true 时不得因当前 demo 已关闭而构造真实付费 provider，实际=${demoPlannedProvider.javaClass.simpleName}",
                demoPlannedProvider is DemoChatModelProvider)

            // demo=true current, but plan.expectedDemoMode = false -> must produce real provider (not demo)
            setDemoAndAwait(container, true)
            val realPlannedProvider = providerFn("k", basePlan.copy(expectedDemoMode = false))
            assertFalse("plan.expectedDemoMode=false 时不得因当前 demo 被打开而偷换成本地演示 provider", realPlannedProvider is DemoChatModelProvider)

            // Key loaders must return actual stored keys (or null), never inject "offline-demo-mode" into real key slot.
            val storedUnderDemo = loadKeyForProfileFn?.invoke(profileId)
            assertEquals("演示模式下 loadKeyForProfile 不得返回 offline-demo-mode 覆盖真实 key 读取", syntheticKey, storedUnderDemo)
            assertNotEquals("offline-demo-mode", loadKeyFn.invoke())
            assertTrue(toolsFn.invoke().isNotEmpty())

            setDemoAndAwait(container, false)
            assertEquals(syntheticKey, loadKeyForProfileFn?.invoke(profileId))
        } finally {
            containerRunCatchingClear(context, profileId)
            if (container != null) runCatching { setDemoAndAwait(container, false) }
            db.close()
        }
    }

    private fun containerRunCatchingClear(ctx: Context, profileId: String) {
        runCatching { com.example.dalyoko.data.ApiKeyStore(ctx).clear(profileId) }
    }

    @Test
    fun prewarmCacheInvalidatedOnDemoFlipAndSegmentCacheKeyNamespaced(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        var container: AppContainer? = null
        try {
            val c = AppContainer(context, db)
            container = c
            c.recovered.await()
            setDemoAndAwait(c, true)
            c.settingsStore.setContextWindowTokens(128_000)
            c.settingsStore.setPrewarmSummaryEnabled(true)
            withTimeout(5_000) { c.settingsStore.demoModeEnabled.first { it } }

            // Part B (pure key + Room lookup): demo & real segment summaries must never share a primary key.
            val segKey = "seg-key-" + UUID.randomUUID().toString().take(8)
            val demoKey = segmentSummaryCacheKey(segKey, true, "deepseek", "m1")
            val realKey = segmentSummaryCacheKey(segKey, false, "deepseek", "m1")
            val otherModelKey = segmentSummaryCacheKey(segKey, false, "deepseek", "m2")
            assertNotEquals("演示摘要缓存键必须与真实摘要缓存键隔离", demoKey, realKey)
            assertNotEquals("不同模型的摘要缓存键也不应互相覆盖", realKey, otherModelKey)
            val now = System.currentTimeMillis()
            db.segmentSummaryDao().upsert(
                SegmentSummaryEntity(demoKey, "[]", "[]", "t", "LOCAL_DEMO_SUMMARY", "", now, now),
            )
            assertNull("真实模式按真实键查询绝不能命中演示本地摘要", db.segmentSummaryDao().getByKey(realKey))
            assertNotNull(db.segmentSummaryDao().getByKey(demoKey))

            // Room user_version must be 11 (non-destructive file_snapshots hash columns).
            db.openHelper.readableDatabase.query("PRAGMA user_version").use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals(11, cur.getInt(0))
            }

            // Part A (ChatViewModel prewarm cache): flipping demo off must invalidate prewarmedSummary/prewarmDoneKey.
            val id = c.repository.createConversation("mock")
            var parent: String? = null
            repeat(4) { turn ->
                val u = MessageEntity(newId(), id, parent, MessageRoles.USER, "第 $turn 轮问题：稀土配体线索$turn", createdAt = 1000L + turn * 10)
                c.repository.appendMessage(u)
                val a = MessageEntity(
                    newId(), id, u.id, MessageRoles.ASSISTANT, "第 $turn 轮回答", createdAt = 1005L + turn * 10,
                    usageJson = if (turn == 3) """{"prompt_tokens":100000,"completion_tokens":50}""" else null,
                )
                c.repository.appendMessage(a)
                parent = a.id
            }
            assertNotNull(reconstructPath(c.repository.getAllMessages(id), c.repository.getConversation(id)?.currentLeafId).lastOrNull())

            val vm = ChatViewModel(c, id, fresh = false)
            val collectJob = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm.path.collect {} }
                launch { vm.conversation.collect {} }
            }
            try {
                val summaryField = ChatViewModel::class.java.getDeclaredField("prewarmedSummary").apply { isAccessible = true }
                val doneKeyField = ChatViewModel::class.java.getDeclaredField("prewarmDoneKey").apply { isAccessible = true }
                withTimeout(15_000) {
                    while (summaryField.get(vm) == null || doneKeyField.get(vm) == null) delay(80)
                }
                setDemoAndAwait(c, false)
                try {
                    withTimeout(6_000) {
                        while (summaryField.get(vm) != null || doneKeyField.get(vm) != null) delay(60)
                    }
                } catch (t: Throwable) {
                    fail("演示模式关闭后预热摘要缓存未失效（summary!=null 或 doneKey!=null），跨环境压缩可能复用离线假摘要")
                }
                assertFalse(c.isDemoModeActive())
            } finally {
                collectJob.cancel()
                vm.viewModelScope.cancel()
            }
        } finally {
            if (container != null) {
                runCatching { setDemoAndAwait(container, false) }
            }
            db.close()
        }
    }
}
