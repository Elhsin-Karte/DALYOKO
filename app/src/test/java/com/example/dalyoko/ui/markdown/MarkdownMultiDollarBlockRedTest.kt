package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownMultiDollarBlockRedTest {
    private val dd = "${'$'}${'$'}"

    private fun inlineMathLatexOfSingleParagraph(input: String): List<String> {
        val blocks = parseMarkdown(input)
        assertTrue("一行内两段独立公式应解析为段落而非单个吞并的 MarkdownMathBlock：实际 $blocks", blocks.size == 1 && blocks[0] is MarkdownParagraph)
        return (blocks[0] as MarkdownParagraph).content.filterIsInstance<MarkdownInlineMath>().map { it.latex }
    }

    @Test
    fun c5_twoDollarMathSegmentsWithChineseBetweenMustStaySeparate() {
        val input = dd + "x^2" + dd + " 与 " + dd + "y^2" + dd
        assertEquals(listOf("x^2", "y^2"), inlineMathLatexOfSingleParagraph(input))
    }

    @Test
    fun c5_twoAdjacentDollarMathSegmentsOnOneLineMustStaySeparate() {
        val input = dd + "a" + dd + " " + dd + "b" + dd
        assertEquals(listOf("a", "b"), inlineMathLatexOfSingleParagraph(input))
    }

    @Test
    fun c5_genuineSingleLineMathBlockStillParsesAsMathBlock() {
        val input = dd + "x^2 + y^2" + dd
        assertEquals(listOf(MarkdownMathBlock("x^2 + y^2")), parseMarkdown(input))
    }
}
