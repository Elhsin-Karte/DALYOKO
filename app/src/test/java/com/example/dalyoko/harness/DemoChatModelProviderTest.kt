package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoChatModelProviderTest {
    private val provider = DemoChatModelProvider(chunkDelayMillis = 0L)

    @Test
    fun taskModeCallsShowcaseToolThenSummarizesRichMarkdown() = runBlocking {
        val reasoning = StringBuilder()
        val content = StringBuilder()
        val first = provider.complete(
            ModelRequest(
                messages = listOf(AgentMessage(AgentRole.USER, "帮我看看多氮构型")),
                tools = listOf(DemoShowcaseTool.spec),
            ),
        ) { delta -> reasoning.append(delta.reasoning); content.append(delta.content) }

        assertEquals(listOf(DemoShowcaseTool.TOOL_NAME), first.toolCalls.map { it.name })
        assertEquals(first.content, content.toString())
        assertEquals(first.reasoningContent, reasoning.toString())
        assertTrue(first.reasoningContent.isNotBlank())

        val toolResult = DemoShowcaseTool.execute(first.toolCalls.single().argumentsJson)
        assertTrue(toolResult.contains("demo_workspace_scan") || toolResult.contains("演示工作区扫描"))

        val secondContent = StringBuilder()
        val second = provider.complete(
            ModelRequest(
                messages = listOf(
                    AgentMessage(AgentRole.USER, "帮我看看多氮构型"),
                    AgentMessage(AgentRole.ASSISTANT, first.content, toolCalls = first.toolCalls),
                    AgentMessage(AgentRole.TOOL, toolResult, toolCallId = first.toolCalls.single().id),
                ),
                tools = listOf(DemoShowcaseTool.spec),
            ),
        ) { delta -> secondContent.append(delta.content) }

        assertTrue(second.toolCalls.isEmpty())
        assertEquals(second.content, secondContent.toString())
        assertTrue(second.content.length > 120)
        assertTrue(second.content.contains("|") || second.content.contains("$$") || second.content.contains("```"))
        assertTrue(second.content.contains("demo_workspace_scan") || second.content.contains("工作区"))
        assertTrue(second.usageJson.orEmpty().contains("total_tokens"))
    }

    @Test
    fun plainChatNeverEmitsToolCallsAndVariantsCoverTablesCodeAndLatex() = runBlocking {
        val outputs = (0 until 30).map { index ->
            var streamed = ""
            val response = provider.complete(
                ModelRequest(
                    messages = listOf(AgentMessage(AgentRole.USER, "主题编号 $index：${"abcdefghij".take((index % 10) + 1)}")),
                    tools = emptyList(),
                ),
            ) { delta -> streamed += delta.content }
            assertTrue(response.toolCalls.isEmpty())
            assertEquals(response.content, streamed)
            assertFalse(response.content.contains("\$\$\n\n\$\$"))
            response.content
        }
        assertTrue(outputs.any { it.contains("```kotlin") })
        assertTrue(outputs.any { it.contains("| :---") })
    }

    @Test
    fun directAnswerKeywordSkipsToolCallInTaskMode() = runBlocking {
        val response = provider.complete(
            ModelRequest(
                messages = listOf(AgentMessage(AgentRole.USER, "请直接回答，不用工具")),
                tools = listOf(DemoShowcaseTool.spec),
            ),
        )
        assertTrue(response.toolCalls.isEmpty())
        assertTrue(response.content.isNotBlank())
    }
}
