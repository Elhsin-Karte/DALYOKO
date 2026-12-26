package com.example.dalyoko.data

import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta

class AnthropicModelProvider(
    private val api: AnthropicApi,
    private val apiKey: String,
    private val model: String,
    private val thinking: String = "auto",
) : ModelProvider {
    init {
        normalizeThinkingMode(thinking)
    }

    override suspend fun complete(
        request: ModelRequest,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse = api.completeWithToolsStreaming(
        apiKey = apiKey,
        model = model,
        messages = request.messages,
        tools = request.tools,
        thinking = thinking,
        onDelta = onDelta,
    )
}
