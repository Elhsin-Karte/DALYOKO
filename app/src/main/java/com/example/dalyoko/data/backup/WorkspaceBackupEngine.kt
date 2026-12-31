package com.example.dalyoko.data.backup

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class WorkspaceFileEntry(val path: String, val size: Long, val sha256: String)

data class WorkspaceBackupResult(
    val ok: Boolean,
    val reason: String,
    val fileCount: Int = 0,
    val totalBytes: Long = 0L,
    val files: List<WorkspaceFileEntry> = emptyList(),
)

enum class ReplaceTargetStatus {
    CREATED_NEW,
    REPLACED_OK,
    STAGE_OLD_FAILED,
    REPLACED_ROLLBACK_RESTORED,
    REPLACED_ROLLBACK_FAILED,
}

class BackupReplaceException(
    val status: ReplaceTargetStatus,
    val preservedOldBackupPath: String? = null,
    val oldBackupRestored: Boolean = false,
    message: String,
) : IOException(message)

/** Standalone workspace-file backup (.dalyoko-ws.zip): streams 64 KiB, never overwrites non-empty restore targets. */
object WorkspaceBackupEngine {
    const val MANIFEST_ENTRY = "workspace_manifest.json"
    const val FILES_PREFIX = "files/"
    const val KIND = "dalyoko-workspace-files"
    private const val CHUNK = 64 * 1024
    private const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    internal class QuotaCounter(var written: Long = 0L)

    fun isSafeRelativePath(rel: String): Boolean =
        rel.isNotBlank() && !rel.startsWith("/") && !rel.startsWith("\\") &&
            !rel.contains('\\') && !rel.contains(':') && !rel.contains('\n') && !rel.contains('\r') && !rel.contains('\u0000') &&
            rel.split('/').none { it.isBlank() || it == "." || it == ".." }

