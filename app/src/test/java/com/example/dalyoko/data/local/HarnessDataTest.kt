package com.example.dalyoko.data.local

import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessDataTest {
    @Test
    fun reconstructsPathFromCurrentLeafAndIgnoresSiblingBranch() {
        val messages = listOf(
            message(id = "root", parentId = null, role = MessageRoles.USER, content = "root"),
            message(id = "branchA", parentId = "root", role = MessageRoles.ASSISTANT, content = "A"),
            message(id = "branchB", parentId = "root", role = MessageRoles.ASSISTANT, content = "B"),
            message(id = "leaf", parentId = "branchB", role = MessageRoles.USER, content = "leaf"),
        )

        val path = reconstructPath(messages, leafId = "leaf")

        assertEquals(listOf("root", "branchB", "leaf"), path.map { it.id })
    }

    @Test
    fun insertsMissingToolResultsForIncompleteRun() {
        val messages = listOf(
            message(
                id = "assistant",
                parentId = null,
                role = MessageRoles.ASSISTANT,
                content = "",
                toolCallsJson = encodeToolCalls(
                    listOf(ToolCall("call-1", "web_fetch", "{}")),
                ),
            ),
            message(
                id = "user",
                parentId = "assistant",
                role = MessageRoles.USER,
                content = "next question",
            ),
        )

        val agentMessages = messages.toAgentMessages()

        assertEquals(AgentRole.ASSISTANT, agentMessages[0].role)
        assertEquals(AgentRole.TOOL, agentMessages[1].role)
        assertEquals("call-1", agentMessages[1].toolCallId)
        assertTrue(agentMessages[1].content.contains("interrupted"))
        assertEquals(AgentRole.USER, agentMessages[2].role)
    }

    @Test
    fun keepsCompleteToolResultsUntouched() {
        val messages = listOf(
            message(
                id = "assistant",
                parentId = null,
                role = MessageRoles.ASSISTANT,
                content = "",
                toolCallsJson = encodeToolCalls(
                    listOf(ToolCall("call-1", "demo_echo", "{}")),
                ),
            ),
            message(
                id = "tool",
                parentId = "assistant",
                role = MessageRoles.TOOL,
                content = "echo:{}",
                toolCallId = "call-1",
            ),
        )

        val agentMessages = messages.toAgentMessages()

        assertEquals(2, agentMessages.size)
        assertEquals(AgentRole.TOOL, agentMessages[1].role)
        assertEquals("echo:{}", agentMessages[1].content)
    }

    private fun message(
        id: String,
        parentId: String?,
        role: String,
        content: String,
        toolCallsJson: String? = null,
        toolCallId: String? = null,
    ) = MessageEntity(
        id = id,
        conversationId = "conversation",
        parentId = parentId,
        role = role,
        content = content,
        toolCallsJson = toolCallsJson,
        toolCallId = toolCallId,
        createdAt = 0L,
    )
}
