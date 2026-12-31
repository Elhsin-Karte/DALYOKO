package com.example.dalyoko.harness

import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.diffTextLines
import kotlinx.serialization.json.booleanOrNull

/** Pure oldText/newText replacement with strict uniqueness semantics (Claude Code Edit style). */
object TextEditCodec {
    data class EditOutcome(val before: String, val after: String, val replacements: Int)

    fun apply(before: String, oldText: String, newText: String, replaceAll: Boolean = false): EditOutcome {
        require(oldText.isNotEmpty()) { "oldText 不能为空（新建文件请用 files_write）" }
        require(oldText != newText) { "oldText 与 newText 完全相同，无需修改" }
        var count = 0
        var cursor = 0
        while (true) {
            val idx = before.indexOf(oldText, cursor)
            if (idx < 0) break
            count++
            cursor = idx + oldText.length
        }
        require(count > 0) { "在目标文件中未找到 oldText，文件内容可能已变化，请先 files_read 重新读取" }
        require(replaceAll || count == 1) { "oldText 在文件中出现 $count 次，请扩大上下文使其唯一，或显式设置 replaceAll=true" }
        val after = if (replaceAll) before.replace(oldText, newText) else before.replaceFirst(oldText, newText)
        return EditOutcome(before, after, if (replaceAll) count else 1)
    }
}

/** Compact diff block embedded in tool results so both the model and Compose cards can read one source. */
object DiffSnippetCodec {
    const val BEGIN_PREFIX = "<<<DALYOKO_DIFF"
    const val END_MARKER = "<<<END_DALYOKO_DIFF>>>"

    data class Parsed(
        val header: String,
        val lines: List<DiffLine>,
        val added: Int,
        val deleted: Int,
        val truncated: Int,
    )

    fun encode(header: String, before: String, after: String, maxLines: Int = 120): String {
        val all = diffTextLines(before, after)
        val added = all.count { it.kind == DiffKind.RIGHT_ONLY }
        val deleted = all.count { it.kind == DiffKind.LEFT_ONLY }
        val hidden = if (all.size <= maxLines) 0 else all.size - maxLines
        val shown = if (all.size <= maxLines) all else {
            val head = all.take(maxLines / 2)
            val tail = all.takeLast(maxLines - maxLines / 2)
            head + DiffLine(DiffKind.SAME, "…（中间 ${all.size - maxLines} 行差异已折叠）…") + tail
        }
        return buildString {
            append(header).append("（+").append(added).append(" −").append(deleted).append(" 行）\n")
            append(BEGIN_PREFIX).append(" added=\"").append(added).append("\" deleted=\"").append(deleted).append("\" truncated=\"").append(hidden).append("\">>>\n")
            for (line in shown) {
                val prefix = when (line.kind) {
                    DiffKind.SAME -> "  "
                    DiffKind.LEFT_ONLY -> "- "
                    DiffKind.RIGHT_ONLY -> "+ "
                }
                append(prefix).append(line.text).append('\n')
            }
            append(END_MARKER)
        }
    }

    fun parse(content: String): Parsed? {
        val beginMatch = BEGIN_LINE_REGEX.find(content) ?: return null
        val newlineEnd = content.indexOf('\n', beginMatch.range.last).let { if (it < 0) -1 else it + 1 }
        if (newlineEnd < 0 || newlineEnd >= content.length) return null
        val endMatch = END_LINE_REGEX.find(content, newlineEnd) ?: return null
        val header = content.substring(0, beginMatch.range.first).trim()
        var bodyEnd = endMatch.range.first
        if (bodyEnd > newlineEnd && content[bodyEnd - 1] == '\n') bodyEnd--
        if (bodyEnd > newlineEnd && content[bodyEnd - 1] == '\r') bodyEnd--
        val lines = ArrayList<DiffLine>()
        if (bodyEnd > newlineEnd) {
            for (raw in content.substring(newlineEnd, bodyEnd).split('\n')) {
                val text = raw.removeSuffix("\r")
                when {
                    text.startsWith("+ ") -> lines += DiffLine(DiffKind.RIGHT_ONLY, text.drop(2))
                    text.startsWith("- ") -> lines += DiffLine(DiffKind.LEFT_ONLY, text.drop(2))
                    text.startsWith("  ") -> lines += DiffLine(DiffKind.SAME, text.drop(2))
                }
            }
        }
        val markerLine = beginMatch.value
        val addedAttr = ATTR_ADDED_REGEX.find(markerLine)?.groupValues?.get(1)?.toIntOrNull()
        val deletedAttr = ATTR_DELETED_REGEX.find(markerLine)?.groupValues?.get(1)?.toIntOrNull()
        val truncAttr = ATTR_TRUNCATED_REGEX.find(markerLine)?.groupValues?.get(1)?.toIntOrNull()
        val foldedNoticeCount = lines.mapNotNull { ln ->
            FOLD_COUNT_REGEX.find(ln.text)?.groupValues?.get(1)?.toIntOrNull()
        }.sum()
        val added = addedAttr ?: lines.count { it.kind == DiffKind.RIGHT_ONLY }
        val deleted = deletedAttr ?: lines.count { it.kind == DiffKind.LEFT_ONLY }
        return Parsed(header = header, lines = lines, added = added, deleted = deleted, truncated = truncAttr ?: foldedNoticeCount)
    }

