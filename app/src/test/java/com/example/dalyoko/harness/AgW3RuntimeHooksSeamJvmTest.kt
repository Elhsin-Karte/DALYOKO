package com.example.dalyoko.harness

import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgW3RuntimeHooksSeamJvmTest {

    @Test
    fun agentHookBlocksToolWithoutExecutionAndSpillsOversizedOutputAndReportsStop() = runBlocking {
        var step = 0
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                step++
                return when (step) {
                    1 -> ModelResponse(content = "", toolCalls = listOf(ToolCall("c1", "blocked_tool", "{}")))
                    2 -> ModelResponse(content = "", toolCalls = listOf(ToolCall("c2", "big_tool", "{}")))
                    else -> ModelResponse(content = "完成")
                }
            }
        }
        val blockedCount = mutableListOf<String>()
        val blockedTool = object : Tool {
            override val spec = ToolSpec("blocked_tool", "b", """{"type":"object"}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String {
                blockedCount.add(argumentsJson)
                return "should not run"
            }
        }
        val bigText = "0123456789".repeat(1000)
        val bigTool = object : Tool {
            override val spec = ToolSpec("big_tool", "big", """{"type":"object"}""", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String = bigText
        }
        val spilled = mutableMapOf<String, String>()
        var stoppedReason: AgentStopReason? = null
        val spillHook = ToolOutputSpillHook(thresholdChars = 500, inlineBudgetChars = 200) { name, content ->
            spilled[name] = content
            "spill-dir/$name"
        }
        val guardHook = object : AgentHook {
            override suspend fun beforeTool(call: ToolCall, spec: ToolSpec, argumentsJson: String): String? =
                if (call.name == "blocked_tool") "受保护规则禁止调用该工具" else null

            override suspend fun onStop(stopReason: AgentStopReason, steps: List<AgentStep>) {
                stoppedReason = stopReason
            }
        }
        val emitted = mutableListOf<AgentMessage>()
        val r = AgentEngine(
            provider,
            ToolRegistry(listOf(blockedTool, bigTool)),
            ApprovalHandler { _, _ -> true },
            hooks = listOf(guardHook, spillHook),
        ).run(listOf(AgentMessage(AgentRole.USER, "go")), onMessage = { emitted += it })

        assertEquals(AgentStopReason.COMPLETED, r.stopReason)
        assertEquals(0, blockedCount.size)
        assertEquals(AgentStopReason.COMPLETED, stoppedReason)
        assertTrue(spilled.values.single() == bigText)
        val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(2, toolMsgs.size)
        assertEquals(setOf("c1", "c2"), toolMsgs.mapNotNull { it.toolCallId }.toSet())
        assertEquals(true, toolMsgs[0].toolIsError)
        assertTrue(toolMsgs[0].content.contains("受保护规则禁止调用该工具"))
        assertTrue(toolMsgs[1].content.contains("spill-dir/") && toolMsgs[1].content.length < 600)
        assertEquals(true, toolMsgs[1].toolTruncated)
    }

    @Test
    fun doomLoopDetectorResetsOnSuccess() {
        val d = ToolDoomLoopDetector(maxIdenticalFailures = 4, maxAlternatingRounds = 3)
        repeat(3) { assertNull(d.recordFailure("t1|{}", "same error")) }
        d.recordSuccess()
        repeat(3) { assertNull(d.recordFailure("t1|{}", "same error")) }
        assertNotNull(d.recordFailure("t1|{}", "same error"))
    }

    @Test
    fun regexGuardSeparatesDangerousCombosFromLegitimateRegexesAndHonorsCancellation() = runBlocking {
        assertTrue(hasHighBacktrackPattern("^(?:.*a){30}$"))
        assertTrue(hasHighBacktrackPattern("(a+)+$"))
        assertFalse(hasHighBacktrackPattern("(ab|cd)+$"))
        assertFalse(hasHighBacktrackPattern("line_\\d{1,3}$"))
        assertFalse(hasHighBacktrackPattern("ERROR:"))

        val dir = File(System.getProperty("java.io.tmpdir"), "ag-w3-guard-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            File(dir, "a.txt").writeText("line_12\nother line\nline_3\n", Charsets.UTF_8)
            val tool = FileGrepTool { WorkspaceFiles(dir) }
            val ok = tool.execute("""{"query":"^line_\\d+$","regex":true,"path":"a.txt"}""")
            assertTrue(ok.contains("line_12"))
            try {
                tool.execute("""{"query":"(a+)+$","regex":true,"path":"a.txt"}""")
                fail("危险正则应该被拒绝")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("回溯"))
            }
            val manyDir = File(dir, "many").apply { mkdirs() }
            repeat(200) { File(manyDir, "f$it.txt").writeText("hello world ".repeat(500), Charsets.UTF_8) }
            coroutineScope {
                val job = launch { tool.execute("""{"query":"world","path":"many"}""") }
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyDiffWithoutTruncatedAttrStillParsesTotalsAndFoldCount() {
        val legacy = buildString {
            append("old.txt（+10 −10 行）\n")
            append("<<<DALYOKO_DIFF added=\"10\" deleted=\"10\">>>\n")
            append("+ added line\n- deleted line\n  …（中间 15 行差异已折叠）…\n")
            append(END_MARKER_TEXT)
            append("\n尾部说明包含 <<<END_DALYOKO_DIFF>>> 字样但不是行首标记\n")
        }
        val p = DiffSnippetCodec.parse(legacy)
        assertNotNull(p)
        p!!
        assertEquals(10, p.added)
        assertEquals(10, p.deleted)
        assertEquals(15, p.truncated)
        assertEquals(3, p.lines.size)
    }

    private companion object {
        const val END_MARKER_TEXT = "<<<END_DALYOKO_DIFF>>>"
    }
}
