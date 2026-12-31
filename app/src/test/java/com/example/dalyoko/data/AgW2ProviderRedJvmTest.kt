package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentEngine
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.AgentStopReason
import com.example.dalyoko.harness.ApprovalHandler
import com.example.dalyoko.harness.Tool
import com.example.dalyoko.harness.ToolRegistry
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.harness.ToolSpec
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgW2ProviderRedJvmTest {

    private fun anthropicSse(stopReason: String, contentBlocksJson: String): String =
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n" +
            contentBlocksJson + "\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"$stopReason\"},\"usage\":{\"output_tokens\":5}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

    @Test
    fun bug5SuccessfulToolOutputStartingWithErrorPrefixNotFlaggedIsError() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val block = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t_log1","name":"read_log","input":{}}}"""
            val stopBlock = """{"type":"content_block_stop","index":0}"""
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody(anthropicSse("tool_use", "event: content_block_start\ndata: $block\n\nevent: content_block_stop\ndata: $stopBlock")))
            val textStart = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
            val textDelta = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"已读完日志"}}"""
            val textStop = """{"type":"content_block_stop","index":0}"""
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody(anthropicSse("end_turn", "event: content_block_start\ndata: $textStart\n\nevent: content_block_delta\ndata: $textDelta\n\nevent: content_block_stop\ndata: $textStop")))

            val logTool = object : Tool {
                override val spec = ToolSpec("read_log", "read log", """{"type":"object","properties":{}}""", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String): String =
                    "ERROR: 2026-12-30 user log line 1\nlog detail line 2"
            }
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            val r = AgentEngine(
                AnthropicModelProvider(api, "sk-test", "claude"),
                ToolRegistry(listOf(logTool)),
                ApprovalHandler { _, _ -> true },
            ).run(listOf(AgentMessage(AgentRole.USER, "读取这个日志文件")))
            assertEquals(AgentStopReason.COMPLETED, r.stopReason)

            server.takeRequest(5, TimeUnit.SECONDS)
            val req2 = server.takeRequest(5, TimeUnit.SECONDS) ?: error("second request missing")
            val body = Json.parseToJsonElement(req2.body.readUtf8()).jsonObject
            val toolResults = body["messages"]!!.jsonArray.flatMap { m ->
                m.jsonObject["content"]!!.jsonArray.filter { b -> b.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result" }
            }
            assertEquals(1, toolResults.size)
            val tr = toolResults.single().jsonObject
            val isError = tr["is_error"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            assertFalse("工具正常返回的文本恰好以 ERROR: 开头时不应被当成工具执行失败（is_error=true）：$tr", isError)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bug5ChineseDenialMessageWithoutErrorPrefixIsFlaggedIsError() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val block = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t_denied","name":"write_something","input":{}}}"""
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody(anthropicSse("tool_use", "event: content_block_start\ndata: $block")))
            val textStart = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
            val textDelta = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好的"}}"""
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody(anthropicSse("end_turn", "event: content_block_start\ndata: $textStart\n\nevent: content_block_delta\ndata: $textDelta")))

            val writeTool = object : Tool {
                override val spec = ToolSpec("write_something", "write", """{"type":"object","properties":{}}""", ToolRisk.WRITE)
                override suspend fun execute(argumentsJson: String): String = error("should never execute")
            }
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            val r = AgentEngine(
                AnthropicModelProvider(api, "sk-test", "claude"),
                ToolRegistry(listOf(writeTool)),
                ApprovalHandler { _, _ -> false },
                maxSteps = 12,
                deniedToolResult = { "用户拒绝了本次操作（未获授权）" },
            ).run(listOf(AgentMessage(AgentRole.USER, "修改文件")))
            assertEquals(AgentStopReason.COMPLETED, r.stopReason)

            server.takeRequest(5, TimeUnit.SECONDS)
            val req2 = server.takeRequest(5, TimeUnit.SECONDS) ?: error("second request missing")
            val body = Json.parseToJsonElement(req2.body.readUtf8()).jsonObject
            val tr = body["messages"]!!.jsonArray.flatMap { m ->
                m.jsonObject["content"]!!.jsonArray.filter { b -> b.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result" }
            }.single().jsonObject
            val isError = tr["is_error"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            assertTrue("中文拒绝/失败反馈应通过结构化字段标为 is_error=true：$tr", isError)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bug6AnthropicSseClosedAfterMessageDeltaWithoutMessageStopFails() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n" +
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n" +
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":7}}\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            try {
                api.completeWithToolsStreaming("sk-test", "claude", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), onDelta = {})
                fail("缺少 message_stop 的流式断连不应被静默当成完整响应成功返回")
            } catch (e: AnthropicApiException) {
                assertTrue(e.message.orEmpty().contains("流式") || e.message.orEmpty().contains("message_stop"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bug13DeepSeekTwoBackToBackCallsWithoutIndexOrIdDoNotMerge() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = buildString {
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"name\":\"tool_alpha\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\"}\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"name\":\"tool_beta\",\"arguments\":\"{\\\"path\\\":\\\"b.txt\\\"}\"}}]}}]}\n\n")
                append("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
                append("data: [DONE]\n\n")
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse))
            val api = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
            val resp = api.completeWithToolsStreaming("k", "m", listOf(AgentMessage(AgentRole.USER, "go")), emptyList(), onDelta = {})
            assertEquals("两个既无 index 又无 id 的新工具调用片段不应被合并进同一槽位：${resp.toolCalls}", 2, resp.toolCalls.size)
            assertEquals(setOf("tool_alpha", "tool_beta"), resp.toolCalls.map { it.name }.toSet())
        } finally {
            server.shutdown()
        }
    }
}
