package com.example.dalyoko.ui.chat

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.parseUsageTokens

const val CONTEXT_CHECKPOINT_PREFIX = "上下文压缩检查点"

fun contextUsageRatio(path: List<MessageEntity>, contextWindowTokens: Int): Float? {
    val lastAssistant = path.lastOrNull { it.role == MessageRoles.ASSISTANT } ?: return null
    val promptTokens = parseUsageTokens(lastAssistant.usageJson).first ?: return null
    return promptTokens.toFloat() / contextWindowTokens.coerceAtLeast(1)
}

fun shouldShowContextBanner(
    ratio: Float?,
    busy: Boolean,
    compacting: Boolean,
    rootContent: String?,
    currentLeafId: String?,
    dismissedLeafId: String?,
    threshold: Float = 0.75f,
): Boolean {
    if (ratio == null || ratio < threshold) return false
    if (busy || compacting) return false
    if (rootContent?.startsWith(CONTEXT_CHECKPOINT_PREFIX) == true) return false
    if (currentLeafId == null || currentLeafId == dismissedLeafId) return false
    return true
}

fun shouldPrewarmSummary(
    ratio: Float?,
    enabled: Boolean,
    busy: Boolean,
    compacting: Boolean,
    pathSize: Int,
): Boolean = enabled && ratio != null && ratio >= 0.70f && !busy && !compacting && pathSize >= 4
