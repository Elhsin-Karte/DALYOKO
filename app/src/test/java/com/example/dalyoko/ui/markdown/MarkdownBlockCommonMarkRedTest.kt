package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockCommonMarkRedTest {
    private fun headingText(level: Int, text: String): List<MarkdownBlock> =
        listOf(MarkdownHeading(level, if (text.isEmpty()) emptyList() else listOf(MarkdownPlainText(text))))

    private fun para(text: String): List<MarkdownBlock> =
        listOf(MarkdownParagraph(listOf(MarkdownPlainText(text))))

    @Test
    fun c38AtxHeadingStripsOptionalClosingHashSequence() {
        val tab = 9.toChar().toString()
        assertEquals("closing hashes must be stripped", headingText(2, "foo"), parseMarkdown("## foo ##"))
        assertEquals("trailing spaces after closing hashes allowed", headingText(3, "foo"), parseMarkdown("### foo ###   "))
        assertEquals("tab after closing hashes allowed", headingText(2, "bar"), parseMarkdown("## bar ##" + tab))
        assertEquals("closing sequence may be longer than opening", headingText(1, "foo"), parseMarkdown("# foo ##########"))
        assertEquals("chinese heading closing hashes", headingText(2, "标题"), parseMarkdown("## 标题 ##"))
        assertEquals("tab before closing hashes", headingText(4, "qux"), parseMarkdown("#### qux" + tab + "##"))
        assertEquals("heading consisting only of closing sequence is empty", headingText(3, ""), parseMarkdown("### ###"))
    }

    @Test
    fun c38OrderedListMarkerUsesAsciiDigitsAndNineDigitLimit() {
        val fullwidth = 0xFF11.toChar().toString() + 0xFF12.toChar().toString()
        val arabicIndic = 0x0661.toChar().toString()
        val fullwidthLine = fullwidth + ". 项目"
        val arabicLine = arabicIndic + ". item"
        val tenDigitsDot = "1234567890. ten digits"
        val tenDigitsParen = "1234567890) ten digits"
        val thirteenDigits = "1234567890123. thirteen"

        assertEquals("fullwidth digits are not CommonMark ordered markers", para(fullwidthLine), parseMarkdown(fullwidthLine))
        assertEquals("Arabic-Indic digits are not CommonMark ordered markers", para(arabicLine), parseMarkdown(arabicLine))
        assertEquals("10-digit marker exceeds 1-9 digit limit", para(tenDigitsDot), parseMarkdown(tenDigitsDot))
        assertEquals("10-digit paren marker exceeds 1-9 digit limit", para(tenDigitsParen), parseMarkdown(tenDigitsParen))
        assertEquals("13-digit marker exceeds limit", para(thirteenDigits), parseMarkdown(thirteenDigits))
    }

    @Test
    fun c38BlockParsingPositiveControls() {
        assertEquals("plain heading", headingText(1, "foo"), parseMarkdown("# foo"))
        assertEquals("empty heading", headingText(2, ""), parseMarkdown("## "))
        assertEquals("closing hashes followed by text are content", headingText(3, "foo ### b"), parseMarkdown("### foo ### b"))
        assertEquals("hash attached to word is content", headingText(1, "foo#"), parseMarkdown("# foo#"))
        assertEquals("hash followed immediately by digit is paragraph", para("#5 bolt"), parseMarkdown("#5 bolt"))
        assertEquals("seven hashes is paragraph", para("####### seven"), parseMarkdown("####### seven"))
        assertEquals("nine digits is valid ordered list", listOf(MarkdownList(true, listOf(listOf(MarkdownPlainText("nine"))))), parseMarkdown("123456789. nine"))
        assertEquals("zero number valid ordered list", listOf(MarkdownList(true, listOf(listOf(MarkdownPlainText("zero"))))), parseMarkdown("0. zero"))
        assertEquals("paren delimiter valid ordered list", listOf(MarkdownList(true, listOf(listOf(MarkdownPlainText("ans"))))), parseMarkdown("42) ans"))
        assertEquals("bullet list still works", listOf(MarkdownList(false, listOf(listOf(MarkdownPlainText("item"))))), parseMarkdown("- item"))
        assertTrue("heading list non-empty", parseMarkdown("# ok").isNotEmpty())
    }
}
