package com.example.dalyoko.ui.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioImportUnicodeMagicRedTest {
    @Test
    fun mergeSupplementaryUnicodeTextMustImportAsText() {
        val emoji = String(Character.toChars(0x1F600))
        val extB = String(Character.toChars(0x20000))
        val mathItalic = String(Character.toChars(0x1D465))
        val cases = listOf("hello " + emoji + " end", extB + " chemical note", mathItalic + "=1")
        for (s in cases) {
            val r = classifyStudioImport(s.toByteArray(Charsets.UTF_8), "math-notes.txt")
            assertEquals("合法补充平面 Unicode 字符（Emoji/扩展汉字/数学字母）不得误判为二进制", StudioFileKind.TEXT, r.kind)
            assertEquals("导入文本必须与原始内容逐字一致", s, r.text)
        }
    }

    @Test
    fun mergeAsciiTextStartingWithWeakImageMagicMustNotBecomeImage() {
        val samples = listOf(
            "BMI = mass divided by height squared",
            "GIF89a is a header name, not this text document",
        )
        for (s in samples) {
            val r = classifyStudioImport(s.toByteArray(Charsets.UTF_8), "notes.txt")
            assertEquals("以 BM 或 GIF89a 开头的普通英文文本不得误判为图片", StudioFileKind.TEXT, r.kind)
            assertEquals(s, r.text)
        }
    }

    @Test
    fun mergeImportClassificationPositiveControls() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(32)
        assertEquals(StudioFileKind.IMAGE, classifyStudioImport(png, "photo.png").kind)
        val bmp = byteArrayOf(
            0x42, 0x4D, 0x3A, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x1A, 0x00, 0x00, 0x00, 0x0C, 0x00, 0x00, 0x00,
        ) + ByteArray(40)
        assertEquals(StudioFileKind.IMAGE, classifyStudioImport(bmp, "pic.bin").kind)
        val gif = byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
            0x80.toByte(), 0x00, 0x00,
        ) + ByteArray(16)
        assertEquals(StudioFileKind.IMAGE, classifyStudioImport(gif, "pic-no-ext").kind)
        val fakePdf = classifyStudioImport("plain text pretending to be pdf".toByteArray(Charsets.UTF_8), "fake.pdf")
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, fakePdf.kind)
        val randomBinary = byteArrayOf(0x00, 0xFF.toByte(), 0x80.toByte(), 0x01, 0x02, 0x00)
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, classifyStudioImport(randomBinary, "notes.txt").kind)
        val unpairedUtf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte())
        val unpairedRes = classifyStudioImport(unpairedUtf16, "bad.txt")
        assertEquals(StudioFileKind.UNSUPPORTED_BINARY, unpairedRes.kind)
        assertNull(unpairedRes.text)
        val cn = "你好，实验室" + 10.toChar() + "第二行正常文本"
        assertTrue(classifyStudioImport(cn.toByteArray(Charsets.UTF_8), "a.md").kind == StudioFileKind.TEXT)
    }
}
