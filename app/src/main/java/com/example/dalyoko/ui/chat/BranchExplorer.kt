package com.example.dalyoko.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.decodeToolCalls

/**
 * Bottom sheet that shows the whole message tree of a conversation.
 *
 * Node numbers are assigned in depth-first order (#1, #2, ...). Imported messages also keep
 * their original exported node number (#1..#N in the export), which can be searched too.
 *
 * Only complete questions and answers (user messages, and assistant messages that did not issue
 * tool calls) are selectable: selecting one calls [onSelect] with its message id and the caller
 * decides whether to close the sheet. Tool-call assistants and tool results stay visible for
 * inspection and search, but they are process steps and cannot become the current branch
 * position (the turn planner requires a complete question or answer to continue from).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BranchExplorer(
    allMessages: List<MessageEntity>,
    currentId: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val forest = remember(allMessages) { ChatForest(allMessages) }
    val currentPathIds = remember(forest, currentId) { forest.pathIds(currentId) }
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var query by rememberSaveable { mutableStateOf("") }
    var jumpTick by remember { mutableIntStateOf(0) }
    val rows = remember(forest, query) { forest.search(query) }
    val exactNumber = remember(query) { parseNodeNumberQuery(query) }
    val exactOriginalNumber = remember(query) { parseOriginalNodeNumberQuery(query) }
    val exactNode = remember(rows, exactNumber) { exactNumber?.let { n -> rows.firstOrNull { it.nodeNumber == n } } }
    val exactOriginalNode = remember(rows, exactOriginalNumber) {
        exactOriginalNumber?.let { n -> rows.firstOrNull { it.sourceNumber?.toIntOrNull() == n } }
    }
    val allResultsAreProcess = rows.isNotEmpty() && rows.none { it.selectable }

    LaunchedEffect(rows, jumpTick) {
        if (rows.isEmpty()) return@LaunchedEffect
        if (query.isBlank()) {
            val target = currentId?.let { id -> rows.indexOfFirst { it.message.id == id } } ?: -1
            listState.scrollToItem(if (target >= 0) target else 0)
        } else {
            listState.scrollToItem(0)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxWidth().imePadding()) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("对话分支图", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "${forest.rows.size} 个节点 · ${forest.leaves.size} 个叶分支 · 点击问题或完整回答切换路径",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Text(
                            "工具调用与工具结果是过程节点，只用于查看；历史内容不会被改写",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                    }
                    if (currentId != null && currentId in forest.byId) {
                        TextButton(
                            onClick = {
                                focusManager.clearFocus()
                                query = ""
                                jumpTick += 1
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("定位当前", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    placeholder = {
                        Text(
                            "按节点编号或内容搜索，如 3、#3、原 3、关键词",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Outlined.Search, contentDescription = null)
                    },
                    trailingIcon = if (query.isNotBlank()) {
                        {
                            IconButton(onClick = {
                                focusManager.clearFocus()
                                query = ""
                            }) {
                                Icon(Icons.Outlined.Close, contentDescription = "清除搜索")
                            }
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                )
                if (query.isNotBlank()) {
                    val resultText = when {
                        rows.isEmpty() -> "没有匹配的节点"
                        allResultsAreProcess -> "找到 ${rows.size} 个过程节点 · 只能查看，不能作为分支位置"
                        exactNode != null -> "找到 ${rows.size} 个节点 · 节点 #${exactNode.nodeNumber}"
                        exactOriginalNode != null -> "找到 ${rows.size} 个节点 · 原 #${exactOriginalNode.sourceNumber}"
                        else -> "找到 ${rows.size} 个节点"
                    }
                    Text(
                        resultText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
            }

            when {
                forest.rows.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("还没有消息", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "开始对话后，这里会按消息树列出所有节点和分支。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                rows.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("没有匹配的节点", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "可以输入节点编号（如 3 或 #3）、导入原编号（如 原 3）、原文关键词、消息角色或工具名；过程节点也能搜索，但只有问题或完整回答可以切换。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            focusManager.clearFocus()
                            query = ""
                        }) {
                            Text("清除搜索")
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 430.dp),
                        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(rows, key = { it.message.id }) { row ->
                            BranchNodeRow(
                                row = row,
                                selected = row.message.id == currentId,
                                onCurrentPath = row.message.id in currentPathIds,
                                onSelect = {
                                    focusManager.clearFocus()
                                    onSelect(row.message.id)
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun BranchNodeRow(
    row: ChatTreeNode,
    selected: Boolean,
    onCurrentPath: Boolean,
    onSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val containerColor = when {
        selected -> colors.primaryContainer
        onCurrentPath -> colors.surfaceVariant
        else -> colors.surface
    }
    val contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface
    val border = when {
        selected -> BorderStroke(1.dp, colors.primary)
        onCurrentPath -> BorderStroke(1.dp, colors.outlineVariant)
        else -> null
    }
    val elevation = if (selected) 0.dp else 1.dp
    if (row.selectable) {
        Surface(
            onClick = onSelect,
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            tonalElevation = elevation,
        ) {
            BranchNodeContent(row = row, selected = selected, onCurrentPath = onCurrentPath)
        }
    } else {
        // Tool-call assistants and tool results are process steps: shown for inspection, but they
        // cannot become the current leaf (the turn planner requires a complete question/answer).
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            tonalElevation = elevation,
        ) {
            BranchNodeContent(row = row, selected = selected, onCurrentPath = onCurrentPath)
        }
    }
}

@Composable
private fun BranchNodeContent(
    row: ChatTreeNode,
    selected: Boolean,
    onCurrentPath: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val indent = 10.dp + (row.depth.coerceAtMost(6) * 12).dp
    val branchText = when {
        row.childCount > 1 -> "${row.childCount} 个直接分支"
        row.childCount == 1 -> "1 条后续"
        else -> "叶节点"
    }
    val preview = if (row.selectable) {
        previewText(row.message)
    } else {
        "过程节点 · ${previewText(row.message)}"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = indent, end = 10.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(40.dp)
                .clip(CircleShape)
                .background(if (onCurrentPath) colors.primary else colors.outlineVariant),
        )
        Spacer(Modifier.width(9.dp))
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (selected) colors.primary else colors.surfaceVariant,
            contentColor = if (selected) colors.onPrimary else colors.onSurfaceVariant,
        ) {
            Text(
                text = "#${row.nodeNumber}",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.width(9.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = roleLabel(row.message.role),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (onCurrentPath) colors.primary else colors.onSurfaceVariant,
                    maxLines = 1,
                )
                if (row.sourceNumber != null && row.sourceNumber != row.nodeNumber.toString()) {
                    Text(
                        text = "原 #${row.sourceNumber}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (selected) {
                    Text(
                        text = "当前位置",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                        maxLines = 1,
                    )
                } else if (onCurrentPath) {
                    Text(
                        text = "当前路径",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Text(
                    text = branchText,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Message tree model
// ---------------------------------------------------------------------------

internal data class SiblingNavigation(
    val index: Int,
    val count: Int,
    val previousId: String?,
    val nextId: String?,
)

internal data class ChatTreeNode(
    val message: MessageEntity,
    val depth: Int,
    val childCount: Int,
    val nodeNumber: Int,
    val sourceNumber: String?,
    /** Only complete questions/answers can become the current leaf; tool steps cannot. */
    val selectable: Boolean,
)

