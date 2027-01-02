package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolSpec
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

enum class WireDialect { DEEPSEEK, OPENAI_COMPAT }

class DeepSeekApi(
    private val client: OkHttpClient = defaultHttpClient(),
    private val baseUrl: HttpUrl = "https://api.deepseek.com/".toHttpUrl(),
    private val dialect: WireDialect = WireDialect.DEEPSEEK,
    private val budgetGate: com.example.dalyoko.data.budget.BudgetGate? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    suspend fun listModels(apiKey: String): List<String> {
        val request = Request.Builder()
            .url(ProviderBaseUrlValidator.endpointUrl(baseUrl, "models"))
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        val body = execute(request)
        return json.decodeFromString<ModelsResponse>(body).data.map { it.id }.filter { it.isNotBlank() }
    }

    suspend fun chat(apiKey: String, model: String, prompt: String): ChatResult {
        val payload = json.encodeToString(
            ChatRequest(
                model = model,
                messages = listOf(ChatMessage(role = "user", content = prompt)),
            ),
        )
        val request = Request.Builder()
            .url(chatCompletionsUrl())
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = execute(request)
        val response = json.decodeFromString<ChatResponse>(body)
        throwIfErrorResponse(response)
        val choice = response.choices.firstOrNull()
        throwIfFailedFinish(choice)
        return ChatResult(
            content = choice?.message?.content.orEmpty(),
            reasoningContent = choice?.message?.reasoningContent.orEmpty(),
        )
    }

    suspend fun completeWithTools(
        apiKey: String,
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        thinking: String = "auto",
    ): ModelResponse {
        val thinkingMode = normalizeThinkingMode(thinking)
        val toolDefinitions = tools.map { it.toToolDefinition() }
        val payload = json.encodeToString(
            ToolChatRequest(
                model = model,
                messages = messages.map { it.toToolChatMessage(dialect) },
                tools = toolDefinitions.takeIf { it.isNotEmpty() },
                toolChoice = if (toolDefinitions.isEmpty()) null else "auto",
                thinking = if (dialect == WireDialect.OPENAI_COMPAT) null else thinkingConfigFor(thinkingMode),
                reasoningEffort = reasoningEffortFor(thinkingMode),
            ),
        )
        val request = Request.Builder()
            .url(chatCompletionsUrl())
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = execute(request)
        val response = json.decodeFromString<ChatResponse>(body)
        throwIfErrorResponse(response)
        val choice = response.choices.firstOrNull()
        throwIfFailedFinish(choice)
        val message = choice?.message
        return ModelResponse(
            content = message?.content.orEmpty(),
            toolCalls = message?.toolCalls.orEmpty().map { call ->
                ToolCall(
                    id = call.id,
                    name = call.function.name,
                    argumentsJson = call.function.arguments,
                )
            },
            reasoningContent = message?.reasoningContent.orEmpty(),
            usageJson = response.usage?.toString(),
            finishReason = choice?.finishReason,
        )
    }

    suspend fun completeWithToolsStreaming(
        apiKey: String,
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        thinking: String = "auto",
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse = withContext(Dispatchers.IO) {
        val thinkingMode = normalizeThinkingMode(thinking)
        val toolDefinitions = tools.map { it.toToolDefinition() }
        val logicalRequestId = currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]?.meta?.logicalRequestId ?: java.util.UUID.randomUUID().toString()
        var firstAttemptId: String? = null
        suspend fun attempt(includeStreamOptions: Boolean, parentAttemptId: String? = null): Pair<ModelResponse?, Boolean> {
            suspend fun doHttp(maxTokens: Int?): Pair<ModelResponse?, Boolean> {
            val payload = json.encodeToString(
                ToolChatRequest(
                    model = model,
                    messages = messages.map { it.toToolChatMessage(dialect) },
                    tools = toolDefinitions.takeIf { it.isNotEmpty() },
                    toolChoice = if (toolDefinitions.isEmpty()) null else "auto",
                    thinking = if (dialect == WireDialect.OPENAI_COMPAT) null else thinkingConfigFor(thinkingMode),
                    reasoningEffort = reasoningEffortFor(thinkingMode),
                    stream = true,
                    streamOptions = if (includeStreamOptions) StreamOptions(includeUsage = true) else null,
                    maxTokens = maxTokens,
                ),
            )
            val request = Request.Builder()
                .url(chatCompletionsUrl())
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = client.newCall(request)
            try {
                return coroutineScope {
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
                                if (dialect == WireDialect.OPENAI_COMPAT && includeStreamOptions && response.code == 400 &&
                                    STREAM_OPTIONS_ERROR_REGEX.containsMatchIn(body)
                                ) {
                                    return@use (null to true)
                                }
                                throw errorFor(response.code, body)
                            }
                            val source = response.body?.source()
                                ?: throw IOException("Empty streaming response")
                            val content = StringBuilder()
                            val reasoning = StringBuilder()
                            val toolBuilders = LinkedHashMap<String, StreamingToolCallAccumulator>()
                            var lastTouchedSlotKey: String? = null
                            val slotKeyByIndex = HashMap<Int, String>()
                            val slotKeyById = HashMap<String, String>()
                            var batchSlotConflictOrAmbiguity = false
                            var usage: JsonObject? = null
                            var completed = false
                            var sawFinishReason: String? = null

                            val eventDataLines = mutableListOf<String>()
                            var eventDataBytes = 0L
                            var stopLoop = false

                            suspend fun dispatchDataEvent(): Boolean {
                                if (eventDataLines.isEmpty()) return false
                                val data = eventDataLines.joinToString("\n")
                                eventDataLines.clear()
                                eventDataBytes = 0L
                                if (data == "[DONE]") {
                                    completed = true
                                    return true
                                }
                                val chunk = runCatching {
                                    json.decodeFromString<StreamChunk>(data)
                                }.getOrNull()
                                if (chunk == null) {
                                    currentCoroutineContext().ensureActive()
                                    throw DeepSeekApiException(response.code, "流式响应格式无法解析")
                                }
                                chunk.error?.let { error ->
                                    currentCoroutineContext().ensureActive()
                                    throw DeepSeekApiException(
                                        response.code,
                                        error.message?.takeIf { it.isNotBlank() } ?: "流式响应返回错误",
                                    )
                                }
                                chunk.usage?.let { usage = it }
                                val choice = chunk.choices.firstOrNull()
                                if (choice?.finishReason != null) sawFinishReason = choice.finishReason
                                val failureReason = failedFinishReason(choice?.finishReason)
                                if (failureReason != null) {
                                    currentCoroutineContext().ensureActive()
                                    throw DeepSeekApiException(
                                        response.code,
                                        "流式响应未正常完成：$failureReason",
                                    )
                                }
                                val delta = choice?.delta ?: return false

                                val contentDelta = delta.content.orEmpty()
                                val reasoningDelta = delta.reasoningContent.orEmpty()
                                if (contentDelta.isNotEmpty()) content.append(contentDelta)
                                if (reasoningDelta.isNotEmpty()) reasoning.append(reasoningDelta)
                                if (contentDelta.isNotEmpty() || reasoningDelta.isNotEmpty()) {
                                    onDelta(
                                        ModelStreamDelta(
                                            content = contentDelta,
                                            reasoning = reasoningDelta,
                                        ),
                                    )
                                }

                                delta.toolCalls?.forEach { fragment ->
                                    val fragIdx = fragment.index
                                    val fragId = fragment.id?.takeIf { it.isNotBlank() }
                                    val slotKey: String? = when {
                                        fragIdx != null && fragId != null -> {
                                            val byIdx = slotKeyByIndex[fragIdx]
                                            val byId = slotKeyById[fragId]
                                            val key = when {
                                                byIdx != null && byId != null && byIdx != byId -> null
                                                byIdx != null -> byIdx
                                                byId != null -> byId
                                                else -> "idx:$fragIdx"
                                            }
                                            if (key != null) {
                                                slotKeyByIndex[fragIdx] = key
                                                slotKeyById[fragId] = key
                                            }
                                            key
                                        }
                                        fragIdx != null -> slotKeyByIndex.getOrPut(fragIdx) { "idx:$fragIdx" }
                                        fragId != null -> slotKeyById.getOrPut(fragId) { "id:$fragId" }
                                        else -> {
                                            val unfinishedCount = toolBuilders.values.count { !it.isCompleteJsonObjectFast() }
                                            if (unfinishedCount > 1) {
                                                null
                                            } else {
                                                val lastKey = lastTouchedSlotKey
                                                val argHead = fragment.function?.arguments.orEmpty().trimStart()
                                                val isContinuationFragment = fragment.function?.name.isNullOrBlank() && !argHead.startsWith("{")
                                                val onlyUnfinishedKey = if (unfinishedCount == 1) {
                                                    toolBuilders.entries.firstOrNull { !it.value.isCompleteJsonObjectFast() }?.key
                                                } else null
                                                if (unfinishedCount == 1 && isContinuationFragment && onlyUnfinishedKey != null) {
                                                    onlyUnfinishedKey
                                                } else {
                                                    val lastAcc = lastKey?.let { toolBuilders[it] }
                                                    val startsFreshCall = lastAcc != null && (
                                                        (!fragment.function?.name.isNullOrBlank() && lastAcc.hasNonBlankName()) ||
                                                            (argHead.startsWith("{") && lastAcc.isCompleteJsonObjectFast())
                                                    )
                                                    if (startsFreshCall) "auto:${toolBuilders.size}" else (lastKey ?: "auto:0")
                                                }
                                            }
                                        }
                                    }
                                    if (slotKey == null) {
                                        batchSlotConflictOrAmbiguity = true
                                    } else {
                                        val acc = toolBuilders.getOrPut(slotKey) { StreamingToolCallAccumulator() }
                                        acc.append(fragment)
                                        lastTouchedSlotKey = slotKey
                                    }
                                }
                                return false
                            }

                            while (!stopLoop) {
                                val line = HttpBodyLimits.readUtf8LineLimited(source) ?: break
                                if (line.isEmpty()) {
                                    if (dispatchDataEvent()) stopLoop = true
                                    continue
                                }
                                val trimmedStart = line.trimStart()
                                if (trimmedStart.startsWith(":")) continue
                                if (!trimmedStart.startsWith("data:")) continue
                                eventDataBytes += line.toByteArray(Charsets.UTF_8).size.toLong() + 1L
                                if (eventDataBytes > HttpBodyLimits.MAX_SSE_EVENT_BYTES) {
                                    throw IOException("SSE 单事件累计超过安全上限，已中止流读取以防内存溢出")
                                }
                                val payload = trimmedStart.removePrefix("data:").trim()
                                if (payload.isNotEmpty()) eventDataLines.add(payload)
                            }
                            if (!stopLoop && eventDataLines.isNotEmpty()) dispatchDataEvent()

                            val eofTolerated = dialect == WireDialect.OPENAI_COMPAT &&
                                sawFinishReason != null && failedFinishReason(sawFinishReason) == null
                            if (!completed && !eofTolerated) {
                                currentCoroutineContext().ensureActive()
                                throw DeepSeekApiException(response.code, "流式连接在完成前关闭")
                            }

                            ModelResponse(
                                content = content.toString(),
                                toolCalls = toolBuilders.values.mapIndexed { index, accumulator ->
                                    val built = accumulator.build(index)
                                    if (batchSlotConflictOrAmbiguity) built.copy(
                                        argumentsError = "流式工具调用存在归属不明的匿名交错续片或冲突的 index/id 映射，已整批拒绝执行以防参数串接",
                                    ) else built
                                },
                                reasoningContent = reasoning.toString(),
                                usageJson = usage?.toString(),
                                finishReason = sawFinishReason,
                            ) to false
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
            return if (gate != null) {
                var permitAttemptId: String? = null
                val result = gate.withAttempt(
                    baseUrl = baseUrl.toString(),
                    host = baseUrl.host,
                    providerType = if (dialect == WireDialect.DEEPSEEK) "DEEPSEEK" else "OPENAI_COMPAT",
                    model = model,
                    messages = messages,
                    tools = tools,
                    defaultMaxTokens = 0,
                    minOutputTokens = 64,
                    logicalRequestId = logicalRequestId,
                    parentAttemptId = parentAttemptId,
                    kindOverride = if (includeStreamOptions) null else com.example.dalyoko.data.budget.AttemptKinds.COMPAT_RETRY,
                    hasUnboundedInput = com.example.dalyoko.data.budget.InputEstimator.hasUnboundedInput(messages),
                ) { permit ->
                    permitAttemptId = permit.attemptId
                    val pair = doHttp(permit.maxTokens)
                    com.example.dalyoko.data.budget.AttemptResult(pair, pair.first?.usageJson, pair.second)
                }
                if (includeStreamOptions) firstAttemptId = permitAttemptId
                result
            } else {
                doHttp(null)
            }
        }

        val first = attempt(true)
        return@withContext if (first.second) {
            attempt(false, firstAttemptId).first ?: throw DeepSeekApiException(400, "流式请求失败")
        } else {
            first.first ?: throw DeepSeekApiException(400, "流式请求失败")
        }
    }

    /**
     * Uploads an attachment through the Files API (`POST /files`) with a
     * multipart/form-data body and returns the remote file id.
     *
     * The purpose is derived from the file name: PDF, Word and PowerPoint
     * documents use `text_recognition`; images, plain text, spreadsheets,
     * ebooks and other data files use `user_data`. The `purpose` form field is
     * always sent before `file`, as the API requires.
     *
     * Cancelling the calling coroutine cancels the in-flight upload and
     * rethrows the cancellation instead of waiting for the request timeout.
     */
    suspend fun uploadDocument(apiKey: String, file: File, fileName: String): String {
        require(file.isFile) { "文件不存在：$fileName" }
        budgetGate?.precheckUnboundedAttachments(
            poolKey = currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]?.meta?.poolKey ?: "unscoped",
            count = 1,
            label = "文档《$fileName》",
        )
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("purpose", uploadPurpose(fileName))
            .addFormDataPart("file", fileName, file.asRequestBody(uploadMediaType(fileName)))
            .build()
        val request = Request.Builder()
            .url(ProviderBaseUrlValidator.endpointUrl(baseUrl, "files"))
            .header("Authorization", "Bearer $apiKey")
            .post(multipart)
            .build()
        val uploadClient = client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(10, TimeUnit.MINUTES)
            .callTimeout(10, TimeUnit.MINUTES)
            .build()
        val (statusCode, body) = executeRaw(request, uploadClient)
        if (statusCode !in 200..299) {
            throw errorFor(statusCode, body)
        }
        val uploaded = runCatching {
            json.decodeFromString<FileUploadResponse>(body)
        }.getOrNull()
        val id = uploaded?.id.orEmpty()
        if (id.isBlank()) {
            throw DeepSeekApiException(statusCode, "文件上传响应缺少文件 ID")
        }
        return id
    }

    private fun chatCompletionsUrl() = ProviderBaseUrlValidator.endpointUrl(baseUrl, "chat/completions")

    private suspend fun executeRaw(
        request: Request,
        httpClient: OkHttpClient,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val call = httpClient.newCall(request)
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
                    val body = response.body?.let {
                        val src = it.source()
                        if (response.isSuccessful) HttpBodyLimits.readNonStreamStrict(src) else HttpBodyLimits.readPreviewLimited(src)
                    }.orEmpty()
                    response.code to body
                }
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                throw failure
            } finally {
                cancellationWatcher.cancel()
            }
        }
    }

    private suspend fun execute(request: Request): String {
        val (statusCode, body) = executeRaw(request, client)
        if (statusCode !in 200..299) {
            throw errorFor(statusCode, body)
        }
        return body
    }

    private fun errorFor(statusCode: Int, body: String): DeepSeekApiException {
        val apiMessage = runCatching {
            json.decodeFromString<ErrorResponse>(body).error?.message
        }.getOrNull()
        val message = apiMessage?.takeIf { it.isNotBlank() }
            ?: body.take(500).ifBlank { "HTTP $statusCode" }
        return DeepSeekApiException(statusCode, redactSecrets(message))
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val STREAM_OPTIONS_ERROR_REGEX =
            Regex("(?i)stream_options|include_usage")

        /**
         * Default client for chat and model calls. SSE streams can legitimately run longer than any
         * fixed total-call budget, so the total `callTimeout` cap is disabled (0). Stalled
         * connections are still bounded by the connect timeout and the idle
         * read timeout between network reads. [uploadDocument] applies its own 10-minute total cap.
         */
        internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}

