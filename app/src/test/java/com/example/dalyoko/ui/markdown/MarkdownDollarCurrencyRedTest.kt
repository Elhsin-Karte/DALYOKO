package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownDollarCurrencyRedTest {
    private fun paragraphContent(text: String): List<MarkdownInline> =
        (parseMarkdown(text).single() as MarkdownParagraph).content

    @Test
    fun c3_dollarDecimalPriceRangeMustRemainPlainText() {
        assertEquals(
            listOf(MarkdownPlainText("""费用约 ${'$'}0.05 到 ${'$'}0.10 元""")),
            paragraphContent("""费用约 ${'$'}0.05 到 ${'$'}0.10 元"""),
        )
    }

    @Test
    fun c3_dollarIntegerPriceRangeMustRemainPlainText() {
        assertEquals(
            listOf(MarkdownPlainText("""价格从 ${'$'}100 到 ${'$'}200 不等""")),
            paragraphContent("""价格从 ${'$'}100 到 ${'$'}200 不等"""),
        )
    }

    @Test
    fun c3_standardMathAndEscapedCurrencyContractUnchanged() {
        assertEquals(
            listOf(
                MarkdownPlainText("\$5 与 \$6，但 "),
                MarkdownInlineMath("x"),
                MarkdownPlainText(" 有效"),
            ),
            paragraphContent("""\${'$'}5 与 \${'$'}6，但 ${'$'}x${'$'} 有效"""),
        )
        val mixed = paragraphContent("""${'$'}a${'$'} ${'$'}${'$'}b${'$'}${'$'} \(c\) \[d\]""")
        assertEquals(
            listOf(
                MarkdownInlineMath("a"),
                MarkdownPlainText(" "),
                MarkdownInlineMath("b"),
                MarkdownPlainText(" "),
                MarkdownInlineMath("c"),
                MarkdownPlainText(" "),
                MarkdownInlineMath("d"),
            ),
            mixed,
        )
    }
}
