package com.example.dalyoko.ui.chat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.local.ApprovalEntity
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.decodeToolCalls
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.DemoShowcaseTool
import com.example.dalyoko.harness.DiffSnippetCodec
import com.example.dalyoko.harness.ToolCatalog
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.harness.ToolSpec
import com.example.dalyoko.harness.siteOf
import com.example.dalyoko.ui.markdown.MarkdownText as RichMarkdownText
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private val TimelineAutoScrollStateSaver = Saver<TimelineAutoScrollState, String>(
    save = { s ->
        listOf(
            s.mode.name,
            s.conversationKey.orEmpty(),
            s.messageCount.toString(),
            s.lastMessageId.orEmpty(),
            s.initialized.toString(),
        ).joinToString("\u001F")
    },
    restore = { raw ->
        val parts = raw.split("\u001F")
        if (parts.size != 5) {
            TimelineAutoScrollState()
        } else {
            TimelineAutoScrollState(
                mode = runCatching { TimelineFollowMode.valueOf(parts[0]) }.getOrDefault(TimelineFollowMode.FOLLOWING),
                conversationKey = parts[1].ifEmpty { null },
                messageCount = parts[2].toIntOrNull() ?: 0,
                lastMessageId = parts[3].ifEmpty { null },
                initialized = parts[4].toBooleanStrictOrNull() ?: false,
            )
        }
    },
)

/**
 * Polished chat timeline for the current branch.
 *
 * @param messages messages on the current path (root -> current leaf). Streaming partials are not
 *   included here; they arrive through [streamingContent] / [streamingReasoning].
 * @param allMessages every message of the conversation, used for the message tree, sibling
 *   navigation and tool-call completeness checks.
 * @param attachments all attachments of the conversation; grouped by message id internally.
 * @param approvals approval records of the conversation, paired with tool calls by run/tool/args.
 * @param running true while a model turn is in flight. While running, per-message actions are
 *   disabled and a generation placeholder replaces the streaming block until content arrives.
 * @param onSelect invoked with the message id of a sibling selected through the branch arrows.
 * @param onEdit invoked with the original user message when its edit action is tapped.
 * @param onRetry invoked with the node to retry: an assistant message (regenerate from its parent
 *   user), an unanswered trailing user message, or an assistant with incomplete tool calls.
 * @param onContinue invoked with an assistant message when "从此继续" is tapped. It is never
 *   invoked for assistant nodes that issued tool calls or when the current path contains an
 *   incomplete tool call.
 * @param modifier layout modifier, defaults to filling the available space.
 * @param onCopied optional feedback hook; a local "已复制" pill is always shown after copying.
 * @param usageByMessage optional pre-parsed usage JSON keyed by message id, overriding
 *   [MessageEntity.usageJson].
 */
