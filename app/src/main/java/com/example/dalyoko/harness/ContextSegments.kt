package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.decodeToolCalls
import java.security.MessageDigest

const val CURRENT_SUMMARY_POLICY_VERSION = 4

internal fun segmentSummaryCacheKey(
    segmentKey: String,
    demoMode: Boolean,
    profileId: String = "",
    model: String = "",
    summaryPolicyVersion: Int = CURRENT_SUMMARY_POLICY_VERSION,
): String = "seg2|p$summaryPolicyVersion|${if (demoMode) "demo-extractive" else "remote-model"}|$profileId|$model|$segmentKey"

data class SegmentSourceSpan(val messageId: String, val startOffset: Int, val endOffset: Int)

fun sha256HexLocal(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

fun contentVersionOf(msg: MessageEntity): String =
    sha256HexLocal(msg.content + "\u0000" + (msg.reasoningContent ?: "") + "\u0000" + (msg.toolCallsJson ?: "")).take(16)

data class ConversationSegment(
    val index: Int,
    val messageIds: List<String>,
    val nodeKeys: List<String>,
    val segmentKey: String,
    val title: String,
    val keywords: Set<String>,
    val transcript: String,
    val charCount: Int,
    val sourceSpans: List<SegmentSourceSpan> = emptyList(),
)

fun extractKeywords(text: String, limit: Int = 24): Set<String> {
    val counts = linkedMapOf<String, Int>()
    val tokens = Regex("[\\u4e00-\\u9fa5]{2,}|[A-Za-z0-9_]{2,}").findAll(text).map { it.value }.toList()
    for (tok in tokens) {
        if (tok.first().isLetter() && tok.first().code < 128) {
            val key = tok.lowercase()
            counts[key] = (counts[key] ?: 0) + 2
        } else {
            counts[tok] = (counts[tok] ?: 0) + 1
            if (tok.length > 4) {
                var i = 0
                while (i + 2 <= tok.length && i < 30) {
                    val bg = tok.substring(i, i + 2)
                    counts[bg] = (counts[bg] ?: 0) + 1
                    i += 2
                }
            }
        }
    }
    return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(limit).map { it.key }.toCollection(linkedSetOf())
}

private fun roleLabel(m: MessageEntity): String = when (m.role) {
    MessageRoles.USER -> "【用户】"
    MessageRoles.ASSISTANT -> if (m.toolCallsJson.isNullOrBlank()) "【助手】" else "【助手·工具调用】"
    MessageRoles.SYSTEM -> "【系统】"
    else -> "【工具结果】"
}

private fun rawTitleForText(text: String, idx: Int): String =
    text.lineSequence().firstOrNull().orEmpty().trim()
        .removePrefix("上下文压缩检查点 ·").take(28).ifBlank { "片段 ${idx + 1}" }

/** Splits a long message into overlapping sliding windows with provably full [0, len) coverage and strictly increasing starts. */
private fun slidingWindows(len: Int, windowSize: Int, overlap: Int): List<Pair<Int, Int>> {
    if (len <= windowSize) return listOf(0 to len)
    val w = windowSize.coerceAtLeast(64)
    val step = (w - overlap.coerceIn(0, w / 2)).coerceAtLeast(1)
    val starts = ArrayList<Int>()
    var s = 0
    while (s + w < len) {
        starts += s
        s += step
    }
    val lastStart = (len - w).coerceAtLeast(0)
    if (starts.isEmpty() || starts.last() < lastStart) starts += lastStart
    return starts.map { it to minOf(len, it + w) }
}

fun buildSegments(
    path: List<MessageEntity>,
    maxSegmentChars: Int = 4_000,
    maxPerMessageChars: Int = 2_000,
): List<ConversationSegment> {
    val meaningful = path.filter { it.role in listOf(MessageRoles.USER, MessageRoles.ASSISTANT, MessageRoles.TOOL) }
    val windowSize = maxPerMessageChars.coerceAtLeast(64)
    val overlap = (windowSize / 10).coerceIn(20, windowSize / 2)
    val out = ArrayList<ConversationSegment>()

    // Preserve original grouping behavior verbatim for runs of messages not exceeding window size.
    val pendingGroup = ArrayList<MessageEntity>()
    var pendingChars = 0

    fun toolTextOf(m: MessageEntity): String {
        if (m.role != MessageRoles.ASSISTANT) return ""
        val rawTc = m.toolCallsJson
        if (rawTc.isNullOrBlank() || rawTc.trim() == "[]") return ""
        val calls = decodeToolCalls(rawTc)
        return if (calls.isNotEmpty()) {
            calls.joinToString("\n") { c -> "[工具调用] ${c.name} 参数：${c.argumentsJson}" }
        } else rawTc.trim()
    }

    fun bodyOf(m: MessageEntity): String {
        if (m.role == MessageRoles.TOOL) return m.content
        val toolText = toolTextOf(m)
        val text = m.content.takeIf { it.isNotBlank() }
        return when {
            text != null && toolText.isNotEmpty() -> "$text\n$toolText"
            text != null -> text
            toolText.isNotEmpty() -> toolText
            else -> ""
        }
    }

    fun emitGroup(group: List<MessageEntity>) {
        if (group.isEmpty()) return
        val idx = out.size
        val nodeKeys = group.map { "${it.id}:${contentVersionOf(it)}" }
        val key = sha256HexLocal(nodeKeys.joinToString("|")).take(32)
        val firstUser = group.firstOrNull { it.role == MessageRoles.USER && it.content.isNotBlank() } ?: group.first()
        val rawTitle = rawTitleForText(firstUser.content, idx)
        val sb = StringBuilder()
        for (m in group) {
            val body = bodyOf(m)
            if (body.isNotEmpty()) sb.append(roleLabel(m)).append('\n').append(body).append("\n\n")
        }
        val transcript = sb.toString().trim()
        out += ConversationSegment(
            index = idx,
            messageIds = group.map { it.id },
            nodeKeys = nodeKeys,
            segmentKey = key,
            title = rawTitle,
            keywords = extractKeywords(group.joinToString("\n") { bodyOf(it) }),
            transcript = transcript,
            charCount = transcript.length,
            sourceSpans = group.map { SegmentSourceSpan(it.id, 0, it.content.length) },
        )
    }

    fun flushPending() {
        if (pendingGroup.isNotEmpty()) {
            emitGroup(pendingGroup.toList())
            pendingGroup.clear()
            pendingChars = 0
        }
    }

    for (m in meaningful) {
        val mBody = bodyOf(m)
        if (mBody.length <= windowSize) {
            val len = mBody.length
            if (pendingGroup.isNotEmpty() && (m.role == MessageRoles.USER || pendingChars + len > maxSegmentChars)) {
                flushPending()
            }
            pendingGroup.add(m)
            pendingChars += len
        } else if (m.content.length > windowSize) {
            flushPending()
            val toolText = toolTextOf(m)
            val wins = slidingWindows(m.content.length, windowSize, overlap)
            wins.forEachIndexed { wIdx, (ws, we) ->
                val winText = m.content.substring(ws, we)
                val idx = out.size
                val keyNode = "${m.id}:${contentVersionOf(m)}@$ws-$we#w$wIdx"
                val key = sha256HexLocal(listOf(keyNode).joinToString("|")).take(32)
                val baseTitle = rawTitleForText(winText, idx).take(20)
                val title = "$baseTitle…[$ws–$we 字]"
                val body = if (toolText.isNotEmpty()) "$winText\n$toolText" else winText
                val transcript = "${roleLabel(m)}\n$body"
                out += ConversationSegment(
                    index = idx,
                    messageIds = listOf(m.id),
                    nodeKeys = listOf(keyNode),
                    segmentKey = key,
                    title = title,
                    // Keywords strictly from window text (never from truncated-away tail!), so selected segment always has them.
                    keywords = extractKeywords(body),
                    transcript = transcript,
                    charCount = transcript.length,
                    sourceSpans = listOf(SegmentSourceSpan(m.id, ws, we)),
                )
            }
        } else {
            flushPending()
            val wins = slidingWindows(mBody.length, windowSize, overlap)
            wins.forEachIndexed { wIdx, (ws, we) ->
                val winText = mBody.substring(ws, we)
                val idx = out.size
                val keyNode = "${m.id}:${contentVersionOf(m)}@body:$ws-$we#w$wIdx"
                val key = sha256HexLocal(listOf(keyNode).joinToString("|")).take(32)
                val baseTitle = rawTitleForText(winText, idx).take(20)
                val title = "$baseTitle…[$ws–$we 字]"
                val transcript = "${roleLabel(m)}\n$winText"
                out += ConversationSegment(
                    index = idx,
                    messageIds = listOf(m.id),
                    nodeKeys = listOf(keyNode),
                    segmentKey = key,
                    title = title,
                    keywords = extractKeywords(winText),
                    transcript = transcript,
                    charCount = transcript.length,
                    sourceSpans = listOf(SegmentSourceSpan(m.id, 0, m.content.length)),
                )
            }
        }
    }
    flushPending()
    return out
}

data class SegmentSelection(
    val toSummarize: List<ConversationSegment>,
    val recentUserOriginals: List<String>,
    val recentMessageIds: List<String>,
    val recentTurnEntries: List<String> = emptyList(),
)

/** Groups branch path into complete turns (user prompt + all following assistant/tool responses until next user message). */
fun buildConversationTurns(path: List<MessageEntity>): List<Pair<MessageEntity, List<MessageEntity>>> {
    val turns = ArrayList<Pair<MessageEntity, MutableList<MessageEntity>>>()
    var currentResponses: MutableList<MessageEntity>? = null
    for (m in path) {
        if (m.role == MessageRoles.USER) {
            val list = ArrayList<MessageEntity>()
            turns += m to list
            currentResponses = list
        } else {
            currentResponses?.add(m)
        }
    }
    return turns
}

fun formatRecentTurnMessages(messages: List<MessageEntity>): List<String> {
    val out = ArrayList<String>()
    for (m in messages) {
        val parts = ArrayList<String>()
        if (m.content.isNotBlank()) parts += m.content.trim()
        if (m.role == MessageRoles.ASSISTANT && !m.toolCallsJson.isNullOrBlank() && m.toolCallsJson.trim() != "[]") {
            parts += "（工具调用记录：${m.toolCallsJson.trim().take(600)}）"
        }
        if (parts.isNotEmpty()) out += roleLabel(m) + "\n" + parts.joinToString("\n")
    }
    return out
}

fun selectSegmentsForSummary(
    path: List<MessageEntity>,
    segments: List<ConversationSegment>,
    focus: String = "",
    explicitSegmentKeys: Set<String> = emptySet(),
    keepRecentTurns: Int = 3,
    maxSummarySegments: Int = 16,
): SegmentSelection {
    val turns = buildConversationTurns(path).filter { !it.first.content.trim().startsWith("上下文压缩检查点") }
    val recentTurns = if (keepRecentTurns <= 0) emptyList() else turns.takeLast(keepRecentTurns)
    val recentMessages = recentTurns.flatMap { listOf(it.first) + it.second }
    val recentIds = recentMessages.map { it.id }.toSet()
    val recentOriginals = recentTurns.map { it.first.content.trim() }.filter { it.isNotBlank() }
    val recentEntries = formatRecentTurnMessages(recentMessages)

    val explicitSegments = if (explicitSegmentKeys.isEmpty()) emptyList() else segments.filter { it.segmentKey in explicitSegmentKeys }
    if (explicitSegments.size > maxSummarySegments) {
        throw IllegalArgumentException("显式选择的摘要段数（${explicitSegments.size}）超过上限 $maxSummarySegments 段，请减少显式勾选（不会静默截断已选段）")
    }

    // Never fall back to summarizing already-retained recent turns (avoids duplicate content & wasted model calls).
    val candidates = segments.filter { seg -> seg.messageIds.none { it in recentIds } }
    val chosen = linkedSetOf<ConversationSegment>()
    chosen.addAll(explicitSegments)

    val focusTokens = extractKeywords(focus, limit = 20) + focus.split(Regex("\\s+")).filter { it.length >= 2 }.map { it.lowercase() }
    val scored = candidates.map { seg ->
        val kwHits = focusTokens.count { token -> seg.keywords.any { it.contains(token, true) || token.contains(it.lowercase(), true) } }
        val textHits = if (focusTokens.isEmpty()) 0 else focusTokens.count { seg.transcript.contains(it, ignoreCase = true) }
        seg to (kwHits * 5 + textHits)
    }.sortedWith(compareByDescending<Pair<ConversationSegment, Int>> { it.second }.thenByDescending { it.first.index })

    if (focusTokens.isNotEmpty() && focus.isNotBlank()) {
        for ((seg, score) in scored) {
            if (chosen.size >= maxSummarySegments) break
            if (score > 0 || chosen.isEmpty()) chosen.add(seg)
        }
    } else {
        val remaining = maxSummarySegments - chosen.size
        if (remaining > 0 && candidates.isNotEmpty()) {
            val notChosen = candidates.filter { it !in chosen }
            if (notChosen.size <= remaining) {
                chosen.addAll(notChosen)
            } else {
                for (k in 0 until remaining) {
                    val pos = (k.toLong() * (notChosen.size - 1).coerceAtLeast(0) / (remaining - 1).coerceAtLeast(1)).toInt()
                    chosen.add(notChosen[pos.coerceIn(0, notChosen.lastIndex)])
                }
            }
        }
    }
    return SegmentSelection(
        toSummarize = chosen.sortedBy { it.index },
        recentUserOriginals = recentOriginals,
        recentMessageIds = recentMessages.map { it.id },
        recentTurnEntries = recentEntries,
    )
}
