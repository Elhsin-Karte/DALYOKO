package com.example.dalyoko.harness

import com.example.dalyoko.data.local.diffTextLines
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgW3AgentLoopAndDiffRedJvmTest {

    @Test
    fun doomLoopIdenticalFailingToolCallStopsEarlyBeforeMaxSteps(): Unit = runBlocking {
        val modelCalls = AtomicInteger(0)
        val execCount = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                return ModelResponse(content = "", toolCalls = listOf(ToolCall("call_$n", "flaky_tool", "{\"path\":\"a.txt\"}")))
            }
        }
        val flaky = object : Tool {
            override val spec = ToolSpec("flaky_tool", "flaky", """{"type":"object","properties":{"path":{"type":"string"}}}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String {
                execCount.incrementAndGet()
                throw IllegalStateException("相同的持续超时错误")
            }
        }
        val r = AgentEngine(provider, ToolRegistry(listOf(flaky)), ApprovalHandler { _, _ -> true }, maxSteps = 12)
            .run(listOf(AgentMessage(AgentRole.USER, "go")))
        assertEquals("相同参数工具连续失败应提前判死循环停止，而不是跑满 maxSteps=12", AgentStopReason.TOOL_ERROR, r.stopReason)
        assertTrue("工具执行次数应远小于 12（实际 ${execCount.get()}，模型调用 ${modelCalls.get()}）", execCount.get() <= 5)
        assertTrue(r.steps.any { it.kind == AgentStepKind.ERROR && (it.title.contains("循环") || it.detail.contains("循环") || it.detail.contains("重复")) })
    }

    @Test
    fun doomLoopAlternatingFailingToolsStopsEarly(): Unit = runBlocking {
        val modelCalls = AtomicInteger(0)
        val execCount = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = modelCalls.incrementAndGet()
                val name = if (n % 2 == 1) "tool_alpha" else "tool_beta"
                return ModelResponse(content = "", toolCalls = listOf(ToolCall("call_$n", name, "{}")))
            }
        }
        val makeTool = { nm: String ->
            object : Tool {
                override val spec = ToolSpec(nm, nm, """{"type":"object"}""", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String): String {
                    execCount.incrementAndGet()
                    throw IllegalStateException("固定错误")
                }
            }
        }
        val r = AgentEngine(provider, ToolRegistry(listOf(makeTool("tool_alpha"), makeTool("tool_beta"))), ApprovalHandler { _, _ -> true }, maxSteps = 12)
            .run(listOf(AgentMessage(AgentRole.USER, "go")))
        assertEquals("两个工具错误间来回打转应在达到 maxSteps 前停机", AgentStopReason.TOOL_ERROR, r.stopReason)
        assertTrue("模型调用次数应 <= 8（实际 ${modelCalls.get()}，执行 ${execCount.get()}）", modelCalls.get() <= 8)
    }

    @Test
    fun bug16LargeDiffParsePreservesHeaderAddedDeletedAndTruncatedCount() {
        val before = (1..300).joinToString("\n") { "line-$it" } + "\n"
        val after = (1..300).joinToString("\n") { if (it <= 160) "line-$it-changed" else "line-$it" } + "\n"
        val all = diffTextLines(before, after)
        val expAdded = all.count { it.kind == com.example.dalyoko.data.local.DiffKind.RIGHT_ONLY }
        val expDeleted = all.count { it.kind == com.example.dalyoko.data.local.DiffKind.LEFT_ONLY }
        val maxLines = 40
        val encoded = DiffSnippetCodec.encode("notes.txt", before, after, maxLines = maxLines)
        val p = DiffSnippetCodec.parse(encoded)
        assertNotNull(p)
        p!!
        assertEquals("解析应读取头部声明的总 added 而不是可见行重算值", expAdded, p.added)
        assertEquals("解析应读取头部声明的总 deleted 而不是可见行重算值", expDeleted, p.deleted)
        assertEquals("truncated 应记录被折叠的中间行数", all.size - maxLines, p.truncated)
    }

    @Test
    fun bug16LiteralEndMarkerLineInsideDiffedContentDoesNotTruncateParse() {
        val before = "alpha\n<<<END_DALYOKO_DIFF>>>\ngamma\n"
        val after = "alpha\n<<<END_DALYOKO_DIFF>>>\ngamma-changed\n"
        val encoded = DiffSnippetCodec.encode("f.txt", before, after)
        val p = DiffSnippetCodec.parse(encoded)
        assertNotNull(p)
        p!!
        assertTrue("正文里恰好含结束标记字符串的行不应提前截断 diff（实际解析行 ${p.lines.map { it.text }}）", p.lines.any { it.text == "gamma-changed" })
        assertEquals(1, p.added)
        assertEquals(1, p.deleted)
        assertEquals(0, p.truncated)
    }
}
