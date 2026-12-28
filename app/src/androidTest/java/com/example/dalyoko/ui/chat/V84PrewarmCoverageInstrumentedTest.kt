package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.CURRENT_SUMMARY_POLICY_VERSION
import com.example.dalyoko.harness.ContextCompactor
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.PrewarmedSummary
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.canReusePrewarmedSummary
import com.example.dalyoko.harness.transcriptSourceHash
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V84PrewarmCoverageInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        runBlocking {
            val store = SettingsStore(context)
            store.setDemoMode(false)
            store.setPrewarmSummaryEnabled(false)
            store.setContextWindowTokens(128_000)
        }
    }

    private fun padTo(base: String, targetChars: Int): String {
        if (base.length >= targetChars) return base.take(targetChars)
        val filler = "稀土配合物配位键长键角与溶剂热反应温度参数记录；"
        val sb = StringBuilder(base)
        while (sb.length < targetChars) sb.append(filler)
        return sb.substring(0, targetChars)
    }

    private suspend fun seedLongConversation(
        container: AppContainer,
        count: Int,
        perMessageChars: Int,
        withSentinels: Boolean,
        promptTokens: Int,
    ): Pair<String, String> {
        val cid = "t55-" + UUID.randomUUID().toString().take(8)
        val msgs = ArrayList<MessageEntity>()
        var parent: String? = null
        for (i in 0 until count) {
            val role = if (i % 2 == 0) MessageRoles.USER else MessageRoles.ASSISTANT
            val raw = when {
                withSentinels && i == 0 -> padTo("BEGIN_SENTINEL_001 [段$i]", perMessageChars)
                withSentinels && i == count / 2 -> {
                    val midTag = "MIDDLE_SENTINEL_002"
                    val headLen = (perMessageChars * 45 / 100).coerceAtLeast(0)
                    val tailLen = (perMessageChars - headLen - midTag.length).coerceAtLeast(0)
                    val s = padTo("[段$i] ", headLen) + midTag + padTo("续写参数与约束", tailLen)
                    s + "余".repeat((perMessageChars - s.length).coerceAtLeast(0))
                }
                withSentinels && i == count - 1 -> padTo("[末段$i] 结尾要点", perMessageChars - 40) + "  END_SENTINEL_003"
                else -> padTo("[第 $i 条消息标记]", perMessageChars)
            }
            val m = MessageEntity(
                id = "m-t55-$cid-$i",
                conversationId = cid,
                parentId = parent,
                role = role,
                content = raw,
                model = "deepseek-flash",
                createdAt = 1_000L + i * 10L,
                status = "COMPLETED",
                usageJson = if (i == count - 1) """{"prompt_tokens":$promptTokens,"completion_tokens":50}""" else null,
            )
            msgs += m
            parent = m.id
        }
        container.database.conversationDao().insert(ConversationEntity(cid, "长对话预热测试", null, "deepseek-flash", 1L, 2L))
        container.database.messageDao().insertAll(msgs)
        container.database.conversationDao().updateLeaf(cid, parent, 3L)
        return cid to parent!!
    }

    private fun newRecordingCoordinator(
        container: AppContainer,
        scope: CoroutineScope,
        inputs: MutableList<Pair<String, String>>,
    ): TaskCoordinator {
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val sys = request.messages.firstOrNull { it.role == AgentRole.SYSTEM }?.content.orEmpty()
                val usr = request.messages.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
                inputs += sys to usr
                val found = Regex("(?:BEGIN|MIDDLE|END)_SENTINEL_\\d{3}").findAll(usr).map { it.value }.distinct().toList()
                val body = if (sys.contains("连续片段要点提炼")) {
                    "PART_FACTS: " + (if (found.isEmpty()) "常规段落要点" else found.joinToString(","))
                } else {
                    "## 1. 用户目标与约束\n" + (if (found.isEmpty()) "延续既有约束与目标" else found.joinToString("、")) + "\n## 2. 已确认的关键事实、数据与参数\n- 具体参数已合并保留"
                }
                return ModelResponse(body)
            }
        }
        return TaskCoordinator(
            container = container, scope = scope,
            provider = { _, _ -> provider },
            loadKey = { "sk-synthetic-offline-fake" },
            loadKeyForProfile = { "sk-synthetic-offline-fake" },
            tools = { emptyList() },
        )
    }

    private suspend fun compactAndAwait(container: AppContainer, cid: String, vm: ChatViewModel, oldLeaf: String) {
        vm.compactContext(focus = "")
        withTimeout(30_000) {
            while (vm.compacting.value || container.database.conversationDao().get(cid)?.currentLeafId == oldLeaf) {
                vm.localError.value?.let { throw AssertionError("compact 失败：$it") }
                delay(60)
            }
        }
        assertNull("不应有压缩错误：${vm.localError.value}", vm.localError.value)
    }

    @Test
    fun t55_1_300kConversationPrewarmAndBlankFocusCompactCoversAllSentinelsInModelInputs() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var collectScope: CoroutineScope? = null
        var vm: ChatViewModel? = null
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            container.settingsStore.setContextWindowTokens(200_000)
            container.settingsStore.setPrewarmSummaryEnabled(true)
            withTimeout(5_000) { container.settingsStore.prewarmSummaryEnabled.first { it } }

            val (cid, oldLeaf) = seedLongConversation(container, count = 30, perMessageChars = 10_000, withSentinels = true, promptTokens = 190_000)
            val allRows = db.messageDao().getByConversation(cid)
            val path = reconstructPath(allRows, oldLeaf)
            assertEquals(30, path.size)
            assertTrue("30 万字符合成对话应确实超过单分片上限", ContextCompactor.buildFullCoverageChunks(path).size > 1)

            val inputs = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val tc = newRecordingCoordinator(container, scope, inputs)
            val viewModel = ChatViewModel(container, cid, fresh = false, coordinatorOverride = tc)
            vm = viewModel
            val cScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            collectScope = cScope
            val jobs = listOf(
                cScope.launch { viewModel.path.collect {} },
                cScope.launch { viewModel.conversation.collect {} },
                cScope.launch { viewModel.contextRatio.collect {} },
            )

            // Give auto-prewarm ample opportunity to run (pre-fix: runs 1 truncated request and caches it).
            delay(2_000)

            compactAndAwait(container, cid, viewModel, oldLeaf)

            val snapshotInputs = synchronized(inputs) { inputs.toList() }
            val allModelText = snapshotInputs.joinToString("\n") { it.first + "\n" + it.second }
            assertTrue("BEGIN_SENTINEL_001 必须进入模型输入（实际输入次数=${snapshotInputs.size}）", allModelText.contains("BEGIN_SENTINEL_001"))
            assertTrue("MIDDLE_SENTINEL_002 中段哨兵必须进入模型输入（实际输入次数=${snapshotInputs.size}，总输入字数=${allModelText.length}）", allModelText.contains("MIDDLE_SENTINEL_002"))
            assertTrue("END_SENTINEL_003 必须进入模型输入", allModelText.contains("END_SENTINEL_003"))
            assertFalse("任何压缩/预热模型输入都不得再包含首尾截断省略标记", allModelText.contains("中间较早的冗余记录已省略"))

            val partCalls = snapshotInputs.count { it.first.contains("连续片段要点提炼") }
            assertTrue("超长对话正式压缩必须执行连续分片要点调用（至少 2 次），实际=$partCalls", partCalls >= 2)

            val newLeaf = db.conversationDao().get(cid)!!.currentLeafId!!
            val ckRoot = reconstructPath(db.messageDao().getByConversation(cid), newLeaf).first { it.content.startsWith("上下文压缩检查点") }
            assertTrue("最终写入检查点的摘要也应包含中段事实哨兵", ckRoot.content.substringBefore("<recent-context>").contains("MIDDLE_SENTINEL_002"))
            assertTrue("检查点 recent-context 块存在", ckRoot.content.contains("<recent-context>"))
            jobs.forEach { it.cancelAndJoin() }
        } finally {
            vm?.let { v ->
                v.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            }
            collectScope?.coroutineContext?.get(Job)?.let { j -> j.cancelAndJoin() }
            scope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t55_2_onlyCompleteCoverageMatchingStrategyPrewarmCacheCanBeUsedDirectly() = runBlocking {
        val samplePath = listOf(
            MessageEntity("p1", "c", null, MessageRoles.USER, "内容1", createdAt = 1L),
            MessageEntity("p2", "c", "p1", MessageRoles.ASSISTANT, "内容2", createdAt = 2L),
        )
        val good = PrewarmedSummary("摘要", samplePath.map { it.id }, transcriptSourceHash(samplePath), CURRENT_SUMMARY_POLICY_VERSION, true)
        assertTrue("完整覆盖且哈希/版本一致时应可复用", canReusePrewarmedSummary(good, samplePath))
        assertFalse("completeCoverage=false 的不完整预热结果不得直接成为最终摘要", canReusePrewarmedSummary(good.copy(completeCoverage = false), samplePath))
        assertFalse("策略版本不一致不得复用", canReusePrewarmedSummary(good.copy(strategyVersion = CURRENT_SUMMARY_POLICY_VERSION - 1), samplePath))
        assertFalse("源内容哈希不一致不得复用", canReusePrewarmedSummary(good.copy(sourceHash = "wrong-hash"), samplePath))
        assertFalse("覆盖消息 ID 范围不完整不得复用", canReusePrewarmedSummary(good.copy(coveredMessageIds = listOf("p1")), samplePath))
        assertFalse("空条目不得复用", canReusePrewarmedSummary(null, samplePath))

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var vm: ChatViewModel? = null
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            container.settingsStore.setContextWindowTokens(32_000)
            container.settingsStore.setPrewarmSummaryEnabled(true)
            withTimeout(5_000) { container.settingsStore.prewarmSummaryEnabled.first { it } }

            val summaryField = ChatViewModel::class.java.getDeclaredField("prewarmedSummary").apply { isAccessible = true }
            val entryField = ChatViewModel::class.java.getDeclaredField("prewarmedEntry").apply { isAccessible = true }
            val doneKeyField = ChatViewModel::class.java.getDeclaredField("prewarmDoneKey").apply { isAccessible = true }

            // Positive: real prewarm on single-chunk short path -> complete metadata -> reused on blank focus.
            val (cid1, oldLeaf1) = seedLongConversation(container, count = 6, perMessageChars = 120, withSentinels = false, promptTokens = 30_000)
            val inputs1 = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val vm1 = ChatViewModel(container, cid1, fresh = false, coordinatorOverride = newRecordingCoordinator(container, scope, inputs1))
            val cj1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm1.path.collect {} }
                launch { vm1.conversation.collect {} }
            }
            try {
                withTimeout(10_000) { while (summaryField.get(vm1) == null || doneKeyField.get(vm1) == null) delay(60) }
                summaryField.set(vm1, "COMPLETE_PREWARM_CACHE_REUSED")
                compactAndAwait(container, cid1, vm1, oldLeaf1)
                val leaf1 = db.conversationDao().get(cid1)!!.currentLeafId!!
                val ck1 = reconstructPath(db.messageDao().getByConversation(cid1), leaf1).first { it.content.startsWith("上下文压缩检查点") }
                assertTrue("完整覆盖的预热缓存允许直接复用", ck1.content.contains("COMPLETE_PREWARM_CACHE_REUSED"))
            } finally {
                cj1.cancelAndJoin()
                vm1.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            }

            // Negative: cache entry explicitly incomplete / partial coverage -> must NOT be used even if doneKey matches.
            val (cid2, oldLeaf2) = seedLongConversation(container, count = 6, perMessageChars = 120, withSentinels = false, promptTokens = 30_000)
            val inputs2 = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val vm2 = ChatViewModel(container, cid2, fresh = false, coordinatorOverride = newRecordingCoordinator(container, scope, inputs2))
            vm = vm2
            val cj2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm2.path.collect {} }
                launch { vm2.conversation.collect {} }
            }
            try {
                withTimeout(10_000) { while (summaryField.get(vm2) == null || doneKeyField.get(vm2) == null) delay(60) }
                entryField.set(
                    vm2,
                    PrewarmedSummary(
                        text = "PARTIAL_PREWARM_SENTINEL_MUST_NOT_APPEAR",
                        coveredMessageIds = listOf("only-one-id"),
                        sourceHash = "stale-hash",
                        strategyVersion = 0,
                        completeCoverage = false,
                    ),
                )
                summaryField.set(vm2, "PARTIAL_PREWARM_SENTINEL_MUST_NOT_APPEAR")
                val callsBefore = inputs2.size
                compactAndAwait(container, cid2, vm2, oldLeaf2)
                val leaf2 = db.conversationDao().get(cid2)!!.currentLeafId!!
                val ck2 = reconstructPath(db.messageDao().getByConversation(cid2), leaf2).first { it.content.startsWith("上下文压缩检查点") }
                assertFalse("不完整的预热缓存绝不能被正式压缩当作最终摘要使用", ck2.content.contains("PARTIAL_PREWARM_SENTINEL_MUST_NOT_APPEAR"))
                assertTrue("拒绝复用不完整缓存后应重新调用模型生成完整摘要", inputs2.size > callsBefore)
            } finally {
                cj2.cancelAndJoin()
                vm2.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            }
        } finally {
            vm?.let { v -> v.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() } }
            scope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t55_3_singleChunkPrewarmRunsOnceWithFullInputAndCoverageMetadata() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var vm: ChatViewModel? = null
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            container.settingsStore.setContextWindowTokens(32_000)
            container.settingsStore.setPrewarmSummaryEnabled(true)
            withTimeout(5_000) { container.settingsStore.prewarmSummaryEnabled.first { it } }

            val (cid, _) = seedLongConversation(container, count = 6, perMessageChars = 500, withSentinels = true, promptTokens = 30_000)
            // Note withSentinels=true on 6 messages puts END sentinel in last message, no BEGIN loss; check prewarm full input.
            val inputs = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val viewModel = ChatViewModel(container, cid, fresh = false, coordinatorOverride = newRecordingCoordinator(container, scope, inputs))
            vm = viewModel
            val cj = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { viewModel.path.collect {} }
                launch { viewModel.conversation.collect {} }
            }
            try {
                val summaryField = ChatViewModel::class.java.getDeclaredField("prewarmedSummary").apply { isAccessible = true }
                withTimeout(10_000) { while (summaryField.get(viewModel) == null) delay(60) }
                assertEquals("单分片短路径预热只发起一次摘要模型调用", 1, inputs.size)
                assertTrue("单分片预热输入应包含结尾哨兵且无截断省略", inputs.first().second.contains("END_SENTINEL_003"))
                val entryField = ChatViewModel::class.java.getDeclaredField("prewarmedEntry").apply { isAccessible = true }
                val entry = entryField.get(viewModel) as? PrewarmedSummary
                assertNotNull("预热完成后必须记录 PrewarmedSummary 覆盖元数据", entry)
                assertTrue(entry!!.completeCoverage)
                assertEquals(CURRENT_SUMMARY_POLICY_VERSION, entry.strategyVersion)
            } finally {
                cj.cancelAndJoin()
            }
        } finally {
            vm?.let { v -> v.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() } }
            scope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            runCatching { db.close() }
        }
    }
}
