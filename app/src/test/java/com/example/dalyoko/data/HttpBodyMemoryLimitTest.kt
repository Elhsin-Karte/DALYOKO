package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** JVM fault-injection tests for bounded HTTP/SSE response body reading (OOM prevention). Offline MockWebServer only. */
class HttpBodyMemoryLimitTest {
    private val server = MockWebServer()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun chainMessages(t: Throwable?): String {
        val sb = StringBuilder()
        var cur = t
        while (cur != null) {
            sb.append(cur.javaClass.simpleName).append(": ").append(cur.message).append('\n')
            cur = cur.cause
        }
        return sb.toString()
    }

    @Test
    fun lineReaderHandlesCrLfEofWithoutNewlineAndMultiLineBuffer() {
        val buf = Buffer()
        buf.writeUtf8("data: one\r\n\nlast-without-newline")
        assertEquals("data: one", HttpBodyLimits.readUtf8LineLimited(buf, 1024))
        assertEquals("", HttpBodyLimits.readUtf8LineLimited(buf, 1024))
        assertEquals("last-without-newline", HttpBodyLimits.readUtf8LineLimited(buf, 1024))
        assertNull(HttpBodyLimits.readUtf8LineLimited(buf, 1024))
    }

    @Test
    fun lineReaderThrowsWhenSingleLineExceedsCapEvenWithoutNewline() {
        val buf = Buffer()
        buf.writeUtf8("a".repeat(2048)) // no newline at all, exceeds 1024 cap
        try {
            HttpBodyLimits.readUtf8LineLimited(buf, 1024)
            fail("expected oversized line to throw")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("上限"))
        }
    }

    @Test
    fun chunkedSmallFragmentsLineReaderReassemblesAcrossChunks() {
        server.start()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"分段正常\"},\"finish_reason\":null}]}\r\n\r\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                    7, // force 7-byte chunks splitting lines and \r\n across boundaries
                ),
        )
        val api = DeepSeekApi(client = OkHttpClient(), baseUrl = server.url("/"))
        val out = runBlocking {
            api.completeWithToolsStreaming(
                apiKey = "sk-synthetic-offline",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "测试分片")),
                tools = emptyList(),
                onDelta = {},
            )
        }
        assertEquals("分段正常", out.content)
    }

    @Test
    fun oversizedSseLineOverMockWebServerRejectedBeforeOom() {
        server.start()
        val hugeLine = "data: " + "x".repeat((HttpBodyLimits.MAX_SSE_LINE_BYTES + 4096L).toInt()) // no newline
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(hugeLine),
        )
        val api = DeepSeekApi(client = OkHttpClient(), baseUrl = server.url("/"))
        val t0 = System.currentTimeMillis()
        try {
            runBlocking {
                api.completeWithToolsStreaming(
                    apiKey = "sk-synthetic-offline",
                    model = "deepseek-flash",
                    messages = listOf(AgentMessage(AgentRole.USER, "测试超大行")),
                    tools = emptyList(),
                    onDelta = {},
                )
            }
            fail("expected oversized SSE line failure")
        } catch (t: Throwable) {
            assertTrue("异常链中应说明行大小超限：${chainMessages(t)}", chainMessages(t).contains("上限"))
        }
        assertTrue("应在合理时间内快速中止而非耗尽超时", System.currentTimeMillis() - t0 < 15_000)
    }

    @Test
    fun hugeErrorPageReadBoundedAndNonStreamHugeBodyRejected() {
        server.start()
        // 4 MiB HTML garbage error page: only bounded prefix is read and message is truncated for display.
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>" + "e".repeat(4 * 1024 * 1024)))
        val api = DeepSeekApi(client = OkHttpClient(), baseUrl = server.url("/"))
        val err = try {
            runBlocking { api.listModels(apiKey = "sk-synthetic-offline") }
            throw AssertionError("expected 502")
        } catch (t: Throwable) {
            t
        }
        assertTrue(err is DeepSeekApiException || err is java.net.ProtocolException || err is IOException)
        assertTrue("错误消息必须保持短小可控而非携带整页 HTML：len=${err.message?.length}", (err.message?.length ?: 0) < 2048)

        // Oversized non-stream success body (> 32 MiB) must be rejected at byte cap, not decoded as JSON.
        val bigOk = "x".repeat((HttpBodyLimits.MAX_NON_STREAM_BODY_BYTES + 1024L).toInt())
        server.enqueue(MockResponse().setResponseCode(200).setBody(bigOk))
        val t2 = try {
            runBlocking { api.listModels(apiKey = "sk-synthetic-offline") }
            throw AssertionError("expected oversized body rejection")
        } catch (t: Throwable) {
            t
        }
        assertTrue("超大非流式响应应按大小上限拒绝：${chainMessages(t2)}", chainMessages(t2).contains("上限"))
    }

    @Test
    fun lineReaderParityAndThroughputAgainstOkioNative() {
        val payload = buildString {
            for (i in 0 until 20_000) {
                when (i % 4) {
                    0 -> append("data: {\"choices\":[{\"delta\":{\"content\":\"第").append(i).append("段稀土有机响应\"}}]}\r\n")
                    1 -> append("\r\n")
                    2 -> append("data: plain-ascii-line-").append(i).append('\n')
                    else -> append(": keep-alive 心跳注释 ").append(i).append("\r\n")
                }
            }
            append("data: [DONE]")
        }
        fun runLimited(): Pair<List<String>, Double> {
            val b = Buffer().writeUtf8(payload)
            val out = ArrayList<String>(20_001)
            val t0 = System.nanoTime()
            while (true) {
                val line = HttpBodyLimits.readUtf8LineLimited(b) ?: break
                out.add(line)
            }
            return out to ((System.nanoTime() - t0) / 1_000_000.0)
        }
        fun runNative(): Pair<List<String>, Double> {
            val b = Buffer().writeUtf8(payload)
            val out = ArrayList<String>(20_001)
            val t0 = System.nanoTime()
            while (!b.exhausted()) {
                out.add(b.readUtf8Line() ?: break)
            }
            return out to ((System.nanoTime() - t0) / 1_000_000.0)
        }

        repeat(3) { runLimited(); runNative() } // warm JIT
        val r1 = runLimited()
        val r2 = runNative()
        val r3 = runNative()
        val r4 = runLimited()

        assertEquals(r2.first, r1.first)
        assertEquals(r2.first, r4.first)
        assertTrue(r1.first.size >= 20_000)
        val limitedMs = minOf(r1.second, r4.second)
        val nativeMs = minOf(r2.second, r3.second)
        println("PERF-LINE-READER lines=${r1.first.size} limitedBestMs=$limitedMs okioNativeBestMs=$nativeMs ratio=${"%.2f".format(limitedMs / nativeMs.coerceAtLeast(0.001))}")
    }
}
