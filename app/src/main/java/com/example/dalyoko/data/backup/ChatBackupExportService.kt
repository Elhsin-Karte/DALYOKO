package com.example.dalyoko.data.backup

import android.content.Context
import com.example.dalyoko.data.local.AppDatabase
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class ChatBackupExportSummary(
    val ok: Boolean,
    val reason: String,
    val encrypted: Boolean,
    val destinationVerified: Boolean,
    val conversationCount: Int,
    val messageCount: Int,
    val attachmentCount: Int,
    val partialCoverage: Boolean,
    val missingAttachments: List<MissingAttachmentInfo> = emptyList(),
)

suspend fun exportChatBackupToStreams(
    context: Context,
    db: AppDatabase,
    workTmpDir: File,
    openOutput: () -> OutputStream?,
    openInput: () -> InputStream?,
    encryptPassword: CharArray? = null,
    healthStore: BackupHealthStore = BackupHealthStore(context),
    conversationIds: Set<String>? = null,
): ChatBackupExportSummary {
    if (encryptPassword != null && encryptPassword.size < DalyokoBackupCrypto.MIN_PASSWORD_LENGTH) {
        return ChatBackupExportSummary(false, "密码长度至少 ${DalyokoBackupCrypto.MIN_PASSWORD_LENGTH} 位，未开始导出", true, false, 0, 0, 0, false)
    }
    if (conversationIds != null && conversationIds.isEmpty()) {
        return ChatBackupExportSummary(false, "未选择任何会话，未开始导出", encryptPassword != null, false, 0, 0, 0, false)
    }
    if (!workTmpDir.mkdirs() && !workTmpDir.isDirectory) {
        return ChatBackupExportSummary(false, "无法创建导出临时目录，未开始导出", encryptPassword != null, false, 0, 0, 0, false)
    }
    val plainTmp = File(workTmpDir, "export-plain-${UUID.randomUUID()}.dalyoko")
    var encTmp: File? = null
    var retainedCopy: File? = null
    try {
        val engine = DalyokoBackupEngine(db, context)
        val exp = engine.exportBackup(plainTmp, conversationIds = conversationIds)
        val partial = exp.status == BackupStatus.PARTIAL || !exp.coverage.isComplete
        val missing = exp.missingAttachments
        if (!exp.ok) {
            return ChatBackupExportSummary(false, "备份生成未通过引擎自校验：${exp.error}", encryptPassword != null, false, exp.conversationCount, exp.messageCount, exp.coverage.includedFiles, partial, missing)
        }

        val artifactToWrite: File = if (encryptPassword != null) {
            val encFile = File(workTmpDir, "export-encrypted-${UUID.randomUUID()}.dalyoko.enc")
            encTmp = encFile
            val crypto = DalyokoBackupCrypto.encryptFileToEncrypted(plainTmp, encFile, encryptPassword)
            if (!crypto.ok) {
                return ChatBackupExportSummary(false, "加密失败：${crypto.reason}", true, false, exp.conversationCount, exp.messageCount, exp.coverage.includedFiles, partial, missing)
            }
            encFile
        } else plainTmp

        val dest = engine.writeAndVerifyToDestination(artifactToWrite, openOutput, openInput)
        val fullyVerified = dest.ok && dest.verifiedAtDestination
        val modeLabel = if (encryptPassword != null) "密码加密聊天备份" else "聊天备份"
        if (!fullyVerified) {
            runCatching {
                val ext = if (encryptPassword != null) ".dalyoko.enc" else ".dalyoko"
                val keep = File(context.cacheDir, "retained-unverified-backup-${UUID.randomUUID()}$ext")
                artifactToWrite.copyTo(keep, overwrite = false)
                retainedCopy = keep
                val cutoff = System.currentTimeMillis() - 7L * 86_400_000L
                context.cacheDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith("retained-unverified-backup-") && f.lastModified() < cutoff) runCatching { f.delete() }
                }
            }
        }
        val keepNote = if (retainedCopy != null) "已保留临时校验副本 ${retainedCopy?.name} 于应用缓存供诊断（如需长期保存请尽快另存）" else "临时副本未保留"
        val statusLine = when {
            !fullyVerified -> "$modeLabel 在最终保存位置未通过回读完整性校验（$keepNote，绝不建议据此删除原设备数据）：${dest.reason}"
            partial -> "$modeLabel 已写入目标位置并通过 SHA-256 回读校验（部分附件未备份）。" + formatAttachmentCoverageSummary(exp.conversationCount, exp.messageCount, exp.coverage)
            else -> "$modeLabel 已写入目标位置并通过 SHA-256 回读校验（${exp.conversationCount} 个会话、${exp.messageCount} 条消息、${exp.coverage.includedFiles} 个附件，文件已自动检查完整性）。"
        }
        if (fullyVerified) {
            healthStore.record(
                StoredBackupHealth(
                    lastSuccessAtMs = System.currentTimeMillis(),
                    messageCount = exp.messageCount.toLong(),
                    attachmentCount = exp.coverage.includedFiles.toLong(),
                    conversationCount = exp.conversationCount,
                    integrityVerifiedAtDestination = true,
                    encrypted = encryptPassword != null,
                ),
            )
        }
        return ChatBackupExportSummary(
            ok = fullyVerified,
            reason = statusLine,
            encrypted = encryptPassword != null,
            destinationVerified = dest.verifiedAtDestination,
            conversationCount = exp.conversationCount,
            messageCount = exp.messageCount,
            attachmentCount = exp.coverage.includedFiles,
            partialCoverage = partial,
            missingAttachments = missing,
        )
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Exception) {
        return ChatBackupExportSummary(false, "导出异常（未写入健康记录）：${e.message ?: e.javaClass.simpleName}", encryptPassword != null, false, 0, 0, 0, false)
    } finally {
        runCatching { plainTmp.delete() }
        runCatching { encTmp?.delete() }
    }
}