/**
 * Mirrors the branch-position rule used when a turn is planned: a node can be selected as the
 * current leaf only if it is not a tool result and did not issue tool calls. Tool-call assistants
 * and tool results are process steps; the complete answer after them is selectable.
 */
internal fun MessageEntity.isSelectableNode(): Boolean =
    (role == MessageRoles.USER || role == MessageRoles.ASSISTANT) && toolCallsJson == null

/**
 * Read-only view over the whole message tree. Ordering is stable: siblings are sorted by
 * (createdAt, id); node numbers are a depth-first pre-order walk starting at #1. Missing parents
 * become roots; cycles and duplicate ids are tolerated so a malformed import can never hang the UI.
 */
internal class ChatForest(messages: List<MessageEntity>) {
    val ordered: List<MessageEntity> = messages
        .distinctBy { it.id }
        .sortedWith(compareBy({ it.createdAt }, { it.id }))
    val byId: Map<String, MessageEntity> = ordered.associateBy { it.id }

    private val childrenByParent: Map<String?, List<MessageEntity>> = ordered.groupBy { it.parentId }
    private val parentIds: Set<String> = ordered.mapNotNull { it.parentId }.toSet()

    val roots: List<MessageEntity> = ordered.filter { it.parentId == null || it.parentId !in byId }
    val leaves: List<MessageEntity> = ordered.filter { it.id !in parentIds }

