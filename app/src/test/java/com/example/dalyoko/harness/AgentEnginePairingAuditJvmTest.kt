package com.example.dalyoko.harness

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentEnginePairingAuditJvmTest {
    private class WriteEchoTool : Tool {
        override val spec = ToolSpec(
            name = "files_write",
            description = "w",
            parametersJson = "{}",
            risk = ToolRisk.WRITE,
        )
        val runs = AtomicInteger(0)
        override suspend fun execute(argumentsJson: String): String {
            runs.incrementAndGet()
            return "OK_SIDE_EFFECT"
        }
    }

    private fun scriptProvider(ids: List<String>): ModelProvider {
        val calls = AtomicInteger(0)
        return object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                return if (calls.incrementAndGet() == 1) {
                    ModelResponse(content = "", toolCalls = ids.map { ToolCall(it, "files_write", "{}") })
                } else {
                    ModelResponse(content = "done")
                }
            }
        }
    }

    @Test
    fun partialCommitWithSiblingsDoesNotDuplicateAlreadyPersistedToolRow(): Unit = runBlocking {
        val tool = WriteEchoTool()
        val persistErr = IllegalStateException("row inserted but post-insert step failed")
        val persistedRows = mutableListOf<AgentMessage>()
        val engine = AgentEngine(scriptProvider(listOf("tc-p", "tc-s")), ToolRegistry(listOf(tool)), approval = { _, _ -> true }, maxSteps = 4)
        val outcome = runCatching {
            engine.run(listOf(AgentMessage(AgentRole.USER, "write two")), onMessage = msgHandler@{ msg ->
                val cid = msg.clientMessageId
                if (cid != null && persistedRows.any { it.clientMessageId == cid }) return@msgHandler
                if (msg.role == AgentRole.TOOL && msg.toolCallId == "tc-p" && msg.content == "OK_SIDE_EFFECT") {
                    persistedRows += msg
                    throw persistErr
                }
                persistedRows += msg
            })
        }
        assertSame(persistErr, outcome.exceptionOrNull())
        val rowsP = persistedRows.filter { it.role == AgentRole.TOOL && it.toolCallId == "tc-p" }
        assertEquals(
            "成功行已按 clientMessageId 提交后，恢复流程不得用新 clientMessageId 再插一条取消行覆盖语义",
            1,
            rowsP.size,
        )
        assertEquals("OK_SIDE_EFFECT", rowsP.single().content)
        assertEquals(false, rowsP.single().toolIsError)
        val rowsS = persistedRows.filter { it.role == AgentRole.TOOL && it.toolCallId == "tc-s" }
        assertEquals("兄弟未答调用 tc-s 必须补齐取消配对", 1, rowsS.size)
        assertEquals(true, rowsS.single().toolIsError)
    }

    @Test
    fun singleToolResultPersistSuccessStoresOnceWithoutRecovery(): Unit = runBlocking {
        val tool = WriteEchoTool()
        val emitted = mutableListOf<AgentMessage>()
        val engine = AgentEngine(scriptProvider(listOf("tc-ok")), ToolRegistry(listOf(tool)), approval = { _, _ -> true }, maxSteps = 2)
        engine.run(listOf(AgentMessage(AgentRole.USER, "write ok")), onMessage = { msg -> emitted += msg })
        val toolRows = emitted.filter { it.role == AgentRole.TOOL && it.toolCallId == "tc-ok" }
        assertEquals(1, toolRows.size)
        assertEquals("OK_SIDE_EFFECT", toolRows.single().content)
        assertEquals(1, tool.runs.get())
    }
}
