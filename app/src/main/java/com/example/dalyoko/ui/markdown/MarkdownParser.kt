package com.example.dalyoko.ui.markdown

import java.net.URI

fun parseMarkdown(source: String): List<MarkdownBlock> {
    val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
    if (normalized.isBlank()) return emptyList()

    val lines = normalized.split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    var index = 0

    while (index < lines.size) {
        val line = lines[index]
        if (line.isBlank()) {
            index++
            continue
        }

        val fence = parseFenceOpening(line)
        if (fence != null) {
            var closing = index + 1
            while (closing < lines.size && !isFenceClosing(lines[closing], fence)) {
                closing++
            }
            if (closing == lines.size) {
                blocks += rawParagraph(lines, index, lines.size)
                break
            }
            blocks += MarkdownCodeBlock(
                language = fence.language,
                code = lines.subList(index + 1, closing).joinToString("\n"),
            )
            index = closing + 1
            continue
        }

        val trimmed = line.trim()
        if (trimmed == "$$" || trimmed == "\\[") {
            val delimiter = if (trimmed == "$$") "$$" else "\\]"
            var closing = index + 1
            while (closing < lines.size && lines[closing].trim() != delimiter) {
                closing++
            }
            if (closing == lines.size) {
                blocks += rawParagraph(lines, index, lines.size)
                break
            }
            blocks += MarkdownMathBlock(
                latex = lines.subList(index + 1, closing).joinToString("\n"),
            )
            index = closing + 1
            continue
        }
        if (isSingleLineMathBlock(trimmed)) {
            blocks += MarkdownMathBlock(trimmed.substring(2, trimmed.length - 2))
            index++
            continue
        }

        val table = parseTable(lines, index)
        if (table != null) {
            blocks += table.block
            index = table.nextIndex
            continue
        }

        val heading = parseHeading(line)
        if (heading != null) {
            blocks += MarkdownHeading(heading.level, parseMarkdownInline(heading.text))
            index++
            continue
        }

        val quote = parseQuote(line)
        if (quote != null) {
            val content = mutableListOf<String>()
            while (index < lines.size) {
                val quotedLine = parseQuote(lines[index]) ?: break
                content += quotedLine
                index++
            }
            blocks += MarkdownQuote(parseMarkdownInline(content.joinToString("\n")))
            continue
        }

        if (isHorizontalRule(line)) {
            blocks += MarkdownDivider
            index++
            continue
        }

        val listItem = parseListItem(line)
        if (listItem != null) {
            val ordered = listItem.ordered
            val parsedItems = mutableListOf<ListItem>()
            while (index < lines.size) {
                val item = parseListItem(lines[index]) ?: break
                if (item.ordered != ordered) break
                parsedItems += item
                index++
            }
            val checkedStates = parsedItems.map { it.checked }
            blocks += MarkdownList(
                ordered = ordered,
                items = parsedItems.map { parseMarkdownInline(it.text) },
                checkedStates = if (checkedStates.any { it != null }) checkedStates else emptyList(),
            )
            continue
        }

        val start = index
        index++
        while (index < lines.size && lines[index].isNotBlank() && !startsBlock(lines, index)) {
            index++
        }
        val paragraph = lines.subList(start, index).joinToString("\n")
        blocks += MarkdownParagraph(parseMarkdownInline(paragraph))
    }

    return blocks
}

fun parseMarkdownInline(text: String): List<MarkdownInline> = MarkdownInlineParser.parse(text)

/**
 * Pure URL policy shared by parsing and UI tests. Only HTTP(S) URLs with an authority are links;
 * dangerous schemes (javascript:, file:, data:, etc.) are deliberately downgraded to plain text.
 */
