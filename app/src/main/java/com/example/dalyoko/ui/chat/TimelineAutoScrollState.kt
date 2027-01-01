package com.example.dalyoko.ui.chat

enum class TimelineFollowMode { FOLLOWING, READING_HISTORY }

data class TimelineAutoScrollState(
    val mode: TimelineFollowMode = TimelineFollowMode.FOLLOWING,
    val conversationKey: String? = null,
    val messageCount: Int = 0,
    val lastMessageId: String? = null,
    val initialized: Boolean = false,
)

sealed interface TimelineAutoScrollEvent {
    data class InitialOrConversation(
        val conversationKey: String?,
        val messageCount: Int,
        val lastMessageId: String?,
    ) : TimelineAutoScrollEvent

    data class MessagesChanged(
        val conversationKey: String?,
        val messageCount: Int,
        val lastMessageId: String?,
        val lastMessageIsUser: Boolean,
    ) : TimelineAutoScrollEvent

    data class RunningChanged(val running: Boolean) : TimelineAutoScrollEvent
    data object DragStarted : TimelineAutoScrollEvent
    data class DragEnded(val atBottom: Boolean) : TimelineAutoScrollEvent
    data class BottomVisibility(val atBottom: Boolean, val isScrollInProgress: Boolean) : TimelineAutoScrollEvent
    data object BackToBottomClicked : TimelineAutoScrollEvent
}

data class TimelineAutoScrollDecision(
    val state: TimelineAutoScrollState,
    val scrollToBottom: Boolean,
)

fun reduceTimelineAutoScroll(state: TimelineAutoScrollState, event: TimelineAutoScrollEvent): TimelineAutoScrollDecision {
    return when (event) {
        is TimelineAutoScrollEvent.InitialOrConversation -> {
            val shouldFollow = !state.initialized || event.conversationKey != state.conversationKey
            TimelineAutoScrollDecision(
                state = state.copy(
                    mode = if (shouldFollow) TimelineFollowMode.FOLLOWING else state.mode,
                    conversationKey = event.conversationKey,
                    messageCount = event.messageCount,
                    lastMessageId = event.lastMessageId,
                    initialized = true,
                ),
                scrollToBottom = shouldFollow && event.messageCount > 0,
            )
        }
        is TimelineAutoScrollEvent.MessagesChanged -> {
            val isNewUserTail = event.lastMessageIsUser &&
                event.messageCount > state.messageCount &&
                event.lastMessageId != state.lastMessageId
            val shouldFollow = !state.initialized ||
                event.conversationKey != state.conversationKey ||
                isNewUserTail
            TimelineAutoScrollDecision(
                state = state.copy(
                    mode = if (shouldFollow) TimelineFollowMode.FOLLOWING else state.mode,
                    conversationKey = event.conversationKey,
                    messageCount = event.messageCount,
                    lastMessageId = event.lastMessageId,
                    initialized = true,
                ),
                scrollToBottom = shouldFollow && event.messageCount > 0,
            )
        }
        is TimelineAutoScrollEvent.RunningChanged -> TimelineAutoScrollDecision(
            state = state,
            scrollToBottom = false,
        )
        TimelineAutoScrollEvent.DragStarted -> TimelineAutoScrollDecision(
            state = state.copy(mode = TimelineFollowMode.READING_HISTORY),
            scrollToBottom = false,
        )
        is TimelineAutoScrollEvent.DragEnded -> TimelineAutoScrollDecision(
            state = if (event.atBottom) state.copy(mode = TimelineFollowMode.FOLLOWING) else state,
            scrollToBottom = false,
        )
        is TimelineAutoScrollEvent.BottomVisibility -> TimelineAutoScrollDecision(
            state = if (event.atBottom && !event.isScrollInProgress) state.copy(mode = TimelineFollowMode.FOLLOWING) else state,
            scrollToBottom = false,
        )
        TimelineAutoScrollEvent.BackToBottomClicked -> TimelineAutoScrollDecision(
            state = state.copy(mode = TimelineFollowMode.FOLLOWING),
            scrollToBottom = true,
        )
    }
}
