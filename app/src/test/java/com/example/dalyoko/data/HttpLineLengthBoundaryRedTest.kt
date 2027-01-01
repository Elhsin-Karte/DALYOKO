package com.example.dalyoko.data

import java.io.IOException
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpLineLengthBoundaryRedTest {
    private val lf = 10.toChar()
    private val cr = 13.toChar()

    @Test
    fun c34PrebufferedMultipleShortSseLinesAreNotMeasuredAgainstWholeBufferSize() {
        val cap = 64L
        val lines = (1..10).map { "data: row-$it" }
        val buf = Buffer().writeUtf8(lines.joinToString(lf.toString()) + lf.toString())
        val r = runCatching {
            val out = mutableListOf<String>()
            while (true) {
                val line = HttpBodyLimits.readUtf8LineLimited(buf, cap) ?: break
                out.add(line)
            }
            out
        }
        assertTrue("多条单行均远低于上限的短行不得因 Okio 缓冲总额超限而误拒: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals(lines, r.getOrNull())
    }

    @Test
    fun c34LineAtExactCapLengthWithLfOrCrLfTerminatorIsAccepted() {
        val cap = 32L
        val lfContent = "x".repeat(32)
        val crlfContent = "y".repeat(32)
        val b1 = Buffer().writeUtf8(lfContent + lf.toString())
        val b2 = Buffer().writeUtf8(crlfContent + cr.toString() + lf.toString())
        val r1 = runCatching { HttpBodyLimits.readUtf8LineLimited(b1, cap) }
        val r2 = runCatching { HttpBodyLimits.readUtf8LineLimited(b2, cap) }
        assertEquals("内容恰好等于上限且以 LF 结束不应把换行字节计入行长", lfContent, r1.getOrDefault("THREW:${r1.exceptionOrNull()?.message}"))
        assertEquals("内容恰好等于上限且以 CRLF 结束不应把 CR/LF 计入行长", crlfContent, r2.getOrDefault("THREW:${r2.exceptionOrNull()?.message}"))
    }

    @Test
    fun c34OversizedLinesStillRejectedAndLineSplittingPositiveControl() {
        val unterminated = runCatching { HttpBodyLimits.readUtf8LineLimited(Buffer().writeUtf8("a".repeat(300)), 64L) }
        assertTrue("无换行超限行必须仍拒绝", unterminated.exceptionOrNull() is IOException)
        assertTrue(unterminated.exceptionOrNull()?.message.orEmpty().contains("上限"))

        val withNewline = runCatching { HttpBodyLimits.readUtf8LineLimited(Buffer().writeUtf8("b".repeat(100) + lf.toString() + "short" + lf.toString()), 64L) }
        assertTrue("带换行但正文超上限的第一行仍须拒绝", withNewline.exceptionOrNull() is IOException)
        assertTrue(withNewline.exceptionOrNull()?.message.orEmpty().contains("上限"))

        val normal = Buffer().writeUtf8("one" + cr.toString() + lf.toString() + cr.toString() + lf.toString() + "two" + lf.toString() + "last")
        assertEquals("one", HttpBodyLimits.readUtf8LineLimited(normal, 1024))
        assertEquals("", HttpBodyLimits.readUtf8LineLimited(normal, 1024))
        assertEquals("two", HttpBodyLimits.readUtf8LineLimited(normal, 1024))
        assertEquals("last", HttpBodyLimits.readUtf8LineLimited(normal, 1024))
        assertEquals(null, HttpBodyLimits.readUtf8LineLimited(normal, 1024))
    }
}