fun isSafeMarkdownUrl(url: String): Boolean {
    val candidate = url.trim()
    if (candidate.isEmpty() || candidate.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) {
        return false
    }
    if (!candidate.startsWith("http://", ignoreCase = true) &&
        !candidate.startsWith("https://", ignoreCase = true)
    ) {
        return false
    }
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    return (scheme == "http" || scheme == "https") && !uri.rawAuthority.isNullOrBlank()
}

sealed interface MarkdownBlock

data class MarkdownParagraph(val content: List<MarkdownInline>) : MarkdownBlock

data class MarkdownHeading(val level: Int, val content: List<MarkdownInline>) : MarkdownBlock

data class MarkdownQuote(val content: List<MarkdownInline>) : MarkdownBlock

/**
 * [checkedStates] is empty for ordinary lists, keeping their model and equality unchanged. For task
 * lists it has one entry per item (`true`/`false` for task items and `null` for plain items).
 */
data class MarkdownList(
    val ordered: Boolean,
    val items: List<List<MarkdownInline>>,
    val checkedStates: List<Boolean?> = emptyList(),
) : MarkdownBlock

data class MarkdownTable(
    val headers: List<List<MarkdownInline>>,
    val alignments: List<MarkdownTableAlignment>,
    val rows: List<List<List<MarkdownInline>>>,
) : MarkdownBlock {
    val header: List<List<MarkdownInline>> get() = headers
}

enum class MarkdownTableAlignment { NONE, LEFT, CENTER, RIGHT }

data object MarkdownDivider : MarkdownBlock

data class MarkdownCodeBlock(val language: String, val code: String) : MarkdownBlock

data class MarkdownMathBlock(val latex: String) : MarkdownBlock

sealed interface MarkdownInline

data class MarkdownPlainText(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strikethrough: Boolean = false,
) : MarkdownInline

data class MarkdownInlineCode(val text: String) : MarkdownInline

data class MarkdownInlineMath(val latex: String) : MarkdownInline

data class MarkdownLink(val text: String, val url: String) : MarkdownInline {
    val label: String get() = text
}

private data class Heading(val level: Int, val text: String)
private data class ListItem(val ordered: Boolean, val text: String, val checked: Boolean? = null)
private data class Fence(val marker: Char, val length: Int, val language: String)
private data class ParsedTable(val block: MarkdownTable, val nextIndex: Int)

private val tableDelimiterCellRegex = Regex("^:?-{3,}:?$")
private val taskMarkerRegex = Regex("^\\[([ xX])\\](?:[ \\t]+(.*))?$")

private fun rawParagraph(lines: List<String>, start: Int, endExclusive: Int): MarkdownParagraph =
    MarkdownParagraph(
        listOf(MarkdownPlainText(lines.subList(start, endExclusive).joinToString("\n"))),
    )

private fun startsBlock(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    val trimmed = line.trim()
    return parseFenceOpening(line) != null ||
        trimmed == "$$" ||
        trimmed == "\\[" ||
        isSingleLineMathBlock(trimmed) ||
        isTableStart(lines, index) ||
        parseHeading(line) != null ||
        parseQuote(line) != null ||
        isHorizontalRule(line) ||
        parseListItem(line) != null
}

private fun isSingleLineMathBlock(line: String): Boolean {
    if (line.length < 4) return false
    val close = when {
        line.startsWith("$$") -> "$$"
        line.startsWith("\\[") -> "\\]"
        else -> return false
    }
    if (!line.endsWith(close)) return false
    var candidate = line.indexOf(close, 2)
    while (candidate >= 0 && isEscapedAt(line, candidate)) {
        candidate = line.indexOf(close, candidate + 1)
    }
    return candidate == line.length - 2
}

private fun blockContentStart(line: String): Int? {
    var index = 0
    while (index < line.length && index < 4 && line[index] == ' ') index++
    return index.takeIf { it <= 3 }
}

