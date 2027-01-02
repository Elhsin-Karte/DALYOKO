package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SseAndRetryProtocolRedTest {
    private lateinit var server: MockWebServer
    private val lf = 10.toChar().toString()
    private val crlf = 13.toChar().toString() + 10.toChar()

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
    fun deepSeekDoesNotRetryStreamOptionsWhenOtherParamRejected(): Unit = runBlocking {
        val api = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"Unknown parameter: reasoning_effort"}}"""),
        )
        // If buggy retry fires, serve a successful response so old code fails fast on requestCount/assertion instead of socket timeout.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody("data: " + """{"choices":[{"index":0,"delta":{"content":"should-not-retry"}}]}""" + lf + lf + "data: [DONE]" + lf + lf),
        )
        var err: Throwable? = null
        var content: String? = null
        try {
            content = api.completeWithToolsStreaming(
                apiKey = "sk-openai-test",
                model = "gpt-test",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                thinking = "high",
                onDelta = {},
            ).content
        } catch (t: Throwable) {
            err = t
        }
        assertTrue(
            "错误针对 reasoning_effort 而非 stream_options 时不得重发第二次请求（浪费预算/掩盖 400）；requestCount=" + server.requestCount + " content=" + content + " err=" + err,
            err is DeepSeekApiException && server.requestCount == 1,
        )
    }

    @Test
    fun deepSeekParsesMultiLineDataEventAsSingleJsonPayload(): Unit = runBlocking {
        val api = DeepSeekApi(OkHttpClient(), server.url("/"))
        val sse = listOf(
            "data: " + """{"choices":[""",
            "data: " + """{"delta":{"content":"中"}}]}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString(crlf) + crlf
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        val deltas = mutableListOf<String>()
        var err: Throwable? = null
        var got = ""
        try {
            val resp = api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-chat",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                thinking = "off",
                onDelta = { deltas += it.content },
            )
            got = resp.content
        } catch (t: Throwable) {
            err = t
        }
        assertTrue("SSE 规范同一事件的多行 data: 必须以换行拼接成完整 JSON 再解析，实际 err=" + err + " got=" + got, err == null && got == "中")
        assertEquals(listOf("中"), deltas)
    }

    @Test
    fun anthropicTreatsWhitespaceFieldLineAsNonBoundaryAndMergesData(): Unit = runBlocking {
        val api = AnthropicApi(OkHttpClient(), server.url("/"))
        val sse = listOf(
            """data: {"type":"content_block_delta",""",
            " ",
            """data: "index":0,"delta":{"type":"text_delta","text":"中"}}""",
            "",
            """event: message_stop""",
            """data: {"type":"message_stop"}""",
            "",
        ).joinToString(lf) + lf
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        val deltas = mutableListOf<String>()
        val spec = ToolSpec("files_read", "读文件", """{"type":"object"}""")
        var err: Throwable? = null
        var got = ""
        try {
            val resp = api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "hi")), listOf(spec), "off") {
                deltas += it.content
            }
            got = resp.content
        } catch (t: Throwable) {
            err = t
        }
        assertTrue("仅含空白的非空行不是 SSE 事件分隔空行，应忽略后继续拼同一事件 data，实际 err=" + err + " got=" + got, err == null && got == "中")
        assertEquals(listOf("中"), deltas)
    }

    @Test
    fun streamOptionsSpecific400StillRetriesWithoutStreamOptionsPositiveControl(): Unit = runBlocking {
        val compat = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"Unknown parameter: stream_options"}}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody("data: " + """{"choices":[{"index":0,"delta":{"content":"retried"}}]}""" + lf + lf + "data: [DONE]" + lf + lf),
        )
        val result = compat.completeWithToolsStreaming(
            apiKey = "sk-openai-test",
            model = "gpt-test",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            thinking = "off",
            onDelta = {},
        )
        assertEquals("retried", result.content)
        assertEquals(2, server.requestCount)
        val first = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val second = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertTrue(first.containsKey("stream_options"))
        assertFalse(second.containsKey("stream_options"))
    }

    @Test
    fun standardSseWithKeepaliveAndBlankSeparatorsPositiveControl(): Unit = runBlocking {
        val api = DeepSeekApi(OkHttpClient(), server.url("/"))
        val sse = listOf(
            ": keepalive comment",
            "data: " + """{"choices":[{"index":0,"delta":{"content":"你"}}]}""",
            "",
            ": ping",
            "data: " + """{"choices":[{"index":0,"delta":{"content":"好"}}]}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString(lf) + lf
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
        val deltas = mutableListOf<String>()
        val resp = api.completeWithToolsStreaming(
            apiKey = "sk-test",
            model = "deepseek-chat",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            thinking = "off",
            onDelta = { deltas += it.content },
        )
        assertEquals("你好", resp.content)
        assertEquals(listOf("你", "好"), deltas)
        assertEquals(1, server.requestCount)
    }
}
