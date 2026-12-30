package com.example.dalyoko.harness

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.AnthropicModelProvider
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class V87ProviderProtocolSeamJvmTest {
    private fun anthropicSseBody(stopReason: String, blocks: List<String>): String {
        val sb = StringBuilder()
        sb.append("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n")
        for (b in blocks) sb.append(b).append("\n\n")
        sb.append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":${"\"$stopReason\""},\"usage\":{\"output_tokens\":5}}}\n\n")
        sb.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
        return sb.toString()
    }

    private fun toolBlock(index: Int, id: String, name: String, partial: String?): List<String> {
        val start = "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":$index,\"content_block\":{\"type\":\"tool_use\",\"id\":\"$id\",\"name\":\"$name\",\"input\":{}}}"
        val list = mutableListOf(start)
        if (partial != null) {
            val pj = kotlinx.serialization.json.JsonPrimitive(partial).toString()
            list.add("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":$index,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":$pj}}")
        }
        list.add("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":$index}")
        return list
    }

    @Test
    fun n66ValidEmptyObjectAndValidPathExecuteAndBrokenFeedbackKeepsPairing(): Unit = runBlocking {
        val execCount = AtomicInteger(0)
        val tool = object : Tool {
            override val spec = ToolSpec("files_list", "list", """{"type":"object","properties":{"path":{"type":"string"}}}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String {
                execCount.incrementAndGet()
                return "listed:" + Json.parseToJsonElement(argumentsJson).jsonObject["path"]?.toString().orEmpty()
            }
        }
        // 1. Valid {} on files_list allowed
        run {
            val server = MockWebServer()
            server.start()
            try {
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("tool_use", toolBlock(0, "t1", "files_list", "{}"))))
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("end_turn", listOf("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}", "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"完成\"}}"))))
                val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
                val r = AgentEngine(AnthropicModelProvider(api, "sk-test", "claude"), ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }).run(listOf(AgentMessage(AgentRole.USER, "go")))
                assertEquals(AgentStopReason.COMPLETED, r.stopReason)
            } finally {
                server.shutdown()
            }
        }
        assertEquals("合法空对象 {} 应按工具定义允许执行", 1, execCount.get())

        // 2. Valid {"path":"reports"} executes with exact argument
        run {
            val server = MockWebServer()
            server.start()
            try {
                val before = execCount.get()
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("tool_use", toolBlock(0, "t2", "files_list", "{\"path\":\"reports\"}"))))
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("end_turn", listOf("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}", "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"完成\"}}"))))
                val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
                val r = AgentEngine(AnthropicModelProvider(api, "sk-test", "claude"), ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }).run(listOf(AgentMessage(AgentRole.USER, "go")))
                assertEquals(AgentStopReason.COMPLETED, r.stopReason)
                assertEquals(before + 1, execCount.get())
            } finally {
                server.shutdown()
            }
        }

        // 3. Broken args -> 0 execution, structured error fed back to model in next request (tool pairing preserved)
        run {
            val server = MockWebServer()
            server.start()
            try {
                val before = execCount.get()
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("tool_use", toolBlock(0, "t3", "files_list", "{\"path\":"))))
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicSseBody("end_turn", listOf("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}", "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"已重新生成正确参数\"}}"))))
                val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
                val r = AgentEngine(AnthropicModelProvider(api, "sk-test", "claude"), ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }).run(listOf(AgentMessage(AgentRole.USER, "go")))
                assertEquals(AgentStopReason.COMPLETED, r.stopReason)
                assertEquals(before, execCount.get())
                assertEquals("第二次模型调用应带工具错误反馈完成回合", 2, server.requestCount)
                server.takeRequest()
                val secondBody = server.takeRequest().body.readUtf8()
                assertTrue("模型请求中应包含结构化工具错误反馈", secondBody.contains("ERROR") || secondBody.contains("参数"))
            } finally {
                server.shutdown()
            }
        }
        Unit
    }

    private suspend fun deepSeekCompleteSse(body: String): ModelResponse {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            return DeepSeekModelProvider(api, "sk-test", "deepseek-chat").complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()), onDelta = {})
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun n68SingleCallContinuationWithoutIndexOrIdStillAppendsToMostRecentSlot(): Unit = runBlocking {
        val body =
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_1","type":"function","function":{"name":"files_list","arguments":"{\"path\":"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"function":{"arguments":"\"A\"}"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n" +
                "data: [DONE]\n\n"
        val resp = deepSeekCompleteSse(body)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("call_1", resp.toolCalls[0].id)
        assertEquals("A", Json.parseToJsonElement(resp.toolCalls[0].argumentsJson).jsonObject["path"]!!.jsonPrimitive.content)
        Unit
    }

    @Test
    fun t26InterleavedIndexedToolCallsStaySeparate() = runBlocking {
        val body =
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_0","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"A"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_1","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"B"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"}"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\"}"}}]},"finish_reason":"tool_calls"}]}""" + "\n\n" +
                "data: [DONE]\n\n"
        val resp = deepSeekCompleteSse(body)
        assertEquals(2, resp.toolCalls.size)
        assertEquals("call_0", resp.toolCalls[0].id)
        assertEquals("call_1", resp.toolCalls[1].id)
        assertEquals("A", Json.parseToJsonElement(resp.toolCalls[0].argumentsJson).jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("B", Json.parseToJsonElement(resp.toolCalls[1].argumentsJson).jsonObject["path"]!!.jsonPrimitive.content)
        Unit
    }

    @Test
    fun n67PositiveControlsTextToolTurnAndExplicitAllowEmptyStillCompleted(): Unit = runBlocking {
        val normal = AgentEngine(object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit) = ModelResponse("正常正文")
        }, ToolRegistry(emptyList()), ApprovalHandler { _, _ -> true }).run(listOf(AgentMessage(AgentRole.USER, "hi")))
        assertEquals(AgentStopReason.COMPLETED, normal.stopReason)

        val allowEmpty = AgentEngine(object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit) = ModelResponse("")
        }, ToolRegistry(emptyList()), ApprovalHandler { _, _ -> true }).run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "hi")),
            allowEmptyFinalResponse = true,
        )
        assertEquals("显式允许空输出的特殊调用保持 COMPLETED", AgentStopReason.COMPLETED, allowEmpty.stopReason)

        val premature = AgentEngine(DeepSeekModelProvider(DeepSeekApi(OkHttpClient(), "http://127.0.0.1:9/".toHttpUrl(), WireDialect.DEEPSEEK, null), "sk-test", "deepseek-chat"), ToolRegistry(emptyList())).run(listOf(AgentMessage(AgentRole.USER, "hi")))
        assertEquals("连不上端点仍属于 MODEL_ERROR 而非 EMPTY_RESPONSE", AgentStopReason.MODEL_ERROR, premature.stopReason)
        Unit
    }
}
