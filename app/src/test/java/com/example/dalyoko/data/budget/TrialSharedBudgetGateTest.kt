package com.example.dalyoko.data.budget

import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.Before
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class TrialSharedBudgetGateTest {
    private lateinit var server: MockWebServer
    private val day = "2026-12-27"

    private val testRule = PriceRule(
        ruleId = "sim-fixed-trial", providerMatch = "", modelPattern = "sim-model*",
        currency = "CNY", effectiveFrom = "2026-01-01",
        cacheHitMicrosPerMillion = 1_000_000L, cacheMissMicrosPerMillion = 10_000_000L,
        cacheWriteMicrosPerMillion = 10_000_000L, outputMicrosPerMillion = 20_000_000L,
        fxRateToCny = "1", isCustom = true,
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun makeGate(store: BudgetStore): BudgetGate = BudgetGate(
        store = store,
        configProvider = {
            BudgetGateConfig(
                BudgetLimits(dailyLimitMicros = 500_000_000L, taskLimitMicros = 100_000_000L, taskMaxRequests = 40),
                PriceCatalog(customRules = listOf(testRule.copy(providerMatch = server.url("/").host)), fxDate = day),
            )
        },
        dayKeyProvider = { day },
    )

    private fun sseBody(): String =
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":200,\"completion_tokens\":5,\"total_tokens\":205}}\n\n" +
            "data: [DONE]\n\n"

    @Test
    fun twoBranchesShareSamePoolKeyAndBudgetExhaustionBlocksFurtherHttp() = runBlocking {
        val store = InMemoryBudgetStore()
        val poolKey = "trial:shared-pool-1"
        store.insertPoolIgnore(BudgetPoolEntity(poolKey, limitMicros = 50_000_000L, maxRequests = 2, createdAt = 1L, updatedAt = 1L))
        val gate = makeGate(store)
        val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.OPENAI_COMPAT, gate)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseBody()))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseBody()))

        suspend fun callAs(runId: String) {
            withContext(AttemptContextElement(AttemptMeta(
                poolKey = poolKey, runId = runId, conversationId = "c-$runId", workspaceKey = "default",
                kind = AttemptKinds.MAIN, providerProfileId = "sim", providerLabel = "模拟", providerType = "OPENAI_COMPAT",
                poolLimitMicros = 50_000_000L, poolMaxRequests = 2,
            ))) {
                api.completeWithToolsStreaming("sk-fake", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "试做任务 $runId")), emptyList(), onDelta = {})
            }
        }

        callAs("run-branch-A")
        callAs("run-branch-B")
        assertEquals(2, server.requestCount)

        try {
            callAs("run-branch-B-extra")
            fail("expected BudgetExceededException on third shared request")
        } catch (e: BudgetExceededException) {
            assertTrue(e.message.orEmpty().isNotEmpty())
        }
        assertEquals("third request must not leave device", 2, server.requestCount)

        val entries = store.getEntriesByPool(poolKey)
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.poolKey == poolKey })
        assertEquals(setOf("run-branch-A", "run-branch-B"), entries.mapNotNull { it.runId }.toSet())
        val costA = entries.filter { it.runId == "run-branch-A" }.sumOf { it.settledCostMicros ?: it.reservedCostMicros }
        val costB = entries.filter { it.runId == "run-branch-B" }.sumOf { it.settledCostMicros ?: it.reservedCostMicros }
        assertTrue(costA > 0L && costB > 0L)
    }

    @Test
    fun sharedAmountBudgetCapBlocksSecondRequestBeforeHttp() = runBlocking {
        val store = InMemoryBudgetStore()
        val poolKey = "trial:shared-amount-cap"
        store.insertPoolIgnore(BudgetPoolEntity(poolKey, limitMicros = 50_000_000L, maxRequests = 50, createdAt = 1L, updatedAt = 1L))
        val gate = makeGate(store)
        val client = OkHttpClient.Builder().readTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build()
        val api = DeepSeekApi(client, server.url("/"), WireDialect.OPENAI_COMPAT, gate)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseBody()))

        suspend fun callBig(runId: String) {
            withContext(AttemptContextElement(AttemptMeta(
                poolKey = poolKey, runId = runId, conversationId = "c", workspaceKey = "default",
                kind = AttemptKinds.MAIN, providerProfileId = "sim", providerLabel = "模拟", providerType = "OPENAI_COMPAT",
            ))) {
                api.completeWithToolsStreaming("sk-fake", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "正常问题")), emptyList(), onDelta = {})
            }
        }

        callBig("branch-A")
        assertEquals(1, server.requestCount)
        val firstUsed = store.sumOccupiedByPool(poolKey)
        assertTrue(firstUsed > 0L)
        store.updatePoolLimit(poolKey, firstUsed + 50L, 50, System.currentTimeMillis())

        try {
            callBig("branch-B")
            fail("expected BudgetExceededException when shared pool remaining is 50 micros")
        } catch (e: BudgetExceededException) {
            assertTrue(e.message.orEmpty().isNotEmpty())
        }
        assertEquals("second request must not leave device when shared budget exhausted", 1, server.requestCount)
    }
}