private fun parseHeading(line: String): Heading? {
    val start = blockContentStart(line) ?: return null
    var end = start
    while (end < line.length && end - start < 6 && line[end] == '#') end++
    val level = end - start
    if (level == 0 || end < line.length && line[end] == '#') return null
    if (end < line.length && line[end] != ' ' && line[end] != '\t') return null

    var contentStart = end
    while (contentStart < line.length &&
        (line[contentStart] == ' ' || line[contentStart] == '\t')
    ) {
        contentStart++
    }
    var trimmedEnd = line.length
    while (trimmedEnd > contentStart && (line[trimmedEnd - 1] == ' ' || line[trimmedEnd - 1] == '\t')) {
        trimmedEnd--
    }
    var contentEnd = trimmedEnd
    if (trimmedEnd > contentStart && line[trimmedEnd - 1] == '#') {
        var hashStart = trimmedEnd
        while (hashStart > contentStart && line[hashStart - 1] == '#') hashStart--
        val prevChar = line[hashStart - 1]
        if (prevChar == ' ' || prevChar == '\t') {
            contentEnd = hashStart
        }
    }
    return Heading(level, line.substring(contentStart, contentEnd).trim())
}

private fun parseQuote(line: String): String? {
    val start = blockContentStart(line) ?: return null
    if (start >= line.length || line[start] != '>') return null
    var contentStart = start + 1
    if (contentStart < line.length &&
        (line[contentStart] == ' ' || line[contentStart] == '\t')
    ) {
        contentStart++
    }
    return line.substring(contentStart)
}

private fun isHorizontalRule(line: String): Boolean {
    val start = blockContentStart(line) ?: return false
    var marker: Char? = null
    var count = 0
    for (index in start until line.length) {
        val c = line[index]
        if (c == ' ' || c == '\t') continue
        if (c != '-' && c != '*' && c != '_') return false
        if (marker == null) {
            marker = c
        } else if (marker != c) {
            return false
        }
        count++
    }
    return count >= 3
}

private fun parseListItem(line: String): ListItem? {
    val start = blockContentStart(line) ?: return null
    if (start >= line.length) return null

    val marker = line[start]
    if (marker == '-' || marker == '+' || marker == '*') {
        val contentStart = listContentStart(line, start + 1) ?: return null
        val rawContent = line.substring(contentStart)
        val taskMatch = taskMarkerRegex.matchEntire(rawContent)
        if (taskMatch != null) {
            val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
            return ListItem(false, taskMatch.groupValues[2], checked)
        }
        return ListItem(false, rawContent)
    }
    if (marker !in '0'..'9') return null

    var numberEnd = start
    while (numberEnd < line.length && line[numberEnd] in '0'..'9') numberEnd++
    if (numberEnd - start > 9) return null
    if (numberEnd >= line.length || line[numberEnd] != '.' && line[numberEnd] != ')') return null
    val contentStart = listContentStart(line, numberEnd + 1) ?: return null
    return ListItem(true, line.substring(contentStart))
}

private fun listContentStart(line: String, afterMarker: Int): Int? {
    if (afterMarker == line.length) return afterMarker
    if (line[afterMarker] != ' ' && line[afterMarker] != '\t') return null
    var index = afterMarker
    while (index < line.length && (line[index] == ' ' || line[index] == '\t')) index++
    return index
}

private fun isTableStart(lines: List<String>, index: Int): Boolean {
    if (index + 1 >= lines.size) return false
    val headerLine = lines[index]
    if (headerLine.isBlank() || lines[index + 1].isBlank()) return false
    if (hasUnescapedPipe(headerLine).not()) return false
    val headerCells = splitTableRow(headerLine)
    val delimiterCells = splitTableRow(lines[index + 1])
    return headerCells.isNotEmpty() &&
        headerCells.size == delimiterCells.size &&
        delimiterCells.all { parseTableAlignment(it) != null }
}

