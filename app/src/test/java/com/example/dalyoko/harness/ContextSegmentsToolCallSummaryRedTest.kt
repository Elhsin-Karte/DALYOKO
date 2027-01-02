package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextSegmentsToolCallSummaryRedTest {
    private val q = 34.toChar()
    private val lf = 10.toChar()

    private fun jsonArgs(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(",") { (k, v) -> "${q}$k${q}:${q}$v${q}" }.let { "{$it}" }

    @Test
    fun c18SegmentTranscriptIncludesPureToolCallMessageBody() {
        val u1 = MessageEntity("u1", "c", null, MessageRoles.USER, "请帮我整理计划文件", createdAt = 1L)
        val args = jsonArgs("path" to "notes/plan_alpha_991.md", "content" to "草稿正文")
        val aTool = MessageEntity(
            "aTool", "c", "u1", MessageRoles.ASSISTANT, "",
            toolCallsJson = encodeToolCalls(listOf(ToolCall("call_9", "files_write", args))),
            createdAt = 2L,
        )
        val t1 = MessageEntity("t1", "c", "aTool", MessageRoles.TOOL, "已保存到工作区", toolCallId = "call_9", createdAt = 3L)
        val u2 = MessageEntity("u2", "c", "t1", MessageRoles.USER, "收到", createdAt = 4L)

        val segs = buildSegments(listOf(u1, aTool, t1, u2), maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        val seg0 = segs.first { "aTool" in it.messageIds }
        assertTrue(seg0.messageIds.containsAll(listOf("u1", "aTool", "t1")))
        assertTrue("segment transcript sent to summarizer must include files_write call, got: ${seg0.transcript}", seg0.transcript.contains("files_write"))
        assertTrue(seg0.transcript.contains("notes/plan_alpha_991.md") && seg0.transcript.contains("plan_alpha_991"))
        assertTrue(seg0.transcript.contains("【助手·工具调用】"))
        assertTrue(seg0.transcript.contains("请帮我整理计划文件") && seg0.transcript.contains("已保存到工作区"))
    }

    @Test
    fun c18SegmentKeywordsAndFocusSelectionReflectToolCallArguments() {
        val u1 = MessageEntity("u1", "c", null, MessageRoles.USER, "背景一", createdAt = 1L)
        val args = jsonArgs("path" to "configs/ytterbium_calibration_77.json")
        val aTool = MessageEntity(
            "aTool", "c", "u1", MessageRoles.ASSISTANT, "",
            toolCallsJson = encodeToolCalls(listOf(ToolCall("c1", "files_read", args))),
            createdAt = 2L,
        )
        val u2 = MessageEntity("u2", "c", "aTool", MessageRoles.USER, "背景二", createdAt = 3L)
        val a2 = MessageEntity("a2", "c", "u2", MessageRoles.ASSISTANT, "普通回复乙", createdAt = 4L)
        val path = listOf(u1, aTool, u2, a2)

        val segments = buildSegments(path)
        val target = segments.first { it.messageIds.contains("aTool") }
        assertTrue("keywords must index tool argument filename token, got ${target.keywords}", target.keywords.any { it.contains("ytterbium") })

        val sel = selectSegmentsForSummary(path, segments, focus = "ytterbium", keepRecentTurns = 0, maxSummarySegments = 16)
        assertTrue(
            "focus ytterbium must select segment whose transcript really contains the argument",
            sel.toSummarize.any { seg -> "aTool" in seg.messageIds && seg.transcript.contains("ytterbium_calibration_77") },
        )
    }

    @Test
    fun c18PolicyVersionBumpPreventsStaleToollessDbSummaryCacheHit() = runBlocking {
        val seg = buildSegments(listOf(
            MessageEntity("u1", "c", null, MessageRoles.USER, "写入参数文件", createdAt = 1L),
            MessageEntity(
                "a1", "c", "u1", MessageRoles.ASSISTANT, "",
                toolCallsJson = encodeToolCalls(listOf(ToolCall("c1", "files_write", jsonArgs("path" to "p.md")))),
                createdAt = 2L,
            ),
        )).first()

        assertTrue("summary policy version must advance beyond 2 to retire pre-fix toolless segment summaries", CURRENT_SUMMARY_POLICY_VERSION > 2)
        val oldKey = segmentSummaryCacheKey(seg.segmentKey, demoMode = false, profileId = "p", model = "m", summaryPolicyVersion = 2)
        val currentKey = segmentSummaryCacheKey(seg.segmentKey, demoMode = false, profileId = "p", model = "m")
        assertNotEquals(oldKey, currentKey)

        val dbRows = mutableMapOf(oldKey to SegmentSummarizer.CachedSummary("修复前不含工具调用的旧缓存摘要"))
        val (items, stats) = SegmentSummarizer.summarizeWithCache(
            segments = listOf(seg),
            branchLeafId = "leaf",
            cacheLookup = { segKey -> dbRows[segmentSummaryCacheKey(segKey, false, "p", "m")] },
            cacheStore = { s, summary -> dbRows[segmentSummaryCacheKey(s.segmentKey, false, "p", "m")] = SegmentSummarizer.CachedSummary(summary) },
            generate = { s -> "新生成摘要：" + s.transcript },
        )
        assertEquals(0, stats.cacheHits)
        assertEquals(1, stats.modelCallsMade)
        assertTrue(items[0].text.contains("files_write") && !items[0].text.contains("修复前不含工具调用"))
    }

    @Test
    fun c18PlainTextSegmentsUnchangedAndStableKeyPositiveControl() {
        val u = MessageEntity("u", "c", null, MessageRoles.USER, "温度约束 300K", createdAt = 1L)
        val a = MessageEntity("a", "c", "u", MessageRoles.ASSISTANT, "已记录约束条件", toolCallsJson = null, createdAt = 2L)
        val segs = buildSegments(listOf(u, a))
        assertEquals(1, segs.size)
        assertEquals(listOf("u", "a"), segs[0].messageIds)
        assertEquals("【用户】${lf}温度约束 300K${lf}${lf}【助手】${lf}已记录约束条件", segs[0].transcript)
        assertEquals(segs[0].transcript.length, segs[0].charCount)
        assertEquals(segs[0].segmentKey, buildSegments(listOf(u.copy(), a.copy())).first().segmentKey)
        assertTrue(segs[0].keywords.isNotEmpty())
    }
}
