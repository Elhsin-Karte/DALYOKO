package com.example.dalyoko.harness.trial

import com.example.dalyoko.ui.markdown.MarkdownCodeBlock
import com.example.dalyoko.ui.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialFormatFenceStateRedTest {
    private fun checkMd(md: String) = TrialFormatChecks.verifyNonPdf("MD", md.toByteArray(Charsets.UTF_8))

    @Test
    fun c12NonClosingFenceSuffixLineInsideCodeBlockDoesNotCountAsCloser() {
        val md = "# 演示\n\n```text\n示例：\n```not-a-closing-fence\n仍是代码内容\n```\n\n结尾段落\n"
        val res = checkMd(md)
        assertTrue("code block with non-closing backtick-suffix content line is properly closed, got $res", res.first)
        assertEquals(1, parseMarkdown(md).filterIsInstance<MarkdownCodeBlock>().size)
        assertFalse("带非空后缀的行不闭合代码块，EOF 仍开启时必须判未闭合", checkMd("```\n```not-close\n仍未闭合\n").first)
    }

    @Test
    fun c12FourBacktickFenceWithInnerTripleBacktickLineClosesProperly() {
        val md = "# 嵌套示例\n\n````markdown\n示例闭合写法是单独一行：\n```\n上面那行三反引号不会闭合四反引号块\n````\n"
        val res = checkMd(md)
        assertTrue("four-backtick fence is only closed by >=4 backticks, got $res", res.first)
        assertEquals(1, parseMarkdown(md).filterIsInstance<MarkdownCodeBlock>().size)
    }

    @Test
    fun c12BacktickInInfoStringLineIsParagraphNotFenceOpener() {
        val md = "# 说明\n\n``` `code` 这行含反引号所以不是围栏起始而是普通段落\n\n正文\n"
        val blocks = parseMarkdown(md).filterIsInstance<MarkdownCodeBlock>()
        assertEquals("app parser treats backtick-containing info line as paragraph, not code block", 0, blocks.size)
        val res = checkMd(md)
        assertTrue("line rejected as fence opener by parseMarkdown must not be counted as unclosed fence, got $res", res.first)
        assertFalse("未闭合波浪号围栏必须判未闭合", checkMd("~~~\n未闭合波浪号").first)
    }

    @Test
    fun c12GenuinelyUnclosedFenceAndTildeFencesPositiveControl() {
        assertFalse(checkMd("# 标题\n```\n未闭合").first)
        assertTrue(checkMd("# 标题\n\n```\ncode\n```\n").first)
        assertTrue(checkMd("~~~kotlin\nval x = 1\n~~~\n").first)
    }
}
