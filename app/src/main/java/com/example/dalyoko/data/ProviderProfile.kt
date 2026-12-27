package com.example.dalyoko.data

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
enum class ProviderType { DEEPSEEK, OPENAI_COMPAT, ANTHROPIC }

@Serializable
data class ProviderProfile(
    val id: String,
    val type: ProviderType,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
)

const val DEEPSEEK_PROFILE_ID = "deepseek"

val BUILT_IN_DEEPSEEK_PROFILE = ProviderProfile(
    id = DEEPSEEK_PROFILE_ID,
    type = ProviderType.DEEPSEEK,
    label = "DeepSeek",
    baseUrl = "https://api.deepseek.com/",
    defaultModel = SettingsStore.DEFAULT_MODEL_ID,
)

object ProviderBaseUrlValidator {
    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotBlank()) { "Base URL 不能为空" }
        val url = trimmed.toHttpUrlOrNull() ?: throw IllegalArgumentException("Base URL 格式无效，请输入有效的 HTTPS 地址")
        require(url.scheme == "https") { "Base URL 仅允许使用 HTTPS（不支持 http 或其他协议）" }
        require(url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()) { "Base URL 不能包含账号或密码" }
        require(url.host.isNotBlank()) { "Base URL 必须包含有效主机名" }
        require(url.query == null && url.fragment == null) { "Base URL 不能包含查询参数或 # 片段" }
        val path = url.encodedPath.trimEnd('/') + "/"
        return url.newBuilder().encodedPath(path).build().toString()
    }

    fun endpointUrl(baseUrl: HttpUrl, relative: String): HttpUrl {
        val basePath = baseUrl.encodedPath.trimEnd('/')
        var rel = relative.trim('/')
        if (basePath.endsWith("/v1") && (rel == "v1" || rel.startsWith("v1/"))) {
            rel = rel.removePrefix("v1").trimStart('/')
        }
        val combined = if (rel.isEmpty()) "$basePath/" else "$basePath/$rel"
        return baseUrl.newBuilder()
            .encodedPath(combined)
            .query(null)
            .fragment(null)
            .build()
    }
}

internal fun redactSecrets(text: String): String =
    text.substringBefore("JSON input:")
        .replace(Regex("(?i)sk-[a-z0-9_-]+"), "[已隐藏]")
        .replace(Regex("(?i)Bearer\\s+\\S+"), "Bearer [已隐藏]")
        .replace(Regex("\\s+"), " ")
        .trim()
