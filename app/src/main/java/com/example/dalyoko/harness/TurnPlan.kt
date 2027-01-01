package com.example.dalyoko.harness

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun newId() = UUID.randomUUID().toString()
internal fun now() = System.currentTimeMillis()

/** A frozen branch and attachment selection. Uploads must use this exact projection. */
data class TurnPlan(
    val conversationId: String,
    val expectedLeaf: String?,
    val isNew: Boolean,
    val preferredModel: String,
    val thinking: String,
    val taskMode: Boolean,
    val path: List<MessageEntity>,
    val files: List<AttachmentEntity>,
    val insertUser: Boolean,
    val historyLimit: Int? = null,
    val includeFiles: Boolean = true,
    val permissionMode: AgentPermissionMode = AgentPermissionMode.ASK,
    val providerProfileId: String = DEEPSEEK_PROFILE_ID,
    val sendSnapshotId: String? = null,
    val editMessageId: String? = null,
    val toolWhitelist: Set<String>? = null,
    val budgetPoolKey: String? = null,
    val customWorkspaceRoot: String? = null,
    val writePathAllowlist: Set<String>? = null,
    val expectedDemoMode: Boolean? = null,
    val preserveBrowserLeaf: Boolean = false,
    val permissionCeiling: AgentPermissionMode? = null,
    val selectedAttachmentIds: Set<String>? = null,
    val fixedBranchAnchor: Boolean = false,
) {
    val user get() = path.last()
    val selected: List<MessageEntity> = (historyLimit?.let { limit ->
        val tail = path.takeLast(limit)
        tail.dropWhile { it.role != MessageRoles.USER }
    } ?: path).filter { it.source != MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE }
    val selectedFiles = if (includeFiles) {
        val ids = selected.filter { it.role == MessageRoles.USER }.mapTo(hashSetOf()) { it.id }
        files.filter {
            !it.localPath.isNullOrEmpty() && (
                if (selectedAttachmentIds != null) {
                    (it.id in selectedAttachmentIds && it.conversationId == conversationId) || it.messageId == user.id
                } else {
                    it.messageId in ids
                }
            )
        }
    } else emptyList()
    val actualModel = if (providerProfileId == DEEPSEEK_PROFILE_ID && selectedFiles.any { it.isImage }) "deepseek-flash" else preferredModel
    val charCount = selected.sumOf { it.content.length.toLong() + if (taskMode && it.toolCallsJson != null) (it.reasoningContent?.length ?: 0) else 0 }
    val tooLarge = charCount > 800_000 || selectedFiles.filter { it.isImage }.sumOf { it.sizeBytes } > MAX_IMAGES
    val needsReview get() = files.isNotEmpty() || charCount > 100_000 || path.size > 100 || taskMode
    companion object { const val MAX_IMAGES = 12L * 1024 * 1024 }
}

