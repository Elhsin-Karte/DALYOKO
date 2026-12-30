package com.example.dalyoko.ui.settings

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import com.example.dalyoko.data.backup.FullMigrationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal data class LocalWriteVerifyResult(val ok: Boolean, val reason: String)

private fun sha256OfStream(input: InputStream): Pair<Long, String> {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    var total = 0L
    input.use { s ->
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            if (n > 0) {
                md.update(buf, 0, n)
                total += n
            }
        }
    }
    return total to md.digest().joinToString("") { "%02x".format(it) }
}

internal suspend fun copyUriToCacheSelfCleaning(
    context: Context,
    uri: Uri,
    suffix: String,
    maxBytes: Long = 8L * 1024 * 1024 * 1024,
    openInput: (Uri) -> InputStream? = { context.contentResolver.openInputStream(it) },
): File {
    val picked = File(context.cacheDir, "picked-mig-${UUID.randomUUID()}$suffix")
    try {
        withContext(Dispatchers.IO) {
            val input = openInput(uri) ?: throw IOException("无法读取所选文件")
            val output = picked.outputStream().buffered()
            try {
                var total = 0L
                val buf = ByteArray(64 * 1024)
                input.use { source ->
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("文件超过大小上限（${maxBytes} 字节）")
                        output.write(buf, 0, n)
                    }
                }
                output.flush()
            } finally {
                runCatching { output.close() }
            }
        }
        runCatching {
            context.cacheDir.listFiles()?.forEach { f ->
                val ageMs = System.currentTimeMillis() - f.lastModified()
                if (f.isFile && f.name.startsWith("picked-mig-") && f != picked && ageMs > 24L * 3600_000L) f.delete()
            }
        }
        return picked
    } catch (t: Throwable) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { if (picked.exists()) picked.delete() }
        }
        throw t
    }
}

internal suspend fun writeFileToUriShaVerified(
    file: File,
    uri: Uri,
    openOutput: (Uri) -> OutputStream?,
    openInput: (Uri) -> InputStream?,
): LocalWriteVerifyResult = withContext(Dispatchers.IO) {
    if (!file.isFile) return@withContext LocalWriteVerifyResult(false, "本地临时备份文件不存在")
    val md = MessageDigest.getInstance("SHA-256")
    var copied = 0L
    try {
        val out = openOutput(uri) ?: return@withContext LocalWriteVerifyResult(false, "无法打开目标输出流")
        out.use { sink ->
            file.inputStream().buffered().use { src ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        sink.write(buf, 0, n)
                        md.update(buf, 0, n)
                        copied += n
                    }
                }
            }
            sink.flush()
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return@withContext LocalWriteVerifyResult(false, "写入目标失败：${e.message ?: e.javaClass.simpleName}")
    }
    val expectedShaHex = md.digest().joinToString("") { "%02x".format(it) }
    val input = try {
        openInput(uri)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return@withContext LocalWriteVerifyResult(false, "目标不支持回读校验：${e.message ?: e.javaClass.simpleName}")
    } ?: return@withContext LocalWriteVerifyResult(false, "目标不支持回读校验")
    val actual = try {
        input.buffered().use { sha256OfStream(it) }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return@withContext LocalWriteVerifyResult(false, "回读校验异常：${e.message ?: e.javaClass.simpleName}")
    }
    if (actual.first != copied) {
        return@withContext LocalWriteVerifyResult(false, "回读字节数不一致（期望 $copied，实际 ${actual.first}）")
    }
    if (actual.second != expectedShaHex) {
        return@withContext LocalWriteVerifyResult(false, "回读 SHA-256 内容摘要不一致")
    }
    return@withContext LocalWriteVerifyResult(true, "SHA-256 回读校验一致")
}

internal fun reduceVerifiedSelection(current: File?, verifiedNow: File?, preserveFile: File?): Pair<File?, File?> {
    val toDelete = current?.takeIf { it != verifiedNow && it != preserveFile }
    return verifiedNow to toDelete
}

internal fun formatFullMigrationExportStatus(r: FullMigrationResult, savedOk: Boolean): String {
    if (!r.ok) return r.reason
    if (!savedOk) return "完整迁移包写入目标位置后回读 SHA-256 校验未通过，请重试"
    return if (r.externalMissingCount > 0L) {
        val names = if (r.missingExternalNames.isNotEmpty()) {
            " 缺失文件示例：${r.missingExternalNames.take(5).joinToString("、")}${if (r.externalMissingCount > 5) " 等" else ""}。"
        } else ""
        "完整迁移包已保存并通过内容校验，但有 ${r.externalMissingCount} 处有效附件原文件缺失未能打包（迁移后这些附件可能无法打开，请保留原设备数据）。" +
            "已打包 ${r.externalFileCount} 个附件原文件、${r.workspaceFileCount} 个工作区文件、${r.rowCount} 行数据。$names"
    } else {
        "完整迁移包已保存并通过内容校验（${r.tableCount} 张表、${r.rowCount} 行、${r.externalFileCount} 个外部附件原文件、${r.workspaceFileCount} 个工作区文件；不含 API Key）。"
    }
}

internal fun formatFullMigrationVerifyStatus(v: FullMigrationResult): String {
    if (!v.ok) return "完整迁移包校验未通过（未修改数据）：${v.reason}"
    val base = "完整迁移包校验通过：${v.tableCount} 张表、${v.rowCount} 行、${v.workspaceFileCount} 个工作区文件、${v.externalFileCount} 个外部附件原文件。"
    val warn = when {
        v.legacyFormatWarning != null -> " 警告：${v.legacyFormatWarning}"
        v.externalMissingCount > 0L -> {
            val names = if (v.missingExternalNames.isNotEmpty()) {
                " 缺失文件：${v.missingExternalNames.take(5).joinToString("、")}${if (v.externalMissingCount > 5) " 等" else ""}。"
            } else ""
            " 警告：源端有 ${v.externalMissingCount} 处有效附件原文件缺失未能打包，恢复后可能无法打开。$names"
        }
        else -> ""
    }
    return base + warn + " 完整迁移只恢复到全新空库（当前库非空时安全拒绝覆盖）；下方也可在隔离全新内存库做迁移预演验证。"
}

internal fun formatFullMigrationRestoreStatus(r: FullMigrationResult, rehearsal: Boolean): String {
    val prefix = if (rehearsal) (if (r.ok) "临时空库恢复演练成功：" else "临时空库恢复演练未通过：") else ""
    val extra = buildString {
        if (r.externalMissingCount > 0L && !r.reason.contains("缺失") && !r.reason.contains("未包含")) {
            append(" 警告：有 ${r.externalMissingCount} 处有效附件原文件缺失未能打包，迁移后可能无法打开，请保留原设备数据。")
        }
        if (r.externalMissingCount > 0L && r.missingExternalNames.isNotEmpty() && r.missingExternalNames.none { r.reason.contains(it) }) {
            append(" 缺失文件：${r.missingExternalNames.take(5).joinToString("、")}。")
        }
        if (r.legacyFormatWarning != null && !r.reason.contains("未包含")) {
            append(" ${r.legacyFormatWarning}")
        }
    }
    return prefix + r.reason + extra
}
