package com.example.dalyoko.data.local

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolCall
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val messageJson = Json { ignoreUnknownKeys = true }

fun encodeToolCalls(toolCalls: List<ToolCall>): String? =
    toolCalls.takeIf { it.isNotEmpty() }?.let { messageJson.encodeToString(it) }

fun decodeToolCalls(value: String?): List<ToolCall> {
    if (value.isNullOrBlank()) return emptyList()
    return runCatching {
        com.example.dalyoko.data.JsonDepthGuard.ensureWithin(value)
        messageJson.decodeFromString<List<ToolCall>>(value)
    }.getOrDefault(emptyList())
}

fun decodeToolCallsStrict(value: String): List<ToolCall> {
    com.example.dalyoko.data.JsonDepthGuard.ensureWithin(value)
    return messageJson.decodeFromString<List<ToolCall>>(value)
}

fun MessageEntity.toAgentMessage(): AgentMessage = AgentMessage(
    role = when (role) {
        MessageRoles.USER -> AgentRole.USER
        MessageRoles.ASSISTANT -> AgentRole.ASSISTANT
        MessageRoles.TOOL -> AgentRole.TOOL
        MessageRoles.SYSTEM -> AgentRole.SYSTEM
        else -> error("Unsupported stored message role: $role")
    },
    content = content,
    toolCallId = toolCallId,
    toolCalls = decodeToolCalls(toolCallsJson),
    reasoningContent = reasoningContent.orEmpty(),
)

fun List<MessageEntity>.toAgentMessages(): List<AgentMessage> {
    val result = mutableListOf<AgentMessage>()
    val pendingToolCalls = mutableListOf<String>()

    fun flushMissingToolResults() {
        if (pendingToolCalls.isEmpty()) return
        pendingToolCalls.forEach { callId ->
            result += AgentMessage(
                role = AgentRole.TOOL,
                content = "ERROR: Tool call was interrupted before a result was received.",
                toolCallId = callId,
            )
        }
        pendingToolCalls.clear()
    }

    for (entity in this) {
        val message = entity.toAgentMessage()
        if (message.role == AgentRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
            flushMissingToolResults()
            result += message
            pendingToolCalls += message.toolCalls.map { it.id }
        } else if (message.role == AgentRole.TOOL) {
            message.toolCallId?.let { pendingToolCalls.remove(it) }
            result += message
        } else {
            flushMissingToolResults()
            result += message
        }
    }
    flushMissingToolResults()
    return result
}
