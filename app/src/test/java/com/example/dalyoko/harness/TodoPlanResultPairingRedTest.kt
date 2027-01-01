package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoPlanResultPairingRedTest {
    private val conv = "c9-todo-conv"

    private fun user(id: String, parentId: String?, text: String, ts: Long) =
        MessageEntity(id, conv, parentId, MessageRoles.USER, text, createdAt = ts)

    private fun assistantCalls(id: String, parentId: String?, calls: List<ToolCall>, ts: Long) =
        MessageEntity(id, conv, parentId, MessageRoles.ASSISTANT, "", toolCallsJson = encodeToolCalls(calls), createdAt = ts)

    private fun toolResult(id: String, parentId: String?, callId: String, content: String, ts: Long) =
        MessageEntity(id, conv, parentId, MessageRoles.TOOL, content, toolCallId = callId, createdAt = ts)

    private fun todoArgs(content: String, status: String) =
        """{"todos":[{"content":"$content","status":"$status"}]}"""

    @Test
    fun c9CrossTurnReusedCallIdDoesNotApplyDeniedTodoWrite() {
        val oldPlan = todoArgs("旧计划A", "in_progress")
        val deniedPlan = todoArgs("被拒绝的新计划B", "pending")
        val path = listOf(
            user("u1", null, "开始任务", 1L),
            assistantCalls("a1", "u1", listOf(ToolCall("call_0", TodoWriteTool.TOOL_NAME, oldPlan)), 2L),
            toolResult("r1", "a1", "call_0", "Todo list updated (0/1 completed)", 3L),
            user("u2", "r1", "继续", 4L),
            assistantCalls("a2", "u2", listOf(ToolCall("call_0", TodoWriteTool.TOOL_NAME, deniedPlan)), 5L),
            toolResult("r2", "a2", "call_0", "ERROR: Tool call denied by user.", 6L),
        )

        val todos = TodoPlanCodec.latestFromPath(path)
        assertEquals(1, todos.size)
        assertEquals("旧计划A", todos.single().content)
        assertEquals(TodoStatus.IN_PROGRESS, todos.single().status)
    }

    @Test
    fun c9UnrelatedToolSuccessWithSameCallIdDoesNotValidateFailedTodo() {
        val rejectedTodoArgs = todoArgs("从未生效的步骤", "pending")
        val path = listOf(
            user("u1", null, "先读文件再写计划", 1L),
            assistantCalls("aFiles", "u1", listOf(ToolCall("call_1", "files_read", """{"path":"a.txt"}""")), 2L),
            toolResult("rFiles", "aFiles", "call_1", "文件正文内容", 3L),
            assistantCalls("aTodoBad", "rFiles", listOf(ToolCall("call_1", TodoWriteTool.TOOL_NAME, rejectedTodoArgs)), 4L),
            toolResult("rTodoBad", "aTodoBad", "call_1", "ERROR: Invalid tool arguments (tool NOT executed): status invalid", 5L),
        )

        val todos = TodoPlanCodec.latestFromPath(path)
        assertTrue("no todo_write ever succeeded on this branch, expected empty todo card, got $todos", todos.isEmpty())
    }

    @Test
    fun c9LatestSuccessfulTodoWinsAndUncommittedOrErroredLatestIgnoredPositiveControl() {
        val planA = todoArgs("已生效计划A", "in_progress")
        val failedPlanB = todoArgs("执行失败计划B", "pending")
        val uncommittedC = todoArgs("未落库计划C", "pending")
        val path = listOf(
            user("u1", null, "开始", 1L),
            assistantCalls("a1", "u1", listOf(ToolCall("c1", TodoWriteTool.TOOL_NAME, planA)), 2L),
            toolResult("r1", "a1", "c1", "Todo list updated (0/1 completed)", 3L),
            assistantCalls("a2", "r1", listOf(ToolCall("c2", TodoWriteTool.TOOL_NAME, failedPlanB)), 4L),
            toolResult("r2", "a2", "c2", "ERROR: tool failed", 5L),
            assistantCalls("a3", "r2", listOf(ToolCall("c3", TodoWriteTool.TOOL_NAME, uncommittedC)), 6L),
        )

        val todos = TodoPlanCodec.latestFromPath(path)
        assertEquals(1, todos.size)
        assertEquals("已生效计划A", todos.single().content)
    }

    @Test
    fun c9ParallelBatchWhereSiblingFailsStillUsesSucceededTodoWritePositiveControl() {
        val planP = todoArgs("并行批次成功计划", "in_progress")
        val calls = listOf(
            ToolCall("r1c", "files_read", """{"path":"missing.txt"}"""),
            ToolCall("t1c", TodoWriteTool.TOOL_NAME, planP),
        )
        val path = listOf(
            user("u1", null, "边读边列计划", 1L),
            assistantCalls("a1", "u1", calls, 2L),
            toolResult("rFiles", "a1", "r1c", "ERROR: 文件不存在", 3L),
            toolResult("rTodo", "rFiles", "t1c", "Todo list updated (0/1 completed)", 4L),
        )

        val todos = TodoPlanCodec.latestFromPath(path)
        assertEquals(1, todos.size)
        assertEquals("并行批次成功计划", todos.single().content)
    }
}
