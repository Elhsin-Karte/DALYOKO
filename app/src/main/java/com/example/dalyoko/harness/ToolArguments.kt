package com.example.dalyoko.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object ToolArguments {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseObject(argumentsJson: String): JsonObject =
        runCatching {
            com.example.dalyoko.data.JsonDepthGuard.ensureWithin(argumentsJson)
            json.parseToJsonElement(argumentsJson).jsonObject
        }.getOrElse { failure ->
            val reason = (failure.message ?: failure.javaClass.simpleName)
                .substringBefore("JSON input:")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(200)
            throw IllegalArgumentException("Invalid JSON arguments: $reason")
        }
}

internal fun JsonObject.string(name: String): String? =
    this[name]?.let { element ->
        runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }
