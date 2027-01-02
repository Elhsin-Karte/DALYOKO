package com.example.dalyoko.harness.trial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialPlainTextExportRedTest {
    private val lf = 10.toChar()
    private val cr = 13.toChar()
    private val bt = 96.toChar()

    @Test
    fun c29FencedCodeBlocksKeepContentVerbatimAndHideFenceDelimitersAndLanguage() {
        val fence3 = bt.toString().repeat(3)
        val tilde3 = "~".repeat(3)
        val md = listOf(
            "# 示例",
            fence3 + "python",
            "# 注释保留",
            "value = a ** b",
            "name = __init__",
            "left | right",
            fence3,
            tilde3 + "bash",
            "cmd = echo a | b",
            "~~~~",
            "正文 **加粗**",
        ).joinToString(cr.toString() + lf.toString())
        val out = TrialFormatChecks.markdownToPlainText(md)
        val expected = listOf(
            "示例",
            "# 注释保留",
            "value = a ** b",
            "name = __init__",
            "left | right",
            "cmd = echo a | b",
            "正文 加粗",
        )
        assertEquals(expected, out.trimEnd().split(lf))
    }

    @Test
    fun c29BlockquoteHeadingsIndentedAtxAndHorizontalRulesRenderCleanly() {
        val md = listOf(
            "> # 引用内标题",
            "> > 嵌套引用",
            "  # 缩进标题",
            "#",
            "---",
            "***",
            "___",
            "> ## 引用二级标题",
        ).joinToString(lf.toString())
        val out = TrialFormatChecks.markdownToPlainText(md)
        assertEquals(listOf("引用内标题", "嵌套引用", "缩进标题", "", "引用二级标题"), out.trimEnd().split(lf))
    }

    @Test
    fun c29InlineCodeSpansAndIntrawordUnderscoresSurvivePlainTextExport() {
        val line1 = "计算 " + bt + "a**b" + bt + " 与 " + bt + "x|y" + bt + " 以及 " + bt + "__init__" + bt +
            " 方法，" + bt + "**加粗**" + bt + " 原样。"
        val line2 = "普通 **加粗** 与 __粗体__ 保留文字，foo__bar__baz 与 snake_case_name 保留下划线。"
        val out = TrialFormatChecks.markdownToPlainText(line1 + lf + line2)
        assertEquals(
            listOf(
                "计算 a**b 与 x|y 以及 __init__ 方法，**加粗** 原样。",
                "普通 加粗 与 粗体 保留文字，foo__bar__baz 与 snake_case_name 保留下划线。",
            ),
            out.trimEnd().split(lf),
        )
    }

    @Test
    fun c29PlainTextConversionPositiveControlAndDeterminism() {
        val md = listOf(
            "# 标题",
            "",
            "普通 **加粗** 文本",
            "",
            "| 名称 | 数值 |",
            "| --- | --- |",
            "| A | 12 |",
            "",
        ).joinToString(lf.toString())
        val out = TrialFormatChecks.markdownToPlainText(md)
        assertTrue(out.startsWith("标题" + lf.toString()))
        assertTrue(out.endsWith(lf.toString()))
        assertFalse(out.contains("#"))
        assertFalse(out.contains("*"))
        assertFalse(out.contains("---"))
        assertTrue(out.lines().any { it.contains("名称") && it.contains("数值") })
        assertTrue(out.lines().any { it.contains("A") && it.contains("12") })
        assertEquals(out, TrialFormatChecks.markdownToPlainText(md))
        val csv = TrialFormatChecks.markdownToCsv("| 名称 | 数量 |" + lf + "| --- | --- |" + lf + "| 甲 | 1 |" + lf)
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", csv.toByteArray(Charsets.UTF_8)).first)
    }
}
