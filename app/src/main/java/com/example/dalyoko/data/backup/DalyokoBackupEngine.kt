package com.example.dalyoko.data.backup

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class RestoreMode { MERGE_ORIGINAL_IDS, INDEPENDENT_COPY }

enum class BackupStatus { COMPLETE, PARTIAL, INVALID, UNVERIFIED }

data class AttachmentCoverage(
    val totalRecords: Int,
    val includedFiles: Int,
    val missingLocalFiles: Int,
    val remoteOnlyFiles: Int,
    val unreadableFiles: Int,
) {
    val isComplete: Boolean get() = totalRecords == includedFiles &&
        missingLocalFiles == 0 && remoteOnlyFiles == 0 && unreadableFiles == 0
}

data class MissingAttachmentInfo(
    val id: String,
    val fileName: String,
    val category: String,
    val reason: String,
) {
    companion object {
        const val CATEGORY_MISSING_LOCAL = "MISSING_LOCAL"
        const val CATEGORY_UNREADABLE = "UNREADABLE"
        const val CATEGORY_REMOTE_ONLY = "REMOTE_ONLY"
    }
}

fun formatAttachmentCoverageSummary(conversationCount: Int, messageCount: Int, cov: AttachmentCoverage): String {
    val base = "已备份 $conversationCount 个会话、$messageCount 条消息和 ${cov.includedFiles}/${cov.totalRecords} 个附件。"
    val parts = ArrayList<String>()
    if (cov.missingLocalFiles > 0 || cov.unreadableFiles > 0) {
        parts += when {
            cov.unreadableFiles > 0 && cov.missingLocalFiles > 0 -> "${cov.missingLocalFiles} 个附件缺失、${cov.unreadableFiles} 个附件不可读"
            cov.unreadableFiles > 0 -> "${cov.unreadableFiles} 个附件不可读"
            else -> "${cov.missingLocalFiles} 个附件缺失"
        }
    }
    if (cov.remoteOnlyFiles > 0) parts += "${cov.remoteOnlyFiles} 个远程附件未包含本地字节"
    if (parts.isEmpty()) return base + "全部本地附件原始字节均已打包。"
    return base + "另有 " + parts.joinToString("，") + "，备份仅保留其历史记录（部分备份 PARTIAL）。"
}

data class DestinationWriteResult(
    val ok: Boolean,
    val verifiedAtDestination: Boolean,
    val reason: String = "",
    val bytes: Long = 0L,
    val sha256: String = "",
)

data class BackupVerification(
    val ok: Boolean,
    val reason: String = "",
    val conversationCount: Int = 0,
    val messageCount: Int = 0,
    val attachmentCount: Int = 0,
    val checksumVerifiedEntries: Int = 0,
    val coverage: AttachmentCoverage = AttachmentCoverage(0, 0, 0, 0, 0),
    val status: BackupStatus = if (ok) BackupStatus.COMPLETE else BackupStatus.INVALID,
    val missingAttachments: List<MissingAttachmentInfo> = emptyList(),
)

data class RestoreResult(
    val ok: Boolean,
    val reason: String = "",
    val importedConversations: Int = 0,
    val importedMessages: Int = 0,
    val restoredAttachments: Int = 0,
    val mode: RestoreMode = RestoreMode.MERGE_ORIGINAL_IDS,
    val skippedIdenticalCount: Int = 0,
    val conflictCount: Int = 0,
    val repairedAttachments: Int = 0,
    val manualReviewCount: Int = 0,
    val conflictDetails: List<String> = emptyList(),
)

data class ExportResult(
    val ok: Boolean,
    val filePath: String = "",
    val bytes: Long = 0L,
    val conversationCount: Int = 0,
    val error: String = "",
    val coverage: AttachmentCoverage = AttachmentCoverage(0, 0, 0, 0, 0),
    val status: BackupStatus = BackupStatus.COMPLETE,
    val missingAttachments: List<MissingAttachmentInfo> = emptyList(),
    val sha256: String = "",
    val messageCount: Int = 0,
)

/**
 * Portable .dalyoko (standard ZIP) chat-history backup and verified restore engine.
 * Scope: conversations, full branch message trees, attachment metadata + available local bytes, pins, references,
 * and checkpoint metadata (context_checkpoints). Workspace files, ledgers, schedules are out of scope.
 * Credential store is never read; chat bodies and attachments are exported verbatim (user-pasted secrets in content would export).
 */
