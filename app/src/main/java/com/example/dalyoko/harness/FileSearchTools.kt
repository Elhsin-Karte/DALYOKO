package com.example.dalyoko.harness

import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.util.regex.PatternSyntaxException
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Bounded, sandbox-safe glob matcher supporting **, *, ? without regex injection. */
internal object WorkspaceGlob {
    fun toRegex(glob: String): Regex {
        val norm = glob.replace('\\', '/')
        require(norm.isNotBlank()) { "glob 模式不能为空" }
        require(norm.length <= 200) { "glob 模式过长（上限 200 字符）" }
        require(!norm.startsWith("/") && !norm.contains(':')) { "glob 必须是工作区内相对模式：$glob" }
        require(norm.split('/').none { it == ".." }) { "glob 不能包含 ..：$glob" }
        val sb = StringBuilder()
        var i = 0
        while (i < norm.length) {
            when (val ch = norm[i]) {
                '*' -> {
                    if (i + 1 < norm.length && norm[i + 1] == '*') {
                        if (i + 2 < norm.length && norm[i + 2] == '/') {
                            sb.append("(?:.*/)?")
                            i += 3
                        } else {
                            sb.append(".*")
                            i += 2
                        }
                    } else {
                        sb.append("[^/]*")
                        i++
                    }
                }
                '?' -> {
                    sb.append("[^/]")
                    i++
                }
                else -> {
                    if (ch in "\\.^$|()[]{}+") sb.append('\\')
                    sb.append(ch)
                    i++
                }
            }
        }
        return Regex(sb.toString())
    }

    fun matches(glob: String, relativePath: String, fileName: String): Boolean {
        val re = toRegex(glob)
        val normGlob = glob.replace('\\', '/')
        return if (normGlob.contains('/')) re.matches(relativePath) else (re.matches(relativePath) || re.matches(fileName))
    }
}

internal fun ToolArguments_intOrNull(args: JsonObject, key: String, min: Int, max: Int): Int? {
    val el = args[key] ?: return null
    if (el is JsonNull) return null
    val prim = el as? JsonPrimitive ?: throw IllegalArgumentException("$key 必须是整数")
    if (prim.isString) throw IllegalArgumentException("$key 必须是整数（不接受字符串或布尔值）")
    val dec = try {
        BigDecimal(prim.content)
    } catch (_: NumberFormatException) {
        throw IllegalArgumentException("$key 必须是合法整数（收到 ${prim.content}）")
    }
    val value = try {
        dec.intValueExact()
    } catch (_: ArithmeticException) {
        throw IllegalArgumentException("$key 必须是 $min..$max 范围内的精确整数（收到 ${prim.content}）")
    }
    if (value < min || value > max) throw IllegalArgumentException("$key 必须在 $min..$max 之间（收到 $value）")
    return value
}

internal fun ToolArguments_int(args: JsonObject, key: String, default: Int, min: Int, max: Int): Int {
    return ToolArguments_intOrNull(args, key, min, max) ?: default
}

class FileGlobTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Find workspace files matching a glob pattern (supports **, *, ?). Read-only, paginated with offset/limit. Patterns without '/' also match file names at any depth.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "pattern": {"type": "string", "description": "Relative glob such as **/*.kt or docs/*.md"},
                "path": {"type": "string", "description": "Base directory relative to workspace root (default '.')"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 50},
                "offset": {"type": "integer", "minimum": 0, "default": 0}
              },
              "required": ["pattern"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val pattern = args.string("pattern")?.trim().orEmpty().replace('\\', '/')
        val regex = WorkspaceGlob.toRegex(pattern)
        val hasSlash = pattern.contains('/')
        val baseDir = args.string("path")?.trim().orEmpty().ifBlank { "." }
        val limit = ToolArguments_int(args, "limit", 50, 1, 100)
        val offset = ToolArguments_int(args, "offset", 0, 0, 50_000)
        val ws = workspaceProvider()
        val all = ws.listFilesRecursive(baseDir, maxFiles = MAX_GLOB_SCAN_FILES)
        val baseRel = ws.canonicalRelativePath(baseDir)
        val basePrefix = if (baseRel == ".") "" else "$baseRel/"
        val matched = all.filter { entry ->
            val relToBase = if (basePrefix.isEmpty()) entry.relativePath else entry.relativePath.removePrefix(basePrefix)
            if (hasSlash) regex.matches(relToBase) else (regex.matches(relToBase) || regex.matches(entry.name))
        }
        val total = matched.size
        val page = matched.drop(offset).take(limit)
        val next = offset + page.size
        val hasMore = next < total
        return buildJsonObject {
            put("files", buildJsonArray { page.forEach { add(JsonPrimitive(it.relativePath)) } })
            put("total", total)
            put("offset", offset)
            put("limit", limit)
            put("scannedFiles", all.size)
            put("nextOffset", if (hasMore) JsonPrimitive(next) else JsonNull)
            put("truncated", hasMore)
        }.toString()
    }

    companion object {
        const val TOOL_NAME = "files_glob"
        const val MAX_GLOB_SCAN_FILES = 10_000
    }
}

class FileGrepTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Search literal text or regex inside workspace UTF-8 text files. Read-only, skips binary files, supports pagination by match offset and a strict output byte budget.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "query": {"type": "string", "description": "Literal string (default) or regex when regex=true"},
                "path": {"type": "string", "description": "File or directory relative to workspace root (default '.')"},
                "glob": {"type": "string", "description": "Optional file glob filter like **/*.md or *.kt"},
                "regex": {"type": "boolean", "default": false},
                "caseSensitive": {"type": "boolean", "default": true},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 30},
                "offset": {"type": "integer", "minimum": 0, "default": 0},
                "maxBytes": {"type": "integer", "minimum": 512, "maximum": 32768, "default": 12288}
              },
              "required": ["query"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val query = args.string("query").orEmpty()
        require(query.isNotEmpty() && query.length <= 200) { "query 长度必须为 1..200 字符" }
        val isRegex = (args["regex"] as? JsonPrimitive)?.booleanOrNull ?: false
        val caseSensitive = (args["caseSensitive"] as? JsonPrimitive)?.booleanOrNull ?: true
        val basePath = args.string("path")?.trim().orEmpty().ifBlank { "." }
        val globFilter = args.string("glob")?.trim()?.replace('\\', '/')?.takeUnless { it.isBlank() }
        // Compile glob regex ONCE per search instead of recompiling inside WorkspaceGlob.matches for every scanned file.
        val globRegex: Regex? = if (globFilter != null) WorkspaceGlob.toRegex(globFilter) else null
        val globHasSlash = globFilter?.contains('/') == true
        val limit = ToolArguments_int(args, "limit", 30, 1, 100)
        val offset = ToolArguments_int(args, "offset", 0, 0, 50_000)
        val maxBytes = ToolArguments_int(args, "maxBytes", DEFAULT_MAX_BYTES, MIN_BYTES, MAX_BYTES_CAP)
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        if (isRegex && hasHighBacktrackPattern(query)) {
            throw IllegalArgumentException("正则表达式包含高回溯风险的嵌套量词或通配符重复组合，已拒绝执行以防检索线程卡死（请简化为更具体的正则或使用普通文本搜索）")
        }
        val regex = try {
            if (isRegex) Regex(query, options) else Regex(query, options + RegexOption.LITERAL)
        } catch (e: PatternSyntaxException) {
            throw IllegalArgumentException("正则表达式无效：${e.description ?: e.message}")
        }

        val ws = workspaceProvider()
        val resolved = ws.resolve(basePath)
        if (!resolved.exists()) throw IOException("路径不存在：$basePath")
        val baseRel = ws.canonicalRelativePath(basePath)
        val basePrefix = if (baseRel == ".") "" else "$baseRel/"
        val targetRels: List<String> = if (resolved.isFile) {
            listOf(ws.relativePath(resolved))
        } else {
            ws.listFilesRecursive(basePath, maxFiles = MAX_GREP_SCAN_FILES)
                .map { it.relativePath }
                .filter { rel ->
                    if (globRegex == null) true
                    else if (globHasSlash) {
                        val relToBase = if (basePrefix.isEmpty()) rel else rel.removePrefix(basePrefix)
                        globRegex.matches(relToBase)
                    } else (globRegex.matches(rel) || globRegex.matches(rel.substringAfterLast('/')))
                }
        }

        val items = ArrayList<JsonObject>()
        var skippedFiles = 0
        var matchCounter = 0
        var nextOffset: Int? = null
        var truncated = false
        val budgetSkippedUpperBound = targetRels.size

        fun matchObj(rel: String, lineNo: Int, column: Int, snippet: String): JsonObject = buildJsonObject {
            put("path", rel)
            put("line", lineNo)
            put("column", column)
            put("text", snippet)
        }

        fun renderGrep(list: List<JsonObject>, skipped: Int, nextOff: Int?, trunc: Boolean): String = buildJsonObject {
            put("matches", buildJsonArray { list.forEach { add(it) } })
            put("returned", list.size)
            put("skippedFiles", skipped)
            put("nextOffset", nextOff?.let { JsonPrimitive(it) } ?: JsonNull)
            put("truncated", trunc)
        }.toString()

        fun fitsBudget(candidate: List<JsonObject>): Boolean {
            val completeBytes = renderGrep(candidate, budgetSkippedUpperBound, null, false).toByteArray(Charsets.UTF_8).size
            if (completeBytes > maxBytes) return false
            val truncatedBytes = renderGrep(candidate, budgetSkippedUpperBound, Int.MAX_VALUE, true).toByteArray(Charsets.UTF_8).size
            return truncatedBytes <= maxBytes
        }

        scan@ for (rel in targetRels.sorted()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val bytes = runCatching { ws.readBytesIfExists(rel, MAX_GREP_FILE_BYTES.toLong()) }.getOrNull()
            if (bytes == null || bytes.isEmpty() || !com.example.dalyoko.harness.trial.TrialFormatChecks.isUtf8Text(bytes)) {
                skippedFiles++
                continue
            }
            val lines = String(bytes, Charsets.UTF_8).lineSequence()
            var lineNo = 0
            for (line in lines) {
                lineNo++
                if ((lineNo and 31) == 0) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val m = regex.find(line) ?: continue
                val matchStart = m.range.first
                val matchEnd = m.range.last + 1
                val currentIdx = matchCounter++
                if (currentIdx < offset) continue
                if (items.size >= limit) {
                    nextOffset = currentIdx
                    truncated = true
                    break@scan
                }
                val snippet = centeredSnippet(line, matchStart, matchEnd, MAX_SNIPPET_CHARS)
                val entry = matchObj(rel, lineNo, matchStart + 1, snippet)
                if (fitsBudget(items + entry)) {
                    items.add(entry)
                    continue
                }
                if (items.isNotEmpty()) {
                    nextOffset = currentIdx
                    truncated = true
                    break@scan
                }
                var bestEntry: JsonObject? = null
                val maxCap = minOf(MAX_SNIPPET_CHARS, line.length)
                for (cap in maxCap downTo 0) {
                    val cand = matchObj(rel, lineNo, matchStart + 1, centeredSnippet(line, matchStart, matchEnd, cap))
                    if (fitsBudget(listOf(cand))) {
                        bestEntry = cand
                        break
                    }
                }
                if (bestEntry != null) {
                    items.add(bestEntry)
                    continue
                }
                val minEntry = matchObj(rel, lineNo, matchStart + 1, "")
                val minBytes = renderGrep(listOf(minEntry), budgetSkippedUpperBound, Int.MAX_VALUE, true)
                    .toByteArray(Charsets.UTF_8).size
                return buildJsonObject {
                    put("matches", buildJsonArray {})
                    put("returned", 0)
                    put("skippedFiles", skippedFiles)
                    put("nextOffset", JsonPrimitive(currentIdx))
                    put("truncated", true)
                    put("error", "OUTPUT_BUDGET_TOO_SMALL")
                    put("minimumRequiredBytes", minBytes)
                }.toString()
            }
        }

        return renderGrep(items, skippedFiles, if (truncated) nextOffset else null, truncated)
    }

    /** Code-point-safe snippet of at most about [maxChars] chars; ellipses never replace body characters or split surrogate pairs. */
    private fun centeredSnippet(line: String, matchStart: Int, matchEnd: Int, maxChars: Int): String {
        val n = line.length
        if (n == 0 || maxChars <= 0) return ""
        val ms = matchStart.coerceIn(0, n)
        val me = matchEnd.coerceIn(ms, n)
        val mLen = me - ms
        val cap = minOf(maxChars, n)

        fun leftBound(idx: Int): Int {
            var s = idx.coerceIn(0, n)
            if (s > 0 && s < n && line[s].isLowSurrogate() && line[s - 1].isHighSurrogate()) s--
            return s
        }

        fun rightBound(idx: Int): Int {
            var e = idx.coerceIn(0, n)
            if (e > 0 && e < n && line[e].isLowSurrogate() && line[e - 1].isHighSurrogate()) e++
            return e
        }

        val s: Int
        val e: Int
        if (cap >= mLen) {
            val extra = cap - mLen
            var start = (ms - extra / 3).coerceIn(0, (n - cap).coerceAtLeast(0))
            if (start > ms) start = ms
            if (start + cap < me) start = (me - cap).coerceAtLeast(0)
            s = leftBound(start)
            var end = minOf(n, s + cap)
            if (end < me) end = me
            e = rightBound(end)
        } else {
            val window = cap.coerceAtLeast(2)
            val start = (ms - window / 3).coerceIn(0, (n - window).coerceAtLeast(0))
            s = leftBound(start)
            e = rightBound(minOf(n, s + window))
        }
        val prefix = if (s > 0) "…" else ""
        val suffix = if (e < n) "…" else ""
        return prefix + line.substring(s, e) + suffix
    }

    companion object {
        const val TOOL_NAME = "files_grep"
        const val DEFAULT_MAX_BYTES = 12_288
        const val MIN_BYTES = 512
        const val MAX_BYTES_CAP = 32_768
        private const val MAX_GREP_SCAN_FILES = 5_000
        private const val MAX_GREP_FILE_BYTES = 256 * 1024
        private const val MAX_SNIPPET_CHARS = 120
    }
}

class FileReadRangeTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Read specific lines of a workspace UTF-8 text file with startLine (1-based), optional endLine, limit, nextColumn cursor and maxBytes caps. Returns lines with numbers plus nextStartLine, eof and (for long lines) lineTruncated/resumeLine/resumeColumn without losing characters.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "File path relative to workspace root"},
                "startLine": {"type": "integer", "minimum": 1, "default": 1},
                "nextColumn": {"type": "integer", "minimum": 1, "default": 1, "description": "Optional 1-based UTF-16 column to resume startLine from (used with lineTruncated/resumeLine/resumeColumn for long lines)"},
                "endLine": {"type": "integer", "minimum": 1, "description": "Optional inclusive last line"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 300, "default": 100},
                "maxBytes": {"type": "integer", "minimum": 128, "maximum": 32768, "default": 12288}
              },
              "required": ["path"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    private data class RangeCursor(
        val eof: Boolean,
        val nextStartLine: Int?,
        val nextColumn: Int?,
        val lineTruncated: Boolean,
        val resumeLine: Int?,
        val resumeColumn: Int?,
        val reportedEndLine: Int,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val rawPath = args.string("path")?.trim().orEmpty()
        if (rawPath.isBlank()) throw IllegalArgumentException("files_read_range requires a path")
        val startLine = ToolArguments_int(args, "startLine", 1, 1, 10_000_000)
        val endLine = ToolArguments_intOrNull(args, "endLine", 1, 10_000_000)?.also {
            if (it < startLine) throw IllegalArgumentException("endLine 不能小于 startLine")
        }
        val reqCol = ToolArguments_intOrNull(args, "nextColumn", 1, 10_000_000) ?: 1
        val limit = ToolArguments_int(args, "limit", 100, 1, 300)
        val maxBytes = ToolArguments_int(args, "maxBytes", 12_288, 128, 32_768)

        val ws = workspaceProvider()
        val probe = ws.readText(rawPath, 4096)
        if (probe.binary) throw IllegalArgumentException("二进制文件不支持 files_read_range：$rawPath")
        val file: File = ws.resolve(rawPath)
        if (!file.isFile) throw IOException("目标不是普通文件：$rawPath")
        if (file.length() > MAX_SOURCE_FILE_BYTES) throw IllegalArgumentException("文件超过 8 MiB 范围读取上限：$rawPath")
        val canonicalRel = ws.relativePath(file)

        fun renderRange(items: List<String>, cursor: RangeCursor): String = buildJsonObject {
            put("path", canonicalRel)
            put("startLine", startLine)
            put("endLine", cursor.reportedEndLine)
            put("lines", buildJsonArray { items.forEach { add(JsonPrimitive(it)) } })
            put("eof", cursor.eof)
            put("nextStartLine", cursor.nextStartLine?.let { JsonPrimitive(it) } ?: JsonNull)
            if (cursor.nextColumn != null && cursor.nextColumn > 1) put("nextColumn", cursor.nextColumn)
            if (cursor.lineTruncated) {
                put("lineTruncated", true)
                cursor.resumeLine?.let { put("resumeLine", it) }
                cursor.resumeColumn?.let { put("resumeColumn", it) }
            }
            put("maxBytes", maxBytes)
        }.toString()

        fun fullCursor(lineNum: Int, fileHasMore: Boolean) = RangeCursor(
            eof = !fileHasMore,
            nextStartLine = if (fileHasMore) lineNum + 1 else null,
            nextColumn = null,
            lineTruncated = false,
            resumeLine = null,
            resumeColumn = null,
            reportedEndLine = lineNum,
        )

        fun partialCursor(lineNum: Int, endOffset: Int, fileHasMore: Boolean) = RangeCursor(
            eof = false,
            nextStartLine = if (fileHasMore) lineNum + 1 else lineNum,
            nextColumn = if (fileHasMore) null else endOffset + 1,
            lineTruncated = true,
            resumeLine = lineNum,
            resumeColumn = endOffset + 1,
            reportedEndLine = lineNum,
        )

        fun bytesOf(s: String) = s.toByteArray(Charsets.UTF_8).size

        val items = ArrayList<String>()
        var lineNo = 0
        var currentOutput: String? = null

        file.inputStream().bufferedReader(Charsets.UTF_8).use { br ->
            var hasPeek = false
            var peekVal: String? = null
            fun takeLine(): String? {
                if (!hasPeek) return br.readLine()
                val v = peekVal
                hasPeek = false
                peekVal = null
                return v
            }
            fun peekLine(): String? {
                if (!hasPeek) {
                    peekVal = br.readLine()
                    hasPeek = true
                }
                return peekVal
            }

            loop@ while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (items.size >= limit) break
                if (endLine != null && lineNo >= endLine && lineNo >= startLine) break
                val rawLine = takeLine() ?: break
                lineNo++
                if (lineNo < startLine) continue

                val startOffset = if (lineNo == startLine && reqCol > 1) {
                    val idx = (reqCol - 1).coerceIn(0, rawLine.length)
                    if (idx > 0 && idx < rawLine.length && rawLine[idx].isLowSurrogate() && rawLine[idx - 1].isHighSurrogate()) {
                        idx + 1
                    } else {
                        idx
                    }
                } else {
                    0
                }

                val fileHasMore = peekLine() != null
                val slice = rawLine.substring(startOffset)
                val fullItems = items + ("$lineNo: $slice")
                val fullRendered = renderRange(fullItems, fullCursor(lineNo, fileHasMore))
                if (bytesOf(fullRendered) <= maxBytes) {
                    items.add("$lineNo: $slice")
                    currentOutput = fullRendered
                    continue
                }

                if (items.isNotEmpty()) {
                    break@loop
                }

                val totalCp = rawLine.codePointCount(startOffset, rawLine.length)
                var lo = 1
                var hi = totalCp
                var bestEnd = -1
                var bestRendered: String? = null
                var minRequiredBytes = Int.MAX_VALUE
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val endOffset = rawLine.offsetByCodePoints(startOffset, mid)
                    val partRendered = renderRange(
                        listOf("$lineNo: " + rawLine.substring(startOffset, endOffset)),
                        partialCursor(lineNo, endOffset, fileHasMore),
                    )
                    val partBytes = bytesOf(partRendered)
                    if (partBytes <= maxBytes) {
                        bestEnd = endOffset
                        bestRendered = partRendered
                        lo = mid + 1
                    } else {
                        if (mid == 1) minRequiredBytes = partBytes
                        hi = mid - 1
                    }
                }
                if (bestEnd <= startOffset || bestRendered == null) {
                    return buildJsonObject {
                        put("error", "OUTPUT_BUDGET_TOO_SMALL")
                        put("minimumRequiredBytes", if (minRequiredBytes != Int.MAX_VALUE) minRequiredBytes else maxBytes + 1)
                        put("path", canonicalRel)
                        put("startLine", startLine)
                        put("endLine", startLine - 1)
                        put("lines", buildJsonArray {})
                        put("eof", false)
                        put("nextStartLine", startLine)
                        if (reqCol > 1) put("nextColumn", reqCol)
                        put("maxBytes", maxBytes)
                    }.toString()
                }
                currentOutput = bestRendered
                break@loop
            }
        }

        return currentOutput ?: renderRange(
            emptyList(),
            RangeCursor(
                eof = true,
                nextStartLine = null,
                nextColumn = null,
                lineTruncated = false,
                resumeLine = null,
                resumeColumn = null,
                reportedEndLine = startLine - 1,
            ),
        )
    }

    companion object {
        const val TOOL_NAME = "files_read_range"
        const val MAX_SOURCE_FILE_BYTES = 8L * 1024 * 1024
    }
}


