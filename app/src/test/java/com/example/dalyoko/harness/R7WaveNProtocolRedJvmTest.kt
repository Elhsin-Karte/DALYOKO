package com.example.dalyoko.harness

import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.AnthropicModelProvider
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.WireDialect
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class R7WaveNProtocolRedJvmTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class SpyListTool(
        parameters: String = """{"type":"object","properties":{"path":{"type":"string"}},"additionalProperties":false}""",
    ) : Tool {
        override val spec = ToolSpec("files_list", "list files", parameters, ToolRisk.READ_ONLY)
        val execCount = AtomicInteger(0)
        val argsSeen = CopyOnWriteArrayList<String>()

        override suspend fun execute(argumentsJson: String): String {
            execCount.incrementAndGet()
            argsSeen.add(argumentsJson)
            return "list-ok"
        }
    }

    private fun anthropicTextSse(text: String): String =
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":20,\"output_tokens\":2}}}\n\n" +
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":${JsonPrimitive(text)}}}\n\n" +
            "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":10}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

    private fun anthropicStartInputSse(inputJsonLiteral: String): String {
        val sb = StringBuilder()
        sb.append("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\",\"usage\":{\"input_tokens\":12,\"output_tokens\":1}}}\n\n")
        sb.append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"files_list\",\"input\":$inputJsonLiteral}}\n\n")
        sb.append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
        sb.append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":15}}\n\n")
        sb.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
        return sb.toString()
    }

    private fun runAnthropicStartInputTurn(inputJsonLiteral: String): Triple<AgentResult, SpyListTool, List<AgentMessage>> {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicStartInputSse(inputJsonLiteral)))
            repeat(4) {
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicTextSse("已收到工具参数反馈")))
            }
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            val provider = AnthropicModelProvider(api, "sk-test-offline", "claude-test")
            val tool = SpyListTool()
            val emitted = mutableListOf<AgentMessage>()
            val result = runBlocking {
                AgentEngine(provider, ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }, maxSteps = 4).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "列出目录")),
                    onMessage = { emitted += it },
                )
            }
            return Triple(result, tool, emitted)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun t50_anthropicStartInputExplicitNullRejectedToolExecutionsZero() {
        val (result, tool, emitted) = runAnthropicStartInputTurn("null")
        assertEquals("T50: content_block_start.input 显式为 null 时绝不能退化为 {} 执行工具", 0, tool.execCount.get())
        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(1, toolMsgs.size)
        assertEquals(true, toolMsgs.single().toolIsError)
    }

    private data class FilesListRun(val result: AgentResult, val execCount: AtomicInteger, val emitted: List<AgentMessage>, val dir: File)

    private fun runFilesListToolWithArgs(rawArgsJson: String): FilesListRun {
        val tmp = File(System.getProperty("java.io.tmpdir"), "r7-t51-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            File(tmp, "existing.txt").writeText("hello", Charsets.UTF_8)
            val realTool = FileListTool { WorkspaceFiles(tmp) }
            val execCount = AtomicInteger(0)
            val wrapped = object : Tool {
                override val spec = realTool.spec
                override suspend fun execute(argumentsJson: String): String {
                    execCount.incrementAndGet()
                    return realTool.execute(argumentsJson)
                }
            }
            var modelStep = 0
            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelStep++
                    return if (modelStep == 1) ModelResponse("", listOf(ToolCall("c1", "files_list", rawArgsJson)))
                    else ModelResponse("已收到参数错误反馈，结束")
                }
            }
            val emitted = mutableListOf<AgentMessage>()
            val result = runBlocking {
                AgentEngine(provider, ToolRegistry(listOf(wrapped)), ApprovalHandler { _, _ -> true }, maxSteps = 4).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "列目录")),
                    onMessage = { emitted += it },
                )
            }
            return FilesListRun(result, execCount, emitted, tmp)
        } catch (t: Throwable) {
            tmp.deleteRecursively()
            throw t
        }
    }

    @Test
    fun t51a_filesListOptionalPathExplicitNullRejectedNotExecuted() {
        val run = runFilesListToolWithArgs("""{"path":null}""")
        try {
            assertEquals("T51: 可选 path 显式传 null 不符合 string 类型，files_list 不得执行（不能退化为列根目录）", 0, run.execCount.get())
            val toolMsgs = run.emitted.filter { it.role == AgentRole.TOOL }
            assertEquals(1, toolMsgs.size)
            assertEquals(true, toolMsgs.single().toolIsError)
        } finally {
            run.dir.deleteRecursively()
        }
    }

    @Test
    fun t51b_filesListTypoUnknownParamPahtRejectedNotExecuted() {
        val run = runFilesListToolWithArgs("""{"paht":"reports"}""")
        try {
            assertEquals("T51: files_list 声明了 additionalProperties=false，拼写错误参数 paht 必须被拒绝且工具执行次数为 0", 0, run.execCount.get())
            val toolMsgs = run.emitted.filter { it.role == AgentRole.TOOL }
            assertEquals(1, toolMsgs.size)
            assertTrue(toolMsgs.single().content.contains("paht"))
        } finally {
            run.dir.deleteRecursively()
        }
    }

    @Test
    fun t51c_schemaEnumMinMaxMinLengthMaxLengthNestedAndArrayItemsValidated() {
        val spec = ToolSpec(
            "schema_probe", "schema subset probe",
            """
            {
              "type": "object",
              "additionalProperties": false,
              "properties": {
                "mode": {"type": "string", "enum": ["fast", "slow"]},
                "count": {"type": "integer", "minimum": 1, "maximum": 10},
                "label": {"type": "string", "minLength": 2, "maxLength": 5},
                "cfg": {
                  "type": "object",
                  "required": ["host"],
                  "properties": {"host": {"type": "string"}, "port": {"type": "integer"}},
                  "additionalProperties": false
                },
                "tags": {"type": "array", "items": {"type": "string"}}
              }
            }
            """.trimIndent(),
            ToolRisk.READ_ONLY,
        )
        fun call(args: String) = validateToolCallArguments(ToolCall("x", "schema_probe", args), spec)
        assertNull("合法参数组合应通过校验", call("""{"mode":"fast","count":5,"label":"abc","cfg":{"host":"h","port":8080},"tags":["a","b"]}"""))
        assertNotNull("enum 越界必须拒绝", call("""{"mode":"turbo"}"""))
        assertNotNull("minimum 越界必须拒绝", call("""{"count":0}"""))
        assertNotNull("maximum 越界必须拒绝", call("""{"count":99}"""))
        assertNotNull("minLength 越界必须拒绝", call("""{"label":"a"}"""))
        assertNotNull("maxLength 越界必须拒绝", call("""{"label":"abcdefgh"}"""))
        assertNotNull("嵌套对象缺少必填 host 必须拒绝", call("""{"cfg":{"port":80}}"""))
        assertNotNull("嵌套对象 port 类型错误必须拒绝", call("""{"cfg":{"host":"h","port":"eighty"}}"""))
        assertNotNull("嵌套对象未知字段必须按 additionalProperties=false 拒绝", call("""{"cfg":{"host":"h","extra":1}}"""))
        assertNotNull("数组元素类型不匹配必须拒绝", call("""{"tags":["ok",123]}"""))
    }

    private fun deepSeekSseToolBody(vararg toolCallDeltaJson: String): String {
        val sb = StringBuilder()
        for (tc in toolCallDeltaJson) {
            sb.append("""data: {"choices":[{"index":0,"delta":{"tool_calls":[$tc]},"finish_reason":null}]}""").append("\n\n")
        }
        sb.append("""data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":12,"total_tokens":32}}""").append("\n\n")
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }

    private fun deepSeekTextSse(text: String): String =
        """data: {"choices":[{"index":0,"delta":{"content":${JsonPrimitive(text)}},"finish_reason":null}]}""" + "\n\n" +
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":4,"total_tokens":24}}""" + "\n\n" +
            "data: [DONE]\n\n"

    @Test
    fun t52_interleavedIndexlessAnonymousFragmentsMustNotMixArgsOrExecuteWrongBatch() {
        val sse = deepSeekSseToolBody(
            """{"id":"call_A","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"A"}}""",
            """{"id":"call_B","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"B"}}""",
            """{"function":{"arguments":"-tail-A\"}"}}""",
        )
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            repeat(4) {
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(deepSeekTextSse("已停止错误拼接调用")))
            }
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-test-offline", "deepseek-chat")
            val tool = SpyListTool()
            val emitted = mutableListOf<AgentMessage>()
            val result = runBlocking {
                AgentEngine(provider, ToolRegistry(listOf(tool)), ApprovalHandler { _, _ -> true }, maxSteps = 4).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "比较 A 和 B")),
                    onMessage = { emitted += it },
                )
            }
            assertEquals(
                "T52: 多个未完成调用出现缺 id 缺 index 的匿名交错续片时归属不明，整批不得执行（实际执行参数=${tool.argsSeen}）",
                0, tool.execCount.get(),
            )
            val toolMsgs = emitted.filter { it.role == AgentRole.TOOL }
            assertEquals(2, toolMsgs.size)
            assertTrue("整批被拒绝时所有工具结果都应标记 toolIsError=true", toolMsgs.all { it.toolIsError == true })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun t52b_positiveControlSingleAnonymousAppendAndIndexedInterleaveStillWork(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val singleBody = deepSeekSseToolBody(
                """{"id":"call_1","type":"function","function":{"name":"files_list","arguments":"{\"path\":"}}""",
                """{"function":{"arguments":"\"A\"}"}}""",
            )
            val indexedBody = deepSeekSseToolBody(
                """{"index":0,"id":"call_0","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"A"}}""",
                """{"index":1,"id":"call_1","type":"function","function":{"name":"files_list","arguments":"{\"path\":\"B"}}""",
                """{"index":0,"function":{"arguments":"\"}"}}""",
                """{"index":1,"function":{"arguments":"\"}"}}""",
            )
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(singleBody))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(indexedBody))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-test-offline", "deepseek-chat")

            val single = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()), onDelta = {})
            assertEquals(1, single.toolCalls.size)
            assertNull(single.toolCalls.single().argumentsError)
            assertEquals("A", json.parseToJsonElement(single.toolCalls.single().argumentsJson).jsonObject["path"]!!.jsonPrimitive.content)

            val two = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi2")), emptyList()), onDelta = {})
            assertEquals(2, two.toolCalls.size)
            val map = two.toolCalls.associate { tc ->
                assertNull(tc.argumentsError)
                tc.id to json.parseToJsonElement(tc.argumentsJson).jsonObject["path"]!!.jsonPrimitive.content
            }
            assertEquals(mapOf("call_0" to "A", "call_1" to "B"), map)
        } finally {
            server.shutdown()
        }
        Unit
    }

    @Test
    fun t53b_anthropicWireIsErrorUsesStructuredFlagOverContentPrefix() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicTextSse("ok-1")))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(anthropicTextSse("ok-2")))
            val api = AnthropicApi(OkHttpClient(), server.url("/v1/"))
            val provider = AnthropicModelProvider(api, "sk-test-offline", "claude-test")

            val reqFalse = ModelRequest(
                listOf(
                    AgentMessage(AgentRole.USER, "读日志"),
                    AgentMessage(AgentRole.ASSISTANT, "", toolCalls = listOf(ToolCall("t1", "read_log", "{}"))),
                    AgentMessage(AgentRole.TOOL, "ERROR: failed to initialize renderer\nINFO: restarted", toolCallId = "t1", toolIsError = false),
                ),
                emptyList(),
            )
            provider.complete(reqFalse, onDelta = {})
            val body1 = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            val toolResult1 = findToolResultBlock(body1, "t1")
            assertEquals("toolIsError=false 时 Anthropic 线上 is_error 必须为 false（显式布尔值），不能因正文以 ERROR: 开头而误判或遗漏", false, toolResult1["is_error"]?.jsonPrimitive?.booleanOrNull)

            val reqTrue = ModelRequest(
                listOf(
                    AgentMessage(AgentRole.USER, "读日志"),
                    AgentMessage(AgentRole.ASSISTANT, "", toolCalls = listOf(ToolCall("t2", "read_log", "{}"))),
                    AgentMessage(AgentRole.TOOL, "denied by hook without prefix", toolCallId = "t2", toolIsError = true),
                ),
                emptyList(),
            )
            provider.complete(reqTrue, onDelta = {})
            val body2 = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            val toolResult2 = findToolResultBlock(body2, "t2")
            assertEquals(true, toolResult2["is_error"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            server.shutdown()
        }
        Unit
    }

    private fun findToolResultBlock(body: String, toolUseId: String): JsonObject {
        val root = json.parseToJsonElement(body).jsonObject
        val messages = root["messages"]!!.jsonArray
        for (m in messages) {
            val content = (m as? JsonObject)?.get("content") as? JsonArray ?: continue
            for (el in content) {
                val o = el as? JsonObject ?: continue
                if (o["type"]?.jsonPrimitive?.contentOrNull == "tool_result" && o["tool_use_id"]?.jsonPrimitive?.contentOrNull == toolUseId) {
                    return o
                }
            }
        }
        throw AssertionError("请求体中未找到 tool_use_id=$toolUseId 的 tool_result 块：$body")
    }

    @Test
    fun t58_largeArgsManyAnonymousFragmentsPerformanceMetrics() = runBlocking {
        val content = "x".repeat(120_000)
        val fullJson = "{\"path\":\"$content\"}"
        val chunkCount = 3_000
        val chunkSize = (fullJson.length + chunkCount - 1) / chunkCount
        val sb = StringBuilder()
        var idx = 0
        var part = 0
        while (idx < fullJson.length) {
            val end = minOf(fullJson.length, idx + chunkSize)
            val piece = fullJson.substring(idx, end)
            if (part == 0) {
                sb.append("""data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_big","type":"function","function":{"name":"files_list","arguments":${JsonPrimitive(piece)}}}]},"finish_reason":null}]}""").append("\n\n")
            } else {
                sb.append("""data: {"choices":[{"index":0,"delta":{"tool_calls":[{"function":{"arguments":${JsonPrimitive(piece)}}}]},"finish_reason":null}]}""").append("\n\n")
            }
            idx = end
            part++
        }
        sb.append("""data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""").append("\n\n")
        sb.append("data: [DONE]\n\n")

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sb.toString()))
            val api = DeepSeekApi(OkHttpClient(), server.url("/"), WireDialect.DEEPSEEK, null)
            val provider = DeepSeekModelProvider(api, "sk-test-offline", "deepseek-chat")
            val rt = Runtime.getRuntime()
            System.gc()
            val heapBefore = rt.totalMemory() - rt.freeMemory()
            val t0 = System.nanoTime()
            val resp = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "hi")), emptyList()), onDelta = {})
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val heapAfter = rt.totalMemory() - rt.freeMemory()
            assertEquals(1, resp.toolCalls.size)
            assertNull(resp.toolCalls.single().argumentsError)
            val parsedPath = json.parseToJsonElement(resp.toolCalls.single().argumentsJson).jsonObject["path"]!!.jsonPrimitive.content
            assertEquals("大量匿名续片拼合后的 JSON 字符串内容必须逐字符精确一致", content.length, parsedPath.length)
            assertTrue(parsedPath == content)
            val metrics = "{\"fragmentCount\":$part,\"argumentChars\":${fullJson.length},\"elapsedMs\":$elapsedMs,\"heapDeltaBytes\":${heapAfter - heapBefore}}"
            val outDir = File("build/r7-evidence").apply { mkdirs() }
            File(outDir, "t58-metrics-${elapsedMs.toLong()}ms.json").writeText(metrics, Charsets.UTF_8)
            println("T58_METRICS $metrics")
            assertTrue("T58 解析耗时异常偏高：$elapsedMs ms", elapsedMs < 30_000.0)
        } finally {
            server.shutdown()
        }
        Unit
    }

    private fun runDoomProbe(
        maxSteps: Int,
        approval: ApprovalHandler = ApprovalHandler { _, _ -> true },
        toolName: String = "files_list",
        argsForCall: (Int) -> String,
    ): Triple<AgentResult, Int, Int> {
        var modelCalls = 0
        val execCount = AtomicInteger(0)
        val spec = ToolSpec(
            "files_list", "l",
            """{"type":"object","properties":{"path":{"type":"string"},"limit":{"type":"integer"}},"additionalProperties":false}""",
            ToolRisk.READ_ONLY,
        )
        val realTool = object : Tool {
            override val spec = spec
            override suspend fun execute(argumentsJson: String): String {
                execCount.incrementAndGet()
                return "ok"
            }
        }
        val registryTools = if (toolName == "files_list") listOf(realTool) else emptyList()
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                modelCalls++
                return ModelResponse("", listOf(ToolCall("c$modelCalls", toolName, argsForCall(modelCalls))))
            }
        }
        val emitted = mutableListOf<AgentMessage>()
        val result = runBlocking {
            AgentEngine(provider, ToolRegistry(registryTools), approval, maxSteps = maxSteps).run(
                initialMessages = listOf(AgentMessage(AgentRole.USER, "go")),
                onMessage = { emitted += it },
            )
        }
        val assistantCalls = emitted.filter { it.role == AgentRole.ASSISTANT }.sumOf { it.toolCalls.size }
        val toolResults = emitted.count { it.role == AgentRole.TOOL }
        assertEquals("所有已发出的 assistant tool_calls 必须与 tool 结果严格配对（包括死循环中断）", assistantCalls, toolResults)
        return Triple(result, modelCalls, execCount.get())
    }

    @Test
    fun n83_t54_invalidArgsAlternatingKeyOrderHaltsBeforeMaxSteps() {
        val (result, modelCalls, execs) = runDoomProbe(maxSteps = 8) { n ->
            if (n % 2 == 1) """{"path":123,"limit":10}""" else """{"limit":10,"path":123}"""
        }
        assertEquals("相同非法参数仅字段顺序不同，语义等价，死循环检测必须在有限次数内提前阻止无进展循环", AgentStopReason.TOOL_ERROR, result.stopReason)
        assertTrue("提前终止时模型调用次数应远小于 maxSteps=8（实际=$modelCalls）", modelCalls < 8)
        assertEquals(0, execs)
    }

    @Test
    fun n83_missingToolRepeatedLoopHaltsBeforeMaxSteps() {
        val (result, modelCalls, _) = runDoomProbe(maxSteps = 8, toolName = "no_such_tool_xyz") { "{}" }
        assertEquals("工具持续不存在且模型无进展重复时必须提前死循环终止而非跑满 maxSteps", AgentStopReason.TOOL_ERROR, result.stopReason)
        assertTrue("工具不存在重复循环应在 maxSteps 前停止（实际=$modelCalls）", modelCalls < 8)
    }

    @Test
    fun n83_userDeniedRepeatedLoopHaltsBeforeMaxSteps() {
        val (result, modelCalls, execs) = runDoomProbe(maxSteps = 8, approval = ApprovalHandler { _, _ -> false }) { """{"path":"A"}""" }
        assertEquals("用户反复拒绝同一工具调用时系统不得持续重复弹窗至 maxSteps", AgentStopReason.TOOL_ERROR, result.stopReason)
        assertTrue("用户拒绝重复循环应在 maxSteps 前停止（实际=$modelCalls）", modelCalls < 8)
        assertEquals(0, execs)
    }
}
