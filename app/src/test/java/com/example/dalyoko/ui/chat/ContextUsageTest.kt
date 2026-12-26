package com.example.dalyoko.ui.chat

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextUsageTest {
    private fun msg(
        id: String,
        role: String,
        content: String = "content",
        usageJson: String? = null,
    ) = MessageEntity(
        id = id,
        conversationId = "c1",
        parentId = null,
        role = role,
        content = content,
        createdAt = 1L,
        usageJson = usageJson,
    )

    @Test
    fun picksLastAssistantUsageAndSupportsInputTokensFallback() {
        val path = listOf(
            msg("u1", MessageRoles.USER),
            msg("a1", MessageRoles.ASSISTANT, usageJson = """{"prompt_tokens":2000}"""),
            msg("t1", MessageRoles.TOOL),
            msg("u2", MessageRoles.USER),
            msg("a2", MessageRoles.ASSISTANT, usageJson = """{"input_tokens":96000}"""),
            msg("u3", MessageRoles.USER),
        )
        val ratio = contextUsageRatio(path, 128_000)
        assertEquals(0.75f, ratio!!, 0.0001f)
    }

    @Test
    fun returnsNullWhenNoAssistantUsageAvailable() {
        assertNull(contextUsageRatio(listOf(msg("u1", MessageRoles.USER)), 128_000))
        assertNull(
            contextUsageRatio(
                listOf(msg("a1", MessageRoles.ASSISTANT, usageJson = """{"completion_tokens":10}""")),
                128_000,
            ),
        )
        assertNull(contextUsageRatio(emptyList(), 128_000))
    }

    @Test
    fun bannerThresholdBoundaryAtThreeQuarters() {
        assertFalse(shouldShowContextBanner(0.74f, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
        assertFalse(shouldShowContextBanner(0.7499f, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
        assertTrue(shouldShowContextBanner(0.75f, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
        assertTrue(shouldShowContextBanner(0.76f, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
    }

    @Test
    fun bannerSuppressedWhenBusyCompactingCheckpointRootOrDismissed() {
        val ratio = 0.8f
        assertFalse(shouldShowContextBanner(ratio, busy = true, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
        assertFalse(shouldShowContextBanner(ratio, busy = false, compacting = true, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = null))
        assertFalse(
            shouldShowContextBanner(
                ratio, busy = false, compacting = false,
                rootContent = "${CONTEXT_CHECKPOINT_PREFIX}：前文摘要", currentLeafId = "l1", dismissedLeafId = null,
            ),
        )
        assertFalse(shouldShowContextBanner(ratio, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l1", dismissedLeafId = "l1"))
        assertTrue(shouldShowContextBanner(ratio, busy = false, compacting = false, rootContent = "hi", currentLeafId = "l2", dismissedLeafId = "l1"))
    }

    @Test
    fun prewarmRequiresEnabledThresholdAndMinimumPathSize() {
        assertTrue(shouldPrewarmSummary(0.70f, enabled = true, busy = false, compacting = false, pathSize = 4))
        assertFalse(shouldPrewarmSummary(0.69f, enabled = true, busy = false, compacting = false, pathSize = 4))
        assertFalse(shouldPrewarmSummary(0.8f, enabled = false, busy = false, compacting = false, pathSize = 4))
        assertFalse(shouldPrewarmSummary(0.8f, enabled = true, busy = true, compacting = false, pathSize = 4))
        assertFalse(shouldPrewarmSummary(0.8f, enabled = true, busy = false, compacting = true, pathSize = 4))
        assertFalse(shouldPrewarmSummary(0.8f, enabled = true, busy = false, compacting = false, pathSize = 3))
    }
}
