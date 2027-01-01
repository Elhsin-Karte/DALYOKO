package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSingleDollarAuditJvmTest {
    private val d = "${'$'}"

    @Test
    fun n140_unclosedPriceDollarBeforeCurrencyPairDoesNotEatLaterInlineMath() {
        val text = "费用 ${d}100 到 ${d}200，公式 ${d}x${d} 有效"
        assertEquals(
            listOf(
                MarkdownPlainText("费用 ${d}100 到 ${d}200，公式 "),
                MarkdownInlineMath("x"),
                MarkdownPlainText(" 有效"),
            ),
            parseMarkdownInline(text),
        )
        val para = parseMarkdown(text).single() as MarkdownParagraph
        assertEquals(
            listOf(
                MarkdownPlainText("费用 ${d}100 到 ${d}200，公式 "),
                MarkdownInlineMath("x"),
                MarkdownPlainText(" 有效"),
            ),
            para.content,
        )
    }

    @Test
    fun n140_unclosedDollarBeforeDoubleDollarBlockKeepsLaterBlockMathIntact() {
        assertEquals(
            listOf(
                MarkdownPlainText("未闭合 ${d}a 后接 "),
                MarkdownInlineMath("b"),
                MarkdownPlainText(" 结束"),
            ),
            parseMarkdownInline("未闭合 ${d}a 后接 ${d}${d}b${d}${d} 结束"),
        )
    }

    @Test
    fun n140_currencyAndNonMathDollarFollowedByDigitStayPlainWhileLaterMathWorks() {
        assertEquals(
            listOf(
                MarkdownPlainText("价格 ${d}50 或 ${d}80；后面 "),
                MarkdownInlineMath("a+b"),
                MarkdownPlainText(" 正确"),
            ),
            parseMarkdownInline("价格 ${d}50 或 ${d}80；后面 ${d}a+b${d} 正确"),
        )
        assertEquals(
            listOf(
                MarkdownPlainText("${d}x${d}5 与 "),
                MarkdownInlineMath("y"),
            ),
            parseMarkdownInline("${d}x${d}5 与 ${d}y${d}"),
        )
    }

    @Test
    fun n140_manyUnclosedDollarsAreLinearAndDoNotDisableFinalValidMath() {
        val prefix = "${d}a ".repeat(5000) + "公式 "
        val start = System.nanoTime()
        val parsed = parseMarkdownInline(prefix + "${d}z${d}")
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertEquals(
            listOf(MarkdownPlainText(prefix), MarkdownInlineMath("z")),
            parsed,
        )
        assertTrue("5000 unclosed dollars should parse quickly, took ${elapsedMs}ms", elapsedMs < 4000)
    }

    @Test
    fun n140_escapedDollarsAndStandardInlineMathContractUnchanged() {
        assertEquals(
            listOf(MarkdownPlainText("${d}5 与 ${d}6，但 "), MarkdownInlineMath("x\\${'$'}y"), MarkdownPlainText(" 有效")),
            parseMarkdownInline("\\${d}5 与 \\${d}6，但 ${d}x\\${d}y${d} 有效"),
        )
        assertEquals(listOf(MarkdownInlineMath("x")), parseMarkdownInline("${d}x${d}"))
        assertEquals(listOf(MarkdownPlainText("${d}x")), parseMarkdownInline("${d}x"))
        assertEquals(
            listOf(MarkdownPlainText("价格从 ${d}100 到 ${d}200 不等")),
            parseMarkdownInline("价格从 ${d}100 到 ${d}200 不等"),
        )
        assertEquals(
            listOf(MarkdownPlainText("费用约 ${d}0.05 到 ${d}0.10 元")),
            parseMarkdownInline("费用约 ${d}0.05 到 ${d}0.10 元"),
        )
        assertEquals(
            listOf(MarkdownInlineMath("a"), MarkdownPlainText(" "), MarkdownInlineMath("b")),
            parseMarkdownInline("${d}a${d} ${d}${d}b${d}${d}"),
        )
    }
}
