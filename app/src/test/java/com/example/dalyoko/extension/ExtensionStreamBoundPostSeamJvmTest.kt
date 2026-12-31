package com.example.dalyoko.extension

import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 后置流式读取接缝测试（明确标注为修复后新增内部接缝验证，不冒充 TDD RED）。 */
class ExtensionStreamBoundPostSeamJvmTest {
    private class CountingInfiniteInput : InputStream() {
        var bytesRead = 0L
        override fun read(): Int {
            bytesRead++
            return 'a'.code
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            for (i in 0 until len) b[off + i] = 'a'.code.toByte()
            bytesRead += len
            return len
        }
    }

    @Test
    fun oversizedCatalogStreamStopsReadingAtMostMaxPlusOneAndThrows() {
        val src = CountingInfiniteInput()
        var thrown: ExtensionCatalogException? = null
        try {
            readBoundedCatalogStream(src, MAX_CATALOG_BYTES)
        } catch (e: ExtensionCatalogException) {
            thrown = e
        }
        assertTrue("超上限目录流必须抛 ExtensionCatalogException", thrown != null)
        assertEquals("流式读取必须在恰好 maxBytes+1 字节处停止（不得先 readBytes 全量读入）",
            MAX_CATALOG_BYTES.toLong() + 1L, src.bytesRead)
    }

    @Test
    fun smallCatalogStreamReturnsExactBytes() {
        val payload = "你好，目录".toByteArray(Charsets.UTF_8)
        val out = readBoundedCatalogStream(payload.inputStream(), MAX_CATALOG_BYTES)
        assertTrue(out.contentEquals(payload))
    }
}
