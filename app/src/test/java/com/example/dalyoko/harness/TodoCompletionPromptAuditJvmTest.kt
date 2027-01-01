package com.example.dalyoko.harness

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoCompletionPromptAuditJvmTest {
    @Test
    fun n146_allCompletedPlanDoesNotTellModelToContinueRemainingSteps() = runBlocking {
        val items = listOf(
            TodoItem("读取文件", TodoStatus.COMPLETED),
            TodoItem("汇总结果", TodoStatus.COMPLETED),
        )
        val formatted = TodoPlanCodec.formatForModel(items)
        assertTrue(formatted.contains("2/2 completed"))
        assertFalse(
            "all-completed plan must not instruct model to continue executing remaining steps: $formatted",
            formatted.contains("Continue executing"),
        )

        val toolOut = TodoWriteTool().execute("""{"todos":[{"content":"读取文件","status":"completed"},{"content":"汇总结果","status":"completed"}]}""")
        assertTrue(toolOut.contains("2/2 completed"))
        assertFalse("todo_write tool output must stop telling model to continue when all steps done: $toolOut", toolOut.contains("Continue executing"))

        val emptyFormatted = TodoPlanCodec.formatForModel(emptyList())
        assertFalse(emptyFormatted.contains("Continue executing"))
    }

    @Test
    fun n146_unfinishedPlanStillGuidesModelToContinueRemainingSteps() {
        val partial = listOf(
            TodoItem("已完成", TodoStatus.COMPLETED),
            TodoItem("待完成", TodoStatus.PENDING),
        )
        val formatted = TodoPlanCodec.formatForModel(partial)
        assertTrue(formatted.contains("1/2 completed"))
        assertTrue(formatted.contains("[ ] 待完成"))
        assertTrue(formatted.contains("Continue executing the remaining steps"))
    }
}