private const val HTTP_OK = 200

private val FAILURE_FINISH_REASONS: Set<String> =
    setOf("aborted", "content_filter", "insufficient_system_resource")

private val THINKING_MODES: Set<String> = setOf("auto", "off", "low", "medium", "high")

private fun failedFinishReason(finishReason: String?): String? =
    finishReason?.takeIf { it in FAILURE_FINISH_REASONS }

private fun throwIfFailedFinish(choice: ChatChoice?) {
    val reason = failedFinishReason(choice?.finishReason) ?: return
    throw DeepSeekApiException(HTTP_OK, "响应未正常完成：$reason")
}

private fun throwIfErrorResponse(response: ChatResponse) {
    val error = response.error ?: return
    throw DeepSeekApiException(
        HTTP_OK,
        error.message?.takeIf { it.isNotBlank() } ?: "响应返回错误",
    )
}

internal fun normalizeThinkingMode(value: String): String {
    val mode = value.trim().lowercase()
    require(mode in THINKING_MODES) {
        "Unknown thinking mode '$value'; expected auto, off, low, medium or high"
    }
    return mode
}

private fun thinkingConfigFor(mode: String): ThinkingConfig? = when (mode) {
    "auto" -> null
    "off" -> ThinkingConfig("disabled")
    else -> ThinkingConfig("enabled")
}

