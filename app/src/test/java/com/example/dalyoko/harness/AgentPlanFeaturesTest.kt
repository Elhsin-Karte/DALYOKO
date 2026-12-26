package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPlanFeaturesTest {
    @Test
    fun todoPlanParsesAliasesAndRejectsInvalidPlans() {
        val normal = TodoPlanCodec.parse(
            """{"todos":[{"content":"第一步","status":"completed"},{"content":"第二步","status":"in_progress","activeForm":"正在做第二步"},{"content":"第三步","status":"pending"}]}""",
        )
        assertEquals(3, normal.size)
        assertEquals(TodoStatus.IN_PROGRESS, normal[1].status)
        assertEquals("正在做第二步", normal[1].activeForm)

        val alias = TodoPlanCodec.parse("""{"items":[{"step":"别名步骤","status":"PENDING"}]}""")
        assertEquals("别名步骤", alias.single().content)

        assertTrue(runCatching {
            TodoPlanCodec.parse("""{"todos":[{"content":"a","status":"in_progress"},{"content":"b","status":"in_progress"}]}""")
        }.isFailure)
        assertTrue(runCatching {
            TodoPlanCodec.parse("""{"todos":[{"content":"a","status":"doing"}]}""")
        }.isFailure)
        assertTrue(runCatching {
            TodoPlanCodec.parse("""{"todos":[{"content":"  ","status":"pending"}]}""")
        }.isFailure)
        assertTrue(runCatching { TodoPlanCodec.parse("not json") }.isFailure)
    }

    @Test
    fun todoPlanFormatsAndRecoversLatestCompletedToolResult() = runBlocking {
        val items = listOf(
            TodoItem("已完成项", TodoStatus.COMPLETED),
            TodoItem("进行中项", TodoStatus.IN_PROGRESS, "正在处理"),
            TodoItem("待办项", TodoStatus.PENDING),
        )
        val formatted = TodoPlanCodec.formatForModel(items)
        assertTrue(formatted.contains("[x] 已完成项"))
        assertTrue(formatted.contains("[>] 进行中项"))
        assertTrue(formatted.contains("[ ] 待办项"))
        assertTrue(TodoWriteTool().execute("""{"todos":[{"content":"a","status":"completed"}]}""").contains("1/1 completed"))

        val conv = "c"
        val initialArgs = """{"todos":[{"content":"旧步骤","status":"in_progress"}]}"""
        val newerArgs = """{"todos":[{"content":"新步骤","status":"completed"}]}"""
        val uncommittedArgs = """{"todos":[{"content":"未落库步骤","status":"pending"}]}"""
        fun callRow(id: String, parent: String, callId: String, args: String, createdAt: Long) = MessageEntity(
            id, conv, parent, MessageRoles.ASSISTANT, "",
            toolCallsJson = """[{"id":"$callId","name":"todo_write","argumentsJson":${Json.encodeToString(JsonPrimitive(args))}}]""",
            createdAt = createdAt,
        )
        val cleanPath = listOf(
            MessageEntity("u1", conv, null, MessageRoles.USER, "开始", createdAt = 1),
            callRow("a1", "u1", "t1", initialArgs, 2),
            MessageEntity("r1", conv, "a1", MessageRoles.TOOL, "ok", toolCallId = "t1", createdAt = 3),
            callRow("a2", "r1", "t2", newerArgs, 4),
            MessageEntity("r2", conv, "a2", MessageRoles.TOOL, "ok", toolCallId = "t2", createdAt = 5),
            callRow("a3", "r2", "t3", uncommittedArgs, 6),
        )
        assertEquals("新步骤", TodoPlanCodec.latestFromPath(cleanPath).single().content)
        assertEquals(TodoStatus.IN_PROGRESS, TodoPlanCodec.latestFromPath(cleanPath.take(3)).single().status)
        assertTrue(TodoPlanCodec.latestFromPath(listOf(cleanPath.first())).isEmpty())
    }

    @Test
    fun permissionModesAndContextCompactorHelpersBehave() {
        assertEquals(AgentPermissionMode.ASK, AgentPermissionMode.fromStorage("ask"))
        assertEquals(AgentPermissionMode.AUTO_EDIT, AgentPermissionMode.fromStorage("auto_edit"))
        assertEquals(AgentPermissionMode.PLAN, AgentPermissionMode.fromStorage("plan"))
        assertEquals(AgentPermissionMode.ASK, AgentPermissionMode.fromStorage("unexpected-value"))
        assertEquals(AgentPermissionMode.ASK, AgentPermissionMode.fromStorage(null))

        val conv = "c"
        val longText = "HEAD-MARKER" + "x".repeat(ContextCompactor.MAX_SINGLE_MESSAGE_CHARS + 500) + "TAIL-MARKER"
        val transcript = ContextCompactor.buildTranscript(
            listOf(
                MessageEntity("1", conv, null, MessageRoles.USER, "目标：N4 构型", createdAt = 1),
                MessageEntity("2", conv, "1", MessageRoles.ASSISTANT, "   ", createdAt = 2),
                MessageEntity("3", conv, "2", MessageRoles.ASSISTANT, "", toolCallsJson = "[]", createdAt = 3),
                MessageEntity("4", conv, "3", MessageRoles.TOOL, longText, toolCallId = "t", createdAt = 4),
            ),
        )
        assertTrue(transcript.contains("【用户】\n目标：N4 构型"))
        assertFalse(transcript.contains("【助手】\n   "))
        assertTrue(transcript.contains("PRUNE_MARKER") || transcript.contains("已截断") || transcript.contains("已省略"))
        assertTrue(transcript.contains("HEAD-MARKER") && transcript.contains("TAIL-MARKER"))
        assertTrue(transcript.length < ContextCompactor.MAX_SINGLE_MESSAGE_CHARS + 200)
        val prompt = ContextCompactor.buildUserPrompt(transcript, "重点保留基组")
        assertTrue(prompt.endsWith("重点保留基组"))
        val checkpoint = ContextCompactor.checkpointUserContent("## 1. 用户目标与约束\n保留 N4", 12, "abcdef123456")
        assertTrue(checkpoint.contains("12 条对话"))
        assertTrue(checkpoint.contains("abcdef12"))
    }

    @Test
    fun demoProviderDrivesTodoPlanChainPlanModeAndCompaction() = runBlocking {
        val provider = DemoChatModelProvider(chunkDelayMillis = 0L)
        val todoTool = TodoWriteTool()
        val tools = listOf(todoTool.spec, DemoShowcaseTool.spec)
        val messages = mutableListOf(
            AgentMessage(AgentRole.SYSTEM, AgentSystemPrompts.BASE_TASK),
            AgentMessage(AgentRole.USER, "帮我梳理 N4 笔记"),
        )
        val called = mutableListOf<String>()
        var finished = false
        repeat(6) {
            if (finished) return@repeat
            val response = provider.complete(ModelRequest(messages.toList(), tools))
            if (response.toolCalls.isEmpty()) {
                assertEquals(listOf("todo_write", "demo_workspace_scan", "todo_write"), called)
                assertTrue(response.content.contains("| :---") || response.content.contains("$$"))
                finished = true
                return@repeat
            }
            val call = response.toolCalls.single()
            called += call.name
            messages += AgentMessage(AgentRole.ASSISTANT, response.content, toolCalls = response.toolCalls, reasoningContent = response.reasoningContent)
            val resultText = when (call.name) {
                "todo_write" -> todoTool.execute(call.argumentsJson)
                DemoShowcaseTool.TOOL_NAME -> DemoShowcaseTool.execute(call.argumentsJson)
                else -> error("unexpected tool ${call.name}")
            }
            messages += AgentMessage(AgentRole.TOOL, resultText, toolCallId = call.id)
        }
        assertTrue("demo chain did not terminate within 6 steps", finished)

        val planMessages = listOf(
            AgentMessage(AgentRole.SYSTEM, AgentSystemPrompts.PLAN),
            AgentMessage(AgentRole.USER, "给工作区加一个搜索功能"),
        )
        val planStep1 = provider.complete(ModelRequest(planMessages, listOf(TodoWriteTool().spec)))
        assertEquals("todo_write", planStep1.toolCalls.single().name)
        val planFinal = provider.complete(
            ModelRequest(
                planMessages + AgentMessage(AgentRole.ASSISTANT, "", toolCalls = planStep1.toolCalls) +
                    AgentMessage(AgentRole.TOOL, "ok", toolCallId = planStep1.toolCalls.single().id),
                listOf(TodoWriteTool().spec),
            ),
        )
        assertTrue(planFinal.toolCalls.isEmpty())
        assertTrue(planFinal.content.contains("实施计划（Plan Mode"))
        assertTrue(planFinal.content.contains("未执行任何写入"))

        val compact = provider.complete(
            ModelRequest(
                listOf(
                    AgentMessage(AgentRole.SYSTEM, ContextCompactor.SYSTEM_PROMPT),
                    AgentMessage(AgentRole.USER, ContextCompactor.buildUserPrompt("【用户】\n研究 N4 键长", "保留公式")),
                ),
                tools = emptyList(),
            ),
        )
        assertTrue(compact.toolCalls.isEmpty())
        assertTrue(compact.content.contains("## 1. 用户目标与约束"))
        assertTrue(compact.content.contains("N4"))
    }
}
