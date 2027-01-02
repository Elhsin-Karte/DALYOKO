package com.example.dalyoko.data.document

import com.example.dalyoko.ui.markdown.MarkdownBlock
import com.example.dalyoko.ui.markdown.MarkdownCodeBlock
import com.example.dalyoko.ui.markdown.MarkdownDivider
import com.example.dalyoko.ui.markdown.MarkdownHeading
import com.example.dalyoko.ui.markdown.MarkdownInline
import com.example.dalyoko.ui.markdown.MarkdownInlineCode
import com.example.dalyoko.ui.markdown.MarkdownInlineMath
import com.example.dalyoko.ui.markdown.MarkdownLink
import com.example.dalyoko.ui.markdown.MarkdownList
import com.example.dalyoko.ui.markdown.MarkdownMathBlock
import com.example.dalyoko.ui.markdown.MarkdownParagraph
import com.example.dalyoko.ui.markdown.MarkdownPlainText
import com.example.dalyoko.ui.markdown.MarkdownQuote
import com.example.dalyoko.ui.markdown.MarkdownTable
import com.example.dalyoko.ui.markdown.parseMarkdown
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

object DocxCodec {
    const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MD_MIME = "text/markdown"
    const val PDF_MIME = "application/pdf"

    private const val W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val MAX_ZIP_BYTES = 40L * 1024 * 1024
    private val ORDERED_NUM_FORMATS = setOf(
        "decimal", "lowerNumber", "decimalZero", "decimalFullWidth", "decimalHalfWidth",
        "lowerLetter", "upperLetter", "lowerRoman", "upperRoman", "ordinal",
        "cardinalText", "ordinalText", "hex", "chicago", "ideographDigital",
        "japaneseCounting", "aiueo", "iroha", "koreanDigital",
    )

    fun readToMarkdown(input: InputStream): String {
        val bytes = readLimited(input, MAX_ZIP_BYTES)
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            var total = 0L
            var entryCount = 0
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory && name.length < 512) {
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) throw IllegalArgumentException("Word 文档压缩条目数过多，无法导入")
                    val remaining = (MAX_ZIP_BYTES - total).coerceAtLeast(0L)
                    if (name in TEXT_XML_ENTRIES) {
                        val data = readZipEntryLimited(zis, remaining, "Word 文档解压体积过大，无法导入")
                        total += data.size
                        entries[name] = data
                    } else {
                        total += drainZipEntryLimited(zis, remaining, "Word 文档解压体积过大，无法导入")
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val docXml = entries["word/document.xml"]
            ?: throw IllegalArgumentException("不是有效的 Word（.docx）文档：缺少 word/document.xml")

        val rels = mutableMapOf<String, String>()
        entries["word/_rels/document.xml.rels"]?.let { relBytes ->
            val relDoc = parseXml(relBytes)
            val nodes = relDoc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val target = el.getAttribute("Target").orEmpty()
                val mode = el.getAttribute("TargetMode").orEmpty()
                if (mode.equals("External", ignoreCase = true) && (target.startsWith("https://") || target.startsWith("http://"))) {
                    rels[el.getAttribute("Id")] = target
                }
            }
        }

        val numFormats = mutableMapOf<String, Map<Int, String>>()
        entries["word/numbering.xml"]?.let { numBytes ->
            val numDoc = parseXml(numBytes)
            val abstractFormats = mutableMapOf<String, MutableMap<Int, String>>()
            val all = numDoc.getElementsByTagName("*")
            for (i in 0 until all.length) {
                val el = all.item(i) as? Element ?: continue
                if (localName(el) == "abstractNum") {
                    val aid = attrW(el, "abstractNumId")
                    val levelMap = abstractFormats.getOrPut(aid) { mutableMapOf() }
                    forEachChildElement(el) { lv ->
                        if (localName(lv) == "lvl") {
                            val ilvl = attrW(lv, "ilvl").toIntOrNull() ?: 0
                            val fmt = firstChildByLocal(lv, "numFmt")?.let { attrW(it, "val") } ?: "bullet"
                            levelMap[ilvl] = fmt
                        }
                    }
                }
            }
            for (i in 0 until all.length) {
                val el = all.item(i) as? Element ?: continue
                if (localName(el) == "num") {
                    val nid = attrW(el, "numId")
                    val ref = firstChildByLocal(el, "abstractNumId")?.let { attrW(it, "val") }.orEmpty()
                    numFormats[nid] = abstractFormats[ref].orEmpty()
                }
            }
        }

        val doc = parseXml(docXml)
        val body = findFirstByLocal(doc.documentElement, "body")
            ?: throw IllegalArgumentException("Word 文档缺少正文 body")
        val out = mutableListOf<String>()
        val tableFlags = mutableListOf<Boolean>()
        forEachChildElement(body) { child ->
            when (localName(child)) {
                "p" -> {
                    out += paragraphToMarkdown(child, rels, numFormats)
                    tableFlags += false
                }
                "tbl" -> {
                    val t = tableToMarkdownLines(child, rels)
                    if (t.isNotEmpty()) {
                        out += t
                        tableFlags += true
                    }
                }
            }
        }
        val joined = StringBuilder()
        for (i in out.indices) {
            if (i > 0) joined.append(if (tableFlags[i - 1] || tableFlags[i]) "\n\n" else "\n")
            joined.append(out[i])
        }
        return joined.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun paragraphToMarkdown(p: Element, rels: Map<String, String>, numFormats: Map<String, Map<Int, String>>): String {
        val pPr = firstChildByLocal(p, "pPr")
        val style = pPr?.let { firstChildByLocal(it, "pStyle") }?.let { attrW(it, "val") }.orEmpty()
        val level = when (style.lowercase(Locale.US)) {
            "heading1", "heading 1", "1", "title" -> 1
            "heading2", "heading 2", "2" -> 2
            "heading3", "heading 3", "3" -> 3
            "heading4", "heading 4", "4" -> 4
            else -> 0
        }
        val numPr = pPr?.let { firstChildByLocal(it, "numPr") }
        val sb = StringBuilder()
        collectRuns(p, rels, sb)
        val inline = cleanInline(sb.toString())
        return when {
            level > 0 -> "#".repeat(level) + " " + inline.trim()
            numPr != null -> {
                val ilvl = firstChildByLocal(numPr, "ilvl")?.let { attrW(it, "val") }?.toIntOrNull() ?: 0
                val numId = firstChildByLocal(numPr, "numId")?.let { attrW(it, "val") }.orEmpty()
                val levelMap = numFormats[numId]
                val fmt = levelMap?.get(ilvl) ?: levelMap?.get(0) ?: "bullet"
                val marker = when {
                    numId == "0" || fmt == "none" -> ""
                    fmt in ORDERED_NUM_FORMATS -> "1. "
                    else -> "- "
                }
                if (marker.isEmpty()) inline.trimEnd()
                else {
                    val indent = if (ilvl > 0) "  " else ""
                    indent + marker + inline.trim()
                }
            }
            else -> if (inline.trimStart().startsWith("• ")) "- " + inline.trimStart().removePrefix("• ") else inline.trimEnd()
        }
    }

