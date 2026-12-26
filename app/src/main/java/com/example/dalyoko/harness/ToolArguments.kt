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
            json.parseToJsonElement(argumentsJson).jsonObject
        }.getOrElse { failure ->
            throw IllegalArgumentException(
                "Invalid JSON arguments: ${failure.message ?: failure.javaClass.simpleName}",
            )
        }
}

internal fun JsonObject.string(name: String): String? =
    this[name]?.let { element ->
        runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }
