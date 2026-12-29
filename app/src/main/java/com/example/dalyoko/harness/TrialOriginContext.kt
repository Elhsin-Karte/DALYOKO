package com.example.dalyoko.harness

import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.reconstructPath

/**
 * A02: cross-conversation inheritance for trial branches uses explicit lineage in trial_groups/trial_branches
 * while messages.parentId only points to nodes in the same conversation.
 * When building a model request on a trial branch conversation, prepend the frozen origin branch prefix for context.
 */
internal suspend fun originContextPrefixForConversation(db: AppDatabase, conversationId: String): List<MessageEntity> {
    val tb = db.trialBranchDao().getByTrialConversationId(conversationId) ?: return emptyList()
    val group = db.trialGroupDao().get(tb.groupId) ?: return emptyList()
    if (group.sourceConversationId == conversationId || group.baseNodeId.isBlank()) return emptyList()
    val sourceRows = db.messageDao().getByConversation(group.sourceConversationId)
    return runCatching { reconstructPath(sourceRows, group.baseNodeId) }.getOrDefault(emptyList())
}

internal suspend fun TurnPlan.withTrialOriginContext(db: AppDatabase): TurnPlan {
    val prefix = originContextPrefixForConversation(db, conversationId)
    if (prefix.isEmpty()) return this
    val existingIds = path.mapTo(HashSet()) { it.id }
    val extra = prefix.filter { it.id !in existingIds }
    if (extra.isEmpty()) return this
    return copy(path = extra + path)
}
