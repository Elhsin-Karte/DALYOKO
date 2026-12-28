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

data class BackupVerification(
    val ok: Boolean,
    val reason: String = "",
    val conversationCount: Int = 0,
    val messageCount: Int = 0,
    val attachmentCount: Int = 0,
    val checksumVerifiedEntries: Int = 0,
)

data class RestoreResult(
    val ok: Boolean,
    val reason: String = "",
    val importedConversations: Int = 0,
    val importedMessages: Int = 0,
    val restoredAttachments: Int = 0,
    val mode: RestoreMode = RestoreMode.MERGE_ORIGINAL_IDS,
)

data class ExportResult(
    val ok: Boolean,
    val filePath: String = "",
    val bytes: Long = 0L,
    val conversationCount: Int = 0,
    val error: String = "",
)

/**
 * Portable .dalyoko (standard ZIP) full backup and verified restore engine.
 * - Exports conversations, full branch message trees, attachment metadata + content-addressed blobs, pins and references.
 * - NEVER exports API keys, SharedPreferences, keystore or credential stores.
 * - Writes to a unique .tmp file first, self-verifies, then atomically replaces target: quota/I/O failure never touches old backup or DB.
 * - verifyBackup checks every entry SHA-256/size, blob linkage, message parent same-conversation integrity and acyclic graph before any write.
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
        private val TABLE_FILES = linkedMapOf(
            TABLE_CONV to "tables/conversations.json",
            TABLE_MSG to "tables/messages.json",
            TABLE_ATT to "tables/attachments.json",
            TABLE_PINS to "tables/context_pins.json",
            TABLE_REFS to "tables/context_references.json",
        )
        private val BLOB_NAME_REGEX = Regex("^blobs/[0-9a-f]{64}\\.bin$")
        private const val CHUNK = 64 * 1024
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
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private class QuotaOutputStream(out: java.io.OutputStream, private val quotaBytes: Long?) : FilterOutputStream(out) {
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

    private suspend fun queryTableRowsForConversations(table: String, convIds: List<String>): ByteArray = withContext(Dispatchers.IO) {
        if (table == TABLE_CONV) {
            val combined = ArrayList<org.json.JSONObject>()
            val sdb = db.openHelper.writableDatabase
            for (cid in convIds) {
                sdb.query("SELECT * FROM $table WHERE id = ?", arrayOf(cid)).use { c ->
                    while (c.moveToNext()) {
                        combined += cursorRowToJsonObject(c)
                    }
                }
            }
            return@withContext jsonObjectsToArrayBytes(combined)
        }
        val sdb = db.openHelper.writableDatabase
        val combined = ArrayList<org.json.JSONObject>()
        for (cid in convIds) {
            sdb.query("SELECT * FROM $table WHERE conversationId = ? ORDER BY rowid ASC", arrayOf(cid)).use { c ->
                while (c.moveToNext()) combined += cursorRowToJsonObject(c)
            }
        }
        return@withContext jsonObjectsToArrayBytes(combined)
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

    suspend fun exportBackup(
        targetFile: File,
        conversationIds: Set<String>? = null,
        simulateQuotaBytes: Long? = null,
    ): ExportResult = withContext(Dispatchers.IO) {
        val parent = targetFile.absoluteFile.parentFile ?: throw IOException("备份目标路径无父目录")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建备份输出目录：$parent")
        val tmpFile = File(parent, targetFile.name + ".partial-${UUID.randomUUID()}.tmp")
        val checksums = LinkedHashMap<String, Pair<String, Long>>()
        var chosenIds = emptyList<String>()
        var exportedOk = false
        try {
            val allIds = db.openHelper.writableDatabase.query("SELECT id FROM conversations ORDER BY createdAt ASC, rowid ASC", emptyArray<Any?>()).use { c ->
                val list = ArrayList<String>()
                while (c.moveToNext()) list += c.getString(0)
                list
            }
            chosenIds = if (conversationIds == null) allIds else allIds.filter { it in conversationIds }

            val tableBytes = LinkedHashMap<String, ByteArray>()
            for ((table, entryName) in TABLE_FILES) {
                val bytes = queryTableRowsForConversations(table, chosenIds)
                tableBytes[entryName] = bytes
            }

            data class BlobTask(val attId: String, val file: File, val sha: String, val size: Long, val entryName: String)
            val blobTasks = ArrayList<BlobTask>()
            val attBlobMap = JSONObject()
            val attRowsArr = JSONArray(String(tableBytes[TABLE_FILES[TABLE_ATT]]!!, Charsets.UTF_8))
            for (i in 0 until attRowsArr.length()) {
                val row = attRowsArr.getJSONObject(i)
                val attId = row.getString("id")
                val lp = if (row.isNull("localPath")) null else row.optString("localPath", null)
                val f = lp?.let { File(it) }
                if (f != null && f.isFile) {
                    val size = f.length()
                    val sha = sha256File(f)
                    val entryName = "blobs/$sha.bin"
                    blobTasks += BlobTask(attId, f, sha, size, entryName)
                    attBlobMap.put(attId, entryName)
                } else {
                    attBlobMap.put(attId, JSONObject.NULL)
                }
            }

            val manifest = JSONObject()
                .put("formatVersion", FORMAT_VERSION)
                .put("createdAt", System.currentTimeMillis())
                .put("excludesCredentials", true)
                .put("includesAttachments", true)
                .put("counts", JSONObject()
                    .put("conversations", chosenIds.size)
                    .put("messages", JSONArray(String(tableBytes[TABLE_FILES[TABLE_MSG]]!!, Charsets.UTF_8)).length())
                    .put("attachments", attRowsArr.length())
                    .put("contextPins", JSONArray(String(tableBytes[TABLE_FILES[TABLE_PINS]]!!, Charsets.UTF_8)).length())
                    .put("contextRefs", JSONArray(String(tableBytes[TABLE_FILES[TABLE_REFS]]!!, Charsets.UTF_8)).length()))
                .put("attachmentBlobs", attBlobMap)
            val manifestBytes = manifest.toString().toByteArray(Charsets.UTF_8)

            val fos = FileOutputStream(tmpFile)
            val zip = ZipOutputStream(QuotaOutputStream(fos, simulateQuotaBytes).buffered())
            try {
                writeJsonEntry(zip, "manifest.json", manifestBytes, checksums)
                for ((name, bytes) in tableBytes) writeJsonEntry(zip, name, bytes, checksums)
                val writtenBlobs = HashSet<String>()
                for (bt in blobTasks) {
                    if (!writtenBlobs.add(bt.sha)) continue
                    // Dedup blob entry in zip: compute checksums once per unique entry.
                    if (checksums.containsKey(bt.entryName)) continue
                    streamFileIntoZip(zip, bt.file, bt.entryName, bt.size, checksums)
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

            // Self-verify temporary file before touching any existing backup target.
            val selfCheck = verifyBackup(tmpFile)
            if (!selfCheck.ok) throw IOException("备份自校验未通过：${selfCheck.reason}")

            try {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            exportedOk = true
            ExportResult(ok = true, filePath = targetFile.absolutePath, bytes = targetFile.length(), conversationCount = chosenIds.size)
        } catch (e: Exception) {
            throw IOException("完整备份导出失败（原数据库与旧备份均未改动）：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            if (!exportedOk && tmpFile.exists()) runCatching { tmpFile.delete() }
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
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
                        if (collectSmall || name == "checksums.json" || name == "manifest.json") smallEntries[name] = bytes
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }

            val checksBytes = smallEntries["checksums.json"] ?: return BackupVerification(false, reason = "缺少 checksums.json") to null
            val checksObj = JSONObject(String(checksBytes, Charsets.UTF_8))
            val expected = HashMap<String, Pair<String, Long>>()
            val keys = checksObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = checksObj.getJSONObject(k)
                expected[k] = o.getString("sha256") to o.getLong("sizeBytes")
            }
            // checksums.json intentionally does not list itself; every other entry must be listed exactly once.
            if (expected.keys != (computed.keys - "checksums.json")) {
                val missing = expected.keys - computed.keys
                return BackupVerification(false, reason = "ZIP 条目集合与校验清单不一致（缺失：${missing.take(3).joinToString(",")}）") to null
            }
            for ((k, exp) in expected) {
                val got = computed[k]!!
                if (got.first != exp.first || got.second != exp.second) {
                    return BackupVerification(false, reason = "条目 $k SHA-256 或长度校验失败（备份字节已损坏或被篡改）") to null
                }
            }
            val manifestBytes = smallEntries["manifest.json"] ?: return BackupVerification(false, reason = "缺少 manifest.json") to null
            val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
            if (manifest.optInt("formatVersion", -1) != FORMAT_VERSION) {
                return BackupVerification(false, reason = "不支持的备份格式版本") to null
            }
            for (req in TABLE_FILES.values) {
                if (!smallEntries.containsKey(req)) return BackupVerification(false, reason = "缺少数据表条目：$req") to null
            }
            val convArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_CONV]]!!, Charsets.UTF_8))
            val msgArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_MSG]]!!, Charsets.UTF_8))
            val attArr = JSONArray(String(smallEntries[TABLE_FILES[TABLE_ATT]]!!, Charsets.UTF_8))

            // Verify content-addressed blob mapping and attachment linkage.
            val attBlobs = manifest.optJSONObject("attachmentBlobs")
            val attIdsInTable = HashSet<String>()
            for (i in 0 until attArr.length()) attIdsInTable.add(attArr.getJSONObject(i).getString("id"))
            for (i in 0 until attArr.length()) {
                val attId = attArr.getJSONObject(i).getString("id")
                val blobName = attBlobs?.let { if (it.isNull(attId)) null else it.optString(attId, null) }
                if (blobName != null) {
                    if (!blobName.matches(BLOB_NAME_REGEX) || !computed.containsKey(blobName)) {
                        return BackupVerification(false, reason = "附件 $attId 引用的 blob 缺失或名称非法：$blobName") to null
                    }
                    val expectedHex = blobName.removePrefix("blobs/").removeSuffix(".bin")
                    if (computed[blobName]?.first != expectedHex) {
                        return BackupVerification(false, reason = "附件 blob 内容与文件名哈希不一致：$attId") to null
                    }
                }
            }
            val blobMapKeys = HashSet<String>()
            if (attBlobs != null) {
                val bit = attBlobs.keys()
                while (bit.hasNext()) blobMapKeys.add(bit.next())
            }
            for (k in blobMapKeys) {
                if (k !in attIdsInTable) return BackupVerification(false, reason = "attachmentBlobs 映射引用了不存在的附件记录") to null
            }

            // Message parent integrity (must be in same conversation, non-null parent exists) and cycle-free.
            val msgConv = HashMap<String, String>(msgArr.length() * 2)
            val parentOf = HashMap<String, String?>(msgArr.length() * 2)
            for (i in 0 until msgArr.length()) {
                val o = msgArr.getJSONObject(i)
                val id = o.getString("id")
                msgConv[id] = o.getString("conversationId")
                parentOf[id] = if (o.isNull("parentId")) null else o.getString("parentId")
            }
            for ((id, pid) in parentOf) {
                if (pid != null) {
                    val pc = msgConv[pid]
                    if (pc == null || pc != msgConv[id]) {
                        return BackupVerification(false, reason = "备份内消息 $id 的父节点缺失或跨会话，拒绝恢复") to null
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
                        return BackupVerification(false, reason = "备份内消息父链存在环路，拒绝恢复") to null
                    }
                    cur = parentOf[cur]
                }
                done.addAll(localSeen)
            }

            val vb = VerifiedBundle(manifest, smallEntries.filterKeys { it.startsWith("tables/") }, computed.keys.filter { it.startsWith("blobs/") }.toSet(), expected.size, convArr.length(), msgArr.length(), attArr.length())
            BackupVerification(true, reason = "SHA-256 全条目与结构校验通过", conversationCount = vb.convCount, messageCount = vb.msgCount, attachmentCount = vb.attCount, checksumVerifiedEntries = vb.checksumCount) to vb
        } catch (e: Exception) {
            BackupVerification(false, reason = e.message ?: e.javaClass.simpleName) to null
        }
    }

    suspend fun verifyBackup(backupFile: File): BackupVerification = withContext(Dispatchers.IO) {
        runSinglePassVerify(backupFile, collectSmall = true).first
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
            val arr = JSONArray(String(bundle.tables[TABLE_FILES[table]]!!, Charsets.UTF_8))
            val list = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) list += arr.getJSONObject(i)
            return list
        }

        val convs = parseTable(TABLE_CONV)
        val msgs = parseTable(TABLE_MSG)
        val atts = parseTable(TABLE_ATT)
        val pins = parseTable(TABLE_PINS)
        val refs = parseTable(TABLE_REFS)

        // Extract verified blobs to a temp staging folder on disk (streamed, never held all in memory).
        val blobStageDir = File(context.cacheDir, "restore-blobs-${UUID.randomUUID()}").apply { mkdirs() }
        val restoredRoot = File(context.filesDir, "restored-attachments").apply { mkdirs() }
        val writtenFiles = ArrayList<File>()

        fun jsonToCv(obj: JSONObject, overrides: Map<String, Any?>): ContentValues {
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
                        is String -> if (v.startsWith("b64blob:")) cv.put(k, Base64.decode(v.removePrefix("b64blob:"), Base64.NO_WRAP)) else cv.put(k, v)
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

            var importedConvs = 0
            var importedMsgs = 0
            var restoredAtts = 0

            targetDb.withTransaction {
                val sdb = targetDb.openHelper.writableDatabase
                sdb.execSQL("PRAGMA defer_foreign_keys = ON")
                for (c in convs) {
                    val oldCid = c.getString("id")
                    val newCid = convIdMap[oldCid]!!
                    val cv = jsonToCv(c, mapOf("id" to newCid, "currentLeafId" to (if (c.isNull("currentLeafId")) null else msgIdMap[c.getString("currentLeafId")])))
                    val r = sdb.insert(TABLE_CONV, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r != -1L) importedConvs++
                }
                for (m in msgs) {
                    val oldCid = m.getString("conversationId")
                    val newCid = convIdMap[oldCid]
                    if (newCid == null && mode == RestoreMode.INDEPENDENT_COPY) continue
                    val cidTarget = newCid ?: oldCid
                    val midOld = m.getString("id")
                    val midNew = msgIdMap[midOld]!!
                    val pidNew = if (m.isNull("parentId")) null else msgIdMap[m.getString("parentId")]
                    val cv = jsonToCv(
                        m,
                        mapOf(
                            "id" to midNew,
                            "conversationId" to cidTarget,
                            "parentId" to pidNew,
                            "sourceMessageId" to (if (m.isNull("sourceMessageId")) null else (msgIdMap[m.getString("sourceMessageId")] ?: m.getString("sourceMessageId"))),
                        ),
                    )
                    val r = sdb.insert(TABLE_MSG, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r != -1L) importedMsgs++
                }
                for (a in atts) {
                    val oldAttId = a.getString("id")
                    val oldCid = a.getString("conversationId")
                    val cidTarget = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[oldCid] ?: continue) else oldCid
                    val attIdNew = attIdMap[oldAttId]!!
                    if (mode == RestoreMode.MERGE_ORIGINAL_IDS) {
                        val exists = sdb.query("SELECT 1 FROM attachments WHERE id = ? LIMIT 1", arrayOf(attIdNew)).use { it.moveToFirst() }
                        if (exists) continue
                    }
                    val blobEntry = attBlobsObj?.let { if (it.isNull(oldAttId)) null else it.optString(oldAttId, null) }
                    val blobShaHex = blobEntry?.takeIf { BLOB_NAME_REGEX.matches(it) }?.removePrefix("blobs/")?.removeSuffix(".bin")
                    val stagedBlob = blobShaHex?.let { File(blobStageDir, "$it.bin") }?.takeIf { it.isFile }
                    var destPath: String? = null
                    if (stagedBlob != null) {
                        val rawName = if (a.isNull("fileName")) "attachment.bin" else a.getString("fileName")
                        val safeName = File(rawName).name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(80).ifBlank { "attachment.bin" }
                        val dest = File(restoredRoot, "${attIdNew.take(28)}-$safeName")
                        // Ensure unique destination file path per restored row (never overwrite unrelated user file).
                        var actualDest = dest
                        var n = 1
                        while (actualDest.exists()) {
                            actualDest = File(restoredRoot, "${attIdNew.take(28)}-${n}-$safeName")
                            n++
                        }
                        stagedBlob.inputStream().use { input -> actualDest.outputStream().use { output -> input.copyTo(output, CHUNK) } }
                        check(sha256File(actualDest) == blobShaHex) { "恢复附件写入后 SHA-256 不一致" }
                        writtenFiles += actualDest
                        destPath = actualDest.absolutePath
                    }
                    val midNew = msgIdMap[a.getString("messageId")]
                    val cv = jsonToCv(
                        a,
                        mapOf(
                            "id" to attIdNew,
                            "conversationId" to cidTarget,
                            "messageId" to midNew,
                            "localPath" to destPath,
                        ),
                    )
                    val r = sdb.insert(TABLE_ATT, SQLiteDatabase.CONFLICT_IGNORE, cv)
                    if (r == -1L) {
                        // Should not happen due to pre-check; clean any written file defensively.
                        destPath?.let { dp -> runCatching { File(dp).delete(); writtenFiles.remove(File(dp)) } }
                    } else if (destPath != null) {
                        restoredAtts++
                    }
                }
                for (p in pins) {
                    val cidNew = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[p.getString("conversationId")] ?: continue) else p.getString("conversationId")
                    val overrides = mutableMapOf<String, Any?>("conversationId" to cidNew)
                    if (mode == RestoreMode.INDEPENDENT_COPY) {
                        overrides["id"] = "imp-p-${UUID.randomUUID().toString().replace("-", "")}"
                        if (!p.isNull("sourceMessageId")) overrides["sourceMessageId"] = msgIdMap[p.getString("sourceMessageId")] ?: p.getString("sourceMessageId")
                        if (!p.isNull("sourceBranchLeafId")) overrides["sourceBranchLeafId"] = msgIdMap[p.getString("sourceBranchLeafId")] ?: p.getString("sourceBranchLeafId")
                    }
                    sdb.insert(TABLE_PINS, SQLiteDatabase.CONFLICT_IGNORE, jsonToCv(p, overrides))
                }
                for (r in refs) {
                    val cidNew = if (mode == RestoreMode.INDEPENDENT_COPY) (convIdMap[r.getString("conversationId")] ?: continue) else r.getString("conversationId")
                    val overrides = mutableMapOf<String, Any?>("conversationId" to cidNew)
                    if (mode == RestoreMode.INDEPENDENT_COPY) {
                        overrides["id"] = "imp-r-${UUID.randomUUID().toString().replace("-", "")}"
                        val oldTarget = r.getString("targetId")
                        val mapped = when (r.getString("kind")) {
                            "MESSAGE" -> msgIdMap[oldTarget] ?: oldTarget
                            "ATTACHMENT" -> attIdMap[oldTarget] ?: oldTarget
                            else -> oldTarget
                        }
                        overrides["targetId"] = mapped
                        if (!r.isNull("branchLeafId")) overrides["branchLeafId"] = msgIdMap[r.getString("branchLeafId")] ?: r.getString("branchLeafId")
                    }
                    sdb.insert(TABLE_REFS, SQLiteDatabase.CONFLICT_IGNORE, jsonToCv(r, overrides))
                }
            }

            RestoreResult(
                ok = true, reason = "恢复完成（已通过完整性校验）",
                importedConversations = importedConvs, importedMessages = importedMsgs,
                restoredAttachments = restoredAtts, mode = mode,
            )
        } catch (e: Exception) {
            // Transaction rolled back; clean any files written during this failed restore so target stays untouched.
            for (f in writtenFiles) runCatching { if (f.exists()) f.delete() }
            RestoreResult(ok = false, reason = "恢复失败（数据库已回滚，新增文件已清理）：${e.message ?: e.javaClass.simpleName}", mode = mode)
        } finally {
            blobStageDir.deleteRecursively()
        }
    }
}
