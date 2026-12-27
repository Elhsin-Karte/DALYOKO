package com.example.dalyoko.harness

import java.io.File
import java.io.IOException
import java.util.regex.PatternSyntaxException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Bounded, sandbox-safe glob matcher supporting **, *, ? without regex injection. */
internal object WorkspaceGlob {
    fun toRegex(glob: String): Regex {
        require(glob.isNotBlank()) { "glob 模式不能为空" }
        require(glob.length <= 200) { "glob 模式过长（上限 200 字符）" }
        require(!glob.startsWith("/") && !glob.contains(':')) { "glob 必须是工作区内相对模式：$glob" }
        require(glob.split('/').none { it == ".." }) { "glob 不能包含 ..：$glob" }
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            when (val ch = glob[i]) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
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
        return if (glob.contains('/')) re.matches(relativePath) else (re.matches(relativePath) || re.matches(fileName))
    }
}

internal fun ToolArguments_int(args: kotlinx.serialization.json.JsonObject, key: String, default: Int, min: Int, max: Int): Int {
    val raw = (args[key] as? JsonPrimitive)?.intOrNull ?: return default
    if (raw < min || raw > max) throw IllegalArgumentException("$key 必须在 $min..$max 之间（收到 $raw）")
    return raw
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
        val pattern = args.string("pattern")?.trim().orEmpty()
        val regex = WorkspaceGlob.toRegex(pattern)
        val hasSlash = pattern.contains('/')
        val baseDir = args.string("path")?.trim().orEmpty().ifBlank { "." }
        val limit = ToolArguments_int(args, "limit", 50, 1, 100)
        val offset = ToolArguments_int(args, "offset", 0, 0, 50_000)
        val ws = workspaceProvider()
        val all = ws.listFilesRecursive(baseDir, maxFiles = MAX_GLOB_SCAN_FILES)
        val matched = all.filter { entry ->
            val rel = if (hasSlash) entry.relativePath else entry.relativePath
            if (hasSlash) regex.matches(rel) else (regex.matches(rel) || regex.matches(entry.name))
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
        val globFilter = args.string("glob")?.trim().takeUnless { it.isNullOrBlank() }
        if (globFilter != null) WorkspaceGlob.toRegex(globFilter)
        val limit = ToolArguments_int(args, "limit", 30, 1, 100)
        val offset = ToolArguments_int(args, "offset", 0, 0, 50_000)
        val maxBytes = ToolArguments_int(args, "maxBytes", DEFAULT_MAX_BYTES, MIN_BYTES, MAX_BYTES_CAP)
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = try {
            if (isRegex) Regex(query, options) else Regex(query, options + RegexOption.LITERAL)
        } catch (e: PatternSyntaxException) {
            throw IllegalArgumentException("正则表达式无效：${e.description ?: e.message}")
        }

        val ws = workspaceProvider()
        val resolved = ws.resolve(basePath)
        if (!resolved.exists()) throw IOException("路径不存在：$basePath")
        val targetRels: List<String> = if (resolved.isFile) {
            listOf(ws.relativePath(resolved))
        } else {
            ws.listFilesRecursive(basePath, maxFiles = MAX_GREP_SCAN_FILES)
                .map { it.relativePath }
                .filter { rel ->
                    if (globFilter == null) true else WorkspaceGlob.matches(globFilter, rel, rel.substringAfterLast('/'))
                }
        }

        val itemsJson = ArrayList<String>()
        var skippedFiles = 0
        var matchCounter = 0
        var nextOffset: Int? = null
        var truncated = false
        var usedBytes = 0
        val envelopeReserve = 220 + basePath.length * 6 + query.length * 2

        scan@ for (rel in targetRels.sorted()) {
            val preview = runCatching { ws.readText(rel, MAX_GREP_FILE_BYTES) }.getOrNull()
            if (preview == null || preview.binary || preview.truncated) {
                skippedFiles++
                continue
            }
            val lines = preview.text.lineSequence()
            var lineNo = 0
            for (line in lines) {
                lineNo++
                val m = regex.find(line) ?: continue
                val currentIdx = matchCounter++
                if (currentIdx < offset) continue
                if (itemsJson.size >= limit) {
                    nextOffset = currentIdx
                    truncated = true
                    break@scan
                }
                var snippet = line.trim().take(MAX_SNIPPET_CHARS)
                var entryStr = matchEntryJson(rel, lineNo, snippet)
                var entryBytes = entryStr.toByteArray(Charsets.UTF_8).size + 1
                if (envelopeReserve + usedBytes + entryBytes > maxBytes) {
                    if (itemsJson.isNotEmpty()) {
                        nextOffset = currentIdx
                        truncated = true
                        break@scan
                    }
                    // Single item larger than budget: shrink snippet until it fits (guarantees progress).
                    var chars = snippet.length
                    while (chars > 8 && envelopeReserve + usedBytes + entryBytes > maxBytes) {
                        chars = (chars * 3) / 4
                        snippet = snippet.take(chars) + "…"
                        entryStr = matchEntryJson(rel, lineNo, snippet)
                        entryBytes = entryStr.toByteArray(Charsets.UTF_8).size + 1
                    }
                    if (envelopeReserve + usedBytes + entryBytes > maxBytes) {
                        nextOffset = currentIdx + 1
                        truncated = true
                        break@scan
                    }
                }
                itemsJson.add(entryStr)
                usedBytes += entryBytes
            }
        }
        if (!truncated) {
            // Finished full scan: if there were leftover matches after offset+collected (e.g. break not taken), none remain.
            nextOffset = null
        }

        val result = buildJsonObject {
            put("matches", buildJsonArray {
                itemsJson.forEach { add(kotlinx.serialization.json.Json.parseToJsonElement(it)) }
            })
            put("returned", itemsJson.size)
            put("skippedFiles", skippedFiles)
            put("nextOffset", nextOffset?.let { JsonPrimitive(it) } ?: JsonNull)
            put("truncated", truncated)
        }.toString()
        return result
    }

    private fun matchEntryJson(rel: String, lineNo: Int, snippet: String): String = buildJsonObject {
        put("path", rel)
        put("line", lineNo)
        put("text", snippet)
    }.toString()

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
        description = "Read specific lines of a workspace UTF-8 text file with startLine (1-based), optional endLine, limit and maxBytes caps. Returns lines with numbers plus nextStartLine and eof for pagination.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "File path relative to workspace root"},
                "startLine": {"type": "integer", "minimum": 1, "default": 1},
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

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val rawPath = args.string("path")?.trim().orEmpty()
        if (rawPath.isBlank()) throw IllegalArgumentException("files_read_range requires a path")
        val startLine = ToolArguments_int(args, "startLine", 1, 1, 10_000_000)
        val endLine = (args["endLine"] as? JsonPrimitive)?.intOrNull?.also {
            if (it < startLine) throw IllegalArgumentException("endLine 不能小于 startLine")
            if (it > 10_000_000) throw IllegalArgumentException("endLine 过大")
        }
        val limit = ToolArguments_int(args, "limit", 100, 1, 300)
        val maxBytes = ToolArguments_int(args, "maxBytes", 12_288, 128, 32_768)

        val ws = workspaceProvider()
        val probe = ws.readText(rawPath, 4096)
        if (probe.binary) throw IllegalArgumentException("二进制文件不支持 files_read_range：$rawPath")
        val file: File = ws.resolve(rawPath)
        if (!file.isFile) throw IOException("目标不是普通文件：$rawPath")
        if (file.length() > MAX_SOURCE_FILE_BYTES) throw IllegalArgumentException("文件超过 8 MiB 范围读取上限：$rawPath")
        val canonicalRel = ws.relativePath(file)

        val linesOut = ArrayList<String>()
        var lineNo = 0
        var lastConsumed = startLine - 1
        var hitFileEof = false
        var rangeDone = false

        val reserveBytes = 140 + canonicalRel.toByteArray(Charsets.UTF_8).size * 2

        fun lineEntry(lineNum: Int, text: String): String = "$lineNum: $text"

        file.inputStream().bufferedReader(Charsets.UTF_8).use { br ->
            while (true) {
                val rawLine = br.readLine()
                if (rawLine == null) {
                    hitFileEof = true
                    break
                }
                lineNo++
                if (lineNo < startLine) continue
                if (endLine != null && lineNo > endLine) {
                    rangeDone = true
                    break
                }
                if (linesOut.size >= limit || (endLine != null && lastConsumed >= endLine)) {
                    break
                }
                var rendered = if (rawLine.length > MAX_SINGLE_LINE_CHARS) {
                    rawLine.take(MAX_SINGLE_LINE_CHARS) + "…[单行超${MAX_SINGLE_LINE_CHARS}字符已截断]"
                } else rawLine
                var formatted = lineEntry(lineNo, rendered)
                var elemBytes = JsonPrimitive(formatted).toString().toByteArray(Charsets.UTF_8).size + 1
                val currentUsed = linesOut.sumOf { JsonPrimitive(it).toString().toByteArray(Charsets.UTF_8).size + 1 }
                if (reserveBytes + currentUsed + elemBytes > maxBytes) {
                    if (linesOut.isNotEmpty()) {
                        break
                    }
                    var keep = rendered.length
                    while (keep > 4 && reserveBytes + currentUsed + elemBytes > maxBytes) {
                        keep = (keep * 3) / 4
                        rendered = rendered.take(keep) + "…"
                        formatted = lineEntry(lineNo, rendered)
                        elemBytes = JsonPrimitive(formatted).toString().toByteArray(Charsets.UTF_8).size + 1
                    }
                    if (reserveBytes + currentUsed + elemBytes > maxBytes) {
                        rendered = rawLine.take(1)
                        formatted = lineEntry(lineNo, rendered)
                    }
                }
                linesOut.add(formatted)
                lastConsumed = lineNo
                if (endLine != null && lastConsumed >= endLine) {
                    rangeDone = true
                    break
                }
            }
        }

        val eof = hitFileEof || rangeDone
        val nextStart = lastConsumed + 1
        return buildJsonObject {
            put("path", canonicalRel)
            put("startLine", startLine)
            put("endLine", lastConsumed)
            put("lines", buildJsonArray { linesOut.forEach { add(JsonPrimitive(it)) } })
            put("eof", eof)
            put("nextStartLine", if (!hitFileEof) JsonPrimitive(nextStart) else JsonNull)
            put("maxBytes", maxBytes)
        }.toString()
    }

    companion object {
        const val TOOL_NAME = "files_read_range"
        const val MAX_SOURCE_FILE_BYTES = 8L * 1024 * 1024
        private const val MAX_SINGLE_LINE_CHARS = 4_096
    }
}
