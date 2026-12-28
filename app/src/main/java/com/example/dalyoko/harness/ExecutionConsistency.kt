package com.example.dalyoko.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Three-state tool scope so corrupt configuration can never silently widen into null (all candidate tools). */
sealed interface ToolScope {
    data object Unrestricted : ToolScope
    data class Restricted(val names: Set<String>, val groupKeys: Set<String>) : ToolScope
    data class Invalid(val reason: String) : ToolScope
}

sealed interface ScheduledAttachmentSpec {
    data class RefById(val id: String) : ScheduledAttachmentSpec
    data class DurableCopy(
        val id: String?,
        val fileName: String,
        val localPath: String,
        val sizeBytes: Long,
        val isImage: Boolean,
        val mimeType: String,
    ) : ScheduledAttachmentSpec
}

/** Strict codecs for persisted scheduled-task payloads (pure Kotlin, JVM-testable). */
object ScheduledTaskPayloadCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseToolScope(raw: String): ToolScope {
        if (raw.isBlank()) return ToolScope.Invalid("工具组清单为空字符串（格式损坏）")
        val root = try {
            com.example.dalyoko.data.JsonDepthGuard.ensureWithin(raw)
            json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return ToolScope.Invalid("工具组 JSON 解析失败或嵌套超深")
        }
        val arr = root as? JsonArray ?: return ToolScope.Invalid("工具组 JSON 根节点必须是数组")
        val keys = LinkedHashSet<String>()
        for (el in arr) {
            val prim = el as? JsonPrimitive ?: return ToolScope.Invalid("工具组数组元素必须是字符串")
            if (!prim.isString || prim.content.isBlank()) return ToolScope.Invalid("工具组数组包含非字符串或空白元素")
            keys += prim.content
        }
        val validKeys = ContextToolGroups.ALL.map { it.key }.toSet()
        val unknown = keys.filter { it !in validKeys }
        if (unknown.isNotEmpty()) return ToolScope.Invalid("未知工具组标识：${unknown.joinToString("、")}")
        return if (keys.isEmpty()) {
            ToolScope.Unrestricted // explicit declared [] (default empty group selection)
        } else {
            ToolScope.Restricted(ContextToolGroups.namesFor(keys), keys)
        }
    }

    fun parseAttachmentRefsStrict(raw: String): List<ScheduledAttachmentSpec> {
        if (raw.isBlank()) throw IllegalArgumentException("附件清单为空字符串（格式损坏）")
        val el = try {
            com.example.dalyoko.data.JsonDepthGuard.ensureWithin(raw)
            json.parseToJsonElement(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("附件清单 JSON 解析失败或嵌套超深", e)
        }
        val arr = el as? JsonArray ?: throw IllegalArgumentException("附件清单 JSON 根节点必须是数组")
        val out = ArrayList<ScheduledAttachmentSpec>(arr.size)
        for (item in arr) {
            when (item) {
                is JsonPrimitive -> {
                    if (!item.isString || item.content.isBlank()) {
                        throw IllegalArgumentException("附件清单包含非字符串或空白 ID 元素")
                    }
                    out += ScheduledAttachmentSpec.RefById(item.content)
                }
                is JsonObject -> {
                    val nameEl = item["fileName"] as? JsonPrimitive
                        ?: throw IllegalArgumentException("附件对象缺少合法 fileName")
                    if (!nameEl.isString || nameEl.content.isBlank()) throw IllegalArgumentException("fileName 必须是非空字符串")
                    val name = nameEl.content

                    val pathEl = item["localPath"] as? JsonPrimitive
                        ?: throw IllegalArgumentException("附件对象缺少合法 localPath")
                    if (!pathEl.isString || pathEl.content.isBlank() || pathEl.content == "null") {
                        throw IllegalArgumentException("localPath 必须是非空字符串")
                    }
                    val path = pathEl.content

                    val sizeEl = item["sizeBytes"] as? JsonPrimitive
                        ?: throw IllegalArgumentException("附件对象缺少 sizeBytes")
                    if (sizeEl.isString) throw IllegalArgumentException("sizeBytes 必须是数字而非字符串")
                    val size = sizeEl.longOrNull ?: throw IllegalArgumentException("sizeBytes 必须是整数")
                    if (size < 0L) throw IllegalArgumentException("sizeBytes 不能为负数")

                    val isImg = when (val imEl = item["isImage"]) {
                        null -> false
                        is JsonPrimitive -> {
                            if (imEl.isString) throw IllegalArgumentException("isImage 必须是布尔值")
                            imEl.content.toBooleanStrictOrNull() ?: throw IllegalArgumentException("isImage 必须是布尔值")
                        }
                        else -> throw IllegalArgumentException("isImage 必须是布尔值")
                    }
                    val mime = (item["mimeType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: "application/octet-stream"
                    val id = (item["id"] as? JsonPrimitive)?.let { p ->
                        if (!p.isString || p.content.isBlank()) throw IllegalArgumentException("附件 id 非法")
                        p.content
                    }
                    out += ScheduledAttachmentSpec.DurableCopy(id, name, path, size, isImg, mime)
                }
                else -> throw IllegalArgumentException("附件清单包含非法元素类型")
            }
        }
        return out
    }
}
