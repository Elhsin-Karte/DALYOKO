package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolSpec
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class AnthropicApi(
    private val client: OkHttpClient = defaultHttpClient(),
    private val baseUrl: HttpUrl = "https://api.anthropic.com/".toHttpUrl(),
    private val budgetGate: com.example.dalyoko.data.budget.BudgetGate? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun listModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val request = baseRequest(ProviderBaseUrlValidator.endpointUrl(baseUrl, "v1/models"), apiKey)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.let {
                if (response.isSuccessful) HttpBodyLimits.readNonStreamStrict(it.source()) else HttpBodyLimits.readPreviewLimited(it.source())
            }.orEmpty()
            if (!response.isSuccessful) throw errorFor(response.code, body)
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw AnthropicApiException(response.code, "模型列表响应格式无法解析")
            root["data"]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty().mapNotNull { item ->
                runCatching { item.jsonObject["id"]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        }
    }

    suspend fun completeWithToolsStreaming(
        apiKey: String,
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        thinking: String = "auto",
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse = withContext(Dispatchers.IO) {
        val mode = normalizeThinkingMode(thinking)
        val budgetTokens = thinkingBudgetFor(mode)
        suspend fun executeHttp(maxTokensOverride: Int?): ModelResponse = run {
        val payload = buildRequestBody(model, messages, tools, mode, maxTokensOverride)
        val request = baseRequest(ProviderBaseUrlValidator.endpointUrl(baseUrl, "v1/messages"), apiKey)
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = client.newCall(request)
        try {
            coroutineScope {
                val cancellationWatcher = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            val body = response.body?.let { HttpBodyLimits.readPreviewLimited(it.source()) }.orEmpty()
                            throw errorFor(response.code, body)
                        }
                        val source = response.body?.source() ?: throw IOException("Empty streaming response")
                        val content = StringBuilder()
                        val reasoning = StringBuilder()
                        val toolBuilders = sortedMapOf<Int, ToolBlockAccumulator>()
                        // message_start.output_tokens is preliminary. Only a later delta can settle it.
                        val usageFields = mutableMapOf<String, JsonElement>()
                        var invalidUsage = false
                        fun collectUsage(raw: JsonElement?, finalDelta: Boolean) {
                            if (raw == null || raw is kotlinx.serialization.json.JsonNull) return
                            if (raw !is JsonObject) { invalidUsage = true; return }
                            for (key in listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "output_tokens")) {
                                if (!finalDelta && key == "output_tokens") continue
                                raw[key]?.let { usageFields[key] = it }
                            }
                        }
                        var stopReason: String? = null
                        var completed = false
                        val eventLines = mutableListOf<String>()

                        suspend fun dispatchEvent(): Boolean {
                            if (eventLines.isEmpty()) return false
                            val dataText = eventLines.filter { it.startsWith("data:") }
                                .joinToString("\n") { it.removePrefix("data:").trim() }
                            eventLines.clear()
                            if (dataText.isBlank()) return false
                            val obj = runCatching { json.parseToJsonElement(dataText).jsonObject }.getOrNull()
                                ?: throw AnthropicApiException(response.code, "流式响应格式无法解析")
                            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            currentCoroutineContext().ensureActive()
                            when (type) {
                                "ping", "content_block_stop" -> Unit
                                "message_start" -> {
                                    collectUsage(obj["message"]?.jsonObject?.get("usage"), finalDelta = false)
                                }
                                "content_block_start" -> {
                                    val index = obj["index"]?.jsonPrimitive?.intOrNull ?: 0
                                    val block = obj["content_block"]?.jsonObject
                                    when (block?.get("type")?.jsonPrimitive?.contentOrNull) {
                                        "text" -> block["text"]?.jsonPrimitive?.contentOrNull?.let {
                                            if (it.isNotEmpty()) {
                                                content.append(it)
                                                onDelta(ModelStreamDelta(content = it))
                                            }
                                        }
                                        "thinking" -> block["thinking"]?.jsonPrimitive?.contentOrNull?.let {
                                            if (it.isNotEmpty()) {
                                                reasoning.append(it)
                                                onDelta(ModelStreamDelta(reasoning = it))
                                            }
                                        }
                                        "tool_use" -> {
                                            val acc = toolBuilders.getOrPut(index) { ToolBlockAccumulator() }
                                            block["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { acc.id = it }
                                            block["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { acc.name = it }
                                            (block["input"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { acc.startInput = it }
                                            if (block.containsKey("input") && block["input"] !is JsonObject && block["input"] !is kotlinx.serialization.json.JsonNull) acc.rawNonObjectInput = block["input"].toString()
                                        }
                                    }
                                }
                                "content_block_delta" -> {
                                    val index = obj["index"]?.jsonPrimitive?.intOrNull ?: 0
                                    val delta = obj["delta"]?.jsonObject ?: JsonObject(emptyMap())
                                    when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                                        "text_delta" -> {
                                            val text = delta["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                            if (text.isNotEmpty()) {
                                                content.append(text)
                                                onDelta(ModelStreamDelta(content = text))
                                            }
                                        }
                                        "thinking_delta" -> {
                                            val text = delta["thinking"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                            if (text.isNotEmpty()) {
                                                reasoning.append(text)
                                                onDelta(ModelStreamDelta(reasoning = text))
                                            }
                                        }
                                        "input_json_delta" -> {
                                            val partial = delta["partial_json"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                            toolBuilders.getOrPut(index) { ToolBlockAccumulator() }.arguments.append(partial)
                                        }
                                    }
                                }
                                "message_delta" -> {
                                    val delta = obj["delta"]?.jsonObject
                                    delta?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let { stopReason = it }
                                    collectUsage(obj["usage"], finalDelta = true)
                                }
                                "message_stop" -> {
                                    completed = true
                                }
                                "error" -> {
                                    val msg = obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                                    throw AnthropicApiException(response.code, msg ?: "流式响应返回错误")
                                }
                            }
                            return completed
                        }

                        var eventBytesTotal = 0L
                        while (true) {
                            val line = HttpBodyLimits.readUtf8LineLimited(source) ?: break
                            if (line.isBlank()) {
                                eventBytesTotal = 0L
                                if (dispatchEvent()) break
                            } else {
                                eventBytesTotal += line.toByteArray(Charsets.UTF_8).size.toLong() + 2L
                                if (eventBytesTotal > HttpBodyLimits.MAX_SSE_EVENT_BYTES) {
                                    throw IOException("SSE 单事件累计超过安全上限，已中止流读取以防内存溢出")
                                }
                                eventLines.add(line)
                            }
                        }
                        if (!completed && eventLines.isNotEmpty()) dispatchEvent()

                        if (!completed) {
                            currentCoroutineContext().ensureActive()
                            throw AnthropicApiException(response.code, "流式连接在完成前关闭（缺少 message_stop）")
                        }

                        val usage = if (invalidUsage) null else com.example.dalyoko.data.budget.UsageParser.parseObject(JsonObject(usageFields))
                        val usageJson = usage?.let { counts ->
                            buildJsonObject {
                                put("input_tokens", counts.cacheMissTokens)
                                put("output_tokens", counts.outputTokens)
                                put("cache_read_input_tokens", counts.cacheHitTokens)
                                put("cache_creation_input_tokens", counts.cacheWriteTokens)
                                put("prompt_tokens", counts.totalInputTokens)
                                put("completion_tokens", counts.outputTokens)
                                put("total_tokens", counts.totalInputTokens + counts.outputTokens)
                            }.toString()
                        }

                        ModelResponse(
                            content = content.toString(),
                            toolCalls = toolBuilders.entries.map { (index, acc) -> acc.build(index) },
                            reasoningContent = reasoning.toString(),
                            usageJson = usageJson,
                            finishReason = stopReason,
                        )
                    }
                } finally {
                    cancellationWatcher.cancel()
                }
            }
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            throw failure
        }
        }
        val gate = budgetGate
        return@withContext if (gate != null) {
            gate.withAttempt(
                baseUrl = baseUrl.toString(),
                host = baseUrl.host,
                providerType = "ANTHROPIC",
                model = model,
                messages = messages,
                tools = tools,
                defaultMaxTokens = 0,
                minOutputTokens = (budgetTokens ?: 0) + 256,
                thinkingBudgetTokens = budgetTokens ?: 0,
                logicalRequestId = currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]?.meta?.logicalRequestId,
                parentAttemptId = currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]?.meta?.parentAttemptId,
                hasUnboundedInput = com.example.dalyoko.data.budget.InputEstimator.hasUnboundedInput(messages),
            ) { permit ->
                val resp = executeHttp(permit.maxTokens)
                com.example.dalyoko.data.budget.AttemptResult(resp, resp.usageJson, false)
            }
        } else {
            executeHttp(null)
        }
    }

    private fun baseRequest(url: HttpUrl, apiKey: String): Request.Builder = Request.Builder()
        .url(url)
        .header("x-api-key", apiKey)
        .header("anthropic-version", ANTHROPIC_VERSION)

    private fun buildRequestBody(
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        mode: String,
        maxTokensOverride: Int? = null,
    ): JsonObject {
        val budget = thinkingBudgetFor(mode)
        return buildJsonObject {
            put("model", model)
            put("max_tokens", maxTokensOverride ?: ((budget ?: 0) + 8192))
            put("stream", true)
            val systemText = messages.filter { it.role == AgentRole.SYSTEM }
                .joinToString("\n\n") { it.content }.trim()
            if (systemText.isNotEmpty()) put("system", systemText)

            val converted = messages.filter { it.role != AgentRole.SYSTEM }.mapNotNull { msg ->
                val role: String
                val blocks: List<JsonObject>
                when (msg.role) {
                    AgentRole.SYSTEM -> return@mapNotNull null
                    AgentRole.TOOL -> {
                        role = "user"
                        blocks = listOf(buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", msg.toolCallId.orEmpty())
                            put("content", msg.content)
                            if (msg.toolIsError ?: msg.content.startsWith("ERROR:")) put("is_error", true)
                        })
                    }
                    AgentRole.USER -> {
                        role = "user"
                        blocks = userBlocks(msg)
                    }
                    AgentRole.ASSISTANT -> {
                        role = "assistant"
                        val list = mutableListOf<JsonObject>()
                        if (msg.content.isNotBlank()) {
                            list.add(buildJsonObject { put("type", "text"); put("text", msg.content) })
                        }
                        msg.toolCalls.forEach { call ->
                            val input = runCatching {
                                json.parseToJsonElement(call.argumentsJson).jsonObject
                            }.getOrElse { buildJsonObject { } }
                            list.add(buildJsonObject {
                                put("type", "tool_use")
                                put("id", call.id)
                                put("name", call.name)
                                put("input", input)
                            })
                        }
                        blocks = list
                    }
                }
                if (blocks.isEmpty()) null else (role to blocks)
            }

            val merged = mutableListOf<Pair<String, MutableList<JsonObject>>>()
            for ((role, blocks) in converted) {
                if (merged.isNotEmpty() && merged.last().first == role) {
                    merged.last().second.addAll(blocks)
                } else {
                    merged.add(role to blocks.toMutableList())
                }
            }
            put("messages", buildJsonArray {
                merged.forEach { (role, blocks) ->
                    val ordered = if (role == "user") {
                        blocks.sortedBy { if (it["type"]?.jsonPrimitive?.contentOrNull == "tool_result") 0 else 1 }
                    } else blocks
                    if (ordered.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", role)
                            put("content", JsonArray(ordered))
                        })
                    }
                }
            })

            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    tools.forEach { spec ->
                        add(buildJsonObject {
                            put("name", spec.name)
                            put("description", spec.description)
                            val schema = runCatching { json.parseToJsonElement(spec.parametersJson).jsonObject }.getOrNull()
                            put("input_schema", schema ?: buildJsonObject { put("type", "object") })
                        })
                    }
                })
                putJsonObject("tool_choice") { put("type", "auto") }
            }
            if (budget != null) {
                putJsonObject("thinking") {
                    put("type", "enabled")
                    put("budget_tokens", budget)
                }
            }
        }
    }

    private fun userBlocks(msg: AgentMessage): List<JsonObject> {
        val blocks = msg.contentBlocks ?: return if (msg.content.isNotBlank()) {
            listOf(buildJsonObject { put("type", "text"); put("text", msg.content) })
        } else emptyList()
        val out = mutableListOf<JsonObject>()
        blocks.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> {
                    val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (text.isNotBlank()) out.add(buildJsonObject { put("type", "text"); put("text", text) })
                }
                "image_url" -> {
                    val url = obj["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (url.startsWith("data:")) {
                        val meta = url.substringAfter("data:").substringBefore(";")
                        val data = url.substringAfter("base64,", "")
                        if (meta.isNotBlank() && data.isNotBlank()) {
                            out.add(buildJsonObject {
                                put("type", "image")
                                putJsonObject("source") {
                                    put("type", "base64")
                                    put("media_type", meta)
                                    put("data", data)
                                }
                            })
                        }
                    }
                }
            }
        }
        return out
    }

    private fun errorFor(statusCode: Int, body: String): AnthropicApiException {
        val apiMessage = runCatching {
            json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        val message = apiMessage?.takeIf { it.isNotBlank() }
            ?: body.take(500).ifBlank { "HTTP $statusCode" }
        return AnthropicApiException(statusCode, message)
    }

    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        private fun thinkingBudgetFor(mode: String): Int? = when (mode) {
            "low" -> 2048
            "medium" -> 8192
            "high" -> 16384
            else -> null
        }

        private class ToolBlockAccumulator {
            var id: String? = null
            var name: String = ""
            val arguments = StringBuilder()
            var startInput: JsonObject? = null
            var rawNonObjectInput: String? = null

            fun build(index: Int): ToolCall {
                val raw = when {
                    arguments.isNotBlank() -> arguments.toString()
                    rawNonObjectInput != null -> rawNonObjectInput!!
                    else -> startInput?.toString() ?: "{}"
                }
                val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
                val obj = parsed as? JsonObject
                val err = when {
                    obj != null -> null
                    parsed == null -> "工具参数 JSON 解析失败（可能被截断或格式损坏），已拒绝执行"
                    else -> "工具参数必须是 JSON 对象（非数组/null/标量），已拒绝执行"
                }
                return ToolCall(
                    id = id?.takeIf { it.isNotBlank() } ?: "toolu_stream_$index",
                    name = name.ifBlank { "unknown_tool" },
                    argumentsJson = if (obj != null) obj.toString() else raw,
                    argumentsError = err,
                )
            }
        }
    }
}

class AnthropicApiException(
    val statusCode: Int,
    message: String,
) : Exception(redactSecrets(message))
