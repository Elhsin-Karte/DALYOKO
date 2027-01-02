package com.example.dalyoko.data.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTogglePrefixBoundaryRedTest {
    private val lf = 10.toChar()

    @Test
    fun c17SelectionEndingRightAfterNewlineDoesNotTouchNextLineOrAddPhantomBullet() {
        val text = "a${lf}b${lf}c"
        val endOfFirstLineWithLf = "a${lf}".length
        val bullet = toggleLinePrefix(text, 0, endOfFirstLineWithLf, "- ")
        assertEquals("- a${lf}b${lf}c", bullet.text)

        val l1 = "x"
        val l2 = "y"
        val orderedInput = l1 + lf + l2 + lf + "z"
        val endOfTwoLinesWithLf = (l1 + lf + l2).length + 1
        val ordered = toggleLinePrefix(orderedInput, 0, endOfTwoLinesWithLf, "", ordered = true)
        assertEquals("1. x${lf}2. y${lf}z", ordered.text)

        val singleTrailingLf = "a${lf}"
        val single = toggleLinePrefix(singleTrailingLf, 0, singleTrailingLf.length, "- ")
        assertEquals("- a${lf}", single.text)
    }

    @Test
    fun c17H1ButtonOnOtherHeadingLevelReplacesMarkerInsteadOfStacking() {
        val t = "## 二级标题"
        val res = toggleLinePrefix(t, 0, t.length, "# ")
        assertEquals("# 二级标题", res.text)

        val t2 = "### 三级"
        val res2 = toggleLinePrefix(t2, 0, t2.length, "## ")
        assertEquals("## 三级", res2.text)

        val mixed = "# 甲${lf}## 乙${lf}普通行"
        val res3 = toggleLinePrefix(mixed, 0, mixed.length, "# ")
        assertEquals("# 甲${lf}# 乙${lf}# 普通行", res3.text)
    }

    @Test
    fun c17H1ToggleOffOnSelectedHeadingLineDoesNotCorruptUnselectedFollowingLine() {
        val firstLine = "# 标题"
        val text = firstLine + lf + "普通"
        val endOfFirstLineWithLf = firstLine.length + 1
        val res = toggleLinePrefix(text, 0, endOfFirstLineWithLf, "# ")
        assertEquals("标题${lf}普通", res.text)
        assertEquals("标题", res.text.substring(res.selectionStart, res.selectionEnd))
    }

    @Test
    fun c17FullSelectionToggleAndCollapsedCursorAndWrapPositiveControl() {
        val ab = "a${lf}b"
        val numbered = toggleLinePrefix(ab, 0, ab.length, "", ordered = true)
        assertEquals("1. a${lf}2. b", numbered.text)
        assertEquals(ab, toggleLinePrefix(numbered.text, 0, numbered.text.length, "", ordered = true).text)

        val bullets = toggleLinePrefix("甲${lf}乙", 0, "甲${lf}乙".length, "- ")
        assertEquals("- 甲${lf}- 乙", bullets.text)
        assertEquals("甲${lf}乙", toggleLinePrefix(bullets.text, 0, bullets.text.length, "- ").text)

        assertEquals("a${lf}- b${lf}c", toggleLinePrefix("a${lf}b${lf}c", 2, 2, "- ").text)

        val h1 = "# 标题"
        assertEquals("标题", toggleLinePrefix(h1, 0, h1.length, "# ").text)

        val wrapped = wrapSelection("hello world", 6, 11, "**", "**", "加粗")
        assertEquals("hello **world**", wrapped.text)
        assertTrue(wrapped.text.substring(wrapped.selectionStart, wrapped.selectionEnd) == "world")
    }
}
