package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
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
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.theme.DalyokoTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TimelineScrollTest {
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

    @Test
    fun helperReachesTrueBottomAndPlainScrollToItemDoesNot() {
        val itemCount = 181 // 180 tall rows + 1 item far taller than the 480.dp viewport
        val listStateHolder = mutableStateOf<LazyListState?>(null)
        val mode = mutableStateOf("initial-bottom")

        composeRule.setContent {
            MaterialTheme {
                val listState = rememberLazyListState()
                listStateHolder.value = listState
                LaunchedEffect(mode.value) {
                    when (mode.value) {
                        "initial-bottom", "bottom" -> listState.scrollToAbsoluteBottom(itemCount)
                        "item-top" -> listState.scrollToItem(itemCount - 1, 0)
                        "noop-empty" -> {
                            listState.scrollToAbsoluteBottom(0)
                            listState.scrollToAbsoluteBottom(-1)
                        }
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(480.dp),
                    contentPadding = PaddingValues(top = 40.dp, bottom = 120.dp),
                    verticalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    items(180) { index ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(260.dp),
                        ) {
                            Text("row-$index")
                        }
                    }
                    item(key = "huge-last") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5_000.dp),
                        ) {
                            Text("huge-top")
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                Text("HELPER_ABSOLUTE_END")
                            }
                        }
                    }
                }
            }
        }

        // Initial scroll reaches the unique bottom marker and true end of scroll range.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("HELPER_ABSOLUTE_END") && listStateHolder.value?.canScrollForward == false
        }
        assertTextDisplayed("HELPER_ABSOLUTE_END")
        assertFalse(listStateHolder.value!!.canScrollForward)

        // Plain scrollToItem(lastIndex) aligns the huge item's top and is NOT at absolute bottom.
        composeRule.runOnUiThread { mode.value = "item-top" }
        composeRule.waitUntil(timeoutMillis = 5_000) { listStateHolder.value?.firstVisibleItemIndex == itemCount - 1 }
        assertTextDisplayed("huge-top")
        assertTextAbsent("HELPER_ABSOLUTE_END")
        assertTrue(listStateHolder.value!!.canScrollForward)

        // Helper again reaches true absolute bottom (including bottom content padding).
        composeRule.runOnUiThread { mode.value = "bottom" }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("HELPER_ABSOLUTE_END") && listStateHolder.value?.canScrollForward == false
        }
        assertTextDisplayed("HELPER_ABSOLUTE_END")
        assertFalse(listStateHolder.value!!.canScrollForward)

        // Non-positive itemCount is a safe no-op and leaves position untouched.
        composeRule.runOnUiThread { mode.value = "noop-empty" }
        composeRule.waitForIdle()
        assertTextDisplayed("HELPER_ABSOLUTE_END")
        assertFalse(listStateHolder.value!!.canScrollForward)
    }

    @Test
    fun timelineInitialEntryStreamingAndButtonReachTrueBottomWithoutHijackingUserScroll() {
        val initialBody = buildString {
            repeat(120) { index ->
                append("合成段落 ").append(index).append(" ").append("正文内容".repeat(8)).append("\n\n")
            }
            append("TIMELINE_INITIAL_BOTTOM")
        }
        val userMsg = MessageEntity(
            id = "u-1",
            conversationId = "conv-synthetic",
            parentId = null,
            role = MessageRoles.USER,
            content = "合成提问",
            createdAt = 1_700_000_000_000L,
        )
        val assistantMsg = MessageEntity(
            id = "a-1",
            conversationId = "conv-synthetic",
            parentId = "u-1",
            role = MessageRoles.ASSISTANT,
            content = initialBody,
            createdAt = 1_700_000_001_000L,
        )
        val streaming = mutableStateOf("")
        val messages = listOf(userMsg, assistantMsg)

        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                Timeline(
                    messages = messages,
                    allMessages = messages,
                    attachments = emptyList(),
                    approvals = emptyList(),
                    running = true,
                    streamingContent = streaming.value,
                    streamingReasoning = "",
                    onSelect = {},
                    onEdit = {},
                    onRetry = {},
                    onContinue = {},
                    modifier = Modifier.height(420.dp),
                )
            }
        }

        // 1. Initial entry reaches the end of a message much taller than the viewport.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("TIMELINE_INITIAL_BOTTOM") && !hasText("回到底部")
        }
        assertTextDisplayed("TIMELINE_INITIAL_BOTTOM")
        assertTextAbsent("回到底部")

        // 2. Streaming item grows taller than the viewport while user is at bottom: keeps following.
        composeRule.runOnUiThread {
            streaming.value = "第一段流式\n\n" + "流式增长内容".repeat(900) + "\n\nSTREAM_MARK_1"
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("STREAM_MARK_1") && !hasText("回到底部")
        }
        assertTextDisplayed("STREAM_MARK_1")
        assertTextAbsent("回到底部")

        composeRule.runOnUiThread {
            streaming.value = streaming.value +
                "\n\n追加流式段落\n\n" + "更多正文".repeat(400) + "\n\nSTREAM_MARK_2"
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("STREAM_MARK_2") && !hasText("回到底部")
        }
        assertTextDisplayed("STREAM_MARK_2")
        assertTextAbsent("回到底部")

        // 3. User manually scrolls upward: follow stops and later streaming growth is not hijacked.
        composeRule.onNodeWithContentDescription("消息列表").performTouchInput { swipeDown() }
        composeRule.waitUntil(timeoutMillis = 5_000) { hasText("回到底部") }
        assertTextDisplayed("回到底部")

        composeRule.runOnUiThread {
            streaming.value = streaming.value + "\n\n后续不应自动跟随\n\nSTREAM_MARK_3_UNSEEN"
        }
        composeRule.waitForIdle()
        assertTextAbsent("STREAM_MARK_3_UNSEEN")
        assertTextDisplayed("回到底部")

        // 4. Explicit back-to-bottom button reaches true absolute bottom for the oversize item.
        composeRule.onNodeWithText("回到底部", useUnmergedTree = true).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("STREAM_MARK_3_UNSEEN") && !hasText("回到底部")
        }
        assertTextDisplayed("STREAM_MARK_3_UNSEEN")
        assertTextAbsent("回到底部")
    }

    @Test
    fun timelineFinalMessageGrowthFollowsWhenAtBottom() {
        val firstText = (0 until 90).joinToString("\n\n") { "段落 $it " + "内容".repeat(10) } +
            "\n\nFINAL_MARK_A"
        val messagesState = mutableStateOf(
            listOf(
                MessageEntity(
                    id = "a-only",
                    conversationId = "conv-synthetic",
                    parentId = null,
                    role = MessageRoles.ASSISTANT,
                    content = firstText,
                    createdAt = 1_700_000_000_000L,
                ),
            ),
        )
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                Timeline(
                    messages = messagesState.value,
                    allMessages = messagesState.value,
                    attachments = emptyList(),
                    approvals = emptyList(),
                    running = true,
                    streamingContent = "",
                    streamingReasoning = "",
                    onSelect = {},
                    onEdit = {},
                    onRetry = {},
                    onContinue = {},
                    modifier = Modifier.height(380.dp),
                )
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("FINAL_MARK_A") && !hasText("回到底部")
        }
        assertTextDisplayed("FINAL_MARK_A")
        assertTextAbsent("回到底部")

        composeRule.runOnUiThread {
            val base = messagesState.value.single()
            messagesState.value = listOf(
                base.copy(content = firstText + "\n\n" + "继续生成正文".repeat(500) + "\n\nFINAL_MARK_B"),
            )
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            hasText("FINAL_MARK_B") && !hasText("回到底部")
        }
        assertTextDisplayed("FINAL_MARK_B")
        assertTextAbsent("回到底部")
    }
}
