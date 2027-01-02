package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {
    @Test
    fun mathInTablesKeepsPipesEscapesAndFollowingCells() {
        val table = parseMarkdown("| A | B |\n|---|---|\n| \$P(A|B)\$ | tail |\n| \\(\\|x\\|\\) | ok |").single() as MarkdownTable
        assertEquals(MarkdownInlineMath("P(A|B)"), table.rows[0][0].single())
        assertEquals(MarkdownPlainText("tail"), table.rows[0][1].single())
        assertEquals(MarkdownInlineMath("\\|x\\|"), table.rows[1][0].single())
        assertEquals(MarkdownPlainText("ok"), table.rows[1][1].single())
    }

    @Test
    fun bracketDisplayMathUsesBlockOnlyWhenItSpansTheWholeLine() {
        assertEquals(MarkdownMathBlock("x^2"), parseMarkdown("\\[x^2\\]").single())
        assertTrue(parseMarkdown("\\[a\\] and \\[b\\]").single() is MarkdownParagraph)
    }

    @Test
    fun parsesHeadingsParagraphsListsAndQuotes() {
        val source = "# 标题\n\n第一段\n第二行\n\n- 甲\n- 乙\n\n1. 一\n2) 二\n\n> 引用\n> 下一行"

        assertEquals(
            listOf(
                MarkdownHeading(1, listOf(MarkdownPlainText("标题"))),
                MarkdownParagraph(listOf(MarkdownPlainText("第一段\n第二行"))),
                MarkdownList(
                    false,
                    listOf(
                        listOf(MarkdownPlainText("甲")),
                        listOf(MarkdownPlainText("乙")),
                    ),
                ),
                MarkdownList(
                    true,
                    listOf(
                        listOf(MarkdownPlainText("一")),
                        listOf(MarkdownPlainText("二")),
                    ),
                ),
                MarkdownQuote(listOf(MarkdownPlainText("引用\n下一行"))),
            ),
            parseMarkdown(source),
        )
    }

    @Test
    fun parsesBoldItalicNestedStylesAndLeavesIntrawordUnderscores() {
        val paragraph = parseMarkdown(
            "**bold** *italic* __strong__ _soft_ ***both*** snake_case_name",
        ).single() as MarkdownParagraph

        assertEquals(
            listOf(
                MarkdownPlainText("bold", bold = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("italic", italic = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("strong", bold = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("soft", italic = true),
                MarkdownPlainText(" "),
                MarkdownPlainText("both", bold = true, italic = true),
                MarkdownPlainText(" snake_case_name"),
            ),
            paragraph.content,
        )
        assertEquals(
            listOf(MarkdownPlainText("bold ", bold = true), MarkdownPlainText("italic", bold = true, italic = true)),
            (parseMarkdown("**bold *italic***").single() as MarkdownParagraph).content,
        )
    }

    @Test
    fun parsesAllFourInlineMathDelimiters() {
        val paragraph = parseMarkdown("\$a\$ \$\$b\$\$ \\(c\\) \\[d\\]")
            .single() as MarkdownParagraph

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
            paragraph.content,
        )
    }

    @Test
    fun parsesMultilineAndSingleLineMathBlocks() {
        val source = "\$\$\na+b\nc\n\$\$\n\n\$\$x\$\$\n\n\\[\ny=z\n\\]"

        assertEquals(
            listOf(
                MarkdownMathBlock("a+b\nc"),
                MarkdownMathBlock("x"),
                MarkdownMathBlock("y=z"),
            ),
            parseMarkdown(source),
        )
    }

    @Test
    fun escapedDollarsStayOutsideMathAndEscapedClosersRemainInLatex() {
        val paragraph = parseMarkdown("\\\$5 与 \\\$6，但 \$x\$ 有效")
            .single() as MarkdownParagraph
        assertEquals(
            listOf(
                MarkdownPlainText("$5 与 $6，但 "),
                MarkdownInlineMath("x"),
                MarkdownPlainText(" 有效"),
            ),
            paragraph.content,
        )
        assertEquals(
            listOf(MarkdownInlineMath("x\\\$y")),
            (parseMarkdown("\$x\\\$y\$").single() as MarkdownParagraph).content,
        )
    }

    @Test
    fun codeRegionsExcludeMathAndStyles() {
        val source = "```kotlin\nval x = \"\$not\$\"\n**raw**\n```\n\n`\$inline\$ **raw**`，公式 \$real\$"
        val blocks = parseMarkdown(source)

        assertEquals(
            MarkdownCodeBlock("kotlin", "val x = \"\$not\$\"\n**raw**"),
            blocks[0],
        )
        assertEquals(
            listOf(
                MarkdownInlineCode("\$inline\$ **raw**"),
                MarkdownPlainText("，公式 "),
                MarkdownInlineMath("real"),
            ),
            (blocks[1] as MarkdownParagraph).content,
        )
    }

    @Test
    fun fencedCodePreservesWhitespaceBlankLinesAndTildeFences() {
        val source = "~~~text\n  keep  \n\n\$not math\$ `code`\n~~~"
        assertEquals(
            listOf(MarkdownCodeBlock("text", "  keep  \n\n\$not math\$ `code`")),
            parseMarkdown(source),
        )
    }

    @Test
    fun maliciousHtmlAndImagesAreOnlyTextWhileSafeLinksAreParsed() {
        val source = "<script>alert(1)</script>\n<img src=x onerror=alert(1)> " +
            "[链接](https://example.com) ![图片](x)"

        assertEquals(
            listOf(
                MarkdownParagraph(
                    listOf(
                        MarkdownPlainText("<script>alert(1)</script>\n<img src=x onerror=alert(1)> "),
                        MarkdownLink("链接", "https://example.com"),
                        MarkdownPlainText(" ![图片](x)"),
                    ),
                ),
            ),
            parseMarkdown(source),
        )
    }

    @Test
    fun unclosedInlineStructuresRemainPlainText() {
        val sources = listOf(
            "`code",
            "\$x",
            "\$\$x",

            "\\(x",
            "\\[x",
            "**bold",
            "__bold",
            "*italic",
            "_italic",
        )

        for (source in sources) {
            assertEquals(
                source,
                listOf(MarkdownParagraph(listOf(MarkdownPlainText(source)))),
                parseMarkdown(source),
            )
        }
    }

    @Test
    fun unclosedBlockStructuresRemainPlainText() {
        val unclosedFence = "```txt\n**raw** \$x\$"
        val unclosedDollars = "\$\$\n*x*"
        val unclosedBracket = "\\[\n**raw**"

        for (source in listOf(unclosedFence, unclosedDollars, unclosedBracket)) {
            assertEquals(
                listOf(MarkdownParagraph(listOf(MarkdownPlainText(source)))),
                parseMarkdown(source),
            )
        }
    }

    @Test
    fun everyArbitraryTruncationIsSafe() {
        val source = "# 标题🙂\r\n\r\n**粗体 *斜体*** \$x+y\$ \\[z\\]\r\n" +
            "```text\r\n未闭合代码 ` \$ \r\n\r\n> 引用\r\n- 项目"

        for (end in 0..source.length) {
            parseMarkdown(source.substring(0, end))
        }
        assertTrue(parseMarkdown(source).isNotEmpty())
    }

    @Test
    fun normalizesCrlfAndPreservesUnicodeAndCodeText() {
        val source = "# 你好 👋\r\n\r\n段落🙂\r\n下一行\r\n\r\n```text\r\n\$原样\$ 👍\r\n```"
        val blocks = parseMarkdown(source)

        assertEquals(MarkdownHeading(1, listOf(MarkdownPlainText("你好 👋"))), blocks[0])
        assertEquals(MarkdownParagraph(listOf(MarkdownPlainText("段落🙂\n下一行"))), blocks[1])
        assertEquals(MarkdownCodeBlock("text", "\$原样\$ 👍"), blocks[2])
    }

    @Test
    fun longAndRepeatedUnclosedInputTerminatesWithIntactText() {
        val longUnicode = "汉🙂".repeat(50_000)
        val longResult = parseMarkdown(longUnicode).single() as MarkdownParagraph
        assertEquals(listOf(MarkdownPlainText(longUnicode)), longResult.content)

        val repeatedUnclosedMath = "\\(".repeat(20_000)
        val mathResult = parseMarkdown(repeatedUnclosedMath).single() as MarkdownParagraph
        assertEquals(listOf(MarkdownPlainText(repeatedUnclosedMath)), mathResult.content)
    }
}