private fun parseTable(lines: List<String>, index: Int): ParsedTable? {
    if (!isTableStart(lines, index)) return null
    val headerCells = splitTableRow(lines[index]).map { it.trim() }
    val alignments = splitTableRow(lines[index + 1]).map {
        parseTableAlignment(it) ?: MarkdownTableAlignment.NONE
    }
    val columnCount = headerCells.size
    val rows = mutableListOf<List<List<MarkdownInline>>>()
    var rowIndex = index + 2
    while (rowIndex < lines.size) {
        val line = lines[rowIndex]
        if (line.isBlank() || startsBlock(lines, rowIndex)) break
        val cells = splitTableRow(line).map { it.trim() }
        val normalizedCells = List(columnCount) { column ->
            cells.getOrNull(column).orEmpty()
        }
        rows += normalizedCells.map { parseMarkdownInline(it) }
        rowIndex++
    }
    return ParsedTable(
        block = MarkdownTable(
            headers = headerCells.map { parseMarkdownInline(it) },
            alignments = alignments,
            rows = rows,
        ),
        nextIndex = rowIndex,
    )
}

private fun parseTableAlignment(cell: String): MarkdownTableAlignment? {
    val value = cell.trim()
    if (!tableDelimiterCellRegex.matches(value)) return null
    val left = value.startsWith(':')
    val right = value.endsWith(':')
    return when {
        left && right -> MarkdownTableAlignment.CENTER
        left -> MarkdownTableAlignment.LEFT
        right -> MarkdownTableAlignment.RIGHT
        else -> MarkdownTableAlignment.NONE
    }
}

private fun hasUnescapedPipe(line: String): Boolean {
    for (index in line.indices) {
        if (line[index] == '|' && !isEscapedAt(line, index)) return true
    }
    return false
}

private fun isEscapedAt(text: String, index: Int): Boolean {
    var slashes = 0
    var cursor = index - 1
    while (cursor >= 0 && text[cursor] == '\\') {
        slashes++
        cursor--
    }
    return slashes % 2 == 1
}

private fun splitTableRow(line: String): List<String> {
    var start = 0
    var end = line.length
    while (start < end && (line[start] == ' ' || line[start] == '\t')) start++
    while (end > start && (line[end - 1] == ' ' || line[end - 1] == '\t')) end--
    if (start < end && line[start] == '|') {
        start++
        while (start < end && (line[start] == ' ' || line[start] == '\t')) start++
    }
    if (end > start && line[end - 1] == '|' && !isEscapedAt(line, end - 1)) {
        end--
        while (end > start && (line[end - 1] == ' ' || line[end - 1] == '\t')) end--
    }

    val cells = mutableListOf<String>()
    val cell = StringBuilder()
    val missing = mutableSetOf<String>()
    var index = start
    while (index < end) {
        val next = MarkdownInlineParser.mathEnd(line, index, missing)
        val currencyLike = line.getOrNull(index) == '$' && line.getOrNull(index + 1) != '$' &&
            line.getOrNull(index + 1)?.isDigit() == true && line.getOrNull(next - 2)?.isDigit() == true
        if (next > index && next <= end && !currencyLike) {
            // Preserve TeX escapes, including \|, inside the complete formula.
            cell.append(line, index, next)
            index = next
            continue
        }
        if (line[index] != '|') {
            cell.append(line[index])
        } else if (isEscapedAt(line, index)) {
            cell.setLength(cell.length - 1)
            cell.append('|')
        } else {
            cells += cell.toString().trim()
            cell.setLength(0)
        }
        index++
    }
    cells += cell.toString().trim()
    return cells
}

private fun parseFenceOpening(line: String): Fence? {
    val start = blockContentStart(line) ?: return null
    if (start >= line.length || line[start] != '`' && line[start] != '~') return null
    val marker = line[start]
    var end = start
    while (end < line.length && line[end] == marker) end++
    if (end - start < 3) return null
    val info = line.substring(end)
    if (marker == '`' && info.contains('`')) return null
    return Fence(marker, end - start, info.trim())
}

private fun isFenceClosing(line: String, fence: Fence): Boolean {
    val start = blockContentStart(line) ?: return false
    if (start >= line.length || line[start] != fence.marker) return false
    var end = start
    while (end < line.length && line[end] == fence.marker) end++
    return end - start >= fence.length && line.substring(end).isBlank()
}

private object MarkdownInlineParser {
    private sealed interface Token
    private data class TextToken(val text: String) : Token
    private data class CodeToken(val text: String) : Token
    private data class MathToken(val latex: String) : Token
    private data class LinkToken(val label: String, val url: String) : Token

    private class StyleToken(
        val marker: Char,
        val length: Int,
        val canOpen: Boolean,
        val canClose: Boolean,
    ) : Token {
        var opened: Int = 0
        var closed: Int = 0
        val openOps = ArrayList<Int>()
        val closeOps = ArrayList<Int>()
    }

    private data class OpenStyle(val token: StyleToken, val capacity: Int)

    fun parse(text: String): List<MarkdownInline> {
        if (text.isEmpty()) return emptyList()
        val backtickPairs = matchBackticks(text)
        val tokens = mutableListOf<Token>()
        val plain = StringBuilder()
        val missingMathClosers = mutableSetOf<String>()
        var index = 0
        var noMoreLinkTargets = false
        var noMoreLinkClosers = false

        fun flushPlain() {
            if (plain.isNotEmpty()) {
                tokens += TextToken(plain.toString())
                plain.setLength(0)
            }
        }

        while (index < text.length) {
            val current = text[index]
            if (current == '`') {
                val runEnd = runEnd(text, index, '`')
                val closing = backtickPairs[index]
                if (closing > index) {
                    flushPlain()
                    val length = runEnd - index
                    tokens += CodeToken(text.substring(index + length, closing))
                    index = closing + length
                } else {
                    plain.append(text, index, runEnd)
                    index = runEnd
                }
                continue
            }

            val mathDelimiter = mathDelimiterAt(text, index)
            if (mathDelimiter != null) {
                val next = mathEnd(text, index, missingMathClosers)
                if (next > index) {
                    flushPlain()
                    tokens += MathToken(text.substring(index + mathDelimiter.length, next - mathDelimiter.length))
                    index = next
                    continue
                }
                plain.append(mathDelimiter)
                index += mathDelimiter.length
                continue
            }

            if (current == '\\') {
                val slashEnd = runEnd(text, index, '\\')
                val slashCount = slashEnd - index
                plain.append("\\".repeat(slashCount / 2))
                if (slashCount % 2 == 1) {
                    val nextCh = text.getOrNull(slashEnd)
                    if (nextCh != null && (nextCh == '$' || nextCh == '`' || nextCh == '*' || nextCh == '_' || nextCh == '~')) {
                        plain.append(nextCh)
                        index = slashEnd + 1
                    } else {
                        plain.append('\\')
                        index = slashEnd
                    }
                } else {
                    index = slashEnd
                }
                continue
            }

            if (current == '[' && !noMoreLinkTargets && !noMoreLinkClosers &&
                !isEscaped(text, index) &&
                !(index > 0 && text[index - 1] == '!' && !isEscaped(text, index - 1))
            ) {
                val link = readLinkAt(text, index)
                when (link.status) {
                    LinkReadStatus.NO_TARGETS -> noMoreLinkTargets = true
                    LinkReadStatus.NO_CLOSERS -> noMoreLinkClosers = true
                    else -> Unit
                }
                when (link.status) {
                    LinkReadStatus.VALID -> {
                        flushPlain()
                        tokens += LinkToken(link.label.orEmpty(), link.url.orEmpty())
                        index = link.endIndex
                    }
                    LinkReadStatus.UNSAFE -> {
                        plain.append(text, index, link.endIndex)
                        index = link.endIndex
                    }
                    else -> {
                        plain.append(current)
                        index++
                    }
                }
                continue
            }

            if (current == '*' || current == '_') {
                val styleEnd = runEnd(text, index, current)
                val previous = if (index == 0) null else text[index - 1]
                val next = if (styleEnd == text.length) null else text[styleEnd]
                var canOpen = next?.isWhitespace() == false
                var canClose = previous?.isWhitespace() == false
                if (current == '_') {
                    if (previous?.isLetterOrDigit() == true && next?.isLetterOrDigit() == true) {
                        canOpen = false
                        canClose = false
                    } else {
                        canOpen = canOpen && previous?.isLetterOrDigit() != true
                        canClose = canClose && next?.isLetterOrDigit() != true
                    }
                }
                if (canOpen || canClose) {
                    flushPlain()
                    tokens += StyleToken(current, styleEnd - index, canOpen, canClose)
                } else {
                    plain.append(text, index, styleEnd)
                }
                index = styleEnd
                continue
            }

            if (current == '~') {
                val styleEnd = runEnd(text, index, current)
                if (styleEnd - index == 2) {
                    val previous = if (index == 0) null else text[index - 1]
                    val next = if (styleEnd == text.length) null else text[styleEnd]
                    val canOpen = next?.isWhitespace() == false
                    val canClose = previous?.isWhitespace() == false
                    if (canOpen || canClose) {
                        flushPlain()
                        tokens += StyleToken(current, 2, canOpen, canClose)
                    } else {
                        plain.append(text, index, styleEnd)
                    }
                } else {
                    plain.append(text, index, styleEnd)
                }
                index = styleEnd
                continue
            }

            plain.append(current)
            index++
        }
        flushPlain()

        pairStyles(tokens)
        return mergePlainText(render(tokens))
    }

