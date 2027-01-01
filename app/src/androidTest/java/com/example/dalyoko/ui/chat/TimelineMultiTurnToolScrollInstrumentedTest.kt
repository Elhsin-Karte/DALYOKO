package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.encodeToolCalls
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.ui.theme.DalyokoTheme
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI regression coverage for Timeline auto-scroll across multi-turn tool calls.
 * Compiled on JVM/CI without a device; execution requires an Android device/emulator.
 */
@RunWith(AndroidJUnit4::class)
class TimelineMultiTurnToolScrollInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun hasText(text: String): Boolean =
        composeRule.onAllNodesWithText(text, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    private fun assertTextDisplayed(text: String) {
        composeRule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun assertTextAbsent(text: String) {
        val collection = composeRule.onAllNodesWithText(text, useUnmergedTree = true)
        val nodes = collection.fetchSemanticsNodes()
        for (i in nodes.indices) {
            assertFalse("expected '$text' to be off screen", collection[i].isDisplayed())
        }
    }

    private class TimelineHarness {
        val messages = mutableStateOf<List<MessageEntity>>(emptyList())
        val running = mutableStateOf(true)
        val streaming = mutableStateOf("")
        var nextParentId: String = ""
        var nextTimestamp: Long = 1_700_000_000_000L

        fun userTurn(id: String, body: String): MessageEntity {
            val msg = MessageEntity(
                id = id,
                conversationId = "conv-tool-scroll",
                parentId = nextParentId.takeIf { it.isNotBlank() },
                role = MessageRoles.USER,
                content = body,
                createdAt = nextTimestamp,
            )
            nextTimestamp += 1_000L
            nextParentId = id
            return msg
        }

        fun appendToolRound(round: Int): List<MessageEntity> {
            val callId = "call-$round"
            val assistant = MessageEntity(
                id = "a-$round",
                conversationId = "conv-tool-scroll",
                parentId = nextParentId,
                role = MessageRoles.ASSISTANT,
                content = "第 $round 轮工具规划\n\n" + ("工具调用说明段落。".repeat(25)) + "\n\nROUND_${round}_BOTTOM_MARK",
                toolCallsJson = encodeToolCalls(
                    listOf(ToolCall(id = callId, name = "files_search", argumentsJson = "{\"query\":\"q$round\"}")),
                ),
                createdAt = nextTimestamp,
            )
            nextTimestamp += 1_000L
            val toolResult = MessageEntity(
                id = "tool-$round",
                conversationId = "conv-tool-scroll",
                parentId = assistant.id,
                role = MessageRoles.TOOL,
                content = "工具 $round 返回：" + ("检索结果内容".repeat(90)) + "\n\nTOOL_${round}_DONE_MARK",
                toolCallId = callId,
                createdAt = nextTimestamp,
            )
            nextTimestamp += 1_000L
            nextParentId = toolResult.id
            return listOf(assistant, toolResult)
        }
    }

    private fun renderTimeline(h: TimelineHarness) {
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                Timeline(
                    messages = h.messages.value,
                    allMessages = h.messages.value,
                    attachments = emptyList(),
                    approvals = emptyList(),
                    running = h.running.value,
                    streamingContent = h.streaming.value,
                    streamingReasoning = "",
                    onSelect = {},
                    onEdit = {},
                    onRetry = {},
                    onContinue = {},
                    modifier = Modifier.height(420.dp),
                )
            }
        }
    }

    @Test
    fun multiTurnToolCallsDuringReadingHistoryDoNotHijackUntilButtonOrUserMessage() {
        val h = TimelineHarness()
        val initial = mutableListOf<MessageEntity>()
        initial += h.userTurn("u-0", "请先检索并分析资料\n\n" + ("背景材料段落".repeat(80)))
        repeat(4) { initial += h.appendToolRound(it + 1) }
        h.messages.value = initial
        renderTimeline(h)

        composeRule.waitUntil(timeoutMillis = 5_000) {
            !hasText("回到底部") && hasText("ROUND_4_BOTTOM_MARK")
        }
        assertTextAbsent("回到底部")

        // User drags upward to read earlier tool turns: follow mode must disengage.
        composeRule.onNodeWithContentDescription("消息列表").performTouchInput { swipeDown() }
        composeRule.onNodeWithContentDescription("消息列表").performTouchInput { swipeDown() }
        composeRule.waitUntil(timeoutMillis = 5_000) { hasText("回到底部") }
        assertTextDisplayed("回到底部")

        // Rounds 5 and 6 arrive with tool results, running toggles, new assistant IDs and streaming text.
        composeRule.runOnUiThread {
            h.running.value = false
            h.messages.value = h.messages.value + h.appendToolRound(5)
            h.running.value = true
            h.streaming.value = "第 5 轮流式续写\n\n" + ("流式过程内容".repeat(120)) + "\n\nSTREAM_5_HIDDEN_MARK"
        }
        composeRule.waitForIdle()
        assertTextDisplayed("回到底部")
        assertTextAbsent("STREAM_5_HIDDEN_MARK")
        assertTextAbsent("ROUND_5_BOTTOM_MARK")

        composeRule.runOnUiThread {
            h.running.value = false
            h.messages.value = h.messages.value + h.appendToolRound(6)
            h.running.value = true
            h.streaming.value = "第 6 轮流式续写\n\n" + ("更多流式内容".repeat(120)) + "\n\nSTREAM_6_HIDDEN_MARK"
        }
        composeRule.waitForIdle()
        assertTextDisplayed("回到底部")
        assertTextAbsent("STREAM_6_HIDDEN_MARK")
        assertTextAbsent("ROUND_6_BOTTOM_MARK")

        // Explicit button returns to bottom and re-enables following.
        composeRule.onNodeWithText("回到底部", useUnmergedTree = true).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("STREAM_6_HIDDEN_MARK") && !hasText("回到底部")
        }
        assertTextAbsent("回到底部")

        // Reading history again followed by a brand-new USER message resumes auto-follow.
        composeRule.onNodeWithContentDescription("消息列表").performTouchInput { swipeDown() }
        composeRule.onNodeWithContentDescription("消息列表").performTouchInput { swipeDown() }
        composeRule.waitUntil(timeoutMillis = 5_000) { hasText("回到底部") }

        composeRule.runOnUiThread {
            h.streaming.value = ""
            h.messages.value = h.messages.value + h.userTurn("u-new", "基于上面的工具结果继续回答")
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { !hasText("回到底部") }

        composeRule.runOnUiThread {
            val reply = MessageEntity(
                id = "a-final-user-turn",
                conversationId = "conv-tool-scroll",
                parentId = "u-new",
                role = MessageRoles.ASSISTANT,
                content = ("针对新问题的回答段落。".repeat(160)) + "\n\nAFTER_USER_FOLLOW_TAIL",
                createdAt = h.nextTimestamp,
            )
            h.messages.value = h.messages.value + reply
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("AFTER_USER_FOLLOW_TAIL") && !hasText("回到底部")
        }
        assertTextDisplayed("AFTER_USER_FOLLOW_TAIL")
        assertTextAbsent("回到底部")
    }

    @Test
    fun runningTogglesAndNewAssistantIdsKeepFollowingWhenStayingAtBottom() {
        val h = TimelineHarness()
        val initial = mutableListOf<MessageEntity>()
        initial += h.userTurn("u-1", "连续工具任务")
        repeat(4) { initial += h.appendToolRound(it + 1) }
        h.messages.value = initial
        renderTimeline(h)

        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("ROUND_4_BOTTOM_MARK") && !hasText("回到底部")
        }

        // Running false -> true between tool rounds must not reset follow mode or leave stale position.
        composeRule.runOnUiThread { h.running.value = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            h.running.value = true
            h.messages.value = h.messages.value + h.appendToolRound(5)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { !hasText("回到底部") }

        composeRule.runOnUiThread {
            h.running.value = false
            h.messages.value = h.messages.value + h.appendToolRound(6)
            h.running.value = true
            h.streaming.value = ("正在整理最终结论。".repeat(180)) + "\n\nFINAL_STREAMING_TAIL"
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("FINAL_STREAMING_TAIL") && !hasText("回到底部")
        }
        assertTextDisplayed("FINAL_STREAMING_TAIL")
        assertTextAbsent("回到底部")
    }
}