    val rows: List<ChatTreeNode> = buildRows()
    private val nodeNumbers: Map<String, Int> = rows.associate { it.message.id to it.nodeNumber }

    fun childrenOf(messageId: String): List<MessageEntity> = childrenByParent[messageId].orEmpty()

    fun childCount(messageId: String): Int = childrenOf(messageId).size

    fun pathTo(nodeId: String?): List<MessageEntity> {
        if (nodeId == null) return emptyList()
        val path = ArrayList<MessageEntity>()
        val visited = HashSet<String>()
        var current = byId[nodeId]
        while (current != null && visited.add(current.id)) {
            path += current
            current = current.parentId?.let(byId::get)
        }
        path.reverse()
        return path
    }

    fun pathIds(nodeId: String?): Set<String> = pathTo(nodeId).mapTo(LinkedHashSet()) { it.id }

    fun siblingsOf(messageId: String): List<MessageEntity> {
        val message = byId[messageId] ?: return emptyList()
        return childrenByParent[message.parentId].orEmpty()
    }

    fun siblingNavigation(messageId: String): SiblingNavigation? {
        val message = byId[messageId] ?: return null
        if (!message.isSelectableNode()) return null
        // Process steps (tool calls/results) cannot become the current leaf, so arrows skip them.
        val siblings = childrenByParent[message.parentId].orEmpty().filter { it.isSelectableNode() }
        if (siblings.size <= 1) return null
        val index = siblings.indexOfFirst { it.id == messageId }
        if (index < 0) return null
        return SiblingNavigation(
            index = index + 1,
            count = siblings.size,
            previousId = siblings.getOrNull(index - 1)?.id,
            nextId = siblings.getOrNull(index + 1)?.id,
        )
    }

    fun nodeNumberOf(messageId: String): Int? = nodeNumbers[messageId]

    fun findByNodeNumber(nodeNumber: Int): ChatTreeNode? = rows.firstOrNull { it.nodeNumber == nodeNumber }

    /**
     * Search by node number, imported source number, text, role, tool name, model or message id.
     * A pure number prefers exact node-number hits; when none exist it falls back to text search.
     */
    fun search(rawQuery: String): List<ChatTreeNode> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return rows

        // "原 3" / "source 3" targets the exported node number of an imported message.
        val originalNumber = parseOriginalNodeNumberQuery(query)
        if (originalNumber != null) {
            val exactOriginal = rows.filter { it.sourceNumber?.toIntOrNull() == originalNumber }
            if (exactOriginal.isNotEmpty()) return exactOriginal
        }

        // A bare number prefers the in-app node number; the exported number is the fallback.
        val number = parseNodeNumberQuery(query)
        if (number != null) {
            val exactNode = rows.filter { it.nodeNumber == number }
            if (exactNode.isNotEmpty()) return exactNode
            val exactSource = rows.filter { it.sourceNumber?.toIntOrNull() == number }
            if (exactSource.isNotEmpty()) return exactSource
        }

