package com.example.dalyoko.harness

import com.example.dalyoko.data.budget.BudgetExceededException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentBudgetPersistenceAuditJvmTest {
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

    private fun newBudgetEx() = BudgetExceededException("TASK_LIMIT", "本次任务预算已用完", "pool1", 1_000_000L, 0L)

    private fun threeToolProvider(modelCalls: AtomicInteger, ids: List<String> = listOf("tA", "tB", "tC")): ModelProvider =
        object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return if (n == 1) {
                    ModelResponse("", ids.map { ToolCall(it, "tool_$it", "{}") })
                } else {
                    ModelResponse("不应发生的后续模型回答")
                }
            }
        }

    @Test
    fun n145_budgetCancelPersistenceRetriesWithSameClientIdAndPairsEveryToolCall() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val budgetEx = newBudgetEx()
        val bRuns = AtomicInteger(0)
        val cRuns = AtomicInteger(0)
        val bCancelAttempts = AtomicInteger(0)
        val bCancelClientIds = mutableListOf<String?>()
        val persisted = mutableListOf<AgentMessage>()

        val okTool = FakeTool(toolSpec("tool_tA")) { "前置工具成功" }
        val budgetTool = FakeTool(toolSpec("tool_tB")) { bRuns.incrementAndGet(); throw budgetEx }
        val laterTool = FakeTool(toolSpec("tool_tC")) { cRuns.incrementAndGet(); "不应执行" }
        val engine = AgentEngine(threeToolProvider(modelCalls), ToolRegistry(listOf(okTool, budgetTool, laterTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { msg ->
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "tB" && msg.toolIsError == true) {
                    bCancelClientIds += msg.clientMessageId
                    val attempt = bCancelAttempts.incrementAndGet()
                    if (attempt == 1) throw IllegalStateException("首次取消结果落库失败")
                }
                persisted += msg
            })
        }

        assertSame("original BudgetExceededException must propagate", budgetEx, outcome.exceptionOrNull())
        assertEquals(1, modelCalls.get())
        assertEquals(1, bRuns.get())
        assertEquals(0, cRuns.get())
        assertEquals("first failed cancellation persist must be retried and succeed on 2nd attempt", 2, bCancelAttempts.get())
        assertEquals(1, bCancelClientIds.toSet().size)
        assertNotNull("cancellation message must carry non-null clientMessageId", bCancelClientIds.first())

        val persistedToolIds = persisted.filter { it.role == AgentRole.TOOL }.mapNotNull { it.toolCallId }
        assertEquals(3, persistedToolIds.size)
        assertEquals(setOf("tA", "tB", "tC"), persistedToolIds.toSet())
    }

    @Test
    fun n145_persistentCancelFailureIsBoundedToThreeAttemptsAndDoesNotStarveOtherCalls() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val budgetEx = newBudgetEx()
        val bAttempts = AtomicInteger(0)
        val persisted = mutableListOf<AgentMessage>()
        val aTool = FakeTool(toolSpec("tool_tA")) { "A ok" }
        val budgetTool = FakeTool(toolSpec("tool_tB")) { throw budgetEx }
        val cTool = FakeTool(toolSpec("tool_tC")) { "C should not run" }
        val engine = AgentEngine(threeToolProvider(modelCalls), ToolRegistry(listOf(aTool, budgetTool, cTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { msg ->
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "tB" && msg.toolIsError == true) {
                    bAttempts.incrementAndGet()
                    throw IllegalStateException("数据库持续不可用")
                }
                persisted += msg
            })
        }

        assertSame(budgetEx, outcome.exceptionOrNull())
        assertEquals("bounded retries: exactly 3 attempts for failing cancellation persist", 3, bAttempts.get())
        assertEquals(1, modelCalls.get())
        val ids = persisted.filter { it.role == AgentRole.TOOL }.mapNotNull { it.toolCallId }.toSet()
        assertEquals(setOf("tA", "tC"), ids)
    }

    @Test
    fun n145_cancellationRecoverySurvivesPersistenceExceptionAndPreservesOriginalCancellation() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val cancelEx = CancellationException("user cancelled turn")
        val aAttempts = AtomicInteger(0)
        val bRuns = AtomicInteger(0)
        val persisted = mutableListOf<AgentMessage>()
        val cancelTool = FakeTool(toolSpec("tool_tA")) { throw cancelEx }
        val bTool = FakeTool(toolSpec("tool_tB")) { bRuns.incrementAndGet(); "B ok" }
        val cTool = FakeTool(toolSpec("tool_tC")) { "C ok" }
        val engine = AgentEngine(threeToolProvider(modelCalls), ToolRegistry(listOf(cancelTool, bTool, cTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { msg ->
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "tA") {
                    aAttempts.incrementAndGet()
                    throw IllegalStateException("取消结果落库也失败")
                }
                persisted += msg
            })
        }

        assertSame("original CancellationException must not be replaced by persistence ISE", cancelEx, outcome.exceptionOrNull())
        assertEquals(3, aAttempts.get())
        assertEquals(0, bRuns.get())
        assertEquals(1, modelCalls.get())
        val ids = persisted.filter { it.role == AgentRole.TOOL }.mapNotNull { it.toolCallId }.toSet()
        assertEquals(setOf("tB", "tC"), ids)
    }

    @Test
    fun n145_budgetRecoveryDoesNotSwallowNewCancellationExceptionOrContinueLooping() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val budgetEx = newBudgetEx()
        var messagesAfterCancel = 0
        var threwCancel = false
        val budgetTool = FakeTool(toolSpec("tool_tA")) { throw budgetEx }
        val bTool = FakeTool(toolSpec("tool_tB")) { "B" }
        val cTool = FakeTool(toolSpec("tool_tC")) { "C" }
        val engine = AgentEngine(threeToolProvider(modelCalls), ToolRegistry(listOf(budgetTool, bTool, cTool)), approval = { _, _ -> true }, maxSteps = 5)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { msg ->
                if (threwCancel) messagesAfterCancel++
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "tA" && msg.toolIsError == true && !threwCancel) {
                    threwCancel = true
                    throw CancellationException("callback cancelled during recovery")
                }
            })
        }

        val err = outcome.exceptionOrNull()
        assertTrue("expected CancellationException to propagate out of recovery, got $err", err is CancellationException)
        assertNotSame(budgetEx, err)
        assertEquals("recovery loop must stop immediately once callback throws CancellationException", 0, messagesAfterCancel)
    }

    @Test
    fun n145_sideEffectPersistenceFailureDoesNotRerunToolOrLoseRemainingPairing() = runBlocking {
        val modelCalls = AtomicInteger(0)
        val persistErr = IllegalStateException("disk write failed after side effect")
        val t1Runs = AtomicInteger(0)
        val t2Runs = AtomicInteger(0)
        val persisted = mutableListOf<AgentMessage>()
        val t1 = FakeTool(toolSpec("tool_t1")) { t1Runs.incrementAndGet(); "SIDE_EFFECT_DONE" }
        val t2 = FakeTool(toolSpec("tool_t2")) { t2Runs.incrementAndGet(); "SECOND_EFFECT" }
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return if (n == 1) ModelResponse("", listOf(ToolCall("t1", "tool_t1", "{}"), ToolCall("t2", "tool_t2", "{}"))) else ModelResponse("不应继续")
            }
        }
        val engine = AgentEngine(provider, ToolRegistry(listOf(t1, t2)), approval = { _, _ -> true }, maxSteps = 4)

        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "执行")), onMessage = { msg ->
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "t1" && msg.content == "SIDE_EFFECT_DONE") {
                    throw persistErr
                }
                persisted += msg
            })
        }

        assertSame(persistErr, outcome.exceptionOrNull())
        assertEquals("side-effect tool must never be re-executed after persistence failure", 1, t1Runs.get())
        assertEquals("later tool in aborted batch must not run", 0, t2Runs.get())
        assertEquals(1, modelCalls.get())
        val toolErrors = persisted.filter { it.role == AgentRole.TOOL }
        assertEquals(setOf("t1", "t2"), toolErrors.mapNotNull { it.toolCallId }.toSet())
        assertTrue("any persisted recovery marker for failed-persist tools must be marked error, never fake success", toolErrors.all { it.toolIsError == true })
    }

    @Test
    fun n145_agentMessageDefaultClientIdIsNullAndEngineEmitsNonNullIds() = runBlocking {
        assertNull(AgentMessage(AgentRole.USER, "hello").clientMessageId)
        val emitted = mutableListOf<AgentMessage>()
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                ModelResponse("直接回答")
        }
        val engine = AgentEngine(provider, ToolRegistry(emptyList()), maxSteps = 2)
        engine.run(listOf(AgentMessage(AgentRole.USER, "你好")), onMessage = { emitted += it })
        assertEquals(1, emitted.size)
        assertNotNull(emitted.single().clientMessageId)
    }
}
