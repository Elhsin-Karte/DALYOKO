package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextSegmentsWindowToolBodyRedTest {
    private val lf = 10.toChar().toString()

    @Test
    fun c37HugeToolArgumentsWithBlankContentAreWindowedUnderWindowCap() {
        val bigContent = "alpha_beta_gamma_delta_".repeat(400)
        val args = buildJsonObject {
            put("path", "src/big_module.kt")
            put("content", bigContent)
        }.toString()
        val a1 = MessageEntity(
            "a1", "c", null, MessageRoles.ASSISTANT, "",
            toolCallsJson = encodeToolCalls(listOf(ToolCall("c1", "files_write", args))),
            createdAt = 1L,
        )
        assertTrue("夹具前提：工具参数体本身应超过窗口上限", args.length > 8_000)

        val segs = buildSegments(listOf(a1), maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        assertTrue("超长工具调用参数必须按 maxPerMessageChars 切成多个滑窗片段而非单段直出，实际段数=" + segs.size, segs.size >= 4)
        assertTrue("每个滑窗片段 transcript 长度必须受窗口上限约束，实际最大=" + segs.maxOf { it.transcript.length }, segs.all { it.transcript.length <= 2_100 })
        assertTrue("纯工具调用消息切窗后各段 messageIds 应归属该消息", segs.all { it.messageIds == listOf("a1") })
        assertTrue("每个片段关键词都必须真实出现在该片段 transcript 中", segs.all { seg -> seg.keywords.all { kw -> seg.transcript.contains(kw, ignoreCase = true) } })
        assertTrue("首个滑窗必须保留工具名与路径前缀", segs.first().transcript.contains("files_write") && segs.first().transcript.contains("src/big_module.kt"))
        assertTrue("末个滑窗必须覆盖工具参数末尾不得截断丢失", segs.last().transcript.contains(bigContent.takeLast(30)))
    }

    @Test
    fun c37ManyToolCallMessagesRespectMaxSegmentCharsGroupingBudget() {
        val msgs = ArrayList<MessageEntity>()
        var pid: String? = null
        val u1 = MessageEntity("u1", "c", null, MessageRoles.USER, "连续执行一批写入", createdAt = 1L)
        msgs += u1
        pid = u1.id
        val args = buildJsonObject {
            put("path", "notes/chunk_record.md")
            put("content", "value-".repeat(120))
        }.toString()
        assertTrue("夹具前提：单次工具调用体在 500–1500 字之间", args.length in 500..1_500)
        for (i in 1..12) {
            val a = MessageEntity(
                "a$i", "c", pid, MessageRoles.ASSISTANT, "",
                toolCallsJson = encodeToolCalls(listOf(ToolCall("call_$i", "files_write", args))),
                createdAt = (2 * i).toLong(),
            )
            val t = MessageEntity("t$i", "c", a.id, MessageRoles.TOOL, "done", toolCallId = "call_$i", createdAt = (2 * i + 1).toLong())
            msgs += a
            msgs += t
            pid = t.id
        }

        val segs = buildSegments(msgs, maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        val maxLen = segs.maxOf { it.transcript.length }
        assertTrue("分组累计必须把工具调用体计入 maxSegmentChars，不得产出上万字巨型段，实际最大段长=" + maxLen, maxLen <= 5_000)
        val allIds = segs.flatMap { it.messageIds }
        assertTrue("分组切分不得丢失消息 id", allIds.containsAll(msgs.map { it.id }))
        assertTrue("分组内工具调用参数仍须保留在对应 transcript 中", segs.count { it.transcript.contains("files_write") } >= 3)
    }

    @Test
    fun c37LongContentAssistantWithToolCallsKeepsToolCallsInTranscriptAndKeywords() {
        val longContent = "背景说明与实验记录正文。".repeat(500)
        assertTrue("夹具前提：正文超过窗口上限", longContent.length > 2_000)
        val u = MessageEntity("u1", "c", null, MessageRoles.USER, "先说明背景再写文件", createdAt = 1L)
        val args = buildJsonObject {
            put("path", "notes/zirconium_sulfate_881.md")
            put("content", "Zr(SO4)2")
        }.toString()
        val aL = MessageEntity(
            "aL", "c", "u1", MessageRoles.ASSISTANT, longContent,
            toolCallsJson = encodeToolCalls(listOf(ToolCall("cL", "files_write", args))),
            createdAt = 2L,
        )

        val segs = buildSegments(listOf(u, aL), maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        val aSegs = segs.filter { it.messageIds == listOf("aL") }
        assertTrue("长正文应切成多个窗口片段，实际 aL 段数=" + aSegs.size, aSegs.size >= 3)
        assertTrue("长正文切窗后工具调用名与参数不得从 transcript 丢失", aSegs.all { it.transcript.contains("files_write") && it.transcript.contains("zirconium_sulfate_881") })
        assertTrue("sourceSpans 偏移仍须指向原消息 content 区间且该区间原文出现在 transcript 中", aSegs.all { seg ->
            seg.sourceSpans.all { sp ->
                sp.startOffset >= 0 && sp.endOffset <= aL.content.length && sp.endOffset > sp.startOffset &&
                    seg.transcript.contains(aL.content.substring(sp.startOffset, sp.endOffset))
            }
        })
        assertTrue("每个片段关键词都必须真实出现在 transcript 中", aSegs.all { seg -> seg.keywords.all { kw -> seg.transcript.contains(kw, ignoreCase = true) } })
        assertTrue("摘要策略版本须升级以隔离修复前不含工具调用 transcript 的旧缓存摘要", CURRENT_SUMMARY_POLICY_VERSION > 3)
    }

    @Test
    fun c37PlainTextSegmentsAndWindowCoveragePositiveControl() {
        val u = MessageEntity("u", "c", null, MessageRoles.USER, "短问题", createdAt = 1L)
        val a = MessageEntity("a", "c", "u", MessageRoles.ASSISTANT, "短回答", toolCallsJson = null, createdAt = 2L)
        val shortSegs = buildSegments(listOf(u, a))
        assertEquals(1, shortSegs.size)
        assertEquals("【用户】" + lf + "短问题" + lf + lf + "【助手】" + lf + "短回答", shortSegs[0].transcript)
        assertEquals(shortSegs[0].transcript.length, shortSegs[0].charCount)
        assertEquals(shortSegs[0].segmentKey, buildSegments(listOf(u.copy(), a.copy())).first().segmentKey)
        assertTrue(CURRENT_SUMMARY_POLICY_VERSION >= 3)

        val plainLong = "甲乙丙丁戊己庚辛".repeat(1_250)
        val m = MessageEntity("mL", "c", "u", MessageRoles.USER, plainLong, createdAt = 3L)
        val longSegs = buildSegments(listOf(m), maxSegmentChars = 4_000, maxPerMessageChars = 2_000)
        assertTrue(longSegs.size >= 5)
        val covered = BooleanArray(plainLong.length)
        for (seg in longSegs) {
            for (sp in seg.sourceSpans) {
                assertEquals("mL", sp.messageId)
                assertTrue(seg.transcript.contains(plainLong.substring(sp.startOffset, sp.endOffset)))
                for (i in sp.startOffset until sp.endOffset) covered[i] = true
            }
        }
        assertTrue("纯长正文滑窗覆盖区间必须完整无空洞", covered.all { it })
    }
}