class DalyokoBackupEngine(
    private val db: AppDatabase,
    private val context: Context,
) {
    companion object {
        const val FORMAT_VERSION = 1
        private const val TABLE_CONV = "conversations"
        private const val TABLE_MSG = "messages"
        private const val TABLE_ATT = "attachments"
        private const val TABLE_PINS = "context_pins"
        private const val TABLE_REFS = "context_references"
        private const val TABLE_CK_META = "context_checkpoints"
        private const val TABLE_TRIAL_GROUPS = "trial_groups"
        private const val TABLE_TRIAL_BRANCHES = "trial_branches"
        private val TABLE_FILES = linkedMapOf(
            TABLE_CONV to "tables/conversations.json",
            TABLE_MSG to "tables/messages.json",
            TABLE_ATT to "tables/attachments.json",
            TABLE_PINS to "tables/context_pins.json",
            TABLE_REFS to "tables/context_references.json",
        )
        // Optional on verify so older V8.3 backups without checkpoint meta remain restorable.
        private val OPTIONAL_TABLE_FILES = linkedMapOf(
            TABLE_CK_META to "tables/context_checkpoints.json",
            TABLE_TRIAL_GROUPS to "tables/trial_groups.json",
            TABLE_TRIAL_BRANCHES to "tables/trial_branches.json",
        )
        private val ALL_EXPORT_TABLES = linkedMapOf<String, String>().apply {
            putAll(TABLE_FILES)
            putAll(OPTIONAL_TABLE_FILES)
        }
        private val BLOB_NAME_REGEX = Regex("^blobs/[0-9a-f]{64}\\.bin$")
        private const val CHUNK = 64 * 1024
        const val CREDENTIAL_NOTICE = "不读取应用凭据库。聊天正文及附件将按原内容导出，请妥善保管备份文件。"
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) md.update(buf, 0, n)
            }
        }
        return hexLower(md.digest())
    }

    private class QuotaOutputStream(out: OutputStream, private val quotaBytes: Long?) : FilterOutputStream(out) {
        private var total = 0L
        override fun write(b: Int) {
            total++
            checkQuota()
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            total += len
            checkQuota()
            out.write(b, off, len)
        }

        private fun checkQuota() {
            val q = quotaBytes ?: return
            if (total > q) throw IOException("模拟存储空间耗尽（已写入字节超过配额 ${q} B），已中止导出并清理临时文件")
        }
    }

    private fun writeJsonEntry(zip: ZipOutputStream, name: String, bytes: ByteArray, checksums: MutableMap<String, Pair<String, Long>>) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
        checksums[name] = sha256Hex(bytes) to bytes.size.toLong()
    }

    private fun streamFileIntoZip(zip: ZipOutputStream, file: File, entryName: String, expectedSize: Long, checksums: MutableMap<String, Pair<String, Long>>) {
        zip.putNextEntry(ZipEntry(entryName))
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    zip.write(buf, 0, n)
                    md.update(buf, 0, n)
                    total += n
                }
            }
        }
        zip.closeEntry()
        if (total != expectedSize) throw IOException("附件文件在导出过程中发生变化：${file.name}")
        checksums[entryName] = hexLower(md.digest()) to total
    }

    private fun hexLower(digestBytes: ByteArray): String = digestBytes.joinToString("") { "%02x".format(it) }

    /** Non-suspend: MUST be called inside db.withTransaction on the transaction coroutine context. */
    private fun queryTableRowsJsonLocked(table: String, convIds: List<String>): List<JSONObject> {
        val combined = ArrayList<JSONObject>()
        val sdb = db.openHelper.writableDatabase
        if (table == TABLE_TRIAL_GROUPS || table == TABLE_TRIAL_BRANCHES) {
            val chosenSet = convIds.toHashSet()
            val candidateGroups = LinkedHashMap<String, JSONObject>()
            for (cid in convIds) {
                sdb.query("SELECT * FROM trial_groups WHERE sourceConversationId = ? ORDER BY createdAt ASC, rowid ASC", arrayOf(cid)).use { c ->
                    while (c.moveToNext()) {
                        val row = cursorRowToJsonObject(c)
                        candidateGroups[row.getString("id")] = row
                    }
                }
            }
            val candidateBranches = ArrayList<JSONObject>()
            for (cid in convIds) {
                sdb.query("SELECT * FROM trial_branches WHERE trialConversationId = ? ORDER BY side ASC, rowid ASC", arrayOf(cid)).use { c ->
                    while (c.moveToNext()) {
                        val row = cursorRowToJsonObject(c)
                        if (row.getString("groupId") in candidateGroups) candidateBranches += row
                    }
                }
            }
            val groupIdsWithBranch = candidateBranches.mapTo(HashSet()) { it.getString("groupId") }
            return if (table == TABLE_TRIAL_GROUPS) {
                candidateGroups.values.filter { it.getString("id") in groupIdsWithBranch }
            } else {
                candidateBranches.filter { it.getString("groupId") in groupIdsWithBranch }
            }
        }
        if (table == TABLE_CONV) {
            for (cid in convIds) {
                sdb.query("SELECT * FROM $table WHERE id = ? ORDER BY createdAt ASC, rowid ASC", arrayOf(cid)).use { c ->
                    while (c.moveToNext()) combined += cursorRowToJsonObject(c)
                }
            }
        } else {
            for (cid in convIds) {
                sdb.query("SELECT * FROM $table WHERE conversationId = ? ORDER BY rowid ASC", arrayOf(cid)).use { c ->
                    while (c.moveToNext()) combined += cursorRowToJsonObject(c)
                }
            }
        }
        return combined
    }

    private fun cursorRowToJsonObject(c: Cursor): JSONObject {
        val obj = JSONObject()
        for (i in 0 until c.getColumnCount()) {
            val key = c.getColumnName(i)
            when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> obj.put(key, JSONObject.NULL)
                Cursor.FIELD_TYPE_INTEGER -> obj.put(key, c.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> obj.put(key, c.getDouble(i))
                Cursor.FIELD_TYPE_BLOB -> obj.put(key, "b64blob:" + Base64.encodeToString(c.getBlob(i), Base64.NO_WRAP))
                else -> obj.put(key, c.getString(i))
            }
        }
        return obj
    }

    private fun jsonObjectsToArrayBytes(rows: List<JSONObject>): ByteArray {
        val arr = JSONArray()
        rows.forEach { arr.put(it) }
        return arr.toString().toByteArray(Charsets.UTF_8)
    }

    private class TableSnapshot(
        val chosenIds: List<String>,
        val tableRows: Map<String, List<JSONObject>>,
        val tableBytes: Map<String, ByteArray>,
    )

    private class BlobTask(val attId: String, val stagedFile: File, val sha: String, val size: Long, val entryName: String)

    suspend fun exportBackup(
        targetFile: File,
        conversationIds: Set<String>? = null,
        simulateQuotaBytes: Long? = null,
        afterSnapshotReadHook: (suspend () -> Unit)? = null,
    ): ExportResult = withContext(Dispatchers.IO) {
        val parent = targetFile.absoluteFile.parentFile ?: throw IOException("备份目标路径无父目录")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建备份输出目录：$parent")
        val tmpFile = File(parent, targetFile.name + ".partial-${UUID.randomUUID()}.tmp")
        val stageDir = File(parent, ".stage-attachments-${UUID.randomUUID()}").apply { mkdirs() }
        val checksums = LinkedHashMap<String, Pair<String, Long>>()
        var exportedOk = false
        try {
            // Bug 59: read all tables inside ONE consistent Room read/write transaction at a single point in time.
            val snapshot = db.withTransaction {
                val allIds = db.openHelper.writableDatabase.query(
                    "SELECT id FROM conversations ORDER BY createdAt ASC, rowid ASC", emptyArray<Any?>(),
                ).use { c ->
                    val list = ArrayList<String>()
                    while (c.moveToNext()) list += c.getString(0)
                    list
                }
                val chosen = if (conversationIds == null) allIds else allIds.filter { it in conversationIds }
                val rowsMap = LinkedHashMap<String, List<JSONObject>>()
                for ((table, _) in ALL_EXPORT_TABLES) {
                    rowsMap[table] = queryTableRowsJsonLocked(table, chosen)
                }
                val bytesMap = LinkedHashMap<String, ByteArray>()
                for ((table, entryName) in ALL_EXPORT_TABLES) {
                    bytesMap[entryName] = jsonObjectsToArrayBytes(rowsMap[table].orEmpty())
                }
                TableSnapshot(chosen, rowsMap, bytesMap)
            }

            // Fault-injection / concurrency test hook: runs AFTER DB snapshot transaction has committed.
            afterSnapshotReadHook?.invoke()

            // Bug 56 + 59: stage stable copies of local attachment files outside transaction and verify version stability.
            val blobTasks = ArrayList<BlobTask>()
            val attBlobMap = JSONObject()
            val missingList = ArrayList<MissingAttachmentInfo>()
            var includedFiles = 0
            var missingLocalFiles = 0
            var remoteOnlyFiles = 0
            var unreadableFiles = 0
            val attRows = snapshot.tableRows[TABLE_ATT].orEmpty()
            for (row in attRows) {
                val attId = row.getString("id")
                val fileName = row.optString("fileName", "attachment.bin").ifBlank { "attachment.bin" }
                val lp = if (row.isNull("localPath")) null else row.optString("localPath", null)
                val rfid = if (row.isNull("remoteFileId")) null else row.optString("remoteFileId", null)
                if (lp.isNullOrBlank()) {
                    attBlobMap.put(attId, JSONObject.NULL)
                    if (!rfid.isNullOrBlank()) {
                        remoteOnlyFiles++
                        missingList += MissingAttachmentInfo(attId, fileName, MissingAttachmentInfo.CATEGORY_REMOTE_ONLY, "仅有远程文件标识，无本地字节可打包")
                    } else {
                        missingLocalFiles++
                        missingList += MissingAttachmentInfo(attId, fileName, MissingAttachmentInfo.CATEGORY_MISSING_LOCAL, "附件记录无本地路径，本地文件缺失")
                    }
                    continue
                }
                val f = File(lp)
                when {
                    !f.exists() -> {
                        attBlobMap.put(attId, JSONObject.NULL)
                        missingLocalFiles++
                        missingList += MissingAttachmentInfo(attId, fileName, MissingAttachmentInfo.CATEGORY_MISSING_LOCAL, "本地附件文件不存在")
                    }
                    !f.isFile || Files.isSymbolicLink(f.toPath()) -> {
                        attBlobMap.put(attId, JSONObject.NULL)
                        unreadableFiles++
                        missingList += MissingAttachmentInfo(attId, fileName, MissingAttachmentInfo.CATEGORY_UNREADABLE, "本地路径不是普通文件（目录或符号链接）")
                    }
                    else -> {
                        val staged = File(stageDir, "$attId.part")
                        val copied = runCatching {
                            val lenBefore = f.length()
                            val md = MessageDigest.getInstance("SHA-256")
                            var total = 0L
                            f.inputStream().buffered().use { input ->
                                staged.outputStream().buffered().use { output ->
                                    val buf = ByteArray(CHUNK)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        if (n > 0) {
                                            output.write(buf, 0, n)
                                            md.update(buf, 0, n)
                                            total += n
                                        }
                                    }
                                }
                            }
                            val lenAfter = f.length()
                            if (total != lenBefore || lenAfter != lenBefore) {
                                throw IOException("附件在复制期间被并发修改（前后长度 $lenBefore/$lenAfter，复制 $total）")
                            }
                            Triple(staged, hexLower(md.digest()), total)
                        }.getOrNull()
                        if (copied != null) {
                            includedFiles++
                            val sha = copied.second
                            val entryName = "blobs/$sha.bin"
                            blobTasks += BlobTask(attId, copied.first, sha, copied.third, entryName)
                            attBlobMap.put(attId, entryName)
                        } else {
                            runCatching { staged.delete() }
                            attBlobMap.put(attId, JSONObject.NULL)
                            unreadableFiles++
                            missingList += MissingAttachmentInfo(attId, fileName, MissingAttachmentInfo.CATEGORY_UNREADABLE, "附件不可读或导出期间被修改，未打包其字节")
                        }
                    }
                }
            }

            val coverage = AttachmentCoverage(attRows.size, includedFiles, missingLocalFiles, remoteOnlyFiles, unreadableFiles)
            val status = if (coverage.isComplete) BackupStatus.COMPLETE else BackupStatus.PARTIAL
            val msgCount = snapshot.tableRows[TABLE_MSG]?.size ?: 0

            val missingJson = JSONArray()
            for (m in missingList) {
                missingJson.put(JSONObject().put("id", m.id).put("fileName", m.fileName).put("category", m.category).put("reason", m.reason))
            }
            val covJson = JSONObject()
                .put("totalRecords", coverage.totalRecords)
                .put("includedFiles", coverage.includedFiles)
                .put("missingLocalFiles", coverage.missingLocalFiles)
                .put("remoteOnlyFiles", coverage.remoteOnlyFiles)
                .put("unreadableFiles", coverage.unreadableFiles)

            val manifest = JSONObject()
                .put("formatVersion", FORMAT_VERSION)
                .put("createdAt", System.currentTimeMillis())
                .put("backupScope", "CHAT_HISTORY")
                .put("excludesCredentials", true)
                .put("credentialNotice", CREDENTIAL_NOTICE)
                .put("includesAttachments", true)
                .put("attachmentStatus", status.name)
                .put("attachmentCoverage", covJson)
                .put("missingAttachments", missingJson)
                .put("counts", JSONObject()
                    .put("conversations", snapshot.chosenIds.size)
                    .put("messages", msgCount)
                    .put("attachments", attRows.size)
                    .put("contextPins", snapshot.tableRows[TABLE_PINS]?.size ?: 0)
                    .put("contextRefs", snapshot.tableRows[TABLE_REFS]?.size ?: 0)
                    .put("contextCheckpoints", snapshot.tableRows[TABLE_CK_META]?.size ?: 0)
                    .put("trialGroups", snapshot.tableRows[TABLE_TRIAL_GROUPS]?.size ?: 0)
                    .put("trialBranches", snapshot.tableRows[TABLE_TRIAL_BRANCHES]?.size ?: 0))
                .put("attachmentBlobs", attBlobMap)
            val manifestBytes = manifest.toString().toByteArray(Charsets.UTF_8)

            val fos = FileOutputStream(tmpFile)
            val zip = ZipOutputStream(QuotaOutputStream(fos, simulateQuotaBytes).buffered())
            try {
                writeJsonEntry(zip, "manifest.json", manifestBytes, checksums)
                for ((name, bytes) in snapshot.tableBytes) writeJsonEntry(zip, name, bytes, checksums)
                val writtenBlobs = HashSet<String>()
                for (bt in blobTasks) {
                    if (!writtenBlobs.add(bt.sha)) continue
                    if (checksums.containsKey(bt.entryName)) continue
                    streamFileIntoZip(zip, bt.stagedFile, bt.entryName, bt.size, checksums)
                }
                val checksJson = JSONObject()
                for ((k, v) in checksums) checksJson.put(k, JSONObject().put("sha256", v.first).put("sizeBytes", v.second))
                val checksBytes = checksJson.toString().toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry("checksums.json"))
                zip.write(checksBytes)
                zip.closeEntry()
                zip.finish()
            } finally {
                runCatching { zip.close() }
            }

            // Self-verify temporary file (checksums + structural relations + coverage cross-check) before replacing target.
            val tmpSha = sha256File(tmpFile)
            val tmpLen = tmpFile.length()
            val selfCheck = verifyBackup(tmpFile)
            if (!selfCheck.ok) throw IOException("备份自校验未通过：${selfCheck.reason}")
            if (selfCheck.coverage != coverage || selfCheck.status != status) {
                throw IOException("备份自校验附件覆盖结论与导出记录不一致，已中止替换")
            }

            try {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // Read back final local destination after move to verify bytes match temporary file.
            val finalSha = sha256File(targetFile)
            val finalLen = targetFile.length()
            if (finalSha != tmpSha || finalLen != tmpLen) {
                throw IOException("目标备份文件落盘后回读校验不一致，已中止")
            }
            exportedOk = true
            ExportResult(
                ok = true, filePath = targetFile.absolutePath, bytes = finalLen, conversationCount = snapshot.chosenIds.size,
                coverage = coverage, status = status, missingAttachments = missingList, sha256 = finalSha, messageCount = msgCount,
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            throw IOException("聊天记录备份导出失败（原数据库与旧备份均未改动）：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
            runCatching { stageDir.deleteRecursively() }
        }
    }

    private class VerifiedBundle(
        val manifest: JSONObject,
        val tables: Map<String, ByteArray>,
        val blobNames: Set<String>,
        val checksumCount: Int,
        val convCount: Int,
        val msgCount: Int,
        val attCount: Int,
    )

    private fun invalid(reason: String): Pair<BackupVerification, VerifiedBundle?> =
        BackupVerification(false, reason = reason, status = BackupStatus.INVALID) to null

    private fun runSinglePassVerify(backupFile: File, collectSmall: Boolean): Pair<BackupVerification, VerifiedBundle?> {
        return try {
            require(backupFile.isFile) { "备份文件不存在" }
            val computed = HashMap<String, Pair<String, Long>>()
            val smallEntries = HashMap<String, ByteArray>()
            ZipInputStream(backupFile.inputStream().buffered()).use { zin ->
                var entry = zin.nextEntry
                val seen = HashSet<String>()
                while (entry != null) {
                    val name = entry.name
                    require(seen.add(name)) { "ZIP 内存在重复条目：$name" }
                    if (name.startsWith("blobs/")) {
                        val md = MessageDigest.getInstance("SHA-256")
                        var total = 0L
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                md.update(buf, 0, n)
                                total += n
                            }
                        }
                        computed[name] = hexLower(md.digest()) to total
                    } else {
                        val baos = ByteArrayOutputStream()
                        val buf = ByteArray(CHUNK)
                        var total = 0L
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                total += n
                                require(total <= 128L * 1024 * 1024) { "JSON 条目过大：$name" }
                                baos.write(buf, 0, n)
                            }
                        }
                        val bytes = baos.toByteArray()
                        computed[name] = sha256Hex(bytes) to bytes.size.toLong()
                        if (collectSmall || name == "checksums.json" || name == "manifest.json" || name.startsWith("tables/")) {
                            smallEntries[name] = bytes
                        }
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }

            val checksBytes = smallEntries["checksums.json"] ?: return invalid("缺少 checksums.json")
            val checksObj = JSONObject(String(checksBytes, Charsets.UTF_8))
            val expected = HashMap<String, Pair<String, Long>>()
            val keys = checksObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = checksObj.getJSONObject(k)
                expected[k] = o.getString("sha256") to o.getLong("sizeBytes")
            }
            if (expected.keys != (computed.keys - "checksums.json")) {
                val missing = expected.keys - computed.keys
                return invalid("ZIP 条目集合与校验清单不一致（缺失：${missing.take(3).joinToString(",")}）")
            }
            for ((k, exp) in expected) {
                val got = computed[k]!!
                if (got.first != exp.first || got.second != exp.second) {
                    return invalid("条目 $k SHA-256 或长度校验失败（备份字节已损坏或被篡改）")
                }
            }
            val manifestBytes = smallEntries["manifest.json"] ?: return invalid("缺少 manifest.json")
            val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
            if (manifest.optInt("formatVersion", -1) != FORMAT_VERSION) {
                return invalid("不支持的备份格式版本")
            }
            for (req in TABLE_FILES.values) {
                if (!smallEntries.containsKey(req)) return invalid("缺少数据表条目：$req")
            }
            val convArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_CONV]]!!, Charsets.UTF_8))
            val msgArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_MSG]]!!, Charsets.UTF_8))
            val attArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_ATT]]!!, Charsets.UTF_8))

            val attBlobs = manifest.optJSONObject("attachmentBlobs")
            val attIdsInTable = HashSet<String>()
            val attConvMap = HashMap<String, String>(attArr.length() * 2)
            for (i in 0 until attArr.length()) {
                val attObj = attArr.getJSONObject(i)
                val aid = attObj.getString("id")
                if (!attIdsInTable.add(aid)) return invalid("附件 ID 重复，拒绝恢复：$aid")
                attConvMap[aid] = attObj.optString("conversationId", "")
            }
            val blobNameByAttId = HashMap<String, String?>(attArr.length() * 2)
            for (i in 0 until attArr.length()) {
                val attId = attArr.getJSONObject(i).getString("id")
                val blobName = attBlobs?.let { if (it.isNull(attId)) null else it.optString(attId, null) }
                blobNameByAttId[attId] = blobName
                if (blobName != null) {
                    if (!blobName.matches(BLOB_NAME_REGEX) || !computed.containsKey(blobName)) {
                        return invalid("附件 $attId 引用的 blob 缺失或名称非法：$blobName")
                    }
                    val expectedHex = blobName.removePrefix("blobs/").removeSuffix(".bin")
                    if (computed[blobName]?.first != expectedHex) {
                        return invalid("附件 blob 内容与文件名哈希不一致：$attId")
                    }
                }
            }
            val blobMapKeys = HashSet<String>()
            if (attBlobs != null) {
                val bit = attBlobs.keys()
                while (bit.hasNext()) blobMapKeys.add(bit.next())
            }
            for (k in blobMapKeys) {
                if (k !in attIdsInTable) return invalid("attachmentBlobs 映射引用了不存在的附件记录")
            }

            // Conversation IDs, message parent same-conversation integrity and acyclic graph.
            val convIds = HashSet<String>()
            for (i in 0 until convArr.length()) {
                val cid = convArr.getJSONObject(i).getString("id")
                if (!convIds.add(cid)) return invalid("会话 ID 重复，拒绝恢复：$cid")
            }
            val msgConv = HashMap<String, String>(msgArr.length() * 2)
            val parentOf = HashMap<String, String?>(msgArr.length() * 2)
            for (i in 0 until msgArr.length()) {
                val o = msgArr.getJSONObject(i)
                val id = o.getString("id")
                val cid = o.getString("conversationId")
                if (msgConv.containsKey(id)) return invalid("消息 ID 重复，拒绝恢复：$id")
                if (cid !in convIds) return invalid("消息 $id 的所属会话 $cid 不在备份会话表内")
                msgConv[id] = cid
                parentOf[id] = if (o.isNull("parentId")) null else o.getString("parentId")
            }
            for (i in 0 until convArr.length()) {
                val c = convArr.getJSONObject(i)
                val cid = c.getString("id")
                if (!c.isNull("currentLeafId")) {
                    val leaf = c.getString("currentLeafId")
                    if (msgConv[leaf] != cid) return invalid("会话 $cid 的 currentLeafId 悬空或跨会话：$leaf")
                }
            }
            for ((id, pid) in parentOf) {
                if (pid != null) {
                    val pc = msgConv[pid]
                    if (pc == null || pc != msgConv[id]) {
                        return invalid("备份内消息 $id 的父节点缺失或跨会话，拒绝恢复")
                    }
                }
            }
            val done = HashSet<String>()
            for (start in parentOf.keys) {
                if (done.contains(start)) continue
                val localSeen = HashSet<String>()
                var cur: String? = start
                while (cur != null && !done.contains(cur)) {
                    if (!localSeen.add(cur)) {
                        return invalid("备份内消息父链存在环路，拒绝恢复")
                    }
                    cur = parentOf[cur]
                }
                done.addAll(localSeen)
            }

            // Attachment referential integrity: owning message & conversation must exist and agree (no orphan attachments).
            for (i in 0 until attArr.length()) {
                val a = attArr.getJSONObject(i)
                val aid = a.getString("id")
                val acid = a.optString("conversationId", "")
                if (acid !in convIds) return invalid("孤立附件 $aid 的所属会话不存在：$acid")
                val amid = if (a.isNull("messageId")) null else a.optString("messageId", null)
                if (amid.isNullOrBlank() || msgConv[amid] != acid) {
                    return invalid("孤立附件 $aid 的所属消息缺失或跨会话（messageId=$amid），拒绝错误关联")
                }
            }

            // Pins, references and optional checkpoint metadata consistency.
            val pinsArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_PINS]]!!, Charsets.UTF_8))
            for (i in 0 until pinsArr.length()) {
                val p = pinsArr.getJSONObject(i)
                val pcid = p.optString("conversationId", "")
                if (pcid !in convIds) return invalid("固定事实所属会话不存在：$pcid")
                if (!p.isNull("sourceMessageId") && msgConv[p.getString("sourceMessageId")] == null) {
                    return invalid("固定事实引用的来源消息不在备份内")
                }
                if (!p.isNull("sourceBranchLeafId") && msgConv[p.getString("sourceBranchLeafId")] == null) {
                    return invalid("固定事实的分支叶节点不在备份内")
                }
            }
            val refsArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_REFS]]!!, Charsets.UTF_8))
            for (i in 0 until refsArr.length()) {
                val r = refsArr.getJSONObject(i)
                val rcid = r.optString("conversationId", "")
                if (rcid !in convIds) return invalid("上下文引用所属会话不存在：$rcid")
                if (!r.isNull("branchLeafId") && msgConv[r.getString("branchLeafId")] != rcid) {
                    return invalid("上下文引用的 branchLeafId 无效或跨会话")
                }
                when (r.optString("kind", "")) {
                    "MESSAGE" -> if (!msgConv.containsKey(r.optString("targetId", ""))) {
                        return invalid("上下文引用 MESSAGE targetId 对应的消息不在备份内：${r.optString("targetId", "")}")
                    }
                    "ATTACHMENT" -> if (r.optString("targetId", "") !in attIdsInTable) {
                        return invalid("上下文引用 ATTACHMENT targetId 对应的附件不在备份内：${r.optString("targetId", "")}")
                    }
                }
            }
            val pinIds = HashSet<String>()
            for (i in 0 until pinsArr.length()) {
                val pid = pinsArr.getJSONObject(i).optString("id", "")
                if (pid.isNotBlank() && !pinIds.add(pid)) return invalid("固定事实 ID 重复：$pid")
            }
            val refIds = HashSet<String>()
            for (i in 0 until refsArr.length()) {
                val rid = refsArr.getJSONObject(i).optString("id", "")
                if (rid.isNotBlank() && !refIds.add(rid)) return invalid("上下文引用 ID 重复：$rid")
            }

            val ckEntry = OPTIONAL_TABLE_FILES[TABLE_CK_META]!!
            var ckCountActual = 0
            if (smallEntries.containsKey(ckEntry)) {
                val ckArr = JSONArray(String(smallEntries[ckEntry]!!, Charsets.UTF_8))
                ckCountActual = ckArr.length()
                val ckIds = HashSet<String>()
                for (i in 0 until ckArr.length()) {
                    val k = ckArr.getJSONObject(i)
                    val ckid = k.optString("id", "")
                    if (ckid.isNotBlank() && !ckIds.add(ckid)) return invalid("检查点元数据 ID 重复：$ckid")
                    val kcid = k.optString("conversationId", "")
                    if (kcid !in convIds) return invalid("检查点元数据所属会话不存在：$kcid")
                    val rootId = k.optString("rootMessageId", "")
                    if (msgConv[rootId] != kcid) return invalid("检查点元数据的 rootMessageId 不在备份同会话消息内或跨会话：$rootId")
                    if (!k.isNull("sourceLeafId")) {
                        val leaf = k.optString("sourceLeafId", "")
                        if (leaf.isNotBlank() && msgConv[leaf] != kcid) return invalid("检查点 sourceLeafId 缺失或跨会话：$leaf")
                    }
                    if (!k.isNull("selectedAttachmentIdsJson")) {
                        val rawSel = k.optString("selectedAttachmentIdsJson", "")
                        if (rawSel.isNotBlank() && rawSel != "null") {
                            val selArr = JSONArray(rawSel)
                            for (j in 0 until selArr.length()) {
                                val aid = selArr.getString(j)
                                if (aid !in attIdsInTable) return invalid("检查点 selectedAttachmentIds 引用的附件不在备份内：$aid")
                                if (attConvMap[aid] != kcid) return invalid("检查点 selectedAttachmentIds 引用的附件跨会话：$aid")
                            }
                        }
                    }
                    if (!k.isNull("summaryItemsJson")) {
                        val rawSum = k.optString("summaryItemsJson", "")
                        if (rawSum.isNotBlank() && rawSum != "null") {
                            val sumArr = JSONArray(rawSum)
                            for (j in 0 until sumArr.length()) {
                                val item = sumArr.optJSONObject(j) ?: return invalid("检查点 summaryItemsJson 第 $j 项不是 JSON 对象")
                                if (item.has("sourceMessageIds") && !item.isNull("sourceMessageIds")) {
                                    val idsArr = item.optJSONArray("sourceMessageIds") ?: return invalid("检查点 summaryItemsJson.sourceMessageIds 不是数组")
                                    for (m in 0 until idsArr.length()) {
                                        val mid = idsArr.getString(m)
                                        if (msgConv[mid] != kcid) return invalid("检查点摘要来源 sourceMessageIds 缺失或跨会话：$mid")
                                    }
                                }
                                if (item.has("sourceBranchLeafId") && !item.isNull("sourceBranchLeafId")) {
                                    val sLeaf = item.optString("sourceBranchLeafId", "")
                                    if (sLeaf.isNotBlank() && msgConv[sLeaf] != kcid) return invalid("检查点摘要 sourceBranchLeafId 缺失或跨会话：$sLeaf")
                                }
                            }
                        }
                    }
                }
            }

            // Optional trial lineage tables (A02): unique IDs and internal consistency.
            val tgEntry = OPTIONAL_TABLE_FILES[TABLE_TRIAL_GROUPS]!!
            val tbEntry = OPTIONAL_TABLE_FILES[TABLE_TRIAL_BRANCHES]!!
            var tgCountActual = 0
            var tbCountActual = 0
            if (smallEntries.containsKey(tgEntry) || smallEntries.containsKey(tbEntry)) {
                val tgIds = HashSet<String>()
                val tgArr = smallEntries[tgEntry]?.let { JSONArray(String(it, Charsets.UTF_8)) } ?: JSONArray()
                tgCountActual = tgArr.length()
                for (i in 0 until tgArr.length()) {
                    val g = tgArr.getJSONObject(i)
                    val gid = g.getString("id")
                    if (!tgIds.add(gid)) return invalid("试做组 ID 重复：$gid")
                    val srcCid = g.optString("sourceConversationId", "")
                    if (srcCid !in convIds) return invalid("试做组来源会话不在备份会话表内：$srcCid")
                    val bNode = g.optString("baseNodeId", "")
                    if (bNode.isNotBlank() && msgConv[bNode] == null) return invalid("试做组基准消息不在备份消息内：$bNode")
                }
                val tbArr = smallEntries[tbEntry]?.let { JSONArray(String(it, Charsets.UTF_8)) } ?: JSONArray()
                tbCountActual = tbArr.length()
                val tbIds = HashSet<String>()
                for (i in 0 until tbArr.length()) {
                    val b = tbArr.getJSONObject(i)
                    val bid = b.getString("id")
                    if (!tbIds.add(bid)) return invalid("试做分支 ID 重复：$bid")
                    if (b.optString("groupId", "") !in tgIds) return invalid("试做分支所属试做组不在备份内：${b.optString("groupId", "")}")
                    val tCid = b.optString("trialConversationId", "")
                    if (tCid !in convIds) return invalid("试做分支会话不在备份会话表内：$tCid")
                }
            }

            // G03 manifest table row counts must match actual table row counts.
            val countsObj = manifest.optJSONObject("counts")
            if (countsObj != null) {
                if (countsObj.has("conversations") && countsObj.optInt("conversations", Int.MIN_VALUE) != convArr.length()) {
                    return invalid("manifest 清单会话数量与实际表行数不一致")
                }
                if (countsObj.has("messages") && countsObj.optInt("messages", Int.MIN_VALUE) != msgArr.length()) {
                    return invalid("manifest 清单消息数量与实际表行数不一致")
                }
                if (countsObj.has("attachments") && countsObj.optInt("attachments", Int.MIN_VALUE) != attArr.length()) {
                    return invalid("manifest 清单附件数量与实际表行数不一致")
                }
                if (countsObj.has("contextPins") && countsObj.optInt("contextPins", Int.MIN_VALUE) != pinsArr.length()) {
                    return invalid("manifest 清单固定事实数量与实际表行数不一致")
                }
                if (countsObj.has("contextRefs") && countsObj.optInt("contextRefs", Int.MIN_VALUE) != refsArr.length()) {
                    return invalid("manifest 清单上下文引用数量与实际表行数不一致")
                }
                if (smallEntries.containsKey(ckEntry) && countsObj.has("contextCheckpoints") && countsObj.optInt("contextCheckpoints", Int.MIN_VALUE) != ckCountActual) {
                    return invalid("manifest 清单检查点数量与实际表行数不一致")
                }
                if (smallEntries.containsKey(tgEntry) && countsObj.has("trialGroups") && countsObj.optInt("trialGroups", Int.MIN_VALUE) != tgCountActual) {
                    return invalid("manifest 清单试做组数量与实际表行数不一致")
                }
                if (smallEntries.containsKey(tbEntry) && countsObj.has("trialBranches") && countsObj.optInt("trialBranches", Int.MIN_VALUE) != tbCountActual) {
                    return invalid("manifest 清单试做分支数量与实际表行数不一致")
                }
            }

            // Compute attachment coverage from actual table rows + blob mapping (never trust status label alone).
            val manifestMissingById = HashMap<String, MissingAttachmentInfo>()
            val mArr = manifest.optJSONArray("missingAttachments")
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    val o = mArr.getJSONObject(i)
                    val mi = MissingAttachmentInfo(
                        o.optString("id", ""), o.optString("fileName", ""), o.optString("category", ""), o.optString("reason", ""),
                    )
                    manifestMissingById[mi.id] = mi
                }
            }
            var includedFiles = 0
            var missingLocalFiles = 0
            var remoteOnlyFiles = 0
            var unreadableFiles = 0
            val computedMissingList = ArrayList<MissingAttachmentInfo>()
            for (i in 0 until attArr.length()) {
                val a = attArr.getJSONObject(i)
                val aid = a.getString("id")
                val fileName = a.optString("fileName", "attachment.bin")
                val blobName = blobNameByAttId[aid]
                if (blobName != null) {
                    includedFiles++
                } else {
                    val known = manifestMissingById[aid]
                    val lpBlank = a.isNull("localPath") || a.optString("localPath", "").isBlank()
                    val rfidPresent = !a.isNull("remoteFileId") && a.optString("remoteFileId", "").isNotBlank()
                    val info = when {
                        known != null -> known
                        lpBlank && rfidPresent -> MissingAttachmentInfo(aid, fileName, MissingAttachmentInfo.CATEGORY_REMOTE_ONLY, "仅有远程文件标识，无本地字节")
                        lpBlank -> MissingAttachmentInfo(aid, fileName, MissingAttachmentInfo.CATEGORY_MISSING_LOCAL, "无本地字节")
                        else -> MissingAttachmentInfo(aid, fileName, MissingAttachmentInfo.CATEGORY_MISSING_LOCAL, "附件本地字节未打包进备份")
                    }
                    computedMissingList += info
                    when (info.category) {
                        MissingAttachmentInfo.CATEGORY_UNREADABLE -> unreadableFiles++
                        MissingAttachmentInfo.CATEGORY_REMOTE_ONLY -> remoteOnlyFiles++
                        else -> missingLocalFiles++
                    }
                }
            }
            val coverage = AttachmentCoverage(attArr.length(), includedFiles, missingLocalFiles, remoteOnlyFiles, unreadableFiles)
            val manifestStatus = manifest.optString("attachmentStatus", "")
            if (manifestStatus == "COMPLETE" && !coverage.isComplete) {
                return invalid("备份清单声称 COMPLETE 完整，但实际存在未打包附件（${coverage.includedFiles}/${coverage.totalRecords}）")
            }
            val covObj = manifest.optJSONObject("attachmentCoverage")
            if (covObj != null && (covObj.optInt("includedFiles", -1) != coverage.includedFiles || covObj.optInt("totalRecords", -1) != coverage.totalRecords)) {
                return invalid("manifest 附件覆盖计数与实际附件映射不一致")
            }
            val status = if (coverage.isComplete) BackupStatus.COMPLETE else BackupStatus.PARTIAL

            val vb = VerifiedBundle(manifest, smallEntries.filterKeys { it.startsWith("tables/") }, computed.keys.filter { it.startsWith("blobs/") }.toSet(), expected.size, convArr.length(), msgArr.length(), attArr.length())
            BackupVerification(
                ok = true,
                reason = if (status == BackupStatus.COMPLETE) "SHA-256 全条目、附件覆盖与关系结构校验通过" else "SHA-256 与关系结构校验通过（部分附件未包含本地字节：${coverage.includedFiles}/${coverage.totalRecords}）",
                conversationCount = vb.convCount, messageCount = vb.msgCount, attachmentCount = vb.attCount,
                checksumVerifiedEntries = vb.checksumCount, coverage = coverage, status = status, missingAttachments = computedMissingList,
            ) to vb
        } catch (e: Exception) {
            BackupVerification(false, reason = e.message ?: e.javaClass.simpleName, status = BackupStatus.INVALID) to null
        }
    }

    suspend fun verifyBackup(backupFile: File): BackupVerification = withContext(Dispatchers.IO) {
        runSinglePassVerify(backupFile, collectSmall = true).first
    }

    suspend fun writeAndVerifyToDestination(
        verifiedTmpFile: File,
        openOutput: () -> OutputStream?,
        openInput: () -> InputStream?,
    ): DestinationWriteResult = withContext(Dispatchers.IO) {
        val expectedSha = sha256File(verifiedTmpFile)
        val expectedSize = verifiedTmpFile.length()
        try {
            val out = openOutput() ?: return@withContext DestinationWriteResult(false, false, "无法打开所选保存位置", expectedSize, expectedSha)
            out.use { sink ->
                verifiedTmpFile.inputStream().buffered().use { input -> input.copyTo(sink, CHUNK) }
                sink.flush()
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext DestinationWriteResult(false, false, "写入目标保存位置失败（未完成）：${e.message ?: e.javaClass.simpleName}", expectedSize, expectedSha)
        }

        val readBack: Pair<Long, String> = try {
            val input = try { openInput() } catch (ce: kotlinx.coroutines.CancellationException) { throw ce } catch (_: Exception) { null }
            if (input == null) {
                return@withContext DestinationWriteResult(
                    true, false,
                    "已完成导出，临时备份校验通过，目标存储位置尚未完成回读验证（存储提供方不支持回读）。",
                    expectedSize, expectedSha,
                )
            }
            input.buffered().use { stream ->
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(CHUNK)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        md.update(buf, 0, n)
                        total += n
                    }
                }
                total to hexLower(md.digest())
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext DestinationWriteResult(
                true, false,
                "已完成导出，临时备份校验通过，目标存储位置尚未完成回读验证（回读异常：${e.javaClass.simpleName}）。",
                expectedSize, expectedSha,
            )
        }

        if (readBack.first != expectedSize || readBack.second != expectedSha) {
            return@withContext DestinationWriteResult(
                false, false,
                "最终保存位置回读校验失败：大小或 SHA-256 不一致（预期 ${expectedSize} B，实际回读 ${readBack.first} B），目标文件可能被截断或未同步完成。请另选位置重试。",
                expectedSize, expectedSha,
            )
        }
        DestinationWriteResult(true, true, "最终保存位置已回读校验（大小与 SHA-256 一致）", readBack.first, readBack.second)
    }

    suspend fun restoreBackup(
        backupFile: File,
        mode: RestoreMode = RestoreMode.MERGE_ORIGINAL_IDS,
    ): RestoreResult = restoreBackupIntoTarget(backupFile, db, mode)

    suspend fun restoreBackupIntoTarget(
        backupFile: File,
        targetDb: AppDatabase,
        mode: RestoreMode = RestoreMode.MERGE_ORIGINAL_IDS,
    ): RestoreResult = withContext(Dispatchers.IO) {
        val (v, bundleRaw) = runSinglePassVerify(backupFile, collectSmall = true)
        if (!v.ok || bundleRaw == null) {
            return@withContext RestoreResult(ok = false, reason = "备份完整性校验未通过，未写入任何数据：${v.reason}", mode = mode)
        }
        val bundle = bundleRaw

        fun parseTable(table: String): List<JSONObject> {
            val bytes = bundle.tables[TABLE_FILES[table]] ?: return emptyList()
            val arr = JSONArray(String(bytes, Charsets.UTF_8))
            val list = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) list += arr.getJSONObject(i)
            return list
        }

        val convs = parseTable(TABLE_CONV)
        val msgs = parseTable(TABLE_MSG)
        val atts = parseTable(TABLE_ATT)
        val pins = parseTable(TABLE_PINS)
        val refs = parseTable(TABLE_REFS)
        fun parseOptionalTable(table: String): List<JSONObject> {
            val bytes = bundle.tables[OPTIONAL_TABLE_FILES[table]] ?: return emptyList()
            val arr = JSONArray(String(bytes, Charsets.UTF_8))
            val list = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) list += arr.getJSONObject(i)
            return list
        }

        val ckMetas = parseOptionalTable(TABLE_CK_META)
        val trialGroups = parseOptionalTable(TABLE_TRIAL_GROUPS)
        val trialBranches = parseOptionalTable(TABLE_TRIAL_BRANCHES)

        val blobStageDir = File(context.cacheDir, "restore-blobs-${UUID.randomUUID()}").apply { mkdirs() }
        val restoredRoot = File(context.filesDir, "restored-attachments").apply { mkdirs() }
        val writtenFiles = ArrayList<File>()

        val blobColsByTable: Map<String, Set<String>> = run {
            val map = HashMap<String, MutableSet<String>>()
            targetDb.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { tcur ->
                while (tcur.moveToNext()) {
                    val tname = tcur.getString(0) ?: continue
                    if (!tname.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*$"))) continue
                    targetDb.openHelper.readableDatabase.query("PRAGMA table_info(\"$tname\")").use { ccur ->
                        while (ccur.moveToNext()) {
                            if (ccur.getString(2).uppercase().contains("BLOB")) map.getOrPut(tname) { HashSet() }.add(ccur.getString(1))
                        }
                    }
                }
            }
            map
        }

        fun jsonToCv(targetTable: String, obj: JSONObject, overrides: Map<String, Any?>): ContentValues {
            val cv = ContentValues()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (obj.isNull(k)) {
                    cv.putNull(k)
                } else {
                    when (val v = obj.get(k)) {
                        is Int -> cv.put(k, v.toLong())
                        is Long -> cv.put(k, v)
                        is Double -> cv.put(k, v)
                        is Boolean -> cv.put(k, v)
                        is String -> if (k in (blobColsByTable[targetTable] ?: emptySet()) && v.startsWith("b64blob:")) cv.put(k, Base64.decode(v.removePrefix("b64blob:"), Base64.NO_WRAP)) else cv.put(k, v)
                        else -> cv.put(k, v.toString())
                    }
                }
            }
            for ((k, v) in overrides) {
                when (v) {
                    null -> cv.putNull(k)
                    is String -> cv.put(k, v)
                    is Long -> cv.put(k, v)
                    is Int -> cv.put(k, v)
                    is Boolean -> cv.put(k, v)
                    else -> cv.put(k, v.toString())
                }
            }
            return cv
        }

        try {
            ZipInputStream(backupFile.inputStream().buffered()).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    val name = e.name
                    if (name in bundle.blobNames && BLOB_NAME_REGEX.matches(name)) {
                        val out = File(blobStageDir, name.removePrefix("blobs/"))
                        out.outputStream().buffered().use { output -> zin.copyTo(output, CHUNK) }
                    }
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }

            val attBlobsObj = bundle.manifest.optJSONObject("attachmentBlobs")
            val convIdMap = HashMap<String, String>()
            val msgIdMap = HashMap<String, String>()
            val attIdMap = HashMap<String, String>()
            for (c in convs) {
                val old = c.getString("id")
                convIdMap[old] = if (mode == RestoreMode.INDEPENDENT_COPY) "imp-c-${UUID.randomUUID().toString().replace("-", "")}" else old
            }
            for (m in msgs) {
                val old = m.getString("id")
                msgIdMap[old] = if (mode == RestoreMode.INDEPENDENT_COPY) "imp-m-${UUID.randomUUID().toString().replace("-", "")}" else old
            }
            for (a in atts) {
                val old = a.getString("id")
                attIdMap[old] = if (mode == RestoreMode.INDEPENDENT_COPY) "imp-a-${UUID.randomUUID().toString().replace("-", "")}" else old
            }
            val tgIdMap = HashMap<String, String>()
            val tbIdMap = HashMap<String, String>()
            for (g in trialGroups) {
                val old = g.getString("id")
                tgIdMap[old] = if (mode == RestoreMode.INDEPENDENT_COPY) "imp-tg-${UUID.randomUUID().toString().replace("-", "")}" else old
            }
            for (b in trialBranches) {
                val old = b.getString("id")
                tbIdMap[old] = if (mode == RestoreMode.INDEPENDENT_COPY) "imp-tb-${UUID.randomUUID().toString().replace("-", "")}" else old
            }

            fun mapMsgRef(id: String): String? = msgIdMap[id] ?: if (mode == RestoreMode.INDEPENDENT_COPY) null else id

            var importedConvs = 0
            var importedMsgs = 0
            var restoredAtts = 0
            var skippedIdenticalCount = 0
            var conflictCount = 0
            var repairedAtts = 0
            var unrestoredAtts = 0
            var manualReviewCount = 0
            val conflictDetails = ArrayList<String>()
            val identicalMsgIds = HashSet<String>()

            targetDb.withTransaction {
                val sdb = targetDb.openHelper.writableDatabase
                sdb.execSQL("PRAGMA defer_foreign_keys = ON")

                // G01 pre-pass: same ID + identical content skips; same ID + different content gets a fresh branch-node ID so both versions survive.
                if (mode == RestoreMode.MERGE_ORIGINAL_IDS) {
                    for (m in msgs) {
                        val oldMid = m.getString("id")
                        val oldCid = m.getString("conversationId")
                        val cidTarget = convIdMap[oldCid] ?: oldCid
                        val rawPid = if (m.isNull("parentId")) null else m.getString("parentId")
                        val expectedPid = if (rawPid == null) null else (msgIdMap[rawPid] ?: rawPid)
                        var existsAny = false
                        var existsSame = false
                        sdb.query(
                            "SELECT conversationId, parentId, role, content, COALESCE(toolCallsJson, ''), COALESCE(toolCallId, '') FROM messages WHERE id = ? LIMIT 1",
                            arrayOf(oldMid),
                        ).use { cur ->
                            if (cur.moveToFirst()) {
                                existsAny = true
                                val exCid = cur.getString(0)
                                val exPid = if (cur.isNull(1)) null else cur.getString(1)
                                val exRole = cur.getString(2)
                                val exContent = cur.getString(3)
                                val exTool = cur.getString(4)
                                val exToolId = cur.getString(5)
                                val expTool = if (m.isNull("toolCallsJson")) "" else m.optString("toolCallsJson", "")
                                val expToolId = if (m.isNull("toolCallId")) "" else m.optString("toolCallId", "")
                                existsSame = exCid == cidTarget && exPid == expectedPid && exRole == m.optString("role", "") &&
                                    exContent == m.optString("content", "") && exTool == expTool && exToolId == expToolId
                            }
                        }
                        if (existsAny) {
                            if (existsSame) {
                                identicalMsgIds += oldMid
                            } else {
                                val freshConflictMid = "imp-conf-m-${UUID.randomUUID().toString().replace("-", "")}"
                                msgIdMap[oldMid] = freshConflictMid
                                conflictCount++
                                if (conflictDetails.size < 50) conflictDetails += "消息 $oldMid 同 ID 内容不同，已另存新分支节点 ${freshConflictMid.take(20)}（双方均保留，可人工选择）"
                            }
                        }
                    }
                }

                for (c in convs) {
                    val oldCid = c.getString("id")
                    val newCid = convIdMap[oldCid]!!
                    val leafNew = if (c.isNull("currentLeafId")) null else (msgIdMap[c.getString("currentLeafId")] ?: c.getString("currentLeafId"))
                    val convOverrides = mutableMapOf<String, Any?>("id" to newCid, "currentLeafId" to leafNew)
                    if (!c.isNull("sourceConversationId")) {
                        val rawSrcCid = c.getString("sourceConversationId")
                        convOverrides["sourceConversationId"] = if (mode == RestoreMode.INDEPENDENT_COPY) convIdMap[rawSrcCid] else (convIdMap[rawSrcCid] ?: rawSrcCid)
                    }
                    val cv = jsonToCv(TABLE_CONV, c, convOverrides)
                    val r = sdb.insert(TABLE_CONV, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r != -1L) importedConvs++ else if (mode == RestoreMode.MERGE_ORIGINAL_IDS) skippedIdenticalCount++
                }
                for (m in msgs) {
                    val midOld = m.getString("id")
                    if (mode == RestoreMode.MERGE_ORIGINAL_IDS && midOld in identicalMsgIds) {
                        skippedIdenticalCount++
                        continue
                    }
                    val oldCid = m.getString("conversationId")
                    val newCid = convIdMap[oldCid]
                    if (newCid == null && mode == RestoreMode.INDEPENDENT_COPY) continue
                    val cidTarget = newCid ?: oldCid
                    val midNew = msgIdMap[midOld]!!
                    val pidNew = if (m.isNull("parentId")) null else (msgIdMap[m.getString("parentId")] ?: m.getString("parentId"))
                    val cv = jsonToCv(TABLE_MSG, 
                        m,
                        mapOf(
                            "id" to midNew,
                            "conversationId" to cidTarget,
                            "parentId" to pidNew,
                            "sourceMessageId" to (if (m.isNull("sourceMessageId")) null else (msgIdMap[m.getString("sourceMessageId")] ?: m.getString("sourceMessageId"))),
                        ),
                    )
                    val r = sdb.insert(TABLE_MSG, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r != -1L) importedMsgs++ else if (mode == RestoreMode.MERGE_ORIGINAL_IDS) skippedIdenticalCount++
                }
                for (a in atts) {
                    val oldAttId = a.getString("id")
                    val oldCid = a.getString("conversationId")
                    val cidTarget = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[oldCid] ?: continue) else oldCid
                    val attIdNew = attIdMap[oldAttId]!!
                    val blobEntry = attBlobsObj?.let { if (it.isNull(oldAttId)) null else it.optString(oldAttId, null) }
                    val blobShaHex = blobEntry?.takeIf { BLOB_NAME_REGEX.matches(it) }?.removePrefix("blobs/")?.removeSuffix(".bin")
                    val stagedBlob = blobShaHex?.let { File(blobStageDir, "$it.bin") }?.takeIf { it.isFile }
                    val rawName = if (a.isNull("fileName")) "attachment.bin" else a.getString("fileName")
                    val safeName = File(rawName).name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(80).ifBlank { "attachment.bin" }

                    fun writeBlobFile(prefixLabel: String): String? {
                        val staged = stagedBlob ?: return null
                        val dest = File(restoredRoot, "${prefixLabel.take(28)}-$safeName")
                        var actualDest = dest
                        var n = 1
                        while (actualDest.exists()) {
                            actualDest = File(restoredRoot, "${prefixLabel.take(28)}-${n}-$safeName")
                            n++
                        }
                        staged.inputStream().use { input -> actualDest.outputStream().use { output -> input.copyTo(output, CHUNK) } }
                        check(sha256File(actualDest) == blobShaHex) { "恢复附件写入后 SHA-256 不一致" }
                        return actualDest.absolutePath
                    }

                    if (mode == RestoreMode.MERGE_ORIGINAL_IDS) {
                        var exists = false
                        var existingLp: String? = null
                        var sizeExpected = 0L
                        sdb.query("SELECT localPath, sizeBytes FROM attachments WHERE id = ? LIMIT 1", arrayOf(attIdNew)).use { c ->
                            exists = c.moveToFirst()
                            if (exists) {
                                if (!c.isNull(0)) existingLp = c.getString(0)
                                if (!c.isNull(1)) sizeExpected = c.getLong(1)
                            }
                        }
                        if (exists) {
                            val needsRepair = runCatching {
                                if (existingLp.isNullOrBlank()) {
                                    true
                                } else {
                                    val f = File(existingLp)
                                    when {
                                        !f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath()) || !f.canRead() -> true
                                        blobShaHex != null -> sha256File(f) != blobShaHex
                                        else -> f.length() != sizeExpected
                                    }
                                }
                            }.getOrDefault(true)
                            if (!needsRepair) continue
                            if (stagedBlob != null) {
                                val repairedPath = writeBlobFile("${attIdNew.take(20)}-repair")
                                if (repairedPath != null) {
                                    val fNew = File(repairedPath)
                                    writtenFiles += fNew
                                    sdb.execSQL("UPDATE attachments SET localPath = ? WHERE id = ?", arrayOf<Any?>(repairedPath, attIdNew))
                                    val backLp = sdb.query("SELECT localPath FROM attachments WHERE id = ? LIMIT 1", arrayOf(attIdNew)).use { c ->
                                        if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                                    }
                                    if (backLp == repairedPath && fNew.isFile && sha256File(fNew) == blobShaHex) {
                                        repairedAtts++
                                    } else {
                                        runCatching { fNew.delete() }
                                        writtenFiles.remove(fNew)
                                    }
                                }
                            } else {
                                // Row exists and file missing, but backup also lacks bytes: keep row, report for manual handling.
                                unrestoredAtts++
                                manualReviewCount++
                            }
                            continue
                        }
                    }
                    var destPath: String? = null
                    if (stagedBlob != null) {
                        destPath = writeBlobFile(attIdNew)
                        destPath?.let { writtenFiles += File(it) }
                    }
                    val midNew = msgIdMap[a.getString("messageId")]
                    // Cross-device restore must never reuse old remoteFileId (different provider account / expired remote file).
                    val cv = jsonToCv(TABLE_ATT, 
                        a,
                        mapOf(
                            "id" to attIdNew,
                            "conversationId" to cidTarget,
                            "messageId" to midNew,
                            "localPath" to destPath,
                            "remoteFileId" to null,
                        ),
                    )
                    val r = sdb.insert(TABLE_ATT, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r == -1L) {
                        destPath?.let { dp -> runCatching { File(dp).delete(); writtenFiles.remove(File(dp)) } }
                    } else {
                        if (destPath != null) restoredAtts++ else unrestoredAtts++
                    }
                }
                for (p in pins) {
                    val cidNew = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[p.getString("conversationId")] ?: continue) else p.getString("conversationId")
                    val overrides = mutableMapOf<String, Any?>("conversationId" to cidNew)
                    if (mode == RestoreMode.INDEPENDENT_COPY) {
                        overrides["id"] = "imp-p-${UUID.randomUUID().toString().replace("-", "")}"
                    }
                    if (!p.isNull("sourceMessageId")) overrides["sourceMessageId"] = mapMsgRef(p.getString("sourceMessageId"))
                    if (!p.isNull("sourceBranchLeafId")) overrides["sourceBranchLeafId"] = mapMsgRef(p.getString("sourceBranchLeafId"))
                    sdb.insert(TABLE_PINS, SQLiteDatabase.CONFLICT_IGNORE, jsonToCv(TABLE_PINS, p, overrides))
                }
                for (r in refs) {
                    val cidNew = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[r.getString("conversationId")] ?: continue) else r.getString("conversationId")
                    val overrides = mutableMapOf<String, Any?>("conversationId" to cidNew)
                    var insertRef = true
                    val oldTarget = r.getString("targetId")
                    if (mode == RestoreMode.INDEPENDENT_COPY) {
                        overrides["id"] = "imp-r-${UUID.randomUUID().toString().replace("-", "")}"
                        val mapped = when (r.getString("kind")) {
                            "MESSAGE" -> mapMsgRef(oldTarget)
                            "ATTACHMENT" -> attIdMap[oldTarget]
                            else -> oldTarget
                        }
                        if (mapped == null) insertRef = false
                        overrides["targetId"] = mapped
                    } else if (r.getString("kind") == "MESSAGE") {
                        overrides["targetId"] = mapMsgRef(oldTarget) ?: oldTarget
                    }
                    if (!r.isNull("branchLeafId")) overrides["branchLeafId"] = mapMsgRef(r.getString("branchLeafId"))
                    if (insertRef) sdb.insert(TABLE_REFS, SQLiteDatabase.CONFLICT_IGNORE, jsonToCv(TABLE_REFS, r, overrides))
                }
                for (ck in ckMetas) {
                    val cidNew = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[ck.getString("conversationId")] ?: continue) else ck.getString("conversationId")
                    val overrides = mutableMapOf<String, Any?>("conversationId" to cidNew)
                    val newRoot = mapMsgRef(ck.getString("rootMessageId"))
                    if (newRoot != null) {
                    overrides["rootMessageId"] = newRoot
                    if (!ck.isNull("sourceLeafId")) overrides["sourceLeafId"] = mapMsgRef(ck.getString("sourceLeafId"))
                    if (mode == RestoreMode.INDEPENDENT_COPY) {
                        overrides["id"] = "imp-ck-${UUID.randomUUID().toString().replace("-", "")}"
                    }
                    if (!ck.isNull("selectedAttachmentIdsJson")) {
                        val rawSel = ck.getString("selectedAttachmentIdsJson")
                        val mappedSel = runCatching {
                            val arr = JSONArray(rawSel)
                            val out = JSONArray()
                            for (i in 0 until arr.length()) {
                                val oldId = arr.getString(i)
                                val mappedAtt = attIdMap[oldId] ?: if (mode == RestoreMode.INDEPENDENT_COPY) null else oldId
                                if (mappedAtt != null) out.put(mappedAtt)
                            }
                            out.toString()
                        }.getOrDefault(rawSel)
                        overrides["selectedAttachmentIdsJson"] = mappedSel
                    }
                    if (!ck.isNull("summaryItemsJson")) {
                        val rawItems = ck.getString("summaryItemsJson")
                        val mappedItems = runCatching {
                            val arr = JSONArray(rawItems)
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                val idsArr = obj.optJSONArray("sourceMessageIds")
                                if (idsArr != null) {
                                    val out = JSONArray()
                                    for (j in 0 until idsArr.length()) {
                                        val oldId = idsArr.getString(j)
                                        val mappedMid = mapMsgRef(oldId)
                                        if (mappedMid != null) out.put(mappedMid)
                                    }
                                    obj.put("sourceMessageIds", out)
                                }
                                if (obj.has("sourceBranchLeafId") && !obj.isNull("sourceBranchLeafId")) {
                                    val oldLeaf = obj.optString("sourceBranchLeafId", "")
                                    if (oldLeaf.isNotBlank()) {
                                        obj.put("sourceBranchLeafId", msgIdMap[oldLeaf] ?: if (mode == RestoreMode.INDEPENDENT_COPY) JSONObject.NULL else oldLeaf)
                                    }
                                }
                            }
                            arr.toString()
                        }.getOrDefault(rawItems)
                        overrides["summaryItemsJson"] = mappedItems
                    }
                    sdb.insert(TABLE_CK_META, SQLiteDatabase.CONFLICT_IGNORE, jsonToCv(TABLE_CK_META, ck, overrides))
                    }
                }

                // A02 trial lineage optional tables: remap conversation, group, branch and node IDs.
                if (trialGroups.isNotEmpty() || trialBranches.isNotEmpty()) {
                    val restoredGroupIds = HashSet<String>()
                    for (g in trialGroups) {
                        val srcNew = convIdMap[g.getString("sourceConversationId")] ?: continue
                        val srcExists = sdb.query("SELECT 1 FROM conversations WHERE id = ? LIMIT 1", arrayOf(srcNew)).use { it.moveToFirst() }
                        if (!srcExists) continue
                        val oldGid = g.getString("id")
                        val newGid = tgIdMap[oldGid] ?: oldGid
                        val rawBNode = g.optString("baseNodeId", "")
                        val newBNode = if (rawBNode.isBlank()) rawBNode else (msgIdMap[rawBNode] ?: rawBNode)
                        val cv = jsonToCv(TABLE_TRIAL_GROUPS, 
                            g,
                            mapOf("id" to newGid, "sourceConversationId" to srcNew, "baseNodeId" to newBNode, "sharedPoolKey" to "trial:$newGid"),
                        )
                        val r = sdb.insert(TABLE_TRIAL_GROUPS, SQLiteDatabase.CONFLICT_IGNORE, cv)
                        val present = r != -1L || sdb.query("SELECT 1 FROM trial_groups WHERE id = ? LIMIT 1", arrayOf(newGid)).use { it.moveToFirst() }
                        if (present) restoredGroupIds += newGid
                    }
                    for (b in trialBranches) {
                        val newGid = tgIdMap[b.getString("groupId")] ?: continue
                        if (newGid !in restoredGroupIds) continue
                        val tCidNew = convIdMap[b.optString("trialConversationId", "")] ?: continue
                        val tConvExists = sdb.query("SELECT 1 FROM conversations WHERE id = ? LIMIT 1", arrayOf(tCidNew)).use { it.moveToFirst() }
                        if (!tConvExists) continue
                        val newBid = tbIdMap[b.getString("id")] ?: b.getString("id")
                        val tbOv = mutableMapOf<String, Any?>("id" to newBid, "groupId" to newGid, "trialConversationId" to tCidNew)
                        if (!b.isNull("resultMessageId")) tbOv["resultMessageId"] = mapMsgRef(b.getString("resultMessageId"))
                        val cv = jsonToCv(TABLE_TRIAL_BRANCHES, b, tbOv)
                        sdb.insert(TABLE_TRIAL_BRANCHES, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    }
                }
            }

            val breakdownNote = if (mode == RestoreMode.MERGE_ORIGINAL_IDS) {
                buildString {
                    append("（明细：新增会话 ").append(importedConvs)
                    append("、新增消息 ").append(importedMsgs)
                    append("、完全相同，已跳过 ").append(skippedIdenticalCount)
                    append("、同 ID 内容冲突（已保留双方为新分支节点） ").append(conflictCount)
                    append("、修复本地缺失或异常附件 ").append(repairedAtts)
                    append("、未恢复附件 ").append(unrestoredAtts)
                    append("、需人工选择或处理 ").append(conflictCount + manualReviewCount).append('）')
                }
            } else ""
            val missingNote = if (v.status == BackupStatus.PARTIAL) "（注意：备份为部分备份，仅恢复了已包含的附件字节，附件记录 ${v.coverage.totalRecords} 条中打包 ${v.coverage.includedFiles} 条）" else ""
            RestoreResult(
                ok = true, reason = "恢复完成（已通过完整性校验）$breakdownNote$missingNote",
                importedConversations = importedConvs, importedMessages = importedMsgs,
                restoredAttachments = restoredAtts, mode = mode,
                skippedIdenticalCount = skippedIdenticalCount, conflictCount = conflictCount,
                repairedAttachments = repairedAtts, manualReviewCount = manualReviewCount,
                conflictDetails = conflictDetails.toList(),
            )
        } catch (e: Exception) {
            for (f in writtenFiles) runCatching { if (f.exists()) f.delete() }
            RestoreResult(ok = false, reason = "恢复失败（数据库已回滚，新增文件已清理）：${e.message ?: e.javaClass.simpleName}", mode = mode)
        } finally {
            blobStageDir.deleteRecursively()
        }
    }
}
