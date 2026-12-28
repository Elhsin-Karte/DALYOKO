package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import java.security.MessageDigest

internal fun segmentSummaryCacheKey(segmentKey: String, demoMode: Boolean, profileId: String = "", model: String = ""): String =
    "seg1|${if (demoMode) "demo" else "real"}|$profileId|$model|$segmentKey"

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

fun buildSegments(
    path: List<MessageEntity>,
    maxSegmentChars: Int = 4_000,
    maxPerMessageChars: Int = 2_000,
): List<ConversationSegment> {
    val meaningful = path.filter { it.role in listOf(MessageRoles.USER, MessageRoles.ASSISTANT, MessageRoles.TOOL) }
    val groups = mutableListOf<MutableList<MessageEntity>>()
    var cur = mutableListOf<MessageEntity>()
    var curChars = 0
    for (m in meaningful) {
        val len = m.content.length.coerceAtMost(maxPerMessageChars)
        if (cur.isNotEmpty() && (m.role == MessageRoles.USER || curChars + len > maxSegmentChars)) {
            groups += cur
            cur = mutableListOf()
            curChars = 0
        }
        cur.add(m)
        curChars += len
    }
    if (cur.isNotEmpty()) groups += cur

    return groups.mapIndexed { idx, group ->
        val nodeKeys = group.map { "${it.id}:${contentVersionOf(it)}" }
        val key = sha256HexLocal(nodeKeys.joinToString("|")).take(32)
        val firstUser = group.firstOrNull { it.role == MessageRoles.USER && it.content.isNotBlank() } ?: group.first()
        val rawTitle = firstUser.content.lineSequence().firstOrNull().orEmpty().trim()
            .removePrefix("上下文压缩检查点 ·").take(28).ifBlank { "片段 ${idx + 1}" }
        val sb = StringBuilder()
        for (m in group) {
            val label = when (m.role) {
                MessageRoles.USER -> "【用户】"
                MessageRoles.ASSISTANT -> if (m.toolCallsJson.isNullOrBlank()) "【助手】" else "【助手·工具调用】"
                else -> "【工具结果】"
            }
            val body = if (m.content.length > maxPerMessageChars) m.content.take(maxPerMessageChars) + "…" else m.content
            if (body.isNotBlank()) sb.append(label).append('\n').append(body).append("\n\n")
        }
        val transcript = sb.toString().trim()
        ConversationSegment(
            index = idx,
            messageIds = group.map { it.id },
            nodeKeys = nodeKeys,
            segmentKey = key,
            title = rawTitle,
            keywords = extractKeywords(group.joinToString("\n") { it.content }),
            transcript = transcript,
            charCount = transcript.length,
        )
    }
}

data class SegmentSelection(
    val toSummarize: List<ConversationSegment>,
    val recentUserOriginals: List<String>,
    val recentMessageIds: List<String>,
)

fun selectSegmentsForSummary(
    path: List<MessageEntity>,
    segments: List<ConversationSegment>,
    focus: String = "",
    explicitSegmentKeys: Set<String> = emptySet(),
    keepRecentTurns: Int = 3,
    maxSummarySegments: Int = 16,
): SegmentSelection {
    val userMsgs = path.filter { it.role == MessageRoles.USER && !it.content.trim().startsWith("上下文压缩检查点") }
    val recentUsers = if (keepRecentTurns <= 0) emptyList() else userMsgs.takeLast(keepRecentTurns)
    val recentIds = recentUsers.map { it.id }.toSet()
    val recentOriginals = recentUsers.map { it.content.trim() }.filter { it.isNotBlank() }

    val candidates = segments.filter { seg -> seg.messageIds.none { it in recentIds } }.ifEmpty { segments.take(1) }
    val chosen = linkedSetOf<ConversationSegment>()
    if (explicitSegmentKeys.isNotEmpty()) {
        segments.filter { it.segmentKey in explicitSegmentKeys }.forEach { chosen.add(it) }
    }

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
        recentMessageIds = recentUsers.map { it.id },
    )
}