internal fun hasHighBacktrackPattern(query: String): Boolean {
    val stack = ArrayList<Int>()
    val classFirst = ArrayList<Int>()
    var i = 0
    while (i < query.length) {
        val ch = query[i]
        if (ch == '\\') {
            if (classFirst.isNotEmpty()) classFirst[classFirst.size - 1] = 2
            i += 2
            continue
        }
        if (classFirst.isNotEmpty()) {
            val topIdx = classFirst.size - 1
            val st = classFirst[topIdx]
            when {
                ch == '[' -> classFirst.add(0)
                ch == ']' -> {
                    if (st >= 2) classFirst.removeAt(topIdx) else classFirst[topIdx] = 2
                }
                ch == '^' && st == 0 -> classFirst[topIdx] = 1
                else -> classFirst[topIdx] = 2
            }
            i++
            continue
        }
        when (ch) {
            '[' -> classFirst.add(0)
            '(' -> stack.add(i)
            ')' -> if (stack.isNotEmpty()) {
                val start = stack.removeAt(stack.size - 1)
                val inner = query.substring(start + 1, i).removePrefix("?:")
                val (isQuantified, minRep) = readGroupOuterQuantifier(query, i + 1)
                if (isQuantified) {
                    val (innerHasQuantifier, hasWildcard) = scanGroupInnerFlags(inner)
                    if (innerHasQuantifier) return true
                    if (minRep >= 6 && hasWildcard) return true
                    if (hasAmbiguousTopLevelAlternation(inner)) return true
                }
            }
        }
        i++
    }
    return false
}

