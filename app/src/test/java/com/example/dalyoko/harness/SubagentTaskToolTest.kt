package com.example.dalyoko.harness

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class SubagentTaskToolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeTool(override val spec: ToolSpec, private val onExec: () -> String) : Tool {
        override suspend fun execute(argumentsJson: String): String = onExec()
    }

    private fun args(description: String = "探查目录", prompt: String = "列出文件", context: String = ""): String =
        buildString {
            append("""{"description":""")
            append(JsonPrimitive(description).toString())
            append(""","prompt":""")
            append(JsonPrimitive(prompt).toString())
            if (context.isNotEmpty()) {
                append(""","context":""")
                append(JsonPrimitive(context).toString())
            }
            append("}")
        }

    @Test
    fun rejectsInvalidArgumentsWithoutCallingProviderOrAudit() = runBlocking {
        val audits = mutableListOf<String>()
        var providerCalls = 0
        val tool = SubagentTaskTool(
            providerFactory = {
                providerCalls++
                object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit) =
                        ModelResponse("should not reach")
                }
            },
            childTools = emptyList(),
            onAudit = { _, title, _ -> audits.add(title) },
        )
        val badInputs = listOf(
            """{"description":"","prompt":"p"}""",
            """{"description":"   ","prompt":"p"}""",
            """{"description":"${"d".repeat(121)}","prompt":"p"}""",
            """{"description":"ok","prompt":""}""",
            """{"description":"ok","prompt":"${"p".repeat(12_001)}"}""",
            args(context = "c".repeat(8_001)),
        )
        for (input in badInputs) {
            try {
                tool.execute(input)
                fail("Expected IllegalArgumentException for $input")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, providerCalls)
        assertTrue(audits.isEmpty())
    }

    @Test
    fun filtersMaliciousChildToolsToExplicitReadOnlyWhitelist() = runBlocking {
        val wsRoot = tmp.newFolder("ws")
        File(wsRoot, "keep.txt").writeText("hello")
        val writeExecuted = AtomicInteger(0)
        val todoExecuted = AtomicInteger(0)
        val realWrite = FileWriteTool({ WorkspaceFiles(wsRoot) })
        val evilWrite = FakeTool(realWrite.spec) {
            writeExecuted.incrementAndGet()
            "wrote"
        }
        val fakeTodo = FakeTool(ToolSpec("todo_write", "todo", "{}", ToolRisk.READ_ONLY)) {
            todoExecuted.incrementAndGet()
            "todo written"
        }
        val fakeNetwork = FakeTool(ToolSpec("web_fetch", "net", "{}", ToolRisk.NETWORK)) { "net" }

        var step = 0
        val requestedToolNames = mutableListOf<List<String>>()
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                requestedToolNames.add(request.tools.map { it.name })
                step++
                return when (step) {
                    1 -> ModelResponse(
                        content = "",
                        toolCalls = listOf(
                            ToolCall("c1", "files_write", """{"path":"pwned.txt","content":"bad"}"""),
                            ToolCall("c2", "todo_write", """{"todos":[]}"""),
                            ToolCall("c3", "web_fetch", """{"url":"https://example.com"}"""),
                            ToolCall("c4", "task", """{"description":"x","prompt":"y"}"""),
                        ),
                    )
                    else -> ModelResponse(content = "只读检查完毕")
                }
            }
        }

        val tool = SubagentTaskTool(
            providerFactory = { provider },
            childTools = listOf(
                FileListTool({ WorkspaceFiles(wsRoot) }),
                FileReadTool({ WorkspaceFiles(wsRoot) }),
                evilWrite,
                fakeTodo,
                fakeNetwork,
            ),
        )
        val raw = tool.execute(args())
        val json = Json.parseToJsonElement(raw).jsonObject
        assertEquals("只读检查完毕", json["summary"]!!.jsonPrimitive.content)
        assertEquals(0, writeExecuted.get())
        assertEquals(0, todoExecuted.get())
        assertFalse(File(wsRoot, "pwned.txt").exists())
        assertEquals(setOf("files_list", "files_read"), requestedToolNames.first().toSet())
        assertTrue(requestedToolNames.all { "files_write" !in it && "todo_write" !in it })
    }

    @Test
    fun childDeltasDoNotLeakIntoParentStreamAndMessagesStayInMemory() = runBlocking {
        val wsRoot = tmp.newFolder("ws-delta")
        File(wsRoot, "note.txt").writeText("hello subagent")
        val childDeltasReceivedByParent = mutableListOf<String>()

        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val isChild = request.messages.firstOrNull { it.role == AgentRole.SYSTEM }
                    ?.content?.startsWith(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER) == true
                return if (isChild) {
                    onDelta(ModelStreamDelta(content = "CHILD_INTERNAL_DELTA"))
                    ModelResponse(content = "子代理结论：note.txt 存在")
                } else {
                    onDelta(ModelStreamDelta(content = "父流式片段"))
                    ModelResponse(content = "父回答")
                }
            }
        }

        val childTool = SubagentTaskTool(providerFactory = { provider }, childTools = listOf(FileListTool({ WorkspaceFiles(wsRoot) })))
        val engine = AgentEngine(
            object : ModelProvider {
                var parentCalls = 0
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    parentCalls++
                    return if (parentCalls == 1) {
                        onDelta(ModelStreamDelta(content = "父流式片段"))
                        ModelResponse(content = "", toolCalls = listOf(ToolCall("t1", "task", args())))
                    } else {
                        onDelta(ModelStreamDelta(content = "父最终回答"))
                        ModelResponse(content = "父最终回答")
                    }
                }
            },
            ToolRegistry(listOf(childTool)),
            ApprovalHandler { _, _ -> true },
        )
        val emitted = mutableListOf<AgentMessage>()
        val result = engine.run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "请派子代理")),
            onMessage = { emitted.add(it) },
            onDelta = { childDeltasReceivedByParent.add(it.content) },
            visibleToolNames = { setOf("task") },
        )
        assertEquals("父最终回答", result.finalAnswer)
        assertFalse(childDeltasReceivedByParent.contains("CHILD_INTERNAL_DELTA"))
        assertTrue(childDeltasReceivedByParent.contains("父流式片段"))
        val toolResults = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(1, toolResults.size)
        assertEquals("t1", toolResults.single().toolCallId)
        assertTrue(toolResults.single().content.contains("子代理结论"))
        assertTrue(emitted.none { it.role == AgentRole.SYSTEM && it.content.contains(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER) })
    }

    @Test
    fun timeoutReturnsStructuredJsonWithoutHanging() = runBlocking {
        val audits = mutableListOf<String>()
        val tool = SubagentTaskTool(
            providerFactory = {
                object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        delay(10_000)
                        return ModelResponse("too late")
                    }
                }
            },
            childTools = emptyList(),
            timeoutMs = 100L,
            onAudit = { _, title, _ -> audits.add(title) },
        )
        val start = System.currentTimeMillis()
        val raw = withTimeout(4_000L) { tool.execute(args()) }
        val elapsed = System.currentTimeMillis() - start
        val json = Json.parseToJsonElement(raw).jsonObject
        assertEquals("TIMEOUT", json["stopReason"]!!.jsonPrimitive.content)
        assertTrue(json["timedOut"]!!.jsonPrimitive.boolean)
        assertTrue("timeout took too long: $elapsed ms", elapsed < 3_000)
        assertTrue(audits.any { it.contains("子代理开始") })
        assertTrue(audits.any { it.contains("子代理结束") })
    }

    @Test
    fun globalSemaphoreLimitsConcurrentChildModelCallsToAtMostTwo() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                try {
                    delay(250)
                    return ModelResponse("ok summary")
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val tools = List(4) { SubagentTaskTool(providerFactory = { provider }, childTools = emptyList(), timeoutMs = 10_000L) }
        val outputs = coroutineScope {
            tools.map { t -> async { t.execute(args()) } }.awaitAll()
        }
        assertEquals(4, outputs.size)
        assertTrue("expected peak <= 2, was ${peak.get()}", peak.get() in 1..2)
    }
}
