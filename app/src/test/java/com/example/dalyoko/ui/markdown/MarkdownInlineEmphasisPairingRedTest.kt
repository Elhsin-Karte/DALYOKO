package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownInlineEmphasisPairingRedTest {
    @Test
    fun c31OuterStarClosesAcrossInnerUnclosedOtherMarkerOpener() {
        assertEquals(
            listOf(MarkdownPlainText("foo _bar", italic = true), MarkdownPlainText(" baz_")),
            parseMarkdownInline("*foo _bar* baz_"),
        )
        assertEquals(
            listOf(MarkdownPlainText("foo *bar", italic = true), MarkdownPlainText(" baz*")),
            parseMarkdownInline("_foo *bar_ baz*"),
        )
    }

    @Test
    fun c31MismatchedDoubleStarCloserDoesNotFlipBoldToNegativeOrLeakItalic() {
        assertEquals(
            listOf(MarkdownPlainText("*"), MarkdownPlainText("a b", italic = true), MarkdownPlainText(" 后续普通")),
            parseMarkdownInline("**a *b** 后续普通"),
        )
    }

    @Test
    fun c31SplitInnerDoubleStarTokenDoesNotMisassignBoldToFollowingPlainText() {
        assertEquals(
            listOf(MarkdownPlainText("a b c", italic = true), MarkdownPlainText(" 尾段")),
            parseMarkdownInline("*a **b* c** 尾段"),
        )
    }

    @Test
    fun c31StandardAndNestedInlineStylesPositiveControl() {
        assertEquals(
            listOf(
                MarkdownPlainText("粗体", bold = true),
                MarkdownPlainText(" 与 "),
                MarkdownPlainText("斜体", italic = true),
                MarkdownPlainText(" 和 "),
                MarkdownPlainText("双样", bold = true, italic = true),
                MarkdownPlainText(" 与 "),
                MarkdownPlainText("删除", strikethrough = true),
                MarkdownPlainText(" 和 "),
                MarkdownInlineCode("`code_*_`".removePrefix("`").removeSuffix("`")),
            ),
            parseMarkdownInline("**粗体** 与 *斜体* 和 ***双样*** 与 ~~删除~~ 和 `code_*_`"),
        )
        assertEquals(
            listOf(MarkdownPlainText("bold ", bold = true), MarkdownPlainText("italic", bold = true, italic = true)),
            parseMarkdownInline("**bold *italic***"),
        )
    }
}
