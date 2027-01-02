package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactorToolCallCoverageRedTest {
    private val q = 34.toChar()
    private val lf = 10.toChar()

    private fun jsonArgs(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(",") { (k, v) -> "${q}$k${q}:${q}$v${q}" }.let { "{$it}" }

    @Test
    fun c15PureToolCallAssistantMessageAppearsInFullCoverageChunks() {
        val u1 = MessageEntity("m1", "c", null, MessageRoles.USER, "请把目标文件里的键长常量改掉", createdAt = 1L)
        val editArgs = jsonArgs("path" to "src/chem/Crystal.kt", "oldText" to "1.54", "newText" to "1.56")
        val aTool = MessageEntity(
            "m2", "c", "m1", MessageRoles.ASSISTANT, "",
            toolCallsJson = encodeToolCalls(listOf(ToolCall(id = "call_1", name = "files_edit", argumentsJson = editArgs))),
            createdAt = 2L,
        )
        val toolResult = MessageEntity("m3", "c", "m2", MessageRoles.TOOL, "已局部修改 src/chem/Crystal.kt（替换完成）", toolCallId = "call_1", createdAt = 3L)
        val u2 = MessageEntity("m4", "c", "m3", MessageRoles.USER, "确认一下锇配合物溶剂热温度改为 175 摄氏度", createdAt = 4L)
        val path = listOf(u1, aTool, toolResult, u2)

        val chunks = ContextCompactor.buildFullCoverageChunks(path)
        val all = chunks.joinToString(lf.toString())
        assertTrue("pure tool-call request (files_edit) must appear in full-coverage chunks, got: $all", all.contains("files_edit"))
        assertTrue("new argument value 1.56 must appear, got: $all", all.contains("1.56"))
        assertTrue(all.contains("src/chem/Crystal.kt") && all.contains("175 摄氏度"))
        assertTrue(chunks.all { it.length <= ContextCompactor.MAX_TRANSCRIPT_CHARS })
    }

    @Test
    fun c15AssistantMixedContentAndMultipleToolCallsIncludeBothTextAndArguments() {
        val u1 = MessageEntity("m1", "c", null, MessageRoles.USER, "先查文档再检索晶体参数", createdAt = 1L)
        val calls = listOf(
            ToolCall(id = "c1", name = "files_read", argumentsJson = jsonArgs("path" to "docs/mercury_notes.md")),
            ToolCall(id = "c2", name = "files_search", argumentsJson = jsonArgs("query" to "HgI2 晶体结构 参数")),
        )
        val aMixed = MessageEntity(
            "m2", "c", "m1", MessageRoles.ASSISTANT, "我先读取目标文件再检索参数",
            toolCallsJson = encodeToolCalls(calls), createdAt = 2L,
        )
        val path = listOf(u1, aMixed)

        val all = ContextCompactor.buildFullCoverageChunks(path).joinToString(lf.toString())
        assertTrue("tool argument value must not be dropped from chunks: $all", all.contains("mercury_notes.md"))
        assertTrue(all.contains("HgI2 晶体结构 参数"))
        assertTrue(all.contains("我先读取目标文件再检索参数"))
        assertTrue(all.contains("files_read") && all.contains("files_search"))

        val transcript = ContextCompactor.buildTranscript(path)
        assertTrue("buildTranscript must also include tool call names/arguments: $transcript", transcript.contains("mercury_notes.md") && transcript.contains("HgI2 晶体结构 参数"))
        assertTrue(transcript.contains("我先读取目标文件再检索参数"))
    }

    @Test
    fun c15PrewarmSourceHashCoversToolCallsAndUsesUnambiguousFraming() {
        val u = MessageEntity("u1", "c", null, MessageRoles.USER, "帮我改文件", createdAt = 1L)
        val beforeA = MessageEntity("a1", "c", "u1", MessageRoles.ASSISTANT, "", toolCallsJson = null, createdAt = 2L)
        val afterArgs = jsonArgs("path" to "out/report.md", "content" to "SECRET-DRAFT-BODY")
        val afterA = beforeA.copy(toolCallsJson = encodeToolCalls(listOf(ToolCall("c1", "files_write", afterArgs))))
        val pathBefore = listOf(u, beforeA)
        val pathAfter = listOf(u, afterA)

        assertNotEquals(
            "sourceHash must change when toolCallsJson changes on the same message id and empty content",
            transcriptSourceHash(pathBefore), transcriptSourceHash(pathAfter),
        )
        val cachedBefore = PrewarmedSummary(
            text = "预热摘要（未包含后来出现的工具调用）",
            coveredMessageIds = pathBefore.map { it.id },
            sourceHash = transcriptSourceHash(pathBefore),
            strategyVersion = CURRENT_SUMMARY_POLICY_VERSION,
            completeCoverage = true,
        )
        assertFalse(
            "prewarm cache computed before toolCallsJson materialized must not be reused",
            canReusePrewarmedSummary(cachedBefore, pathAfter),
        )

        val single = MessageEntity("m1", "c", null, MessageRoles.USER, "abc${lf}m2|ASSISTANT|def", createdAt = 1L)
        val pair = listOf(
            MessageEntity("m1", "c", null, MessageRoles.USER, "abc", createdAt = 1L),
            MessageEntity("m2", "c", "m1", MessageRoles.ASSISTANT, "def", createdAt = 2L),
        )
        assertNotEquals(
            "length-unframed hash concatenation must not collide on delimiter shift",
            transcriptSourceHash(listOf(single)), transcriptSourceHash(pair),
        )
    }

    @Test
    fun c15PlainTextTranscriptAndPrewarmReusePositiveControl() {
        val u1 = MessageEntity("p1", "c", null, MessageRoles.USER, "目标：确定 N4 平面四方形配合物构型", createdAt = 1L)
        val a1 = MessageEntity("p2", "c", "p1", MessageRoles.ASSISTANT, "已确认四个 N 配体在同一平面", toolCallsJson = null, createdAt = 2L)
        val u2 = MessageEntity("p3", "c", "p2", MessageRoles.USER, "补充约束：溶剂为甲醇，温度不超过 60 度", createdAt = 3L)
        val path = listOf(u1, a1, u2)

        val chunks = ContextCompactor.buildFullCoverageChunks(path)
        assertEquals(1, chunks.size)
        assertTrue(chunks.first().contains("【用户】${lf}目标：确定 N4 平面四方形配合物构型"))
        assertTrue(chunks.first().contains("【助手】${lf}已确认四个 N 配体在同一平面"))
        assertTrue(chunks.first().contains("溶剂为甲醇，温度不超过 60 度"))

        val tr = ContextCompactor.buildTranscript(path)
        assertTrue(tr.contains("目标：确定 N4 平面四方形配合物构型") && tr.contains("溶剂为甲醇"))

        val blankAssistant = MessageEntity("b1", "c", "p1", MessageRoles.ASSISTANT, "   ", toolCallsJson = null, createdAt = 4L)
        assertFalse(ContextCompactor.buildTranscript(listOf(u1, blankAssistant)).contains("【助手】${lf}   "))

        val good = PrewarmedSummary("摘要正文", path.map { it.id }, transcriptSourceHash(path), CURRENT_SUMMARY_POLICY_VERSION, true)
        assertTrue(canReusePrewarmedSummary(good, path))
        assertFalse(canReusePrewarmedSummary(good, listOf(u1, a1, u2.copy(content = "补充约束：改为 80 度"))))
        assertFalse(canReusePrewarmedSummary(good.copy(completeCoverage = false), path))
    }
}
