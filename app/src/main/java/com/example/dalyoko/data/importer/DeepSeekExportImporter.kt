package com.example.dalyoko.data.importer

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.WorkspaceEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * How an import should treat a selected conversation that already exists locally
 * (matched by export id or by [ConversationEntity.sourceConversationId]).
 */
enum class ImportDuplicatePolicy {
    /** Keep the existing conversation and do not import the session again. */
    SKIP,

    /** Create an independent conversation with a fresh id; the existing conversation is untouched. */
    COPY,

    /**
     * Keep every existing conversation derived from this session (the direct import and all
     * copies created earlier) and their messages. Only attachments that are missing locally
     * (missing rows, a null local path, or a local file that no longer exists) are filled in from
     * the package. Existing attachments, messages, title, current leaf and timestamps are not
     * rewritten. When no duplicate exists, the session is imported normally.
     */
    REPAIR,
}

/**
 * Hard limits applied while reading a package. The defaults are sized for real DeepSeek exports;
 * tests can pass smaller values to exercise rejection and cleanup paths.
 */
data class ImportLimits(
    val maxPackageBytes: Long = 1024L * 1024 * 1024,
    val maxManifestBytes: Long = 1024L * 1024,
    val maxIndexBytes: Long = 4L * 1024 * 1024,
    val maxSessionBytes: Long = 32L * 1024 * 1024,
    val maxTotalSessionBytes: Long = 256L * 1024 * 1024,
    val maxAttachmentBytes: Long = 64L * 1024 * 1024,
    val maxTotalAttachmentBytes: Long = 512L * 1024 * 1024,
)

/** Per-session choice for damaged or partially damaged DeepSeek export sessions. */
enum class ImportSessionAction {
    /** Import as an independent copy without rewriting message parent links. */
    IMPORT_COPY,

    /** Import and repair missing-parent / cycle / self-parent edges to root with warning notes. */
    REPAIR_TO_ROOT,

    /** Skip this session. */
    SKIP,
}

/**
 * One conversation listed in the package index, with the counters the selection UI needs.
 * [attachmentCount] counts file references, while [imageCount] and [distinctAttachmentFiles]
 * count distinct files (the same image can be referenced by several messages).
 */
data class ImportSessionPreview(
    val sourceId: String,
    val title: String,
    val messageCount: Int,
    val leafCount: Int,
    val attachmentCount: Int,
    val imageCount: Int,
    val distinctAttachmentFiles: Int,
    val duplicate: Boolean,
    val currentLeafSourceId: Long? = null,
    val updatedAt: Long? = null,
    /** Non-null when this entry cannot be imported; such rows are not selectable. */
    val error: String? = null,
    val issues: List<String> = emptyList(),
    val issueCount: Int = 0,
)

/** Result of reading a package index without writing to the database. */
data class ImportPreview(
    val exportFormatVersion: Int,
    val sessions: List<ImportSessionPreview>,
) {
    val validSessions: List<ImportSessionPreview>
        get() = sessions.filter { it.error == null }

    val duplicateCount: Int
        get() = sessions.count { it.duplicate }

    val totalMessageCount: Int
        get() = sessions.sumOf { it.messageCount }

    val totalAttachmentCount: Int
        get() = sessions.sumOf { it.attachmentCount }
}

/** Progress emitted while selected conversations are imported. [current] is completed sessions. */
data class ImportProgress(
    val current: Int,
    val total: Int,
    val sessionTitle: String,
)

/** A selected conversation (or repair target) that could not be processed completely. */
data class ImportFailure(
    val sourceId: String,
    val title: String,
    val message: String,
)

/** A conversation created by this import run. [copied] is true when a duplicate was copied. */
data class ImportedConversation(
    val conversationId: String,
    val sourceId: String,
    val title: String,
    val copied: Boolean,
    val messageCount: Int,
)

/**
 * Outcome of an import. The first four fields keep their original meaning so existing callers
 * of [DeepSeekExportImporter.importFromUri] keep working.
 *
 * [attachments] counts attachment rows created together with a new conversation (import or copy).
 * [repairedAttachments] counts attachment rows inserted or relinked by [ImportDuplicatePolicy.REPAIR].
 * [repairedConversations] counts existing conversations inspected by REPAIR, including ones that
 * already had every attachment.
 */
data class ImportSummary(
    val conversations: Int,
    val messages: Int,
    val attachments: Int,
    val skipped: Int,
    val copied: Int = 0,
    val failed: Int = 0,
    val imported: List<ImportedConversation> = emptyList(),
    val failures: List<ImportFailure> = emptyList(),
    val repairedConversations: Int = 0,
    val repairedAttachments: Int = 0,
) {
    val importedConversationIds: List<String>
        get() = imported.map { it.conversationId }
}

class DeepSeekExportException(message: String) : Exception(message)

/**
 * Imports DeepSeek export packages (export format version 3).
 *
 * The original [importFromUri] contract is unchanged: every session is imported and existing
 * conversations are skipped by id. [preview] and [importSelected] add selective import, with
 * [ImportDuplicatePolicy] deciding what happens to sessions that already exist.
 *
 * Safety properties:
 * - Zip entry paths are never used as filesystem destinations. Attachments are only copied to
 *   `<filesDir>/imports/<conversationId>/<sanitized file id>_<sanitized file name>`, after a
 *   canonical-path containment check. `export_path` values must stay inside the exporting
 *   conversation's `chat_sessions/<id>_files/` directory and may not contain `..`, `.`, drive or
 *   URI-style prefixes, backslashes or control characters.
 * - Individual zip entries, the whole package and the total copied attachment bytes are bounded
 *   by [ImportLimits]; declared sizes are checked up front and streamed reads enforce the same
 *   limit in case a central-directory size is forged.
 * - Files newly created for a conversation or repair target are deleted again when that unit
 *   fails (copy error, oversized attachment or database transaction failure). Files that existed
 *   before the run are never deleted.
 */