internal fun planTurn(
    id: String, conversation: ConversationEntity?, all: List<MessageEntity>, attachments: List<AttachmentEntity>,
    text: String, drafts: List<AttachmentEntity>, model: String, thinking: String, taskMode: Boolean,
    editId: String? = null, retryId: String? = null, permissionMode: AgentPermissionMode = AgentPermissionMode.ASK,
    providerProfileId: String = DEEPSEEK_PROFILE_ID,
): TurnPlan {
    require(model.isNotBlank()) { "请先选择模型" }
    require(all.all { it.conversationId == id } && (conversation == null || conversation.id == id))
    val target = retryId ?: editId ?: conversation?.currentLeafId
    val path = reconstructPath(all, target)
    require(target == null || path.lastOrNull()?.id == target) { "所选分支已变化，请重新选择。" }
    val user: MessageEntity
    val context: List<MessageEntity>
    val added: List<AttachmentEntity>
    if (retryId != null) {
        val last = path.indexOfLast { it.role == MessageRoles.USER }
        require(last >= 0) { "没有可重试的问题" }
        user = path[last]
        context = path.take(last)
        added = emptyList()
    } else {
        if (editId != null) require(path.last().role == MessageRoles.USER) { "只能编辑自己的提问" }
        context = if (editId != null) path.dropLast(1) else path
        // Process kill mid-tool-batch can leave unpaired tool_calls or orphan tool rows at the leaf; the request
        // projection repairs tool pairing in memory so the branch stays usable without inserting fake DB rows.
        user = MessageEntity(newId(), id, context.lastOrNull()?.id, MessageRoles.USER, text.trim(), provider = providerProfileId, model = model, createdAt = now())
        added = (drafts + attachments.filter { it.messageId == editId }).map {
            it.copy(id = newId(), messageId = user.id, conversationId = id, createdAt = now())
        }
        require(user.content.isNotBlank() || added.isNotEmpty()) { "请输入消息或添加附件" }
    }
    val branch = context + user
    val ids = branch.filter { it.role == MessageRoles.USER }.mapTo(hashSetOf()) { it.id }
    return TurnPlan(id, conversation?.currentLeafId, conversation == null, model, thinking, taskMode,
        branch, attachments.filter { it.messageId in ids } + added, retryId == null,
        permissionMode = permissionMode, providerProfileId = providerProfileId, editMessageId = editId)
}

internal fun isContextReadyForUserTurn(context: List<MessageEntity>): Boolean {
    val last = context.lastOrNull() ?: return true
    if (last.role == MessageRoles.ASSISTANT && decodeToolCalls(last.toolCallsJson).isNotEmpty()) return false
    if (last.role != MessageRoles.TOOL) return true
    val trailingToolIds = HashSet<String>()
    var index = context.lastIndex
    while (index >= 0 && context[index].role == MessageRoles.TOOL) {
        context[index].toolCallId?.let { trailingToolIds.add(it) }
        index--
    }
    val anchor = context.getOrNull(index) ?: return false
    if (anchor.role != MessageRoles.ASSISTANT) return false
    val expected = decodeToolCalls(anchor.toolCallsJson).map { it.id }
    return expected.isNotEmpty() && trailingToolIds.containsAll(expected)
}

internal fun siteOf(arguments: String): String? = runCatching {
    val url = Json.parseToJsonElement(arguments).jsonObject["url"]?.jsonPrimitive?.content?.toHttpUrlOrNull() ?: return null
    "${url.scheme}://${url.host}:${url.port}"
}.getOrNull()

internal fun imageMime(bytes: ByteArray): String? {
    if (bytes.size < 12) return null
    val prefix = String(bytes, 0, 12, Charsets.ISO_8859_1)
    return when {
        prefix.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
        prefix.startsWith("\u0089PNG\r\n\u001a\n") -> "image/png"
        prefix.startsWith("GIF87a") || prefix.startsWith("GIF89a") -> "image/gif"
        prefix.startsWith("RIFF") && prefix.endsWith("WEBP") -> "image/webp"
        else -> null
    }
}

internal suspend fun stageAttachment(context: Context, uri: Uri): AttachmentEntity {
    val resolver = context.contentResolver
    val id = newId()
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }?.substringAfterLast('/')?.replace(Regex("[\\p{Cntrl}\\\\\"]"), "_")?.take(180)?.ifBlank { null } ?: "附件"
    val root = File(context.cacheDir, "drafts").apply { mkdirs() }
    val file = File(root, id)
    try {
        requireNotNull(resolver.openInputStream(uri)) { "无法打开附件" }.use { input ->
            file.outputStream().use { output ->
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= 32L * 1024 * 1024) { "单个附件最大 32 MiB" }
                    output.write(buf, 0, n)
                }
                require(total > 0) { "附件为空" }
            }
        }
        val header = ByteArray(12)
        file.inputStream().use { it.read(header) }
        val image = imageMime(header)
        val mime = resolver.getType(uri)
        require(image != null || mime?.startsWith("image/") != true) { "仅支持 JPEG、PNG、WebP 或 GIF 图片" }
        return AttachmentEntity(id, "", "", id, name, image ?: mime, file.length(), file.absolutePath,
            isImage = image != null, createdAt = now())
    } catch (t: Throwable) {
        file.delete()
        throw t
    }
}