private fun reasoningEffortFor(mode: String): String? = when (mode) {
    "low", "medium", "high" -> mode
    else -> null
}

private fun uploadPurpose(fileName: String): String = when (fileExtension(fileName)) {
    "pdf", "doc", "docx", "ppt", "pptx" -> "text_recognition"
    else -> "user_data"
}

private fun uploadMediaType(fileName: String): MediaType? {
    val mime = when (fileExtension(fileName)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "tif", "tiff" -> "image/tiff"
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "epub" -> "application/epub+zip"
        else -> null
    }
    return mime?.toMediaTypeOrNull()
}

private fun fileExtension(fileName: String): String =
    fileName.substringAfterLast('.', "").lowercase()

fun AgentMessage.toToolChatMessage(dialect: WireDialect = WireDialect.DEEPSEEK): ToolChatMessage = when (role) {
    AgentRole.SYSTEM -> ToolChatMessage(
        role = "system",
        content = requestContent(),
    )

    AgentRole.USER -> ToolChatMessage(
        role = "user",
        content = requestContent(),
    )

    AgentRole.ASSISTANT -> ToolChatMessage(
        role = "assistant",
        content = requestContent(),
        reasoningContent = if (dialect == WireDialect.DEEPSEEK) reasoningContent.takeIf { it.isNotBlank() } else null,
        toolCalls = toolCalls.takeIf { it.isNotEmpty() }?.map { call ->
            ToolCallPayload(
                id = call.id,
                function = ToolFunctionPayload(
                    name = call.name,
                    arguments = call.argumentsJson,
                ),
            )
        },
    )

    AgentRole.TOOL -> ToolChatMessage(
        role = "tool",
        content = requestContent(),
        toolCallId = toolCallId,
    )
}

