package com.example.dalyoko.harness.trial

import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.diffTextLines
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ChangeSegment(
    val index: Int,
    val baseStartLine: Int,
    val removedCount: Int,
    val oldText: String,
    val newText: String,
    val anchorBefore: String = "",
)

object TrialSegmentCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(segments: List<ChangeSegment>): String = json.encodeToString(segments)

    fun decode(jsonText: String): List<ChangeSegment> =
        runCatching { json.decodeFromString<List<ChangeSegment>>(jsonText) }.getOrDefault(emptyList())

    private fun splitKeep(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split('\n')

    fun diffTextLines(left: String, right: String): List<DiffLine> = com.example.dalyoko.data.local.diffTextLines(left, right)

    /** Compute minimal line-based change segments; round-trip via [applyAllSegments] is exact. */
    fun computeSegments(baseText: String, newText: String): List<ChangeSegment> {
        if (baseText == newText) return emptyList()
        val a = splitKeep(baseText)
        val b = splitKeep(newText)
        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
        var suffix = 0
        while (suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++

        val midA = a.subList(prefix, a.size - suffix)
        val midB = b.subList(prefix, b.size - suffix)
        if (midA.size.toLong() * midB.size.toLong() > 400_000L) {
            return buildFallbackSegments(a, b, prefix, suffix)
        }
        val ops = lcsOps(midA, midB)

        val segments = mutableListOf<ChangeSegment>()
        var iA = prefix
        var curOld = mutableListOf<String>()
        var curNew = mutableListOf<String>()
        var curStart = -1
        var lastAnchor = if (prefix > 0) a[prefix - 1] else ""
        for (op in ops) {
            when (op.first) {
                'S' -> {
                    if (curOld.isNotEmpty() || curNew.isNotEmpty()) {
                        segments += ChangeSegment(segments.size, curStart, curOld.size, curOld.joinToString("\n"), curNew.joinToString("\n"), lastAnchor)
                        curOld = mutableListOf(); curNew = mutableListOf(); curStart = -1
                    }
                    lastAnchor = op.second
                    iA++
                }
                'D' -> {
                    if (curStart < 0) curStart = iA
                    curOld.add(op.second)
                    iA++
                }
                'I' -> {
                    if (curStart < 0) curStart = iA
                    curNew.add(op.second)
                }
            }
        }
        if (curOld.isNotEmpty() || curNew.isNotEmpty()) {
            segments += ChangeSegment(segments.size, curStart, curOld.size, curOld.joinToString("\n"), curNew.joinToString("\n"), lastAnchor)
        }
        return segments.mapIndexed { idx, s -> s.copy(index = idx) }
    }

    private fun buildFallbackSegments(a: List<String>, b: List<String>, prefix: Int, suffix: Int): List<ChangeSegment> {
        val oldMid = a.subList(prefix, a.size - suffix).joinToString("\n")
        val newMid = b.subList(prefix, b.size - suffix).joinToString("\n")
        val anchor = if (prefix > 0) a[prefix - 1] else ""
        return listOf(ChangeSegment(0, prefix, a.size - suffix - prefix, oldMid, newMid, anchor))
    }

    private fun lcsOps(a: List<String>, b: List<String>): List<Pair<Char, String>> {
        val n = a.size; val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val out = ArrayList<Pair<Char, String>>()
        var i = 0; var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> { out.add('S' to a[i]); i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> { out.add('D' to a[i]); i++ }
                else -> { out.add('I' to b[j]); j++ }
            }
        }
        while (i < n) out.add('D' to a[i++])
        while (j < m) out.add('I' to b[j++])
        return out
    }

    /** Reconstruct content from base + all segments using exact base line indices (byte-exact for unchanged base). */
    fun applyAllSegments(baseText: String, segments: List<ChangeSegment>): String {
        val lines = splitKeep(baseText).toMutableList()
        val sorted = segments.sortedByDescending { it.baseStartLine }
        for (seg in sorted) {
            val start = seg.baseStartLine.coerceIn(0, lines.size)
            val end = (start + seg.removedCount).coerceAtMost(lines.size)
            repeat(end - start) { lines.removeAt(start) }
            val ins = if (seg.newText.isEmpty()) emptyList() else seg.newText.split('\n')
            lines.addAll(start, ins)
        }
        return lines.joinToString("\n")
    }

    data class TargetApplyResult(val ok: Boolean, val text: String, val reason: String? = null)

    /** Apply selected change segments onto another target text by exact oldText matching (context-aware). */
    fun applySegmentsToTarget(targetText: String, selected: List<ChangeSegment>, lenientAppend: Boolean = false): TargetApplyResult {
        var cur = targetText
        val unmatched = mutableListOf<ChangeSegment>()
        val ordered = selected.sortedBy { it.baseStartLine }
        for (seg in ordered) {
            if (seg.oldText.isEmpty()) {
                val anchor = seg.anchorBefore
                if (anchor.isNotEmpty()) {
                    val anchorIdx = cur.indexOf(anchor)
                    if (anchorIdx >= 0) {
                        val insertPos = anchorIdx + anchor.length
                        val addition = (if (cur.getOrNull(insertPos - 1) == '\n') "" else "\n") + seg.newText
                        cur = cur.substring(0, insertPos) + addition + cur.substring(insertPos)
                        continue
                    }
                }
                unmatched.add(seg)
                continue
            }
            val firstIdx = cur.indexOf(seg.oldText)
            if (firstIdx < 0) {
                unmatched.add(seg)
                continue
            }
            val secondIdx = cur.indexOf(seg.oldText, firstIdx + 1)
            val pos = if (secondIdx < 0) firstIdx else {
                val anchor = seg.anchorBefore
                val aIdx = if (anchor.isNotEmpty()) cur.indexOf(anchor) else -1
                if (aIdx >= 0 && aIdx < firstIdx && firstIdx - aIdx < secondIdx - aIdx) firstIdx else firstIdx
            }
            cur = cur.substring(0, pos) + seg.newText + cur.substring(pos + seg.oldText.length)
        }
        if (unmatched.isNotEmpty()) {
            if (!lenientAppend) {
                return TargetApplyResult(false, targetText, "有 ${unmatched.size} 段原文在目标当前版本中匹配不到（目标对应位置已被改动），需查看冲突预览确认")
            }
            val extra = unmatched.joinToString("\n") { it.newText }
            val appended = if (cur.endsWith("\n") || cur.isEmpty()) cur + extra else cur + "\n" + extra
            return TargetApplyResult(true, appended, "有 ${unmatched.size} 段冲突原文已按用户确认附加到末尾")
        }
        return TargetApplyResult(true, cur)
    }
}

object TrialFormatChecks {
    private val json = Json { ignoreUnknownKeys = true }

    fun strictUtf8(bytes: ByteArray): String? = runCatching {
        Charset.forName("UTF-8").newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    fun markdownToPlainText(md: String): String = buildString {
        for (line in md.split('\n')) {
            val l = line.replace(Regex("^#{1,6}\\s+"), "").removePrefix("> ")
            if (l.trim().matches(Regex("^\\|?[\\s:-]+\\|[\\s|:-]*$")) && l.contains("-")) continue
            val cleaned = l.replace("**", "").replace("__", "").replace("`", "").replace("|", "  ")
            appendLine(cleaned.trimEnd())
        }
    }.trimEnd() + "\n"

    fun markdownToCsv(md: String): String {
        val blocks = com.example.dalyoko.ui.markdown.parseMarkdown(md)
        val table = blocks.filterIsInstance<com.example.dalyoko.ui.markdown.MarkdownTable>().firstOrNull()
        val rows = if (table != null) {
            fun cellText(inlines: List<com.example.dalyoko.ui.markdown.MarkdownInline>): String = buildString {
                for (i in inlines) {
                    when (i) {
                        is com.example.dalyoko.ui.markdown.MarkdownPlainText -> append(i.text)
                        is com.example.dalyoko.ui.markdown.MarkdownInlineCode -> append(i.text)
                        is com.example.dalyoko.ui.markdown.MarkdownLink -> append(i.text)
                        is com.example.dalyoko.ui.markdown.MarkdownInlineMath -> append(i.latex)
                    }
                }
            }
            val header = table.headers.map { cellText(it) }
            listOf(header) + table.rows.map { r -> (0 until header.size).map { idx -> cellText(r.getOrElse(idx) { emptyList() }) } }
        } else {
            listOf(listOf("内容")) + md.lines().filter { it.isNotBlank() }.map { listOf(it.trim()) }
        }
        return rows.joinToString("\r\n") { row -> row.joinToString(",") { csvEscape(it) } } + "\r\n"
    }

    private fun csvEscape(s: String): String {
        val clean = s.replace("\r", " ").replace("\n", " ")
        return if (clean.any { it == ',' || it == '"' }) "\"" + clean.replace("\"", "\"\"") + "\"" else clean
    }

    fun parseCsvRecords(text: String): List<List<String>>? {
        val rows = mutableListOf<List<String>>()
        val curRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ }
                    else inQuotes = false
                } else cell.append(ch)
            } else {
                when (ch) {
                    '"' -> if (cell.isEmpty()) inQuotes = true else return null
                    ',' -> { curRow.add(cell.toString()); cell.setLength(0) }
                    '\n' -> {
                        curRow.add(cell.toString().removeSuffix("\r")); cell.setLength(0)
                        rows.add(curRow.toList()); curRow.clear()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (inQuotes) return null
        if (cell.isNotEmpty() || curRow.isNotEmpty()) {
            curRow.add(cell.toString().removeSuffix("\r"))
            rows.add(curRow.toList())
        }
        return rows
    }

    fun verifyNonPdf(formatOrExt: String, bytes: ByteArray): Pair<Boolean, String> {
        val f = formatOrExt.lowercase()
        val isCsv = f == "csv" || f.endsWith(".csv")
        val isMd = f == "md" || f.endsWith(".md") || f.endsWith(".markdown")
        val isJson = f == "json" || f.endsWith(".json")
        val text = strictUtf8(bytes) ?: return false to "非有效 UTF-8 编码"
        if (text.contains('\u0000')) return false to "包含非法 NUL 字节"
        if (text.isBlank()) return false to "内容为空"
        if (isCsv) {
            val records = parseCsvRecords(text) ?: return false to "CSV 引号未闭合或引号格式非法"
            if (records.isEmpty()) return false to "CSV 无表头"
            val cols = records[0].size
            if (cols == 0 || records[0].all { it.isBlank() }) return false to "CSV 表头为空"
            val badRow = records.indexOfFirst { it.size != cols }
            if (badRow >= 0) return false to "CSV 第 ${badRow + 1} 行列数(${records[badRow].size})与表头列数($cols)不一致"
            return true to "CSV 格式检查通过（共 ${records.size} 行 × $cols 列）"
        }
        if (isMd) {
            val fences = text.lines().count { it.trimStart().startsWith("```") }
            if (fences % 2 != 0) return false to "Markdown 代码块围栏 ``` 未闭合"
            return true to "Markdown 格式检查通过"
        }
        if (isJson) {
            return runCatching { json.parseToJsonElement(text); true to "JSON 解析通过" }.getOrElse { false to "JSON 语法错误：${it.message?.take(50)}" }
        }
        return true to "文本 UTF-8 编码检查通过"
    }
}
