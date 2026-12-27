package com.example.dalyoko.harness.trial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialSegmentCodecTest {
    @Test
    fun segmentDiffApplyRoundTripsByteExactAcrossFormats() {
        val samples = listOf(
            "" to "第一行\n第二行",
            "a\nb\nc\n" to "a\nX\nc\n",
            "无尾换行L1\nL2\nL3" to "无尾换行L1\nM2\nL3\n追加",
            "CRLF行1\r\nCRLF行2\r\n尾\r\n" to "CRLF行1\r\n修改2\r\n尾\r\n",
            "L1\nL2\nL3\nL4\nL5\nL6\nL7\nL8" to "L1\n改2\nL3\nL4\n新4.5\nL5\n改6\nL7\n改8",
            "共同前缀\n" + "共同\n".repeat(300) to "共同前缀\n" + "共同\n".repeat(300) + "新增结尾\n",
        )
        for ((base, next) in samples) {
            val segs = TrialSegmentCodec.computeSegments(base, next)
            val restored = TrialSegmentCodec.applyAllSegments(base, segs)
            assertEquals(restored.toByteArray().size, next.toByteArray().size)
            assertTrue("expected exact match", next == restored)
            assertEquals(next, TrialSegmentCodec.applyAllSegments(base, TrialSegmentCodec.decode(TrialSegmentCodec.encode(segs))))
        }
    }

    @Test
    fun selectedSegmentMergeFromBIntoAMergesOnlyChosenSegment() {
        val base = (1..20).joinToString("\n") { "L$it" }
        val aText = base.replace("L2\n", "A改过的L2\n").replace("L2", "A改过的L2")
        val bText = base.replace("L10", "B改的L10").replace("L15", "B改的L15").replace("L16", "B改的L16")
        val bSegs = TrialSegmentCodec.computeSegments(base, bText)
        assertTrue("expected >=2 segments, got ${bSegs.size}", bSegs.size >= 2)

        val chosenIdx = bSegs.indices.filter { idx ->
            val seg = bSegs[idx]
            seg.newText.contains("B改的L15") || seg.newText.contains("B改的L16")
        }
        val chosen = chosenIdx.map { bSegs[it] }
        val merged = TrialSegmentCodec.applySegmentsToTarget(aText, chosen)
        assertTrue("merge should succeed: ${merged.reason}", merged.ok)
        assertTrue(merged.text.contains("A改过的L2"))
        assertTrue(merged.text.contains("B改的L15"))
        assertTrue(merged.text.contains("B改的L16"))
        assertFalse("unselected B change must not merge", merged.text.contains("B改的L10"))
        assertFalse("base L15 must be replaced", merged.text.lines().any { it == "L15" })
    }

    @Test
    fun conflictingTargetSegmentRejectedWithoutLenientFlag() {
        val base = "L1\nL2\nL3"
        val seg = TrialSegmentCodec.computeSegments(base, "L1\n目标段\nL3")
        val conflict = TrialSegmentCodec.applySegmentsToTarget("L1\n别人改过此行\nL3", seg)
        assertFalse(conflict.ok)
        assertEquals("L1\n别人改过此行\nL3", conflict.text)
        val confirmed = TrialSegmentCodec.applySegmentsToTarget("L1\n别人改过此行\nL3", seg, lenientAppend = true)
        assertTrue(confirmed.ok)
        assertTrue(confirmed.text.contains("目标段"))
    }

    @Test
    fun csvAndFormatChecksPassAndRejectBadFormats() {
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", "名称,数值\r\nA,1\r\nB,2\r\n".toByteArray()).first)
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", "\"a,b\",c\n\"1\"\"2\",3\n".toByteArray()).first)
        assertFalse(TrialFormatChecks.verifyNonPdf("CSV", "名称,数值\n只有一列\n又多,一,列\n".toByteArray()).first)
        assertFalse(TrialFormatChecks.verifyNonPdf("CSV", "A,B\n\"未闭合,1\n".toByteArray()).first)
        assertTrue(TrialFormatChecks.verifyNonPdf("MD", "# 标题\n\n```\ncode\n```\n".toByteArray()).first)
        assertFalse(TrialFormatChecks.verifyNonPdf("MD", "# 标题\n```\n未闭合".toByteArray()).first)
        assertFalse(TrialFormatChecks.verifyNonPdf("TXT", byteArrayOf(0xC3.toByte(), 0x28.toByte())).first)

        val mdTable = "| 名称 | 数量 |\n| --- | --- |\n| 甲 | 1 |\n| 乙 | 2 |\n"
        val csv = TrialFormatChecks.markdownToCsv(mdTable)
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", csv.toByteArray()).first)
    }
}
