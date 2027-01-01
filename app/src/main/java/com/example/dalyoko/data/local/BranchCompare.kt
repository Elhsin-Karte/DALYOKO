package com.example.dalyoko.data.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private const val STREAMING_STATUS = "STREAMING"
private const val MAX_LCS_CELLS = 200_000L

data class BranchSummary(
    val leafId: String,
    val label: String,
    val messageCount: Int,
    val userTurns: Int,
    val totalChars: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val lastUpdatedAt: Long,
    val isCurrent: Boolean,
)

/**
 * Line-level diff kind. [LEFT_ONLY] means the line exists only in the left branch,
 * [RIGHT_ONLY] means the line exists only in the right branch.
 */
enum class DiffKind { SAME, LEFT_ONLY, RIGHT_ONLY }

data class DiffLine(val kind: DiffKind, val text: String)

data class BranchComparison(
    val left: BranchSummary,
    val right: BranchSummary,
    val lcaMessageId: String?,
    val commonMessageCount: Int,
    val leftOnlyMessages: List<MessageEntity>,
    val rightOnlyMessages: List<MessageEntity>,
    val diffLines: List<DiffLine>,
)

internal fun parseUsageTokens(raw: String?): Pair<Long?, Long?> {
    if (raw.isNullOrBlank()) return null to null
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: return null to null
    val prompt = (obj["prompt_tokens"] as? JsonPrimitive)?.longOrNull
        ?: (obj["input_tokens"] as? JsonPrimitive)?.longOrNull
    val completion = (obj["completion_tokens"] as? JsonPrimitive)?.longOrNull
        ?: (obj["output_tokens"] as? JsonPrimitive)?.longOrNull
    return prompt to completion
}

/**
 * Walks parentId links from [leafId] up to the root and returns root -> leaf order.
 * Messages with status == "STREAMING" are omitted while still traversing through them.
 * Cycle-safe via a visited set.
 */
internal fun buildBranchIndex(all: List<MessageEntity>): Map<String, MessageEntity> {
    val byId = LinkedHashMap<String, MessageEntity>(all.size)
    for (m in all) if (!byId.containsKey(m.id)) byId[m.id] = m
    return byId
}

private fun reconstructBranchPathIndexed(byId: Map<String, MessageEntity>, leafId: String?): List<MessageEntity> {
    if (leafId == null) return emptyList()
    val path = ArrayList<MessageEntity>()
    val visited = HashSet<String>()
    var current = byId[leafId]
    while (current != null && visited.add(current.id)) {
        if (current.status != STREAMING_STATUS) path.add(current)
        current = current.parentId?.let { byId[it] }
    }
    return path.asReversed()
}

fun reconstructBranchPath(all: List<MessageEntity>, leafId: String?): List<MessageEntity> =
    reconstructBranchPathIndexed(buildBranchIndex(all), leafId)

private fun buildSummary(
    leaf: MessageEntity,
    path: List<MessageEntity>,
    currentLeafId: String?,
): BranchSummary {
    var prompt = 0L
    var completion = 0L
    var chars = 0
    var userTurns = 0
    var lastTime = leaf.createdAt
    for (m in path) {
        chars += m.content.length
        if (m.role == MessageRoles.USER) userTurns++
        val (p, c) = parseUsageTokens(m.usageJson)
        if (p != null) prompt += p
        if (c != null) completion += c
        if (m.createdAt > lastTime) lastTime = m.createdAt
    }
    val snippet = path.asReversed()
        .firstOrNull { it.content.isNotBlank() }
        ?.content
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        ?.take(24)
        .orEmpty()
        .ifBlank { "（空内容）" }
    return BranchSummary(
        leafId = leaf.id,
        label = "$snippet · ${path.size}条",
        messageCount = path.size,
        userTurns = userTurns,
        totalChars = chars,
        promptTokens = prompt,
        completionTokens = completion,
        lastUpdatedAt = lastTime,
        isCurrent = leaf.id == currentLeafId,
    )
}

