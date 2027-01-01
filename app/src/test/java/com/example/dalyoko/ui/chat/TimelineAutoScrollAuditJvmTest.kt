package com.example.dalyoko.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineAutoScrollAuditJvmTest {
    @Test
    fun timeline_toolResultsAssistantIdsAndRunningChangesDoNotHijackHistoryReading() {
        val s0 = reduceTimelineAutoScroll(
            TimelineAutoScrollState(),
            TimelineAutoScrollEvent.InitialOrConversation("conv-1", 20, "m-20"),
        ).state
        assertEquals(TimelineFollowMode.FOLLOWING, s0.mode)

        val afterDragStart = reduceTimelineAutoScroll(s0, TimelineAutoScrollEvent.DragStarted)
        assertEquals(TimelineFollowMode.READING_HISTORY, afterDragStart.state.mode)
        assertFalse(afterDragStart.scrollToBottom)
        val sHistory = reduceTimelineAutoScroll(afterDragStart.state, TimelineAutoScrollEvent.DragEnded(atBottom = false)).state
        assertEquals(TimelineFollowMode.READING_HISTORY, sHistory.mode)

        // Multi-turn tool round 1..4: tool results and assistant tool-call messages arrive with new IDs while user reads history.
        var state = sHistory
        for (turn in 1..4) {
            val dTool = reduceTimelineAutoScroll(
                state,
                TimelineAutoScrollEvent.MessagesChanged("conv-1", state.messageCount + 1, "tool-result-$turn", lastMessageIsUser = false),
            )
            assertEquals("tool result must not change READING_HISTORY mode", TimelineFollowMode.READING_HISTORY, dTool.state.mode)
            assertFalse("tool result must not trigger scrollToBottom while reading history", dTool.scrollToBottom)

            val dAsst = reduceTimelineAutoScroll(
                dTool.state,
                TimelineAutoScrollEvent.MessagesChanged("conv-1", dTool.state.messageCount + 1, "assistant-$turn", lastMessageIsUser = false),
            )
            assertEquals("new assistant message ID must not force follow while reading history", TimelineFollowMode.READING_HISTORY, dAsst.state.mode)
            assertFalse(dAsst.scrollToBottom)
            state = dAsst.state
        }

        val dRunTrue = reduceTimelineAutoScroll(state, TimelineAutoScrollEvent.RunningChanged(running = true))
        assertEquals("running=true must not flip READING_HISTORY back to FOLLOWING", TimelineFollowMode.READING_HISTORY, dRunTrue.state.mode)
        assertFalse(dRunTrue.scrollToBottom)
        val dRunFalse = reduceTimelineAutoScroll(dRunTrue.state, TimelineAutoScrollEvent.RunningChanged(running = false))
        assertEquals(TimelineFollowMode.READING_HISTORY, dRunFalse.state.mode)
        assertFalse(dRunFalse.scrollToBottom)
        assertEquals("metadata messageCount/lastMessageId must stay in sync without changing follow mode", "assistant-4", state.lastMessageId)
    }

    @Test
    fun timeline_limitWindowGrowthAndUnrelatedCountChangesPreserveHistoryMode() {
        val reading = TimelineAutoScrollState(
            mode = TimelineFollowMode.READING_HISTORY,
            conversationKey = "conv-1",
            messageCount = 50,
            lastMessageId = "m-50",
            initialized = true,
        )
        // Pagination window trims oldest items and adds newer items (count may stay equal or grow without new user message).
        val sameCount = reduceTimelineAutoScroll(reading, TimelineAutoScrollEvent.MessagesChanged("conv-1", 50, "m-50b", lastMessageIsUser = false))
        assertEquals(TimelineFollowMode.READING_HISTORY, sameCount.state.mode)
        assertFalse(sameCount.scrollToBottom)

        val windowGrow = reduceTimelineAutoScroll(reading, TimelineAutoScrollEvent.MessagesChanged("conv-1", 55, "m-55", lastMessageIsUser = false))
        assertEquals(TimelineFollowMode.READING_HISTORY, windowGrow.state.mode)
        assertFalse(windowGrow.scrollToBottom)
    }

    @Test
    fun timeline_userNewMessageBackToBottomAndConversationSwitchResumeFollowing() {
        val history = TimelineAutoScrollState(
            mode = TimelineFollowMode.READING_HISTORY,
            conversationKey = "conv-1",
            messageCount = 20,
            lastMessageId = "m-20",
            initialized = true,
        )

        val userSent = reduceTimelineAutoScroll(
            history,
            TimelineAutoScrollEvent.MessagesChanged("conv-1", 21, "u-new", lastMessageIsUser = true),
        )
        assertEquals(TimelineFollowMode.FOLLOWING, userSent.state.mode)
        assertTrue(userSent.scrollToBottom)

        val backClick = reduceTimelineAutoScroll(history, TimelineAutoScrollEvent.BackToBottomClicked)
        assertEquals(TimelineFollowMode.FOLLOWING, backClick.state.mode)
        assertTrue(backClick.scrollToBottom)

        val switchConv = reduceTimelineAutoScroll(
            history,
            TimelineAutoScrollEvent.MessagesChanged("conv-2", 12, "c2-last", lastMessageIsUser = false),
        )
        assertEquals(TimelineFollowMode.FOLLOWING, switchConv.state.mode)
        assertTrue(switchConv.scrollToBottom)

        val dragEndAtBottom = reduceTimelineAutoScroll(history, TimelineAutoScrollEvent.DragEnded(atBottom = true))
        assertEquals(TimelineFollowMode.FOLLOWING, dragEndAtBottom.state.mode)

        val bottomVisibleIdle = reduceTimelineAutoScroll(history, TimelineAutoScrollEvent.BottomVisibility(atBottom = true, isScrollInProgress = false))
        assertEquals(TimelineFollowMode.FOLLOWING, bottomVisibleIdle.state.mode)
        val bottomVisibleScrolling = reduceTimelineAutoScroll(history, TimelineAutoScrollEvent.BottomVisibility(atBottom = true, isScrollInProgress = true))
        assertEquals(TimelineFollowMode.READING_HISTORY, bottomVisibleScrolling.state.mode)
    }
}
