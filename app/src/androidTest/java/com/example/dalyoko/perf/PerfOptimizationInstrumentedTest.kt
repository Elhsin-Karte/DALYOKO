package com.example.dalyoko.perf

import android.os.Bundle
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.BudgetGateConfig
import com.example.dalyoko.data.budget.BudgetLimits
import com.example.dalyoko.data.budget.BudgetStore
import com.example.dalyoko.data.budget.RoomBudgetStore
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.planTurn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerfOptimizationInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun reportPerf(json: String) {
        val b = Bundle()
        b.putString("perf", json)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
    }

    private fun ledgerRow(
        attemptId: String, dayKey: String, state: String, settled: Long?, reserved: Long, createdAt: Long,
    ) = UsageLedgerEntryEntity(
        attemptId = attemptId, logicalRequestId = "lr-$attemptId", parentAttemptId = null,
        poolKey = "perf-pool", runId = null, conversationId = null, workspaceKey = "default",
        kind = "MAIN", providerProfileId = "deepseek", providerLabel = "DeepSeek",
        baseUrl = "https://api.deepseek.com", endpointHost = "api.deepseek.com", model = "deepseek-flash",
        currency = "CNY", pricingStatus = "PRICED", settlementState = state,
        promptTokens = 100L, cacheHitTokens = 50L, cacheMissTokens = 50L, cacheWriteTokens = 0L,
        completionTokens = 20L, reasoningTokens = 0L, originalAmountMicros = settled,
        settledCostMicros = settled, reservedCostMicros = reserved, maxTokensReserved = 1024,
        dayKey = dayKey, priceSnapshotJson = null, estimateBreakdownJson = null,
        createdAt = createdAt, updatedAt = createdAt, settledAt = if (state == SettlementStates.SETTLED) createdAt else null,
    )

    @Test
    fun previewEstimateUsesSqlDaySumInsteadOfLoadingWholeLedger(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val oldDay = "2020-01-01"
            val base = RoomBudgetStore(db)
            val seedCount = 5_000
            db.withTransaction {
                for (i in 0 until seedCount) {
                    base.insertEntryIgnore(
                        ledgerRow("perf-seed-$i", if (i % 20 == 0) oldDay else today, SettlementStates.SETTLED, 100L, 0L, 1_000L + i),
                    )
                }
            }
            val counting = object : BudgetStore by base {
                var fullTableCalls = 0
                override suspend fun getAllEntries(): List<UsageLedgerEntryEntity> {
                    fullTableCalls++
                    return base.getAllEntries()
                }
            }
            val config = BudgetGateConfig(limits = BudgetLimits(dailyLimitMicros = 20_000_000L))
            val gate = BudgetGate(
                store = counting,
                configProvider = { config },
                dayKeyProvider = { today },
            )
            val msgs = listOf(AgentMessage(AgentRole.USER, "测试预算预览输入内容"))
            val warmup = gate.previewEstimate(msgs, emptyList(), "deepseek-flash", "deepseek", "api.deepseek.com", "DEEPSEEK", 1024, poolKey = null)
            val expectedUsed = (seedCount - ((seedCount + 19) / 20)) * 100L
            assertEquals("previewEstimate 的剩余日预算必须与扣费口径一致", 20_000_000L - expectedUsed, warmup.remainingDailyMicros)

            counting.fullTableCalls = 0
            val runs = 10
            val t0 = android.os.SystemClock.elapsedRealtimeNanos()
            repeat(runs) {
                gate.previewEstimate(msgs, emptyList(), "deepseek-flash", "deepseek", "api.deepseek.com", "DEEPSEEK", 1024, poolKey = null)
            }
            val avgMs = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0 / runs
            reportPerf("""{"metric":"previewEstimateMsWith5000LedgerRows","avgMs":$avgMs,"fullTableCalls":${counting.fullTableCalls}}""")
            assertEquals("预算预览不应把整张账本表拉进内存逐行过滤", 0, counting.fullTableCalls)
        } finally {
            db.close()
        }
    }

    @Test
    fun enqueueDraftLatestRunQueryAvoidsLoadingAllConversationRuns(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val targetCid = "perf-runs-target"
            val otherCids = (0 until 40).map { "perf-other-$it" }
            db.withTransaction {
                db.conversationDao().insert(com.example.dalyoko.data.local.ConversationEntity(targetCid, "基准会话", null, "deepseek-flash", 1L, 1L))
                otherCids.forEach { oc -> db.conversationDao().insert(com.example.dalyoko.data.local.ConversationEntity(oc, "其他会话", null, "deepseek-flash", 1L, 1L)) }
                for (i in 0 until 8_000) {
                    val cid = if (i < 2_000) targetCid else otherCids[i % otherCids.size]
                    db.agentRunDao().insert(
                        AgentRunEntity("run-$i", cid, "msg-$i", RunStatuses.COMPLETED, null, "deepseek-flash", 10_000L + i, 10_100L + i, true),
                    )
                }
            }
            val latest = db.agentRunDao().getLatestForConversation(targetCid)
            assertNotNull(latest)
            assertEquals("run-1999", latest!!.id)

            // Warmup
            repeat(5) { db.agentRunDao().getLatestForConversation(targetCid) }
            val n = 50
            val q0 = android.os.SystemClock.elapsedRealtimeNanos()
            repeat(n) { db.agentRunDao().getLatestForConversation(targetCid) }
            val sqlAvgUs = (android.os.SystemClock.elapsedRealtimeNanos() - q0) / 1_000.0 / n

            val full0 = android.os.SystemClock.elapsedRealtimeNanos()
            repeat(n) {
                db.agentRunDao().observeAll().first().filter { it.conversationId == targetCid }.maxByOrNull { it.startedAt }
            }
            val fullAvgUs = (android.os.SystemClock.elapsedRealtimeNanos() - full0) / 1_000.0 / n
            reportPerf("""{"metric":"latestRunLookupUs","indexedSqlAvgUs":$sqlAvgUs,"fullTableScanAvgUs":$fullAvgUs,"speedup":${fullAvgUs / sqlAvgUs}}""")
        } finally {
            db.close()
        }
    }

    @Test
    fun streamingDeltaUiStateUpdatesAreThrottledWithoutLosingFinalText(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "stream-throttle-${UUID.randomUUID().toString().take(8)}"
        val count = 30
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        val expectedFull = (0 until count).joinToString("") { "片段$it-" }
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    for (i in 0 until count) {
                        onDelta(ModelStreamDelta("片段$i-", ""))
                        delay(15)
                    }
                    return ModelResponse(expectedFull)
                }
            }
            val coordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> provider },
                loadKey = { "synthetic-offline-key" },
                tools = { emptyList() },
            )
            val seen = mutableListOf<String>()
            val collectJob = scope.launch {
                coordinator.tasks.map { it[cid]?.streamingContent.orEmpty() }
                    .filter { it.isNotEmpty() }
                    .distinctUntilChanged()
                    .collect { seen += it }
            }
            val plan = planTurn(cid, null, emptyList(), emptyList(), "流式节流测试", emptyList(), "mock", "auto", false)
            assertTrue(coordinator.start(plan))
            withTimeout(15_000) {
                while (coordinator.busy(cid)) delay(30)
            }
            delay(200)
            collectJob.cancelAndJoin()
            val msgs = db.messageDao().getByConversation(cid)
            val finalAssistant = msgs.lastOrNull { it.role == com.example.dalyoko.data.local.MessageRoles.ASSISTANT }
            reportPerf("""{"metric":"streamUiEmissionsFor30DeltasOver450ms","emissions":${seen.size}}""")
            assertEquals("流式节流绝不能丢字", expectedFull, finalAssistant?.content)
            assertTrue("30 次相隔约 15ms 的流式增量应合并 UI 快照更新（实测发射 ${seen.size} 次，旧逻辑约 30 次）", seen.size in 2..10)
        } finally {
            scope.cancel()
            container.settingsStore.setDemoMode(prevDemo)
            db.close()
        }
    }
}
