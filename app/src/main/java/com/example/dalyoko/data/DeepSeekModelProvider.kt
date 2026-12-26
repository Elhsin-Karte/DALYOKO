package com.example.dalyoko.data

import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta

class DeepSeekModelProvider(
    private val api: DeepSeekApi,
    private val apiKey: String,
    private val model: String,
    private val thinking: String = DEFAULT_THINKING,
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

    companion object {
        const val DEFAULT_THINKING = "auto"
    }
}
