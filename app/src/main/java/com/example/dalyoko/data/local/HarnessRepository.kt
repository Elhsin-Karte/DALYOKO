package com.example.dalyoko.data.local

import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

class HarnessRepository(private val database: AppDatabase) {
    private val conversationDao = database.conversationDao()
    private val messageDao = database.messageDao()
    private val runDao = database.agentRunDao()
    private val approvalDao = database.approvalDao()
    private val attachmentDao = database.attachmentDao()

    fun observeConversationSummaries(): Flow<List<ConversationSummary>> =
        conversationDao.observeSummaries()

    fun observeConversation(conversationId: String): Flow<ConversationEntity?> =
        conversationDao.observe(conversationId)

    fun observePathMessages(conversationId: String): Flow<List<MessageEntity>> = combine(
        conversationDao.observe(conversationId),
        messageDao.observeByConversation(conversationId),
    ) { conversation, messages ->
        reconstructPath(messages, conversation?.currentLeafId)
    }

    fun observeApprovals(conversationId: String): Flow<List<ApprovalEntity>> =
        approvalDao.observeByConversation(conversationId)

    fun observeAllMessages(conversationId: String): Flow<List<MessageEntity>> =
        messageDao.observeAllByConversation(conversationId)

    fun observeAttachments(conversationId: String): Flow<List<AttachmentEntity>> =
        attachmentDao.observeByConversation(conversationId)

    suspend fun createConversation(modelId: String): String {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        conversationDao.insert(
            ConversationEntity(
                id = id,
                title = "新对话",
                currentLeafId = null,
                modelId = modelId,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return id
    }

    suspend fun getConversation(conversationId: String): ConversationEntity? =
        conversationDao.get(conversationId)

    suspend fun getPathMessages(conversationId: String): List<MessageEntity> {
        val conversation = conversationDao.get(conversationId) ?: return emptyList()
        return reconstructPath(
            messageDao.getByConversation(conversationId),
            conversation.currentLeafId,
        )
    }

    suspend fun getAllMessages(conversationId: String): List<MessageEntity> =
        messageDao.getByConversation(conversationId)

    suspend fun getPathTo(conversationId: String, leafId: String): List<MessageEntity> =
        reconstructPath(messageDao.getByConversation(conversationId), leafId)

    suspend fun getMessage(messageId: String): MessageEntity? = messageDao.get(messageId)

    suspend fun appendMessage(message: MessageEntity) {
        database.withTransaction {
            messageDao.insert(message)
            conversationDao.updateLeaf(
                id = message.conversationId,
                leafId = message.id,
                updatedAt = message.createdAt,
            )
        }
    }

    suspend fun createRun(
        conversationId: String,
        userMessageId: String,
        modelId: String,
    ): String {
        val id = UUID.randomUUID().toString()
        runDao.insert(
            AgentRunEntity(
                id = id,
                conversationId = conversationId,
                userMessageId = userMessageId,
                status = RunStatuses.RUNNING,
                modelId = modelId,
                startedAt = System.currentTimeMillis(),
            ),
        )
        return id
    }

    suspend fun finishRun(runId: String, status: String, error: String?) {
        runDao.finish(
            id = runId,
            status = status,
            error = error,
            finishedAt = System.currentTimeMillis(),
        )
    }

    suspend fun updateConversationTitle(conversationId: String, title: String) {
        conversationDao.updateTitle(conversationId, title, System.currentTimeMillis())
    }

    suspend fun updateCurrentLeaf(conversationId: String, leafId: String) {
        conversationDao.updateLeaf(conversationId, leafId, System.currentTimeMillis())
    }

    suspend fun updateConversationModel(conversationId: String, modelId: String) {
        conversationDao.updateModel(conversationId, modelId, System.currentTimeMillis())
    }

    suspend fun deleteConversation(conversationId: String) {
        conversationDao.delete(conversationId)
    }

    suspend fun hasConversationApproval(conversationId: String, toolName: String): Boolean =
        approvalDao.hasDecision(
            conversationId = conversationId,
            toolName = toolName,
            decision = ApprovalDecision.ALLOW_CONVERSATION.name,
        )

    suspend fun insertApproval(
        runId: String,
        conversationId: String,
        messageId: String?,
        toolName: String,
        argumentsJson: String,
        decision: ApprovalDecision,
    ) {
        approvalDao.insert(
            ApprovalEntity(
                id = UUID.randomUUID().toString(),
                runId = runId,
                conversationId = conversationId,
                messageId = messageId,
                toolName = toolName,
                argumentsJson = argumentsJson,
                decision = decision.name,
                scope = if (decision == ApprovalDecision.ALLOW_CONVERSATION) "CONVERSATION" else "ONCE",
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun cancelRunningRuns() {
        runDao.replaceStatus(RunStatuses.RUNNING, RunStatuses.CANCELLED)
    }
}

internal fun reconstructPath(
    messages: List<MessageEntity>,
    leafId: String?,
): List<MessageEntity> {
    if (leafId == null) return emptyList()

    val byId = messages.associateBy { it.id }
    val path = ArrayList<MessageEntity>()
    val visited = HashSet<String>()
    var current = byId[leafId]

    while (current != null && visited.add(current.id)) {
        path += current
        current = current.parentId?.let { byId[it] }
    }
    return path.asReversed()
}
