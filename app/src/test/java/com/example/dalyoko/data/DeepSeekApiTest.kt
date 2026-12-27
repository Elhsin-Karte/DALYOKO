package com.example.dalyoko.data

import com.example.dalyoko.harness.AgentEngine
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.AgentStepKind
import com.example.dalyoko.harness.AgentStopReason
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.Tool
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolRegistry
import com.example.dalyoko.harness.ToolSpec
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeepSeekApiTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var api: DeepSeekApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = DeepSeekApi(
            client = OkHttpClient(),
            baseUrl = server.url("/"),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fullToolCatalogSerializesAndSendsHttpRequest() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"好的\"},\"finish_reason\":null}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        val subagentSpec = com.example.dalyoko.harness.SubagentTaskTool(
            providerFactory = { error("not used") },
            childTools = emptyList(),
        ).spec
        val specs = com.example.dalyoko.harness.ToolCatalog.tools.map { it.spec } + subagentSpec

        val result = api.completeWithToolsStreaming(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "写一个自我介绍 导出到txt里面")),
            tools = specs,
            onDelta = {},
        )

        assertEquals("好的", result.content)
        assertEquals(1, server.requestCount)
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val sentTools = body.getValue("tools").jsonArray
        assertEquals(specs.size, sentTools.size)
        val askTool = sentTools.map { it.jsonObject.getValue("function").jsonObject }
            .first { it.getValue("name").jsonPrimitive.content == "ask_user_question" }
        val questions = askTool.getValue("parameters").jsonObject
            .getValue("properties").jsonObject.getValue("questions").jsonObject
        assertEquals("array", questions.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun listModelsSendsBearerTokenAndParsesIds() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"object":"list","data":[{"id":"deepseek-flash"},{"id":"deepseek-v4-pro"}]}""",
                ),
        )

        val models = api.listModels("sk-test")

        val request = server.takeRequest()
        assertEquals("/models", request.path)
        assertEquals("Bearer sk-test", request.getHeader("Authorization"))
        assertEquals(listOf("deepseek-flash", "deepseek-v4-pro"), models)
    }

    @Test
    fun chatSendsPostAndParsesContent() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"OK","reasoning_content":"thinking"}}]}""",
                ),
        )

        val reply = api.chat("sk-test", "deepseek-flash", "hi")

        val request = server.takeRequest()
        assertEquals("/chat/completions", request.path)
        assertEquals("POST", request.method)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"model\":\"deepseek-flash\""))
        assertTrue(body.contains("\"stream\":false"))
        assertEquals("OK", reply.content)
        assertEquals("thinking", reply.reasoningContent)
    }

    @Test
    fun completeWithToolsMapsHistoryAndParsesToolCalls() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"choices":[{"message":{"content":"","reasoning_content":"plan","tool_calls":[{"id":"call_1","type":"function","function":{"name":"demo_echo","arguments":"{\"text\":\"hi\"}"}}]}}]}""",
                ),
        )

        val result = api.completeWithTools(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(
                AgentMessage(AgentRole.USER, "hi"),
                AgentMessage(
                    role = AgentRole.ASSISTANT,
                    content = "",
                    toolCalls = listOf(ToolCall("old_call", "demo_echo", "{}")),
                    reasoningContent = "previous thought",
                ),
                AgentMessage(AgentRole.TOOL, "echo:{}", toolCallId = "old_call"),
            ),
            tools = listOf(
                ToolSpec(
                    name = "demo_echo",
                    description = "Echo text",
                    parametersJson = """{"type":"object"}""",
                ),
            ),
        )

        val request = server.takeRequest()
        assertEquals("/chat/completions", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"tools\""))
        assertTrue(body.contains("\"tool_choice\":\"auto\""))
        assertTrue(body.contains("\"reasoning_content\":\"previous thought\""))
        assertTrue(body.contains("\"tool_call_id\":\"old_call\""))

        assertEquals("plan", result.reasoningContent)
        assertEquals("call_1", result.toolCalls.single().id)
        assertEquals("demo_echo", result.toolCalls.single().name)
        assertEquals("""{"text":"hi"}""", result.toolCalls.single().argumentsJson)
    }

    @Test
    fun streamingParsesReasoningContentAndToolCallFragments() = runBlocking {
        val events = listOf(
            """data: {"choices":[{"delta":{"reasoning_content":"think"}}]}""",
            """data: {"choices":[{"delta":{"content":"Hel"}}]}""",
            """data: {"choices":[{"delta":{"content":"lo"}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"demo_echo","arguments":""}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"text\":\"hi\"}"}}]}}]}""",
            "data: [DONE]",
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(events.joinToString("\n\n")),
        )
        val deltas = mutableListOf<ModelStreamDelta>()

        val result = api.completeWithToolsStreaming(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = listOf(
                ToolSpec(
                    name = "demo_echo",
                    description = "Echo text",
                    parametersJson = """{"type":"object"}""",
                ),
            ),
            onDelta = { deltas += it },
        )

        val request = server.takeRequest()
        assertTrue(request.body.readUtf8().contains("\"stream\":true"))
        assertEquals("Hello", result.content)
        assertEquals("think", result.reasoningContent)
        assertEquals("call_1", result.toolCalls.single().id)
        assertEquals("demo_echo", result.toolCalls.single().name)
        assertEquals("""{"text":"hi"}""", result.toolCalls.single().argumentsJson)
        assertEquals("Hel", deltas[1].content)
        assertEquals("lo", deltas[2].content)
        assertEquals("think", deltas[0].reasoning)
    }

    @Test
    fun apiErrorExposesStatusAndMessage() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"Authentication Fails","type":"authentication_error"}}"""),
        )

        val error = runCatching { api.listModels("sk-bad") }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        error as DeepSeekApiException
        assertEquals(401, error.statusCode)
        assertEquals("Authentication Fails", error.message)
    }

    @Test
    fun completeWithToolsSerializesContentBlocksForImagesAndFiles() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"ok"}}]}"""),
        )
        val contentBlocks = Json.parseToJsonElement(
            """[{"type":"text","text":"描述图片"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}},{"type":"file","file_id":"file-api-synthetic"}]""",
        ).jsonArray

        val result = api.completeWithTools(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(
                AgentMessage(
                    role = AgentRole.USER,
                    content = "描述图片",
                    contentBlocks = contentBlocks,
                ),
                AgentMessage(AgentRole.USER, "纯文本"),
            ),
            tools = emptyList(),
        )

        val request = server.takeRequest()
        assertEquals("/chat/completions", request.path)
        assertEquals("ok", result.content)
        assertNull(result.usageJson)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val messages = body.getValue("messages").jsonArray
        val blocks = messages[0].jsonObject.getValue("content").jsonArray
        assertEquals(3, blocks.size)
        assertEquals("text", blocks[0].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("描述图片", blocks[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("image_url", blocks[1].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            "data:image/png;base64,AAAA",
            blocks[1].jsonObject.getValue("image_url").jsonObject
                .getValue("url").jsonPrimitive.content,
        )
        assertEquals("file", blocks[2].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            "file-api-synthetic",
            blocks[2].jsonObject.getValue("file_id").jsonPrimitive.content,
        )

        val plainContent = messages[1].jsonObject.getValue("content")
        assertTrue(plainContent is JsonPrimitive)
        assertEquals("纯文本", plainContent.jsonPrimitive.content)
    }

    @Test
    fun completeWithToolsParsesUsageAndOmitsStreamOptions() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":11,"completion_tokens":5,"total_tokens":16,"prompt_tokens_details":{"cached_tokens":2},"completion_tokens_details":{"reasoning_tokens":4}}}""",
                ),
        )

        val result = api.completeWithTools(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
        )

        val request = server.takeRequest()
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertNull(body["stream_options"])
        assertNull(body["thinking"])
        assertNull(body["reasoning_effort"])
        assertEquals("ok", result.content)
        assertEquals(
            Json.parseToJsonElement(
                """{"prompt_tokens":11,"completion_tokens":5,"total_tokens":16,"prompt_tokens_details":{"cached_tokens":2},"completion_tokens_details":{"reasoning_tokens":4}}""",
            ),
            Json.parseToJsonElement(requireNotNull(result.usageJson)),
        )
    }

    @Test
    fun completeWithToolsRejectsFailedFinishReason() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"choices":[{"message":{"content":"partial"},"finish_reason":"aborted"}]}""",
                ),
        )

        val error = runCatching {
            api.completeWithTools(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        assertTrue(error?.message.orEmpty().contains("aborted"))
    }

    @Test
    fun completeWithToolsRejectsErrorPayloadWithOkStatus() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"error":{"message":"synthetic inline error"}}"""),
        )

        val error = runCatching {
            api.completeWithTools(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        error as DeepSeekApiException
        assertEquals("synthetic inline error", error.message)
    }

    @Test
    fun streamingRequestsUsageAndParsesUsageAttachedToFinalChunk() = runBlocking {
        enqueueSse(
            """{"choices":[{"delta":{"reasoning_content":"想"}}]}""",
            """{"choices":[{"delta":{"content":"答"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13,"completion_tokens_details":{"reasoning_tokens":2}}}""",
        )

        val result = api.completeWithToolsStreaming(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            onDelta = {},
        )

        val request = server.takeRequest()
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("true", body.getValue("stream").jsonPrimitive.content)
        assertEquals(
            "true",
            body.getValue("stream_options").jsonObject
                .getValue("include_usage").jsonPrimitive.content,
        )
        assertEquals("答", result.content)
        assertEquals("想", result.reasoningContent)
        assertEquals(
            Json.parseToJsonElement(
                """{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13,"completion_tokens_details":{"reasoning_tokens":2}}""",
            ),
            Json.parseToJsonElement(requireNotNull(result.usageJson)),
        )
    }

    @Test
    fun streamingParsesUsageOnlyChunkWithEmptyChoices() = runBlocking {
        enqueueSse(
            """{"choices":[{"delta":{"content":"A"},"finish_reason":"stop"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""",
        )

        val result = api.completeWithToolsStreaming(
            apiKey = "sk-test",
            model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            onDelta = {},
        )

        assertEquals("A", result.content)
        assertEquals(
            Json.parseToJsonElement("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}"""),
            Json.parseToJsonElement(requireNotNull(result.usageJson)),
        )
    }

    @Test
    fun streamingWithoutDoneMarkerIsFailure() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"choices":[{"delta":{"content":"partial"}}]}"""),
        )

        val error = runCatching {
            api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = {},
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        assertTrue(error?.message.orEmpty().contains("完成前关闭"))
    }

    @Test
    fun streamingHttpErrorIsFailure() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"error":{"message":"synthetic server failure"}}"""),
        )

        val error = runCatching {
            api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = {},
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        error as DeepSeekApiException
        assertEquals(500, error.statusCode)
        assertEquals("synthetic server failure", error.message)
    }

    @Test
    fun streamingMalformedChunkIsFailure() = runBlocking {
        enqueueSse(
            """{"choices":[{"delta":{"content":"before"}}]}""",
            """{"choices":[{"delta":""",
        )

        val error = runCatching {
            api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = {},
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        assertTrue(error?.message.orEmpty().contains("无法解析"))
    }

    @Test
    fun streamingErrorEventIsFailure() = runBlocking {
        enqueueSse("""{"error":{"message":"synthetic upstream failure"}}""")

        val error = runCatching {
            api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = {},
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        error as DeepSeekApiException
        assertEquals("synthetic upstream failure", error.message)
    }

    @Test
    fun streamingFailedFinishReasonIsFailure() = runBlocking {
        enqueueSse(
            """{"choices":[{"delta":{"content":"partial"},"finish_reason":"aborted"}]}""",
        )

        val error = runCatching {
            api.completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = {},
            )
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        assertTrue(error?.message.orEmpty().contains("aborted"))
    }

    @Test
    fun cancellingStreamingPropagatesCancellation() = runBlocking {
        val slowTail = ":" + "x".repeat(4_096)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    """data: {"choices":[{"delta":{"content":"partial"}}]}""" +
                        "\n\n$slowTail\n\ndata: [DONE]\n\n",
                )
                .throttleBody(128, 50, TimeUnit.MILLISECONDS),
        )
        val firstDelta = CompletableDeferred<Unit>()
        var caught: Throwable? = null
        val job = launch {
            try {
                api.completeWithToolsStreaming(
                    apiKey = "sk-test",
                    model = "deepseek-flash",
                    messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                    tools = emptyList(),
                    onDelta = { firstDelta.complete(Unit) },
                )
            } catch (failure: Throwable) {
                caught = failure
                throw failure
            }
        }

        withTimeout(5_000) { firstDelta.await() }
        withTimeout(5_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
    }

    @Test
    fun defaultHttpClientDisablesTotalCallTimeoutButKeepsFiniteIdleTimeouts() {
        val defaultClient = DeepSeekApi.defaultHttpClient()

        assertEquals(0, defaultClient.callTimeoutMillis)
        assertEquals(15_000, defaultClient.connectTimeoutMillis)
        assertTrue(defaultClient.connectTimeoutMillis > 0)
        assertEquals(60_000, defaultClient.readTimeoutMillis)
        assertTrue(defaultClient.readTimeoutMillis > 0)
    }

    @Test
    fun streamingSucceedsBeyondShortTotalCapWhenCallTimeoutIsDisabled() = runBlocking {
        // ~8.5 KiB throttled in 1 KiB windows every 150 ms takes ~1.3 s overall, far longer than a
        // 350 ms total call cap, while every individual network-read gap stays well below readTimeout.
        val slowSseBody = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"part-1\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"part-2\"}}]}\n\n")
            append(':' + "p".repeat(8_192) + "\n\n")
            append("data: [DONE]\n\n")
        }
        fun slowResponse() = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(slowSseBody)
            .throttleBody(1_024, 150, TimeUnit.MILLISECONDS)

        // Control: a short total callTimeout still aborts this exact slow stream, proving its total
        // delivery time exceeds that cap and that callTimeout was the limiting factor.
        val cappedClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(350, TimeUnit.MILLISECONDS)
            .build()
        server.enqueue(slowResponse())
        val cappedError = runCatching {
            DeepSeekApi(client = cappedClient, baseUrl = server.url("/"))
                .completeWithToolsStreaming(
                    apiKey = "sk-test",
                    model = "deepseek-flash",
                    messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                    tools = emptyList(),
                    onDelta = {},
                )
        }.exceptionOrNull()
        assertTrue("expected total callTimeout failure, got $cappedError", cappedError is IOException)

        // With the default production client configuration (callTimeout = 0), the same stream completes.
        server.enqueue(slowResponse())
        val deltas = mutableListOf<String>()
        val uncappedClient = DeepSeekApi.defaultHttpClient()
        val result = DeepSeekApi(client = uncappedClient, baseUrl = server.url("/"))
            .completeWithToolsStreaming(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                onDelta = { deltas += it.content },
            )

        assertEquals("part-1part-2", result.content)
        assertEquals(listOf("part-1", "part-2"), deltas)
    }

    @Test
    fun streamingStalledStreamStillFailsWithIdleReadTimeoutWhenCallTimeoutDisabled() = runBlocking {
        val stalledClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        // One byte per second starves the reader immediately after headers; only readTimeout can end it.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(":" + "x".repeat(2_048) + "\n\n")
                .throttleBody(1, 1, TimeUnit.SECONDS),
        )

        val startedAt = System.nanoTime()
        val error = runCatching {
            DeepSeekApi(client = stalledClient, baseUrl = server.url("/"))
                .completeWithToolsStreaming(
                    apiKey = "sk-test",
                    model = "deepseek-flash",
                    messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                    tools = emptyList(),
                    onDelta = {},
                )
        }.exceptionOrNull()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertTrue("expected idle read timeout IOException, got $error", error is IOException)
        assertTrue("stalled read took too long: ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun uploadDocumentSendsPurposeBeforeFileAndParsesId() = runBlocking {
        val file = temporaryFolder.newFile("synthetic.pdf").apply {
            writeText("synthetic document")
        }
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"id":"file-api-synthetic","object":"file"}"""),
        )

        val id = api.uploadDocument("sk-test", file, "synthetic.pdf")

        val request = server.takeRequest()
        assertEquals("/files", request.path)
        assertEquals("POST", request.method)
        assertEquals("Bearer sk-test", request.getHeader("Authorization"))
        val multipart = request.body.readUtf8()
        val purposeIndex = multipart.indexOf("name=\"purpose\"")
        val fileIndex = multipart.indexOf("name=\"file\"; filename=\"synthetic.pdf\"")
        assertTrue(purposeIndex >= 0)
        assertTrue(fileIndex > purposeIndex)
        assertTrue(multipart.contains("text_recognition"))
        assertTrue(multipart.contains("Content-Type: application/pdf"))
        assertEquals("file-api-synthetic", id)
    }

    @Test
    fun uploadDocumentUsesUserDataForImageMultipart() = runBlocking {
        val file = temporaryFolder.newFile("synthetic.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"file-api-image"}"""))

        val id = api.uploadDocument("sk-test", file, "synthetic.png")

        val multipart = server.takeRequest().body.readUtf8()
        assertTrue(multipart.contains("user_data"))
        assertTrue(multipart.contains("name=\"file\"; filename=\"synthetic.png\""))
        assertTrue(multipart.contains("Content-Type: image/png"))
        assertEquals("file-api-image", id)
    }

    @Test
    fun uploadDocumentUsesUserDataForDataFiles() = runBlocking {
        val file = temporaryFolder.newFile("notes.json").apply { writeText("""{"a":1}""") }
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"file-api-data"}"""))

        val id = api.uploadDocument("sk-test", file, "notes.json")

        val multipart = server.takeRequest().body.readUtf8()
        assertTrue(multipart.contains("user_data"))
        assertTrue(multipart.contains("name=\"file\"; filename=\"notes.json\""))
        assertTrue(multipart.contains("Content-Type: application/json"))
        assertEquals("file-api-data", id)
    }

    @Test
    fun uploadDocumentSurfacesHttpError() = runBlocking {
        val file = temporaryFolder.newFile("oversized.pdf").apply { writeText("x") }
        server.enqueue(
            MockResponse()
                .setResponseCode(413)
                .setBody("""{"error":{"message":"File too large"}}"""),
        )

        val error = runCatching {
            api.uploadDocument("sk-test", file, "oversized.pdf")
        }.exceptionOrNull()

        assertTrue(error is DeepSeekApiException)
        error as DeepSeekApiException
        assertEquals(413, error.statusCode)
        assertEquals("File too large", error.message)
    }

    @Test
    fun uploadDocumentRejectsMissingFileBeforeSending() = runBlocking {
        val missing = File(temporaryFolder.root, "missing.pdf")

        val error = runCatching {
            api.uploadDocument("sk-test", missing, "missing.pdf")
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cancellingUploadPropagatesCancellation() = runBlocking {
        val file = temporaryFolder.newFile("slow.pdf").apply { writeText("synthetic") }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(2, TimeUnit.SECONDS)
                .setBody("""{"id":"file-api-slow"}"""),
        )
        var caught: Throwable? = null
        val job = launch {
            try {
                api.uploadDocument("sk-test", file, "slow.pdf")
            } catch (failure: Throwable) {
                caught = failure
                throw failure
            }
        }

        withTimeout(5_000) {
            while (server.requestCount == 0) {
                delay(10)
            }
        }
        withTimeout(1_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
    }

    @Test
    fun providerForwardsThinkingModesAndDefaultsToAuto() = runBlocking {
        val cases = listOf(
            ThinkingCase(argument = null, type = null, effort = null),
            ThinkingCase(argument = "auto", type = null, effort = null),
            ThinkingCase(argument = "off", type = "disabled", effort = null),
            ThinkingCase(argument = "low", type = "enabled", effort = "low"),
            ThinkingCase(argument = "medium", type = "enabled", effort = "medium"),
            ThinkingCase(argument = "high", type = "enabled", effort = "high"),
        )

        for (case in cases) {
            enqueueSse("""{"choices":[{"delta":{"content":"ok"}}]}""")
            val provider = if (case.argument == null) {
                DeepSeekModelProvider(api, "sk-test", "deepseek-flash")
            } else {
                DeepSeekModelProvider(
                    api,
                    "sk-test",
                    "deepseek-flash",
                    thinking = case.argument,
                )
            }

            val response = provider.complete(
                ModelRequest(
                    messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                    tools = emptyList(),
                ),
            )

            assertEquals("ok", response.content)
            val body = Json.parseToJsonElement(
                server.takeRequest().body.readUtf8(),
            ).jsonObject
            if (case.type == null) {
                assertNull(body["thinking"])
            } else {
                assertEquals(
                    case.type,
                    body.getValue("thinking").jsonObject
                        .getValue("type").jsonPrimitive.content,
                )
            }
            if (case.effort == null) {
                assertNull(body["reasoning_effort"])
            } else {
                assertEquals(
                    case.effort,
                    body.getValue("reasoning_effort").jsonPrimitive.content,
                )
            }
        }
    }

    @Test
    fun providerRejectsUnknownThinkingMode() {
        val error = runCatching {
            DeepSeekModelProvider(api, "sk-test", "deepseek-flash", thinking = "fast")
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun apiRejectsUnknownThinkingModeBeforeSending() = runBlocking {
        val error = runCatching {
            api.completeWithTools(
                apiKey = "sk-test",
                model = "deepseek-flash",
                messages = listOf(AgentMessage(AgentRole.USER, "hi")),
                tools = emptyList(),
                thinking = "turbo",
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun agentEnginePropagatesUsageToAssistantMessages() = runBlocking {
        val toolTurnUsage = """{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}"""
        val finalTurnUsage = """{"prompt_tokens":20,"completion_tokens":4,"total_tokens":24}"""
        val provider = ScriptedProvider(
            listOf(
                ModelResponse(
                    content = "",
                    toolCalls = listOf(ToolCall("call_1", "echo", """{"text":"hi"}""")),
                    reasoningContent = "plan",
                    usageJson = toolTurnUsage,
                ),
                ModelResponse(content = "done", usageJson = finalTurnUsage),
            ),
        )
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(
            provider = provider,
            tools = ToolRegistry(listOf(EchoTool())),
            approval = { _, _ -> true },
        )

        val result = engine.run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "go")),
            onMessage = { emitted += it },
        )

        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertTrue(
            emitted.any { it.role == AgentRole.TOOL && it.content.startsWith("echo:") },
        )
        val assistantMessages = emitted.filter { it.role == AgentRole.ASSISTANT }
        assertEquals(2, assistantMessages.size)
        assertEquals(
            listOf(toolTurnUsage, finalTurnUsage),
            assistantMessages.map { it.usageJson },
        )
        assertEquals("done", result.finalAnswer)
    }

    @Test
    fun agentEngineDefaultsToDenyingToolExecution() = runBlocking {
        val provider = ScriptedProvider(
            listOf(
                ModelResponse(
                    content = "",
                    toolCalls = listOf(ToolCall("call_1", "echo", """{"text":"hi"}""")),
                ),
                ModelResponse(content = "done"),
            ),
        )
        var executed = false
        val tool = object : Tool {
            override val spec = ToolSpec(
                name = "echo",
                description = "Echo the arguments",
                parametersJson = """{"type":"object"}""",
            )

            override suspend fun execute(argumentsJson: String): String {
                executed = true
                return "executed"
            }
        }
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(
            provider = provider,
            tools = ToolRegistry(listOf(tool)),
        )

        val result = engine.run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "go")),
            onMessage = { emitted += it },
        )

        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertFalse(executed)
        val denied = emitted.single { it.role == AgentRole.TOOL }
        assertTrue(denied.content.contains("denied"))
        assertTrue(
            result.steps.any { it.kind == AgentStepKind.APPROVAL && it.title == "审批拒绝" },
        )
    }

    @Test
    fun agentEngineReportsModelErrorWhenStreamIsIncomplete() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""data: {"choices":[{"delta":{"content":"partial"}}]}"""),
        )
        val provider = DeepSeekModelProvider(api, "sk-test", "deepseek-flash")
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(
            provider = provider,
            tools = ToolRegistry(emptyList()),
        )

        val result = engine.run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "hi")),
            onMessage = { emitted += it },
        )

        assertEquals(AgentStopReason.MODEL_ERROR, result.stopReason)
        assertNull(result.finalAnswer)
        assertTrue(emitted.isEmpty())
        assertTrue(result.steps.any { it.kind == AgentStepKind.ERROR })
    }

    @Test
    fun agentEngineStopsBeforeExecutingToolWhenCancelledAfterModelResponse() = runBlocking {
        var executed = false
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse {
                currentCoroutineContext()[Job]?.cancel()
                return ModelResponse(
                    content = "",
                    toolCalls = listOf(ToolCall("call_1", "echo", "{}")),
                )
            }
        }
        val tool = object : Tool {
            override val spec = ToolSpec(
                name = "echo",
                description = "Echo the arguments",
                parametersJson = """{"type":"object"}""",
            )

            override suspend fun execute(argumentsJson: String): String {
                executed = true
                return "executed"
            }
        }
        var caught: Throwable? = null
        val job = launch {
            try {
                AgentEngine(
                    provider = provider,
                    tools = ToolRegistry(listOf(tool)),
                    approval = { _, _ -> true },
                ).run(listOf(AgentMessage(AgentRole.USER, "go")))
            } catch (failure: Throwable) {
                caught = failure
                throw failure
            }
        }
        withTimeout(5_000) { job.join() }

        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
        assertFalse(executed)
    }

    @Test
    fun agentEngineRethrowsCancellationInsteadOfReportingModelError() = runBlocking {
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse = throw CancellationException("cancelled by synthetic test")
        }
        val engine = AgentEngine(
            provider = provider,
            tools = ToolRegistry(emptyList()),
        )

        val error = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "go")))
        }.exceptionOrNull()

        assertTrue(error is CancellationException)
    }

    @Test
    fun openAiCompatOmitsThinkingAndReasoningContentAndUsesV1Path() = runBlocking {
        val compat = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
        enqueueSse(
            """{"choices":[{"index":0,"delta":{"content":"ok"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        )
        val history = listOf(
            AgentMessage(AgentRole.USER, "hi"),
            AgentMessage(AgentRole.ASSISTANT, "prev", reasoningContent = "secret-thought"),
            AgentMessage(AgentRole.USER, "again"),
        )
        val result = compat.completeWithToolsStreaming(
            apiKey = "sk-openai-test",
            model = "gpt-test",
            messages = history,
            tools = emptyList(),
            thinking = "high",
            onDelta = {},
        )
        assertEquals("ok", result.content)
        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertFalse(body.containsKey("thinking"))
        assertEquals("high", body["reasoning_effort"]?.jsonPrimitive?.content)
        assertFalse(body.getValue("messages").toString().contains("reasoning_content"))
        assertTrue(body.containsKey("stream_options"))
    }

    @Test
    fun openAiCompatRetriesWithoutStreamOptionsOnHttp400() = runBlocking {
        val compat = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"Unknown parameter: stream_options"}}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"retried\"}}]}\n\ndata: [DONE]\n\n"),
        )
        val result = compat.completeWithToolsStreaming(
            apiKey = "sk-openai-test",
            model = "gpt-test",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            thinking = "off",
            onDelta = {},
        )
        assertEquals("retried", result.content)
        val first = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val second = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertTrue(first.containsKey("stream_options"))
        assertFalse(second.containsKey("stream_options"))
    }

    @Test
    fun openAiCompatToleratesEofAfterFinishReason() = runBlocking {
        val compat = DeepSeekApi(OkHttpClient(), server.url("/v1/"), WireDialect.OPENAI_COMPAT)
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"end\"}}]}\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"),
        )
        val result = compat.completeWithToolsStreaming(
            apiKey = "sk-openai-test",
            model = "gpt-test",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")),
            tools = emptyList(),
            thinking = "off",
            onDelta = {},
        )
        assertEquals("end", result.content)
    }

    private fun enqueueSse(vararg events: String) {
        val body = events.joinToString("\n\n") { "data: $it" } + "\n\ndata: [DONE]\n\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body),
        )
    }
}

private data class ThinkingCase(
    val argument: String?,
    val type: String?,
    val effort: String?,
)

private class ScriptedProvider(
    private val responses: List<ModelResponse>,
) : ModelProvider {
    private var index = 0

    override suspend fun complete(
        request: ModelRequest,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse = responses[index++]
}

private class EchoTool : Tool {
    override val spec = ToolSpec(
        name = "echo",
        description = "Echo the arguments",
        parametersJson = """{"type":"object"}""",
    )

    override suspend fun execute(argumentsJson: String): String = "echo:$argumentsJson"
}