    private enum class LinkReadStatus { VALID, UNSAFE, NOT_A_LINK, NO_TARGETS, NO_CLOSERS }

    private class LinkReadResult(
        val status: LinkReadStatus,
        val endIndex: Int,
        val label: String? = null,
        val url: String? = null,
    )

    private fun readLinkAt(text: String, index: Int): LinkReadResult {
        val closeBracket = findLinkCloseBracket(text, index)
        if (closeBracket < 0) {
            return if (text.indexOf("](", index + 1) < 0) {
                LinkReadResult(LinkReadStatus.NO_TARGETS, index + 1)
            } else {
                LinkReadResult(LinkReadStatus.NOT_A_LINK, index + 1)
            }
        }
        if (closeBracket + 1 >= text.length || text[closeBracket + 1] != '(') {
            return LinkReadResult(LinkReadStatus.NOT_A_LINK, index + 1)
        }
        val openParen = closeBracket + 1
        val closeParen = findLinkCloseParen(text, openParen)
        if (closeParen < 0) {
            return if (text.indexOf(')', openParen + 1) < 0) {
                LinkReadResult(LinkReadStatus.NO_CLOSERS, index + 1)
            } else {
                LinkReadResult(LinkReadStatus.NOT_A_LINK, index + 1)
            }
        }

        var url = text.substring(openParen + 1, closeParen).trim()
        if (url.length >= 2 && url.startsWith('<') && url.endsWith('>')) {
            url = url.substring(1, url.length - 1).trim()
        }
        val label = text.substring(index + 1, closeBracket)
        val endIndex = closeParen + 1
        return if (isSafeMarkdownUrl(url) || com.example.dalyoko.ui.files.isSafeWorkspaceMarkdownLink(url)) {
            LinkReadResult(LinkReadStatus.VALID, endIndex, label, url)
        } else {
            LinkReadResult(LinkReadStatus.UNSAFE, endIndex)
        }
    }

    private fun findLinkCloseBracket(text: String, openBracket: Int): Int {
        var depth = 0
        val limit = minOf(text.length, openBracket + 8192)
        var index = openBracket + 1
        while (index < limit) {
            when (text[index]) {
                '\\' -> index++ // Skip an escaped character without treating it as a delimiter.
                '[' -> depth++
                ']' -> {
                    if (depth == 0) return index
                    depth--
                }
            }
            index++
        }
        return -1
    }

