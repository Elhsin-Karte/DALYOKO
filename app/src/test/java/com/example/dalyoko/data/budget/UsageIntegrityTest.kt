package com.example.dalyoko.data.budget

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class UsageIntegrityTest {
    private val rule = PriceRule(
        ruleId = "test", providerMatch = "ANTHROPIC", modelPattern = "test",
        cacheHitMicrosPerMillion = 1_000_000, cacheMissMicrosPerMillion = 2_000_000,
        cacheWriteMicrosPerMillion = 5_000_000, outputMicrosPerMillion = 10_000_000,
    )
    private val store = InMemoryBudgetStore()
    private val gate = BudgetGate(store, { BudgetGateConfig(BudgetLimits(), PriceCatalog(customRules = listOf(rule))) })
    private val messages = listOf(AgentMessage(AgentRole.USER, "test"))

    private suspend fun stream(start: String, end: String): String? = MockWebServer().use { server ->
        server.start()
        val data = listOf(
            """{"type":"message_start","message":{$start}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}$end}""",
            """{"type":"message_stop"}""",
        ).joinToString("") { "data: $it\n\n" }
        server.enqueue(MockResponse().setBody(data))
        val response = AnthropicApi(OkHttpClient(), server.url("/"), gate)
            .completeWithToolsStreaming("synthetic", "test", messages, emptyList()) {}
        assertEquals("ok", response.content)
        response.usageJson
    }

    @Test fun absentUsageDoesNotInventFreeResponse() = runBlocking {
        assertNull(stream("", ""))
        val row = store.getAllEntries().single()
        assertEquals(SettlementStates.PENDING_REVIEW, row.settlementState)
        assertTrue(row.reservedCostMicros > 0)
        assertEquals(ReservationStatuses.ACTIVE, store.getReservation(row.attemptId)?.status)
    }

    @Test fun firstEventOutputIsNotFinalUsage() = runBlocking {
        assertNull(stream(""""usage":{"input_tokens":12,"output_tokens":1}""", ""))
        assertEquals(SettlementStates.PENDING_REVIEW, store.getAllEntries().single().settlementState)
    }

    @Test fun malformedCacheDoesNotTurnIntoZero() = runBlocking {
        assertNull(stream(""""usage":{"input_tokens":12,"cache_read_input_tokens":"bad"}""", """, "usage":{"output_tokens":2}"""))
    }

    @Test fun cachedInputIsIncludedInBothDisplayAndBillExactlyOnce() = runBlocking {
        val result = stream(""""usage":{"input_tokens":12,"cache_read_input_tokens":40,"cache_creation_input_tokens":5}""", """, "usage":{"output_tokens":2}""")!!
        val usage = kotlinx.serialization.json.Json.parseToJsonElement(result) as kotlinx.serialization.json.JsonObject
        assertEquals("57", usage["prompt_tokens"].toString())
        assertEquals("59", usage["total_tokens"].toString())
        val row = store.getAllEntries().single()
        assertEquals(57L, row.promptTokens)
        assertEquals(109L, row.settledCostMicros)
    }

    @Test fun incompleteOrContradictoryReceiptsStayPending() = runBlocking {
        gate.withAttempt("https://test.invalid/", "test.invalid", "ANTHROPIC", "test", messages, emptyList(), 100) {
            AttemptResult("ok", """{"completion_tokens":0}""")
        }
        val entry = store.getAllEntries().single()
        assertEquals(SettlementStates.PENDING_REVIEW, entry.settlementState)
        for (bad in listOf(
            """{"prompt_tokens":100}""", """{"output_tokens":2}""", """{"input_tokens":1}""",
            """{"prompt_tokens":10,"completion_tokens":2,"prompt_cache_hit_tokens":20}""",
            """{"prompt_tokens":10,"completion_tokens":2,"prompt_cache_hit_tokens":5,"prompt_cache_miss_tokens":1}""",
            """{"prompt_tokens":10,"completion_tokens":2,"completion_tokens_details":{"reasoning_tokens":3}}""",
            """{"input_tokens":9223372036854775807,"output_tokens":2,"cache_read_input_tokens":1}""",
            """{"prompt_tokens":9223372036854775807,"completion_tokens":0}""",
        )) {
            assertFalse(bad, gate.reconcileAttempt(entry.attemptId, bad))
            assertEquals(ReservationStatuses.ACTIVE, store.getReservation(entry.attemptId)?.status)
        }
        assertTrue(gate.reconcileAttempt(entry.attemptId, """{"prompt_tokens":10,"completion_tokens":0}"""))
    }

    @Test fun tooLargeTopUpDoesNotCorruptPool(): Unit = runBlocking {
        val original = gate.addPoolBudget("test", 1L)
        assertTrue(runCatching { gate.addPoolBudget("test", Long.MAX_VALUE) }.isFailure)
        assertEquals(original, store.getPool("test")!!.limitMicros)
    }

    @Test fun extremeUsageDoesNotLoseTheReply(): Unit = runBlocking {
        val text = gate.withAttempt("https://test.invalid/", "test.invalid", "ANTHROPIC", "test", messages, emptyList(), 100) {
            AttemptResult("received", """{"prompt_tokens":9223372036854775807,"completion_tokens":0}""")
        }
        assertEquals("received", text)
        assertEquals(SettlementStates.PENDING_REVIEW, store.getAllEntries().single().settlementState)
    }

    private val strict = BudgetGate(store, { BudgetGateConfig(BudgetLimits(strictMode = true), PriceCatalog(customRules = listOf(rule.copy(providerMatch = "localhost")))) })

    @Test fun strictModeStopsBeforeDocumentUpload(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"id":"file-test"}"""))
            val file = java.io.File.createTempFile("budget", ".txt")
            try {
                file.writeText("synthetic")
                val api = com.example.dalyoko.data.DeepSeekApi(OkHttpClient(), server.url("/"), budgetGate = strict)
                val error = runCatching { api.uploadDocument("test", file, "test.txt") }.exceptionOrNull()
                assertEquals(0, server.requestCount)
                assertEquals("NO_UPPER_BOUND_STRICT", (error as? BudgetExceededException)?.reasonCode)
                val regular = com.example.dalyoko.data.DeepSeekApi(OkHttpClient(), server.url("/"), budgetGate = gate)
                assertEquals("file-test", regular.uploadDocument("test", file, "test.txt"))
                assertEquals(1, server.requestCount)
            } finally { file.delete() }
        }
    }

    @Test fun strictModeStopsRemoteFileAndImageBeforeModelCall(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = com.example.dalyoko.data.DeepSeekApi(OkHttpClient(), server.url("/"), budgetGate = strict)
            for (block in listOf("""{"type":"file","file_id":"old-file"}""", """{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}""")) {
                server.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
                val msg = messages.single().copy(contentBlocks = kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.Json.parseToJsonElement(block))))
                val error = runCatching { api.completeWithToolsStreaming("test", "test", listOf(msg), emptyList()) {} }.exceptionOrNull()
                assertEquals(0, server.requestCount)
                assertEquals("NO_UPPER_BOUND_STRICT", (error as? BudgetExceededException)?.reasonCode)
                assertTrue(store.getAllEntries().isEmpty())
            }
        }
    }

    @Test fun inputReservationCoversMostExpensiveCacheBucket() {
        assertEquals(500L, PriceCalculator.inputUpperCnyMicros(rule, 100L))
    }
}
