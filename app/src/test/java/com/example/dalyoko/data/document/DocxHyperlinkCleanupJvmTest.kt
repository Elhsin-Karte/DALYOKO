package com.example.dalyoko.data.document

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DocxHyperlinkCleanupJvmTest {
    private data class Rel(val id: String, val type: String, val target: String)

    private val relsNs = "http://schemas.openxmlformats.org/package/2006/relationships"
    private val rNs = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun entryMap(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val out = ByteArrayOutputStream()
                    zis.copyTo(out)
                    map[e.name] = out.toByteArray()
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return map
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun exportMd(md: String, template: ByteArray? = null): ByteArray {
        val bos = ByteArrayOutputStream()
        DocxCodec.markdownToDocx(md, bos, template?.let { ByteArrayInputStream(it) })
        return bos.toByteArray()
    }

    private fun parseRels(xml: ByteArray): List<Rel> {
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val nodes = doc.getElementsByTagNameNS(relsNs, "Relationship")
        val out = ArrayList<Rel>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            out += Rel(el.getAttribute("Id"), el.getAttribute("Type"), el.getAttribute("Target"))
        }
        return out
    }

    private fun documentRIds(documentXml: ByteArray): List<String> {
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(documentXml))
        val all = doc.getElementsByTagName("*")
        val out = ArrayList<String>()
        for (i in 0 until all.length) {
            val el = all.item(i) as? Element ?: continue
            if (el.hasAttributeNS(rNs, "id")) out += el.getAttributeNS(rNs, "id")
        }
        return out
    }

    private fun templateWithStaleLinksAndNonHyperlinkRels(): ByteArray {
        val base = exportMd("首 [旧甲](https://old-a.example.com/) 中 [旧乙](https://old-b.example.com/) 尾")
        val entries = entryMap(base)
        val relsText = String(entries.getValue("word/_rels/document.xml.rels"), Charsets.UTF_8)
        val extraRels = buildString {
            append("<Relationship Id=\"rId42\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink\" Target=\"https://orphan-custom.example.com/stale\" TargetMode=\"External\"/>")
            append("<Relationship Id=\"rIdHdr9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/header\" Target=\"header1.xml\"/>")
            append("<Relationship Id=\"rIdImg9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/image1.png\"/>")
        }
        entries["word/_rels/document.xml.rels"] = relsText.replace("</Relationships>", "$extraRels</Relationships>").toByteArray(Charsets.UTF_8)

        val docText = String(entries.getValue("word/document.xml"), Charsets.UTF_8)
        val newSectPr = "<w:sectPr><w:headerReference w:type=\"default\" r:id=\"rIdHdr9\"/><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr>"
        val updatedDoc = docText.replace(Regex("<w:sectPr\\b[^>]*>[\\s\\S]*?</w:sectPr>"), newSectPr)
        assertTrue("test template sectPr must be replaced", updatedDoc != docText && updatedDoc.contains("rIdHdr9"))
        entries["word/document.xml"] = updatedDoc.toByteArray(Charsets.UTF_8)
        entries["word/header1.xml"] = "<w:hdr xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:p/></w:hdr>".toByteArray(Charsets.UTF_8)
        entries["word/media/image1.png"] = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        return zipOf(entries)
    }

    @Test
    fun n139_replacedSingleLinkRemovesAllOldHyperlinkRelsButKeepsNonHyperlinkRelsAndTargets() {
        val tpl = templateWithStaleLinksAndNonHyperlinkRels()
        val out = exportMd("新文档只有 [新链接](https://new-only.example.com/path) 一个链接", template = tpl)
        val entries = entryMap(out)
        val relBytes = entries.getValue("word/_rels/document.xml.rels")
        val relText = String(relBytes, Charsets.UTF_8)
        val rels = parseRels(relBytes)
        val ids = rels.map { it.id }

        assertEquals("Relationship Ids must be unique", ids.size, ids.toSet().size)
        assertFalse(relText.contains("old-a.example.com"))
        assertFalse("stale link removed by new markdown must not leave orphan rIdLink2 rel", relText.contains("old-b.example.com"))
        assertFalse("orphan custom hyperlink rel from template must be removed", relText.contains("orphan-custom.example.com"))

        val hyperlinks = rels.filter { it.type.substringAfterLast('/') == "hyperlink" }
        assertEquals(1, hyperlinks.size)
        assertEquals("https://new-only.example.com/path", hyperlinks.single().target)

        val byId = rels.associateBy { it.id }
        assertEquals("header1.xml", byId["rIdHdr9"]?.target)
        assertEquals("media/image1.png", byId["rIdImg9"]?.target)
        assertEquals("styles.xml", byId["rIdStyles"]?.target)
        assertTrue(entries["word/header1.xml"] != null && entries["word/header1.xml"]!!.isNotEmpty())
        assertTrue(entries["word/media/image1.png"] != null && entries["word/media/image1.png"]!!.isNotEmpty())

        val docRids = documentRIds(entries.getValue("word/document.xml"))
        assertTrue("template headerReference r:id must survive in document.xml", docRids.contains("rIdHdr9"))
        assertTrue("new hyperlink r:id must be present in document.xml", hyperlinks.isNotEmpty() && hyperlinks.single().id in docRids)
        for (rid in docRids) {
            assertTrue("document.xml r:id=$rid must resolve in document.xml.rels (ids=$ids)", rid in byId)
        }
    }

    @Test
    fun n139_removingAllLinksProducesZeroHyperlinkRelsWithoutTouchingStylesOrHeader() {
        val tpl = templateWithStaleLinksAndNonHyperlinkRels()
        val out = exportMd("纯文字内容，已经没有任何链接。", template = tpl)
        val entries = entryMap(out)
        val relBytes = entries.getValue("word/_rels/document.xml.rels")
        val relText = String(relBytes, Charsets.UTF_8)
        val rels = parseRels(relBytes)

        assertEquals(0, rels.count { it.type.substringAfterLast('/') == "hyperlink" })
        assertFalse(relText.contains("http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink"))
        assertFalse(relText.contains("old-a.example.com"))
        assertFalse(relText.contains("old-b.example.com"))
        assertFalse(relText.contains("orphan-custom.example.com"))
        assertTrue(rels.any { it.id == "rIdStyles" })
        assertTrue(rels.any { it.id == "rIdHdr9" })
        assertTrue(rels.any { it.id == "rIdImg9" })
    }
}