/**
 * Finds non-STREAMING graph leaf nodes (messages without any non-STREAMING child, including trailing TOOL
 * or tool-call assistant rows when a run stops there) and summarizes their full root-to-leaf path, sorted
 * by lastUpdatedAt descending. When [currentLeafId] is a STREAMING draft row, [BranchSummary.isCurrent]
 * marks its non-streaming leaf ancestor when that ancestor is itself an unbranched leaf.
 */
fun listLeafSummaries(all: List<MessageEntity>, currentLeafId: String?): List<BranchSummary> {
    if (all.isEmpty()) return emptyList()
    val byId = buildBranchIndex(all)

    val parentIdsWithActiveChild = HashSet<String>()
    for (m in byId.values) {
        if (m.status != STREAMING_STATUS) {
            m.parentId?.let { parentIdsWithActiveChild.add(it) }
        }
    }

    val effectiveCurrentTipId: String? = run {
        val cur = currentLeafId?.let { byId[it] } ?: return@run currentLeafId
        if (cur.status != STREAMING_STATUS) {
            cur.id
        } else {
            val visited = HashSet<String>()
            var node = cur.parentId?.let { byId[it] }
            var tip: String? = null
            while (node != null && visited.add(node.id)) {
                if (node.status != STREAMING_STATUS) {
                    tip = node.id
                    break
                }
                node = node.parentId?.let { byId[it] }
            }
            if (tip != null && tip !in parentIdsWithActiveChild) tip else null
        }
    }

    return byId.values
        .filter { it.status != STREAMING_STATUS && it.id !in parentIdsWithActiveChild }
        .map { leaf ->
            val path = reconstructBranchPathIndexed(byId, leaf.id)
            buildSummary(leaf, path, effectiveCurrentTipId)
        }
        .sortedWith(compareByDescending<BranchSummary> { it.lastUpdatedAt }.thenBy { it.leafId })
}

private fun roleLabel(role: String): String = when (role) {
    MessageRoles.USER -> "用户"
    MessageRoles.ASSISTANT -> "助手"
    MessageRoles.TOOL -> "工具"
    MessageRoles.SYSTEM -> "系统"
    else -> role
}

private fun formatMessagesForDiff(messages: List<MessageEntity>): String {
    val out = StringBuilder()
    for (m in messages) {
        val label = "[${roleLabel(m.role)}]"
        val contentLines = m.content.replace("\r\n", "\n").split('\n')
        if (m.role == MessageRoles.TOOL && contentLines.size == 1) {
            val short = if (contentLines[0].length > 200) contentLines[0].take(200) + "…" else contentLines[0]
            out.append(label).append(' ').append(short).append('\n')
        } else {
            out.append(label)
            if (contentLines.firstOrNull().orEmpty().isNotEmpty()) {
                out.append(' ').append(contentLines.first())
            }
            out.append('\n')
            for (i in 1 until contentLines.size) {
                out.append(contentLines[i]).append('\n')
            }
        }
    }
    return out.toString()
}

/**
 * Compares the root-to-leaf branches ending at [leftLeafId] and [rightLeafId],
 * computing their longest common prefix and a line-level LCS diff of the diverging tails.
 */
