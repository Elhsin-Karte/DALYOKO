package com.example.dalyoko.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgW1DocxAndroidParserSeamTest {

    @Test
    fun doctypeInternalAndExternalEntitiesRejectedOnAndroidParser() {
        val payloads = listOf(
            """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY xxe "INJECTED_CANARY_TEXT">]><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>""",
            """<?xml version="1.0"?><!DOCTYPE w:document SYSTEM "http://127.0.0.1:9/evil.dtd"><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body/></w:document>""",
        )
        for (xml in payloads) {
            val zipBytes = ByteArrayOutputStream().also { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("word/document.xml"))
                    zos.write(xml.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }.toByteArray()
            try {
                val res = DocxCodec.readToMarkdown(ByteArrayInputStream(zipBytes))
                assertFalse(res.contains("INJECTED_CANARY_TEXT"))
                fail("Android 解析器下带 DOCTYPE 的 XML 必须直接拒绝")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("DOCTYPE") || e.message.orEmpty().contains("Word"))
            }
        }
    }

    @Test
    fun androidDocxRoundTripWorksWithEmojiAndHardeningAppliedListRecorded() {
        val md = "# 标题\n\n正文带 emoji 😀 与 **加粗**"
        val out = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(md, out)
        val back = DocxCodec.readToMarkdown(ByteArrayInputStream(out.toByteArray()))
        assertTrue(back.contains("# 标题"))
        assertTrue(back.contains("😀"))
        assertTrue(DocxCodec.xmlHardeningAppliedFeaturesForTest() is List<*>)
    }
}
