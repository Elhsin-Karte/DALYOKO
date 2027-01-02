package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownBackslashEscapeRedTest {
    private val bs = 92.toChar()
    private val bt = 96.toChar()
    private val dollar = 36.toChar()

    @Test
    fun c25EscapedAsteriskAndUnderscoreAreLiteralWithoutBackslashLeak() {
        val input = bs + "*a" + bs + "* 与 " + bs + "_foo" + bs + "_"
        assertEquals(
            "转义星号与下划线应输出字面符号且不带反斜杠、不触发斜体",
            listOf(MarkdownPlainText("*a* 与 _foo_")),
            parseMarkdownInline(input),
        )
    }

    @Test
    fun c25EscapedBacktickDoesNotOpenCodeSpanAndLaterPairStillMatches() {
        val inputA = bs.toString() + bt + "code" + bs + bt + " 与 " + bt + "real" + bt
        assertEquals(
            "成对转义反引号应作为字面反引号显示而不产生行内代码",
            listOf(MarkdownPlainText(bt + "code" + bt + " 与 "), MarkdownInlineCode("real")),
            parseMarkdownInline(inputA),
        )
        val inputB = bs.toString() + bt + "a" + bt + "b" + bt
        assertEquals(
            "被转义的反引号不得抢占后续未转义反引号对的配对",
            listOf(MarkdownPlainText(bt + "a"), MarkdownInlineCode("b")),
            parseMarkdownInline(inputB),
        )
    }

    @Test
    fun c25EscapedTildeDoesNotStrikeAndDoubleBackslashCollapsesToOne() {
        val input1 = bs + "~~del~~"
        assertEquals(
            "转义波浪号不得触发删除线且不留反斜杠",
            listOf(MarkdownPlainText("~~del~~")),
            parseMarkdownInline(input1),
        )
        val input2 = "a" + bs + bs + "b"
        assertEquals(
            "双反斜杠在非美元符号前也应折叠为单个字面反斜杠",
            listOf(MarkdownPlainText("a" + bs + "b")),
            parseMarkdownInline(input2),
        )
    }

    @Test
    fun c25UnescapedStylesCodeMathDollarEscapeAndParenMathPositiveControl() {
        val input = "**b** *i* ~~s~~ " + bt + "c" + bt + " " + dollar + "m" + dollar + " " + bs + dollar + "5"
        assertEquals(
            listOf(
                MarkdownPlainText("b", bold = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("i", italic = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("s", strikethrough = true),
                MarkdownPlainText(" "),
                MarkdownInlineCode("c"),
                MarkdownPlainText(" "),
                MarkdownInlineMath("m"),
                MarkdownPlainText(" " + dollar + "5"),
            ),
            parseMarkdownInline(input),
        )
        val parenMath = bs + "(c" + bs + ")"
        assertEquals(
            "反斜杠圆括号数学定界必须保持原契约不被普通标点转义吞掉",
            listOf(MarkdownInlineMath("c")),
            parseMarkdownInline(parenMath),
        )
    }
}