    private fun tableToMarkdownLines(tbl: Element, rels: Map<String, String>): String {
        val rows = mutableListOf<List<String>>()
        forEachChildElement(tbl) { tr ->
            if (localName(tr) != "tr") return@forEachChildElement
            val cells = mutableListOf<String>()
            forEachChildElement(tr) { tc ->
                if (localName(tc) != "tc") return@forEachChildElement
                val parts = mutableListOf<String>()
                forEachChildElement(tc) { cp ->
                    if (localName(cp) == "p") {
                        val sb = StringBuilder()
                        collectRuns(cp, rels, sb)
                        val t = cleanInline(sb.toString()).replace('\n', ' ').replace("|", "\\|").trim()
                        if (t.isNotEmpty()) parts += t
                    }
                }
                cells += parts.joinToString(" ")
            }
            if (cells.isNotEmpty()) rows += cells
        }
        if (rows.isEmpty()) return ""
        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
        fun rowLine(r: List<String>) = "| " + (0 until cols).joinToString(" | ") { i -> r.getOrElse(i) { "" } } + " |"
        val header = rowLine(rows.first())
        val sep = "| " + (0 until cols).joinToString(" | ") { "---" } + " |"
        val body = rows.drop(1).joinToString("\n") { rowLine(it) }
        return listOf(header, sep, body).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun collectRuns(parent: Element, rels: Map<String, String>, out: StringBuilder) {
        forEachChildElement(parent) { el ->
            when (localName(el)) {
                "r" -> out.append(runToMarkdown(el))
                "hyperlink" -> {
                    val rid = el.getAttributeNS(R_NS, "id").ifBlank { el.getAttribute("r:id") }
                    val url = rels[rid]
                    val inner = StringBuilder()
                    collectRuns(el, rels, inner)
                    val label = cleanInline(inner.toString()).trim()
                    if (url != null && label.isNotEmpty()) out.append("[").append(label).append("](").append(url).append(")")
                    else out.append(inner)
                }
                "p", "tbl", "body" -> Unit
                else -> collectRuns(el, rels, out)
            }
        }
    }

    private fun runToMarkdown(r: Element): String {
        val rPr = firstChildByLocal(r, "rPr")
        val bold = rPr?.let { firstChildByLocal(it, "b") }?.let { attrW(it, "val").lowercase(Locale.US) !in setOf("0", "false", "off") } ?: false
        val italic = rPr?.let { firstChildByLocal(it, "i") }?.let { attrW(it, "val").lowercase(Locale.US) !in setOf("0", "false", "off") } ?: false
        val strike = rPr?.let { firstChildByLocal(it, "strike") }?.let { attrW(it, "val").lowercase(Locale.US) !in setOf("0", "false", "off") } ?: false
        val rStyle = rPr?.let { firstChildByLocal(it, "rStyle") }?.let { attrW(it, "val") }.orEmpty()
        val font = rPr?.let { firstChildByLocal(it, "rFonts") }?.let { attrW(it, "ascii") }.orEmpty()
        val isCode = rStyle.contains("Code", ignoreCase = true) || font.equals("Consolas", ignoreCase = true) || font.equals("Courier New", ignoreCase = true)

        val raw = StringBuilder()
        var hasImage = false
        forEachChildElement(r) { child ->
            when (localName(child)) {
                "t" -> raw.append(child.textContent ?: "")
                "br", "cr" -> raw.append('\n')
                "tab" -> raw.append('\t')
                "drawing", "pict" -> hasImage = true
            }
        }
        if (hasImage && raw.isEmpty()) raw.append("［图片］")
        val text = raw.toString()
        if (text.isEmpty()) return ""
        if (isCode && text.isNotBlank()) return wrapCodeSpan(text)
        var res = wrapMarker(text, "**", "**", bold)
        res = wrapMarker(res, "*", "*", italic)
        res = wrapMarker(res, "~~", "~~", strike)
        return res
    }

    private fun wrapMarker(text: String, open: String, close: String, enabled: Boolean): String {
        if (!enabled || text.isBlank()) return text
        val core = text.trim()
        val leading = text.takeWhile { it.isWhitespace() }
        val trailing = text.takeLastWhile { it.isWhitespace() }
        return "$leading$open$core$close$trailing"
    }

    private fun cleanInline(s: String): String {
        fun cleanPlainSegment(seg: String): String =
            seg.replace("****", "").replace("** **", " ").replace(Regex("[ \\t]{3,}"), "  ")
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val tick = s.indexOf('`', i)
            if (tick < 0) {
                out.append(cleanPlainSegment(s.substring(i)))
                break
            }
            if (tick > i) out.append(cleanPlainSegment(s.substring(i, tick)))
            val end = codeSpanEnd(s, tick)
            if (end < 0) {
                out.append(cleanPlainSegment(s.substring(tick)))
                break
            }
            out.append(s, tick, end)
            i = end
        }
        return out.toString()
    }

    private fun codeSpanEnd(s: String, openStart: Int): Int {
        var openEnd = openStart
        while (openEnd < s.length && s[openEnd] == '`') openEnd++
        val runLen = openEnd - openStart
        var search = openEnd
        while (search < s.length) {
            val idx = s.indexOf('`', search)
            if (idx < 0) return -1
            var end = idx
            while (end < s.length && s[end] == '`') end++
            if (end - idx == runLen) return end
            search = end
        }
        return -1
    }

    private fun wrapCodeSpan(text: String): String {
        var maxRun = 0
        var cur = 0
        for (ch in text) {
            if (ch == '`') {
                cur++
                if (cur > maxRun) maxRun = cur
            } else {
                cur = 0
            }
        }
        val delim = "`".repeat(maxRun + 1)
        return delim + text + delim
    }