        return rows.filter { row -> row.matches(query) }
    }

    private fun ChatTreeNode.matches(query: String): Boolean {
        if (message.content.contains(query, ignoreCase = true)) return true
        if (message.reasoningContent?.contains(query, ignoreCase = true) == true) return true
        if (message.id.equals(query, ignoreCase = true)) return true
        if (message.id.contains(query, ignoreCase = true)) return true
        if (message.model?.contains(query, ignoreCase = true) == true) return true
        if (sourceNumber?.contains(query, ignoreCase = true) == true) return true
        if (nodeNumber.toString() == query.trimStart('#')) return true
        if (roleAliases(message.role).any { it.contains(query, ignoreCase = true) }) return true
        if (query == "导入" && message.source == "IMPORT") return true
        val toolNames = decodeToolCalls(message.toolCallsJson).map { it.name }
        return toolNames.any { it.contains(query, ignoreCase = true) }
    }

    private fun buildRows(): List<ChatTreeNode> {
        val visited = HashSet<String>()
        val result = ArrayList<ChatTreeNode>()
        var counter = 0

        fun visit(seeds: List<MessageEntity>) {
            val stack = ArrayDeque<Pair<MessageEntity, Int>>()
            seeds.asReversed().forEach { stack.addLast(it to 0) }
            while (stack.isNotEmpty()) {
                val (message, depth) = stack.removeLast()
                if (!visited.add(message.id)) continue
                counter += 1
                val children = childrenByParent[message.id].orEmpty()
                result += ChatTreeNode(
                    message = message,
                    depth = depth,
                    childCount = children.size,
                    nodeNumber = counter,
                    sourceNumber = message.originalNodeNumber(),
                    selectable = message.isSelectableNode(),
                )
                children.asReversed().forEach { child ->
                    if (child.id !in visited) stack.addLast(child to depth + 1)
                }
            }
        }

        visit(roots)
        // Cyclic or otherwise unreachable components are still shown, never dropped.
        ordered.forEach { message ->
            if (message.id !in visited) visit(listOf(message))
        }
        return result
    }
}

internal fun parseNodeNumberQuery(raw: String): Int? {
    var text = raw.trim()
    if (text.isEmpty()) return null
    text = text.removePrefix("#").trim()
    for (prefix in listOf("节点", "node", "Node", "NODE", "no.", "No.", "NO.")) {
        if (text.startsWith(prefix)) {
            text = text.removePrefix(prefix).trim().removePrefix("#").trim()
        }
    }
    if (text.startsWith("第")) text = text.removePrefix("第").trim()
    if (text.endsWith("个")) text = text.removeSuffix("个").trim()
    return text.toIntOrNull()?.takeIf { it > 0 }
}

/** Parses "原 3", "原节点 #3", "source 3" and similar queries for an imported message's exported id. */
internal fun parseOriginalNodeNumberQuery(raw: String): Int? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    for (prefix in listOf("原始节点", "原节点", "原", "source", "Source", "SOURCE", "original", "Original", "ORIGINAL", "orig", "Orig", "ORIG")) {
        if (text.startsWith(prefix)) {
            val rest = text.removePrefix(prefix).trim()
                .removePrefix("#").trim()
                .removePrefix("节点").trim()
                .removePrefix("#").trim()
            return rest.toIntOrNull()?.takeIf { it > 0 }
        }
    }
    return null
}

/** The original exported node number, when the message came from an imported DeepSeek export. */
internal fun MessageEntity.originalNodeNumber(): String? {
    val explicit = sourceMessageId?.trim().orEmpty()
    if (explicit.isNotEmpty()) return explicit
    if (source == "IMPORT") {
        val suffix = id.substringAfterLast(':', missingDelimiterValue = "")
        if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) return suffix
    }
    return null
}

internal fun roleLabel(role: String): String = when (role) {
    MessageRoles.USER -> "用户"
    MessageRoles.ASSISTANT -> "DALЁKO"
    MessageRoles.TOOL -> "工具"
    MessageRoles.SYSTEM -> "系统"
    else -> role
}

internal fun roleAliases(role: String): List<String> = when (role) {
    MessageRoles.USER -> listOf("用户", "user", "提问")
    MessageRoles.ASSISTANT -> listOf("助手", "assistant", "dalёko", "daleko", "回答")
    MessageRoles.TOOL -> listOf("工具", "tool")
    MessageRoles.SYSTEM -> listOf("系统", "system", "归档")
    else -> listOf(role)
}

internal fun previewText(message: MessageEntity): String {
    val content = message.content.replace(Regex("\\s+"), " ").trim()
    if (content.isNotEmpty()) return content.take(160)
    val reasoning = message.reasoningContent.orEmpty().replace(Regex("\\s+"), " ").trim()
    if (reasoning.isNotEmpty()) return "思考：${reasoning.take(140)}"
    val calls = decodeToolCalls(message.toolCallsJson)
    if (calls.isNotEmpty()) return "工具调用：${calls.joinToString("、") { it.name }}"
    return "（无文字消息）"
}
