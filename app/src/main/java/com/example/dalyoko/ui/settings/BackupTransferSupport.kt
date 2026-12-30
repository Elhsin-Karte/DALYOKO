package com.example.dalyoko.ui.settings

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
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
): LocalWriteVerifyResult {
    if (!file.isFile) return LocalWriteVerifyResult(false, "本地临时备份文件不存在")
    val expectedSha = file.inputStream().buffered().use { sha256OfStream(it) }
    val out = openOutput(uri) ?: return LocalWriteVerifyResult(false, "无法打开目标输出流")
    try {
        out.use { sink ->
            file.inputStream().buffered().use { src -> src.copyTo(sink, 64 * 1024) }
            sink.flush()
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return LocalWriteVerifyResult(false, "写入目标失败：${e.message ?: e.javaClass.simpleName}")
    }
    val input = try {
        openInput(uri)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return LocalWriteVerifyResult(false, "目标不支持回读校验：${e.message ?: e.javaClass.simpleName}")
    } ?: return LocalWriteVerifyResult(false, "目标不支持回读校验")
    val actual = try {
        input.buffered().use { sha256OfStream(it) }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        return LocalWriteVerifyResult(false, "回读校验异常：${e.message ?: e.javaClass.simpleName}")
    }
    if (actual.first != expectedSha.first) {
        return LocalWriteVerifyResult(false, "回读字节数不一致（期望 ${expectedSha.first}，实际 ${actual.first}）")
    }
    if (actual.second != expectedSha.second) {
        return LocalWriteVerifyResult(false, "回读 SHA-256 内容摘要不一致")
    }
    return LocalWriteVerifyResult(true, "SHA-256 回读校验一致")
}

internal fun reduceVerifiedSelection(current: File?, verifiedNow: File?, preserveFile: File?): Pair<File?, File?> {
    val toDelete = current?.takeIf { it != verifiedNow && it != preserveFile }
    return verifiedNow to toDelete
}