    private val BEGIN_LINE_REGEX = Regex("(?m)^<<<DALYOKO_DIFF[^\r\n]*>>>\r?$")
    private val END_LINE_REGEX = Regex("(?m)^<<<END_DALYOKO_DIFF>>>\r?$")
    private val ATTR_ADDED_REGEX = Regex("added=" + '"' + "([0-9]+)" + '"')
    private val ATTR_DELETED_REGEX = Regex("deleted=" + '"' + "([0-9]+)" + '"')
    private val ATTR_TRUNCATED_REGEX = Regex("truncated=" + '"' + "([0-9]+)" + '"')
    private val FOLD_COUNT_REGEX = Regex("…（中间 ([0-9]+) 行差异已折叠）…")
}

data class EditPreview(
    val title: String,
    val lines: List<DiffLine>,
    val added: Int,
    val deleted: Int,
    val error: String? = null,
)

/** Read-only pre-approval diff preview shared by ApprovalDialog and unit tests. Never mutates files. */
fun computeEditPreview(
    toolName: String,
    argumentsJson: String,
    workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
): EditPreview {
    return try {
        val args = ToolArguments.parseObject(argumentsJson)
        val path = args.string("path")?.trim().orEmpty()
        if (path.isBlank()) return EditPreview("文件预览", emptyList(), 0, 0, "缺少文件路径")
        val ws = workspaceProvider()
        when (toolName) {
            FileEditTool.TOOL_NAME -> {
                val oldText = args.string("oldText").orEmpty()
                val newText = args.string("newText") ?: return EditPreview(path, emptyList(), 0, 0, "缺少 newText")
                val replaceAll = runCatching {
                    (args["replaceAll"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull
                }.getOrNull() ?: false
                val preview = ws.readText(path, WorkspaceFiles.MAX_READ_BYTES)
                if (preview.truncated) return EditPreview(path, emptyList(), 0, 0, "原文件超过预览上限，无法安全预览局部 Diff")
                val outcome = TextEditCodec.apply(preview.text, oldText, newText, replaceAll)
                previewToEdit(path, outcome.before, outcome.after)
            }
            "files_write" -> {
                val content = args.string("content") ?: return EditPreview(path, emptyList(), 0, 0, "缺少写入内容")
                val existing = runCatching { ws.readText(path, WorkspaceFiles.MAX_READ_BYTES) }.getOrNull()
                if (existing?.truncated == true) return EditPreview(path, emptyList(), 0, 0, "原文件过大，请直接核对参数中的新内容")
                previewToEdit(path, existing?.text.orEmpty(), content)
            }
            else -> EditPreview(path, emptyList(), 0, 0, "该工具不支持行级 Diff")
        }
    } catch (t: Exception) {
        EditPreview("文件预览", emptyList(), 0, 0, t.message ?: "无法生成预览")
    }
}

private fun previewToEdit(path: String, before: String, after: String): EditPreview {
    val diff = diffTextLines(before, after)
    val added = diff.count { it.kind == DiffKind.RIGHT_ONLY }
    val deleted = diff.count { it.kind == DiffKind.LEFT_ONLY }
    return EditPreview(path, diff, added, deleted)
}

class FileEditTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Edit an existing UTF-8 workspace file by replacing exact oldText with newText. " +
            "Fails unless oldText matches exactly once (unless replaceAll=true). Prefer this over full-file files_write for small changes.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "path": {"type": "string", "description": "File path relative to the workspace root"},
                "oldText": {"type": "string", "description": "Exact existing text to replace; must be unique unless replaceAll=true"},
                "newText": {"type": "string", "description": "Replacement text"},
                "replaceAll": {"type": "boolean", "description": "Replace every occurrence when true", "default": false}
              },
              "required": ["path", "oldText", "newText"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.WRITE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val path = args.string("path")?.trim().orEmpty()
        val oldText = args.string("oldText").orEmpty()
        val newText = args.string("newText") ?: throw IllegalArgumentException("files_edit requires newText")
        if (path.isBlank()) throw IllegalArgumentException("files_edit requires a path")
        val replaceAll = runCatching {
            (args["replaceAll"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull
        }.getOrNull() ?: false

        val ws = workspaceProvider()
        val preview = ws.readText(path, WorkspaceFiles.MAX_READ_BYTES)
        if (preview.binary) throw IllegalArgumentException("二进制文件不支持 files_edit")
        if (preview.truncated) throw IllegalArgumentException("文件超过 ${WorkspaceFiles.MAX_READ_BYTES / 1024} KiB，超出局部编辑安全上限，请改用更小文件或精确拆分")
        val outcome = TextEditCodec.apply(preview.text, oldText, newText, replaceAll)
        val entry = ws.writeText(path, outcome.after)
        return DiffSnippetCodec.encode(
            "已局部修改 ${entry.relativePath}（替换 ${outcome.replacements} 处）",
            outcome.before,
            outcome.after,
        )
    }

    companion object {
        const val TOOL_NAME = "files_edit"
    }
}