private fun AgentMessage.requestContent(): JsonElement = contentBlocks ?: JsonPrimitive(content)

private fun ToolSpec.toToolDefinition(): ToolDefinition = ToolDefinition(
    function = ToolDefinitionFunction(
        name = name,
        description = description,
        parameters = Json.parseToJsonElement(parametersJson),
    ),
)

data class ChatResult(
    val content: String,
    val reasoningContent: String,
)

class DeepSeekApiException(
    val statusCode: Int,
    message: String,
) : Exception(redactSecrets(message))

@Serializable
private data class ModelsResponse(
    val data: List<ModelInfo> = emptyList(),
)

@Serializable
private data class ModelInfo(
    val id: String = "",
)

@Serializable
private data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val stream: Boolean = false,
    @SerialName("max_tokens")
    val maxTokens: Int = 64,
)

@Serializable
private data class ChatMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class ToolChatRequest(
    val model: String,
    val messages: List<ToolChatMessage>,
    val tools: List<ToolDefinition>? = null,
    @SerialName("tool_choice")
    val toolChoice: String? = null,
    val thinking: ThinkingConfig? = null,
    @SerialName("reasoning_effort")
    val reasoningEffort: String? = null,
    val stream: Boolean = false,
    @SerialName("stream_options")
    val streamOptions: StreamOptions? = null,
    @SerialName("max_tokens")
    val maxTokens: Int? = null,
)