    private fun findLinkCloseParen(text: String, openParen: Int): Int {
        var depth = 0
        val limit = minOf(text.length, openParen + 8192)
        var index = openParen + 1
        while (index < limit) {
            when (text[index]) {
                '\\' -> index++
                '(' -> depth++
                ')' -> {
                    if (depth == 0) return index
                    depth--
                }
            }
            index++
        }
        return -1
    }

    private fun matchBackticks(text: String): IntArray {
        val pairs = IntArray(text.length) { -1 }
        val waiting = HashMap<Int, Int>()
        var index = 0
        while (index < text.length) {
            if (text[index] == '\\') {
                val slashEnd = runEnd(text, index, '\\')
                if ((slashEnd - index) % 2 == 1 && slashEnd < text.length && text[slashEnd] == '`') {
                    index = slashEnd + 1
                } else {
                    index = slashEnd
                }
                continue
            }
            if (text[index] != '`') {
                index++
                continue
            }
            val end = runEnd(text, index, '`')
            val length = end - index
            val opening = waiting.remove(length)
            if (opening == null) {
                waiting[length] = index
            } else {
                pairs[opening] = index
            }
            index = end
        }
        return pairs
    }

    fun mathEnd(text: String, index: Int, missing: MutableSet<String>): Int {
        val delimiter = mathDelimiterAt(text, index) ?: return -1
        if (delimiter in missing || isEscapedAt(text, index)) return -1
        val start = index + delimiter.length
        val close = when (delimiter) {
            "\\(" -> "\\)"
            "\\[" -> "\\]"
            else -> delimiter
        }
        val pos = if (delimiter == "$") findSingleDollarClosing(text, start) else findUnescaped(text, close, start)
        if (pos < 0 && delimiter != "$") missing += delimiter
        return if (pos < 0) -1 else pos + close.length
    }

    private fun mathDelimiterAt(text: String, index: Int): String? = when {
        text.startsWith("$$", index) -> "$$"
        text[index] == '$' -> "$"
        text.startsWith("\\(", index) && !isEscaped(text, index) -> "\\("
        text.startsWith("\\[", index) && !isEscaped(text, index) -> "\\["
        else -> null
    }

    private fun findUnescaped(text: String, delimiter: String, start: Int): Int {
        var candidate = text.indexOf(delimiter[0], start)
        while (candidate >= 0) {
            if (text.startsWith(delimiter, candidate) && !isEscaped(text, candidate)) {
                return candidate
            }
            candidate = text.indexOf(delimiter[0], candidate + 1)
        }
        return -1
    }

    /** Pandoc-style inline dollar math closing rule: content non-space, closer not followed by digit or adjacent to another `$`. */
    private fun findSingleDollarClosing(text: String, contentStart: Int): Int {
        if (contentStart >= text.length) return -1
        if (text[contentStart].isWhitespace() || text[contentStart] == '$') return -1
        var candidate = text.indexOf('$', contentStart)
        while (candidate >= 0) {
            if (!isEscaped(text, candidate) && candidate > contentStart) {
                val prev = text[candidate - 1]
                val next = if (candidate + 1 < text.length) text[candidate + 1] else null
                if (!prev.isWhitespace() && prev != '$' && next != '$' && !(next != null && next.isDigit())) {
                    return candidate
                }
                return -1
            }
            candidate = text.indexOf('$', candidate + 1)
        }
        return -1
    }

    private fun isEscaped(text: String, index: Int): Boolean = isEscapedAt(text, index)

    private fun runEnd(text: String, start: Int, marker: Char): Int {
        var end = start + 1
        while (end < text.length && text[end] == marker) end++
        return end
    }

