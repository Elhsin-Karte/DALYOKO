package com.example.dalyoko.extension

import android.content.Context
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

const val EXTENSION_HOST_API: Int = 1
const val EXTENSION_SCHEMA_VERSION: Int = 1
const val MAX_CATALOG_BYTES: Int = 512 * 1024
const val MAX_CATALOG_ITEMS: Int = 100
const val MAX_BODY_CHARS: Int = 12_000

val EXTENSION_COMMAND_REGEX = Regex("""^dk-[a-z0-9-]+$""")
val EXTENSION_ID_REGEX = Regex("""^[a-z][a-z0-9-]*(\.[a-z0-9-]+)+$""")
val EXTENSION_SEMVER_REGEX = Regex(
    """^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-((?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*)(?:\.(?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*))*))?(?:\+([0-9a-zA-Z-]+(?:\.[0-9a-zA-Z-]+)*))?$""",
)

private const val HEX_CHARS = "0123456789abcdef"

fun sha256HexUtf8(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
    }
    return sb.toString()
}

data class ExtensionItem(
    val id: String,
    val version: String,
    val minHostApi: Int,
    val kind: String,
    val title: String,
    val author: String,
    val category: String,
    val command: String,
    val description: String,
    val body: String,
    val exampleArgs: String = "",
    val exampleInput: String = "",
    val exampleOutput: String = "",
) {
    val bodySha256: String = sha256HexUtf8(body)
    val hostSupported: Boolean get() = minHostApi <= EXTENSION_HOST_API
}

class ExtensionCatalogException(message: String) : IllegalArgumentException(message)

object ExtensionCatalogParser {
    private val ALLOWED_ROOT_KEYS = setOf("schemaVersion", "items")
    private val ALLOWED_ITEM_KEYS = setOf(
        "id", "version", "minHostApi", "kind", "title", "author", "category",
        "command", "description", "body", "exampleArgs", "exampleInput", "exampleOutput",
    )
    private val parserJson = Json { isLenient = false; ignoreUnknownKeys = false }
    private fun hasReservedTemplateTag(s: String): Boolean =
        s.contains("</extension_template", ignoreCase = true) || s.contains("<extension_template", ignoreCase = true)

