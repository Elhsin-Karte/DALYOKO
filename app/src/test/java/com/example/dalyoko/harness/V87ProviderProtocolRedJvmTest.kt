package com.example.dalyoko.harness

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.AnthropicModelProvider
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class V87ProviderProtocolRedJvmTest {
    private class SpyFilesListTool : Tool {
        override val spec = ToolSpec(
            name = "files_list",
            description = "list files",
            parametersJson = """{"type":"object","properties":{"path":{"type":"string"}}}""",
            risk = ToolRisk.READ_ONLY,
        )
        val execCount = AtomicInteger(0)
        val argsSeen = CopyOnWriteArrayList<String>()

        override suspend fun execute(argumentsJson: String): String {
            execCount.incrementAndGet()
            argsSeen.add(argumentsJson)
            return "list-ok"
        }
    }

    private fun anthropicToolSse(partialJson: String?): String {
        val sb = StringBuilder()
        sb.append("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":12,\"output_tokens\":1}}}\n\n")
        sb.append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"files_list\",\"input\":{}}}\n\n")
        if (partialJson != null) {
            val pj = JsonPrimitive(partialJson).toString()
            sb.append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":$pj}}\n\n")
        }
        sb.append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
        sb.append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":15}}\n\n")
        sb.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
        return sb.toString()
    }

    private fun anthropicTextSse(text: String): String =
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":20,\"output_tokens\":2}}}\n\n" +
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":${JsonPrimitive(text)}}}\n\n" +
            "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":10}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

    private fun runAnthropicToolTurn(partialJson: String?): Pair<AgentResult, SpyFilesListTool> {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicToolSse(partialJson)))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicTextSse("已收到参数错误反馈")))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicTextSse("已收到参数错误反馈")))
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            val provider = AnthropicModelProvider(api, "sk-test-offline", "claude-3-5-sonnet-latest")
            val tool = SpyFilesListTool()
            val result = runBlocking {
                AgentEngine(provider, ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }, maxSteps = 4).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "列出目录")),
                )
            }
            return result to tool
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun n66TruncatedJsonArgsNeverReplacedByEmptyObjectAndExecuted(): Unit = runBlocking {
        val (result, tool) = runAnthropicToolTurn("{\"path\":")
        assertEquals("N66/T21: 截断 JSON 参数绝不能用 {} 替代后执行工具", 0, tool.execCount.get())
        assertTrue("任何执行参数都不应是伪造的 {}", tool.argsSeen.none { it.trim() == "{}" })
        assertNotNull(result)
        Unit
    }

    @Test
    fun n66JsonArrayArgsRejectedNotExecuted(): Unit = runBlocking {
        val (_, tool) = runAnthropicToolTurn("[\"reports\"]")
        assertEquals("N66: JSON 数组参数不是对象必须拒绝执行", 0, tool.execCount.get())
        Unit
    }

    @Test
    fun n66JsonNullArgsRejectedNotExecuted(): Unit = runBlocking {
        val (_, tool) = runAnthropicToolTurn("null")
        assertEquals("N66: JSON null 参数必须拒绝执行", 0, tool.execCount.get())
        Unit
    }

    @Test
    fun n66WrongArgTypePathNumberRejectedBeforeToolExecution(): Unit = runBlocking {
        val (_, tool) = runAnthropicToolTurn("{\"path\":123}")
        assertEquals("N66: path 声明为 string 却传数字 123 时工具不得执行", 0, tool.execCount.get())
        Unit
    }

    private fun runDeepSeekAgentTurn(sseBody: String): AgentResult {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseBody))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-test-offline", "deepseek-chat")
            return runBlocking {
                AgentEngine(provider, ToolRegistry(emptyList()), ApprovalHandler { _, _ -> true }, maxSteps = 3).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "hi")),
                )
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun n67OnlyDoneMarkerNotMarkedCompleted(): Unit = runBlocking {
        val r = runDeepSeekAgentTurn("data: [DONE]\n\n")
        assertEquals("N67/T22: 只有 [DONE] 无正文无工具调用不得标记 COMPLETED", "EMPTY_RESPONSE", r.stopReason.name)
        assertTrue("空响应应记录明确错误步骤", r.steps.any { it.kind == AgentStepKind.ERROR })
        Unit
    }

    @Test
    fun n67OnlyUsageChunkThenDoneNotMarkedCompleted(): Unit = runBlocking {
        val r = runDeepSeekAgentTurn("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":0,\"total_tokens\":50}}\n\ndata: [DONE]\n\n")
        assertEquals("N67/T23: 只有 usage 无正文不得标记 COMPLETED", "EMPTY_RESPONSE", r.stopReason.name)
        Unit
    }

    @Test
    fun n67WhitespaceOnlyContentNotMarkedCompleted(): Unit = runBlocking {
        val ws = JsonPrimitive("  \n  ").toString()
        val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$ws},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}\n\n" +
            "data: [DONE]\n\n"
        val r = runDeepSeekAgentTurn(body)
        assertEquals("N67: 只有空格换行的空白正文必须判为空响应而非成功", "EMPTY_RESPONSE", r.stopReason.name)
        Unit
    }

    @Test
    fun n67OnlyReasoningWithoutFinalTextNotMarkedCompleted(): Unit = runBlocking {
        val rs = JsonPrimitive("只有思考过程尚未给出最终回答").toString()
        val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":$rs},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":8,\"total_tokens\":18}}\n\n" +
            "data: [DONE]\n\n"
        val r = runDeepSeekAgentTurn(body)
        assertEquals("N67/T24: 只有 reasoning 没有最终回答必须明确报告 EMPTY_RESPONSE", "EMPTY_RESPONSE", r.stopReason.name)
        assertTrue(r.finalAnswer.isNullOrBlank())
        Unit
    }

    @Test
    fun n68MissingIndexDistinctToolCallIdsNeverMergeArguments(): Unit = runBlocking {
        val body =
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_A","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"A\"}"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_B","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"B\"}"}}]},"finish_reason":null}]}""" + "\n\n" +
                """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""" + "\n\n" +
                "data: [DONE]\n\n"
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-test-offline", "deepseek-chat")
            val resp = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()), onDelta = {})
            assertEquals("N68/T25: 缺 index 但 call id 不同的两个工具调用必须保持为 2 个独立调用", 2, resp.toolCalls.size)
            assertEquals(setOf("call_A", "call_B"), resp.toolCalls.map { it.id }.toSet())
            val paths = resp.toolCalls.map { tc ->
                Json.parseToJsonElement(tc.argumentsJson).jsonObject["path"]!!.jsonPrimitive.content
            }
            assertEquals("参数绝不能混合成拼接非法 JSON", setOf("A", "B"), paths.toSet())
            Unit
        } finally {
            server.shutdown()
        }
        Unit
    }
}
