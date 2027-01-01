package com.example.dalyoko.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DocxTemplateRelUniqueRedJvmTest {
    private fun entryBytes(zipBytes: ByteArray, entryName: String): ByteArray {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (e.name == entryName) {
                    val out = ByteArrayOutputStream()
                    zis.copyTo(out)
                    return out.toByteArray()
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        throw AssertionError("zip entry not found: $entryName")
    }

    private fun exportMd(md: String, template: ByteArray? = null): ByteArray {
        val bos = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(md, bos, template?.let { ByteArrayInputStream(it) })
        return bos.toByteArray()
    }

    private fun relsList(docx: ByteArray): List<Pair<String, String>> {
        val xml = entryBytes(docx, "word/_rels/document.xml.rels")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val all = doc.getElementsByTagName("*")
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until all.length) {
            val el = all.item(i) as? Element ?: continue
            if ((el.localName ?: el.tagName.substringAfterLast(':')) != "Relationship") continue
            out += el.getAttribute("Id") to el.getAttribute("Target")
        }
        return out
    }

    private fun hyperlinkRids(docx: ByteArray): List<String> {
        val xml = entryBytes(docx, "word/document.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val all = doc.getElementsByTagName("*")
        val out = mutableListOf<String>()
        for (i in 0 until all.length) {
            val el = all.item(i) as? Element ?: continue
            if ((el.localName ?: el.tagName.substringAfterLast(':')) != "hyperlink") continue
            out += el.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
        }
        return out
    }

    @Test
    fun c2_reexportOwnDocxWithEditedLinkMustHaveUniqueRelIdsAndPointToNewUrl() {
        val v1 = exportMd("首行 [旧链接](https://old.example.com/a?x=1&y=2) 尾")
        val v2 = exportMd("首行 [新链接](https://new.example.com/b?x=3&y=4) 尾", template = v1)
        val rels = relsList(v2)
        val ids = rels.map { it.first }
        assertEquals("模板重导出后 .rels 中 Relationship Id 不得重复（OPC 规范）", ids.toSet().size, ids.size)
        val hRids = hyperlinkRids(v2)
        assertEquals(1, hRids.size)
        val targets = rels.filter { it.first == hRids[0] }.map { it.second }
        assertEquals(listOf("https://new.example.com/b?x=3&y=4"), targets)
    }

    @Test
    fun c2_reexportTemplateWithTwoNewLinksMustNotMixTargets() {
        val tpl = exportMd("第一 [链接甲](https://old1.example.com/) 第二 [链接乙](https://old2.example.com/)")
        val v2 = exportMd("第一 [链接丙](https://new1.example.com/) 第二 [链接丁](https://new2.example.com/)", template = tpl)
        val rels = relsList(v2)
        val hRids = hyperlinkRids(v2)
        assertEquals(2, hRids.size)
        val targets0 = rels.filter { it.first == hRids[0] }.map { it.second }
        val targets1 = rels.filter { it.first == hRids[1] }.map { it.second }
        assertEquals(listOf("https://new1.example.com/"), targets0)
        assertEquals(listOf("https://new2.example.com/"), targets1)
        val ids = rels.map { it.first }
        assertEquals(ids.toSet().size, ids.size)
    }

    @Test
    fun c2_plainTemplateWithoutLinksStillKeepsStylesAndStyleRelationship() {
        val tpl = exportMd("纯文字段落，没有链接")
        val v2 = exportMd("正文 [新链接](https://example.com/keep)", template = tpl)
        val rels = relsList(v2)
        val ids = rels.map { it.first }
        assertEquals(ids.toSet().size, ids.size)
        val hRids = hyperlinkRids(v2)
        assertEquals(1, hRids.size)
        assertEquals(listOf("https://example.com/keep"), rels.filter { it.first == hRids[0] }.map { it.second })
        assertTrue(rels.any { it.first == "rIdStyles" && it.second == "styles.xml" })
        assertTrue(entryBytes(v2, "word/styles.xml").isNotEmpty())
    }
}