fun compareBranches(all: List<MessageEntity>, leftLeafId: String, rightLeafId: String): BranchComparison {
    val byId = buildBranchIndex(all)
    val leftPath = reconstructBranchPathIndexed(byId, leftLeafId)
    val rightPath = reconstructBranchPathIndexed(byId, rightLeafId)
    val limit = minOf(leftPath.size, rightPath.size)
    var common = 0
    while (common < limit && leftPath[common].id == rightPath[common].id) common++

    val leftOnly = leftPath.subList(common, leftPath.size).toList()
    val rightOnly = rightPath.subList(common, rightPath.size).toList()
    val leftLeaf = leftPath.lastOrNull() ?: MessageEntity(
        id = leftLeafId, conversationId = "", parentId = null, role = MessageRoles.USER,
        content = "", createdAt = 0L,
    )
    val rightLeaf = rightPath.lastOrNull() ?: MessageEntity(
        id = rightLeafId, conversationId = "", parentId = null, role = MessageRoles.USER,
        content = "", createdAt = 0L,
    )
    val leftSummary = buildSummary(leftLeaf, leftPath, currentLeafId = null).copy(leafId = leftLeafId)
    val rightSummary = buildSummary(rightLeaf, rightPath, currentLeafId = null).copy(leafId = rightLeafId)

    val diff = diffTextLines(formatMessagesForDiff(leftOnly), formatMessagesForDiff(rightOnly))
    return BranchComparison(
        left = leftSummary,
        right = rightSummary,
        lcaMessageId = leftPath.getOrNull(common - 1)?.id,
        commonMessageCount = common,
        leftOnlyMessages = leftOnly,
        rightOnlyMessages = rightOnly,
        diffLines = diff,
    )
}

/**
 * Line-level LCS diff. Trims common prefix/suffix first and falls back to direct
 * LEFT_ONLY / RIGHT_ONLY marking when the middle sequences exceed 200,000 DP cells.
 */
fun diffTextLines(left: String, right: String): List<DiffLine> {
    fun toLines(s: String): List<String> =
        if (s.isEmpty()) emptyList() else s.replace("\r\n", "\n").split('\n')

    val a = toLines(left)
    val b = toLines(right)
    val n = a.size
    val m = b.size

    var prefix = 0
    while (prefix < n && prefix < m && a[prefix] == b[prefix]) prefix++
    var suffix = 0
    while (suffix < n - prefix && suffix < m - prefix &&
        a[n - 1 - suffix] == b[m - 1 - suffix]
    ) {
        suffix++
    }

    val result = ArrayList<DiffLine>(maxOf(n, m))
    for (i in 0 until prefix) result.add(DiffLine(DiffKind.SAME, a[i]))

    val leftEnd = n - suffix
    val rightEnd = m - suffix
    val midA = a.subList(prefix, leftEnd)
    val midB = b.subList(prefix, rightEnd)

    val cells = midA.size.toLong() * midB.size.toLong()
    if (midA.isEmpty() && midB.isEmpty()) {
        // Only common lines exist.
    } else if (cells > MAX_LCS_CELLS) {
        for (line in midA) result.add(DiffLine(DiffKind.LEFT_ONLY, line))
        for (line in midB) result.add(DiffLine(DiffKind.RIGHT_ONLY, line))
    } else {
        val rows = midA.size + 1
        val cols = midB.size + 1
        val dp = IntArray(rows * cols)
        for (i in midA.lastIndex downTo 0) {
            val rowOffset = i * cols
            val nextRowOffset = (i + 1) * cols
            for (j in midB.lastIndex downTo 0) {
                dp[rowOffset + j] = if (midA[i] == midB[j]) {
                    dp[nextRowOffset + j + 1] + 1
                } else {
                    maxOf(dp[nextRowOffset + j], dp[rowOffset + j + 1])
                }
            }
        }
        var i = 0
        var j = 0
        while (i < midA.size && j < midB.size) {
            when {
                midA[i] == midB[j] -> {
                    result.add(DiffLine(DiffKind.SAME, midA[i]))
                    i++
                    j++
                }
                dp[(i + 1) * cols + j] >= dp[i * cols + j + 1] -> {
                    result.add(DiffLine(DiffKind.LEFT_ONLY, midA[i]))
                    i++
                }
                else -> {
                    result.add(DiffLine(DiffKind.RIGHT_ONLY, midB[j]))
                    j++
                }
            }
        }
        while (i < midA.size) result.add(DiffLine(DiffKind.LEFT_ONLY, midA[i++]))
        while (j < midB.size) result.add(DiffLine(DiffKind.RIGHT_ONLY, midB[j++]))
    }

    for (i in n - suffix until n) result.add(DiffLine(DiffKind.SAME, a[i]))
    return result
}
