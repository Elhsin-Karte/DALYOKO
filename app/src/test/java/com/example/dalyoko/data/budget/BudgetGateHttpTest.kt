package com.example.dalyoko.data.budget

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class BudgetGateHttpTest {
    private lateinit var server: MockWebServer
    private val day = "2026-12-26"

    private val testRule = PriceRule(
        ruleId = "sim-fixed-v1",
        providerMatch = "*", // overridden via matchesProvider? use host below
        modelPattern = "sim-model*",
        currency = "CNY",
        effectiveFrom = "2026-01-01",
        cacheHitMicrosPerMillion = 1_000_000L, // ¥1/M cache hit
        cacheMissMicrosPerMillion = 10_000_000L, // ¥10/M cache miss
        cacheWriteMicrosPerMillion = 10_000_000L,
        outputMicrosPerMillion = 20_000_000L, // ¥20/M output
        fxRateToCny = "1",
        isCustom = true,
    ).copy(providerMatch = "")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun gate(
        store: BudgetStore = InMemoryBudgetStore(),
        limits: BudgetLimits = BudgetLimits(dailyLimitMicros = 50_000_000L, taskLimitMicros = 10_000_000L, taskMaxRequests = 40),
        customRules: List<PriceRule> = listOf(testRule.copy(providerMatch = server.url("/").host)),
    ): BudgetGate = BudgetGate(
        store = store,
        configProvider = { BudgetGateConfig(limits, PriceCatalog(customRules = customRules, fxDate = day)) },
        dayKeyProvider = { day },
    )

    private fun meta(poolKey: String = "pool-1", kind: String = AttemptKinds.MAIN, profileId: String = "sim") =
        AttemptMeta(
            poolKey = poolKey, runId = "r-1", conversationId = "c-1", workspaceKey = "default",
            kind = kind, providerProfileId = profileId, providerLabel = "模拟", providerType = "OPENAI_COMPAT",
        )

    private fun sse(usageJson: String?, finishReason: String? = "stop", done: Boolean = true): String {
        val fr = finishReason?.let { "\"$it\"" } ?: "null"
        val u = usageJson?.let { ",\"usage\":$it" } ?: ""
        return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":$fr}]$u}\n\n" +
            (if (done) "data: [DONE]\n\n" else "")
    }

    @Test
    fun concurrentContentionForSingleRequestBudgetAtMostOneGoesOut() = runBlocking {
        val store = InMemoryBudgetStore()
        // One request with tiny output costs ~ (input*10 + 64*20) micros << pool limit for one but set pool so only 1 fits.
        val g = gate(store, limits = BudgetLimits(dailyLimitMicros = 100_000_000L, taskLimitMicros = 3_000L, taskMaxRequests = 10))
        // Adjust limit precisely after first estimate? Use two concurrent withAttempt with tiny limit:
        // Better: use default task limit via poolLimitMicros = exact cost of 1 reserved request.
        val preview = g.previewEstimate(
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(), model = "sim-model-1", providerProfileId = "sim", host = server.url("/").host,
            providerType = "OPENAI_COMPAT", defaultMaxTokens = 64,
        )
        val singleReserve = preview.highCnyMicros!!
        val tightGate = gate(store, limits = BudgetLimits(dailyLimitMicros = singleReserve, taskLimitMicros = singleReserve, taskMaxRequests = 10))
        val api = DeepSeekApi(server.url("/").host.let { okhttp3.OkHttpClient() }, server.url("/"), WireDialect.DEEPSEEK, tightGate)
        server.enqueue(MockResponse().setResponseCode(200).setBody(sse("""{"prompt_tokens":10,"completion_tokens":5}""")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(sse("""{"prompt_tokens":10,"completion_tokens":5}""")))

        val results = coroutineScope {
            val jobs = (1..2).map {
                async {
                    runCatching {
                        withContext(AttemptContextElement(meta(poolKey = "contend"))) {
                            api.completeWithToolsStreaming("key", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()) {}
                        }
                    }
                }
            }
            jobs.map { it.await() }
        }
        val okCount = results.count { it.isSuccess }
        val budgetErrCount = results.count { it.exceptionOrNull() is BudgetExceededException }
        assertEquals(1, okCount)
        assertEquals(1, budgetErrCount)
        assertEquals(1, server.requestCount)
        val entries = store.getAllEntries()
        assertEquals(1, entries.size)
        assertEquals(SettlementStates.SETTLED, entries[0].settlementState)
        Unit
    }

    @Test
    fun compatRetryCreatesLinkedAttemptAndSendsMaxTokens() = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        val api = DeepSeekApi(okhttp3.OkHttpClient(), server.url("/"), WireDialect.OPENAI_COMPAT, g)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unknown parameter: stream_options"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(sse("""{"prompt_tokens":1000,"completion_tokens":100,"prompt_cache_hit_tokens":600,"prompt_cache_miss_tokens":400}""")))

        val response = withContext(AttemptContextElement(meta(poolKey = "retry-pool", kind = AttemptKinds.MAIN))) {
            api.completeWithToolsStreaming("key", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "你好")), emptyList(), thinking = "off") {}
        }
        assertEquals("hi", response.content)
        assertEquals(2, server.requestCount)
        val firstBody = server.takeRequest().body.readUtf8()
        val body2 = server.takeRequest().body.readUtf8()
        assertTrue(firstBody.contains("\"max_tokens\""))
        assertTrue(body2.contains("\"max_tokens\""))

        val entries = store.getAllEntries().sortedBy { it.createdAt }
        assertEquals(2, entries.size)
        val first = entries[0]
        val second = entries[1]
        assertEquals(SettlementStates.RELEASED, first.settlementState)
        assertEquals(0L, first.settledCostMicros)
        assertEquals("sim-model-1", first.model)
        assertEquals(SettlementStates.SETTLED, second.settlementState)
        assertEquals(AttemptKinds.COMPAT_RETRY, second.kind)
        assertEquals(first.logicalRequestId, second.logicalRequestId)
        assertEquals(first.attemptId, second.parentAttemptId)
        assertEquals(first.poolKey, second.poolKey)
        // Expected cost: 400 miss * ¥10/M = 4_000 micros + 600 hit * ¥1/M = 600 micros + 100 out * ¥20/M = 2_000 micros = 6_600.
        assertEquals(6_600L, second.settledCostMicros)
        Unit
    }

    @Test
    fun truncatedStreamAndCancellationStayPendingReviewAndHoldBudget() = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        val api = DeepSeekApi(okhttp3.OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, g)
        // Truncated EOF without [DONE] or finish_reason.
        server.enqueue(MockResponse().setResponseCode(200).setBody("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"part\"}}]}\n\n"))
        runCatching {
            withContext(AttemptContextElement(meta(poolKey = "cut-pool"))) {
                api.completeWithToolsStreaming("key", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), thinking = "off") {}
            }
        }
        var entries = store.getAllEntries()
        assertEquals(1, entries.size)
        assertEquals(SettlementStates.PENDING_REVIEW, entries[0].settlementState)
        assertTrue(store.sumOccupiedByPool("cut-pool") >= entries[0].reservedCostMicros && entries[0].reservedCostMicros > 0)

        // Timeout while server trickles body -> coroutine cancellation.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(sse("""{"prompt_tokens":50,"completion_tokens":20}"""))
                .throttleBody(2, 500, TimeUnit.MILLISECONDS),
        )
        runCatching {
            withContext(AttemptContextElement(meta(poolKey = "cut-pool"))) {
                withTimeout(120) {
                    api.completeWithToolsStreaming("key", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), thinking = "off") {}
                }
            }
        }
        entries = store.getAllEntries().sortedBy { it.createdAt }
        assertEquals(2, entries.size)
        assertEquals(SettlementStates.PENDING_REVIEW, entries[1].settlementState)
        val poolSummary = g.getPoolSummary("cut-pool")
        assertEquals(0L, poolSummary.settledMicros)
        assertTrue(poolSummary.reservedMicros + poolSummary.pendingMicros > 0L)
        Unit
    }

    @Test
    fun subagentTimeoutAndMissingUsageAndDuplicateReceiptIdempotency() = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        // Subagent timeout simulated by block suspending past withTimeout.
        val r = runCatching {
            withContext(AttemptContextElement(meta(poolKey = "shared", kind = AttemptKinds.SUBAGENT))) {
                withTimeout(80) {
                    g.withAttempt(
                        baseUrl = server.url("/").toString(), host = server.url("/").host, providerType = "OPENAI_COMPAT",
                        model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "子任务")), tools = emptyList(),
                        defaultMaxTokens = 100, minOutputTokens = 10,
                    ) {
                        delay(5_000)
                        AttemptResult("done", """{"prompt_tokens":100,"completion_tokens":10}""")
                    }
                }
            }
        }
        assertTrue(r.exceptionOrNull() != null)
        var row = store.getAllEntries().single()
        assertEquals(SettlementStates.PENDING_REVIEW, row.settlementState)
        assertEquals(AttemptKinds.SUBAGENT, row.kind)
        assertTrue(row.parentAttemptId!!.isNotBlank())

        // Reconcile missing-usage entry idempotently with duplicate receipts.
        val ok = g.reconcileAttempt(row.attemptId, """{"prompt_tokens":100,"completion_tokens":10}""")
        assertTrue(ok)
        val afterFirst = store.getEntry(row.attemptId)!!
        assertEquals(SettlementStates.SETTLED, afterFirst.settlementState)
        assertEquals(1_200L, afterFirst.settledCostMicros)
        assertTrue(g.reconcileAttempt(row.attemptId, """{"prompt_tokens":9999,"completion_tokens":999}""").not())
        assertEquals(1_200L, store.getEntry(row.attemptId)!!.settledCostMicros)
        Unit
    }

    @Test
    fun anthropicCacheTokensAndPermitMaxTokensAreRecorded() = runBlocking {
        val store = InMemoryBudgetStore()
        val antRule = testRule.copy(providerMatch = server.url("/").host, modelPattern = "claude*")
        val g = BudgetGate(
            store,
            configProvider = { BudgetGateConfig(BudgetLimits(), PriceCatalog(customRules = listOf(antRule), fxDate = day)) },
            dayKeyProvider = { day },
        )
        val api = AnthropicApi(okhttp3.OkHttpClient(), server.url("/"), g)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":120,\"output_tokens\":1,\"cache_read_input_tokens\":800,\"cache_creation_input_tokens\":100}}}\n\n" +
                    "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                    "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":42}}\n\n" +
                    "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
            ),
        )
        withContext(AttemptContextElement(meta(poolKey = "ant-pool", profileId = "claude-p"))) {
            api.completeWithToolsStreaming("key", "claude-test", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), thinking = "off") {}
        }
        val sent = server.takeRequest().body.readUtf8()
        assertTrue(sent.contains("\"max_tokens\":"))
        val sentMax = Regex("\"max_tokens\":(\\d+)").find(sent)!!.groupValues[1].toInt()
        val row = store.getAllEntries().single()
        assertTrue(sentMax <= row.maxTokensReserved)
        assertEquals(800L, row.cacheHitTokens)
        assertEquals(120L, row.cacheMissTokens)
        assertEquals(100L, row.cacheWriteTokens)
        assertEquals(42L, row.completionTokens)
        // 800*1 + 120*10 + 100*10 + 42*20 = 800 + 1200 + 1000 + 840 = 3840 micros.
        assertEquals(3_840L, row.settledCostMicros)
        Unit
    }

    @Test
    fun unpricedAndStrictModeAndDailyLimit() = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        // Unpriced non-strict -> UNPRICED and settled without fake precision.
        val r = withContext(AttemptContextElement(meta(poolKey = "unpriced-pool", profileId = "other"))) {
            g.withAttempt(
                baseUrl = "https://unknown.example.com/v1", host = "unknown.example.com", providerType = "OPENAI_COMPAT",
                model = "totally-unknown-model", messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                defaultMaxTokens = 100, minOutputTokens = 10,
            ) {
                AttemptResult("ok", """{"prompt_tokens":10,"completion_tokens":5}""")
            }
        }
        assertEquals("ok", r)
        val row = store.getAllEntries().single()
        assertEquals(PricingStatuses.UNPRICED, row.pricingStatus)
        assertEquals(SettlementStates.SETTLED, row.settlementState)

        // Strict mode with unpriced -> blocked before HTTP.
        val strictGate = gate(InMemoryBudgetStore(), limits = BudgetLimits(strictMode = true))
        var httpCalled = 0
        try {
            strictGate.withAttempt(
                baseUrl = "https://unknown.example.com/v1", host = "unknown.example.com", providerType = "OPENAI_COMPAT",
                model = "totally-unknown-model", messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                defaultMaxTokens = 100, minOutputTokens = 10,
            ) {
                httpCalled++
                AttemptResult("never", null)
            }
            fail("strict unpriced should throw")
        } catch (e: BudgetExceededException) {
            assertEquals("UNPRICED_STRICT", e.reasonCode)
        }
        assertEquals(0, httpCalled)

        // Daily limit blocks requests and does not reset when another pool is used.
        val tinyStore = InMemoryBudgetStore()
        val tinyDaily = gate(tinyStore, limits = BudgetLimits(dailyLimitMicros = 100L, taskLimitMicros = 10_000_000L))
        try {
            tinyDaily.withAttempt(
                baseUrl = server.url("/").toString(), host = server.url("/").host, providerType = "OPENAI_COMPAT",
                model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                defaultMaxTokens = 100, minOutputTokens = 10,
            ) { AttemptResult("x", null) }
            fail("daily limit should throw")
        } catch (e: BudgetExceededException) {
            assertEquals("DAILY_LIMIT", e.reasonCode)
        }
        assertEquals(0, tinyStore.getAllEntries().size)

        // Per-pool request count limit enforced independently of money.
        val countStore = InMemoryBudgetStore()
        val countGate = gate(countStore, limits = BudgetLimits(dailyLimitMicros = 100_000_000L, taskLimitMicros = 100_000_000L, taskMaxRequests = 1))
        repeat(2) { idx ->
            try {
                withContext(AttemptContextElement(meta(poolKey = "count-pool"))) {
                    countGate.withAttempt(
                        baseUrl = server.url("/").toString(), host = server.url("/").host, providerType = "OPENAI_COMPAT",
                        model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                        defaultMaxTokens = 100, minOutputTokens = 10,
                    ) { AttemptResult("ok", """{"prompt_tokens":1,"completion_tokens":1}""") }
                }
                if (idx == 1) fail("second request should exceed maxRequests=1")
            } catch (e: BudgetExceededException) {
                assertEquals("MAX_REQUESTS", e.reasonCode)
            }
        }
        assertEquals(1, countStore.countByPool("count-pool"))
    }

    @Test
    fun hundredSyntheticRequestsMatchExpectedLedgerWithUnknownsSeparate() = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store, limits = BudgetLimits(dailyLimitMicros = 500_000_000L, taskLimitMicros = 200_000_000L, taskMaxRequests = 200))
        val usages = (1..100).map { i ->
            when {
                i % 10 == 0 -> null // 10 missing usage -> 待核对
                else -> """{"prompt_tokens":1000,"completion_tokens":$i,"prompt_cache_hit_tokens":${i * 5},"prompt_cache_miss_tokens":${1000 - i * 5}}"""
            }
        }
        usages.forEach { u ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse(u)))
        }
        val api = DeepSeekApi(okhttp3.OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, g)
        val logicalIds = (0 until 100).map { "logical-$it" }
        val responses = mutableListOf<String>()
        for (i in 0 until 100) {
            withContext(AttemptContextElement(meta(poolKey = "hundred", kind = if (i % 7 == 0) AttemptKinds.SUMMARY else AttemptKinds.MAIN).copy(logicalRequestId = logicalIds[i]))) {
                val resp = api.completeWithToolsStreaming("key", "sim-model-1", listOf(AgentMessage(AgentRole.USER, "request $i")), emptyList(), thinking = "off") {}
                responses += resp.content
            }
        }
        assertEquals(100, server.requestCount)
        val all = store.getAllEntries()
        assertEquals(100, all.size)
        assertEquals(100, all.map { it.attemptId }.distinct().size)
        assertEquals(100, all.map { it.logicalRequestId }.toSet().size)

        var expectedSettledSum = 0L
        var expectedPending = 0
        all.forEach { row ->
            assertEquals("sim-model-1", row.model)
            assertNotEquals("", row.attemptId)
            // logical index 0..99 from logicalRequestId
            val idx = row.logicalRequestId.removePrefix("logical-").toInt()
            val u = usages[idx]
            if (u == null) {
                expectedPending++
                assertEquals(SettlementStates.PENDING_REVIEW, row.settlementState)
            } else {
                val parsed = UsageParser.parse(u)!!
                val expected = PriceCalculator.cnyMicros(testRule.copy(providerMatch = server.url("/").host), parsed)
                assertEquals(SettlementStates.SETTLED, row.settlementState)
                assertEquals(expected, row.settledCostMicros)
                assertEquals(parsed.cacheHitTokens, row.cacheHitTokens)
                assertEquals(parsed.cacheMissTokens, row.cacheMissTokens)
                expectedSettledSum += expected
            }
        }
        assertEquals(10, expectedPending)
        assertEquals(expectedSettledSum, all.filter { it.settlementState == SettlementStates.SETTLED }.sumOf { it.settledCostMicros ?: 0L })
        Unit
    }
}
