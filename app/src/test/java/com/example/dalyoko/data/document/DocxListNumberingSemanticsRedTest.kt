package com.example.dalyoko.data.document

import com.example.dalyoko.ui.markdown.MarkdownList
import com.example.dalyoko.ui.markdown.MarkdownParagraph
import com.example.dalyoko.ui.markdown.parseMarkdown
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocxListNumberingSemanticsRedTest {
    private val q = 34.toChar()
    private val lf = 10.toChar()
    private val wNs = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

    private fun lvlXml(ilvl: Int, fmt: String): String =
        "<w:lvl w:ilvl=${q}${ilvl}${q}><w:numFmt w:val=${q}${fmt}${q}/></w:lvl>"

    private fun numberingXml(abstracts: List<Pair<Int, List<String>>>, nums: List<Pair<Int, Int>>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=${q}1.0${q} encoding=${q}UTF-8${q}?>")
        sb.append("<w:numbering xmlns:w=${q}${wNs}${q}>")
        for ((aid, levels) in abstracts) {
            sb.append("<w:abstractNum w:abstractNumId=${q}${aid}${q}>")
            for (lv in levels) sb.append(lv)
            sb.append("</w:abstractNum>")
        }
        for ((nid, aid) in nums) {
            sb.append("<w:num w:numId=${q}${nid}${q}><w:abstractNumId w:val=${q}${aid}${q}/></w:num>")
        }
        sb.append("</w:numbering>")
        return sb.toString()
    }

    private fun pXml(text: String, numId: Int? = null, ilvl: Int? = null): String {
        val sb = StringBuilder("<w:p>")
        if (numId != null) {
            sb.append("<w:pPr><w:numPr>")
            if (ilvl != null) sb.append("<w:ilvl w:val=${q}${ilvl}${q}/>")
            sb.append("<w:numId w:val=${q}${numId}${q}/></w:numPr></w:pPr>")
        }
        sb.append("<w:r><w:t>").append(text).append("</w:t></w:r></w:p>")
        return sb.toString()
    }

    private fun headingXml(text: String): String =
        "<w:p><w:pPr><w:pStyle w:val=${q}Heading1${q}/></w:pPr><w:r><w:t>${text}</w:t></w:r></w:p>"

    private fun readBack(bodyParagraphs: List<String>, numbering: String?): String {
        val docXml = "<?xml version=${q}1.0${q} encoding=${q}UTF-8${q}?><w:document xmlns:w=${q}${wNs}${q}><w:body>" +
            bodyParagraphs.joinToString("") + "</w:body></w:document>"
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(docXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            if (numbering != null) {
                zos.putNextEntry(ZipEntry("word/numbering.xml"))
                zos.write(numbering.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return DocxCodec.readToMarkdown(ByteArrayInputStream(baos.toByteArray()))
    }

    @Test
    fun c24NumIdZeroAndNoneFormatAreNotTurnedIntoBullets() {
        val numbering = numberingXml(
            abstracts = listOf(
                1 to listOf(lvlXml(0, "decimal")),
                2 to listOf(lvlXml(0, "none")),
            ),
            nums = listOf(8 to 2),
        )
        val out = readBack(
            listOf(
                pXml("取消编号段落", numId = 0, ilvl = 0),
                pXml("无编号格式段落", numId = 8, ilvl = 0),
                pXml("普通段落"),
            ),
            numbering,
        )
        assertEquals(
            "numId=0（OOXML 取消编号覆写）与 numFmt=none 都不得被强行加上圆点前缀",
            listOf("取消编号段落", "无编号格式段落", "普通段落"),
            out.split(lf),
        )
    }

    @Test
    fun c24LowerLetterAndPerLevelFormatAreRespected() {
        val numbering = numberingXml(
            abstracts = listOf(
                1 to listOf(lvlXml(0, "lowerLetter"), lvlXml(1, "lowerRoman")),
                2 to listOf(lvlXml(0, "bullet"), lvlXml(1, "decimal")),
            ),
            nums = listOf(5 to 1, 6 to 2),
        )
        val out = readBack(
            listOf(
                pXml("字母甲", numId = 5, ilvl = 0),
                pXml("嵌套数字", numId = 6, ilvl = 1),
            ),
            numbering,
        )
        assertEquals(
            "lowerLetter 等有序编号应保持有序列表语义，且每级应读自身 ilvl 的 numFmt 而非一律套用 ilvl=0",
            listOf("1. 字母甲", "  1. 嵌套数字"),
            out.split(lf),
        )
    }

    @Test
    fun c24DeepListLevelsRemainRecognizedListItemsByMarkdownParser() {
        val numbering = numberingXml(
            abstracts = listOf(1 to listOf(lvlXml(0, "decimal"), lvlXml(1, "bullet"), lvlXml(2, "decimal"))),
            nums = listOf(3 to 1),
        )
        val out = readBack(
            listOf(
                pXml("顶层项", numId = 3, ilvl = 0),
                pXml("二级项", numId = 3, ilvl = 1),
                pXml("三级项", numId = 3, ilvl = 2),
            ),
            numbering,
        )
        val lines = out.split(lf)
        assertEquals(3, lines.size)
        assertTrue(
            "三级列表项前导空格不得超过 3 个以免掉出 Markdown 列表解析，实际第三行：${lines[2]}",
            lines[2].takeWhile { it == ' ' }.length <= 3,
        )
        val blocks = parseMarkdown(out)
        assertEquals(
            "导入后的所有列表项都必须被 MarkdownParser 识别为列表项而非含原始编号的普通段落",
            emptyList<MarkdownParagraph>(),
            blocks.filterIsInstance<MarkdownParagraph>(),
        )
        assertEquals(3, blocks.filterIsInstance<MarkdownList>().sumOf { it.items.size })
    }

    @Test
    fun c24StandardDecimalAndBulletListsAndHeadingsPositiveControl() {
        val numbering = numberingXml(
            abstracts = listOf(
                1 to listOf(lvlXml(0, "decimal"), lvlXml(1, "decimal")),
                3 to listOf(lvlXml(0, "bullet")),
            ),
            nums = listOf(2 to 1, 4 to 3),
        )
        val out = readBack(
            listOf(
                headingXml("标题"),
                pXml("第一项", numId = 2, ilvl = 0),
                pXml("二级数字项", numId = 2, ilvl = 1),
                pXml("圆点项", numId = 4, ilvl = 0),
                pXml("正文"),
            ),
            numbering,
        )
        assertEquals(
            listOf("# 标题", "1. 第一项", "  1. 二级数字项", "- 圆点项", "正文"),
            out.split(lf),
        )
        assertTrue(parseMarkdown(out).filterIsInstance<MarkdownList>().isNotEmpty())
    }
}
