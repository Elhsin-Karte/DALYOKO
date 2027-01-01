package com.example.dalyoko.harness

import com.example.dalyoko.data.budget.BudgetExceededException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolBudgetAbortRedTest {
    private class FakeTool(
        override val spec: ToolSpec,
        private val body: suspend (String) -> String,
    ) : Tool {
        override suspend fun execute(argumentsJson: String): String = body(argumentsJson)
    }

    private fun toolSpec(name: String) = ToolSpec(
        name = name,
        description = "test tool $name",
        parametersJson = """{"type":"object","properties":{},"additionalProperties":false}""",
        risk = ToolRisk.WRITE,
    )

    @Test
    fun c10BudgetInFirstToolAbortsBatchBeforeSideEffectsAndPropagates() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val sideEffects = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return if (n == 1) {
                    ModelResponse(
                        "",
                        listOf(
                            ToolCall("b1", "budget_tool", "{}"),
                            ToolCall("b2", "side_effect_tool", "{}"),
                        ),
                    )
                } else {
                    ModelResponse("不应发生的后续模型回答")
                }
            }
        }
        val budgetTool = FakeTool(toolSpec("budget_tool")) {
            throw BudgetExceededException("TASK_LIMIT", "本次任务预算已用完", "pool1", 1_000_000L, 0L)
        }
        val sideTool = FakeTool(toolSpec("side_effect_tool")) {
            sideEffects.incrementAndGet()
            "已执行副作用"
        }
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(provider, ToolRegistry(listOf(budgetTool, sideTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { emitted += it })
        }
        val err = outcome.exceptionOrNull()
        assertTrue("tool BudgetExceededException must propagate out of AgentEngine.run, got outcome=$outcome", err is BudgetExceededException)
        assertEquals("no further model request may be issued after budget exhaustion", 1, modelCalls.get())
        assertEquals("later tools in the same batch must not run after budget abort", 0, sideEffects.get())
        val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(setOf("b1", "b2"), toolMsgs.mapNotNull { it.toolCallId }.toSet())
        assertTrue(toolMsgs.all { it.toolIsError == true })
    }

    @Test
    fun c10BudgetInSecondToolAfterSuccessPairsRemainingCancelledResults() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val okCount = AtomicInteger(0)
        val sideEffects = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return if (n == 1) {
                    ModelResponse(
                        "",
                        listOf(
                            ToolCall("b0", "ok_tool", "{}"),
                            ToolCall("b1", "budget_tool", "{}"),
                            ToolCall("b2", "side_effect_tool", "{}"),
                        ),
                    )
                } else {
                    ModelResponse("不应发生的后续模型回答")
                }
            }
        }
        val okTool = FakeTool(toolSpec("ok_tool")) {
            okCount.incrementAndGet()
            "前置工具成功"
        }
        val budgetTool = FakeTool(toolSpec("budget_tool")) {
            throw BudgetExceededException("MAX_REQUESTS", "本任务模型请求次数已达上限", "pool1", 1_000_000L, 0L)
        }
        val sideTool = FakeTool(toolSpec("side_effect_tool")) {
            sideEffects.incrementAndGet()
            "已执行副作用"
        }
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(provider, ToolRegistry(listOf(okTool, budgetTool, sideTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { emitted += it })
        }
        val err = outcome.exceptionOrNull()
        assertTrue("BudgetExceededException must propagate, got outcome=$outcome", err is BudgetExceededException)
        assertEquals(1, okCount.get())
        assertEquals(0, sideEffects.get())
        assertEquals(1, modelCalls.get())
        val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(listOf("b0", "b1", "b2"), toolMsgs.map { it.toolCallId })
        assertEquals("前置工具成功", toolMsgs[0].content)
        assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolMsgs[1].content)
        assertEquals(true, toolMsgs[1].toolIsError)
        assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolMsgs[2].content)
        assertEquals(true, toolMsgs[2].toolIsError)
    }

    @Test
    fun c10ModelCallBudgetExceededPropagatesDirectlyPositiveControl() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                modelCalls.incrementAndGet()
                throw BudgetExceededException("DAILY_LIMIT", "已达日限额", "pool1", 100L, 0L)
            }
        }
        val tool = FakeTool(toolSpec("never_tool")) { "never" }
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(provider, ToolRegistry(listOf(tool)), approval = { _, _ -> true }, maxSteps = 3)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { emitted += it })
        }
        assertTrue(outcome.exceptionOrNull() is BudgetExceededException)
        assertEquals(1, modelCalls.get())
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun c10OrdinaryToolFailureStillReturnsToolErrorAndContinuesTurnPositiveControl() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return if (n == 1) ModelResponse("", listOf(ToolCall("o1", "fail_tool", "{}"))) else ModelResponse("最终总结")
            }
        }
        val failTool = FakeTool(toolSpec("fail_tool")) { throw IllegalStateException("磁盘满了") }
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(provider, ToolRegistry(listOf(failTool)), approval = { _, _ -> true }, maxSteps = 4)

        val result = engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { emitted += it })
        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertEquals("最终总结", result.finalAnswer)
        assertEquals(2, modelCalls.get())
        val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(1, toolMsgs.size)
        assertEquals("ERROR: Tool execution failed: 磁盘满了", toolMsgs.single().content)
        assertEquals(true, toolMsgs.single().toolIsError)
    }
}
