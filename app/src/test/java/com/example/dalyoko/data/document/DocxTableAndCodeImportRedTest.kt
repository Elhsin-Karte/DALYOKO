package com.example.dalyoko.data.document

import com.example.dalyoko.ui.markdown.MarkdownBlock
import com.example.dalyoko.ui.markdown.MarkdownInline
import com.example.dalyoko.ui.markdown.MarkdownInlineCode
import com.example.dalyoko.ui.markdown.MarkdownLink
import com.example.dalyoko.ui.markdown.MarkdownParagraph
import com.example.dalyoko.ui.markdown.MarkdownPlainText
import com.example.dalyoko.ui.markdown.MarkdownTable
import com.example.dalyoko.ui.markdown.parseMarkdown
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocxTableAndCodeImportRedTest {
    private val q = 34.toChar()
    private val bt = 96.toChar()
    private val lf = 10.toChar()
    private val wNs = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

    private fun inlineText(inlines: List<MarkdownInline>): String = buildString {
        for (i in inlines) {
            when (i) {
                is MarkdownPlainText -> append(i.text)
                is MarkdownInlineCode -> append(i.text)
                is MarkdownLink -> append(i.text)
                else -> append("")
            }
        }
    }

    private fun pText(text: String): String =
        "<w:p><w:r><w:t xml:space=${q}preserve${q}>${text}</w:t></w:r></w:p>"

    private fun codeRun(text: String): String =
        "<w:r><w:rPr><w:rFonts w:ascii=${q}Consolas${q}/></w:rPr><w:t xml:space=${q}preserve${q}>${text}</w:t></w:r>"

    private fun tcText(text: String): String =
        "<w:tc><w:p><w:r><w:t>${text}</w:t></w:r></w:p></w:tc>"

    private fun tableXml(header: List<String>, rows: List<List<String>>): String {
        val sb = StringBuilder("<w:tbl>")
        sb.append("<w:tr>").append(header.joinToString("") { tcText(it) }).append("</w:tr>")
        for (r in rows) {
            sb.append("<w:tr>").append(r.joinToString("") { tcText(it) }).append("</w:tr>")
        }
        sb.append("</w:tbl>")
        return sb.toString()
    }

    private fun readBody(childrenXml: List<String>): String {
        val docXml = "<?xml version=${q}1.0${q} encoding=${q}UTF-8${q}?><w:document xmlns:w=${q}${wNs}${q}><w:body>" +
            childrenXml.joinToString("") + "</w:body></w:document>"
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(docXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return DocxCodec.readToMarkdown(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test
    fun c30TableBlocksSeparatedSoFollowingParagraphAndSecondTableNotSwallowed() {
        val md = readBody(
            listOf(
                pText("表前说明"),
                tableXml(listOf("项目", "数值"), listOf(listOf("甲", "1"))),
                pText("表格之后的独立段落"),
                tableXml(listOf("名称", "数量"), listOf(listOf("乙", "2"))),
            ),
        )
        val blocks = parseMarkdown(md)
        val paragraphs = blocks.filterIsInstance<MarkdownParagraph>().map { inlineText(it.content) }
        val tables = blocks.filterIsInstance<MarkdownTable>()
        assertTrue("表格之后的普通段落不得被吞进表格，实际段落=$paragraphs，md=$md", paragraphs.contains("表格之后的独立段落"))
        assertTrue(paragraphs.contains("表前说明"))
        assertEquals("两个独立 w:tbl 不得合并为一张表，md=$md", 2, tables.size)
        assertEquals(1, tables[0].rows.size)
        assertEquals(1, tables[1].rows.size)
        assertEquals("表格之后的独立段落", paragraphs.last())
    }

    @Test
    fun c30CodeRunBackticksKeptVerbatimInsteadOfReplacedWithApostrophe() {
        val codeText = "val s = " + bt + "x" + bt + " + 1"
        val md = readBody(listOf("<w:p>" + codeRun(codeText) + "</w:p>"))
        val expectedMd = bt.toString().repeat(2) + codeText + bt.toString().repeat(2)
        assertEquals(expectedMd, md)
        val codes = parseMarkdown(md).flatMap { b: MarkdownBlock ->
            (b as? MarkdownParagraph)?.content.orEmpty()
        }.filterIsInstance<MarkdownInlineCode>().map { it.text }
        assertEquals(listOf(codeText), codes)
    }

    @Test
    fun c30CleanInlineDoesNotAlterLiteralMarkersAndSpacesInsideCodeSpans() {
        val codeText = "a****b   c"
        val md = readBody(
            listOf(
                "<w:p>" +
                    "<w:r><w:t xml:space=${q}preserve${q}>前缀 </w:t></w:r>" +
                    codeRun(codeText) +
                    "<w:r><w:t xml:space=${q}preserve${q}> 后缀</w:t></w:r>" +
                    "</w:p>",
            ),
        )
        assertEquals("前缀 " + bt + codeText + bt + " 后缀", md)
    }

    @Test
    fun c30DocxRoundTripStandardBlocksPositiveControl() {
        val src = listOf("# 标题", "", "正文 **加粗** 与 `code()`", "", "- 列表甲", "- 列表乙", "").joinToString(lf.toString())
        val bos = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(src, bos)
        val md1 = DocxCodec.readToMarkdown(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(listOf("# 标题", "正文 **加粗** 与 `code()`", "- 列表甲", "- 列表乙"), md1.split(lf))

        val tblMd = listOf("| 项目 | 数值 |", "| --- | --- |", "| N4 | 4 |", "").joinToString(lf.toString())
        val bos2 = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(tblMd, bos2)
        val md2 = DocxCodec.readToMarkdown(ByteArrayInputStream(bos2.toByteArray()))
        val tables = parseMarkdown(md2).filterIsInstance<MarkdownTable>()
        assertEquals(1, tables.size)
        assertEquals(2, tables[0].headers.size)
        assertEquals(1, tables[0].rows.size)
        assertEquals("N4", inlineText(tables[0].rows[0][0]))
    }
}