@Serializable
private data class ThinkingConfig(
    val type: String,
)

@Serializable
private data class StreamOptions(
    @SerialName("include_usage")
    val includeUsage: Boolean = true,
)

@Serializable
private data class FileUploadResponse(
    val id: String = "",
)

@Serializable
data class ToolChatMessage(
    val role: String,
    val content: JsonElement = JsonPrimitive(""),
    @SerialName("reasoning_content")
    val reasoningContent: String? = null,
    @SerialName("tool_calls")
    val toolCalls: List<ToolCallPayload>? = null,
    @SerialName("tool_call_id")
    val toolCallId: String? = null,
) {
    constructor(
        role: String,
        content: String,
        reasoningContent: String? = null,
        toolCalls: List<ToolCallPayload>? = null,
        toolCallId: String? = null,
    ) : this(
        role = role,
        content = JsonPrimitive(content),
        reasoningContent = reasoningContent,
        toolCalls = toolCalls,
        toolCallId = toolCallId,
    )
}

@Serializable
data class ToolCallPayload(
    val id: String,
    val type: String = "function",
    val function: ToolFunctionPayload,
)

@Serializable
data class ToolFunctionPayload(
    val name: String,
    val arguments: String,
)

@Serializable
private data class ToolDefinition(
    val type: String = "function",
    val function: ToolDefinitionFunction,
)

