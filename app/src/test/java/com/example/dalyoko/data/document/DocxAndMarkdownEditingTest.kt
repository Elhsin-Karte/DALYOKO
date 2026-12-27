package com.example.dalyoko.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DocxAndMarkdownEditingTest {
    @Test
    fun markdownToDocxRoundTripPreservesChineseHeadingsStylesLinksListsAndTables() {
        val md = buildString {
            appendLine("# 自我介绍")
            appendLine()
            appendLine("你好，这是 **加粗重点** 与 *斜体* 和 `code()` 的段落。")
            appendLine()
            appendLine("- 第一项")
            appendLine("- 第二项")
            appendLine()
            appendLine("1. 步骤一")
            appendLine("2. 步骤二")
            appendLine()
            appendLine("| 项目 | 数值 |")
            appendLine("| --- | --- |")
            appendLine("| N4 | 4 |")
            appendLine()
            appendLine("[官网](https://example.com)")
        }
        val out = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(md, out)
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 1000)

        val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(bytes))
        assertTrue("expected H1 in $readBack", readBack.contains("# 自我介绍"))
        assertTrue("expected bold in $readBack", readBack.contains("**加粗重点**"))
        assertTrue("expected italic in $readBack", readBack.contains("*斜体*"))
        assertTrue("expected code in $readBack", readBack.contains("`code()`"))
        assertTrue("expected list in $readBack", readBack.contains("- 第一项"))
        assertTrue("expected ordered list in $readBack", readBack.contains("1. 步骤一"))
        assertTrue("expected table cell in $readBack", readBack.contains("N4") && readBack.contains("---"))
        assertTrue("expected link in $readBack", readBack.contains("[官网](https://example.com)"))
    }

    @Test
    fun templateDocxKeepsOriginalBinaryEntriesStylesAndSectPr() {
        val baseOut = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("旧标题\n\n旧正文", baseOut)

        val templateBytes = rebuildZip(baseOut.toByteArray(), mapOf("word/media/pic1.bin" to byteArrayOf(1, 2, 3, 4, 5))) { xml ->
            xml.replace("w:left=\"1440\"", "w:left=\"2100\"")
        }

        val out = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("# 新标题\n\n新正文 **重点**", out, ByteArrayInputStream(templateBytes))
        val resultBytes = out.toByteArray()

        val entries = unzipEntries(resultBytes)
        assertTrue(entries.containsKey("word/media/pic1.bin"))
        assertTrue(byteArrayOf(1, 2, 3, 4, 5).contentEquals(entries.getValue("word/media/pic1.bin")))
        assertTrue(entries.containsKey("word/styles.xml"))
        val docXml = String(entries.getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue("expected custom left margin preserved in $docXml", docXml.contains("w:left=\"2100\""))

        val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(resultBytes))
        assertTrue(readBack.contains("# 新标题"))
        assertTrue(readBack.contains("**重点**"))
        assertFalse(readBack.contains("旧正文"))
    }

    @Test
    fun maliciousXxeDocumentIsRejectedWithoutReadingExternalFiles() {
        val xml = """<?xml version="1.0"?><!DOCTYPE w:document [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>"""
        val zipBytes = zipOf(mapOf("word/document.xml" to xml.toByteArray()))
        try {
            val result = DocxCodec.readToMarkdown(ByteArrayInputStream(zipBytes))
            assertFalse(result.contains("root:"))
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Word"))
        }
    }

    @Test
    fun nonDocxZipThrowsFriendlyChineseError() {
        val zipBytes = zipOf(mapOf("readme.txt" to "hello".toByteArray()))
        try {
            DocxCodec.readToMarkdown(ByteArrayInputStream(zipBytes))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("docx"))
        }
    }

    @Test
    fun markdownWrapPrefixBlockStatsAndReplaceBehaveCorrectly() {
        val wrapped = wrapSelection("hello world", 6, 11, "**", "**", "加粗")
        assertEquals("hello **world**", wrapped.text)
        assertEquals("world", wrapped.text.substring(wrapped.selectionStart, wrapped.selectionEnd))

        val placeholder = wrapSelection("", 0, 0, "**", "**", "重点")
        assertEquals("**重点**", placeholder.text)
        assertEquals("重点", placeholder.text.substring(placeholder.selectionStart, placeholder.selectionEnd))

        val numbered = toggleLinePrefix("a\nb", 0, 3, "", ordered = true)
        assertEquals("1. a\n2. b", numbered.text)
        val unnumbered = toggleLinePrefix(numbered.text, 0, numbered.text.length, "", ordered = true)
        assertEquals("a\nb", unnumbered.text)

        val bullets = toggleLinePrefix("甲\n乙", 0, 4, "- ")
        assertEquals("- 甲\n- 乙", bullets.text)

        val block = insertMarkdownBlock("前文", 2, 2, "| A | B |\n| --- | --- |\n| 1 | 2 |")
        assertTrue(block.text.startsWith("前文\n\n| A | B |"))

        val stats = markdownStats("ab c\n中文")
        assertEquals(7, stats.chars)
        assertEquals(5, stats.nonWhitespaceChars)
        assertEquals(2, stats.lines)

        assertEquals(1 to 3, findNextOccurrence("abcXd", "bc", 0, ignoreCase = true))
        assertEquals(2 to 3, findNextOccurrence("abXcd", "X", 3, ignoreCase = true))
        val foundWrap = findNextOccurrence("abcabc", "bc", 5)
        assertEquals(1 to 3, foundWrap)

        val (replaced, count) = replaceAllOccurrences("A a A", "a", "X", ignoreCase = true)
        assertEquals("X X X", replaced)
        assertEquals(3, count)
    }

    private fun unzipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) map[e.name] = zis.readBytes()
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return map
    }

    private fun rebuildZip(base: ByteArray, extras: Map<String, ByteArray>, transformDocXml: (String) -> String): ByteArray {
        val entries = unzipEntries(base).toMutableMap()
        entries.putAll(extras)
        val docXml = transformDocXml(String(entries.getValue("word/document.xml"), Charsets.UTF_8))
        entries["word/document.xml"] = docXml.toByteArray(Charsets.UTF_8)
        return zipOf(entries)
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
