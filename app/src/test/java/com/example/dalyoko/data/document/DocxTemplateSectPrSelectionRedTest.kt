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
import org.w3c.dom.Node

class DocxTemplateSectPrSelectionRedTest {
    private val wNs = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private val rNs = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private val q = 34.toChar()
    private val lf = 10.toChar()

    private data class SectInfo(
        val pgW: String,
        val pgH: String,
        val marginLeft: String,
        val directCount: Int,
        val totalCount: Int,
    )

    private fun local(el: Element): String = el.localName ?: el.tagName.substringAfterLast(':')

    private fun entryBytes(zipBytes: ByteArray, name: String): ByteArray {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (e.name == name) {
                    val out = ByteArrayOutputStream()
                    zis.copyTo(out)
                    return out.toByteArray()
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        throw AssertionError("zip entry missing: $name")
    }

    private fun rebuildWithDocumentXml(zipBytes: ByteArray, newXml: String): ByteArray {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val out = ByteArrayOutputStream()
                zis.copyTo(out)
                entries[e.name] = out.toByteArray()
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        entries["word/document.xml"] = newXml.toByteArray(Charsets.UTF_8)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun templateWithBodyAndRootExtra(bodyInner: String, extraRootNs: String = ""): ByteArray {
        val baseOut = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("旧标题${lf}${lf}旧正文", baseOut)
        val baseDocXml = String(entryBytes(baseOut.toByteArray(), "word/document.xml"), Charsets.UTF_8)
        val s = baseDocXml.indexOf("<w:body>")
        val e = baseDocXml.indexOf("</w:body>")
        require(s >= 0 && e > s) { "unexpected base document.xml structure" }
        if (extraRootNs.isNotEmpty()) {
            val docTagStart = baseDocXml.indexOf("<w:document")
            val docTagEnd = baseDocXml.indexOf('>', docTagStart)
            val docOpenTag = baseDocXml.substring(docTagStart, docTagEnd)
            val newDocOpenTag = docOpenTag + " " + extraRootNs
            val rebuiltPrefix = baseDocXml.substring(0, docTagStart) + newDocOpenTag + baseDocXml.substring(docTagEnd, s + "<w:body>".length)
            val rebuilt = rebuiltPrefix + bodyInner + baseDocXml.substring(e)
            return rebuildWithDocumentXml(baseOut.toByteArray(), rebuilt)
        }
        val rebuilt = baseDocXml.substring(0, s + "<w:body>".length) + bodyInner + baseDocXml.substring(e)
        return rebuildWithDocumentXml(baseOut.toByteArray(), rebuilt)
    }

    private fun exportWithTemplate(template: ByteArray?): ByteArray {
        val bos = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("# 新标题${lf}${lf}新正文段落", bos, template?.let { ByteArrayInputStream(it) })
        return bos.toByteArray()
    }

    private fun inspectBodySectPr(docx: ByteArray): SectInfo {
        try {
            val xmlBytes = entryBytes(docx, "word/document.xml")
            val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val body = doc.getElementsByTagNameNS(wNs, "body").item(0) as? Element
                ?: throw AssertionError("exported document.xml lacks w:body")
            val directSects = mutableListOf<Element>()
            val children = body.childNodes
            for (i in 0 until children.length) {
                val n = children.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && local(n as Element) == "sectPr") directSects.add(n)
            }
            assertEquals("exported body must have exactly one direct sectPr", 1, directSects.size)
            val sect = directSects.last()
            var pgSz: Element? = null
            var pgMar: Element? = null
            forEachChild(sect) { c ->
                if (local(c) == "pgSz") pgSz = c
                if (local(c) == "pgMar") pgMar = c
            }
            val pgW = pgSz?.getAttributeNS(wNs, "w").orEmpty()
            val pgH = pgSz?.getAttributeNS(wNs, "h").orEmpty()
            val left = pgMar?.getAttributeNS(wNs, "left").orEmpty()
            val totalCount = doc.getElementsByTagNameNS(wNs, "sectPr").length
            return SectInfo(pgW, pgH, left, directSects.size, totalCount)
        } catch (ae: AssertionError) {
            throw ae
        } catch (t: Throwable) {
            throw AssertionError("exported word/document.xml is not well-formed or inspectable: ${t.message}", t)
        }
    }

    private fun forEachChild(el: Element, action: (Element) -> Unit) {
        val ch = el.childNodes
        for (i in 0 until ch.length) {
            val n = ch.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) action(n as Element)
        }
    }

    private fun sectPrXml(w: String, h: String, left: String, innerExtra: String = ""): String =
        "<w:sectPr><w:pgSz w:w=${q}$w${q} w:h=${q}$h${q}/><w:pgMar w:top=${q}1000${q} w:right=${q}1200${q} w:bottom=${q}1100${q} w:left=${q}$left${q}/>$innerExtra</w:sectPr>"

