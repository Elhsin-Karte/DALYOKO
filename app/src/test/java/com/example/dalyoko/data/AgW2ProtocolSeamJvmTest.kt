package com.example.dalyoko.data

import com.example.dalyoko.data.budget.AttemptContextElement
import com.example.dalyoko.data.budget.AttemptMeta
import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.BudgetGateConfig
import com.example.dalyoko.data.budget.BudgetLimits
import com.example.dalyoko.data.budget.InMemoryBudgetStore
import com.example.dalyoko.data.budget.PriceCatalog
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.harness.AgentEngine
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.AgentStopReason
import com.example.dalyoko.harness.ApprovalHandler
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.Tool
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolRegistry
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.harness.ToolSpec
import com.example.dalyoko.harness.WebFetchTool
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgW2ProtocolSeamJvmTest {

    @Test
    fun toolMessagesCarryStructuredErrorAndDurationMetadata(): Unit = runBlocking {
        var step = 0
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                step++
                return if (step == 1) {
                    ModelResponse(content = "", toolCalls = listOf(ToolCall("c_ok", "ok_tool", "{}"), ToolCall("c_err", "err_tool", "{}")))
                } else {
                    ModelResponse(content = "done")
                }
            }
        }
        val okTool = object : Tool {
            override val spec = ToolSpec("ok_tool", "ok", """{"type":"object"}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String = "ERROR: log file content that is not an error"
        }
        val errTool = object : Tool {
            override val spec = ToolSpec("err_tool", "err", """{"type":"object"}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String = throw IllegalStateException("磁盘读取失败")
        }
        val emitted = mutableListOf<AgentMessage>()
        val r = AgentEngine(provider, ToolRegistry(listOf(okTool, errTool)), ApprovalHandler { _, _ -> true }).run(
            listOf(AgentMessage(AgentRole.USER, "go")),
            onMessage = { emitted += it },
        )
        assertEquals(AgentStopReason.COMPLETED, r.stopReason)
        val tools = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(2, tools.size)
        assertEquals(false, tools[0].toolIsError)
        assertNotNull(tools[0].toolDurationMs)
        assertTrue(tools[0].toolDurationMs!! >= 0L)
        assertEquals(true, tools[1].toolIsError)
        assertNotNull(tools[1].toolDurationMs)
        assertTrue(tools[1].content.contains("磁盘读取失败"))
    }

    @Test
    fun anthropicBudgetAttemptForwardsLogicalAndParentRequestIds(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n" +
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n" +
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val rule = PriceRule(
                ruleId = "r1", providerMatch = "*", modelPattern = "*", currency = "CNY", effectiveFrom = "2026-01-01",
                cacheHitMicrosPerMillion = 1_000_000L, cacheMissMicrosPerMillion = 10_000_000L, cacheWriteMicrosPerMillion = 10_000_000L,
                outputMicrosPerMillion = 20_000_000L, fxRateToCny = "1", isCustom = true,
            )
            val store = InMemoryBudgetStore()
            val gate = BudgetGate(
                store = store,
                configProvider = { BudgetGateConfig(BudgetLimits(), PriceCatalog(customRules = listOf(rule), fxDate = "2026-12-31")) },
                dayKeyProvider = { "2026-12-31" },
            )
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"), budgetGate = gate)
            val meta = AttemptMeta(
                poolKey = "pool-corr", kind = "MAIN", providerProfileId = "prof-x", providerLabel = "p", providerType = "ANTHROPIC",
                logicalRequestId = "logical-ag-123", parentAttemptId = "parent-ag-999",
            )
            withContext(AttemptContextElement(meta)) {
                api.completeWithToolsStreaming("sk-test", "claude", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), onDelta = {})
            }
            val entries = store.getEntriesByPool("pool-corr")
            assertEquals(1, entries.size)
            assertEquals("logical-ag-123", entries.single().logicalRequestId)
            assertEquals("parent-ag-999", entries.single().parentAttemptId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deepSeekSingleCallFragmentsWithoutIndexOrIdStillMergeAndInterleavedIndexSeparated(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse1 = buildString {
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"name\":\"files_read\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\"\\\"dir/a\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\".txt\\\"}\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
                append("data: [DONE]\n\n")
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse1))
            val api = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
            val r1 = api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "1")), emptyList(), onDelta = {})
            assertEquals(1, r1.toolCalls.size)
            assertEquals("files_read", r1.toolCalls[0].name)
            assertNull(r1.toolCalls[0].argumentsError)
            assertEquals("dir/a.txt", Json.parseToJsonElement(r1.toolCalls[0].argumentsJson).jsonObject["path"]?.jsonPrimitive?.content)

            val sse2 = buildString {
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"function\":{\"name\":\"t0\",\"arguments\":\"{\\\"a\\\":\"}},{\"index\":1,\"id\":\"call_b\",\"function\":{\"name\":\"t1\",\"arguments\":\"{\\\"b\\\":\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"function\":{\"arguments\":\"2}\"}},{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}}]}\n\n")
                append("data: [DONE]\n\n")
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse2))
            val r2 = api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "2")), emptyList(), onDelta = {})
            assertEquals(2, r2.toolCalls.size)
            assertEquals("t0", r2.toolCalls[0].name)
            assertEquals("t1", r2.toolCalls[1].name)
            assertNull(r2.toolCalls[0].argumentsError)
            assertNull(r2.toolCalls[1].argumentsError)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webFetchSafeDnsWrapperBlocksPrivateAndAllowsPublic() {
        val loopbackDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
        }
        try {
            WebFetchTool.safeWebFetchDnsForTest(loopbackDns).lookup("example.test")
            fail("自定义 DNS 返回 127.0.0.1 时必须被安全包装器拦截")
        } catch (_: UnknownHostException) {
        }
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("93.184.216.34"))
        }
        val out = WebFetchTool.safeWebFetchDnsForTest(publicDns).lookup("example.test")
        assertEquals(1, out.size)
        assertEquals("93.184.216.34", out.single().hostAddress)
    }
}