@Composable
fun Timeline(
    messages: List<MessageEntity>,
    allMessages: List<MessageEntity>,
    attachments: List<AttachmentEntity>,
    approvals: List<ApprovalEntity>,
    running: Boolean,
    streamingContent: String,
    streamingReasoning: String,
    onSelect: (String) -> Unit,
    onEdit: (MessageEntity) -> Unit,
    onRetry: (MessageEntity) -> Unit,
    onContinue: (MessageEntity) -> Unit,
    modifier: Modifier = Modifier,
    onCopied: () -> Unit = {},
    usageByMessage: Map<String, String> = emptyMap(),
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val context = LocalContext.current

    val attachmentsByMessage = remember(attachments) { attachments.groupBy { it.messageId } }
    val forest = remember(messages, allMessages) { ChatForest(allMessages.ifEmpty { messages }) }
    val timelineItems = remember(messages, allMessages, approvals) {
        buildTimelineItems(messages, allMessages, approvals)
    }

    val hasStreaming = streamingContent.isNotBlank() || streamingReasoning.isNotBlank()
    val showRunning = running && !hasStreaming
    val extraItemCount = (if (hasStreaming) 1 else 0) + (if (showRunning) 1 else 0)
    val itemCount = timelineItems.size + extraItemCount
    val lastMessage = messages.lastOrNull()
    val waitingForTool = running && !hasStreaming && (
        lastMessage?.let { message ->
            message.role == MessageRoles.TOOL ||
                (message.role == MessageRoles.ASSISTANT &&
                    decodeToolCalls(message.toolCallsJson).isNotEmpty())
        } == true
    )

    val bottomThreshold = with(density) { 96.dp.toPx() }
    val conversationKey = messages.firstOrNull()?.conversationId ?: allMessages.firstOrNull()?.conversationId
    var autoState by rememberSaveable(stateSaver = TimelineAutoScrollStateSaver) {
        mutableStateOf(TimelineAutoScrollState())
    }
    val followOutput = autoState.mode == TimelineFollowMode.FOLLOWING
    var copiedTick by remember { mutableIntStateOf(0) }

    val atBottom by remember(itemCount, bottomThreshold) {
        derivedStateOf {
            if (itemCount == 0) return@derivedStateOf true
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
            lastVisible.index >= itemCount - 1 &&
                lastVisible.offset + lastVisible.size <= layout.viewportEndOffset + bottomThreshold
        }
    }
    val currentAtBottom by rememberUpdatedState(atBottom)
    val currentItemCount by rememberUpdatedState(itemCount)
    val scrollInProgress = listState.isScrollInProgress

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collectLatest { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    autoState = reduceTimelineAutoScroll(autoState, TimelineAutoScrollEvent.DragStarted).state
                }
                is DragInteraction.Stop,
                is DragInteraction.Cancel,
                -> {
                    autoState = reduceTimelineAutoScroll(
                        autoState,
                        TimelineAutoScrollEvent.DragEnded(currentAtBottom),
                    ).state
                }
            }
        }
    }
    LaunchedEffect(atBottom, scrollInProgress) {
        autoState = reduceTimelineAutoScroll(
            autoState,
            TimelineAutoScrollEvent.BottomVisibility(atBottom, scrollInProgress),
        ).state
    }
    LaunchedEffect(running) {
        autoState = reduceTimelineAutoScroll(autoState, TimelineAutoScrollEvent.RunningChanged(running)).state
    }
    LaunchedEffect(conversationKey, messages.size, messages.lastOrNull()?.id) {
        val event: TimelineAutoScrollEvent = if (!autoState.initialized || autoState.conversationKey != conversationKey) {
            TimelineAutoScrollEvent.InitialOrConversation(conversationKey, messages.size, messages.lastOrNull()?.id)
        } else {
            TimelineAutoScrollEvent.MessagesChanged(
                conversationKey = conversationKey,
                messageCount = messages.size,
                lastMessageId = messages.lastOrNull()?.id,
                lastMessageIsUser = lastMessage?.role == MessageRoles.USER,
            )
        }
        val decision = reduceTimelineAutoScroll(autoState, event)
        autoState = decision.state
        if (decision.scrollToBottom && currentItemCount > 0) {
            listState.scrollToAbsoluteBottom(currentItemCount)
        }
    }
    LaunchedEffect(
        itemCount,
        messages.size,
        lastMessage?.content?.length,
        lastMessage?.reasoningContent?.length,
        streamingContent.length,
        streamingReasoning.length,
        followOutput,
    ) {
        if (followOutput && itemCount > 0) listState.scrollToAbsoluteBottom(itemCount)
    }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(1_600)
            copiedTick = 0
        }
    }

    val copyText: (String, String) -> Unit = { text, label ->
        if (copyToClipboard(context, label, text)) {
            copiedTick += 1
            onCopied()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (messages.isEmpty() && itemCount == 0) {
            Box(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "还没有消息。发送一条消息开始对话。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().semantics { contentDescription = "消息列表" },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 72.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                items(timelineItems, key = { it.key }) { item ->
                    when (item) {
                        is TimelineItem.User -> UserMessageRow(
                            message = item.message,
                            attachments = attachmentsByMessage[item.message.id].orEmpty(),
                            nodeNumber = forest.nodeNumberOf(item.message.id),
                            siblings = item.siblings,
                            actionsEnabled = !running,
                            isUnansweredTail = item.isUnansweredTail && !running,
                            onSelect = onSelect,
                            onEdit = onEdit,
                            onRetry = onRetry,
                            onCopy = copyText,
                        )

                        is TimelineItem.Assistant -> AssistantMessageRow(
                            message = item.message,
                            attachments = attachmentsByMessage[item.message.id].orEmpty(),
                            nodeNumber = forest.nodeNumberOf(item.message.id),
                            siblings = item.siblings,
                            toolCalls = item.toolCalls,
                            hasIncompleteToolCalls = item.hasIncompleteToolCalls,
                            blockedByEarlierToolCalls = item.blockedByEarlierToolCalls,
                            canContinue = item.canContinue,
                            actionsEnabled = !running,
                            running = running,
                            usageJson = usageByMessage[item.message.id] ?: item.message.usageJson,
                            onSelect = onSelect,
                            onRetry = onRetry,
                            onContinue = onContinue,
                            onCopy = copyText,
                        )

                        is TimelineItem.ToolResult -> ToolResultRow(
                            message = item.message,
                            nodeNumber = forest.nodeNumberOf(item.message.id),
                            siblings = item.siblings,
                            actionsEnabled = !running,
                            onSelect = onSelect,
                        )
                    }
                }
                if (hasStreaming) {
                    item(key = "timeline-streaming") {
                        StreamingAssistantMessage(
                            content = streamingContent,
                            reasoning = streamingReasoning,
                            onCopy = copyText,
                        )
                    }
                }
                if (showRunning) {
                    item(key = "timeline-running") {
                        RunningPlaceholder(waitingForTool = waitingForTool)
                    }
                }
            }
        }

        if (!atBottom && itemCount > 0) {
            FilledTonalButton(
                onClick = {
                    autoState = reduceTimelineAutoScroll(autoState, TimelineAutoScrollEvent.BackToBottomClicked).state
                    scope.launch {
                        listState.scrollToAbsoluteBottom(itemCount)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(
                    Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("回到底部")
            }
        }

        if (copiedTick > 0) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (!atBottom && itemCount > 0) 64.dp else 12.dp),
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                tonalElevation = 4.dp,
            ) {
                Text(
                    text = "已复制",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/**
 * Scrolls to the true absolute bottom of a [LazyColumn], including the bottom content padding.
 * `scrollToItem` alone aligns the last item's top with the viewport top, which leaves the lower
 * part of an item taller than the viewport (or its bottom padding) off-screen. Jumping to the
 * last item and then scrolling past it lets LazyColumn clamp to its maximum scroll position.
 */
internal suspend fun LazyListState.scrollToAbsoluteBottom(itemCount: Int) {
    if (itemCount <= 0) return
    val before = layoutInfo
    if (!canScrollForward && before.visibleItemsInfo.isNotEmpty() && before.visibleItemsInfo.last().index == itemCount - 1) return
    if (before.visibleItemsInfo.lastOrNull { it.index == itemCount - 1 } == null) {
        scrollToItem(itemCount - 1)
    }
    val layout = layoutInfo
    val lastItem = layout.visibleItemsInfo.lastOrNull { it.index == itemCount - 1 } ?: return
    scrollBy(layout.viewportEndOffset.toFloat() + lastItem.size)
}

// ---------------------------------------------------------------------------
// Timeline model
// ---------------------------------------------------------------------------

internal data class TimelineToolCall(
    val call: ToolCall,
    /** Tool result that follows this call on the current path, if any. */
    val result: MessageEntity?,
    /** True when a result for this call id exists anywhere in the conversation. */
    val hasStoredResult: Boolean,
    val approval: ApprovalEntity?,
    val conversationApproved: Boolean,
    val spec: ToolSpec?,
)

internal sealed interface TimelineItem {
    val key: String
    val message: MessageEntity
    val siblings: SiblingNavigation?

    data class User(
        override val message: MessageEntity,
        override val siblings: SiblingNavigation?,
        val isUnansweredTail: Boolean,
    ) : TimelineItem {
        override val key: String = "user-${message.id}"
    }

    data class Assistant(
        override val message: MessageEntity,
        override val siblings: SiblingNavigation?,
        val toolCalls: List<TimelineToolCall>,
        /** A tool call of this assistant has no result on the current path. */
        val hasIncompleteToolCalls: Boolean,
        /** An earlier assistant on the current path has an incomplete tool call. */
        val blockedByEarlierToolCalls: Boolean,
        val canContinue: Boolean,
    ) : TimelineItem {
        override val key: String = "assistant-${message.id}"
    }

    data class ToolResult(
        override val message: MessageEntity,
        override val siblings: SiblingNavigation?,
    ) : TimelineItem {
        override val key: String = "tool-${message.id}"
    }
}

/**
 * Groups each assistant's tool calls with the tool results that follow it on the current path.
 * Calls without a paired path result make the path incomplete: neither that assistant nor any
 * assistant after it can "continue from here". Tool results that cannot be paired stay visible as
 * standalone cards. Cycles and unknown roles never drop messages.
 */
internal fun buildTimelineItems(
    messages: List<MessageEntity>,
    allMessages: List<MessageEntity>,
    approvals: List<ApprovalEntity>,
): List<TimelineItem> {
    if (messages.isEmpty()) return emptyList()
    val forest = ChatForest(allMessages.ifEmpty { messages })
    val everyMessage = allMessages.ifEmpty { messages }
    val approvalsByRun = approvals.groupBy { it.runId }
    val approvalsByMessage = approvals.groupBy { it.messageId }
    val storedResultsByCall = everyMessage
        .asSequence()
        .filter { it.role == MessageRoles.TOOL && !it.toolCallId.isNullOrBlank() }
        .groupBy { it.toolCallId.orEmpty() }

    val usedApprovalIds = HashSet<String>()
    val consumedToolIds = HashSet<String>()
    val result = ArrayList<TimelineItem>()
    var pathHasIncompleteTools = false
    var index = 0

    while (index < messages.size) {
        val message = messages[index]
        when (message.role) {
            MessageRoles.USER -> {
                result += TimelineItem.User(
                    message = message,
                    siblings = forest.siblingNavigation(message.id),
                    isUnansweredTail = index == messages.lastIndex,
                )
                index += 1
            }

            MessageRoles.ASSISTANT -> {
                val calls = decodeToolCalls(message.toolCallsJson)

                // Only the contiguous tool messages directly after the assistant belong to it.
                val followingTools = ArrayList<MessageEntity>()
                var cursor = index + 1
                while (cursor < messages.size && messages[cursor].role == MessageRoles.TOOL) {
                    followingTools += messages[cursor]
                    cursor += 1
                }
                val usedFollowingIds = HashSet<String>()

                val runApprovals = if (message.runId != null) {
                    approvalsByRun[message.runId].orEmpty().sortedBy { it.createdAt }
                } else {
                    approvalsByMessage[message.id].orEmpty().sortedBy { it.createdAt }
                }

                val toolCalls = calls.map { call ->
                    var paired = followingTools.firstOrNull { tool ->
                        tool.id !in usedFollowingIds && tool.toolCallId == call.id
                    }
                    if (paired == null) {
                        paired = followingTools.firstOrNull { tool ->
                            tool.id !in usedFollowingIds && tool.toolCallId.isNullOrBlank()
                        }
                    }
                    if (paired != null) usedFollowingIds += paired.id

                    var approval = runApprovals.firstOrNull { candidate ->
                        candidate.id !in usedApprovalIds &&
                            candidate.toolName == call.name &&
                            candidate.argumentsJson == call.argumentsJson
                    }
                    if (approval == null) {
                        approval = approvalsByMessage[message.id].orEmpty().firstOrNull { candidate ->
                            candidate.id !in usedApprovalIds &&
                                candidate.toolName == call.name &&
                                candidate.argumentsJson == call.argumentsJson
                        }
                    }
                    if (approval != null) usedApprovalIds += approval.id

                    val spec = ToolCatalog.tools.firstOrNull { it.spec.name == call.name }?.spec
                        ?: DemoShowcaseTool.spec.takeIf { DemoShowcaseTool.spec.name == call.name }
                    val callSite = if (spec?.risk == ToolRisk.NETWORK) siteOf(call.argumentsJson) else null
                    TimelineToolCall(
                        call = call,
                        result = paired,
                        hasStoredResult = storedResultsByCall[call.id]?.isNotEmpty() == true,
                        approval = approval,
                        conversationApproved = callSite != null && approvals.any {
                            it.toolName == call.name &&
                                it.decision == "ALLOW_CONVERSATION" &&
                                it.scope == "SITE:$callSite"
                        },
                        spec = spec,
                    )
                }
                consumedToolIds += usedFollowingIds

                val localIncomplete = toolCalls.any { it.result == null }
                val blockedByEarlier = pathHasIncompleteTools
                result += TimelineItem.Assistant(
                    message = message,
                    siblings = forest.siblingNavigation(message.id),
                    toolCalls = toolCalls,
                    hasIncompleteToolCalls = localIncomplete,
                    blockedByEarlierToolCalls = blockedByEarlier,
                    // "Continue from here" selects this node as the branch position. Tool-call
                    // assistants and process steps are not valid branch positions, so only a
                    // complete, call-free answer with no incomplete tool calls upstream can continue.
                    canContinue = message.isSelectableNode() &&
                        calls.isEmpty() &&
                        !pathHasIncompleteTools,
                )
                if (localIncomplete) pathHasIncompleteTools = true
                index += 1
            }

            MessageRoles.TOOL -> {
                if (message.id !in consumedToolIds) {
                    result += TimelineItem.ToolResult(
                        message = message,
                        siblings = forest.siblingNavigation(message.id),
                    )
                }
                index += 1
            }

            else -> {
                result += TimelineItem.ToolResult(
                    message = message,
                    siblings = forest.siblingNavigation(message.id),
                )
                index += 1
            }
        }
    }
    return result
}

// ---------------------------------------------------------------------------
// Rows
// ---------------------------------------------------------------------------

@Composable
private fun UserMessageRow(
    message: MessageEntity,
    attachments: List<AttachmentEntity>,
    nodeNumber: Int?,
    siblings: SiblingNavigation?,
    actionsEnabled: Boolean,
    isUnansweredTail: Boolean,
    onSelect: (String) -> Unit,
    onEdit: (MessageEntity) -> Unit,
    onRetry: (MessageEntity) -> Unit,
    onCopy: (String, String) -> Unit,
) {
    val meta = buildList {
        nodeNumber?.let { add("#$it") }
        formatTimestamp(message.createdAt).takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" · ")
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.content.isNotBlank() || attachments.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = RoundedCornerShape(
                        topStart = 20.dp,
                        topEnd = 20.dp,
                        bottomStart = 20.dp,
                        bottomEnd = 6.dp,
                    ),
                    modifier = Modifier
                        .padding(start = 36.dp)
                        .widthIn(max = 340.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (message.content.isNotBlank()) {
                            SelectionContainer {
                                Text(
                                    text = message.content,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                        }
                        if (attachments.isNotEmpty()) {
                            ImportedAttachments(attachments)
                        }
                    }
                }
            }
        }
        ImportedFragmentsBlock(message.fragmentsJson)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, end = 2.dp),
                )
            }
            if (message.content.isNotBlank()) {
                CompactIconButton(
                    icon = Icons.Outlined.ContentCopy,
                    contentDescription = "复制",
                    enabled = actionsEnabled,
                    onClick = { onCopy(message.content, "复制消息") },
                )
            }
            CompactIconButton(
                icon = Icons.Outlined.Edit,
                contentDescription = "编辑",
                enabled = actionsEnabled,
                onClick = { onEdit(message) },
            )
            if (isUnansweredTail) {
                TextButton(
                    onClick = { onRetry(message) },
                    enabled = actionsEnabled,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("重试回答", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        SiblingNavigationBar(
            navigation = siblings,
            enabled = actionsEnabled,
            isUser = true,
            onSelect = onSelect,
        )
    }
}

@Composable
private fun AssistantMessageRow(
    message: MessageEntity,
    attachments: List<AttachmentEntity>,
    nodeNumber: Int?,
    siblings: SiblingNavigation?,
    toolCalls: List<TimelineToolCall>,
    hasIncompleteToolCalls: Boolean,
    blockedByEarlierToolCalls: Boolean,
    canContinue: Boolean,
    actionsEnabled: Boolean,
    running: Boolean,
    usageJson: String?,
    onSelect: (String) -> Unit,
    onRetry: (MessageEntity) -> Unit,
    onContinue: (MessageEntity) -> Unit,
    onCopy: (String, String) -> Unit,
) {
    val context = LocalContext.current
    var showUsage by rememberSaveable(message.id) { mutableStateOf(false) }
    val usage = remember(usageJson) { parseUsage(usageJson) }
    val hasUsage = !usageJson.isNullOrBlank()
    val showContinue = canContinue
    val hasContent = message.content.isNotBlank()

    val meta = buildList {
        nodeNumber?.let { add("#$it") }
        val original = message.originalNodeNumber()
        if (original != null && original != nodeNumber?.toString()) add("原 #$original")
        formatTimestamp(message.createdAt).takeIf { it.isNotBlank() }?.let { add(it) }
        message.model?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" · ")

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AssistantIdentity(
            meta = meta,
            imported = message.source == "IMPORT",
        )
        if (!message.reasoningContent.isNullOrBlank()) {
            ReasoningCard(
                reasoning = message.reasoningContent.orEmpty(),
                messageId = message.id,
                streaming = false,
            )
        }
        if (hasContent) {
            RichMarkdownText(
                source = message.content,
                onCopyCode = { code -> onCopy(code, "复制代码") },
            )
        }
        if (toolCalls.isNotEmpty()) {
            ToolCallGroupCard(
                messageId = message.id,
                toolCalls = toolCalls,
                hasIncompleteToolCalls = hasIncompleteToolCalls,
                running = running,
                actionsEnabled = actionsEnabled,
                onRetry = { onRetry(message) },
            )
            val writtenPaths = remember(toolCalls) {
                com.example.dalyoko.ui.files.collectWrittenPaths(
                    toolCalls.map { tc ->
                        val res = tc.result
                        val ok = res != null && !res.content.startsWith("ERROR:") &&
                            res.content != com.example.dalyoko.harness.AgentEngine.CANCELLED_TOOL_RESULT
                        com.example.dalyoko.ui.files.WrittenToolResult(tc.call.name, tc.call.argumentsJson, ok)
                    },
                )
            }
            if (writtenPaths.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "产出文件（路径 + 点击打开 / 打开方式）：",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    writtenPaths.forEach { rel ->
                        com.example.dalyoko.ui.files.WorkspaceFileLinkCard(relativePath = rel)
                    }
                }
            }
        }
        if (blockedByEarlierToolCalls && !hasIncompleteToolCalls) {
            BlockedContinueNotice()
        }
        ImportedFragmentsBlock(message.fragmentsJson)
        if (attachments.isNotEmpty()) {
            ImportedAttachments(attachments)
        }
        if (showUsage) {
            if (usage != null) {
                UsageCard(info = usage)
            } else {
                UsageUnavailableCard()
            }
        }
        messageStatusNotice(message.status)?.let { notice ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                if (actionsEnabled && message.status.uppercase() != "RUNNING") {
                    TextButton(
                        onClick = { onRetry(message) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("重试", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                CompactIconButton(
                    icon = Icons.Outlined.ContentCopy,
                    contentDescription = "复制",
                    enabled = actionsEnabled && hasContent,
                    onClick = { onCopy(message.content, "复制回答") },
                )
                CompactIconButton(
                    icon = Icons.Outlined.Refresh,
                    contentDescription = "重新生成",
                    enabled = actionsEnabled,
                    onClick = { onRetry(message) },
                )
                CompactIconButton(
                    icon = Icons.Outlined.DataUsage,
                    contentDescription = if (showUsage) "收起用量" else "查看用量",
                    enabled = actionsEnabled && hasUsage,
                    tint = if (showUsage) MaterialTheme.colorScheme.primary else null,
                    onClick = { showUsage = !showUsage },
                )
                CompactIconButton(
                    icon = Icons.Outlined.Share,
                    contentDescription = "分享",
                    enabled = actionsEnabled && hasContent,
                    onClick = { shareText(context, message.content, "分享回答") },
                )
            }
            Spacer(Modifier.weight(1f))
            if (showContinue) {
                TextButton(
                    onClick = { onContinue(message) },
                    enabled = actionsEnabled,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("从此继续", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        SiblingNavigationBar(
            navigation = siblings,
            enabled = actionsEnabled,
            isUser = false,
            onSelect = onSelect,
        )
    }
}

@Composable
private fun ToolResultRow(
    message: MessageEntity,
    nodeNumber: Int?,
    siblings: SiblingNavigation?,
    actionsEnabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val isError = message.content.startsWith("ERROR:")
    val isTool = message.role == MessageRoles.TOOL
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = if (isError) colors.errorContainer.copy(alpha = 0.7f) else colors.surfaceVariant.copy(alpha = 0.55f),
            contentColor = if (isError) colors.onErrorContainer else colors.onSurface,
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.Build,
                        contentDescription = null,
                        tint = if (isError) colors.error else colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when {
                            isTool -> "工具结果"
                            message.source == MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE -> "归档消息（未知来源角色，不发送给模型）"
                            message.role == MessageRoles.SYSTEM -> "系统消息"
                            else -> "消息"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (nodeNumber != null) {
                        Text(
                            text = "#$nodeNumber",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                val parsedDiff = remember(message.id, message.content) { DiffSnippetCodec.parse(message.content) }
                if (parsedDiff != null) {
                    DiffLinesCard(parsedDiff.header, parsedDiff.lines, parsedDiff.added, parsedDiff.deleted, maxHeight = 280.dp)
                } else {
                    ExpandableText(
                        text = message.content,
                        collapsedChars = 700,
                        color = if (isError) colors.onErrorContainer else colors.onSurface,
                    )
                }
            }
        }
        SiblingNavigationBar(
            navigation = siblings,
            enabled = actionsEnabled,
            isUser = false,
            onSelect = onSelect,
        )
    }
}

@Composable
private fun StreamingAssistantMessage(
    content: String,
    reasoning: String,
    onCopy: (String, String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AssistantIdentity(meta = "正在回答", imported = false)
        if (reasoning.isNotBlank()) {
            ReasoningCard(
                reasoning = reasoning,
                messageId = "streaming",
                streaming = true,
            )
        }
        if (content.isNotBlank()) {
            RichMarkdownText(
                source = content,
                onCopyCode = { code -> onCopy(code, "复制代码") },
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                text = "正在生成…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RunningPlaceholder(waitingForTool: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Monogram(size = 26)
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(
            text = if (waitingForTool) "正在处理工具结果…" else "正在生成…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AssistantIdentity(
    meta: String,
    imported: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Monogram(size = 26)
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "DALЁKO",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (imported) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = "导入",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun Monogram(size: Int) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "D",
            color = MaterialTheme.colorScheme.onPrimary,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun SiblingNavigationBar(
    navigation: SiblingNavigation?,
    enabled: Boolean,
    isUser: Boolean,
    onSelect: (String) -> Unit,
) {
    if (navigation == null) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactIconButton(
            icon = Icons.AutoMirrored.Outlined.ArrowBack,
            contentDescription = "上一个分支",
            enabled = enabled && navigation.previousId != null,
            onClick = { navigation.previousId?.let(onSelect) },
        )
        Text(
            text = "${navigation.index} / ${navigation.count}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CompactIconButton(
            icon = Icons.AutoMirrored.Outlined.ArrowForward,
            contentDescription = "下一个分支",
            enabled = enabled && navigation.nextId != null,
            onClick = { navigation.nextId?.let(onSelect) },
        )
    }
}

@Composable
private fun CompactIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tint: Color? = null,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(36.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(19.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// Reasoning, tools, usage
// ---------------------------------------------------------------------------

@Composable
private fun ReasoningCard(
    reasoning: String,
    messageId: String,
    streaming: Boolean,
) {
    var expanded by rememberSaveable(messageId, streaming) { mutableStateOf(streaming) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable { expanded = !expanded },
        color = colors.surfaceVariant.copy(alpha = 0.65f),
        shape = shape,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.Psychology,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = when {
                        streaming -> "正在思考…"
                        expanded -> "收起思考过程"
                        else -> "查看思考过程"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded && reasoning.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        text = reasoning,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallGroupCard(
    messageId: String,
    toolCalls: List<TimelineToolCall>,
    hasIncompleteToolCalls: Boolean,
    running: Boolean,
    actionsEnabled: Boolean,
    onRetry: () -> Unit,
) {
    var expanded by rememberSaveable(messageId) { mutableStateOf(true) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val completedCount = toolCalls.count { it.result != null }
    val summary = buildString {
        append(toolCalls.size).append(" 次调用 · ").append(completedCount).append(" 个结果")
        if (hasIncompleteToolCalls) append(if (running) " · 等待结果" else " · 未完成")
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceVariant.copy(alpha = 0.55f),
        shape = shape,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { expanded = !expanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Outlined.Build,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text("工具调用", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (hasIncompleteToolCalls) {
                    if (running) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = "工具调用未完成",
                            tint = colors.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "收起工具调用" else "展开工具调用",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (expanded) {
                toolCalls.forEachIndexed { index, call ->
                    if (index > 0) {
                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                    }
                    ToolCallSection(call = call, running = running)
                }
            }
            if (hasIncompleteToolCalls) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = if (running) colors.onSurfaceVariant else colors.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = if (running) {
                            "工具调用尚未全部完成，完成后才能从此继续。"
                        } else {
                            "工具调用尚未全部完成，不能从此继续。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (running) colors.onSurfaceVariant else colors.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (!running) {
                        TextButton(
                            onClick = onRetry,
                            enabled = actionsEnabled,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("重试", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallSection(
    call: TimelineToolCall,
    running: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val status = toolApprovalStatus(call)
    val denied = call.approval?.decision == "DENY"
    val spec = call.spec
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = call.call.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(50),
                color = when {
                    denied -> colors.errorContainer
                    status == "未记录审批" -> colors.surfaceVariant
                    else -> colors.primaryContainer
                },
                contentColor = when {
                    denied -> colors.onErrorContainer
                    status == "未记录审批" -> colors.onSurfaceVariant
                    else -> colors.onPrimaryContainer
                },
            ) {
                Text(
                    text = status,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
        if (spec != null) {
            Text(
                text = "${spec.description} · 风险：${riskLabel(spec.risk)}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        Text(
            text = "参数",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = colors.surface.copy(alpha = 0.7f),
            shape = RoundedCornerShape(10.dp),
        ) {
            ExpandableText(
                text = prettyJson(call.call.argumentsJson),
                collapsedChars = 420,
                monospace = true,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
        val result = call.result
        if (result != null) {
            val resultIsError = result.content.startsWith("ERROR:")
            Text(
                text = if (resultIsError) "结果（错误）" else "结果",
                style = MaterialTheme.typography.labelSmall,
                color = if (resultIsError) colors.error else colors.onSurfaceVariant,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = if (resultIsError) {
                    colors.errorContainer.copy(alpha = 0.6f)
                } else {
                    colors.surface.copy(alpha = 0.7f)
                },
                shape = RoundedCornerShape(10.dp),
            ) {
                val parsedDiff = remember(result.id, result.content) { DiffSnippetCodec.parse(result.content) }
                if (parsedDiff != null) {
                    DiffLinesCard(
                        parsedDiff.header,
                        parsedDiff.lines,
                        parsedDiff.added,
                        parsedDiff.deleted,
                        maxHeight = 280.dp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                } else {
                    ExpandableText(
                        text = result.content,
                        collapsedChars = 700,
                        color = if (resultIsError) colors.onErrorContainer else colors.onSurface,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                    Text(
                        text = "等待工具结果…",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = colors.error,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (call.hasStoredResult) {
                            "当前路径上没有对应的工具结果（可能在其他分支）"
                        } else {
                            "未收到工具结果"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun BlockedContinueNotice() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            Icons.Outlined.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = "当前路径上有未完成的工具调用，暂不能从此继续。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ExpandableText(
    text: String,
    collapsedChars: Int,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    var expanded by remember(text) { mutableStateOf(false) }
    val isLong = text.length > collapsedChars
    val shown = if (expanded || !isLong) text else text.take(collapsedChars).trimEnd() + "…"
    Column(modifier = modifier) {
        SelectionContainer {
            Text(
                text = shown,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (monospace) FontFamily.Monospace else null,
                color = color,
            )
        }
        if (isLong) {
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text(
                    text = if (expanded) "收起" else "展开全部",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Usage
// ---------------------------------------------------------------------------

private data class UsageInfo(
    val prompt: Long?,
    val completion: Long?,
    val total: Long?,
    val cached: Long?,
    val missed: Long?,
    val reasoning: Long?,
)

private fun parseUsage(raw: String?): UsageInfo? {
    if (raw.isNullOrBlank()) return null
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
    val prompt = obj.usageLong("prompt_tokens") ?: obj.usageLong("input_tokens")
    val completion = obj.usageLong("completion_tokens") ?: obj.usageLong("output_tokens")
    val total = obj.usageLong("total_tokens")
        ?: if (prompt != null && completion != null) prompt + completion else null
    val cached = obj.usageLong("prompt_cache_hit_tokens")
        ?: (obj["prompt_tokens_details"] as? JsonObject)?.usageLong("cached_tokens")
    val missed = obj.usageLong("prompt_cache_miss_tokens")
    val reasoning = (obj["completion_tokens_details"] as? JsonObject)
        ?.usageLong("reasoning_tokens")
        ?: obj.usageLong("reasoning_tokens")
    if (prompt == null && completion == null && total == null && cached == null && reasoning == null) {
        return null
    }
    return UsageInfo(
        prompt = prompt,
        completion = completion,
        total = total,
        cached = cached,
        missed = missed,
        reasoning = reasoning,
    )
}

private fun JsonObject.usageLong(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

@Composable
private fun UsageUnavailableCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
    ) {
        Text(
            text = "用量数据无法解析",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun UsageCard(info: UsageInfo) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.DataUsage,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text("本次 Token 用量", style = MaterialTheme.typography.titleSmall)
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                UsageMetric("输入", info.prompt, Modifier.weight(1f))
                UsageMetric("输出", info.completion, Modifier.weight(1f))
                UsageMetric("合计", info.total, Modifier.weight(1f))
            }
            val prompt = info.prompt
            val completion = info.completion
            if (prompt != null && completion != null && prompt + completion > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceVariant),
                ) {
                    if (prompt > 0) {
                        Box(
                            modifier = Modifier
                                .weight(prompt.toFloat())
                                .fillMaxHeight()
                                .background(colors.primary),
                        )
                    }
                    if (completion > 0) {
                        Box(
                            modifier = Modifier
                                .weight(completion.toFloat())
                                .fillMaxHeight()
                                .background(colors.tertiary),
                        )
                    }
                }
            }
            val details = buildList {
                info.cached?.let { add("缓存命中" to it) }
                info.missed?.let { add("缓存未命中" to it) }
                info.reasoning?.let { add("思考输出" to it) }
            }
            details.forEach { (label, value) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(label, style = MaterialTheme.typography.bodySmall)
                    Text(formatTokenCount(value), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun UsageMetric(label: String, value: Long?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value?.let(::formatTokenCount) ?: "—",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatTokenCount(value: Long): String =
    NumberFormat.getIntegerInstance(Locale.CHINA).format(value)

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

private fun toolApprovalStatus(call: TimelineToolCall): String = when {
    call.approval?.decision == "DENY" -> "已拒绝"
    call.approval != null -> timelineApprovalLabel(call.approval.decision)
    call.spec?.risk == ToolRisk.READ_ONLY -> "只读 · 自动运行"
    call.conversationApproved -> "本对话允许"
    else -> "未记录审批"
}

private fun timelineApprovalLabel(decision: String): String = when (decision) {
    "ALLOW_ONCE" -> "允许本次"
    "AUTO_ALLOW" -> "自动放行"
    "ALLOW_CONVERSATION" -> "本对话允许"
    "DENY" -> "已拒绝"
    "PLAN_APPROVE_ASK" -> "批准计划·逐次确认"
    "PLAN_APPROVE_AUTO_EDIT" -> "批准计划·自动改文件"
    "PLAN_CONTINUE" -> "继续完善计划"
    "STALE_PLAN_APPROVAL" -> "过期批准已忽略"
    else -> "已记录"
}

private fun riskLabel(risk: ToolRisk): String = when (risk) {
    ToolRisk.READ_ONLY -> "只读"
    ToolRisk.NETWORK -> "联网"
    ToolRisk.WRITE -> "写入"
    ToolRisk.EXECUTE -> "执行"
    ToolRisk.DEVICE -> "设备"
    ToolRisk.CONTROL -> "计划控制"
}

private fun messageStatusNotice(status: String): String? = when (status.uppercase()) {
    "", "COMPLETED", "STREAMING", "FINISHED" -> null
    "FAILED" -> "生成失败，已保留部分内容。"
    "CANCELLED" -> "已停止，已保留部分内容。"
    "INTERRUPTED" -> "生成被中断，已保留部分内容。"
    "MAX_STEPS" -> "已达到最大步骤数。"
    "RUNNING" -> "仍在运行。"
    else -> "状态：$status"
}

private val timelinePrettyJson = Json { prettyPrint = true }

private fun prettyJson(raw: String): String = runCatching {
    timelinePrettyJson.encodeToString(
        JsonElement.serializer(),
        timelinePrettyJson.parseToJsonElement(raw),
    )
}.getOrDefault(raw)

private fun formatTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return runCatching {
        val zone = ZoneId.systemDefault()
        val dateTime = Instant.ofEpochMilli(millis).atZone(zone)
        if (dateTime.toLocalDate() == LocalDate.now(zone)) {
            dateTime.format(DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA))
        } else {
            dateTime.format(DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA))
        }
    }.getOrDefault("")
}

private fun copyToClipboard(context: Context, label: String, text: String): Boolean {
    if (text.isEmpty()) return false
    return runCatching {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)
}

private fun shareText(context: Context, text: String, title: String) {
    if (text.isBlank()) return
    runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, title)
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }
}
