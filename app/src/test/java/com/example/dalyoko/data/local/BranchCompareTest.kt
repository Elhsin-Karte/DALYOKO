package com.example.dalyoko.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchCompareTest {
    private fun msg(
        id: String,
        parentId: String?,
        role: String,
        content: String,
        createdAt: Long,
        usageJson: String? = null,
        status: String = "COMPLETED",
    ) = MessageEntity(
        id = id,
        conversationId = "conv-1",
        parentId = parentId,
        role = role,
        content = content,
        status = status,
        usageJson = usageJson,
        createdAt = createdAt,
    )

    private val tree: List<MessageEntity> = listOf(
        msg("m1", null, MessageRoles.USER, "共同问题1", 1000L),
        msg("m2", "m1", MessageRoles.ASSISTANT, "共同回答1", 2000L, """{"prompt_tokens":100,"completion_tokens":20}"""),
        msg("m3", "m2", MessageRoles.USER, "分支A问题", 3000L),
        msg("m4", "m3", MessageRoles.ASSISTANT, "分支A回答", 4000L, """{"input_tokens":50,"output_tokens":10}"""),
        msg("m5", "m4", MessageRoles.USER, "嵌套追问（未回答的叶）", 5000L),
        msg("m6", "m2", MessageRoles.USER, "分支B问题", 6000L),
        msg("m7", "m6", MessageRoles.ASSISTANT, "分支B回答", 7000L, """{"prompt_tokens":30,"completion_tokens":15}"""),
        // Streaming child does not disqualify m7 as a leaf or enter its path.
        msg("s1", "m7", MessageRoles.ASSISTANT, "流式草稿", 8000L, status = "STREAMING"),
    )

    @Test
    fun listLeafSummariesFindsThreeLeavesAndAggregatesTokens() {
        val leaves = listLeafSummaries(tree, currentLeafId = "m5")

        assertEquals(2, leaves.size)
        assertEquals(setOf("m5", "m7"), leaves.map { it.leafId }.toSet())
        // Sorted by lastUpdatedAt descending: m7(7000) > m5(5000).
        assertEquals(listOf("m7", "m5"), leaves.map { it.leafId })

        val m5 = leaves.first { it.leafId == "m5" }
        assertEquals(150L, m5.promptTokens)
        assertEquals(30L, m5.completionTokens)
        assertEquals(3, m5.userTurns)
        assertEquals(5, m5.messageCount)
        assertTrue(m5.isCurrent)
        assertTrue(m5.label.isNotBlank())
        // Streaming-only child must not become a separate leaf or inflate message count.
        val m7 = leaves.first { it.leafId == "m7" }
        assertEquals(4, m7.messageCount)
        assertEquals(130L, m7.promptTokens)
        assertEquals(35L, m7.completionTokens)
    }

    @Test
    fun compareBranchesFindsLcaAndDivergingLists() {
        val cmp = compareBranches(tree, leftLeafId = "m4", rightLeafId = "m7")

        assertEquals("m2", cmp.lcaMessageId)
        assertEquals(2, cmp.commonMessageCount)
        assertEquals(listOf("m3", "m4"), cmp.leftOnlyMessages.map { it.id })
        assertEquals(listOf("m6", "m7"), cmp.rightOnlyMessages.map { it.id })
        assertEquals(4, cmp.left.messageCount)
        assertEquals(4, cmp.right.messageCount)

        assertTrue(cmp.diffLines.any { it.kind == DiffKind.LEFT_ONLY && it.text.contains("分支A回答") })
        assertTrue(cmp.diffLines.any { it.kind == DiffKind.RIGHT_ONLY && it.text.contains("分支B回答") })
        assertFalse(cmp.diffLines.any { it.text.contains("分支A回答") && it.kind == DiffKind.SAME })

        val nested = compareBranches(tree, leftLeafId = "m5", rightLeafId = "m4")
        assertEquals("m4", nested.lcaMessageId)
        assertEquals(4, nested.commonMessageCount)
        assertEquals(listOf("m5"), nested.leftOnlyMessages.map { it.id })
        assertTrue(nested.rightOnlyMessages.isEmpty())
    }

    @Test
    fun diffTextLinesProducesOrderedSameLeftRight() {
        val diff = diffTextLines("共同头\n左侧旧行\n共同尾", "共同头\n右侧新行\n共同尾")

        assertEquals(
            listOf(
                DiffLine(DiffKind.SAME, "共同头"),
                DiffLine(DiffKind.LEFT_ONLY, "左侧旧行"),
                DiffLine(DiffKind.RIGHT_ONLY, "右侧新行"),
                DiffLine(DiffKind.SAME, "共同尾"),
            ),
            diff,
        )

        val fromEmpty = diffTextLines("", "新增1\n新增2")
        assertEquals(listOf(DiffLine(DiffKind.RIGHT_ONLY, "新增1"), DiffLine(DiffKind.RIGHT_ONLY, "新增2")), fromEmpty)
    }

    @Test
    fun reconstructBranchPathHandlesCyclesAndStreaming() {
        val cyclic = listOf(
            msg("a", "b", MessageRoles.USER, "A", 1L),
            msg("b", "a", MessageRoles.ASSISTANT, "B", 2L),
            msg("c", "b", MessageRoles.USER, "C", 3L),
        )
        val start = System.currentTimeMillis()
        val path = reconstructBranchPath(cyclic, "a")
        assertTrue(System.currentTimeMillis() - start < 2000L)
        assertTrue(path.isNotEmpty() && path.size <= 2)

        val streamingChain = listOf(
            msg("u1", null, MessageRoles.USER, "根", 1L),
            msg("st", "u1", MessageRoles.ASSISTANT, "生成中", 2L, status = "STREAMING"),
            msg("u2", "st", MessageRoles.USER, "后续", 3L),
        )
        assertEquals(listOf("u1", "u2"), reconstructBranchPath(streamingChain, "u2").map { it.id })
        assertEquals(emptyList<MessageEntity>(), reconstructBranchPath(streamingChain, null))
        assertNotNull(reconstructBranchPath(streamingChain, "missing"))
        assertTrue(reconstructBranchPath(streamingChain, "missing").isEmpty())
    }

    @Test
    fun diffTextLinesGuardsAgainstOversizedInputsAndTrimsAffixes() {
        val leftLarge = (0 until 500).joinToString("\n") { "L$it" }
        val rightLarge = (0 until 500).joinToString("\n") { "R$it" }
        val start = System.currentTimeMillis()
        val largeDiff = diffTextLines(leftLarge, rightLarge)
        assertTrue("Oversized diff took too long", System.currentTimeMillis() - start < 10_000L)
        assertEquals(1000, largeDiff.size)
        assertEquals(500, largeDiff.count { it.kind == DiffKind.LEFT_ONLY })
        assertEquals(500, largeDiff.count { it.kind == DiffKind.RIGHT_ONLY })

        // Shared affixes are trimmed so an otherwise large input stays LCS-exact in the middle.
        val sharedPrefix = (0 until 600).joinToString("\n") { "P$it" }
        val left = sharedPrefix + "\n左中\n尾"
        val right = sharedPrefix + "\n右中\n尾"
        val trimmedDiff = diffTextLines(left, right)
        assertEquals(603, trimmedDiff.size)
        assertEquals(600, trimmedDiff.take(600).count { it.kind == DiffKind.SAME })
        assertEquals(DiffKind.LEFT_ONLY, trimmedDiff[600].kind)
        assertEquals(DiffKind.RIGHT_ONLY, trimmedDiff[601].kind)
        assertEquals(DiffLine(DiffKind.SAME, "尾"), trimmedDiff.last())
    }
}
