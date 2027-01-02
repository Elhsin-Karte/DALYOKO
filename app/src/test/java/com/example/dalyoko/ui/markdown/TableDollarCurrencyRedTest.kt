package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TableDollarCurrencyRedTest {
    @Test
    fun mergeCurrencyDollarSpansAcrossColumnsDoNotSwallowTablePipes() {
        val d = 36.toChar().toString()
        val lf = 10.toChar().toString()
        val spaced = listOf("| A | B | C |", "|---|---|---|", "| " + d + "5 | 10" + d + " | end |").joinToString(lf)
        val t1 = parseMarkdown(spaced).single() as MarkdownTable
        assertEquals(1, t1.rows.size)
        val row1 = t1.rows[0]
        assertTrue("首列货币金额不能被识别成跨列数学公式", row1[0].none { it is MarkdownInlineMath })
        assertEquals(listOf(MarkdownPlainText("end")), row1[2])
        assertTrue(row1[1].none { it is MarkdownInlineMath })

        val tight = listOf("| A | B | C |", "|---|---|---|", "| " + d + "5|" + "6" + d + " | tail |").joinToString(lf)
        val t2 = parseMarkdown(tight).single() as MarkdownTable
        val row2 = t2.rows[0]
        assertTrue("无空格相邻货币数字间竖线也不得被吞进公式", row2[0].none { it is MarkdownInlineMath })
        assertEquals(listOf(MarkdownPlainText("tail")), row2[2])
    }

    @Test
    fun mergeTableMathAndEscapedPipePositiveControl() {
        val d = 36.toChar().toString()
        val bs = 92.toChar().toString()
        val lf = 10.toChar().toString()
        val goodMath = listOf(
            "| A | B |",
            "|---|---|",
            "| " + d + "P(A|B)" + d + " | tail |",
            "| " + d + "1+x" + d + " | ok |",
            "| a" + bs + "|b | c |",
        ).joinToString(lf)
        val rows = (parseMarkdown(goodMath).single() as MarkdownTable).rows
        assertEquals(3, rows.size)
        assertEquals(listOf(MarkdownInlineMath("P(A|B)")), rows[0][0])
        assertEquals(listOf(MarkdownPlainText("tail")), rows[0][1])
        assertEquals(listOf(MarkdownInlineMath("1+x")), rows[1][0])
        assertEquals(listOf(MarkdownPlainText("ok")), rows[1][1])
        assertTrue(rows[2][1] == listOf(MarkdownPlainText("c")))
        assertEquals(2, rows[2].size)
    }
}
