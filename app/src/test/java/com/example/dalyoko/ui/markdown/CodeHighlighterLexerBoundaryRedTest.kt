package com.example.dalyoko.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class CodeHighlighterLexerBoundaryRedTest {
    private val q = 34.toChar()
    private val sq = 39.toChar()
    private val bs = 92.toChar()
    private val lf = 10.toChar()

    @Test
    fun c32KotlinNestedBlockCommentKeepsOuterCommentThroughMatchingClose() {
        val code = "/* outer /* val inner = 1 */ still */ val x = 2"
        val commentEnd = code.indexOf("still */") + "still */".length
        val valStart = code.lastIndexOf("val")
        val numStart = code.lastIndexOf("2")
        assertEquals(
            listOf(
                CodeHighlightSpan(0, commentEnd, CodeTokenType.COMMENT),
                CodeHighlightSpan(valStart, valStart + 3, CodeTokenType.KEYWORD),
                CodeHighlightSpan(numStart, numStart + 1, CodeTokenType.NUMBER),
            ),
            highlightCode(code, "kotlin"),
        )
    }

    @Test
    fun c32JavaTextBlockEscapedQuoteBeforeClosingQuotesDoesNotCloseEarly() {
        val qq3 = q.toString().repeat(3)
        val code = "public " + qq3 + lf + "  hello " + bs + q.toString().repeat(3) + " world" + lf + "  " + qq3 + ";"
        val qStart = code.indexOf(qq3)
        val qEnd = code.lastIndexOf(qq3) + 3
        assertEquals(
            listOf(
                CodeHighlightSpan(0, 6, CodeTokenType.KEYWORD),
                CodeHighlightSpan(qStart, qEnd, CodeTokenType.STRING),
            ),
            highlightCode(code, "java"),
        )
    }

    @Test
    fun c32BashSingleQuotedLiteralBackslashClosesAtQuoteAndLeavesRealComment() {
        val code = "x=" + sq + "a" + bs + sq + " # 真注释" + lf + "if"
        val hashIdx = code.indexOf("#")
        val nlIdx = code.indexOf(lf)
        val ifStart = code.lastIndexOf("if")
        assertEquals(
            listOf(
                CodeHighlightSpan(2, 6, CodeTokenType.STRING),
                CodeHighlightSpan(hashIdx, nlIdx, CodeTokenType.COMMENT),
                CodeHighlightSpan(ifStart, ifStart + 2, CodeTokenType.KEYWORD),
            ),
            highlightCode(code, "bash"),
        )
    }

    @Test
    fun c32HighlighterPositiveControlStandardKotlinBashDoubleQuoteAndJavaBlock() {
        val k = "val x = " + q + "hi" + q + " // c"
        val kqStart = k.indexOf(q)
        val kcStart = k.indexOf("//")
        assertEquals(
            listOf(
                CodeHighlightSpan(0, 3, CodeTokenType.KEYWORD),
                CodeHighlightSpan(kqStart, kqStart + 4, CodeTokenType.STRING),
                CodeHighlightSpan(kcStart, k.length, CodeTokenType.COMMENT),
            ),
            highlightCode(k, "kotlin"),
        )

        val b = "echo " + q + "a" + bs + q + "b" + q
        val bqStart = b.indexOf(q)
        assertEquals(
            listOf(CodeHighlightSpan(bqStart, b.length, CodeTokenType.STRING)),
            highlightCode(b, "bash"),
        )

        val j = "/* /* */ int x = 1;"
        val jcEnd = j.indexOf("*/") + 2
        val jiStart = j.indexOf("int")
        val jnStart = j.lastIndexOf("1")
        assertEquals(
            listOf(
                CodeHighlightSpan(0, jcEnd, CodeTokenType.COMMENT),
                CodeHighlightSpan(jiStart, jiStart + 3, CodeTokenType.KEYWORD),
                CodeHighlightSpan(jnStart, jnStart + 1, CodeTokenType.NUMBER),
            ),
            highlightCode(j, "java"),
        )
    }
}
