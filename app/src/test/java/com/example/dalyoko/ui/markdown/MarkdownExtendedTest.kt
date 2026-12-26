package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownExtendedTest {
    @Test
    fun parsesGfmTablesWithOuterPipesAndAllAlignments() {
        val source = "| 普通 | 左 | 中 | 右 | 默认 |\n" +
            "| --- | :--- | :---: | ---: | :---: |\n" +
            "| **粗体** | `x\\|y` | [站点](https://example.com) | ~~删~~ | \$x+1\$ |\n" +
            "| 补齐 |"

        val table = parseMarkdown(source).single() as MarkdownTable
        assertEquals(5, table.headers.size)
        assertEquals(
            listOf(
                MarkdownTableAlignment.NONE,
                MarkdownTableAlignment.LEFT,
                MarkdownTableAlignment.CENTER,
                MarkdownTableAlignment.RIGHT,
                MarkdownTableAlignment.CENTER,
            ),
            table.alignments,
        )
        assertEquals(2, table.rows.size)
        assertEquals(listOf(MarkdownPlainText("粗体", bold = true)), table.rows[0][0])
        assertEquals(listOf(MarkdownInlineCode("x|y")), table.rows[0][1])
        assertEquals(listOf(MarkdownLink("站点", "https://example.com")), table.rows[0][2])
        assertEquals(listOf(MarkdownPlainText("删", strikethrough = true)), table.rows[0][3])
        assertEquals(listOf(MarkdownInlineMath("x+1")), table.rows[0][4])
        assertEquals(5, table.rows[1].size)
        assertEquals(emptyList<MarkdownInline>(), table.rows[1][4])
    }

    @Test
    fun tableWithoutOuterPipesPadsTruncatesAndUnescapesPipes() {
        val source = "A | B | C\n" +
            ":--- | :---: | ---:\n" +
            "1 | 2\n" +
            "a | b | c | EXTRA\n" +
            "`x\\|y` | plain \\| pipe | end"

        val table = parseMarkdown(source).single() as MarkdownTable
        assertEquals(
            listOf(
                MarkdownTableAlignment.LEFT,
                MarkdownTableAlignment.CENTER,
                MarkdownTableAlignment.RIGHT,
            ),
            table.alignments,
        )
        assertEquals(3, table.rows.size)
        assertEquals(listOf(MarkdownPlainText("1")), table.rows[0][0])
        assertEquals(emptyList<MarkdownInline>(), table.rows[0][2])
        assertEquals(listOf(MarkdownPlainText("c")), table.rows[1][2])
        assertEquals(listOf(MarkdownInlineCode("x|y")), table.rows[2][0])
        assertEquals(listOf(MarkdownPlainText("plain | pipe")), table.rows[2][1])
    }

    @Test
    fun nonTablesAreNotMisclassifiedAndHeaderRequiresAdjacentSeparator() {
        for (source in listOf("a | b\nc | d", "a | b\n-- | ---", "a | b\n\n--- | ---")) {
            assertFalse(parseMarkdown(source).any { it is MarkdownTable })
        }
        assertEquals(
            MarkdownParagraph(listOf(MarkdownPlainText("a | b\nc | d"))),
            parseMarkdown("a | b\nc | d").single(),
        )

        val blocks = parseMarkdown("前文\n| H1 | H2 |\n| --- | --- |\n| a | b |\n\n尾段 | 正文")
        val tables = blocks.filterIsInstance<MarkdownTable>()
        assertEquals(1, tables.size)
        assertEquals(1, tables.single().rows.size)
        assertEquals(listOf(MarkdownPlainText("b")), tables.single().rows.single()[1])
        assertTrue(blocks.last() is MarkdownParagraph)
    }

    @Test
    fun taskListsSupportMarkersCaseAndMixedItemsWithoutBreakingNormalLists() {
        val block = parseMarkdown("- [ ] 待办\n* [x] 已完成\n+ [X] 大写").single() as MarkdownList
        assertFalse(block.ordered)
        assertEquals(listOf(false, true, true), block.checkedStates)
        assertEquals(listOf(MarkdownPlainText("待办")), block.items[0])
        assertEquals(listOf(MarkdownPlainText("已完成")), block.items[1])
        assertEquals(listOf(MarkdownPlainText("大写")), block.items[2])

        val mixed = parseMarkdown("- [x] 任务\n- 普通项").single() as MarkdownList
        assertEquals(listOf(true, null), mixed.checkedStates)

        val ordinary = parseMarkdown("- [x不闭合\n1. [x] 有序普通项").filterIsInstance<MarkdownList>()
        assertEquals(listOf(false, true), ordinary.map { it.ordered })
        assertTrue(ordinary.all { it.checkedStates.isEmpty() })
    }

    @Test
    fun horizontalRulesAreDistinctFromListItems() {
        val blocks = parseMarkdown("---\n* * *\n___\n- - -\n- 列表项\n---x")
        assertEquals(MarkdownDivider, blocks[0])
        assertEquals(MarkdownDivider, blocks[1])
        assertEquals(MarkdownDivider, blocks[2])
        assertEquals(MarkdownDivider, blocks[3])
        assertTrue(blocks[4] is MarkdownList)
        assertFalse((blocks[4] as MarkdownList).ordered)
        assertTrue(blocks.last() is MarkdownParagraph)
        assertEquals(6, blocks.size)
    }

    @Test
    fun strikethroughParsesClosedNestedAndLeavesUnclosedLiteral() {
        assertEquals(
            listOf(
                MarkdownPlainText("删除", strikethrough = true),
                MarkdownPlainText(" 与 "),
                MarkdownPlainText("粗", bold = true, strikethrough = true),
            ),
            (parseMarkdown("~~删除~~ 与 ~~**粗**~~").single() as MarkdownParagraph).content,
        )
        for (plain in listOf("~~未闭合", "~~", "~单~", "a~~", "~~~~")) {
            assertEquals(
                listOf(MarkdownParagraph(listOf(MarkdownPlainText(plain)))),
                parseMarkdown(plain),
            )
        }
    }

    @Test
    fun linksAllowOnlyHttpAndHttpsAndRejectDangerousSchemesWithoutLosingText() {
        assertTrue(isSafeMarkdownUrl("https://example.com/path?q=1"))
        assertTrue(isSafeMarkdownUrl("http://localhost:8080/a"))
        assertTrue(isSafeMarkdownUrl("HTTPS://Example.com"))
        for (bad in listOf(
            "javascript:alert(1)",
            "JaVaScRiPt:alert(1)",
            "file:///etc/passwd",
            "data:text/html;base64,AAAA",
            "vbscript:msgbox(1)",
            "ftp://example.com",
            "mailto:a@b.com",
            "//example.com",
            "https://",
            "https://exa mple.com",
        )) {
            assertFalse("Expected rejected URL: $bad", isSafeMarkdownUrl(bad))
        }

        val paragraph = parseMarkdown(
            "[A](https://example.com/a(b)) [B](http://example.org) [坏](javascript:alert(1))",
        ).single() as MarkdownParagraph
        assertEquals(
            listOf(
                MarkdownLink("A", "https://example.com/a(b)"),
                MarkdownPlainText(" "),
                MarkdownLink("B", "http://example.org"),
                MarkdownPlainText(" [坏](javascript:alert(1))"),
            ),
            paragraph.content,
        )
        assertEquals(
            listOf(MarkdownPlainText("![图](https://example.com) [x](file:///a) [未闭合](https://a")),
            (parseMarkdown("![图](https://example.com) [x](file:///a) [未闭合](https://a").single() as MarkdownParagraph).content,
        )
    }

    @Test
    fun inlineParserSharedWithCellsSupportsAllInlineKinds() {
        assertEquals(
            listOf(
                MarkdownPlainText("b", bold = true),
                MarkdownPlainText(" "),
                MarkdownInlineCode("c"),
                MarkdownPlainText(" "),
                MarkdownInlineMath("m"),
                MarkdownPlainText(" "),
                MarkdownLink("l", "https://e.co"),
                MarkdownPlainText(" "),
                MarkdownPlainText("s", strikethrough = true),
            ),
            parseMarkdownInline("**b** `c` \$m\$ [l](https://e.co) ~~s~~"),
        )
    }

    @Test
    fun codeHighlighterSegmentsKotlinTokensWithoutHighlightingCommentsOrStrings() {
        val code = "@Composable\nfun demo() {\n  val text = \"fun 123 // nope \\\"\" \n" +
            "  val n = 42 // real comment\n  /* val hidden = 7 */\n}"
        val spans = highlightCode(code, "kt")
        assertNonOverlappingAndAccurate(code, spans)

        assertTrue(spans.any { it.type == CodeTokenType.ANNOTATION && code.substring(it.start, it.end) == "@Composable" })
        assertTrue(spans.any { it.type == CodeTokenType.KEYWORD && code.substring(it.start, it.end) == "fun" })
        assertEquals(2, spans.count { it.type == CodeTokenType.KEYWORD && code.substring(it.start, it.end) == "val" })
        assertTrue(spans.any { it.type == CodeTokenType.STRING && code.substring(it.start, it.end) == "\"fun 123 // nope \\\"\"" })
        assertTrue(spans.any { it.type == CodeTokenType.COMMENT && code.substring(it.start, it.end) == "// real comment" })
        assertTrue(spans.any { it.type == CodeTokenType.COMMENT && code.substring(it.start, it.end) == "/* val hidden = 7 */" })
        assertTrue(spans.none { it.type == CodeTokenType.KEYWORD && code.substring(it.start, it.end) == "hidden" })
        assertTrue(spans.any { it.type == CodeTokenType.NUMBER && code.substring(it.start, it.end) == "42" })
    }

    @Test
    fun codeHighlighterSupportsPythonAndOtherLanguageFallbacks() {
        val python = "@deco\ndef run(x):\n    s = '''return 99 #'''\n    # def hidden = 1\n    return x * 2.5"
        val spans = highlightCode(python, "python")
        assertNonOverlappingAndAccurate(python, spans)
        assertEquals(1, spans.count { it.type == CodeTokenType.KEYWORD && python.substring(it.start, it.end) == "def" })
        assertEquals(1, spans.count { it.type == CodeTokenType.KEYWORD && python.substring(it.start, it.end) == "return" })
        assertTrue(spans.any { it.type == CodeTokenType.STRING && python.substring(it.start, it.end) == "'''return 99 #'''" })
        assertTrue(spans.any { it.type == CodeTokenType.COMMENT && python.substring(it.start, it.end) == "# def hidden = 1" })
        assertTrue(spans.any { it.type == CodeTokenType.NUMBER && python.substring(it.start, it.end) == "2.5" })
        assertTrue(spans.any { it.type == CodeTokenType.ANNOTATION && python.substring(it.start, it.end) == "@deco" })

        val javaCode = "public class A { int n = 10; }"
        val java = highlightCode(javaCode, "java")
        assertTrue(java.any { it.type == CodeTokenType.KEYWORD && javaCode.substring(it.start, it.end) == "public" })
        assertTrue(highlightCode("{\"ok\": true, \"n\": 3}", "json").any { it.type == CodeTokenType.KEYWORD })
        assertTrue(highlightCode("int main() { return 0; }", "cpp").any { it.type == CodeTokenType.KEYWORD })
        assertTrue(highlightCode("if true; then echo ok; fi # note", "bash").any { it.type == CodeTokenType.COMMENT })
        assertTrue(highlightCode("val plain = 1", "unknown-language").isEmpty())
    }

    @Test
    fun arbitraryTruncationsAcrossNewFeaturesAreSafeAndPreserveUnclosedBlocks() {
        val source = "| A | B |\n| --- | ---: |\n| ~~x~~ \$y\$ | [z](https://example.com) |\n" +
            "```kotlin\nval x = 1\n```\n\n- [x] done\n---\n"
        for (end in 0..source.length) {
            val result = parseMarkdown(source.substring(0, end))
            assertTrue(result.all { it !is MarkdownTable || it.headers.size == it.alignments.size })
        }
        val unclosedFence = "```kotlin\nval x = \"a~~[b](https://x)\""
        assertEquals(
            listOf(MarkdownParagraph(listOf(MarkdownPlainText(unclosedFence)))),
            parseMarkdown(unclosedFence),
        )
    }

    private fun assertNonOverlappingAndAccurate(code: String, spans: List<CodeHighlightSpan>) {
        var previousEnd = 0
        for (span in spans) {
            assertTrue("Invalid span $span", span.start >= 0 && span.end > span.start && span.end <= code.length)
            assertTrue("Overlapping span $span after $previousEnd", span.start >= previousEnd)
            previousEnd = span.end
        }
    }
}
