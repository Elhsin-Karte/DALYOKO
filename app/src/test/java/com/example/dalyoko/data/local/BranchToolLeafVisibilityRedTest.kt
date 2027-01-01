package com.example.dalyoko.data.local

import com.example.dalyoko.data.export.ConversationExporter
import com.example.dalyoko.harness.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchToolLeafVisibilityRedTest {
    private fun msg(
        id: String,
        parentId: String?,
        role: String,
        content: String,
        createdAt: Long,
        toolCallsJson: String? = null,
        toolCallId: String? = null,
        status: String = "COMPLETED",
        usageJson: String? = null,
    ) = MessageEntity(
        id = id,
        conversationId = "conv-c7-tool-leaf",
        parentId = parentId,
        role = role,
        content = content,
        toolCallsJson = toolCallsJson,
        toolCallId = toolCallId,
        status = status,
        createdAt = createdAt,
        usageJson = usageJson,
    )

    @Test
    fun c7ToolTailLeafRemainsVisibleWithCompletePathAndCurrentFlag() {
        val calls = encodeToolCalls(
            listOf(
                ToolCall(id = "call_a", name = "files_read", argumentsJson = "{}"),
                ToolCall(id = "call_b", name = "files_read", argumentsJson = "{}"),
            ),
        )
        val all = listOf(
            msg("mA_u1", null, MessageRoles.USER, "请读取两个文件", 1000L),
            msg("mA_a1", "mA_u1", MessageRoles.ASSISTANT, "", 2000L, toolCallsJson = calls),
            msg("mA_t1", "mA_a1", MessageRoles.TOOL, "RESULT_ALPHA_FILE_BODY", 3000L, toolCallId = "call_a"),
            msg("mA_t2", "mA_t1", MessageRoles.TOOL, "RESULT_BETA_FILE_BODY", 4000L, toolCallId = "call_b"),
        )

        val leaves = listLeafSummaries(all, currentLeafId = "mA_t2")
        assertTrue("tool-tail branch must appear in leaf summaries, got ${leaves.size}", leaves.size == 1)
        val summary = leaves.single()
        assertEquals("mA_t2", summary.leafId)
        assertTrue("currentLeafId pointing at the trailing tool result must mark this summary current", summary.isCurrent)
        assertEquals(4, summary.messageCount)
        assertEquals(
            listOf("mA_u1", "mA_a1", "mA_t1", "mA_t2"),
            reconstructBranchPath(all, summary.leafId).map { it.id },
        )
    }

    @Test
    fun c7StreamingContinuationDoesNotDropToolBranchAndMarksCurrent() {
        val calls = encodeToolCalls(listOf(ToolCall(id = "call_s", name = "files_read", argumentsJson = "{}")))
        val all = listOf(
            msg("mB_u1", null, MessageRoles.USER, "读一下配置", 1000L),
            msg("mB_a1", "mB_u1", MessageRoles.ASSISTANT, "", 2000L, toolCallsJson = calls),
            msg("mB_t1", "mB_a1", MessageRoles.TOOL, "TOOL_CONFIG_PAYLOAD_9911", 3000L, toolCallId = "call_s"),
            msg("mB_s1", "mB_t1", MessageRoles.ASSISTANT, "正在根据配置作答", 3500L, status = "STREAMING"),
        )

        for (cur in listOf("mB_t1", "mB_s1")) {
            val leaves = listLeafSummaries(all, currentLeafId = cur)
            assertTrue("tool branch must stay listed while follow-up streams (current=$cur), got ${leaves.size}", leaves.size == 1)
            val s = leaves.single()
            assertEquals("mB_t1", s.leafId)
            assertTrue("branch containing current=$cur must be flagged current", s.isCurrent)
            assertEquals(listOf("mB_u1", "mB_a1", "mB_t1"), reconstructBranchPath(all, s.leafId).map { it.id })
        }

        val convB = ConversationEntity(
            id = "conv-c7-tool-leaf", title = "C7-B", currentLeafId = "mB_s1",
            modelId = "test-model", createdAt = 1L, updatedAt = 1L,
        )
        val md = ConversationExporter.exportAllBranches(convB, all, exportedAtMillis = 1_700_000_000_000L)
        assertFalse("exportAllBranches must not report no branches while tool continuation streams", md.contains("暂无分支消息记录"))
        assertTrue("exportAllBranches must include the tool result from the active branch", md.contains("TOOL_CONFIG_PAYLOAD_9911"))
        assertTrue("exportAllBranches must tag the active branch as current", md.contains("当前活跃分支"))
    }

    @Test
    fun c7ExportAndBranchCountKeepBothNormalAndToolTailBranches() {
        val calls = encodeToolCalls(listOf(ToolCall(id = "call_x", name = "files_read", argumentsJson = "{}")))
        val usage = "{\"prompt_tokens\":12,\"completion_tokens\":5}"
        val all = listOf(
            msg("root_user_c7", null, MessageRoles.USER, "共同问题", 1000L),
            msg("normal_asst_c7", "root_user_c7", MessageRoles.ASSISTANT, "正常完整回答内容", 2000L, usageJson = usage),
            msg("fork_user_c7", "root_user_c7", MessageRoles.USER, "追问查文件", 2500L),
            msg("fork_asst_c7", "fork_user_c7", MessageRoles.ASSISTANT, "", 3000L, toolCallsJson = calls),
            msg("fork_tool_c7", "fork_asst_c7", MessageRoles.TOOL, "UNIQUE_TOOL_RESULT_PAYLOAD_7788", 3500L, toolCallId = "call_x"),
        )

        val leaves = listLeafSummaries(all, currentLeafId = "fork_tool_c7")
        assertEquals(2, leaves.size)
        assertEquals(setOf("normal_asst_c7", "fork_tool_c7"), leaves.map { it.leafId }.toSet())
        assertEquals(1, leaves.count { it.isCurrent })
        assertEquals("fork_tool_c7", leaves.first { it.isCurrent }.leafId)

        val convMain = ConversationEntity(
            id = "conv-c7-tool-leaf", title = "C7-main", currentLeafId = "fork_tool_c7",
            modelId = "test-model", createdAt = 1L, updatedAt = 1L,
        )
        val allMd = ConversationExporter.exportAllBranches(convMain, all, exportedAtMillis = 1_700_000_000_000L)
        assertTrue(allMd.contains("# 分支 1 / 2"))
        assertTrue(allMd.contains("# 分支 2 / 2"))
        assertFalse(allMd.contains("# 分支 1 / 1"))
        assertTrue(allMd.contains("UNIQUE_TOOL_RESULT_PAYLOAD_7788"))
        assertTrue(allMd.contains("正常完整回答内容"))
        assertTrue(allMd.contains("当前活跃分支"))

        val oneMd = ConversationExporter.exportBranch(null, all, leafId = "fork_tool_c7", exportedAtMillis = 1_700_000_000_000L)
        assertTrue("exportBranch header must count both branches", oneMd.contains("分支数：2"))
        assertTrue(oneMd.contains("UNIQUE_TOOL_RESULT_PAYLOAD_7788"))

        val cmp = compareBranches(all, leftLeafId = "normal_asst_c7", rightLeafId = "fork_tool_c7")
        assertEquals("root_user_c7", cmp.lcaMessageId)
        assertTrue(cmp.rightOnlyMessages.any { it.id == "fork_asst_c7" })
        assertTrue(cmp.rightOnlyMessages.any { it.id == "fork_tool_c7" })
    }

    @Test
    fun c7CompletedAssistantAndPlainUserLeavesPositiveControl() {
        val calls = encodeToolCalls(listOf(ToolCall(id = "call_p", name = "files_read", argumentsJson = "{}")))
        val u1 = "{\"prompt_tokens\":10,\"completion_tokens\":4}"
        val u2 = "{\"prompt_tokens\":20,\"completion_tokens\":8}"
        val all = listOf(
            msg("pos_u1", null, MessageRoles.USER, "起点问题", 1000L),
            msg("pos_a1", "pos_u1", MessageRoles.ASSISTANT, "", 2000L, toolCallsJson = calls, usageJson = u1),
            msg("pos_t1", "pos_a1", MessageRoles.TOOL, "工具结果正文", 3000L, toolCallId = "call_p"),
            msg("pos_a2", "pos_t1", MessageRoles.ASSISTANT, "工具后的完整回答", 4000L, usageJson = u2),
            msg("pos_u2", "pos_u1", MessageRoles.USER, "另一条追问叶", 4500L),
        )

        val leaves = listLeafSummaries(all, currentLeafId = "pos_a2")
        assertEquals(2, leaves.size)
        assertEquals(setOf("pos_a2", "pos_u2"), leaves.map { it.leafId }.toSet())
        val sA2 = leaves.first { it.leafId == "pos_a2" }
        assertTrue(sA2.isCurrent)
        assertEquals(4, sA2.messageCount)
        assertEquals(30L, sA2.promptTokens)
        assertEquals(12L, sA2.completionTokens)
        for (s in leaves) {
            assertEquals(reconstructBranchPath(all, s.leafId).size, s.messageCount)
        }

        val allMd = ConversationExporter.exportAllBranches(null, all, exportedAtMillis = 1_700_000_000_000L)
        assertTrue(allMd.contains("# 分支 1 / 2"))
        assertTrue(allMd.contains("# 分支 2 / 2"))
    }
}