internal suspend fun TurnPlan.withCheckpointAttachmentSelection(
    db: AppDatabase,
    allowedAttachmentIds: Set<String>? = null,
): TurnPlan {
    var meta: com.example.dalyoko.data.local.ContextCheckpointMetaEntity? = null
    for (m in path.asReversed()) {
        if (m.conversationId != conversationId) continue
        val candidate = db.contextCheckpointMetaDao().getByRootMessageId(m.id)
        if (candidate != null && candidate.conversationId == conversationId) {
            meta = candidate
            break
        }
    }
    if (meta == null) {
        val legacyRoot = path.firstOrNull { it.conversationId == conversationId && it.parentId == null }
            ?: path.firstOrNull { it.conversationId == conversationId } ?: return this
        meta = db.contextCheckpointMetaDao().getByRootMessageId(legacyRoot.id)
    }
    val finalMeta = meta ?: return this
    if (finalMeta.conversationId != conversationId) return this
    val ids = runCatching {
        Json.parseToJsonElement(finalMeta.selectedAttachmentIdsJson).jsonArray
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .toSet()
    }.getOrDefault(emptySet())

    val rootIdx = path.indexOfFirst { it.id == finalMeta.rootMessageId }
    val postRootUserIds = if (rootIdx >= 0) {
        path.subList(rootIdx + 1, path.size).filter { it.role == MessageRoles.USER }.map { it.id }.toSet()
    } else emptySet()
    val allAtts = db.attachmentDao().getByConversation(conversationId)
    val postRootAttIds = if (postRootUserIds.isEmpty()) emptySet() else {
        allAtts.filter { !it.localPath.isNullOrEmpty() && it.messageId in postRootUserIds }.map { it.id }.toSet()
    }
    val baseIds = ids + postRootAttIds
    val effectiveIds = if (allowedAttachmentIds != null) baseIds.intersect(allowedAttachmentIds) else baseIds
    val extra = if (effectiveIds.isEmpty()) {
        emptyList()
    } else {
        db.attachmentDao().getByConversation(conversationId).filter { it.id in effectiveIds && !it.localPath.isNullOrEmpty() }
    }
    return copy(
        files = (files + extra).distinctBy { it.id },
        selectedAttachmentIds = effectiveIds,
    )
}