    private fun pairStyles(tokens: List<Token>) {
        val openStyles = ArrayList<OpenStyle>()
        for (token in tokens) {
            if (token !is StyleToken) continue
            var closingLeft = if (token.canClose) token.length else 0
            var idx = openStyles.lastIndex
            while (closingLeft > 0 && idx >= 0) {
                val opening = openStyles[idx]
                val available = opening.capacity - opening.token.opened
                if (opening.token.marker == token.marker && available > 0) {
                    val used = minOf(closingLeft, available)
                    opening.token.opened += used
                    opening.token.openOps += used
                    token.closed += used
                    token.closeOps += used
                    closingLeft -= used
                    if (opening.token.opened >= opening.capacity) {
                        openStyles.subList(idx, openStyles.size).clear()
                    } else if (idx + 1 < openStyles.size) {
                        openStyles.subList(idx + 1, openStyles.size).clear()
                    }
                }
                idx--
            }

            val openingCapacity = token.length - token.closed
            if (token.canOpen && openingCapacity > 0) {
                openStyles += OpenStyle(token, openingCapacity)
            }
        }
    }

    private fun render(tokens: List<Token>): List<MarkdownInline> {
        val result = mutableListOf<MarkdownInline>()
        var boldDepth = 0
        var italicDepth = 0
        var strikeDepth = 0

        fun changeEmphasisStyle(used: Int, delta: Int) {
            if (used >= 2) boldDepth += delta
            if (used % 2 == 1) italicDepth += delta
        }

        for (token in tokens) {
            when (token) {
                is TextToken -> result += MarkdownPlainText(
                    token.text,
                    bold = boldDepth > 0,
                    italic = italicDepth > 0,
                    strikethrough = strikeDepth > 0,
                )
                is CodeToken -> result += MarkdownInlineCode(token.text)
                is MathToken -> result += MarkdownInlineMath(token.latex)
                is LinkToken -> result += MarkdownLink(token.label, token.url)
                is StyleToken -> {
                    if (token.marker == '~') {
                        if (token.closed > 0) strikeDepth--
                        val unmatched = token.length - token.opened - token.closed
                        if (unmatched > 0) {
                            result += MarkdownPlainText(
                                token.marker.toString().repeat(unmatched),
                                bold = boldDepth > 0,
                                italic = italicDepth > 0,
                                strikethrough = strikeDepth > 0,
                            )
                        }
                        if (token.opened > 0) strikeDepth++
                    } else {
                        for (w in token.closeOps) changeEmphasisStyle(w, -1)
                        val unmatched = token.length - token.opened - token.closed
                        if (unmatched > 0) {
                            result += MarkdownPlainText(
                                token.marker.toString().repeat(unmatched),
                                bold = boldDepth > 0,
                                italic = italicDepth > 0,
                                strikethrough = strikeDepth > 0,
                            )
                        }
                        for (w in token.openOps) changeEmphasisStyle(w, 1)
                    }
                }
            }
        }
        return result
    }

    private fun mergePlainText(inlines: List<MarkdownInline>): List<MarkdownInline> {
        val result = mutableListOf<MarkdownInline>()
        var text: StringBuilder? = null
        var bold = false
        var italic = false
        var strikethrough = false

        fun flushText() {
            val pending = text ?: return
            result += MarkdownPlainText(pending.toString(), bold, italic, strikethrough)
            text = null
        }

        for (inline in inlines) {
            if (inline is MarkdownPlainText) {
                val pending = text
                if (pending != null && bold == inline.bold && italic == inline.italic &&
                    strikethrough == inline.strikethrough
                ) {
                    pending.append(inline.text)
                } else {
                    flushText()
                    text = StringBuilder(inline.text)
                    bold = inline.bold
                    italic = inline.italic
                    strikethrough = inline.strikethrough
                }
            } else {
                flushText()
                result += inline
            }
        }
        flushText()
        return result
    }
}