@Serializable
private data class ToolDefinitionFunction(
    val name: String,
    val description: String,
    val parameters: JsonElement,
)

@Serializable
private data class ChatResponse(
    val choices: List<ChatChoice> = emptyList(),
    val usage: JsonObject? = null,
    val error: ApiError? = null,
)

@Serializable
private data class ChatChoice(
    val message: ChatResponseMessage = ChatResponseMessage(),
    @SerialName("finish_reason")
    val finishReason: String? = null,
)

@Serializable
private data class ChatResponseMessage(
    val content: String? = null,
    @SerialName("reasoning_content")
    val reasoningContent: String? = null,
    @SerialName("tool_calls")
    val toolCalls: List<ToolCallPayload>? = null,
)

@Serializable
private data class StreamChunk(
    val choices: List<StreamChoice> = emptyList(),
    val usage: JsonObject? = null,
    val error: ApiError? = null,
)

@Serializable
private data class StreamChoice(
    val delta: StreamDelta = StreamDelta(),
    @SerialName("finish_reason")
    val finishReason: String? = null,
)

@Serializable
private data class StreamDelta(
    val content: String? = null,
    @SerialName("reasoning_content")
    val reasoningContent: String? = null,
    @SerialName("tool_calls")
    val toolCalls: List<StreamToolCallDelta>? = null,
)

@Serializable
private data class StreamToolCallDelta(
    val index: Int? = null,
    val id: String? = null,
    val function: StreamFunctionDelta? = null,
)

@Serializable
private data class StreamFunctionDelta(
    val name: String? = null,
    val arguments: String? = null,
)

private class StreamingToolCallAccumulator {
    private var id: String? = null
    private var name: String = ""
    private val arguments = StringBuilder()
    private var conflictError: String? = null
    private var objDepth = 0
    private var inString = false
    private var escaped = false
    private var startedObject = false
    private var completeObject = false

    fun append(fragment: StreamToolCallDelta) {
        val fid = fragment.id?.takeIf { it.isNotBlank() }
        if (id.isNullOrBlank() && fid != null) {
            id = fid
        } else if (id != null && fid != null && id != fid) {
            conflictError = "流式工具槽位出现冲突的 call id（$id 与 $fid），已拒绝合并执行"
        }
        val fn = fragment.function?.name?.takeIf { it.isNotBlank() }
        if (name.isBlank() && fn != null) {
            name = fn
        } else if (name.isNotBlank() && fn != null && name != fn) {
            conflictError = "流式工具槽位出现冲突的工具名（$name 与 $fn），已拒绝合并执行"
        }
        val piece = fragment.function?.arguments.orEmpty()
        arguments.append(piece)
        trackIncrementalObjectState(piece)
    }

    private fun trackIncrementalObjectState(piece: String) {
        var i = 0
        while (i < piece.length) {
            val ch = piece[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> {
                        objDepth++
                        startedObject = true
                    }
                    '}' -> {
                        if (objDepth > 0) objDepth--
                        if (startedObject && objDepth == 0) completeObject = true
                    }
                }
            }
            i++
        }
    }

    fun hasNonBlankName(): Boolean = name.isNotBlank()

    fun isCompleteJsonObjectFast(): Boolean = completeObject && objDepth == 0 && !inString

    fun build(index: Int): ToolCall {
        val raw = arguments.toString().ifBlank { "{}" }
        val validObj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val err = conflictError ?: if (validObj != null) null else "流式工具参数不是合法 JSON 对象（可能被截断），已拒绝执行"
        return ToolCall(
            id = id?.takeIf { it.isNotBlank() } ?: "stream_call_$index",
            name = name.ifBlank { "unknown_tool" },
            argumentsJson = if (validObj != null) validObj.toString() else raw,
            argumentsError = err,
        )
    }
}

@Serializable
private data class ErrorResponse(
    val error: ApiError? = null,
)

@Serializable
private data class ApiError(
    val message: String? = null,
)