internal suspend fun TurnPlan.toRequestMessages(
    canReuseRemoteFileId: (AttachmentEntity) -> Boolean = { it.remoteFileId != null },
    toolErrorByMessageId: Map<String, Boolean> = emptyMap(),
    upload: suspend (AttachmentEntity, File) -> String,
): List<AgentMessage> {
    require(!tooLarge) { "本次内容过长，请缩短发送范围" }
    val byMessage = selectedFiles.groupBy { it.messageId }
    val selectedIds = selected.mapTo(hashSetOf()) { it.id }
    val orphanParts = byMessage.filterKeys { it !in selectedIds }.values.flatten()
    val anchorUserId = selected.lastOrNull { it.role == MessageRoles.USER }?.id ?: user.id
    val result = mutableListOf<AgentMessage>()
    var bytesLeft = TurnPlan.MAX_IMAGES
    for (entity in selected) {
        currentCoroutineContext().ensureActive()
        if (entity.source == MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE) continue
        if (!taskMode && (entity.role == MessageRoles.TOOL || entity.toolCallsJson != null)) continue
        val strictToolCalls = if (entity.toolCallsJson.isNullOrBlank()) null else try {
            decodeToolCallsStrict(entity.toolCallsJson)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            throw IllegalArgumentException("历史消息中的工具调用记录损坏（消息 ${entity.id.take(8)}），已停止发送以防丢失工具调用或工具结果上下文", e)
        }
        val parts = byMessage[entity.id].orEmpty() + (if (entity.id == anchorUserId) orphanParts else emptyList())
        if (parts.isEmpty() && entity.content.isBlank() && entity.toolCallsJson == null && entity.role != MessageRoles.TOOL) continue
        val blocks = if (parts.isEmpty()) null else buildJsonArray {
            if (entity.content.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", entity.content) })
            for (attachment in parts) {
                if (attachment.isImage) {
                    val file = File(requireNotNull(attachment.localPath))
                    require(file.isFile && file.length() == attachment.sizeBytes) { "附件缺失或已改变：${attachment.fileName}" }
                    bytesLeft -= file.length()
                    require(bytesLeft >= 0) { "单次发送图片上限 12 MiB" }
                    val bytes = file.readBytes()
                    val mime = requireNotNull(imageMime(bytes)) { "无法识别图片格式" }
                    val data = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    add(buildJsonObject {
                        put("type", "image_url"); putJsonObject("image_url") { put("url", "data:$mime;base64,$data") }
                    })
                } else {
                    val reusable = attachment.remoteFileId?.takeIf { canReuseRemoteFileId(attachment) }
                    val localFile = attachment.localPath?.let { File(it) }?.takeIf { it.isFile && it.length() == attachment.sizeBytes }
                    val remote = reusable ?: run {
                        val f = localFile ?: throw IllegalArgumentException("附件缺失或已改变：${attachment.fileName}")
                        upload(attachment, f)
                    }
                    add(buildJsonObject { put("type", "file"); put("file_id", remote) })
                }
            }
        }
        result += AgentMessage(
            role = when (entity.role) {
                MessageRoles.USER -> AgentRole.USER
                MessageRoles.ASSISTANT -> AgentRole.ASSISTANT
                MessageRoles.TOOL -> AgentRole.TOOL
                MessageRoles.SYSTEM -> AgentRole.SYSTEM
                else -> error("Unsupported stored message role: ${entity.role}")
            },
            content = entity.content,
            toolCallId = entity.toolCallId,
            toolCalls = strictToolCalls ?: emptyList(),
            reasoningContent = if (taskMode && entity.toolCallsJson != null) entity.reasoningContent.orEmpty() else "",
            contentBlocks = blocks,
            toolIsError = if (entity.role == MessageRoles.TOOL) (toolErrorByMessageId[entity.id] ?: entity.content.startsWith("ERROR:")) else null,
        )
    }
    val paired = result.withStrictToolPairing()
    require(paired.lastOrNull()?.role == AgentRole.USER && (user.content.isNotBlank() || byMessage[user.id]?.isNotEmpty() == true || orphanParts.isNotEmpty())) { "当前问题没有可发送的文字或附件" }
    return paired
}

internal fun List<AgentMessage>.withStrictToolPairing(): List<AgentMessage> {
    val out = ArrayList<AgentMessage>(size + 4)
    val pending = ArrayList<String>()
    fun flushMissing() {
        if (pending.isEmpty()) return
        for (id in pending) {
            out += AgentMessage(
                role = AgentRole.TOOL,
                content = "ERROR: Tool execution cancelled before completion (interrupted run).",
                toolCallId = id,
            )
        }
        pending.clear()
    }
    for (msg in this) {
        when {
            msg.role == AgentRole.ASSISTANT && msg.toolCalls.isNotEmpty() -> {
                flushMissing()
                val distinctCalls = msg.toolCalls.distinctBy { it.id }
                out += if (distinctCalls.size == msg.toolCalls.size) msg else msg.copy(toolCalls = distinctCalls)
                for (c in distinctCalls) pending.add(c.id)
            }
            msg.role == AgentRole.TOOL -> {
                val id = msg.toolCallId
                if (id != null && pending.remove(id)) out += msg
            }
            else -> {
                flushMissing()
                out += msg
            }
        }
    }
    flushMissing()
    return out
}
