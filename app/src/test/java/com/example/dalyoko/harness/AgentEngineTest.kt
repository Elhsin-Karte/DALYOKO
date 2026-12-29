package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentEngineTest {
    @Test
    fun runsToolCallThenFinalAnswer() = runBlocking {
        val result = demoAgentEngine().run(
            listOf(AgentMessage(AgentRole.USER, "运行骨架演示")),
        )

        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertTrue(result.finalAnswer?.startsWith("Demo complete.") == true)
        assertEquals(6, result.steps.size)
        assertEquals(2, result.steps.count { it.kind == AgentStepKind.MODEL })
        assertEquals(1, result.steps.count { it.kind == AgentStepKind.TOOL_CALL })
        assertEquals(1, result.steps.count { it.kind == AgentStepKind.APPROVAL })
        assertEquals(1, result.steps.count { it.kind == AgentStepKind.TOOL_RESULT })
        assertEquals(1, result.steps.count { it.kind == AgentStepKind.FINAL })
    }

    @Test
    fun continuesAfterApprovalIsDenied() = runBlocking {
        val engine = AgentEngine(
            provider = DemoModelProvider(),
            tools = ToolRegistry(listOf(DemoTool())),
            approval = { _, _ -> false },
        )
        val emitted = mutableListOf<AgentMessage>()

        val result = engine.run(
            initialMessages = listOf(AgentMessage(AgentRole.USER, "运行骨架演示")),
            onMessage = { emitted += it },
        )

        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertTrue(result.finalAnswer?.startsWith("Demo complete.") == true)
        val deniedTool = emitted.firstOrNull {
            it.role == AgentRole.TOOL && it.content.contains("denied by user")
        }
        assertTrue(deniedTool != null)
        assertEquals(1, emitted.count { it.role == AgentRole.TOOL })
    }

    @Test
    fun failedResultPersistenceDoesNotReportToolFailureAndAskModelToRetry(): Unit = runBlocking {
        val seen = mutableListOf<AgentMessage>()
        val error = runCatching {
            AgentEngine(DemoModelProvider(), ToolRegistry(listOf(DemoTool())), approval = { _, _ -> true }).run(
                initialMessages = listOf(AgentMessage(AgentRole.USER, "test")),
                onMessage = { message ->
                    seen += message
                    if (message.role == AgentRole.TOOL && !message.content.startsWith("ERROR:")) {
                        throw IllegalStateException("cannot persist result")
                    }
                },
            )
        }.exceptionOrNull()
        assertEquals("cannot persist result", error?.message)
        assertEquals(1, seen.count { it.role == AgentRole.TOOL })
        assertEquals(1, seen.count { it.role == AgentRole.ASSISTANT })
    }

    @Test
    fun disabledToolIsRemovedFromRegistry() {
        val enabled = ToolCatalog.enabledTools(setOf("web_fetch"))

        assertTrue(enabled.none { it.spec.name == "web_fetch" })
        assertTrue(enabled.any { it.spec.name == "demo_echo" })
    }

    @Test
    fun rejectsToolNamesOutsideProviderPattern() {
        val failure = runCatching {
            ToolSpec(
                name = "demo.echo",
                description = "invalid",
                parametersJson = "{}",
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }
}
