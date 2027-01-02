package com.example.dalyoko.harness

import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

data class ContextToolGroup(val key: String, val label: String, val toolNames: Set<String>)

object ContextToolGroups {
    val WORKSPACE_FILES = ContextToolGroup("workspace_files", "工作区文件", setOf("files_list", "files_read", "files_write", "files_edit", "files_export", "files_glob", "files_grep", "files_read_range"))
    val PLANNING = ContextToolGroup("planning", "计划与待办", setOf("todo_write"))
    val NETWORK = ContextToolGroup("network", "联网检索", setOf("web_fetch"))
    val ALL = listOf(WORKSPACE_FILES, PLANNING, NETWORK)
    val DEFAULT_KEYS = setOf(WORKSPACE_FILES.key, PLANNING.key)
    const val UNRESTRICTED_SENTINEL_JSON = "[\"*\"]"

    fun namesFor(keys: Set<String>): Set<String> =
        ALL.filter { it.key in keys }.flatMap { it.toolNames }.toSet()
}

@Serializable
data class SummarySourceItem(
    val label: String,
    val text: String,
    val sourceMessageIds: List<String>,
    val segmentKey: String? = null,
    val sourceBranchLeafId: String? = null,
)

data class CheckpointBundle(
    val rootUserText: String,
    val v4InputTokens: Long,
    val v6InputTokens: Long,
    val reductionRatio: Double,
)

object EditableContextEngine {
    const val CHECKPOINT_PREFIX = "上下文压缩检查点"

    fun buildCheckpointBundle(
        branchPath: List<MessageEntity>,
        pins: List<ContextPinEntity>,
        explicitRefs: List<Pair<MessageEntity, String>>,
        recentUserOriginals: List<String>,
        summaryItems: List<SummarySourceItem>,
        previousLeafId: String?,
        compressedCount: Int,
        recentTurnEntries: List<String>? = null,
    ): CheckpointBundle {
        val sections = mutableListOf<String>()
        if (pins.isNotEmpty()) {
            val sb = StringBuilder("<pinned-facts>\n以下为固定事实与硬约束，后续必须逐条遵守：\n")
            pins.forEachIndexed { i, p ->
                val src = p.sourceMessageId ?: "手动固定"
                sb.append("[P${i + 1}] ").append(p.text.trim())
                    .append("（约束编号 P").append(i + 1).append("，溯源原文节点 ").append(src).append("）\n")
            }
            sb.append("</pinned-facts>")
            sections += sb.toString()
        }
        if (summaryItems.isNotEmpty()) {
            val sb = StringBuilder("<context-summary>\n")
            summaryItems.forEachIndexed { i, item ->
                val srcs = item.sourceMessageIds.take(8).joinToString(",")
                val more = if (item.sourceMessageIds.size > 8) " 等${item.sourceMessageIds.size}条" else ""
                sb.append("[S${i + 1}] ").append(item.text.trim())
                    .append("（关联原文节点：").append(srcs).append(more).append("）\n")
            }
            sb.append("</context-summary>")
            sections += sb.toString()
        }
        if (explicitRefs.isNotEmpty()) {
            val sb = StringBuilder("<explicit-refs>\n以下为显式引用的其他分支或指定消息原文（未显式引用的其他分支内容一律不混入）：\n")
            explicitRefs.forEach { (msg, branchLeaf) ->
                sb.append("- [引用自分支 ").append(branchLeaf.take(8)).append(" 消息节点 ").append(msg.id)
                    .append("] ").append(msg.content.trim()).append('\n')
            }
            sb.append("</explicit-refs>")
            sections += sb.toString()
        }
        val recentEntriesEffective = if (recentTurnEntries != null) recentTurnEntries.filter { it.isNotBlank() } else emptyList()
        if (recentEntriesEffective.isNotEmpty()) {
            val sb = StringBuilder("<recent-context>\n以下为最近若干轮完整对话原文（用户提问、助手回答与必要工具结果，逐字保留）：\n")
            recentEntriesEffective.forEach { entry -> sb.append('\n').append(entry.trim()).append('\n') }
            sb.append("</recent-context>")
            sections += sb.toString()
        } else if (recentUserOriginals.isNotEmpty()) {
            val sb = StringBuilder("<recent-context>\n以下为最近若干轮用户原文（逐字保留）：\n")
            recentUserOriginals.forEachIndexed { i, text -> sb.append('\n').append('[').append(i + 1).append("] ").append(text).append('\n') }
            sb.append("</recent-context>")
            sections += sb.toString()
        }

        val rootText = buildString {
            append("$CHECKPOINT_PREFIX · 已接续前序 $compressedCount 条对话\n\n")
            if (sections.isEmpty()) append("（可编辑上下文检查点）") else append(sections.joinToString("\n\n"))
            append("\n\n---\n*原分支末节点 ${previousLeafId?.take(8) ?: "无"} 完整保留在分支树中，可随时切回。*")
        }
        val v4Tokens = branchPath.filter { it.role in listOf(MessageRoles.USER, MessageRoles.ASSISTANT, MessageRoles.TOOL) }
            .sumOf { it.content.length }.toLong() / 3L
        val v6Tokens = (rootText.length + ContextCompactor.CHECKPOINT_ACK.length) / 3L
        val ratio = if (v4Tokens > 0L) (v4Tokens - v6Tokens).toDouble() / v4Tokens.toDouble() else 0.0
        return CheckpointBundle(rootText, v4Tokens, v6Tokens, ratio)
    }
}

