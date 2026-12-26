package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoV4TriggersTest {
    private val tools = listOf(
        ToolSpec(AskUserQuestionTool.TOOL_NAME, "ask", "{}"),
        ToolSpec(SubagentTaskTool.TOOL_NAME, "task", "{}"),
        ToolSpec(SkillReadTool.TOOL_NAME, "skill", "{}"),
        ToolSpec("files_write", "write", "{}", ToolRisk.WRITE),
        ToolSpec(TodoWriteTool.TOOL_NAME, "todo", "{}"),
        DemoShowcaseTool.spec,
    )

    @Test
    fun triggersFireOnlyWhenKeywordAndToolAvailableAndNotYetCalled() = runBlocking {
        val provider = DemoChatModelProvider(chunkDelayMillis = 0L)

        val ask1 = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "请做提问演示")), tools))
        assertEquals(AskUserQuestionTool.TOOL_NAME, ask1.toolCalls.single().name)
        val askArgs = Json.parseToJsonElement(ask1.toolCalls.single().argumentsJson).jsonObject
        assertEquals(2, askArgs["questions"]!!.let { (it as kotlinx.serialization.json.JsonArray).size })

        val noTools = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "请做提问演示")), emptyList()))
        assertTrue(noTools.toolCalls.isEmpty())
        assertNull(noTools.toolCalls.firstOrNull())

        val task1 = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "来个 子代理演示")), tools))
        assertEquals("task", task1.toolCalls.single().name)

        val childReq = ModelRequest(
            listOf(
                AgentMessage(AgentRole.SYSTEM, SubagentTaskTool.SUBAGENT_SYSTEM_MARKER),
                AgentMessage(AgentRole.USER, "探查"),
            ),
            listOf(ToolSpec("files_list", "l", "{}"), ToolSpec("files_read", "r", "{}")),
        )
        val childResp = provider.complete(childReq)
        assertTrue(childResp.toolCalls.isEmpty())
        assertTrue(childResp.content.contains("子代理"))

        val skill1 = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "帮我 skill_read demo")), tools))
        assertEquals("skill_read", skill1.toolCalls.single().name)
        assertTrue(skill1.toolCalls.single().argumentsJson.contains("\"demo\""))

        val write1 = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "执行回滚演示")), tools))
        assertEquals("files_write", write1.toolCalls.single().name)
        assertTrue(write1.toolCalls.single().argumentsJson.contains("demo/rollback-demo.txt"))

        val afterWrite = provider.complete(
            ModelRequest(
                listOf(
                    AgentMessage(AgentRole.USER, "执行回滚演示"),
                    AgentMessage(AgentRole.ASSISTANT, "", toolCalls = write1.toolCalls),
                    AgentMessage(AgentRole.TOOL, "ok", toolCallId = write1.toolCalls.single().id),
                ),
                tools,
            ),
        )
        assertTrue(afterWrite.toolCalls.isEmpty())
        assertTrue(afterWrite.content.contains("回滚文件"))

        val highCtx = provider.complete(ModelRequest(listOf(AgentMessage(AgentRole.USER, "高上下文演示")), emptyList()))
        assertEquals("raw=${highCtx.usageJson}", 100_000L, parseUsageTokensLocal(highCtx.usageJson))
        assertNotNull(highCtx.content)
    }

    private fun parseUsageTokensLocal(raw: String?): Long? {
        if (raw == null) return null
        return Json.parseToJsonElement(raw).jsonObject["prompt_tokens"]?.jsonPrimitive?.content?.toLongOrNull()
    }
}
