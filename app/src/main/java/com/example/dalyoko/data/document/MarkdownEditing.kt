package com.example.dalyoko.data.document

data class TextEdit(val text: String, val selectionStart: Int, val selectionEnd: Int)

private fun clampRange(length: Int, start: Int, end: Int): Pair<Int, Int> {
    val s = minOf(maxOf(start, 0), length)
    val e = minOf(maxOf(end, 0), length)
    return minOf(s, e) to maxOf(s, e)
}

fun wrapSelection(
    text: String,
    start: Int,
    end: Int,
    before: String,
    after: String,
    placeholder: String = "文字",
): TextEdit {
    val (s, e) = clampRange(text.length, start, end)
    val inner = text.substring(s, e).ifEmpty { placeholder }
    val replacement = before + inner + after
    val newText = text.substring(0, s) + replacement + text.substring(e)
    val selStart = s + before.length
    return TextEdit(newText, selStart, selStart + inner.length)
}

fun toggleLinePrefix(text: String, start: Int, end: Int, prefix: String, ordered: Boolean = false): TextEdit {
    val (s, e) = clampRange(text.length, start, end)
    val lineStart = if (s == 0) 0 else text.lastIndexOf('\n', s - 1) + 1
    val effEnd = if (e > s && text[e - 1] == '\n') e - 1 else e
    val rawEnd = if (effEnd < text.length) text.indexOf('\n', effEnd) else -1
    val lineEnd = if (rawEnd < 0) text.length else rawEnd
    val block = text.substring(lineStart, lineEnd)
    val lines = block.split('\n')

    val numberedRegex = Regex("^\\d+\\. ")
    val headingTargetRegex = Regex("^#{1,6} $")
    val existingHeadingRegex = Regex("^#{1,6}[ \\t]+")
    val newLines = if (ordered) {
        if (lines.all { numberedRegex.containsMatchIn(it) }) {
            lines.map { it.replaceFirst(numberedRegex, "") }
        } else {
            lines.mapIndexed { i, line -> "${i + 1}. " + line.replaceFirst(numberedRegex, "").removePrefix("- ") }
        }
    } else if (headingTargetRegex.matches(prefix)) {
        if (lines.all { it.startsWith(prefix) }) {
            lines.map { it.removePrefix(prefix) }
        } else {
            lines.map { line ->
                if (existingHeadingRegex.containsMatchIn(line)) line.replaceFirst(existingHeadingRegex, prefix) else prefix + line
            }
        }
    } else {
        if (lines.all { it.startsWith(prefix) }) lines.map { it.removePrefix(prefix) } else lines.map { prefix + it }
    }
    val newBlock = newLines.joinToString("\n")
    val newText = text.substring(0, lineStart) + newBlock + text.substring(lineEnd)
    return TextEdit(newText, lineStart, lineStart + newBlock.length)
}

fun insertMarkdownBlock(text: String, start: Int, end: Int, block: String): TextEdit {
    val (s, e) = clampRange(text.length, start, end)
    val leading = when {
        s == 0 -> ""
        text.take(s).endsWith("\n\n") -> ""
        text[s - 1] == '\n' -> "\n"
        else -> "\n\n"
    }
    val rest = text.substring(e)
    val trailing = when {
        rest.isEmpty() -> "\n"
        rest.startsWith("\n\n") -> ""
        rest.startsWith("\n") -> "\n"
        else -> "\n\n"
    }
    val inserted = leading + block
    val newText = text.substring(0, s) + inserted + trailing + rest
    return TextEdit(newText, s + inserted.length, s + inserted.length)
}

data class TextStats(val chars: Int, val nonWhitespaceChars: Int, val lines: Int)

fun markdownStats(text: String): TextStats = TextStats(
    chars = text.length,
    nonWhitespaceChars = text.count { !it.isWhitespace() },
    lines = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1,
)

fun findNextOccurrence(text: String, query: String, fromIndex: Int, ignoreCase: Boolean = true): Pair<Int, Int>? {
    if (query.isEmpty()) return null
    val startAt = minOf(maxOf(fromIndex, 0), text.length)
    val forward = text.indexOf(query, startAt, ignoreCase)
    val idx = if (forward >= 0) forward else text.indexOf(query, 0, ignoreCase).takeIf { it >= 0 && it < startAt } ?: -1
    return if (idx >= 0) idx to (idx + query.length) else null
}

fun replaceAllOccurrences(text: String, query: String, replacement: String, ignoreCase: Boolean = true): Pair<String, Int> {
    if (query.isEmpty()) return text to 0
    val sb = StringBuilder()
    var cursor = 0
    var count = 0
    while (cursor <= text.length) {
        val idx = text.indexOf(query, cursor, ignoreCase)
        if (idx < 0) break
        sb.append(text, cursor, idx).append(replacement)
        cursor = idx + query.length
        count++
    }
    sb.append(text, cursor, text.length)
    return sb.toString() to count
}
