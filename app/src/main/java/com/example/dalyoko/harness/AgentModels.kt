package com.example.dalyoko.harness

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray

enum class AgentRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL,
}

enum class ToolRisk {
    READ_ONLY,
    NETWORK,
    WRITE,
    EXECUTE,
    DEVICE,
    CONTROL,
}

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val argumentsError: String? = null,
)

data class ToolSpec(
    val name: String,
    val description: String,
    val parametersJson: String,
    val risk: ToolRisk = ToolRisk.READ_ONLY,
) {
    init {
        require(TOOL_NAME_REGEX.matches(name)) {
            "Invalid tool name '$name'; expected ^[a-zA-Z0-9_-]+$"
        }
    }

    companion object {
        val TOOL_NAME_REGEX = Regex("^[a-zA-Z0-9_-]+$")
    }
}

data class AgentMessage(
    val role: AgentRole,
    val content: String,
    val toolCallId: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val reasoningContent: String = "",
    val contentBlocks: JsonArray? = null,
    val usageJson: String? = null,
    val toolIsError: Boolean? = null,
    val toolDurationMs: Long? = null,
    val toolTruncated: Boolean? = null,
    val clientMessageId: String? = null,
)

data class ModelRequest(
    val messages: List<AgentMessage>,
    val tools: List<ToolSpec>,
)

data class ModelResponse(
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val reasoningContent: String = "",
    val usageJson: String? = null,
    val finishReason: String? = null,
)

data class ToolResult(
    val callId: String,
    val name: String,
    val content: String,
    val isError: Boolean = false,
)

enum class AgentStepKind {
    MODEL,
    TOOL_CALL,
    APPROVAL,
    TOOL_RESULT,
    FINAL,
    ERROR,
}

data class AgentStep(
    val kind: AgentStepKind,
    val title: String,
    val detail: String,
)

enum class AgentStopReason {
    COMPLETED,
    MAX_STEPS,
    TRUNCATED,
    TOOL_NOT_FOUND,
    APPROVAL_DENIED,
    TOOL_ERROR,
    MODEL_ERROR,
    EMPTY_RESPONSE,
}

data class AgentResult(
    val finalAnswer: String?,
    val steps: List<AgentStep>,
    val stopReason: AgentStopReason,
    val leftoverSteers: List<String> = emptyList(),
)