private val PRINTABLE_ASCII_CHARS: Set<Char> by lazy { (32..126).map { it.toChar() }.toSet() }
private val DIGIT_CHARS: Set<Char> by lazy { ('0'..'9').toSet() }
private val WORD_CHARS: Set<Char> by lazy { (('0'..'9') + ('a'..'z') + ('A'..'Z') + '_').toSet() }
private val SPACE_CHARS: Set<Char> = setOf(' ', '\t', '\n', '\r')

private fun escapeCharSet(e: Char): Set<Char> = when (e) {
    'd' -> DIGIT_CHARS
    'w' -> WORD_CHARS
    's' -> SPACE_CHARS
    else -> setOf(e)
}

private fun scanGroupInnerFlags(inner: String): Pair<Boolean, Boolean> {
    var hasQuant = false
    var hasWild = false
    val cls = ArrayList<Int>()
    var i = 0
    while (i < inner.length) {
        val ch = inner[i]
        if (ch == '\\') {
            i += 2
            continue
        }
        if (cls.isNotEmpty()) {
            val t = cls.size - 1
            val st = cls[t]
            when {
                ch == '[' -> cls.add(0)
                ch == ']' -> {
                    if (st >= 2) cls.removeAt(t) else cls[t] = 2
                }
                ch == '^' && st == 0 -> cls[t] = 1
                else -> cls[t] = 2
            }
            i++
            continue
        }
        if (ch == '[') {
            cls.add(0)
            i++
            continue
        }
        when (ch) {
            '+' , '*' -> hasQuant = true
            '{' -> if (i + 1 < inner.length && inner[i + 1].isDigit()) hasQuant = true
            '.' -> {
                val next = inner.getOrNull(i + 1)
                if (next == '*' || next == '+') hasWild = true
            }
        }
        i++
    }
    return hasQuant to hasWild
}

private fun parseClassElement(s: String, idx: Int): Pair<Set<Char>, Int>? {
    if (idx >= s.length) return null
    val ch = s[idx]
    if (ch == '\\') {
        if (idx + 1 >= s.length) return null
        return escapeCharSet(s[idx + 1]) to (idx + 2)
    }
    return setOf(ch) to (idx + 1)
}

private fun parseSimplePositiveClass(s: String, openIdx: Int): Pair<Set<Char>, Int>? {
    var i = openIdx + 1
    if (i < s.length && s[i] == '^') return null
    var first = true
    val chars = LinkedHashSet<Char>()
    while (i < s.length) {
        val ch = s[i]
        if (ch == ']' && !first) return chars to (i + 1)
        if (ch == '[') return null
        val (elemSet, nextI) = parseClassElement(s, i) ?: return null
        if (elemSet.size == 1 && nextI < s.length && s[nextI] == '-' && nextI + 1 < s.length && s[nextI + 1] != ']') {
            val (endSet, afterEnd) = parseClassElement(s, nextI + 1) ?: return null
            if (endSet.size != 1) return null
            val a = elemSet.first().code
            val b = endSet.first().code
            if (a > 0xFFFF || b > 0xFFFF) return null
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            if (hi - lo > 128) return null
            for (c in lo..hi) chars.add(c.toChar())
            i = afterEnd
        } else {
            chars.addAll(elemSet)
            i = nextI
        }
        if (chars.size > 128) return null
        first = false
    }
    return null
}

private fun branchCharPositions(branch: String): List<Set<Char>>? {
    val out = ArrayList<Set<Char>>()
    var i = 0
    while (i < branch.length) {
        val ch = branch[i]
        when (ch) {
            '(', ')', '*', '+', '?', '{', '}', '|' -> return null
            '\\' -> {
                val (set, nextI) = parseClassElement(branch, i) ?: return null
                out.add(set)
                i = nextI
            }
            '[' -> {
                val (set, nextI) = parseSimplePositiveClass(branch, i) ?: return null
                out.add(set)
                i = nextI
            }
            '.' -> {
                out.add(PRINTABLE_ASCII_CHARS)
                i++
            }
            else -> {
                out.add(setOf(ch))
                i++
            }
        }
    }
    return out
}

private fun splitTopLevelAlternation(inner: String): List<String> {
    val out = ArrayList<String>()
    val cls = ArrayList<Int>()
    var depth = 0
    var lastCut = 0
    var i = 0
    while (i < inner.length) {
        val ch = inner[i]
        if (ch == '\\') {
            i += 2
            continue
        }
        if (cls.isNotEmpty()) {
            val t = cls.size - 1
            val st = cls[t]
            when {
                ch == '[' -> cls.add(0)
                ch == ']' -> {
                    if (st >= 2) cls.removeAt(t) else cls[t] = 2
                }
                ch == '^' && st == 0 -> cls[t] = 1
                else -> cls[t] = 2
            }
            i++
            continue
        }
        when (ch) {
            '[' -> cls.add(0)
            '(' -> depth++
            ')' -> if (depth > 0) depth--
            '|' -> if (depth == 0) {
                out.add(inner.substring(lastCut, i))
                lastCut = i + 1
            }
        }
        i++
    }
    out.add(inner.substring(lastCut))
    return out
}

private fun hasAmbiguousTopLevelAlternation(inner: String): Boolean {
    val branches = splitTopLevelAlternation(inner)
    if (branches.size < 2) return false
    for (i in branches.indices) {
        for (j in i + 1 until branches.size) {
            val b1 = branches[i]
            val b2 = branches[j]
            if (b1 == b2 && b1.isNotEmpty()) return true
            val p1 = branchCharPositions(b1) ?: continue
            val p2 = branchCharPositions(b2) ?: continue
            val k = minOf(p1.size, p2.size)
            if (k == 0) continue
            var common = true
            for (pos in 0 until k) {
                if (p1[pos].none { it in p2[pos] }) {
                    common = false
                    break
                }
            }
            if (common) return true
        }
    }
    return false
}

private fun readGroupOuterQuantifier(s: String, startIndex: Int): Pair<Boolean, Int> {
    var p = startIndex
    if (p >= s.length) return false to 0
    return when (s[p]) {
        '*' -> true to 1000
        '+' -> true to 1000
        '{' -> {
            val close = s.indexOf('}', p + 1)
            if (close < 0) false to 0 else {
                val spec = s.substring(p + 1, close)
                val minRep = spec.substringBefore(',').trim().toIntOrNull() ?: 0
                if (minRep >= 2) true to minRep else false to minRep
            }
        }
        else -> false to 0
    }
}
