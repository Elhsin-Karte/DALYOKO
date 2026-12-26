package com.example.dalyoko.data.export

import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationExporterTest {
    private val conversation = ConversationEntity(
        id = "conv-1",
        title = "合成测试会话",
        currentLeafId = "leafA2",
        modelId = "deepseek-chat",
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_100_000L,
    )

    private fun msg(
        id: String,
        parentId: String?,
        role: String,
        content: String,
        createdAt: Long,
        reasoning: String? = null,
        toolCalls: String? = null,
        toolCallId: String? = null,
        usage: String? = null,
        status: String = "COMPLETED",
    ) = MessageEntity(
        id = id,
        conversationId = "conv-1",
        parentId = parentId,
        role = role,
        content = content,
        reasoningContent = reasoning,
        toolCallsJson = toolCalls,
        toolCallId = toolCallId,
        usageJson = usage,
        status = status,
        createdAt = createdAt,
    )

    private val messages = listOf(
        msg("u1", null, MessageRoles.USER, "共同起点问题", 1000L),
        msg(
            id = "a1",
            parentId = "u1",
            role = MessageRoles.ASSISTANT,
            content = "调用计算器并给出公式 \$x^2\$ 与 \$\$\\sum_{i=1}^n i\$\$",
            createdAt = 2000L,
            reasoning = "思考正文标记：先算括号",
            toolCalls = """[{"id":"call-1","name":"calculator","argumentsJson":"{\"expr\":\"1+1\"}"}]""",
            usage = """{"prompt_tokens":12,"completion_tokens":4}""",
        ),
        msg("tool1", "a1", MessageRoles.TOOL, "结果含代码围栏：\n```\n2\n```", 3000L, toolCallId = "call-1"),
        msg("leafA1", "tool1", MessageRoles.USER, "左分支独有标记 ALPHA_ONLY", 4000L),
        msg("leafA2", "leafA1", MessageRoles.ASSISTANT, "左分支回答，带损坏usage", 5000L, usage = "{broken-json"),
        msg("leafB1", "tool1", MessageRoles.USER, "旁支独有标记 BETA_ONLY", 6000L),
        msg("badTool", "leafB1", MessageRoles.ASSISTANT, "坏toolCalls测试", 7000L, toolCalls = "{not-valid-json"),
        msg("stream", "badTool", MessageRoles.ASSISTANT, "流式未完成内容", 8000L, status = "STREAMING"),
    )

    @Test
    fun exportBranchContainsOnlyTargetBranchAndFoldsReasoningAndTools() {
        val md = ConversationExporter.exportBranch(
            conversation = conversation,
            allMessages = messages,
            leafId = "leafA1",
            exportedAtMillis = 1_700_000_000_000L,
        )

        assertTrue(md.contains("DALЁKO 本地分支档案导出"))
        assertTrue(md.contains("合成测试会话"))
        assertTrue(md.contains("deepseek-chat"))
        assertTrue(md.contains("共同起点问题"))
        assertTrue(md.contains("ALPHA_ONLY"))
        assertFalse(md.contains("BETA_ONLY"))
        assertFalse(md.contains("流式未完成内容"))

        assertTrue(md.contains("<details>\n<summary>思考过程</summary>\n\n思考正文标记：先算括号\n\n</details>\n\n"))
        assertTrue(md.contains("<summary>工具返回 · call-1</summary>"))
        assertTrue(md.contains("调用工具：`calculator`"))
        assertTrue(md.contains("calculator"))
        // Tool result contains ``` so its fence must be at least 4 backticks.
        assertTrue(md.contains("````text \n结果含代码围栏"))
        // LaTeX preserved verbatim and valid usage line present.
        assertTrue(md.contains("\$x^2\$"))
        assertTrue(md.contains("\$\$\\sum_{i=1}^n i\$\$"))
        assertTrue(md.contains("prompt 12 · completion 4"))
    }

    @Test
    fun includeReasoningFalseOmitsReasoningBody() {
        val md = ConversationExporter.exportBranch(
            conversation = conversation,
            allMessages = messages,
            leafId = "leafA1",
            includeReasoning = false,
        )
        assertFalse(md.contains("思考正文标记"))
        assertFalse(md.contains("<summary>思考过程</summary>"))
        assertTrue(md.contains("ALPHA_ONLY"))
    }

    @Test
    fun codeFencesAdaptToLongestBacktickRun() {
        val fence4 = ConversationExporter.markdownCodeFence("hello\n```\nworld", "kotlin")
        assertTrue(fence4.startsWith("````kotlin \n"))
        assertTrue(fence4.endsWith("\n````"))

        val fence5 = ConversationExporter.markdownCodeFence("````", "")
        assertTrue(fence5.startsWith("`````\n"))

        val plain = ConversationExporter.markdownCodeFence("plain")
        assertEquals("```\nplain\n```", plain)
    }

    @Test
    fun malformedUsageAndToolCallsJsonNeverCrash() {
        val md = ConversationExporter.exportBranch(conversation, messages, "badTool")
        assertTrue(md.contains("坏toolCalls测试"))
        // Corrupted usageJson on leafA2 is omitted cleanly, no crash, and leafA2 still renders.
        val mdA2 = ConversationExporter.exportBranch(conversation, messages, "leafA2")
        assertTrue(mdA2.contains("左分支回答，带损坏usage"))
        assertFalse(mdA2.contains("Token 用量：prompt 0"))
    }

    @Test
    fun exportAllBranchesContainsAllLeafHeadings() {
        val md = ConversationExporter.exportAllBranches(conversation, messages, exportedAtMillis = 1_700_000_000_000L)

        // Non-streaming leaves: leafA2 and badTool (its only child is STREAMING, so badTool stays a leaf). Total 2.
        assertTrue(md.contains("# 分支 1 / 2"))
        assertTrue(md.contains("# 分支 2 / 2"))
        assertTrue(md.contains("leafA2".take(8)))
        assertTrue(md.contains("badTool".take(8)))
        assertTrue(md.contains("当前活跃分支"))
        assertTrue(md.contains("ALPHA_ONLY"))
        assertTrue(md.contains("BETA_ONLY"))
        assertFalse(md.contains("流式未完成内容"))
        assertTrue(md.contains("---"))
    }

    @Test
    fun emptyMessageListReturnsValidDocument() {
        val single = ConversationExporter.exportBranch(conversation, emptyList(), null)
        val all = ConversationExporter.exportAllBranches(null, emptyList())

        assertTrue(single.contains("DALЁKO 本地分支档案导出"))
        assertTrue(all.contains("DALЁKO 本地分支档案导出"))
        assertTrue(all.contains("分支数：0"))
    }
}