    fun markdownToDocx(markdown: String, output: OutputStream, templateDocx: InputStream? = null) {
        val blocks = parseMarkdown(markdown)
        val hyperlinks = linkedMapOf<String, String>()
        val bodyXml = StringBuilder()
        blocks.forEach { block -> appendBlockXml(block, bodyXml, hyperlinks) }

        var sectPr = DEFAULT_SECTPR
        val templateEntries = templateDocx?.let { tpl ->
            val map = linkedMapOf<String, ByteArray>()
            val bytes = readLimited(tpl, MAX_ZIP_BYTES)
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var e = zis.nextEntry
                var total = 0L
                var entryCount = 0
                while (e != null) {
                    if (!e.isDirectory && e.name.length < 512) {
                        entryCount++
                        if (entryCount > MAX_ZIP_ENTRIES) throw IllegalArgumentException("模板 Word 压缩条目数过多")
                        val remaining = (MAX_ZIP_BYTES - total).coerceAtLeast(0L)
                        val data = readZipEntryLimited(zis, remaining, "模板 Word 文档过大")
                        total += data.size
                        map[e.name] = data
                    }
                    zis.closeEntry()
                    e = zis.nextEntry
                }
            }
            if (!map.containsKey("word/document.xml")) {
                throw IllegalArgumentException("原文件不是有效的 Word（.docx）模板")
            }
            extractSectPr(map.getValue("word/document.xml"))?.let { sectPr = it }
            map
        }

        val documentXml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
            append("<w:document xmlns:w=\"").append(W_NS).append("\" xmlns:r=\"").append(R_NS).append("\"><w:body>")
            append(bodyXml)
            append(sectPr)
            append("</w:body></w:document>")
        }

        val relsXml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
            append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">")
            val seenIds = HashSet<String>()
            if (templateEntries == null) {
                append("<Relationship Id=\"rIdStyles\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>")
                seenIds.add("rIdStyles")
            }
            templateEntries?.get("word/_rels/document.xml.rels")?.let { relBytes ->
                val relDoc = runCatching { parseXml(relBytes) }.getOrNull()
                    ?: throw IllegalArgumentException("模板关系文件 word/_rels/document.xml.rels 不是合法 XML")
                val nodes = relDoc.getElementsByTagName("*")
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as? Element ?: continue
                    if (localName(el) != "Relationship") continue
                    val id = el.getAttribute("Id").orEmpty()
                    val type = el.getAttribute("Type").orEmpty()
                    if (id.isBlank() || id in hyperlinks.keys || type.substringAfterLast('/') == "hyperlink" || !seenIds.add(id)) continue
                    val target = el.getAttribute("Target").orEmpty()
                    val mode = el.getAttribute("TargetMode").orEmpty()
                    append("<Relationship Id=\"").append(esc(id)).append("\" Type=\"").append(esc(type)).append("\" Target=\"").append(esc(target)).append("\"")
                    if (mode.isNotBlank()) append(" TargetMode=\"").append(esc(mode)).append("\"")
                    append("/>")
                }
            }
            hyperlinks.forEach { (rid, url) ->
                if (seenIds.add(rid)) {
                    append("<Relationship Id=\"").append(rid).append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink\" Target=\"")
                        .append(esc(url)).append("\" TargetMode=\"External\"/>")
                }
            }
            append("</Relationships>")
        }

        val entries = templateEntries?.toMutableMap() ?: linkedMapOf()
        if (templateEntries == null) {
            entries["[Content_Types].xml"] = CONTENT_TYPES_XML.toByteArray(Charsets.UTF_8)
            entries["_rels/.rels"] = ROOT_RELS_XML.toByteArray(Charsets.UTF_8)
            entries["word/styles.xml"] = STYLES_XML.toByteArray(Charsets.UTF_8)
            entries["docProps/core.xml"] = coreXml().toByteArray(Charsets.UTF_8)
        }
        entries["word/_rels/document.xml.rels"] = relsXml.toByteArray(Charsets.UTF_8)
        entries["word/document.xml"] = documentXml.toByteArray(Charsets.UTF_8)

        ZipOutputStream(output.buffered()).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
    }

    private fun appendBlockXml(block: MarkdownBlock, out: StringBuilder, links: MutableMap<String, String>) {
        when (block) {
            is MarkdownHeading -> {
                val lvl = block.level.coerceIn(1, 4)
                out.append("<w:p><w:pPr><w:pStyle w:val=\"Heading").append(lvl).append("\"/></w:pPr>")
                appendInlines(block.content, out, links)
                out.append("</w:p>")
            }
            is MarkdownParagraph -> {
                out.append("<w:p>")
                appendInlines(block.content, out, links)
                out.append("</w:p>")
            }
            is MarkdownQuote -> {
                out.append("<w:p><w:pPr><w:ind w:left=\"360\"/><w:pBdr><w:left w:val=\"single\" w:sz=\"12\" w:space=\"8\" w:color=\"8A8A8A\"/></w:pBdr></w:pPr>")
                appendInlines(block.content, out, links)
                out.append("</w:p>")
            }
            is MarkdownList -> {
                block.items.forEachIndexed { i, item ->
                    val checked = block.checkedStates.getOrNull(i)
                    val prefix = when {
                        checked == true -> "☑ "
                        checked == false -> "☐ "
                        block.ordered -> "${i + 1}. "
                        else -> "• "
                    }
                    out.append("<w:p><w:pPr><w:ind w:left=\"420\"/></w:pPr>")
                    appendTextRun(prefix, false, false, false, false, out)
                    appendInlines(item, out, links)
                    out.append("</w:p>")
                }
            }
            is MarkdownTable -> {
                val cols = (block.headers.size.takeIf { it > 0 } ?: block.rows.firstOrNull()?.size ?: 1).coerceAtLeast(1)
                out.append("<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/><w:tblBorders>")
                for (edge in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
                    out.append("<w:$edge w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>")
                }
                out.append("</w:tblBorders></w:tblPr>")
                val rows = listOf(block.headers.ifEmpty { List(cols) { listOf<MarkdownInline>(MarkdownPlainText("")) } }) + block.rows
                rows.forEachIndexed { rIdx, row ->
                    val isHeader = rIdx == 0 && block.headers.isNotEmpty()
                    out.append("<w:tr>")
                    for (c in 0 until cols) {
                        val cellInlines = row.getOrElse(c) { emptyList() }
                        val shd = if (isHeader) "<w:shd w:val=\"clear\" w:fill=\"F2F2F2\"/>" else ""
                        out.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(9360 / cols).append("\" w:type=\"dxa\"/>").append(shd).append("</w:tcPr><w:p>")
                        if (isHeader) {
                            val bolded = cellInlines.map { inline ->
                                if (inline is MarkdownPlainText) inline.copy(bold = true) else inline
                            }
                            appendInlines(bolded, out, links)
                        } else appendInlines(cellInlines, out, links)
                        out.append("</w:p></w:tc>")
                    }
                    out.append("</w:tr>")
                }
                out.append("</w:tbl><w:p/>")
            }
            is MarkdownCodeBlock -> {
                if (block.language.isNotBlank()) {
                    out.append("<w:p><w:pPr><w:shd w:val=\"clear\" w:fill=\"F5F5F5\"/></w:pPr>")
                    appendTextRun(block.language, true, false, false, true, out)
                    out.append("</w:p>")
                }
                out.append("<w:p><w:pPr><w:shd w:val=\"clear\" w:fill=\"F5F5F5\"/></w:pPr>")
                appendTextRun(block.code, false, false, false, true, out)
                out.append("</w:p>")
            }
            is MarkdownMathBlock -> {
                out.append("<w:p><w:pPr><w:shd w:val=\"clear\" w:fill=\"F8F8F8\"/></w:pPr>")
                appendTextRun(block.latex, false, false, false, true, out)
                out.append("</w:p>")
            }
            MarkdownDivider -> {
                out.append("<w:p><w:pPr><w:pBdr><w:bottom w:val=\"single\" w:sz=\"6\" w:space=\"1\" w:color=\"BFBFBF\"/></w:pBdr></w:pPr></w:p>")
            }
        }
    }

    private fun appendInlines(inlines: List<MarkdownInline>, out: StringBuilder, links: MutableMap<String, String>) {
        inlines.forEach { inline ->
            when (inline) {
                is MarkdownPlainText -> appendTextRun(inline.text, inline.bold, inline.italic, inline.strikethrough, false, out)
                is MarkdownInlineCode -> appendTextRun(inline.text, false, false, false, true, out)
                is MarkdownInlineMath -> appendTextRun("\$${inline.latex}\$", false, false, false, true, out)
                is MarkdownLink -> {
                    val url = inline.url
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        val rid = "rIdLink${links.size + 1}"
                        links[rid] = url
                        out.append("<w:hyperlink r:id=\"").append(rid).append("\"><w:r><w:rPr><w:color w:val=\"1A56DB\"/><w:u w:val=\"single\"/></w:rPr>")
                        appendTextContent(inline.text, out)
                        out.append("</w:r></w:hyperlink>")
                    } else {
                        appendTextRun(inline.text, inline.text == url, false, false, false, out)
                    }
                }
            }
        }
    }

    private fun appendTextRun(text: String, bold: Boolean, italic: Boolean, strike: Boolean, code: Boolean, out: StringBuilder) {
        if (text.isEmpty()) return
        val rPr = buildString {
            if (bold) append("<w:b/>")
            if (italic) append("<w:i/>")
            if (strike) append("<w:strike/>")
            if (code) append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/><w:shd w:val=\"clear\" w:fill=\"F2F2F2\"/>")
        }
        if (rPr.isNotEmpty()) out.append("<w:r><w:rPr>").append(rPr).append("</w:rPr>")
        else out.append("<w:r>")
        appendTextContent(text, out)
        out.append("</w:r>")
    }

    private fun appendTextContent(text: String, out: StringBuilder) {
        val parts = text.split('\n')
        parts.forEachIndexed { idx, part ->
            if (idx > 0) out.append("<w:br/>")
            out.append("<w:t xml:space=\"preserve\">").append(esc(part)).append("</w:t>")
        }
    }

    private fun coreXml(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val nowIso = sdf.format(Date())
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><dc:title>DALЁKO 文档</dc:title><dc:creator>DALЁKO</dc:creator><dcterms:created xsi:type="dcterms:W3CDTF">$nowIso</dcterms:created><dcterms:modified xsi:type="dcterms:W3CDTF">$nowIso</dcterms:modified></cp:coreProperties>"""
    }

    private fun extractSectPr(xmlBytes: ByteArray): String? {
        val doc = parseXml(xmlBytes)
        val body = findFirstByLocal(doc.documentElement, "body")
        val directBodySectPrs = mutableListOf<Element>()
        if (body != null) {
            forEachChildElement(body) { el ->
                if (localName(el) == "sectPr") directBodySectPrs.add(el)
            }
        }
        val chosen: Element = directBodySectPrs.lastOrNull() ?: run {
            val all = doc.getElementsByTagName("*")
            var last: Element? = null
            for (i in 0 until all.length) {
                val el = all.item(i) as? Element ?: continue
                if (localName(el) == "sectPr") last = el
            }
            last
        } ?: return null
        val tf = javax.xml.transform.TransformerFactory.newInstance()
        runCatching { tf.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        val transformer = try {
            tf.newTransformer()
        } catch (e: Exception) {
            throw IllegalArgumentException("无法初始化 XML 转换器以提取模板 sectPr", e)
        }
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, "yes")
        val sw = java.io.StringWriter()
        try {
            transformer.transform(javax.xml.transform.dom.DOMSource(chosen), javax.xml.transform.stream.StreamResult(sw))
        } catch (e: Exception) {
            throw IllegalArgumentException("无法序列化模板 sectPr：${e.message?.take(60) ?: "格式错误"}", e)
        }
        return sw.toString()
    }

    private const val MAX_ZIP_ENTRIES = 10_000
    private val TEXT_XML_ENTRIES = setOf("word/document.xml", "word/_rels/document.xml.rels", "word/numbering.xml")

    private fun esc(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                append(ch)
                append(s[i + 1])
                i += 2
                continue
            }
            when {
                ch == '\t' || ch == '\n' || ch == '\r' -> append(ch)
                ch.code < 0x20 || ch == '\uFFFE' || ch == '\uFFFF' || ch.code in 0xD800..0xDFFF -> Unit
                else -> when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
            i++
        }
    }

    private fun readLimited(input: InputStream, maxBytes: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) throw IllegalArgumentException("文件过大（上限 ${maxBytes / 1024 / 1024} MB）")
            baos.write(buf, 0, n)
        }
        return baos.toByteArray()
    }

    private fun readZipEntryLimited(zis: ZipInputStream, maxBytes: Long, message: String): ByteArray {
        val pageSize = 64 * 1024
        val pages = ArrayList<ByteArray>()
        var total = 0L
        while (true) {
            if (total >= maxBytes) {
                if (zis.read() >= 0) throw IllegalArgumentException(message)
                break
            }
            val want = minOf(pageSize.toLong(), maxBytes - total).toInt().coerceAtLeast(1)
            val page = ByteArray(want)
            var off = 0
            while (off < want) {
                val n = zis.read(page, off, want - off)
                if (n < 0) break
                if (n == 0) continue
                off += n
            }
            if (off == 0) break
            total += off
            pages.add(if (off == want) page else page.copyOf(off))
            if (off < want) break
        }
        if (pages.size == 1) return pages[0]
        val out = ByteArray(total.toInt())
        var pos = 0
        for (p in pages) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun drainZipEntryLimited(zis: ZipInputStream, maxBytes: Long, message: String): Long {
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            if (n == 0) continue
            if (total + n > maxBytes) throw IllegalArgumentException(message)
            total += n
        }
        return total
    }

    internal fun xmlHardeningAppliedFeaturesForTest(): List<String> = lastXmlAppliedFeatures

    @Volatile
    private var lastXmlAppliedFeatures: List<String> = emptyList()

    private fun containsForbiddenDtdTokens(bytes: ByteArray): Boolean {
        val n = bytes.size
        if (n == 0) return false
        val unitSize: Int
        val littleEndian: Boolean
        when {
            n >= 4 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xFE &&
                (bytes[2].toInt() and 0xFF) == 0x00 && (bytes[3].toInt() and 0xFF) == 0x00 -> {
                unitSize = 4; littleEndian = true
            }
            n >= 4 && (bytes[0].toInt() and 0xFF) == 0x00 && (bytes[1].toInt() and 0xFF) == 0x00 &&
                (bytes[2].toInt() and 0xFF) == 0xFE && (bytes[3].toInt() and 0xFF) == 0xFF -> {
                unitSize = 4; littleEndian = false
            }
            n >= 4 && bytes[0] == 0x3C.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3] == 0.toByte() -> {
                unitSize = 4; littleEndian = true
            }
            n >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3] == 0x3C.toByte() -> {
                unitSize = 4; littleEndian = false
            }
            n >= 2 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xFE -> {
                unitSize = 2; littleEndian = true
            }
            n >= 2 && (bytes[0].toInt() and 0xFF) == 0xFE && (bytes[1].toInt() and 0xFF) == 0xFF -> {
                unitSize = 2; littleEndian = false
            }
            n >= 4 && bytes[0] == 0x3C.toByte() && bytes[1] == 0.toByte() -> {
                unitSize = 2; littleEndian = true
            }
            n >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0x3C.toByte() -> {
                unitSize = 2; littleEndian = false
            }
            else -> {
                unitSize = 1; littleEndian = true
            }
        }
        val count = n / unitSize

        fun unitAt(i: Int): Int {
            val off = i * unitSize
            return when (unitSize) {
                1 -> bytes[off].toInt() and 0xFF
                2 -> if (littleEndian) {
                    (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
                } else {
                    ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
                }
                else -> if (littleEndian) {
                    (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                        ((bytes[off + 2].toInt() and 0xFF) shl 16) or ((bytes[off + 3].toInt() and 0xFF) shl 24)
                } else {
                    ((bytes[off].toInt() and 0xFF) shl 24) or ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                        ((bytes[off + 2].toInt() and 0xFF) shl 8) or (bytes[off + 3].toInt() and 0xFF)
                }
            }
        }

        fun asciiLower(c: Int): Int = if (c in 65..90) c + 32 else c

        fun matchesAt(start: Int, token: String): Boolean {
            if (start < 0 || start + token.length > count) return false
            for (k in token.indices) {
                if (asciiLower(unitAt(start + k)) != asciiLower(token[k].code)) return false
            }
            return true
        }

        fun findToken(from: Int, token: String): Int {
            var j = from
            val limit = count - token.length
            while (j <= limit) {
                if (matchesAt(j, token)) return j
                j++
            }
            return -1
        }

        var i = 0
        while (i < count) {
            if (matchesAt(i, "<![CDATA[")) {
                val end = findToken(i + 9, "]]>")
                if (end < 0) return false
                i = end + 3
                continue
            }
            if (matchesAt(i, "<!--")) {
                val end = findToken(i + 4, "-->")
                if (end < 0) return false
                i = end + 3
                continue
            }
            if (matchesAt(i, "<!DOCTYPE") || matchesAt(i, "<!ENTITY")) return true
            i++
        }
        return false
    }

    private fun parseXml(bytes: ByteArray): org.w3c.dom.Document {
        if (containsForbiddenDtdTokens(bytes)) {
            throw IllegalArgumentException("Word 文档 XML 包含禁止的 DOCTYPE/ENTITY 声明，已拒绝解析")
        }
        val dbf = DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        dbf.isValidating = false
        val applied = mutableListOf<String>()
        val optionalFeatures = listOf(
            Triple("http://javax.xml.XMLConstants/feature/secure-processing", true, "secure-processing"),
            Triple("http://apache.org/xml/features/disallow-doctype-decl", true, "disallow-doctype-decl"),
            Triple("http://xml.org/sax/features/external-general-entities", false, "external-general-entities=false"),
            Triple("http://xml.org/sax/features/external-parameter-entities", false, "external-parameter-entities=false"),
            Triple("http://apache.org/xml/features/nonvalidating/load-external-dtd", false, "load-external-dtd=false"),
        )
        for ((feature, value, label) in optionalFeatures) {
            runCatching {
                dbf.setFeature(feature, value)
                if (runCatching { dbf.getFeature(feature) == value }.getOrDefault(true)) applied += label
            }
        }
        runCatching { dbf.setExpandEntityReferences(false) }
        runCatching { dbf.isXIncludeAware = false }
        lastXmlAppliedFeatures = applied.toList()
        val db = try {
            dbf.newDocumentBuilder()
        } catch (e: Exception) {
            throw IllegalArgumentException("无法初始化安全的 XML 解析器，已拒绝解析 Word 文档")
        }
        db.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        return try {
            ByteArrayInputStream(bytes).use { db.parse(InputSource(it)) }
        } catch (e: Exception) {
            throw IllegalArgumentException("Word 文档 XML 解析失败或包含不安全内容（${e.message?.take(60) ?: "格式错误"}）")
        }
    }

    private fun localName(el: Element): String = el.localName ?: el.tagName.substringAfterLast(':')

    private fun attrW(el: Element, name: String): String =
        el.getAttributeNS(W_NS, name).ifBlank { el.getAttribute("w:$name") }

    private fun forEachChildElement(el: Element, action: (Element) -> Unit) {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) action(n as Element)
        }
    }

    private fun firstChildByLocal(el: Element, local: String): Element? {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n is Element && localName(n) == local) return n
        }
        return null
    }

    private fun findFirstByLocal(root: Element, local: String): Element? {
        val all = root.getElementsByTagName("*")
        for (i in 0 until all.length) {
            val el = all.item(i) as? Element ?: continue
            if (localName(el) == local) return el
        }
        return null
    }

    private val DEFAULT_SECTPR =
        "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr>"

    private val CONTENT_TYPES_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/><Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/></Types>"""

    private val ROOT_RELS_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/></Relationships>"""

    private val STYLES_XML = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles xmlns:w="$W_NS">""")
        append("""<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="宋体"/><w:sz w:val="22"/><w:szCs w:val="22"/><w:lang w:val="en-US" w:eastAsia="zh-CN"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="120" w:line="276" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>""")
        append("""<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>""")
        val sizes = listOf(32, 28, 26, 24)
        sizes.forEachIndexed { idx, sz ->
            val lvl = idx + 1
            append("<w:style w:type=\"paragraph\" w:styleId=\"Heading$lvl\"><w:name w:val=\"heading $lvl\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/><w:pPr><w:keepNext/><w:spacing w:before=\"240\" w:after=\"120\"/><w:outlineLvl w:val=\"$idx\"/></w:pPr><w:rPr><w:b/><w:color w:val=\"1F4E79\"/><w:sz w:val=\"$sz\"/><w:szCs w:val=\"$sz\"/></w:rPr></w:style>")
        }
        append("</w:styles>")
    }
}
