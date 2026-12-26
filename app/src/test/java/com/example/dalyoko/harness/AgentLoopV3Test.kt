package com.example.dalyoko.harness

import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.diffTextLines
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopV3Test {

    @Test
    fun steerDuringStreamingCancelsSampleOnlyAndInjectsUserMessage() = runBlocking {
        val callIndex = AtomicInteger(0)
        val secondCallMessages = mutableListOf<AgentMessage>()
        val deltas = mutableListOf<String>()
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse {
                return when (callIndex.incrementAndGet()) {
                    1 -> {
                        onDelta(ModelStreamDelta(content = "写到一半的草稿"))
                        awaitCancellation()
                    }
                    else -> {
                        secondCallMessages.addAll(request.messages)
                        onDelta(ModelStreamDelta(content = "调整后的最终回复"))
                        ModelResponse(content = "调整后的最终回复")
                    }
                }
            }
        }
        val inbox = SteerInbox()
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(provider, ToolRegistry(emptyList()), approveAll())

        val job: Job = launch {
            val result = engine.run(
                initialMessages = listOf(AgentMessage(AgentRole.USER, "写一首长诗")),
                onMessage = { emitted += it },
                onDelta = { d -> deltas += d.content },
                steerInbox = inbox,
            )
            assertEquals("调整后的最终回复", result.finalAnswer)
            assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        }
        delay(200)
        assertTrue("第一次采样应已产生部分输出", deltas.joinToString("").contains("写到一半"))
        assertTrue(inbox.offer("改成五言绝句，短一点"))

        job.join()
        assertFalse(inbox.offer("回合结束后的插话应被拒绝"))
        assertTrue(deltas.joinToString("").contains("调整后的最终回复"))
        val steerMsg = emitted.firstOrNull { it.role == AgentRole.USER }
        assertNotNull("插话应以 USER 角色发出", steerMsg)
        assertEquals("改成五言绝句，短一点", steerMsg!!.content)
        assertTrue(secondCallMessages.any { it.role == AgentRole.USER && it.content == "改成五言绝句，短一点" })
        assertEquals(
            listOf(AgentRole.USER, AgentRole.USER),
            secondCallMessages.map { it.role },
        )
    }

    @Test
    fun steerOfferedBeforeRunDrainsBeforeFirstModelCallWithoutConsumingStep() = runBlocking {
        val seen = mutableListOf<List<AgentMessage>>()
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse {
                seen += request.messages.toList()
                return ModelResponse(content = "ok")
            }
        }
        val inbox = SteerInbox()
        inbox.offer("先补充约束 A")
        inbox.offer("再补充约束 B")

        val result = AgentEngine(provider, ToolRegistry(emptyList()), approveAll()).run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "原始问题")),
            steerInbox = inbox,
        )
        assertEquals("ok", result.finalAnswer)
        assertEquals("入队插话应在首次模型调用前合并注入，只触发一次模型调用", 1, seen.size)
        assertTrue(seen.single().last().content.contains("先补充约束 A"))
        assertTrue(seen.single().last().content.contains("再补充约束 B"))
    }

    @Test
    fun steerDuringToolsLandsAfterAllToolResultsKeepingPairingValid() = runBlocking {
        val inbox = SteerInbox()
        val requests = mutableListOf<List<AgentMessage>>()
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse {
                requests += request.messages.toList()
                return if (requests.size == 1) {
                    ModelResponse(
                        content = "",
                        toolCalls = listOf(
                            ToolCall("c1", "ping", "{}"),
                            ToolCall("c2", "ping", "{}"),
                        ),
                    )
                } else {
                    ModelResponse(content = "done")
                }
            }
        }
        val slowTool = object : Tool {
            override val spec = ToolSpec("ping", "ping", "{}", ToolRisk.READ_ONLY)
            private val count = AtomicInteger(0)
            override suspend fun execute(argumentsJson: String): String {
                if (count.incrementAndGet() == 1) {
                    inbox.offer("工具跑完后顺便检查边界条件")
                }
                delay(60)
                return "pong"
            }
        }
        val result = AgentEngine(provider, ToolRegistry(listOf(slowTool)), approveAll()).run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "go")),
            steerInbox = inbox,
        )
        assertEquals("done", result.finalAnswer)
        val second = requests[1]
        assertEquals(AgentRole.ASSISTANT, second[1].role)
        assertEquals(AgentRole.TOOL, second[2].role)
        assertEquals("c1", second[2].toolCallId)
        assertEquals(AgentRole.TOOL, second[3].role)
        assertEquals("c2", second[3].toolCallId)
        assertEquals(AgentRole.USER, second[4].role)
        assertTrue(second[4].content.contains("边界条件"))
    }

    @Test
    fun cancellationDuringToolBatchPairsEveryUnansweredToolCall() = runBlocking {
        val secondStarted = CompletableDeferred<Unit>()
        val registry = ToolRegistry(
            listOf(
                object : Tool {
                    override val spec = ToolSpec("fast", "fast", "{}", ToolRisk.READ_ONLY)
                    override suspend fun execute(argumentsJson: String) = "ok-1"
                },
                object : Tool {
                    override val spec = ToolSpec("hang", "hang", "{}", ToolRisk.READ_ONLY)
                    override suspend fun execute(argumentsJson: String): String {
                        secondStarted.complete(Unit)
                        awaitCancellation()
                    }
                },
            ),
        )
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ) = ModelResponse(
                content = "",
                toolCalls = listOf(
                    ToolCall("t1", "fast", "{}"),
                    ToolCall("t2", "hang", "{}"),
                    ToolCall("t3", "fast", "{}"),
                ),
            )
        }
        val emitted = mutableListOf<AgentMessage>()
        var thrown: Throwable? = null
        val job = launch {
            try {
                AgentEngine(provider, registry, approveAll()).run(
                    initialMessages = listOf(AgentMessage(AgentRole.USER, "go")),
                    onMessage = { emitted += it },
                )
            } catch (t: Throwable) {
                thrown = t
            }
        }
        withTimeout(3_000) { secondStarted.await() }
        job.cancelAndJoin()

        assertTrue(thrown is CancellationException)
        val toolResults = emitted.filter { it.role == AgentRole.TOOL }
        assertEquals(setOf("t1", "t2", "t3"), toolResults.mapNotNull { it.toolCallId }.toSet())
        assertEquals("ok-1", toolResults.first { it.toolCallId == "t1" }.content)
        assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolResults.first { it.toolCallId == "t2" }.content)
        assertEquals(AgentEngine.CANCELLED_TOOL_RESULT, toolResults.first { it.toolCallId == "t3" }.content)
        assertTrue(emitted.none { it.role == AgentRole.USER && it.content == AgentEngine.CANCELLED_TOOL_RESULT })
    }

    @Test
    fun invisibleToolsAreRejectedAndPairedWithoutExecuting() = runBlocking {
        val executed = AtomicInteger(0)
        val tool = object : Tool {
            override val spec = ToolSpec("files_write", "write", "{}", ToolRisk.WRITE)
            override suspend fun execute(argumentsJson: String): String {
                executed.incrementAndGet()
                return "should not happen"
            }
        }
        var round = 0
        val provider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse {
                round++
                if (round == 1) {
                    assertTrue(request.tools.isEmpty())
                    return ModelResponse(content = "", toolCalls = listOf(ToolCall("w1", "files_write", "{\"path\":\"a\"}")))
                }
                val last = request.messages.last()
                assertEquals(AgentRole.TOOL, last.role)
                assertTrue(last.content.startsWith("ERROR:"))
                return ModelResponse(content = "明白，只读模式下不写入")
            }
        }
        val result = AgentEngine(provider, ToolRegistry(listOf(tool)), approveAll()).run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "改文件")),
            visibleToolNames = { emptySet() },
        )
        assertEquals(0, executed.get())
        assertEquals("明白，只读模式下不写入", result.finalAnswer)
    }

    @Test
    fun textEditCodecEnforcesUniqueMatchAndReplaceAll() {
        val unique = TextEditCodec.apply("alpha beta gamma", "beta", "BETA")
        assertEquals("alpha BETA gamma", unique.after)
        assertEquals(1, unique.replacements)

        val multiError = runCatching { TextEditCodec.apply("x y x", "x", "z") }
        assertTrue(multiError.isFailure)
        assertTrue(multiError.exceptionOrNull()!!.message!!.contains("replaceAll=true"))

        val all = TextEditCodec.apply("x y x", "x", "z", replaceAll = true)
        assertEquals("z y z", all.after)
        assertEquals(2, all.replacements)

        assertTrue(runCatching { TextEditCodec.apply("abc", "missing", "z") }.isFailure)
        assertTrue(runCatching { TextEditCodec.apply("abc", "a", "a") }.isFailure)
        assertTrue(runCatching { TextEditCodec.apply("abc", "", "a") }.isFailure)
    }

    @Test
    fun fileEditToolEditsRealFileAndDiffSnippetRoundTrips() = runBlocking {
        val dir = Files.createTempDirectory("dalyoko-edit-test").toFile()
        try {
            val ws = WorkspaceFiles(dir)
            File(dir, "notes.md").writeText("line1\nold line\nline3\n", Charsets.UTF_8)
            val tool = FileEditTool { ws }
            val out = tool.execute(
                """{"path":"notes.md","oldText":"old line","newText":"new line"}""",
            )
            assertEquals("line1\nnew line\nline3\n", File(dir, "notes.md").readText())

            val parsed = DiffSnippetCodec.parse(out)
            assertNotNull(parsed)
            parsed!!
            assertEquals(1, parsed.added)
            assertEquals(1, parsed.deleted)
            assertEquals(0, parsed.truncated)
            assertTrue(parsed.header.contains("notes.md"))
            val kinds = parsed.lines.map { it.kind }
            assertTrue(DiffKind.LEFT_ONLY in kinds)
            assertTrue(DiffKind.RIGHT_ONLY in kinds)

            // 预览不应落盘修改文件
            val preview = computeEditPreview(
                "files_edit",
                """{"path":"notes.md","oldText":"line3","newText":"CHANGED"}""",
            ) { ws }
            assertNull(preview.error)
            assertTrue(preview.lines.any { it.kind == DiffKind.RIGHT_ONLY && it.text == "CHANGED" })
            assertTrue(preview.lines.any { it.kind == DiffKind.LEFT_ONLY && it.text == "line3" })
            assertEquals("line1\nnew line\nline3\n", File(dir, "notes.md").readText())

            // 覆盖已存在文件的预览
            val overwritePreview = computeEditPreview(
                "files_write",
                """{"path":"notes.md","content":"line1\nnew line\nline3\nline4\n"}""",
            ) { ws }
            assertEquals(1, overwritePreview.added)
            assertEquals(0, overwritePreview.deleted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileEditToolRejectsAmbiguousMatchWithoutModifyingFile() = runBlocking {
        val dir = Files.createTempDirectory("dalyoko-edit-dup").toFile()
        try {
            val target = File(dir, "dup.txt").apply { writeText("foo\nfoo\n") }
            val result = runCatching {
                FileEditTool { WorkspaceFiles(dir) }.execute(
                    """{"path":"dup.txt","oldText":"foo","newText":"bar"}""",
                )
            }
            assertTrue(result.isFailure)
            assertEquals("foo\nfoo\n", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun diffTextLinesReusesExistingLcsEngine() {
        val lines = diffTextLines("a\nb\nc", "a\nB\nc")
        assertEquals(DiffKind.SAME, lines[0].kind)
        assertEquals(DiffKind.LEFT_ONLY, lines[1].kind)
        assertEquals(DiffKind.RIGHT_ONLY, lines[2].kind)
        assertEquals(DiffKind.SAME, lines[3].kind)
    }

    @Test
    fun recentUserSelectionRespectsBudgetAndSkipsPriorCheckpoints() {
        val path = listOf(
            msg("u1", "USER", "第一条约束"),
            msg("a1", "ASSISTANT", "回答"),
            msg("u2", "USER", "上下文压缩检查点 · 早期\n摘要正文"),
            msg("u3", "USER", "第二条约束：用 Kotlin"),
            msg("u4", "USER", "第三条约束：写测试"),
        )
        val selected = ContextCompactor.selectRecentUserContents(path, maxChars = 24)
        assertEquals(listOf("第二条约束：用 Kotlin", "第三条约束：写测试"), selected)
        val tiny = ContextCompactor.selectRecentUserContents(path, maxChars = 10)
        assertTrue(tiny.isEmpty() || tiny.size == 1)

        val content = ContextCompactor.checkpointUserContent("摘要", 12, "abcdef123456", selected)
        assertTrue(content.contains("<recent-context>"))
        assertTrue(content.indexOf("第二条约束") < content.indexOf("第三条约束"))
        assertTrue(content.contains("abcdef12"))
        assertFalse(ContextCompactor.checkpointUserContent("摘要", 12, "abcdef123456").contains("<recent-context>"))
    }

    @Test
    fun turnContextReadinessAcceptsPairedCancelledTailAndRejectsDanglingCalls() {
        val assistantCall = msg("a1", "ASSISTANT", "").copy(
            toolCallsJson = """[{"id":"t1","name":"ping","argumentsJson":"{}"}]""",
        )
        val answered = msg("tool1", "TOOL", AgentEngine.CANCELLED_TOOL_RESULT).copy(toolCallId = "t1")
        val dangling = listOf(msg("u1", "USER", "hi"), assistantCall)
        val paired = listOf(msg("u1", "USER", "hi"), assistantCall, answered)
        assertFalse(isContextReadyForUserTurn(dangling))
        assertTrue(isContextReadyForUserTurn(paired))

        val root = msg("root", "USER", "hi")
        assertFalse(isContextReadyForUserTurn(listOf(root, answered)))
        assertTrue(isContextReadyForUserTurn(emptyList()))
    }

    private fun msg(id: String, role: String, content: String) = MessageEntity(
        id = id,
        conversationId = "c",
        parentId = null,
        role = role,
        content = content,
        createdAt = 0L,
    )

    private fun approveAll() = ApprovalHandler { _, _ -> true }
}