    private fun pWithBreakSectPr(text: String, sectXml: String): String =
        "<w:p><w:pPr>$sectXml</w:pPr><w:r><w:t>$text</w:t></w:r></w:p>"

    @Test
    fun c16MultiSectionTemplateUsesFinalBodySectPrNotFirstParagraphBreak() {
        val body = buildString {
            append(pWithBreakSectPr("封面节文字", sectPrXml("11906", "16838", "1111")))
            append(pWithBreakSectPr("第二节文字", sectPrXml("16838", "11906", "2222")))
            append("<w:p><w:r><w:t>最终正文节</w:t></w:r></w:p>")
            append(sectPrXml("16838", "11906", "3333"))
        }
        val tpl = templateWithBodyAndRootExtra(body)
        val out = exportWithTemplate(tpl)
        val info = inspectBodySectPr(out)
        assertEquals("final body sectPr left margin must win over paragraph-level section breaks", "3333", info.marginLeft)
        assertEquals("16838", info.pgW)
        assertEquals("11906", info.pgH)
        assertEquals(1, info.totalCount)
        val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(out))
        assertTrue(readBack.contains("新正文段落") && !readBack.contains("旧正文"))
    }

    @Test
    fun c16LandscapeBreakBeforeFinalPortraitUsesFinalPortraitGeometry() {
        val body = buildString {
            append(pWithBreakSectPr("横向分节符段落", sectPrXml("16838", "11906", "1444")))
            append(sectPrXml("11906", "16838", "2555"))
        }
        val tpl = templateWithBodyAndRootExtra(body)
        val out = exportWithTemplate(tpl)
        val info = inspectBodySectPr(out)
        assertEquals("2555", info.marginLeft)
        assertEquals("11906", info.pgW)
        assertEquals("16838", info.pgH)
        assertEquals(1, info.totalCount)
    }

    @Test
    fun c16SectPrUsingRootDeclaredNamespacePrefixStaysWellFormedXml() {
        val extNsDecl = "xmlns:ext9=${q}urn:example:sect-ext${q}"
        val marker = "<ext9:marker ext9:code=${q}keep${q}/>"
        val body = "<w:p><w:r><w:t>内容</w:t></w:r></w:p>" + sectPrXml("11906", "16838", "3777", marker)
        val tpl = templateWithBodyAndRootExtra(body, extraRootNs = extNsDecl)
        val out = exportWithTemplate(tpl)
        val info = inspectBodySectPr(out)
        assertEquals("3777", info.marginLeft)
        assertEquals(1, info.totalCount)
    }

    @Test
    fun c16SingleSectionAndDefaultTemplatesPositiveControl() {
        val defaultInfo = inspectBodySectPr(exportWithTemplate(null))
        assertEquals("11906", defaultInfo.pgW)
        assertEquals("16838", defaultInfo.pgH)
        assertEquals("1440", defaultInfo.marginLeft)
        assertEquals(1, defaultInfo.totalCount)

        val baseOut = ByteArrayOutputStream()
        DocxCodec.markdownToDocx("旧标题${lf}${lf}旧正文", baseOut)
        val baseDocXml = String(entryBytes(baseOut.toByteArray(), "word/document.xml"), Charsets.UTF_8)
        val customSingle = baseDocXml.replace("w:left=${q}1440${q}", "w:left=${q}2100${q}")
        val singleTpl = rebuildWithDocumentXml(baseOut.toByteArray(), customSingle)
        val singleOut = exportWithTemplate(singleTpl)
        val singleInfo = inspectBodySectPr(singleOut)
        assertEquals("2100", singleInfo.marginLeft)
        assertEquals("11906", singleInfo.pgW)
        assertEquals(1, singleInfo.totalCount)
        val rb = DocxCodec.readToMarkdown(ByteArrayInputStream(singleOut))
        assertTrue(rb.contains("# 新标题") && rb.contains("新正文段落"))
        assertFalse(rb.contains("旧正文"))

        val sectStart = baseDocXml.indexOf("<w:sectPr")
        val sectEndClose = baseDocXml.indexOf("</w:sectPr>", sectStart)
        require(sectStart >= 0 && sectEndClose > sectStart) { "base template should have sectPr" }
        val noSectXml = baseDocXml.substring(0, sectStart) + baseDocXml.substring(sectEndClose + "</w:sectPr>".length)
        assertFalse(noSectXml.contains("sectPr"))
        val noSectInfo = inspectBodySectPr(exportWithTemplate(rebuildWithDocumentXml(baseOut.toByteArray(), noSectXml)))
        assertEquals("11906", noSectInfo.pgW)
        assertEquals("1440", noSectInfo.marginLeft)
        assertEquals(1, noSectInfo.totalCount)
    }
}
