package com.example.dalyoko.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class SkillMeta(
    val name: String,
    val description: String,
)

object SkillFrontmatter {
    data class Parsed(
        val name: String?,
        val description: String?,
        val body: String,
    )

    fun parse(markdown: String): Parsed {
        val text = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n')
        val firstLine = lines.firstOrNull().orEmpty()
        val isOpeningFence = firstLine.isNotEmpty() && !firstLine.startsWith(' ') && !firstLine.startsWith('\t') && firstLine.trim() == "---"
        if (!isOpeningFence) return Parsed(null, null, text.trim())
        val endIndex = lines.drop(1).indexOfFirst { line ->
            line.isNotEmpty() && !line.startsWith(' ') && !line.startsWith('\t') && line.trim() == "---"
        }.let { idx ->
            if (idx < 0) -1 else idx + 1
        }
        if (endIndex < 0) return Parsed(null, null, text.trim())

        var name: String? = null
        var description: String? = null
        var i = 1
        while (i < endIndex) {
            val line = lines[i]
            val colon = line.indexOf(':')
            val key = if (colon > 0 && !line.startsWith(' ') && !line.startsWith('\t')) {
                line.substring(0, colon).trim()
            } else null
            val rawValue = if (colon > 0) line.substring(colon + 1).trim() else ""
            if (key == "name" || key == "description") {
                val value: String
                if (rawValue == ">" || rawValue == ">-" || rawValue == "|" || rawValue == "|-") {
                    val parts = ArrayList<String>()
                    var j = i + 1
                    while (j < endIndex) {
                        val next = lines[j]
                        if (next.isNotBlank() && !next.startsWith(' ') && !next.startsWith('\t')) break
                        val trimmed = next.trim()
                        if (trimmed.isNotEmpty()) parts.add(trimmed)
                        j++
                    }
                    value = parts.joinToString(if (rawValue.startsWith("|")) "\n" else " ")
                    i = j
                    if (key == "name") name = value.ifBlank { null } else description = value.ifBlank { null }
                    continue
                } else {
                    value = unquote(rawValue)
                }
                if (key == "name") name = value.ifBlank { null } else description = value.ifBlank { null }
            }
            i++
        }
        val body = lines.drop(endIndex + 1).joinToString("\n").trim()
        return Parsed(name, description, body)
    }

    private fun unquote(raw: String): String {
        if (raw.length >= 2) {
            val first = raw.first()
            val last = raw.last()
            if (first == '"' && last == '"') {
                return unescapeDoubleQuoted(raw.substring(1, raw.length - 1)).trim()
            }
            if (first == '\'' && last == '\'') {
                return raw.substring(1, raw.length - 1).replace("''", "'").trim()
            }
        }
        return raw
    }

    private fun unescapeDoubleQuoted(inner: String): String {
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                when (inner[i + 1]) {
                    '"' -> {
                        sb.append('"')
                        i += 2
                        continue
                    }
                    '\\' -> {
                        sb.append('\\')
                        i += 2
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }
}

class WorkspaceSkills(
    private val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) {
    suspend fun listSkills(): List<SkillMeta> = withContext(Dispatchers.IO) {
        val ws = workspaceProvider()
        val listing = runCatching { ws.list("skills") }.getOrNull() ?: return@withContext emptyList()
        listing.entries
            .filter { it.isDirectory && SKILL_NAME_REGEX.matches(it.name) }
            .map { it.name }
            .distinct()
            .sorted()
            .mapNotNull { dirName ->
                val preview = runCatching {
                    ws.readText("skills/$dirName/SKILL.md", MAX_SKILL_FILE_BYTES)
                }.getOrNull() ?: return@mapNotNull null
                if (preview.binary) return@mapNotNull null
                val parsed = SkillFrontmatter.parse(preview.text)
                val fallback = parsed.body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                    ?: "本地技能 $dirName"
                val description = (parsed.description?.takeIf { it.isNotBlank() } ?: fallback)
                    .take(MAX_DESCRIPTION_CHARS)
                SkillMeta(name = dirName, description = description)
            }
            .take(MAX_SKILL_COUNT)
    }

    suspend fun loadSkillBody(name: String): String = withContext(Dispatchers.IO) {
        require(SKILL_NAME_REGEX.matches(name)) { "非法的技能名称" }
        val preview = workspaceProvider().readText("skills/$name/SKILL.md", MAX_SKILL_FILE_BYTES)
        require(!preview.binary) { "技能文件不是文本文件" }
        SkillFrontmatter.parse(preview.text).body.take(MAX_SKILL_BODY_CHARS)
    }

    suspend fun buildTaskContextSection(): String = withContext(Dispatchers.IO) {
        val ws = workspaceProvider()
        val agentsBlock = runCatching {
            ws.readText("AGENTS.md", MAX_SKILL_FILE_BYTES)
        }.getOrNull()?.takeIf { !it.binary }?.text?.take(MAX_AGENTS_CHARS)?.trim()?.takeIf { it.isNotBlank() }
            ?.let { "<workspace-agents-md>\n$it\n</workspace-agents-md>" }
        val skills = listSkills()
        val skillsBlock = if (skills.isEmpty()) null else {
            val listing = skills.joinToString("\n") { "- ${it.name}: ${it.description}" }.take(MAX_SKILL_CATALOG_CHARS)
            "<available-skills>\n$listing\n可使用 skill_read 工具传入 name 加载技能的完整说明。\n</available-skills>"
        }
        listOfNotNull(agentsBlock, skillsBlock).joinToString("\n\n")
    }

    companion object {
        val SKILL_NAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,40}$")
        const val MAX_SKILL_COUNT = 20
        const val MAX_SKILL_FILE_BYTES = 65_536
        const val MAX_DESCRIPTION_CHARS = 160
        const val MAX_SKILL_BODY_CHARS = 12_000
        const val MAX_AGENTS_CHARS = 12_000
        const val MAX_SKILL_CATALOG_CHARS = 3_000
    }
}