    private fun hasForbiddenTextChars(s: String): Boolean {
        for (ch in s) {
            if (Character.getType(ch) == Character.FORMAT.toInt()) return true
            if (Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t') return true
        }
        return false
    }

    fun parse(bytes: ByteArray): List<ExtensionItem> {
        if (bytes.size > MAX_CATALOG_BYTES) {
            throw ExtensionCatalogException("目录大小 ${bytes.size} 字节超过上限 ${MAX_CATALOG_BYTES} 字节（512 KiB）")
        }
        return parse(String(bytes, Charsets.UTF_8).removePrefix("\uFEFF"), bytes.size)
    }

    fun parse(jsonText: String, rawByteCount: Int = jsonText.toByteArray(Charsets.UTF_8).size): List<ExtensionItem> {
        if (rawByteCount > MAX_CATALOG_BYTES) {
            throw ExtensionCatalogException("目录大小 $rawByteCount 字节超过上限 $MAX_CATALOG_BYTES 字节（512 KiB）")
        }
        val rootEl = try {
            parserJson.parseToJsonElement(jsonText.removePrefix("\uFEFF"))
        } catch (e: Exception) {
            throw ExtensionCatalogException("目录 JSON 损坏无法解析：${e.message?.take(160) ?: "格式错误"}")
        }
        val root = rootEl as? JsonObject ?: throw ExtensionCatalogException("目录根节点必须是 JSON 对象")
        val extraRoot = root.keys - ALLOWED_ROOT_KEYS
        if (extraRoot.isNotEmpty()) {
            throw ExtensionCatalogException("目录根节点包含不支持字段：${extraRoot.sorted().joinToString(",")}")
        }
        val svPrim = root["schemaVersion"] as? JsonPrimitive
            ?: throw ExtensionCatalogException("缺少 schemaVersion 字段")
        if (svPrim.isString || svPrim.intOrNull != EXTENSION_SCHEMA_VERSION) {
            throw ExtensionCatalogException("仅支持 schemaVersion=$EXTENSION_SCHEMA_VERSION，收到 ${svPrim.content}")
        }
        val itemsArr = root["items"] as? JsonArray ?: throw ExtensionCatalogException("items 必须是数组")
        if (itemsArr.size > MAX_CATALOG_ITEMS) {
            throw ExtensionCatalogException("目录项数 ${itemsArr.size} 超过上限 $MAX_CATALOG_ITEMS（拒绝截断后继续使用）")
        }

        val seenIds = HashSet<String>()
        val result = ArrayList<ExtensionItem>(itemsArr.size)
        itemsArr.forEachIndexed { index, el ->
            val path = "items[$index]"
            val obj = el as? JsonObject ?: throw ExtensionCatalogException("$path 必须是对象")
            val extra = obj.keys - ALLOWED_ITEM_KEYS
            if (extra.isNotEmpty()) {
                throw ExtensionCatalogException("$path 包含不支持或危险字段：${extra.sorted().joinToString(",")}（首版只接受纯文本提示模板字段，不接受脚本、命令行、远程资源、权限或工具声明）")
            }
            fun reqStr(key: String, maxLen: Int, allowBlank: Boolean = false): String {
                val p = obj[key] as? JsonPrimitive ?: throw ExtensionCatalogException("$path.$key 缺失或不是字符串")
                if (!p.isString) throw ExtensionCatalogException("$path.$key 必须是 JSON 字符串")
                val s = p.content
                if (!allowBlank && s.isBlank()) throw ExtensionCatalogException("$path.$key 不能为空字符串或纯空白")
                if (s.length > maxLen) throw ExtensionCatalogException("$path.$key 长度 ${s.length} 超过上限 $maxLen（不截断）")
                if (hasForbiddenTextChars(s)) throw ExtensionCatalogException("$path.$key 包含禁止的控制字符或 Unicode 双向/格式控制字符")
                if (hasReservedTemplateTag(s)) throw ExtensionCatalogException("$path.$key 包含保留的 extension_template 标签，已拒绝以防提示词分隔符逃逸")
                return s
            }
            fun optStr(key: String, maxLen: Int): String {
                if (key !in obj) return ""
                val p = obj[key] as? JsonPrimitive ?: throw ExtensionCatalogException("$path.$key 必须是字符串")
                if (!p.isString) throw ExtensionCatalogException("$path.$key 必须是 JSON 字符串")
                if (p.content.length > maxLen) throw ExtensionCatalogException("$path.$key 长度超过上限 $maxLen（不截断）")
                if (hasForbiddenTextChars(p.content)) throw ExtensionCatalogException("$path.$key 包含禁止的控制字符或 Unicode 双向/格式控制字符")
                if (hasReservedTemplateTag(p.content)) throw ExtensionCatalogException("$path.$key 包含保留的 extension_template 标签，已拒绝")
                return p.content
            }

            val id = reqStr("id", 120)
            if (!EXTENSION_ID_REGEX.matches(id)) {
                throw ExtensionCatalogException("$path.id「$id」不是合法小写命名空间 ID（示例 dalyoko.handoff）")
            }
            if (!seenIds.add(id)) throw ExtensionCatalogException("目录包含重复 ID：$id")

            val version = reqStr("version", 64)
            if (!EXTENSION_SEMVER_REGEX.matches(version)) {
                throw ExtensionCatalogException("$path.version「$version」不是精确 SemVer 版本号")
            }
            val mhPrim = obj["minHostApi"] as? JsonPrimitive ?: throw ExtensionCatalogException("$path.minHostApi 缺失")
            val minHostApi: Int = (if (!mhPrim.isString) mhPrim.intOrNull else null)
                ?: throw ExtensionCatalogException("$path.minHostApi 必须是整数")
            if (minHostApi < 1) throw ExtensionCatalogException("$path.minHostApi 必须 >= 1，收到 $minHostApi")

            val kind = reqStr("kind", 32)
            if (kind != "prompt") {
                throw ExtensionCatalogException("$path.kind 仅支持 prompt（纯文本模板），收到「$kind」，拒绝脚本或工具类型")
            }
            val command = reqStr("command", 40)
            if (!EXTENSION_COMMAND_REGEX.matches(command) || command.length > 40 || command.removePrefix("dk-").none { it.isLetterOrDigit() }) {
                throw ExtensionCatalogException("$path.command「$command」非法：必须为 dk- 加小写字母/数字/连字符且总长不超过 40")
            }
            val body = reqStr("body", MAX_BODY_CHARS)

            result += ExtensionItem(
                id = id,
                version = version,
                minHostApi = minHostApi,
                kind = kind,
                title = reqStr("title", 80),
                author = reqStr("author", 80),
                category = reqStr("category", 40),
                command = command,
                description = reqStr("description", 500),
                body = body,
                exampleArgs = optStr("exampleArgs", 4_000),
                exampleInput = optStr("exampleInput", 4_000),
                exampleOutput = optStr("exampleOutput", 8_000),
            )
        }
        return result
    }
}

internal fun readBoundedCatalogStream(input: InputStream, maxBytes: Int = MAX_CATALOG_BYTES): ByteArray {
    require(maxBytes > 0) { "maxBytes must be positive" }
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val remainingAllowance = maxBytes.toLong() + 1L - total
        if (remainingAllowance <= 0L) throw ExtensionCatalogException("目录流大小超过上限 ${maxBytes} 字节")
        val toRead = minOf(buf.size.toLong(), remainingAllowance).toInt()
        val n = input.read(buf, 0, toRead)
        if (n < 0) break
        if (n == 0) continue
        total += n
        if (total > maxBytes) throw ExtensionCatalogException("目录流大小超过上限 ${maxBytes} 字节")
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

object BundledCatalog {
    const val ASSET_PATH: String = "extensions/bundled_extensions_v1.json"

    fun loadFromAssets(context: Context): List<ExtensionItem> =
        context.assets.open(ASSET_PATH).use { input ->
            ExtensionCatalogParser.parse(readBoundedCatalogStream(input, MAX_CATALOG_BYTES))
        }
}
