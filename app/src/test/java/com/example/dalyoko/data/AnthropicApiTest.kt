package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class AnthropicApiTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun buildsMessagesRequestWithSystemToolOrderImagesAndThinking() = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(SSE_TEXT))
        val messages = listOf(
            AgentMessage(AgentRole.SYSTEM, "sys1"),
            AgentMessage(AgentRole.SYSTEM, "sys2"),
            AgentMessage(
                AgentRole.USER,
                "看图",
                contentBlocks = Json.parseToJsonElement(
                    """[{"type":"text","text":"看图"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}]""",
                ).jsonArray,
            ),
            AgentMessage(AgentRole.ASSISTANT, "思考后调用", reasoningContent = "should-not-send",
                toolCalls = listOf(ToolCall("t1", "files_read", """{"path":"a.txt"}"""))),
            AgentMessage(AgentRole.TOOL, "内容一", toolCallId = "t1"),
            AgentMessage(AgentRole.TOOL, "ERROR: 失败", toolCallId = "t2"),
        )
        api.completeWithToolsStreaming("sk-ant-key", "claude-test", messages, emptyList(), thinking = "low", onDelta = {})

        val req = server.takeRequest()
        assertEquals("/v1/messages", req.path)
        assertEquals("sk-ant-key", req.getHeader("x-api-key"))
        assertEquals("2023-06-01", req.getHeader("anthropic-version"))
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("sys1\n\nsys2", body["system"]?.jsonPrimitive?.content)
        assertEquals(10240, body["max_tokens"]?.jsonPrimitive?.content?.toInt())
        assertEquals("enabled", body["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals(2048, body["thinking"]?.jsonObject?.get("budget_tokens")?.jsonPrimitive?.content?.toInt())
        assertFalse(body.containsKey("tools"))
        assertFalse(body.containsKey("tool_choice"))

        val out = body["messages"]!!.jsonArray
        assertEquals(3, out.size)
        assertEquals("user", out[0].jsonObject["role"]?.jsonPrimitive?.content)
        val userBlocks = out[0].jsonObject["content"]!!.jsonArray
        assertEquals("image", userBlocks[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("image/png", userBlocks[1].jsonObject["source"]?.jsonObject?.get("media_type")?.jsonPrimitive?.content)
        assertEquals("assistant", out[1].jsonObject["role"]?.jsonPrimitive?.content)
        val assistantBlocks = out[1].jsonObject["content"]!!.jsonArray
        assertEquals("tool_use", assistantBlocks[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("a.txt", assistantBlocks[1].jsonObject["input"]?.jsonObject?.get("path")?.jsonPrimitive?.content)
        assertFalse(out[1].toString().contains("should-not-send"))
        assertEquals("user", out[2].jsonObject["role"]?.jsonPrimitive?.content)
        val toolBlocks = out[2].jsonObject["content"]!!.jsonArray
        assertEquals(2, toolBlocks.size)
        assertEquals("tool_result", toolBlocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals(true, toolBlocks[1].jsonObject["is_error"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun toolResultsPrecedeTextWhenMergedIntoOneUserTurn() = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(SSE_TEXT))
        val messages = listOf(
            AgentMessage(AgentRole.USER, "text-after-tool"),
            AgentMessage(AgentRole.TOOL, "tool-out", toolCallId = "t9"),
        )
        api.completeWithToolsStreaming("k", "m", messages, emptyList(), onDelta = {})
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val merged = body["messages"]!!.jsonArray.single().jsonObject
        assertEquals("user", merged["role"]?.jsonPrimitive?.content)
        val types = merged["content"]!!.jsonArray.map { it.jsonObject["type"]?.jsonPrimitive?.content }
        assertEquals(listOf("tool_result", "text"), types)
    }

    @Test
    fun toolsAndThinkingOmittedWhenOffAndSseParsesThinkingTextAndToolDeltas() = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/"))
        val sse = listOf(
            "event: ping\ndata: {\"type\":\"ping\"}\n\n",
            "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":120,\"output_tokens\":1}}}\n\n",
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"想\"}}\n\n",
            "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}\n\n",
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"files_read\",\"input\":{}}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\"\"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\":\\\"b\"}}\n\n",
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\".txt\\\"}\"}}\n\n",
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":42}}\n\n",
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
        ).joinToString("")
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        val deltas = mutableListOf<String>()
        val spec = ToolSpec("files_read", "读文件", """{"type":"object"}""")
        val response = api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "hi")), listOf(spec), "off") {
            deltas.add(it.content + it.reasoning)
        }
        assertEquals("你好", response.content)
        assertEquals("想", response.reasoningContent)
        assertEquals(listOf("想", "你好"), deltas)
        assertEquals(1, response.toolCalls.size)
        assertEquals("toolu_1", response.toolCalls[0].id)
        assertEquals("""{"path":"b.txt"}""", Json.parseToJsonElement(response.toolCalls[0].argumentsJson).toString())
        val usage = Json.parseToJsonElement(response.usageJson!!).jsonObject
        assertEquals(120, usage["prompt_tokens"]?.jsonPrimitive?.content?.toInt())
        assertEquals(42, usage["completion_tokens"]?.jsonPrimitive?.content?.toInt())

        val reqBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertFalse(reqBody.containsKey("thinking"))
        assertEquals(8192, reqBody["max_tokens"]?.jsonPrimitive?.content?.toInt())
        assertEquals(1, reqBody["tools"]!!.jsonArray.size)
        assertEquals("auto", reqBody["tool_choice"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun eofWithoutMessageStopOrStopReasonFails() = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("event: ping\ndata: {\"type\":\"ping\"}\n\n"))
        try {
            api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), onDelta = {})
            fail("expected failure")
        } catch (e: AnthropicApiException) {
            assertTrue(e.message!!.contains("流式连接在完成前关闭"))
        }
    }

    @Test
    fun errorEventAndHttpErrorAreRedactedAndListModelsUsesHeaders() = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/"))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"bad key sk-ant-abcdefghij\"}}\n\n"),
        )
        try {
            api.completeWithToolsStreaming("sk-ant-abcdefghij", "m", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), onDelta = {})
            fail("expected stream error")
        } catch (e: AnthropicApiException) {
            assertFalse(e.message!!.contains("sk-ant-abcdefghij"))
            assertTrue(e.message!!.contains("[已隐藏]"))
        }

        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"type":"error","error":{"type":"invalid_request_error","message":"bad model"}}"""))
        try {
            api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), onDelta = {})
            fail("expected http 400")
        } catch (e: AnthropicApiException) {
            assertEquals(400, e.statusCode)
            assertEquals("bad model", e.message)
        }

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"claude-sonnet-4-5"},{"id":"claude-opus-4-5"}]}"""))
        val models = api.listModels("sk-ant-models")
        assertEquals(listOf("claude-sonnet-4-5", "claude-opus-4-5"), models)
        server.takeRequest()
        server.takeRequest()
        val req = server.takeRequest()
        assertEquals("/v1/models", req.path)
        assertEquals("sk-ant-models", req.getHeader("x-api-key"))
        assertEquals("2023-06-01", req.getHeader("anthropic-version"))
    }

    companion object {
        private val SSE_TEXT = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n" +
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
    }
}
