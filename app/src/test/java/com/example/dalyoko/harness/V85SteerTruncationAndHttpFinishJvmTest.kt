package com.example.dalyoko.harness

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.DeepSeekApi
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V85SteerTruncationAndHttpFinishJvmTest {
    @Test
    fun steerInboxAtomicDrainOfferFrontAndCloseSemantics() = runBlocking {
        val inbox = SteerInbox()
        assertTrue(inbox.offer("A"))
        assertTrue(inbox.offer("B"))
        inbox.offerFront("C")
        assertEquals(listOf("C", "A", "B"), inbox.drain())
        assertTrue(inbox.drain().isEmpty())

        val receiver = async { inbox.receive() }
        delay(30)
        assertFalse(receiver.isCompleted)
        assertTrue(inbox.offer("后来到达"))
        assertEquals("后来到达", receiver.await())

        inbox.close()
        assertFalse(inbox.offer("关闭后应拒绝"))

        val inbox2 = SteerInbox()
        assertTrue(inbox2.offer("关闭前已接收但未投递的插话"))
        inbox2.close()
        assertEquals(listOf("关闭前已接收但未投递的插话"), inbox2.drain())
        assertTrue(inbox2.drain().isEmpty())
    }

    @Test
    fun agentEngineLastAllowedStepFinalAnswerReturnsLateSteerAsLeftoverNotDropped() = runBlocking {
        val inbox = SteerInbox()
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                ModelResponse("最终回答正文")
        }
        val result = AgentEngine(provider, ToolRegistry(emptyList()), ApprovalHandler { _, _ -> true }, maxSteps = 1)
            .run(
                listOf(AgentMessage(AgentRole.USER, "原始问题")),
                onMessage = { msg ->
                    // Deterministic hook between final answer emit and lateSteer drain at maxSteps boundary.
                    if (msg.role == AgentRole.ASSISTANT && msg.toolCalls.isEmpty()) inbox.offer("最后一步同时到达的插话XYZ")
                },
                steerInbox = inbox,
            )
        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertEquals("最终回答正文", result.finalAnswer)
        assertTrue(result.leftoverSteers.contains("最后一步同时到达的插话XYZ"))
        assertTrue("插话已被移交一次，收件箱不得残留重复项", inbox.drain().isEmpty())
        assertFalse(inbox.offer("回合结束后的插话拒绝"))
    }

    @Test
    fun agentEngineTruncationKeepsPartialTextAndPairsHalfToolCallsWithoutExecutingThem() = runBlocking {
        val toolExecCount = AtomicInteger(0)
        val writeTool = object : Tool {
            override val spec = ToolSpec("files_write", "write", "{}", ToolRisk.WRITE)
            override suspend fun execute(argumentsJson: String): String {
                toolExecCount.incrementAndGet()
                return "should never run"
            }
        }
        val toolProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                ModelResponse(
                    content = "工具调用写了一半被截断",
                    toolCalls = listOf(ToolCall("tc-half-1", "files_write", """{"path":"part""")),
                    finishReason = "length",
                )
        }
        val emitted = mutableListOf<AgentMessage>()
        val r1 = AgentEngine(toolProvider, ToolRegistry(listOf(writeTool)), ApprovalHandler { _, _ -> true })
            .run(listOf(AgentMessage(AgentRole.USER, "写文件")), onMessage = { emitted += it })
        assertEquals(AgentStopReason.TRUNCATED, r1.stopReason)
        assertEquals(0, toolExecCount.get())
        val assistantRow = emitted.first { it.role == AgentRole.ASSISTANT }
        assertEquals(1, assistantRow.toolCalls.size)
        val toolResult = emitted.firstOrNull { it.role == AgentRole.TOOL && it.toolCallId == "tc-half-1" }
        assertTrue("半截工具调用必须以取消结果配对闭合，保证后续请求配对合法", toolResult != null)
        assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolResult!!.content)

        val textProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                ModelResponse("已经生成的长报告前半段正文", finishReason = "max_tokens")
        }
        val r2 = AgentEngine(textProvider, ToolRegistry(emptyList()), ApprovalHandler { _, _ -> true })
            .run(listOf(AgentMessage(AgentRole.USER, "写长报告")))
        assertEquals(AgentStopReason.TRUNCATED, r2.stopReason)
        assertEquals("已经生成的长报告前半段正文", r2.finalAnswer)
    }

    @Test
    fun deepSeekStreamingLengthFinishReasonReturnedWithoutThrowing() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"被截断的正文\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20}}\n\n" +
                "data: [DONE]\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"))
            val resp = api.completeWithToolsStreaming("sk-test", "deepseek-flash", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), "off") {}
            assertEquals("length", resp.finishReason)
            assertEquals("被截断的正文", resp.content)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun anthropicStreamingMaxTokensStopReasonReturned() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val sse = listOf(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":50,\"output_tokens\":1}}}\n\n",
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"长文前半段\"}}\n\n",
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":64}}\n\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
            ).joinToString("")
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val api = AnthropicApi(OkHttpClient(), server.url("/"))
            val resp = api.completeWithToolsStreaming("k", "claude-test", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList(), "off") {}
            assertEquals("max_tokens", resp.finishReason)
            assertEquals("长文前半段", resp.content)
        } finally {
            server.shutdown()
        }
    }
}
