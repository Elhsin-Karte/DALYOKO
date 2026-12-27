package com.example.dalyoko.ui.files

import java.net.URLDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class WrittenToolResult(val toolName: String, val argumentsJson: String, val ok: Boolean)

fun collectWrittenPaths(results: List<WrittenToolResult>): List<String> =
    results.asSequence()
        .filter { it.ok && (it.toolName == "files_write" || it.toolName == "files_edit") }
        .mapNotNull { item ->
            runCatching {
                Json.parseToJsonElement(item.argumentsJson).jsonObject["path"]
                    ?.jsonPrimitive?.contentOrNull?.trim()?.replace('\\', '/')
            }.getOrNull()?.takeIf { rel ->
                rel.isNotEmpty() && rel.none { it.code < 32 || it.code == 127 }
            }
        }
        .distinct()
        .take(10)
        .toList()

fun extractWorkspaceRelativeLink(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null
    val raw = when {
        trimmed.startsWith("dalyoko-file://", ignoreCase = true) -> trimmed.substringAfter("://")
        trimmed.substringBefore('/', "").contains(':') -> return null
        else -> trimmed
    }
    val decoded = runCatching {
        URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrNull() ?: return null
    val normalized = decoded.replace('\\', '/').trim('/')
    if (normalized.isEmpty()) return null
    val segments = normalized.split('/').filter { it != "." }
    if (segments.isEmpty() || segments.any { it.isEmpty() || it == ".." || ':' in it || it.any { c -> c.code < 32 || c.code == 127 } }) {
        return null
    }
    return segments.joinToString("/")
}

fun isSafeWorkspaceMarkdownLink(url: String): Boolean = extractWorkspaceRelativeLink(url) != null