data class SimPrice(
    val inputMicrosPerMillion: Long = 2_000_000L,
    val outputMicrosPerMillion: Long = 8_000_000L,
)

object ContextCostSimulator {
    fun callCostMicros(inputTokens: Long, outputTokens: Long, price: SimPrice): Long {
        val inCost = (inputTokens * price.inputMicrosPerMillion + 999_999L) / 1_000_000L
        val outCost = (outputTokens * price.outputMicrosPerMillion + 999_999L) / 1_000_000L
        return inCost + outCost
    }

    data class CostComparison(
        val v4TotalCostMicros: Long,
        val v6TotalCostMicros: Long,
        val summaryAndPrewarmCostMicros: Long,
        val v4TotalInputTokens: Long,
        val v6TotalInputTokens: Long,
        val inputReductionRatio: Double,
    )

    fun compareTaskCosts(
        v4TurnInputs: List<Long>,
        v6TurnInputs: List<Long>,
        summaryInputTokens: Long,
        summaryOutputTokens: Long,
        prewarmInputTokens: Long,
        prewarmOutputTokens: Long,
        outputTokensPerTurn: Long = 600L,
        price: SimPrice = SimPrice(),
    ): CostComparison {
        require(v4TurnInputs.size == v6TurnInputs.size && v4TurnInputs.isNotEmpty())
        val v4Total = v4TurnInputs.sumOf { callCostMicros(it, outputTokensPerTurn, price) }
        val summaryPrewarmCost = callCostMicros(summaryInputTokens, summaryOutputTokens, price) +
            callCostMicros(prewarmInputTokens, prewarmOutputTokens, price)
        val v6Total = summaryPrewarmCost + v6TurnInputs.sumOf { callCostMicros(it, outputTokensPerTurn, price) }
        val v4In = v4TurnInputs.sum()
        val v6In = v6TurnInputs.sum()
        val ratio = if (v4In > 0) (v4In - v6In).coerceAtLeast(0L).toDouble() / v4In.toDouble() else 0.0
        return CostComparison(v4Total, v6Total, summaryPrewarmCost, v4In, v6In, ratio)
    }
}

data class SummarizeStats(
    val totalSegments: Int,
    val cacheHits: Int,
    val modelCallsMade: Int,
    val localGenerated: Int = 0,
)

fun reductionSummaryText(ratio: Double): String = when {
    ratio > 0.0005 -> "预计减少 ${(ratio * 100).roundToInt()}%"
    ratio < -0.0005 -> "预计增加 ${(-ratio * 100).roundToInt()}%"
    else -> "预计基本不变"
}

object SegmentSummarizer {
    data class CachedSummary(val summary: String)

    suspend fun summarizeWithCache(
        segments: List<ConversationSegment>,
        branchLeafId: String?,
        cacheLookup: suspend (String) -> CachedSummary?,
        cacheStore: suspend (ConversationSegment, String) -> Unit,
        generate: suspend (ConversationSegment) -> String,
        isLocalGenerate: Boolean = false,
    ): Pair<List<SummarySourceItem>, SummarizeStats> {
        val items = ArrayList<SummarySourceItem>()
        var hits = 0
        var modelCalls = 0
        var localCount = 0
        segments.forEachIndexed { idx, seg ->
            val cached = cacheLookup(seg.segmentKey)
            val body = if (cached != null) {
                hits++
                cached.summary
            } else {
                val generated = generate(seg).trim()
                cacheStore(seg, generated)
                if (isLocalGenerate) localCount++ else modelCalls++
                generated
            }
            items += SummarySourceItem(
                label = "S${idx + 1}·${seg.title.take(16)}",
                text = body,
                sourceMessageIds = seg.messageIds,
                segmentKey = seg.segmentKey,
                sourceBranchLeafId = branchLeafId,
            )
        }
        return items to SummarizeStats(segments.size, hits, modelCalls, localCount)
    }
}
