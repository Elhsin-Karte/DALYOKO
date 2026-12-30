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

    /**
     * A09 unified lifecycle deletion for a conversation.
     * - Removes non-FK rows: queued_sends, send_snapshots, context_pins, context_references, context_checkpoints,
     *   persistent_drafts, scheduled_tasks, run_acceptance_specs and run_expected_artifacts.
     * - Preserves cost ledger rows (usage_ledger_entries) with conversationId unlinked to NULL so budget accounting is intact.
     * - Deletes conversations row for FK cascades; cleans unreferenced app-owned files (chat-files/imports/restored-attachments
     *   and orphaned staged queue/schedule files), never touching workspace files or files still referenced elsewhere.
     */
    suspend fun deleteConversation(conversationId: String) {
        markConversationDeletedForDrafts(conversationId)
        val extraStagedPaths = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val snapManifestsBefore = runCatching {
                database.query("SELECT attachmentManifestJson FROM send_snapshots WHERE conversationId = ?", arrayOf(conversationId)).use { cur ->
                    buildList { while (cur.moveToNext()) add(cur.getString(0)) }
                }
            }.getOrDefault(emptyList())
            val taskRefsBefore = runCatching {
                database.query("SELECT attachmentRefsJson FROM scheduled_tasks WHERE conversationId = ?", arrayOf(conversationId)).use { cur ->
                    buildList { while (cur.moveToNext()) add(cur.getString(0)) }
                }
            }.getOrDefault(emptyList())
            val draftStagedBefore = runCatching {
                database.query(
                    "SELECT stagedJson FROM persistent_drafts WHERE conversationId IN (?, ?) OR conversationId LIKE ? OR conversationId LIKE ?",
                    arrayOf(conversationId, "new:$conversationId", "$conversationId#failed_enqueue%", "new:$conversationId#failed_enqueue%"),
                ).use { cur -> buildList { while (cur.moveToNext()) add(cur.getString(0)) } }
            }.getOrDefault(emptyList())
            val paths = mutableSetOf<String>()
            for (rawJson in snapManifestsBefore + taskRefsBefore + draftStagedBefore) {
                runCatching {
                    val arr = org.json.JSONArray(rawJson)
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val lp = obj.optString("localPath", "")
                        if (lp.isNotBlank()) paths += lp
                    }
                }
            }
            paths
        }

        val candidatePaths = database.withTransaction {
            val attachmentPaths = attachmentDao.getByConversation(conversationId)
                .mapNotNull { it.localPath }
                .filter { it.isNotBlank() }
                .toSet()
            val wdb = database.openHelper.writableDatabase
            wdb.execSQL(
                "DELETE FROM run_expected_artifacts WHERE runId IN (SELECT runId FROM run_acceptance_specs WHERE conversationId = ?) OR runId IN (SELECT id FROM agent_runs WHERE conversationId = ?)",
                arrayOf<Any?>(conversationId, conversationId),
            )
            wdb.execSQL("DELETE FROM run_acceptance_specs WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("DELETE FROM queued_sends WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("DELETE FROM send_snapshots WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("DELETE FROM context_pins WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("DELETE FROM context_references WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("DELETE FROM context_checkpoints WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL(
                "DELETE FROM persistent_drafts WHERE conversationId IN (?, ?) OR conversationId LIKE ? OR conversationId LIKE ?",
                arrayOf<Any?>(conversationId, "new:$conversationId", "$conversationId#failed_enqueue%", "new:$conversationId#failed_enqueue%"),
            )
            wdb.execSQL("DELETE FROM scheduled_tasks WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            wdb.execSQL("UPDATE usage_ledger_entries SET conversationId = NULL WHERE conversationId = ?", arrayOf<Any?>(conversationId))
            conversationDao.delete(conversationId)
            attachmentPaths + extraStagedPaths
        }
        cleanupUnreferencedAttachmentFiles(candidatePaths)
    }

    /**
     * Removes orphaned app-owned attachment copies after conversation row delete (FK CASCADE removes DB rows
     * but never touched filesDir/chat-files or filesDir/imports, leaking storage permanently).
     * Only deletes canonical non-symlink regular files inside app-owned attachment/staging roots that no remaining
     * row, snapshot manifest or task ref references. Never touches workspace or shared files.
     */
    private suspend fun cleanupUnreferencedAttachmentFiles(candidatePaths: Set<String>) {
        if (candidatePaths.isEmpty()) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val filesDir = runCatching { com.example.dalyoko.AppContextHolder.require().filesDir.canonicalFile }.getOrNull()
                ?: return@withContext
            val roots = listOf("chat-files", "imports", "restored-attachments", "queued-drafts", "scheduled-drafts").mapNotNull { sub ->
                runCatching { java.io.File(filesDir, sub).canonicalFile }.getOrNull()
            }
            val referencedPaths = HashSet<String>()
            val corruptJsonBlobs = ArrayList<String>()
            fun addPathStr(p: String?) {
                if (p.isNullOrBlank() || p == "null") return
                referencedPaths.add(p)
                referencedPaths.add(runCatching { java.io.File(p).canonicalPath }.getOrDefault(p))
            }
            fun scanJsonColumn(sql: String) {
                val cur = database.query(sql, emptyArray<Any?>())
                cur.use { c ->
                    while (c.moveToNext()) {
                        val raw = c.getString(0) ?: continue
                        val parsedOk = runCatching {
                            val arr = org.json.JSONArray(raw)
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                if (obj.has("localPath") && !obj.isNull("localPath")) {
                                    addPathStr(obj.optString("localPath", ""))
                                }
                            }
                        }.isSuccess
                        if (!parsedOk) corruptJsonBlobs.add(raw)
                    }
                }
            }
            attachmentDao.getAllLocalPaths().forEach { addPathStr(it) }
            scanJsonColumn("SELECT attachmentManifestJson FROM send_snapshots")
            scanJsonColumn("SELECT attachmentRefsJson FROM scheduled_tasks")
            scanJsonColumn("SELECT stagedJson FROM persistent_drafts")
            for (raw in candidatePaths) {
                runCatching {
                    val f = java.io.File(raw).canonicalFile
                    val ownerRoot = roots.firstOrNull { r -> f.path.startsWith(r.path + java.io.File.separator) }
                        ?: return@runCatching
                    if (f.canonicalPath in referencedPaths || f.path in referencedPaths) return@runCatching
                    if (corruptJsonBlobs.isNotEmpty() && corruptJsonBlobs.any { it.contains(f.path) }) return@runCatching
                    if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) return@runCatching
                    f.delete()
                    // Non-recursive delete only removes now-empty per-batch/per-conversation subdirectories.
                    val parent = f.parentFile?.canonicalFile
                    if (parent != null && parent.path != ownerRoot.path && parent.path.startsWith(ownerRoot.path + java.io.File.separator)) {
                        parent.delete()
                    }
                }
            }
        }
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

private val conversationDraftDeletionTombstones: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

internal fun markConversationDeletedForDrafts(conversationId: String) {
    conversationDraftDeletionTombstones.add(conversationId)
}

internal fun isConversationMarkedDeletedForDrafts(conversationId: String): Boolean =
    conversationDraftDeletionTombstones.contains(conversationId)
