package com.example.dalyoko.harness

data class ModelStreamDelta(
    val content: String = "",
    val reasoning: String = "",
)

interface ModelProvider {
    suspend fun complete(
        request: ModelRequest,
        onDelta: suspend (ModelStreamDelta) -> Unit = {},
    ): ModelResponse
}

fun interface ApprovalHandler {
    suspend fun approve(call: ToolCall, spec: ToolSpec): Boolean
}

interface Tool {
    val spec: ToolSpec

    suspend fun execute(argumentsJson: String): String
}

class ToolRegistry(tools: List<Tool>) {
    private val toolsByName = tools.associateBy { it.spec.name }

    fun specs(): List<ToolSpec> = toolsByName.values.map { it.spec }

    fun find(name: String): Tool? = toolsByName[name]
}
