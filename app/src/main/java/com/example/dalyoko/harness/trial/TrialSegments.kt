package com.example.dalyoko.harness.trial

import com.example.dalyoko.data.document.DocxCodec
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
    val anchorAfter: String = "",
    val anchorBeforeLine: String? = null,
    val anchorAfterLine: String? = null,
    val oldLines: List<String>? = null,
    val newLines: List<String>? = null,
) {
    fun resolvedOldLines(): List<String> =
        oldLines ?: if (oldText.isEmpty()) emptyList() else oldText.split('\n')

    fun resolvedNewLines(): List<String> =
        newLines ?: if (newText.isEmpty()) emptyList() else newText.split('\n')
}

object TrialSegmentCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(segments: List<ChangeSegment>): String = json.encodeToString(segments)

    /** Strict decode: corrupted JSON or structurally invalid segments throw instead of returning an empty diff. */
    fun decode(jsonText: String): List<ChangeSegment> {
        try {
            com.example.dalyoko.data.JsonDepthGuard.ensureWithin(jsonText)
            val list = json.decodeFromString<List<ChangeSegment>>(jsonText)
            for (seg in list) {
                if (seg.baseStartLine < 0 || seg.removedCount < 0 || seg.index < 0) {
                    throw IllegalArgumentException("差异段含负值行号或删除行数")
                }
                val ol = seg.oldLines
                if (ol != null && ol.size != seg.removedCount) {
                    throw IllegalArgumentException("差异段 oldLines 大小与 removedCount 不一致")
                }
                if (seg.oldLines != null && seg.newLines == null) {
                    throw IllegalArgumentException("差异段缺少 newLines 行数组")
                }
            }
            return list
        } catch (e: Exception) {
            throw IllegalArgumentException("差异记录 JSON 损坏或结构非法，已拒绝解析：${e.message ?: "未知"}", e)
        }
    }

    fun decodeOrThrow(jsonText: String): List<ChangeSegment> = decode(jsonText)

    private fun splitKeep(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split('\n')

    fun diffTextLines(left: String, right: String): List<DiffLine> = com.example.dalyoko.data.local.diffTextLines(left, right)

    /** Compute minimal line-based change segments; round-trip via [applyAllSegments] is byte-exact. */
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
        if (midA.isEmpty() && midB.isEmpty()) return emptyList()
        // Pure insertion or pure deletion never needs an N×M DP table (avoids allocating 100,001 row arrays on 100k -> 0).
        if (midA.isEmpty()) return listOf(makeSegment(0, prefix, emptyList(), midB.toList(), a))
        if (midB.isEmpty()) return listOf(makeSegment(0, prefix, midA.toList(), emptyList(), a))
        if (midA.size.toLong() * midB.size.toLong() > 400_000L) {
            return buildFallbackSegments(a, b, prefix, suffix)
        }
        val ops = lcsOps(midA, midB)

        val segments = mutableListOf<ChangeSegment>()
        var iA = prefix
        var curOld = mutableListOf<String>()
        var curNew = mutableListOf<String>()
        var curStart = -1
        for (op in ops) {
            when (op.first) {
                'S' -> {
                    if (curOld.isNotEmpty() || curNew.isNotEmpty()) {
                        segments += makeSegment(segments.size, curStart, curOld, curNew, a)
                        curOld = mutableListOf(); curNew = mutableListOf(); curStart = -1
                    }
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
            segments += makeSegment(segments.size, curStart, curOld, curNew, a)
        }
        return segments.mapIndexed { idx, s -> s.copy(index = idx) }
    }

    private fun makeSegment(
        index: Int, startLine: Int, oldL: List<String>, newL: List<String>, baseAll: List<String>,
    ): ChangeSegment {
        val ol = oldL.toList()
        val nl = newL.toList()
        return ChangeSegment(
            index = index,
            baseStartLine = startLine,
            removedCount = ol.size,
            oldText = ol.joinToString("\n"),
            newText = nl.joinToString("\n"),
            anchorBefore = if (startLine > 0) baseAll.getOrElse(startLine - 1) { "" } else "",
            anchorAfter = baseAll.getOrNull(startLine + ol.size).orEmpty(),
            anchorBeforeLine = if (startLine > 0) baseAll.getOrElse(startLine - 1) { null } else null,
            anchorAfterLine = baseAll.getOrNull(startLine + ol.size),
            oldLines = ol,
            newLines = nl,
        )
    }

    private fun buildFallbackSegments(a: List<String>, b: List<String>, prefix: Int, suffix: Int): List<ChangeSegment> {
        val oldList = a.subList(prefix, a.size - suffix).toList()
        val newList = b.subList(prefix, b.size - suffix).toList()
        return listOf(
            ChangeSegment(
                index = 0, baseStartLine = prefix, removedCount = oldList.size,
                oldText = oldList.joinToString("\n"), newText = newList.joinToString("\n"),
                anchorBefore = if (prefix > 0) a.getOrElse(prefix - 1) { "" } else "",
                anchorAfter = a.getOrNull(a.size - suffix).orEmpty(),
                anchorBeforeLine = if (prefix > 0) a.getOrElse(prefix - 1) { null } else null,
                anchorAfterLine = a.getOrNull(a.size - suffix),
                oldLines = oldList, newLines = newList,
            ),
        )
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

    /** Reconstruct content from base + all segments. v2 segments verify exact base line slices and never coerce blindly. */
    fun applyAllSegments(baseText: String, segments: List<ChangeSegment>): String {
        if (segments.all { it.oldLines != null }) {
            // Single-pass ordered concatenation over original coordinates: O(N + output), no repeated removeAt shifting.
            val baseLines = splitKeep(baseText)
            val sorted = segments.sortedWith(compareBy<ChangeSegment> { it.baseStartLine }.thenBy { it.index })
            val out = ArrayList<String>(baseLines.size)
            var cursor = 0
            for (seg in sorted) {
                val oldL = seg.oldLines!!
                val start = seg.baseStartLine
                require(start >= cursor && start >= 0 && start + oldL.size <= baseLines.size && baseLines.subList(start, start + oldL.size) == oldL) {
                    "差异段（index=${seg.index}）与基准行内容不匹配或范围重叠，已拒绝重建"
                }
                for (i in cursor until start) out.add(baseLines[i])
                out.addAll(seg.resolvedNewLines())
                cursor = start + oldL.size
            }
            for (i in cursor until baseLines.size) out.add(baseLines[i])
            return out.joinToString("\n")
        }
        // Legacy pre-V7.2 records (no explicit line arrays): preserve historical positional read-only behavior.
        val lines = splitKeep(baseText).toMutableList()
        val sorted = segments.sortedWith(compareByDescending<ChangeSegment> { it.baseStartLine }.thenByDescending { it.index })
        for (seg in sorted) {
            val ins = seg.resolvedNewLines()
            if (seg.oldLines != null) {
                val oldL = seg.oldLines!!
                val start = seg.baseStartLine
                require(start >= 0 && start + oldL.size <= lines.size && lines.subList(start, start + oldL.size) == oldL) {
                    "差异段（index=${seg.index}）与基准行内容不匹配，已拒绝重建"
                }
                lines.subList(start, start + oldL.size).clear()
                lines.addAll(start, ins)
            } else {
                val start = seg.baseStartLine.coerceIn(0, lines.size)
                val end = (start + seg.removedCount).coerceAtMost(lines.size)
                repeat(end - start) { lines.removeAt(start) }
                lines.addAll(start, ins)
            }
        }
        return lines.joinToString("\n")
    }

    data class TargetApplyResult(val ok: Boolean, val text: String, val reason: String? = null)

    /**
     * Line-boundary-aware merge onto a target text: matches whole line blocks (never substrings inside a line),
     * disambiguates repeated blocks by line-level anchors and base line position, and refuses ambiguous candidates
     * unless user explicitly confirmed lenient append.
     */
    fun applySegmentsToTarget(
        targetText: String,
        selected: List<ChangeSegment>,
        lenientAppend: Boolean = false,
        targetModifiedFromBase: Boolean = false,
    ): TargetApplyResult {
        // Bug 20: legacy V7.1 records without exact line arrays cannot distinguish 0 lines vs 1 empty line / trailing newline;
        // never write ambiguous legacy segments directly onto a user target file.
        val unsafeLegacy = selected.filter { seg ->
            seg.oldLines == null && (
                seg.newText.isEmpty() || seg.newText.endsWith('\n') ||
                    seg.oldText.isEmpty() || seg.oldText.endsWith('\n') ||
                    seg.removedCount != seg.oldText.split('\n').size
                )
        }
        if (unsafeLegacy.isNotEmpty()) {
            return TargetApplyResult(
                false, targetText,
                "有 ${unsafeLegacy.size} 段历史差异记录缺少精确行数组且存在空行/尾换行行数歧义，已禁止直接写回目标（原件保持不变）；请改用整文件采用或重新运行试做生成新版差异",
            )
        }

        val working = splitKeep(targetText).toMutableList()
        val unmatched = ArrayList<ChangeSegment>()
        val ordered = selected.sortedWith(compareBy({ it.baseStartLine }, { it.index }))
        var offsetShift = 0
        for (seg in ordered) {
            val oldL = seg.resolvedOldLines()
            val newL = seg.resolvedNewLines()
            val chosen = chooseSegmentPosition(working, seg, oldL, offsetShift, targetModifiedFromBase)
            if (chosen == null || chosen < 0 || chosen + oldL.size > working.size) {
                unmatched.add(seg)
            } else {
                working.subList(chosen, chosen + oldL.size).clear()
                working.addAll(chosen, newL)
                offsetShift += (newL.size - oldL.size)
            }
        }
        if (unmatched.isNotEmpty()) {
            if (!lenientAppend) {
                return TargetApplyResult(
                    false, targetText,
                    "有 ${unmatched.size} 段在目标行序列中无法匹配或存在多个不可区分的位置，已拒绝修改目标，请查看冲突预览确认",
                )
            }
            val extraLines = unmatched.flatMap { it.resolvedNewLines() }
            val outLines = working.toMutableList().apply { addAll(extraLines) }
            return TargetApplyResult(true, outLines.joinToString("\n"), "有 ${unmatched.size} 段冲突原文已按用户确认附加到末尾")
        }
        return TargetApplyResult(true, working.joinToString("\n"))
    }

    private fun chooseSegmentPosition(
        working: List<String>, seg: ChangeSegment, oldL: List<String>, offsetShift: Int,
        targetModifiedFromBase: Boolean = false,
    ): Int? {
        val isV2 = seg.oldLines != null
        // Before/after anchor: null means file-start/end boundary (for v2); legacy non-empty string fallback otherwise.
        val b: String? = if (isV2 || seg.anchorBeforeLine != null) seg.anchorBeforeLine
            else seg.anchorBefore.takeIf { it.isNotEmpty() }
        val a: String? = if (isV2 || seg.anchorAfterLine != null) seg.anchorAfterLine
            else seg.anchorAfter.takeIf { it.isNotEmpty() }

        fun contextMatchesAt(p: Int): Boolean {
            if (isV2) {
                if (b == null) { if (p != 0) return false } else if (working.getOrNull(p - 1) != b) return false
                if (a == null) { if (p + oldL.size != working.size) return false } else if (working.getOrNull(p + oldL.size) != a) return false
            } else {
                if (b != null && working.getOrNull(p - 1) != b) return false
                if (a != null && working.getOrNull(p + oldL.size) != a) return false
            }
            return true
        }

        val expMax = (working.size - oldL.size).coerceAtLeast(0)
        val exp = (seg.baseStartLine + offsetShift).coerceIn(0, expMax)
        val expBlockOk = if (oldL.size > working.size) false
            else working.subList(exp, exp + oldL.size) == oldL

        // Full context + exact block match candidates.
        val ctxMatches = ArrayList<Int>()
        if (oldL.size <= working.size) {
            for (p in 0..(working.size - oldL.size)) {
                if ((oldL.isEmpty() || working.subList(p, p + oldL.size) == oldL) && contextMatchesAt(p)) ctxMatches.add(p)
            }
        }

        if (targetModifiedFromBase) {
            // Bug 16: on a target already modified relative to base, local immediate anchors may repeat and exp is only an estimate.
            // Never blindly return exp; require unique full-context position (or unique exact old block if context edited elsewhere).
            if (ctxMatches.size == 1) return ctxMatches.first()
            if (ctxMatches.size > 1) return null
            if (oldL.isNotEmpty()) {
                val blockMatches = ArrayList<Int>()
                for (p in 0..(working.size - oldL.size)) {
                    if (working.subList(p, p + oldL.size) == oldL) blockMatches.add(p)
                }
                if (blockMatches.size == 1) return blockMatches.first()
            }
            return null
        }

        if (expBlockOk && contextMatchesAt(exp)) return exp
        if (ctxMatches.size == 1) return ctxMatches.first()
        if (ctxMatches.size > 1) return null

        // Context edited elsewhere in target: fall back to exact block uniqueness (never duplicate substrings).
        if (oldL.isNotEmpty()) {
            val blockMatches = ArrayList<Int>()
            for (p in 0..(working.size - oldL.size)) {
                if (working.subList(p, p + oldL.size) == oldL) blockMatches.add(p)
            }
            if (blockMatches.size == 1) return blockMatches.first()
            return null
        }
        return null
    }
}

object TrialFormatChecks {
    private val json = Json { ignoreUnknownKeys = true }
    private val mdHeadingPrefixRegex = Regex("^#{1,6}\\s+")
    private val mdTableDelimRegex = Regex("^\\|?[\\s:-]+\\|[\\s|:-]*$")

    fun strictUtf8(bytes: ByteArray): String? = runCatching {
        Charset.forName("UTF-8").newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    /** Text-safe for line diff: valid strict UTF-8 and contains no NUL byte. Everything else is treated as binary/opaque bytes. */
    fun isUtf8Text(bytes: ByteArray): Boolean = !bytes.contains(0.toByte()) && strictUtf8(bytes) != null

    fun markdownToPlainText(md: String): String = buildString {
        val lines = md.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var fenceMarker: Char? = null
        var fenceLength = 0
        for (rawLine in lines) {
            val content = stripBlockquotePrefix(rawLine)
            if (fenceMarker != null) {
                val indent = leadingSpacesUpTo3(content)
                if (indent >= 0) {
                    var end = indent
                    while (end < content.length && content[end] == fenceMarker) end++
                    if (end - indent >= fenceLength && content.substring(end).isBlank()) {
                        fenceMarker = null
                        fenceLength = 0
                        continue
                    }
                }
                appendLine(content)
                continue
            }
            val open = matchFenceOpen(content)
            if (open != null) {
                fenceMarker = open.first
                fenceLength = open.second
                continue
            }
            if (isThematicBreak(content)) continue
            val l = stripAtxHeadingPrefix(content)
            if (l.trim().matches(mdTableDelimRegex) && l.contains("-")) continue
            appendLine(stripInlineMarkdownPreservingCode(l).trimEnd())
        }
    }.trimEnd() + "\n"

    private fun leadingSpacesUpTo3(line: String): Int {
        var i = 0
        while (i < line.length && line[i] == ' ') i++
        return if (i <= 3) i else -1
    }

    private fun stripBlockquotePrefix(line: String): String {
        var pos = 0
        while (true) {
            var start = pos
            var spaces = 0
            while (start < line.length && line[start] == ' ' && spaces < 4) {
                start++
                spaces++
            }
            if (spaces > 3 || start >= line.length || line[start] != '>') {
                return if (pos == 0) line else line.substring(pos)
            }
            pos = start + 1
            if (pos < line.length && (line[pos] == ' ' || line[pos] == '\t')) pos++
        }
    }

    private fun matchFenceOpen(line: String): Pair<Char, Int>? {
        val start = leadingSpacesUpTo3(line)
        if (start < 0 || start >= line.length) return null
        val marker = line[start]
        if (marker != '`' && marker != '~') return null
        var end = start
        while (end < line.length && line[end] == marker) end++
        if (end - start < 3) return null
        val info = line.substring(end)
        if (marker == '`' && info.contains('`')) return null
        return marker to (end - start)
    }

    private fun isThematicBreak(line: String): Boolean {
        val start = leadingSpacesUpTo3(line)
        if (start < 0) return false
        var marker: Char? = null
        var count = 0
        for (index in start until line.length) {
            val c = line[index]
            if (c == ' ' || c == '\t') continue
            if (c != '-' && c != '*' && c != '_') return false
            if (marker == null) marker = c else if (marker != c) return false
            count++
        }
        return count >= 3
    }

    private fun stripAtxHeadingPrefix(line: String): String {
        val start = leadingSpacesUpTo3(line)
        if (start < 0 || start >= line.length || line[start] != '#') return line
        var end = start
        while (end < line.length && end - start < 6 && line[end] == '#') end++
        if (end - start == 0 || (end < line.length && line[end] == '#')) return line
        if (end < line.length && line[end] != ' ' && line[end] != '\t') return line
        var contentStart = end
        while (contentStart < line.length && (line[contentStart] == ' ' || line[contentStart] == '\t')) contentStart++
        return line.substring(contentStart)
    }

    private fun stripInlineMarkdownPreservingCode(line: String): String {
        val out = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '`') {
                var runEnd = i
                while (runEnd < line.length && line[runEnd] == '`') runEnd++
                val runLen = runEnd - i
                var search = runEnd
                var closeEnd = -1
                while (search < line.length) {
                    val idx = line.indexOf('`', search)
                    if (idx < 0) break
                    var end = idx
                    while (end < line.length && line[end] == '`') end++
                    if (end - idx == runLen) {
                        closeEnd = end
                        break
                    }
                    search = end
                }
                if (closeEnd >= 0) {
                    out.append(line.substring(runEnd, closeEnd - runLen))
                    i = closeEnd
                } else {
                    out.append(line, i, runEnd)
                    i = runEnd
                }
                continue
            }
            if (c == '*' && i + 1 < line.length && line[i + 1] == '*') {
                i += 2
                continue
            }
            if (c == '_' && i + 1 < line.length && line[i + 1] == '_') {
                val prevCh = if (out.isEmpty()) null else out[out.length - 1]
                val nextCh = if (i + 2 < line.length) line[i + 2] else null
                val prevWord = prevCh != null && prevCh.isLetterOrDigit()
                val nextWord = nextCh != null && nextCh.isLetterOrDigit()
                if (!(prevWord && nextWord)) {
                    i += 2
                    continue
                }
            }
            if (c == '|') {
                out.append("  ")
                i++
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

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
        return com.example.dalyoko.data.CsvFormulaSafety.escapeField(clean)
    }

    private fun hasUnclosedMarkdownFence(text: String): Boolean {
        var openMarker: Char? = null
        var openLength = 0
        for (rawLine in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            var start = 0
            while (start < rawLine.length && start < 4 && rawLine[start] == ' ') start++
            if (start > 3 || start >= rawLine.length) continue
            val line = rawLine
            if (openMarker == null) {
                val marker = line[start]
                if (marker != '`' && marker != '~') continue
                var end = start
                while (end < line.length && line[end] == marker) end++
                if (end - start < 3) continue
                val info = line.substring(end)
                if (marker == '`' && info.contains('`')) continue
                openMarker = marker
                openLength = end - start
            } else {
                if (line[start] != openMarker) continue
                var end = start
                while (end < line.length && line[end] == openMarker) end++
                if (end - start >= openLength && line.substring(end).isBlank()) {
                    openMarker = null
                    openLength = 0
                }
            }
        }
        return openMarker != null
    }

    fun parseCsvRecords(text: String): List<List<String>>? {
        val rows = mutableListOf<List<String>>()
        val curRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var afterClosingQuote = false
        var i = 0
        fun endField() {
            curRow.add(cell.toString())
            cell.setLength(0)
            afterClosingQuote = false
        }
        fun endRow() {
            endField()
            rows.add(curRow.toList())
            curRow.clear()
        }
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"')
                        i++
                    } else {
                        inQuotes = false
                        afterClosingQuote = true
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        if (cell.isNotEmpty() || afterClosingQuote) return null
                        inQuotes = true
                    }
                    ',' -> endField()
                    '\n' -> endRow()
                    '\r' -> {
                        endRow()
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                    }
                    else -> {
                        if (afterClosingQuote) return null
                        cell.append(ch)
                    }
                }
            }
            i++
        }
        if (inQuotes) return null
        if (cell.isNotEmpty() || curRow.isNotEmpty() || afterClosingQuote) {
            endField()
            rows.add(curRow.toList())
        }
        return rows
    }

    fun verifyNonPdf(formatOrExt: String, bytes: ByteArray): Pair<Boolean, String> {
        val f = formatOrExt.lowercase()
        if (f == "docx" || f.endsWith(".docx")) {
            if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) {
                return false to "DOCX 不是有效的 ZIP(OOXML) 文件"
            }
            return runCatching {
                val md = DocxCodec.readToMarkdown(java.io.ByteArrayInputStream(bytes))
                if (md.isBlank()) false to "DOCX 正文为空" else true to "Word DOCX 格式检查通过"
            }.getOrElse { false to "DOCX 结构或正文 XML 无效：${it.message?.take(60)}" }
        }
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
            if (hasUnclosedMarkdownFence(text)) return false to "Markdown 代码块围栏 ``` 未闭合"
            return true to "Markdown 格式检查通过"
        }
        if (isJson) {
            return runCatching { json.parseToJsonElement(text); true to "JSON 解析通过" }.getOrElse { false to "JSON 语法错误：${it.message?.take(50)}" }
        }
        return true to "文本 UTF-8 编码检查通过"
    }
}