    fun sha256File(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(CHUNK).use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256ZipEntry(file: File, entryName: String): String? {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(entryName) ?: return null
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            zip.getInputStream(entry).buffered(CHUNK).use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    internal fun collectFiles(
        rootDir: File,
        excludeCanonicalPath: String? = null,
        extraExcludeCanonicalPaths: Set<String> = emptySet(),
    ): List<Pair<String, File>> {
        val root = rootDir.canonicalFile
        if (!root.isDirectory) return emptyList()
        val excludes = HashSet<String>(extraExcludeCanonicalPaths)
        excludeCanonicalPath?.let { excludes.add(it) }
        return root.walkTopDown()
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .map { it.canonicalFile }
            .filter { f -> f.path.startsWith(root.path + File.separator) && f.path !in excludes }
            .map { f -> f.relativeTo(root).path.replace(File.separatorChar, '/') to f }
            .filter { (rel, _) -> isSafeRelativePath(rel) }
            .sortedBy { it.first }
            .toList()
    }

    internal fun checkQuota(quota: QuotaCounter?, limit: Long?) {
        if (quota != null && limit != null && quota.written > limit) {
            throw IOException("存储空间不足（模拟配额上限 ${limit} 字节，已写出 ${quota.written} 字节），已安全中止")
        }
    }

    internal fun writeBytesEntry(zos: ZipOutputStream, entryName: String, bytes: ByteArray, quota: QuotaCounter?, limit: Long?) {
        val entry = ZipEntry(entryName)
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
        if (quota != null) {
            quota.written += bytes.size
            checkQuota(quota, limit)
        }
    }

    internal fun writeFileStreamEntry(
        zos: ZipOutputStream, entryName: String, file: File, quota: QuotaCounter?, limit: Long?,
    ) {
        zos.putNextEntry(ZipEntry(entryName))
        file.inputStream().buffered(CHUNK).use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n <= 0) continue
                zos.write(buf, 0, n)
                if (quota != null) {
                    quota.written += n
                    checkQuota(quota, limit)
                }
            }
        }
        zos.closeEntry()
    }

    internal fun writeFileEntryWithHash(
        zos: ZipOutputStream, entryName: String, file: File, quota: QuotaCounter?, limit: Long?,
    ): WorkspaceFileEntry {
        val startLen = file.length()
        val startMtime = file.lastModified()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var copied = 0L
        zos.putNextEntry(ZipEntry(entryName))
        file.inputStream().buffered(CHUNK).use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n <= 0) continue
                zos.write(buf, 0, n)
                digest.update(buf, 0, n)
                copied += n
                if (quota != null) {
                    quota.written += n
                    checkQuota(quota, limit)
                }
            }
        }
        zos.closeEntry()
        if (copied != startLen || file.length() != startLen || file.lastModified() != startMtime) {
            throw IOException("导出期间文件被并发修改：${file.name}（长度 ${startLen}→${file.length()}，修改时间 $startMtime→${file.lastModified()}），已中止以保护一致性")
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return WorkspaceFileEntry(entryName.removePrefix(FILES_PREFIX), copied, hex)
    }

    /** Replaces target, moving any existing verified target to .bak first. Never falsely reports old backup restored. */
    internal fun replaceTargetPreservingOld(
        tmp: File,
        target: File,
        renameOp: (File, File) -> Boolean = { f, t -> f.renameTo(t) },
    ): ReplaceTargetStatus {
        target.parentFile?.mkdirs()
        if (!target.exists()) {
            if (!renameOp(tmp, target)) throw IOException("无法将临时备份移动到目标位置：${target.name}（旧目标不存在，无旧备份受影响）")
            return ReplaceTargetStatus.CREATED_NEW
        }
        val bak = File(target.parentFile, target.name + ".bak-${UUID.randomUUID()}")
        if (!renameOp(target, bak)) {
            throw BackupReplaceException(
                status = ReplaceTargetStatus.STAGE_OLD_FAILED,
                preservedOldBackupPath = target.absolutePath,
                oldBackupRestored = true,
                message = "无法暂存旧备份（改名未成功）：旧备份仍完整保留在原位置 ${target.absolutePath}，新备份未替换",
            )
        }
        if (renameOp(tmp, target)) {
            runCatching { bak.delete() }
            return ReplaceTargetStatus.REPLACED_OK
        }
        return if (renameOp(bak, target)) {
            throw BackupReplaceException(
                status = ReplaceTargetStatus.REPLACED_ROLLBACK_RESTORED,
                preservedOldBackupPath = target.absolutePath,
                oldBackupRestored = true,
                message = "新备份替换失败，已自动把旧备份恢复原位置（原路径旧内容已恢复）：${target.absolutePath}",
            )
        } else {
            throw BackupReplaceException(
                status = ReplaceTargetStatus.REPLACED_ROLLBACK_FAILED,
                preservedOldBackupPath = bak.absolutePath,
                oldBackupRestored = false,
                message = "新备份替换失败，且自动恢复旧备份到原路径也失败！旧备份未丢失，完整保留在：${bak.absolutePath}（请手动改名为 ${target.name} 恢复，切勿删除该 .bak 文件）",
            )
        }
    }

    private fun buildManifest(kind: String, entries: List<WorkspaceFileEntry>, totalBytes: Long, extra: Map<String, JsonElement> = emptyMap()): String =
        buildJsonObject {
            put("kind", kind)
            put("formatVersion", 1)
            put("fileCount", entries.size)
            put("totalBytes", totalBytes)
            put("createdAt", System.currentTimeMillis())
            val arr = buildJsonArray {
                for (e in entries) add(buildJsonObject { put("path", e.path); put("size", e.size); put("sha256", e.sha256) })
            }
            put("files", arr)
            for ((k, v) in extra) put(k, v)
        }.toString()

    private fun parseManifest(jsonText: String, expectedKind: String): List<WorkspaceFileEntry> {
        val root = Json.parseToJsonElement(jsonText).jsonObject
        require(root["kind"]?.jsonPrimitive?.content == expectedKind) { "备份类型标识不符（不是期望的工作区/迁移清单）" }
        val arr = root["files"]?.jsonArray ?: throw IllegalArgumentException("清单缺少 files 数组")
        val declaredCount = (root["fileCount"] as? JsonPrimitive)?.content?.toLongOrNull()
        if (declaredCount != null) require(declaredCount == arr.size.toLong()) { "清单声明 fileCount=$declaredCount 与实际条目数 ${arr.size} 不符" }
        val seen = HashSet<String>()
        val out = ArrayList<WorkspaceFileEntry>(arr.size)
        for (el in arr) {
            val o = el.jsonObject
            val p = o["path"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("清单文件项缺少 path")
            val size = o["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: throw IllegalArgumentException("清单文件大小无效")
            val sha = o["sha256"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("清单缺少 SHA-256")
            if (!isSafeRelativePath(p)) throw IllegalArgumentException("清单包含非法路径：$p")
            if (!seen.add(p)) throw IllegalArgumentException("清单包含重复路径：$p")
            if (size < 0L) throw IllegalArgumentException("清单文件大小为负")
            out += WorkspaceFileEntry(p, size, sha)
        }
        return out
    }

    internal fun readZipEntryString(zip: ZipFile, name: String, maxBytes: Long = MAX_MANIFEST_BYTES): String {
        val entry = zip.getEntry(name) ?: throw IllegalArgumentException("压缩包缺少条目：$name")
        if (entry.size > maxBytes) throw IllegalArgumentException("条目过大：$name")
        zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(CHUNK)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException("条目解压后超过大小上限：$name")
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    suspend fun exportWorkspaceBackup(
        targetFile: File,
        sourceDir: File,
        simulateQuotaBytes: Long? = null,
        renameOp: (File, File) -> Boolean = { f, t -> f.renameTo(t) },
    ): WorkspaceBackupResult = withContext(Dispatchers.IO) {
        val parent = targetFile.absoluteFile.parentFile ?: return@withContext WorkspaceBackupResult(false, "目标路径无父目录")
        parent.mkdirs()
        val tmpFile = File(parent, "${targetFile.name}.partial-${UUID.randomUUID()}.tmp")
        val quota = QuotaCounter()
        try {
            val files = collectFiles(sourceDir, targetFile.canonicalPath, setOf(tmpFile.canonicalPath))
            val entries = ArrayList<WorkspaceFileEntry>(files.size)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { zos ->
                for ((rel, f) in files) {
                    entries += writeFileEntryWithHash(zos, FILES_PREFIX + rel, f, quota, simulateQuotaBytes)
                }
                val totalBytes = entries.sumOf { it.size }
                val manifest = buildManifest(KIND, entries, totalBytes)
                writeBytesEntry(zos, MANIFEST_ENTRY, manifest.toByteArray(Charsets.UTF_8), quota, simulateQuotaBytes)
            }
            val verified = verifyWorkspaceBackup(tmpFile)
            if (!verified.ok) throw IOException("导出后回读完整性校验未通过：${verified.reason}")
            replaceTargetPreservingOld(tmpFile, targetFile, renameOp)
            WorkspaceBackupResult(true, "工作区备份已生成并通过回读校验（${entries.size} 个文件）", entries.size, entries.sumOf { it.size }, entries)
        } catch (ce: CancellationException) {
            tmpFile.delete()
            throw ce
        } catch (e: BackupReplaceException) {
            tmpFile.delete()
            WorkspaceBackupResult(false, e.message ?: "备份替换失败")
        } catch (e: Exception) {
            tmpFile.delete()
            WorkspaceBackupResult(false, "工作区备份未完成（旧备份与源目录未改动）：${e.message ?: "未知错误"}")
        }
    }

    private fun verifyWorkspaceBackupImpl(file: File): WorkspaceBackupResult {
        if (!file.isFile) return WorkspaceBackupResult(false, "备份文件不存在")
        return try {
            ZipFile(file).use { zip ->
                val manifestText = readZipEntryString(zip, MANIFEST_ENTRY)
                val entries = parseManifest(manifestText, KIND)
                verifyEntriesAgainstZip(zip, entries, FILES_PREFIX)
            }
        } catch (e: Exception) {
            WorkspaceBackupResult(false, "工作区备份校验失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    internal fun verifyEntriesAgainstZip(zip: ZipFile, entries: List<WorkspaceFileEntry>, prefix: String): WorkspaceBackupResult {
        val names = HashSet<String>()
        val en = zip.entries()
        while (en.hasMoreElements()) {
            val n = en.nextElement().name
            if (!names.add(n)) return WorkspaceBackupResult(false, "压缩包内存在重复条目名：$n")
        }
        val expectedZipNames = entries.mapTo(HashSet()) { prefix + it.path }
        val actualZipNames = names.filterTo(HashSet()) { it.startsWith(prefix) && !it.endsWith("/") }
        if (actualZipNames != expectedZipNames) {
            val undeclared = (actualZipNames - expectedZipNames).sorted()
            val missing = (expectedZipNames - actualZipNames).sorted()
            return WorkspaceBackupResult(
                false,
                "$prefix 条目集合与清单声明不一致：未在清单声明的条目 ${undeclared.take(5)}，清单有但压缩包缺失的条目 ${missing.take(5)}",
            )
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (fe in entries) {
            val entry = zip.getEntry(prefix + fe.path) ?: return WorkspaceBackupResult(false, "缺少文件条目：${fe.path}")
            digest.reset()
            var readTotal = 0L
            zip.getInputStream(entry).use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) { digest.update(buf, 0, n); readTotal += n }
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(java.util.Locale.US, it) }
            if (actualSha != fe.sha256 || readTotal != fe.size) {
                return WorkspaceBackupResult(false, "文件哈希或大小不一致（疑似损坏）：${fe.path}")
            }
        }
        return WorkspaceBackupResult(true, "校验通过", entries.size, entries.sumOf { it.size }, entries)
    }

    suspend fun verifyWorkspaceBackup(file: File): WorkspaceBackupResult = withContext(Dispatchers.IO) {
        verifyWorkspaceBackupImpl(file)
    }

    internal fun restoreEntriesFromZipToEmptyDir(
        zipFile: File, entries: List<WorkspaceFileEntry>, prefix: String, targetDir: File,
    ): WorkspaceBackupResult {
        val targetExisted = targetDir.exists()
        if (targetExisted && (!targetDir.isDirectory || !targetDir.listFiles().isNullOrEmpty())) {
            return WorkspaceBackupResult(false, "目标目录非空，拒绝覆盖任何现有文件")
        }
        val parent = targetDir.absoluteFile.parentFile ?: return WorkspaceBackupResult(false, "目标目录无父目录")
        parent.mkdirs()
        val staging = File(parent, "${targetDir.name}.partial-${UUID.randomUUID()}")
        return try {
            staging.mkdirs()
            ZipFile(zipFile).use { zip ->
                val verify = verifyEntriesAgainstZip(zip, entries, prefix)
                if (!verify.ok) throw IOException(verify.reason)
                val stagingRoot = staging.canonicalPath
                for (fe in entries) {
                    val entry = zip.getEntry(prefix + fe.path) ?: throw IOException("缺少条目 ${fe.path}")
                    val dest = File(staging, fe.path).canonicalFile
                    if (!dest.path.startsWith(stagingRoot + File.separator)) throw IOException("路径越界：${fe.path}")
                    dest.parentFile?.mkdirs()
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    var written = 0L
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(dest).use { out ->
                            val buf = ByteArray(CHUNK)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                written += n
                            }
                        }
                    }
                    val hex = digest.digest().joinToString("") { "%02x".format(java.util.Locale.US, it) }
                    if (hex != fe.sha256 || written != fe.size) throw IOException("落盘校验失败：${fe.path}")
                }
            }
            if (targetExisted && !targetDir.delete() && targetDir.exists()) {
                throw IOException("无法清理目标空目录（可能被占用或无权限删除），已取消替换并保留原目录")
            }
            if (!staging.renameTo(targetDir)) throw IOException("无法将恢复临时目录重命名为目标目录")
            WorkspaceBackupResult(true, "工作区文件已安全恢复到空目录", entries.size, entries.sumOf { it.size }, entries)
        } catch (ce: CancellationException) {
            staging.deleteRecursively()
            if (targetExisted && !targetDir.exists()) targetDir.mkdirs()
            throw ce
        } catch (e: Exception) {
            staging.deleteRecursively()
            if (targetExisted && !targetDir.exists()) targetDir.mkdirs()
            WorkspaceBackupResult(false, "工作区恢复失败（目标原目录未被覆盖）：${e.message ?: "未知错误"}")
        }
    }

    suspend fun restoreWorkspaceBackup(zipFile: File, targetDir: File): WorkspaceBackupResult = withContext(Dispatchers.IO) {
        try {
            ZipFile(zipFile).use { zip ->
                val manifestText = readZipEntryString(zip, MANIFEST_ENTRY)
                val entries = parseManifest(manifestText, KIND)
                restoreEntriesFromZipToEmptyDir(zipFile, entries, FILES_PREFIX, targetDir)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            WorkspaceBackupResult(false, "恢复前校验未通过（未修改目标）：${e.message ?: "未知错误"}")
        }
    }

    internal fun parseWorkspaceEntriesFromJson(jsonText: String): List<WorkspaceFileEntry> = parseManifest(jsonText, KIND)
    internal fun entriesToJson(entries: List<WorkspaceFileEntry>): JsonElement =
        buildJsonArray { for (e in entries) add(buildJsonObject { put("path", e.path); put("size", e.size); put("sha256", e.sha256) }) }

    internal fun parseWorkspaceEntryArray(arr: JsonArray): List<WorkspaceFileEntry> {
        val manifest = buildJsonObject { put("kind", KIND); put("files", arr) }.toString()
        return parseManifest(manifest, KIND)
    }
}