class DeepSeekExportImporter(
    context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val limits: ImportLimits = ImportLimits(),
) {
    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Imports every valid session in the package and skips conversations whose id already exists.
     * This is the original all-or-nothing entry point; parse errors still abort the call.
     */
    suspend fun importFromUri(uri: Uri): ImportSummary = withZipFromUri(uri) { zip ->
        importAllSessions(zip)
    }

    /**
     * Reads the package index and per-session metadata without writing to the database.
     * Missing/invalid manifest and unreadable zip files throw [DeepSeekExportException]; a single
     * broken session is reported through [ImportSessionPreview.error] instead of failing preview.
     */
    suspend fun preview(uri: Uri): ImportPreview = withZipFromUri(uri) { zip ->
        val bundle = readExport(zip)
        buildPreview(zip, bundle)
    }

    /**
     * Imports only [selectedSourceIds]. Sessions that fail to parse or insert are reported in
     * [ImportSummary.failures] and do not stop the remaining selected sessions. Fatal package
     * errors (unreadable file, missing manifest, unsupported format) throw [DeepSeekExportException].
     *
     * A selected id that already exists is handled according to [duplicatePolicy]: skipped, copied
     * to a new id, or repaired in place for missing attachments.
     */
    suspend fun importSelected(
        uri: Uri,
        selectedSourceIds: Set<String>,
        duplicatePolicy: ImportDuplicatePolicy = ImportDuplicatePolicy.SKIP,
        sessionActions: Map<String, ImportSessionAction> = emptyMap(),
        onProgress: (ImportProgress) -> Unit = {},
    ): ImportSummary = withZipFromUri(uri) { zip ->
        if (selectedSourceIds.isEmpty()) {
            return@withZipFromUri ImportSummary(0, 0, 0, 0)
        }
        importSelectedSessions(zip, selectedSourceIds, duplicatePolicy, sessionActions, onProgress)
    }

    // ---------------------------------------------------------------------------------------------
    // Package reading and limits
    // ---------------------------------------------------------------------------------------------

    private suspend fun <T> withZipFromUri(uri: Uri, block: suspend (ZipFile) -> T): T =
        withContext(Dispatchers.IO) {
            val tempFile = File(appContext.cacheDir, "dalyoko-import-${UUID.randomUUID()}.zip")
            try {
                val input = try {
                    appContext.contentResolver.openInputStream(uri)
                } catch (failure: Exception) {
                    throw DeepSeekExportException("无法读取所选文件：${failure.describe()}")
                } ?: throw DeepSeekExportException("无法读取所选文件")
                try {
                    input.use { source ->
                        tempFile.outputStream().use { target ->
                            copyWithLimit(source, target, limits.maxPackageBytes, "导出包")
                        }
                    }
                } catch (failure: DeepSeekExportException) {
                    throw failure
                } catch (failure: Exception) {
                    throw DeepSeekExportException("无法读取所选文件：${failure.describe()}")
                }
                val zip = try {
                    ZipFile(tempFile)
                } catch (failure: Exception) {
                    throw DeepSeekExportException("无法打开导出包：所选文件不是有效的 zip 压缩包")
                }
                zip.use { archive -> block(archive) }
            } finally {
                tempFile.delete()
            }
        }

    private fun copyWithLimit(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        label: String,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw DeepSeekExportException("$label 超过大小上限（${formatBytes(maxBytes)}）")
            }
            output.write(buffer, 0, read)
        }
        return total
    }

    private fun ZipFile.readTextLimited(entry: ZipEntry, maxBytes: Long, label: String): String {
        if (entry.size > maxBytes) {
            throw DeepSeekExportException("$label 超过大小上限（${formatBytes(maxBytes)}）")
        }
        val output = ByteArrayOutputStream()
        getInputStream(entry).use { input ->
            copyWithLimit(input, output, maxBytes, label)
        }
        return output.toString("UTF-8")
    }

    private data class ExportBundle(
        val exportFormatVersion: Int,
        val indexByConversation: Map<String, IndexEntryDto>,
        val sessionEntries: List<ZipEntry>,
    )

    private fun readExport(zip: ZipFile): ExportBundle {
        val manifestEntry = zip.getEntry("manifest.json")
            ?: throw DeepSeekExportException("这不是 DeepSeek 导出包：缺少 manifest.json")
        val manifest = parseManifest(
            zip.readTextLimited(manifestEntry, limits.maxManifestBytes, "manifest.json"),
        )
        val exportFormatVersion = manifest.exportFormatVersion
        if (exportFormatVersion == null || exportFormatVersion != 3) {
            throw DeepSeekExportException(
                "不支持这个导出格式版本：${exportFormatVersion ?: "未知"}，当前支持版本 3",
            )
        }
        val indexByConversation = readIndex(zip)
        val sessionEntries = zip.entries().asSequence()
            .filter { SESSION_FILE.matches(it.name) && !it.isDirectory }
            .sortedBy { it.name }
            .toList()
        if (sessionEntries.isEmpty()) {
            throw DeepSeekExportException("导出包中没有会话文件")
        }
        val declaredSessionBytes = sessionEntries.sumOf { entry -> entry.size.coerceAtLeast(0L) }
        if (declaredSessionBytes > limits.maxTotalSessionBytes) {
            throw DeepSeekExportException(
                "导出包中的会话数据超过大小上限（${formatBytes(limits.maxTotalSessionBytes)}）",
            )
        }
        return ExportBundle(
            exportFormatVersion = exportFormatVersion,
            indexByConversation = indexByConversation,
            sessionEntries = sessionEntries,
        )
    }

    private fun decodeSession(zip: ZipFile, entry: ZipEntry): ExportConversationDto =
        runCatching {
            json.decodeFromString<ExportConversationDto>(
                zip.readTextLimited(
                    entry,
                    limits.maxSessionBytes,
                    "会话文件 ${entry.safeLabel()}",
                ),
            )
        }.getOrElse { failure ->
            if (failure is DeepSeekExportException) throw failure
            throw DeepSeekExportException(
                "无法解析 ${entry.name}：${failure.describe()}",
            )
        }

    private fun sessionIdFromEntry(entry: ZipEntry): String =
        entry.name.substringAfterLast('/').removeSuffix(".json").ifBlank { entry.name }

    // ---------------------------------------------------------------------------------------------
    // Preview
    // ---------------------------------------------------------------------------------------------

    private suspend fun buildPreview(zip: ZipFile, bundle: ExportBundle): ImportPreview {
        val now = System.currentTimeMillis()
        val seenSourceIds = HashSet<String>()
        val sessions = bundle.sessionEntries.map { entry ->
            val fallbackId = sessionIdFromEntry(entry)
            try {
                val dto = decodeSession(zip, entry)
                val indexEntry = bundle.indexByConversation[dto.id]
                val title = resolveTitle(dto, indexEntry)
                val messageDtos = dto.messages.orEmpty()
                val stats = sessionStats(zip, dto)
                val structure = analyzeSessionStructure(dto)
                val error = when {
                    dto.id.isBlank() -> "会话 id 为空"
                    !seenSourceIds.add(dto.id) -> "导出包内存在重复的会话 id"
                    messageDtos.none { it.id != null } -> "会话没有可导入的消息"
                    structure.hasDuplicateMessageIds -> "会话内存在重复的消息 ID（${structure.duplicateMessageIds.size} 个），禁止静默覆盖"
                    stats.oversizedAttachment -> {
                        "包含超过单文件大小上限（${formatBytes(limits.maxAttachmentBytes)}）的附件"
                    }
                    else -> null
                }
                val (_, updatedAt) = resolveTimestamps(dto, indexEntry, now)
                ImportSessionPreview(
                    sourceId = dto.id.ifBlank { fallbackId },
                    title = title.ifBlank { "导入的对话" },
                    messageCount = stats.messageCount,
                    leafCount = stats.leafCount,
                    attachmentCount = stats.attachmentCount,
                    imageCount = stats.imageCount,
                    distinctAttachmentFiles = stats.distinctFiles,
                    duplicate = dto.id.isNotBlank() && hasExistingConversation(dto.id),
                    currentLeafSourceId = resolveCurrentLeafSourceId(dto),
                    updatedAt = updatedAt,
                    error = error,
                    issues = structure.issues,
                    issueCount = structure.issues.size,
                )
            } catch (failure: DeepSeekExportException) {
                ImportSessionPreview(
                    sourceId = fallbackId,
                    title = "无法读取的会话",
                    messageCount = 0,
                    leafCount = 0,
                    attachmentCount = 0,
                    imageCount = 0,
                    distinctAttachmentFiles = 0,
                    duplicate = false,
                    currentLeafSourceId = null,
                    updatedAt = null,
                    error = failure.message ?: "无法解析会话文件",
                    issues = listOf(failure.message ?: "无法解析会话文件"),
                    issueCount = 1,
                )
            }
        }.sortedWith(
            compareByDescending<ImportSessionPreview> { it.updatedAt ?: Long.MIN_VALUE }
                .thenBy { it.sourceId },
        )
        return ImportPreview(
            exportFormatVersion = bundle.exportFormatVersion,
            sessions = sessions,
        )
    }

    private data class SessionStructureAnalysis(
        val issues: List<String>,
        val hasDuplicateMessageIds: Boolean,
        val duplicateMessageIds: Set<Long>,
        val cutParentMessageIds: Set<Long>,
    )

    /** Pure message-tree & fragment integrity analysis shared by preview and selected import. */
    private fun analyzeSessionStructure(dto: ExportConversationDto): SessionStructureAnalysis {
        val messageDtos = dto.messages.orEmpty()
        val idList = messageDtos.mapNotNull { it.id }
        val idSet = idList.toSet()
        val dupIds = idList.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.sorted()
        val issues = ArrayList<String>()
        val cutParents = LinkedHashSet<Long>()

        if (dupIds.isNotEmpty()) {
            issues += "重复消息 ID：${dupIds.take(5).joinToString("、")}（共 ${dupIds.size} 个，禁止静默覆盖）"
        }
        val missingParentCount = messageDtos.count { m ->
            val p = m.parentId
            m.id != null && p != null && p !in idSet
        }
        if (missingParentCount > 0) {
            issues += "缺失父节点：$missingParentCount 条消息的原父节点不在会话内（默认留作断点，修复模式将置为根并记录警告）"
            messageDtos.forEach { m -> if (m.id != null && m.parentId != null && m.parentId !in idSet) cutParents.add(m.id) }
        }
        val selfParentIds = messageDtos.mapNotNull { m -> m.id?.takeIf { m.parentId == it } }.distinct()
        if (selfParentIds.isNotEmpty()) {
            issues += "自引用父节点：${selfParentIds.size} 条消息 parent_id 指向自身"
            cutParents.addAll(selfParentIds)
        }

        val parentMap = HashMap<Long, Long>()
        for (m in messageDtos) {
            val mid = m.id ?: continue
            val p = m.parentId ?: continue
            if (p in idSet && p != mid) parentMap.putIfAbsent(mid, p)
        }
        val color = HashMap<Long, Int>()
        val cycleNodes = LinkedHashSet<Long>()
        for (start in parentMap.keys) {
            if (color.getOrDefault(start, 0) != 0) continue
            val chain = ArrayList<Long>()
            var cur: Long? = start
            while (cur != null && color.getOrDefault(cur, 0) == 0) {
                color[cur] = 1
                chain += cur
                cur = parentMap[cur]
            }
            if (cur != null && color[cur] == 1) {
                val idx = chain.indexOf(cur)
                if (idx >= 0) cycleNodes.addAll(chain.subList(idx, chain.size))
            }
            for (id in chain) color[id] = 2
        }
        if (cycleNodes.isNotEmpty()) {
            issues += "环形父链：${cycleNodes.size} 条消息处于父节点循环中（修复模式将把循环边断开为根）"
            cutParents.addAll(cycleNodes)
        }
        if (dto.currentMessageId != null && dto.currentMessageId !in idSet) {
            issues += "非法当前叶节点：current_message_id=${dto.currentMessageId} 不在消息列表中（导入时将回退到有效叶节点）"
        }
        val unlinkedAttMessages = messageDtos.count { m ->
            m.id == null && extractAttachmentRefs(m.fragments.orEmpty().mapNotNull { f -> f as? JsonObject }, dto.id).isNotEmpty()
        }
        if (unlinkedAttMessages > 0) {
            issues += "无法关联的附件：$unlinkedAttMessages 条无 ID 消息上的附件引用无法挂接"
        }
        val unknownRoles = messageDtos.map { it.role.trim() }
            .filter { r -> val u = r.uppercase(Locale.ROOT); u != "USER" && u != "ASSISTANT" && u != "SYSTEM" }
            .distinct()
        if (unknownRoles.isNotEmpty()) {
            val shown = unknownRoles.take(5).joinToString("、") { if (it.isBlank()) "(空角色)" else it }
            issues += "未识别角色：$shown（将作为归档系统消息保留原文与 SOURCE_ROLE 片段，不发送给模型）"
        }
        val knownFragmentTypes = setOf("REQUEST", "RESPONSE", "THINK", "FILE", "SOURCE_ROLE", "IMPORT_REPAIR_NOTE")
        val unknownFragmentTypes = messageDtos.flatMap { m ->
            m.fragments.orEmpty().mapNotNull { f -> (f as? JsonObject)?.text("type") }
        }.distinct().filter { it !in knownFragmentTypes }
        if (unknownFragmentTypes.isNotEmpty()) {
            issues += "未识别片段类型：${unknownFragmentTypes.take(5).joinToString("、")}（原始片段保留于 fragmentsJson）"
        }
        return SessionStructureAnalysis(
            issues = issues,
            hasDuplicateMessageIds = dupIds.isNotEmpty(),
            duplicateMessageIds = dupIds.toSet(),
            cutParentMessageIds = cutParents,
        )
    }

    private data class SessionStats(
        val messageCount: Int,
        val leafCount: Int,
        val attachmentCount: Int,
        val imageCount: Int,
        val distinctFiles: Int,
        val oversizedAttachment: Boolean,
    )

    private fun sessionStats(zip: ZipFile, dto: ExportConversationDto): SessionStats {
        val messageDtos = dto.messages.orEmpty()
        val messageIds = messageDtos.mapNotNull { it.id }
        val idSet = messageIds.toSet()
        val parentIds = messageDtos.mapNotNull { it.parentId }.toHashSet()
        val leafCount = idSet.count { it !in parentIds }
        val fileKeys = HashSet<String>()
        val imageKeys = HashSet<String>()
        var attachmentCount = 0
        var oversizedAttachment = false
        messageDtos.forEach { messageDto ->
            val sourceMessageId = messageDto.id ?: return@forEach
            val fragmentObjects = messageDto.fragments.orEmpty().mapNotNull { it as? JsonObject }
            extractAttachmentRefs(fragmentObjects, dto.id).forEach { ref ->
                attachmentCount++
                val key = attachmentKey(ref, sourceMessageId, attachmentCount)
                fileKeys += key
                if (ref.isImage) {
                    imageKeys += key
                }
                val exportPath = ref.exportPath
                if (exportPath != null) {
                    val entry = zip.getEntry(exportPath)
                    if (entry != null && !entry.isDirectory &&
                        entry.size > limits.maxAttachmentBytes
                    ) {
                        oversizedAttachment = true
                    }
                }
            }
        }
        return SessionStats(
            messageCount = messageIds.size,
            leafCount = leafCount,
            attachmentCount = attachmentCount,
            imageCount = imageKeys.size,
            distinctFiles = fileKeys.size,
            oversizedAttachment = oversizedAttachment,
        )
    }

    private fun attachmentKey(ref: AttachmentRef, sourceMessageId: Long, ordinal: Int): String =
        ref.exportPath?.let { "path:$it" }
            ?: ref.fileId.takeIf { it.isNotBlank() }?.let { "file:$it" }
            ?: "anon:$sourceMessageId:${ref.fallbackId}:$ordinal"

    // ---------------------------------------------------------------------------------------------
    // Import: legacy full import
    // ---------------------------------------------------------------------------------------------

    private suspend fun importAllSessions(zip: ZipFile): ImportSummary {
        val bundle = readExport(zip)
        val defaultModel = settingsStore.defaultModel.first()
        val now = System.currentTimeMillis()
        val budget = AttachmentWriteBudget(limits.maxTotalAttachmentBytes)
        var conversations = 0
        var messages = 0
        var attachments = 0
        var skipped = 0
        val imported = mutableListOf<ImportedConversation>()

        for (entry in bundle.sessionEntries) {
            // Parse errors deliberately propagate here to preserve the original importFromUri
            // behaviour (the call fails instead of silently dropping a session).
            val dto = decodeSession(zip, entry)
            if (dto.id.isBlank()) {
                skipped++
                continue
            }
            if (hasExistingConversation(dto.id)) {
                skipped++
                continue
            }
            val messageDtos = dto.messages.orEmpty()
            if (messageDtos.isEmpty()) {
                skipped++
                continue
            }
            if (messageDtos.none { it.id != null }) {
                skipped++
                continue
            }
            if (analyzeSessionStructure(dto).hasDuplicateMessageIds) {
                throw DeepSeekExportException("会话 ${dto.id} 存在重复消息 ID，拒绝静默覆盖导入")
            }

            val outcome = importOne(
                zip = zip,
                dto = dto,
                indexEntry = bundle.indexByConversation[dto.id],
                targetConversationId = dto.id,
                sourceConversationId = dto.id,
                copy = false,
                defaultModel = defaultModel,
                now = now,
                budget = budget,
            )
            conversations++
            messages += outcome.messageCount
            attachments += outcome.attachmentCount
            imported += ImportedConversation(
                conversationId = outcome.conversationId,
                sourceId = dto.id,
                title = outcome.title,
                copied = false,
                messageCount = outcome.messageCount,
            )
        }

        return ImportSummary(
            conversations = conversations,
            messages = messages,
            attachments = attachments,
            skipped = skipped,
            imported = imported,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Import: selected sessions with duplicate policy
    // ---------------------------------------------------------------------------------------------

    private data class SessionCandidate(
        val dto: ExportConversationDto,
        val indexEntry: IndexEntryDto?,
        val title: String,
        val updatedAt: Long,
        val structure: SessionStructureAnalysis,
    )

    private suspend fun importSelectedSessions(
        zip: ZipFile,
        selectedSourceIds: Set<String>,
        duplicatePolicy: ImportDuplicatePolicy,
        sessionActions: Map<String, ImportSessionAction>,
        onProgress: (ImportProgress) -> Unit,
    ): ImportSummary {
        val bundle = readExport(zip)
        val defaultModel = settingsStore.defaultModel.first()
        val now = System.currentTimeMillis()
        val budget = AttachmentWriteBudget(limits.maxTotalAttachmentBytes)
        val selected = selectedSourceIds.filter { it.isNotBlank() }.toSet()

        val failures = mutableListOf<ImportFailure>()
        val candidates = mutableListOf<SessionCandidate>()
        for (entry in bundle.sessionEntries) {
            val dto = try {
                decodeSession(zip, entry)
            } catch (failure: DeepSeekExportException) {
                val fallbackId = sessionIdFromEntry(entry)
                if (fallbackId in selected) {
                    failures += ImportFailure(
                        sourceId = fallbackId,
                        title = "无法读取的会话",
                        message = failure.message ?: "无法解析会话文件",
                    )
                }
                continue
            }
            if (dto.id !in selected) continue
            val indexEntry = bundle.indexByConversation[dto.id]
            val (_, updatedAt) = resolveTimestamps(dto, indexEntry, now)
            candidates += SessionCandidate(
                dto = dto,
                indexEntry = indexEntry,
                title = resolveTitle(dto, indexEntry),
                updatedAt = updatedAt,
                structure = analyzeSessionStructure(dto),
            )
        }
        candidates.sortWith(
            compareByDescending<SessionCandidate> { it.updatedAt }.thenBy { it.dto.id },
        )

        val total = candidates.size
        var conversations = 0
        var messages = 0
        var attachments = 0
        var skipped = 0
        var copied = 0
        var repairedConversations = 0
        var repairedAttachments = 0
        val imported = mutableListOf<ImportedConversation>()
        val processedSourceIds = HashSet<String>()

        onProgress(ImportProgress(current = 0, total = total, sessionTitle = ""))
        candidates.forEachIndexed { index, candidate ->
            val dto = candidate.dto
            onProgress(
                ImportProgress(current = index, total = total, sessionTitle = candidate.title),
            )
            val explicitAction = sessionActions[dto.id]
            val firstOccurrence = processedSourceIds.add(dto.id)
            when {
                !firstOccurrence -> {
                    failures += ImportFailure(
                        sourceId = dto.id,
                        title = candidate.title,
                        message = "导出包内存在重复的会话 id，已跳过",
                    )
                }

                candidate.structure.hasDuplicateMessageIds -> {
                    failures += ImportFailure(
                        sourceId = dto.id,
                        title = candidate.title,
                        message = "会话内存在重复的消息 ID（${candidate.structure.duplicateMessageIds.size} 个），已拒绝导入以避免静默覆盖",
                    )
                }

                explicitAction == ImportSessionAction.SKIP -> {
                    skipped++
                }

                explicitAction == ImportSessionAction.IMPORT_COPY -> {
                    try {
                        val targetConversationId = generateCopyId(dto.id)
                        val outcome = importOne(
                            zip = zip,
                            dto = dto,
                            indexEntry = candidate.indexEntry,
                            targetConversationId = targetConversationId,
                            sourceConversationId = dto.id,
                            copy = true,
                            defaultModel = defaultModel,
                            now = now,
                            budget = budget,
                        )
                        conversations++
                        messages += outcome.messageCount
                        attachments += outcome.attachmentCount
                        copied++
                        imported += ImportedConversation(
                            conversationId = outcome.conversationId,
                            sourceId = dto.id,
                            title = outcome.title,
                            copied = true,
                            messageCount = outcome.messageCount,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failures += ImportFailure(
                            sourceId = dto.id,
                            title = candidate.title,
                            message = "导入失败：${failure.describe()}",
                        )
                    }
                }

                explicitAction == ImportSessionAction.REPAIR_TO_ROOT -> {
                    try {
                        val existingTargets = findExistingTargets(dto.id)
                        val targetConversationId = if (existingTargets.isEmpty()) dto.id else generateCopyId(dto.id)
                        val isCopy = existingTargets.isNotEmpty()
                        val outcome = importOne(
                            zip = zip,
                            dto = dto,
                            indexEntry = candidate.indexEntry,
                            targetConversationId = targetConversationId,
                            sourceConversationId = dto.id,
                            copy = isCopy,
                            defaultModel = defaultModel,
                            now = now,
                            budget = budget,
                            repairTree = true,
                        )
                        conversations++
                        messages += outcome.messageCount
                        attachments += outcome.attachmentCount
                        if (isCopy) copied++
                        imported += ImportedConversation(
                            conversationId = outcome.conversationId,
                            sourceId = dto.id,
                            title = outcome.title,
                            copied = isCopy,
                            messageCount = outcome.messageCount,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failures += ImportFailure(
                            sourceId = dto.id,
                            title = candidate.title,
                            message = "导入失败：${failure.describe()}",
                        )
                    }
                }

                dto.id.isBlank() || dto.messages.orEmpty().none { it.id != null } -> {
                    skipped++
                }

                else -> {
                    val existingTargets = findExistingTargets(dto.id)
                    when {
                        existingTargets.isEmpty() -> {
                            try {
                                val outcome = importOne(
                                    zip = zip,
                                    dto = dto,
                                    indexEntry = candidate.indexEntry,
                                    targetConversationId = dto.id,
                                    sourceConversationId = dto.id,
                                    copy = false,
                                    defaultModel = defaultModel,
                                    now = now,
                                    budget = budget,
                                )
                                conversations++
                                messages += outcome.messageCount
                                attachments += outcome.attachmentCount
                                imported += ImportedConversation(
                                    conversationId = outcome.conversationId,
                                    sourceId = dto.id,
                                    title = outcome.title,
                                    copied = false,
                                    messageCount = outcome.messageCount,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                failures += ImportFailure(
                                    sourceId = dto.id,
                                    title = candidate.title,
                                    message = "导入失败：${failure.describe()}",
                                )
                            }
                        }

                        duplicatePolicy == ImportDuplicatePolicy.SKIP -> {
                            skipped++
                        }

                        duplicatePolicy == ImportDuplicatePolicy.REPAIR -> {
                            val outcome = repairExistingConversations(
                                zip = zip,
                                dto = dto,
                                targets = existingTargets,
                                budget = budget,
                            )
                            repairedConversations += outcome.conversationsChecked
                            repairedAttachments += outcome.attachmentsRepaired
                            failures += outcome.failures
                        }

                        else -> {
                            try {
                                val targetConversationId = generateCopyId(dto.id)
                                val outcome = importOne(
                                    zip = zip,
                                    dto = dto,
                                    indexEntry = candidate.indexEntry,
                                    targetConversationId = targetConversationId,
                                    sourceConversationId = dto.id,
                                    copy = true,
                                    defaultModel = defaultModel,
                                    now = now,
                                    budget = budget,
                                )
                                conversations++
                                messages += outcome.messageCount
                                attachments += outcome.attachmentCount
                                copied++
                                imported += ImportedConversation(
                                    conversationId = outcome.conversationId,
                                    sourceId = dto.id,
                                    title = outcome.title,
                                    copied = true,
                                    messageCount = outcome.messageCount,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                failures += ImportFailure(
                                    sourceId = dto.id,
                                    title = candidate.title,
                                    message = "导入失败：${failure.describe()}",
                                )
                            }
                        }
                    }
                }
            }
            onProgress(
                ImportProgress(current = index + 1, total = total, sessionTitle = candidate.title),
            )
        }
        onProgress(ImportProgress(current = total, total = total, sessionTitle = ""))

        return ImportSummary(
            conversations = conversations,
            messages = messages,
            attachments = attachments,
            skipped = skipped,
            copied = copied,
            failed = failures.size,
            imported = imported,
            failures = failures,
            repairedConversations = repairedConversations,
            repairedAttachments = repairedAttachments,
        )
    }

    /**
     * Existing conversations that make an export session a duplicate: the direct conversation
     * with the export id, plus every conversation copied from it earlier.
     */
    private suspend fun findExistingTargets(sourceId: String): List<ConversationEntity> {
        val targets = LinkedHashMap<String, ConversationEntity>()
        database.conversationDao().get(sourceId)?.let { targets[it.id] = it }
        database.conversationDao().getBySourceConversationId(sourceId).forEach { conversation ->
            targets.putIfAbsent(conversation.id, conversation)
        }
        return targets.values.toList()
    }

    private suspend fun hasExistingConversation(sourceId: String): Boolean =
        findExistingTargets(sourceId).isNotEmpty()

    private suspend fun generateCopyId(sourceId: String): String {
        val base = safeName(sourceId).ifBlank { "imported" }.take(72)
        repeat(8) {
            val candidate = "$base-copy-${UUID.randomUUID().toString().take(8)}"
            if (database.conversationDao().get(candidate) == null) {
                return candidate
            }
        }
        return "$base-copy-${UUID.randomUUID()}"
    }

    // ---------------------------------------------------------------------------------------------
    // Import: REPAIR (only fill missing attachments)
    // ---------------------------------------------------------------------------------------------

    private data class RepairOutcome(
        val conversationsChecked: Int,
        val attachmentsRepaired: Int,
        val failures: List<ImportFailure>,
    )

    private data class RepairTargetResult(
        val repaired: Int,
        val failure: ImportFailure? = null,
    )

    private suspend fun repairExistingConversations(
        zip: ZipFile,
        dto: ExportConversationDto,
        targets: List<ConversationEntity>,
        budget: AttachmentWriteBudget,
    ): RepairOutcome {
        val failures = mutableListOf<ImportFailure>()
        var repairedAttachments = 0
        targets.forEach { target ->
            val result = repairTarget(zip, dto, target, budget)
            repairedAttachments += result.repaired
            result.failure?.let { failures += it }
        }
        return RepairOutcome(
            conversationsChecked = targets.size,
            attachmentsRepaired = repairedAttachments,
            failures = failures,
        )
    }

    /**
     * Fills missing attachments of one existing conversation. Only attachment rows are inserted
     * or updated; messages, the conversation row and any attachment whose local file still exists
     * are left untouched. File copies and database writes commit together; when anything fails,
     * files newly created for this target are removed and its transaction rolls back.
     */
    private suspend fun repairTarget(
        zip: ZipFile,
        dto: ExportConversationDto,
        target: ConversationEntity,
        budget: AttachmentWriteBudget,
    ): RepairTargetResult {
        val fileStore = AttachmentFileStore(
            zip = zip,
            conversationId = target.id,
            budget = budget,
            reuseExistingFiles = true,
        )
        var repairedInTransaction = 0
        var unresolved = 0
        try {
            database.withTransaction {
                val existingAttachments = database.attachmentDao().getByConversation(target.id)
                val knownById = HashMap<String, AttachmentEntity>()
                val knownByMessageFile = HashMap<Pair<String, String>, AttachmentEntity>()
                existingAttachments.forEach { attachment ->
                    knownById[attachment.id] = attachment
                    knownByMessageFile.putIfAbsent(attachment.messageId to attachment.fileId, attachment)
                }

                val messagesBySourceId = HashMap<Long, MessageEntity?>()
                for (messageDto in dto.messages.orEmpty()) {
                    val sourceMessageId = messageDto.id ?: continue
                    val existingMessage = if (messagesBySourceId.containsKey(sourceMessageId)) {
                        messagesBySourceId[sourceMessageId]
                    } else {
                        findExistingMessage(target.id, sourceMessageId).also {
                            messagesBySourceId[sourceMessageId] = it
                        }
                    }
                    val refs = extractAttachmentRefs(
                        messageDto.fragments.orEmpty().mapNotNull { it as? JsonObject },
                        dto.id,
                    )
                    refLoop@ for (ref in refs) {
                        if (existingMessage == null) {
                            unresolved++
                            continue@refLoop
                        }
                        val fileId = ref.fileId.ifBlank { ref.fallbackId }
                        val expectedId = "${existingMessage.id}:$fileId"
                        val existing = knownById[expectedId]
                            ?: knownByMessageFile[existingMessage.id to fileId]
                        if (existing != null) {
                            val localPath = existing.localPath
                            if (localPath != null && File(localPath).isFile) {
                                continue@refLoop
                            }
                        }
                        val copied = fileStore.resolve(
                            fileId = fileId,
                            fileName = ref.fileName,
                            exportPath = ref.exportPath,
                        )
                        if (copied == null) {
                            unresolved++
                            continue@refLoop
                        }
                        val copiedSize = copied.length().takeIf { it > 0 }
                        if (existing != null) {
                            val updated = existing.copy(
                                localPath = copied.absolutePath,
                                sizeBytes = copiedSize ?: existing.sizeBytes,
                            )
                            database.attachmentDao().update(updated)
                            knownById[updated.id] = updated
                            knownByMessageFile[updated.messageId to updated.fileId] = updated
                            repairedInTransaction++
                        } else {
                            val inserted = AttachmentEntity(
                                id = expectedId,
                                conversationId = target.id,
                                messageId = existingMessage.id,
                                fileId = fileId,
                                fileName = ref.fileName,
                                mimeType = ref.mimeType,
                                sizeBytes = copiedSize ?: ref.declaredSize,
                                localPath = copied.absolutePath,
                                exportPath = ref.exportPath,
                                isImage = ref.isImage,
                                width = ref.width,
                                height = ref.height,
                                createdAt = existingMessage.createdAt,
                            )
                            database.attachmentDao().insert(inserted)
                            knownById[inserted.id] = inserted
                            knownByMessageFile.putIfAbsent(
                                inserted.messageId to inserted.fileId,
                                inserted,
                            )
                            repairedInTransaction++
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            fileStore.cleanupOnFailure()
            throw cancelled
        } catch (failure: Exception) {
            fileStore.cleanupOnFailure()
            return RepairTargetResult(
                repaired = 0,
                failure = ImportFailure(
                    sourceId = dto.id,
                    title = target.title,
                    message = "补齐附件失败：${failure.describe()}",
                ),
            )
        }

        val failure = if (unresolved > 0) {
            ImportFailure(
                sourceId = dto.id,
                title = target.title,
                message = "有 $unresolved 处附件无法补齐：现有对话缺少对应消息，或导出包缺少可用文件",
            )
        } else {
            null
        }
        return RepairTargetResult(repaired = repairedInTransaction, failure = failure)
    }

    /**
     * Finds the existing message for an exported message id. Current imports populate
     * [MessageEntity.sourceMessageId]; the id convention is kept as a fallback for rows imported
     * before that column existed.
     */
    private suspend fun findExistingMessage(
        conversationId: String,
        sourceMessageId: Long,
    ): MessageEntity? =
        database.messageDao().getBySourceMessageId(conversationId, sourceMessageId.toString())
            ?: database.messageDao().get("$conversationId:$sourceMessageId")

    // ---------------------------------------------------------------------------------------------
    // Import: new conversation (direct or copy)
    // ---------------------------------------------------------------------------------------------

    private data class ImportedOne(
        val conversationId: String,
        val title: String,
        val messageCount: Int,
        val attachmentCount: Int,
    )

    private suspend fun importOne(
        zip: ZipFile,
        dto: ExportConversationDto,
        indexEntry: IndexEntryDto?,
        targetConversationId: String,
        sourceConversationId: String,
        copy: Boolean,
        defaultModel: String,
        now: Long,
        budget: AttachmentWriteBudget,
        repairTree: Boolean = false,
    ): ImportedOne {
        val fileStore = AttachmentFileStore(
            zip = zip,
            conversationId = targetConversationId,
            budget = budget,
            reuseExistingFiles = false,
        )
        try {
            val messageDtos = dto.messages.orEmpty()
            val structure = analyzeSessionStructure(dto)
            val targetIdBySource = messageDtos.asSequence()
                .mapNotNull { message -> message.id?.let { it to targetMessageId(targetConversationId, it) } }
                .toMap()
            val baseTitle = resolveTitle(dto, indexEntry)
            val title = if (copy) "$baseTitle（副本）" else baseTitle
            val (insertedAt, updatedAt) = resolveTimestamps(dto, indexEntry, now)
            val fallbackMessageTime = updatedAt
            val leafSourceId = resolveCurrentLeafSourceId(dto)
            val currentLeafId = leafSourceId?.let { targetIdBySource[it] }

            val importedMessages = mutableListOf<MessageEntity>()
            val importedAttachments = mutableListOf<AttachmentEntity>()
            val usedAttachmentIds = HashSet<String>()

            messageDtos.forEachIndexed { messageIndex, messageDto ->
                val oldId = messageDto.id ?: return@forEachIndexed
                if (oldId in structure.duplicateMessageIds) {
                    throw IllegalArgumentException("会话内存在重复的消息 ID $oldId，拒绝静默覆盖")
                }
                val newMessageId = targetIdBySource.getValue(oldId)
                val normRole = messageDto.role.trim().uppercase(Locale.ROOT)
                val unknownRole = normRole != "USER" && normRole != "ASSISTANT" && normRole != "SYSTEM"
                val role = when {
                    normRole == "USER" -> MessageRoles.USER
                    normRole == "SYSTEM" || unknownRole -> MessageRoles.SYSTEM
                    else -> MessageRoles.ASSISTANT
                }
                val fragments = messageDto.fragments.orEmpty()
                val fragmentObjects = fragments.mapNotNull { it as? JsonObject }
                val requestText = fragmentContent(fragmentObjects, "REQUEST")
                val responseText = fragmentContent(fragmentObjects, "RESPONSE")
                val thinkText = fragmentContent(fragmentObjects, "THINK")
                val content = when {
                    normRole == "USER" -> requestText.ifBlank { responseText }
                    normRole == "ASSISTANT" -> responseText.ifBlank { requestText }
                    else -> messageDto.content.orEmpty().ifBlank { responseText.ifBlank { requestText } }
                }.ifBlank { messageDto.content.orEmpty() }
                val messageTime = parseTimestamp(messageDto.insertedAt)
                    ?: (fallbackMessageTime + messageIndex)
                val extraFragments = ArrayList<JsonElement>()
                if (unknownRole) {
                    extraFragments += buildJsonObject {
                        put("type", JsonPrimitive("SOURCE_ROLE"))
                        put("content", JsonPrimitive(messageDto.role))
                    }
                }
                val origParent = messageDto.parentId
                val mappedParent = origParent?.let { targetIdBySource[it] }
                // Never persist self-loops or cycles even when not in full repairTree mode (missing parents already map to null).
                val finalParent: String? = if (oldId in structure.cutParentMessageIds) {
                    if (repairTree) {
                        extraFragments += buildJsonObject {
                            put("type", JsonPrimitive("IMPORT_REPAIR_NOTE"))
                            put("content", JsonPrimitive("原父节点 ${origParent ?: "未知"} 缺失、自引用或处于父链环中，已修复为根节点"))
                        }
                    }
                    null
                } else {
                    mappedParent?.takeIf { it != newMessageId }
                }

                importedMessages += MessageEntity(
                    id = newMessageId,
                    conversationId = targetConversationId,
                    parentId = finalParent,
                    role = role,
                    content = content,
                    reasoningContent = thinkText.takeIf { it.isNotBlank() },
                    fragmentsJson = JsonArray(fragments + extraFragments).toString(),
                    source = if (unknownRole) MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE else "IMPORT",
                    status = "COMPLETED",
                    provider = "deepseek",
                    createdAt = messageTime,
                    sourceMessageId = oldId.toString(),
                )

                extractAttachmentRefs(fragmentObjects, dto.id).forEach { ref ->
                    val fileId = ref.fileId.ifBlank { ref.fallbackId }
                    var attachmentId = "$newMessageId:$fileId"
                    var attempt = 1
                    while (!usedAttachmentIds.add(attachmentId)) {
                        attachmentId = "$newMessageId:$fileId#${attempt++}"
                    }
                    val localFile = fileStore.resolve(
                        fileId = fileId,
                        fileName = ref.fileName,
                        exportPath = ref.exportPath,
                    )
                    importedAttachments += AttachmentEntity(
                        id = attachmentId,
                        conversationId = targetConversationId,
                        messageId = newMessageId,
                        fileId = fileId,
                        fileName = ref.fileName,
                        mimeType = ref.mimeType,
                        sizeBytes = localFile?.length()?.takeIf { it > 0 } ?: ref.declaredSize,
                        localPath = localFile?.absolutePath,
                        exportPath = ref.exportPath,
                        isImage = ref.isImage,
                        width = ref.width,
                        height = ref.height,
                        createdAt = messageTime,
                    )
                }
            }

            database.withTransaction {
                database.conversationDao().insert(
                    ConversationEntity(
                        id = targetConversationId,
                        title = title,
                        currentLeafId = currentLeafId,
                        modelId = defaultModel,
                        createdAt = insertedAt,
                        updatedAt = updatedAt,
                        workspaceId = WorkspaceEntity.DEFAULT_ID,
                        // Only copies record an origin id; direct imports keep their export id as
                        // the conversation id, matching pre-v3 rows where the column is null.
                        sourceConversationId = sourceConversationId.takeIf { copy },
                    ),
                )
                database.messageDao().insertAll(importedMessages)
                if (importedAttachments.isNotEmpty()) {
                    database.attachmentDao().insertAll(importedAttachments)
                }
            }

            return ImportedOne(
                conversationId = targetConversationId,
                title = title,
                messageCount = importedMessages.size,
                attachmentCount = importedAttachments.size,
            )
        } catch (cancelled: CancellationException) {
            fileStore.cleanupOnFailure()
            throw cancelled
        } catch (failure: Exception) {
            fileStore.cleanupOnFailure()
            throw failure
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Message fragments, safe paths and attachments
    // ---------------------------------------------------------------------------------------------

    private data class AttachmentRef(
        val fileId: String,
        val fileName: String,
        val exportPath: String?,
        val mimeType: String?,
        val isImage: Boolean,
        val declaredSize: Long,
        val width: Int?,
        val height: Int?,
        val fallbackId: String,
    )

    private fun extractAttachmentRefs(
        fragments: List<JsonObject>,
        sourceConversationId: String,
    ): List<AttachmentRef> {
        val refs = mutableListOf<AttachmentRef>()
        var fallbackCounter = 0
        fragments
            .filter { it.text("type") == "FILE" }
            .forEach { fragment ->
                val files = fragment["files"] as? JsonArray ?: return@forEach
                files.forEach { element ->
                    val file = element as? JsonObject ?: return@forEach
                    val fileId = file.text("id").orEmpty()
                    val fileName = file.text("file_name")?.takeIf { it.isNotBlank() } ?: "附件"
                    val exportPath = safeExportPath(file.text("export_path"), sourceConversationId)
                    val mimeType = mimeTypeFor(fileName)
                    val isImage = file.booleanValue("is_image")
                        ?: mimeType?.startsWith("image/")
                        ?: false
                    refs += AttachmentRef(
                        fileId = fileId,
                        fileName = fileName,
                        exportPath = exportPath,
                        mimeType = mimeType,
                        isImage = isImage,
                        declaredSize = file.longValue("file_size") ?: 0L,
                        width = file.longValue("width")?.toInt(),
                        height = file.longValue("height")?.toInt(),
                        fallbackId = fallbackCounter.toString(),
                    )
                    fallbackCounter++
                }
            }
        return refs
    }

    /**
     * Accepts only relative attachment entries inside the exporting conversation's own files
     * directory. Rejects traversal segments, absolute/URI/drive forms, backslashes and control
     * characters. Returns the normalized entry path or null when the reference is unsafe.
     */
    private fun safeExportPath(raw: String?, sourceConversationId: String): String? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw.removePrefix("/")
        if (normalized.isEmpty()) return null
        if (normalized.contains('\\') || normalized.any { it.isISOControl() }) return null
        if (normalized.contains(':')) return null
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val prefix = "chat_sessions/${sourceConversationId}_files/"
        if (!normalized.startsWith(prefix)) return null
        return normalized
    }

    private class AttachmentWriteBudget(private val maxBytes: Long) {
        private var usedBytes = 0L

        fun reserve(bytes: Long) {
            if (bytes <= 0L) return
            if (bytes > maxBytes - usedBytes) {
                throw DeepSeekExportException(
                    "本次导入的附件总大小超过上限（${formatBytes(maxBytes)}）",
                )
            }
            usedBytes += bytes
        }

        fun release(bytes: Long) {
            if (bytes <= 0L) return
            usedBytes = (usedBytes - bytes).coerceAtLeast(0L)
        }
    }

    /**
     * Copies attachment files for one target conversation. The same exported file referenced by
     * several messages is copied once; references that share a target path reuse that copy.
     *
     * Every newly created file and every directory this store created is remembered so that
     * [cleanupOnFailure] can remove exactly the files written for a failed unit without touching
     * pre-existing files.
     */
    private inner class AttachmentFileStore(
        private val zip: ZipFile,
        private val conversationId: String,
        private val budget: AttachmentWriteBudget,
        private val reuseExistingFiles: Boolean,
    ) {
        private val cache = HashMap<String, File?>()
        private val createdFiles = mutableListOf<File>()
        private val createdDirectories = mutableListOf<File>()
        private val pendingTempFiles = mutableListOf<File>()
        private var reservedBytes = 0L

        fun resolve(fileId: String, fileName: String, exportPath: String?): File? {
            val safePath = exportPath?.takeIf { it.isNotBlank() } ?: return null
            val entry = zip.getEntry(safePath) ?: return null
            if (entry.isDirectory) return null
            if (entry.size > limits.maxAttachmentBytes) {
                throw DeepSeekExportException(
                    "附件 ${entry.safeLabel()} 超过单文件大小上限" +
                        "（${formatBytes(limits.maxAttachmentBytes)}）",
                )
            }

            val importsRoot = File(appContext.filesDir, "imports")
            val baseConversation = safeName(conversationId)
                .ifBlank { "conversation" }
                .let { name -> if (name == "." || name == "..") "conversation" else name }
            val safeConversation = if (baseConversation == conversationId && baseConversation.toByteArray(Charsets.UTF_8).size <= 180) {
                baseConversation
            } else {
                utf8Prefix(baseConversation, 160) + "-" + shortHashHex(conversationId)
            }
            val directory = File(importsRoot, safeConversation)
            val entryIdentity = safePath + Char(0).toString() + entry.crc.toString() + Char(0).toString() + entry.size.toString()
            val ext = fileName.substringAfterLast('.', "").takeIf { it.matches(Regex("^[A-Za-z0-9]{1,10}$")) } ?: ""
            val targetName = "a" + shortHashHex(entryIdentity, 32) + (if (ext.isBlank()) "" else ".$ext")
            val target = File(directory, targetName)
            val canonicalRoot = importsRoot.canonicalFile
            val canonicalDirectory = directory.canonicalFile
            val canonicalTarget = target.canonicalFile
            if (!canonicalDirectory.path.startsWith(canonicalRoot.path + File.separator)) {
                return null
            }
            if (!canonicalTarget.path.startsWith(canonicalDirectory.path + File.separator)) {
                return null
            }
            if (cache.containsKey(canonicalTarget.path)) {
                return cache[canonicalTarget.path]
            }
            if (reuseExistingFiles && canonicalTarget.isFile && (entry.size < 0L || canonicalTarget.length() == entry.size)) {
                cache[canonicalTarget.path] = canonicalTarget
                return canonicalTarget
            }
            if (!importsRoot.exists()) {
                if (!importsRoot.mkdirs()) return null
                createdDirectories += importsRoot
            }
            if (!directory.exists()) {
                if (!directory.mkdirs()) return null
                createdDirectories += directory
            }
            val existedBefore = canonicalTarget.exists()
            val tmpCopy = File(canonicalDirectory, ".imp-copy-${UUID.randomUUID()}.tmp")
            pendingTempFiles += tmpCopy
            val copiedBytes = zip.getInputStream(entry).use { input ->
                tmpCopy.outputStream().use { output ->
                    copyWithLimit(
                        input,
                        output,
                        limits.maxAttachmentBytes,
                        "附件 ${entry.safeLabel()}",
                    )
                }
            }
            budget.reserve(copiedBytes)
            reservedBytes += copiedBytes
            if (!existedBefore) createdFiles += canonicalTarget
            try {
                java.nio.file.Files.move(
                    tmpCopy.toPath(), canonicalTarget.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                java.nio.file.Files.move(
                    tmpCopy.toPath(), canonicalTarget.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            pendingTempFiles.remove(tmpCopy)
            runCatching { tmpCopy.delete() }
            cache[canonicalTarget.path] = canonicalTarget
            return canonicalTarget
        }

        fun cleanupOnFailure() {
            pendingTempFiles.forEach { t -> runCatching { t.delete() } }
            pendingTempFiles.clear()
            if (reservedBytes > 0L) {
                budget.release(reservedBytes)
                reservedBytes = 0L
            }
            createdFiles.asReversed().forEach { file ->
                runCatching { if (file.isFile) file.delete() }
            }
            createdFiles.clear()
            createdDirectories.asReversed().forEach { directory ->
                runCatching {
                    val empty = directory.list()?.isEmpty() != false
                    if (directory.isDirectory && empty) {
                        directory.delete()
                    }
                }
            }
            createdDirectories.clear()
            cache.clear()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Field mapping helpers
    // ---------------------------------------------------------------------------------------------

    private fun resolveTitle(dto: ExportConversationDto, indexEntry: IndexEntryDto?): String =
        dto.title?.trim().orEmpty().ifBlank {
            indexEntry?.title?.trim().orEmpty().ifBlank { "导入的对话" }
        }

    private fun resolveTimestamps(
        dto: ExportConversationDto,
        indexEntry: IndexEntryDto?,
        now: Long,
    ): Pair<Long, Long> {
        val insertedAt = parseTimestamp(dto.insertedAt)
            ?: parseTimestamp(indexEntry?.insertedAt)
            ?: now
        val updatedAt = parseTimestamp(dto.updatedAt)
            ?: parseTimestamp(indexEntry?.updatedAt)
            ?: insertedAt
        return insertedAt to updatedAt
    }

    /**
     * Mirrors the original leaf selection: the declared current message wins when it exists,
     * otherwise the last message that is not a parent, otherwise the last message.
     */
    private fun resolveCurrentLeafSourceId(dto: ExportConversationDto): Long? {
        val messageDtos = dto.messages.orEmpty()
        val allIds = messageDtos.mapNotNull { it.id }.toSet()
        val parentIds = messageDtos.mapNotNull { it.parentId }.toHashSet()
        return dto.currentMessageId?.takeIf { it in allIds }
            ?: messageDtos.mapNotNull { it.id }.lastOrNull { it !in parentIds }
            ?: messageDtos.mapNotNull { it.id }.lastOrNull()
    }

    private fun fragmentContent(fragments: List<JsonObject>, type: String): String =
        fragments
            .filter { it.text("type") == type }
            .mapNotNull { it.text("content") }
            .joinToString("\n\n")

    private fun targetMessageId(conversationId: String, sourceMessageId: Long): String =
        "$conversationId:$sourceMessageId"

    private fun parseManifest(text: String): ManifestDto =
        runCatching { json.decodeFromString<ManifestDto>(text) }
            .getOrElse { failure ->
                throw DeepSeekExportException(
                    "无法解析 manifest.json：${failure.describe()}",
                )
            }

    private fun readIndex(zip: ZipFile): Map<String, IndexEntryDto> {
        val entry = zip.getEntry("chat_session_index.json") ?: return emptyMap()
        val text = try {
            zip.readTextLimited(entry, limits.maxIndexBytes, "chat_session_index.json")
        } catch (failure: DeepSeekExportException) {
            throw failure
        } catch (failure: Exception) {
            return emptyMap()
        }
        return runCatching {
            json.decodeFromString<List<IndexEntryDto>>(text)
                .associateBy { it.id }
        }.getOrDefault(emptyMap())
    }

    private fun parseTimestamp(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun mimeTypeFor(fileName: String): String? {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "pdf" -> "application/pdf"
            "txt", "md" -> "text/plain"
            "json" -> "application/json"
            else -> null
        }
    }

    private fun shortHashHex(value: String, length: Int = 12): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(length)

    private fun utf8Prefix(text: String, maxBytes: Int): String {
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val s = String(Character.toChars(cp))
            val b = s.toByteArray(Charsets.UTF_8).size
            if (used + b > maxBytes) break
            sb.append(s)
            used += b
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(120)

    private fun Throwable.describe(): String =
        message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    private fun JsonObject.text(name: String): String? =
        this[name]?.let { element ->
            runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
        }

    private fun JsonObject.longValue(name: String): Long? =
        this[name]?.let { element ->
            runCatching { element.jsonPrimitive.longOrNull }.getOrNull()
        }

    private fun JsonObject.booleanValue(name: String): Boolean? =
        this[name]?.let { element ->
            runCatching { element.jsonPrimitive.booleanOrNull }.getOrNull()
        }

    private companion object {
        val SESSION_FILE = Regex("^chat_sessions/[^/]+\\.json$")
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "${bytes / (1024L * 1024 * 1024)} GB"
    bytes >= 1024L * 1024 -> "${bytes / (1024L * 1024)} MB"
    bytes >= 1024L -> "${bytes / 1024L} KB"
    else -> "$bytes B"
}

private fun ZipEntry.safeLabel(): String =
    name.replace(Regex("[\\p{Cntrl}]"), "?").take(120)

@Serializable
private data class ManifestDto(
    @SerialName("export_format_version")
    val exportFormatVersion: Int? = null,
)

@Serializable
private data class IndexEntryDto(
    val id: String = "",
    val title: String? = null,
    @SerialName("inserted_at")
    val insertedAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String? = null,
)

@Serializable
private data class ExportConversationDto(
    val id: String = "",
    val title: String? = null,
    @SerialName("current_message_id")
    val currentMessageId: Long? = null,
    @SerialName("inserted_at")
    val insertedAt: String? = null,
    @SerialName("updated_at")
    val updatedAt: String? = null,
    val messages: List<ExportMessageDto>? = null,
)

@Serializable
private data class ExportMessageDto(
    val id: Long? = null,
    @SerialName("parent_id")
    val parentId: Long? = null,
    val role: String = "",
    val content: String? = null,
    @SerialName("inserted_at")
    val insertedAt: String? = null,
    val fragments: List<JsonElement>? = null,
)
