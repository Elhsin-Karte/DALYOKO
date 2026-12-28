package com.example.dalyoko.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.backup.BackupStatus
import com.example.dalyoko.data.backup.BackupVerification
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.MissingAttachmentInfo
import com.example.dalyoko.data.backup.RestoreMode
import com.example.dalyoko.data.backup.formatAttachmentCoverageSummary
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BackupRestoreDialog(container: AppContainer, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var verifiedFile by remember { mutableStateOf<File?>(null) }
    var verifySummary by remember { mutableStateOf<String?>(null) }
    var missingItems by remember { mutableStateOf<List<MissingAttachmentInfo>>(emptyList()) }
    var showMissingList by remember { mutableStateOf(false) }

    fun clearPickedCache() {
        verifiedFile?.let { runCatching { it.delete() } }
        verifiedFile = null
        verifySummary = null
        missingItems = emptyList()
        showMissingList = false
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                val tmp = File(context.cacheDir, "export-backup-${UUID.randomUUID()}.dalyoko")
                try {
                    val engine = DalyokoBackupEngine(container.database, context)
                    val res = withContext(Dispatchers.IO) { engine.exportBackup(tmp) }
                    if (!res.ok) throw IOException(res.error.ifBlank { "导出未完成" })
                    val destRes = withContext(Dispatchers.IO) {
                        engine.writeAndVerifyToDestination(
                            verifiedTmpFile = tmp,
                            openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
                            openInput = { runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
                        )
                    }
                    missingItems = res.missingAttachments
                    showMissingList = false
                    val coverageLine = formatAttachmentCoverageSummary(res.conversationCount, res.messageCount, res.coverage)
                    statusText = when {
                        !destRes.ok -> "聊天记录备份最终保存位置校验未通过（请不要据此删除原设备数据，请另选位置重试）：${destRes.reason}\n$coverageLine"
                        !destRes.verifiedAtDestination -> "${destRes.reason}\n大小 ${res.bytes / 1024} KiB。$coverageLine"
                        res.status == BackupStatus.PARTIAL -> "部分聊天记录备份（PARTIAL）已写入目标位置并完成回读 SHA-256 校验。$coverageLine"
                        else -> "聊天记录完整备份已写入目标位置并完成最终回读 SHA-256 校验（大小 ${res.bytes / 1024} KiB，状态 COMPLETE）。$coverageLine"
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    statusText = "备份导出失败：${e.message ?: "未知错误"}"
                } finally {
                    runCatching { tmp.delete() }
                    busy = false
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                clearPickedCache()
                val picked = File(context.cacheDir, "picked-backup-${UUID.randomUUID()}.dalyoko")
                try {
                    withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取所选文件")
                        input.buffered().use { source ->
                            picked.outputStream().buffered().use { output ->
                                val buf = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    val n = source.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > 4L * 1024 * 1024 * 1024) throw IOException("备份文件超过 4 GiB 上限")
                                    output.write(buf, 0, n)
                                }
                                output.flush()
                            }
                        }
                    }
                    val engine = DalyokoBackupEngine(container.database, context)
                    val verify: BackupVerification = withContext(Dispatchers.IO) { engine.verifyBackup(picked) }
                    if (verify.ok) {
                        verifiedFile = picked
                        val statusLabel = if (verify.status == BackupStatus.PARTIAL) "部分备份 PARTIAL（有附件未包含本地字节）" else "全部本地附件完整 COMPLETE"
                        missingItems = verify.missingAttachments
                        verifySummary = buildString {
                            append("结构与哈希校验通过【$statusLabel】：${verify.conversationCount} 个会话、${verify.messageCount} 条消息、已打包附件 ${verify.coverage.includedFiles}/${verify.coverage.totalRecords} 个；已核对 ${verify.checksumVerifiedEntries} 个条目 SHA-256。")
                            if (verify.status == BackupStatus.PARTIAL || verify.coverage.remoteOnlyFiles > 0) {
                                append('\n').append(formatAttachmentCoverageSummary(verify.conversationCount, verify.messageCount, verify.coverage))
                            }
                        }
                    } else {
                        runCatching { picked.delete() }
                        statusText = "备份校验未通过（未修改任何数据）：${verify.reason}"
                    }
                } catch (ce: CancellationException) {
                    runCatching { picked.delete() }
                    throw ce
                } catch (e: Exception) {
                    runCatching { picked.delete() }
                    statusText = "备份读取失败（未修改任何数据）：${e.message ?: "未知错误"}"
                } finally {
                    busy = false
                }
            }
        }
    }

    fun runRestore(mode: RestoreMode) {
        val target = verifiedFile ?: return
        scope.launch {
            busy = true
            try {
                val engine = DalyokoBackupEngine(container.database, context)
                val res = withContext(Dispatchers.IO) { engine.restoreBackupIntoTarget(target, container.database, mode) }
                statusText = if (res.ok) {
                    "恢复完成：新增会话 ${res.importedConversations} 个、消息 ${res.importedMessages} 条、恢复附件文件 ${res.restoredAttachments} 个（模式：${if (mode == RestoreMode.MERGE_ORIGINAL_IDS) "合并保留原 ID" else "独立副本新 ID"}；已清除旧远程附件 ID，必要时将在你下次使用时按当前服务商重新上传）。返回会话列表即可查看。"
                } else {
                    "恢复未完成（数据未损坏）：${res.reason}"
                }
                if (res.ok) clearPickedCache()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                statusText = "恢复失败：${e.message ?: "未知错误"}"
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) { clearPickedCache(); onClose() } },
        title = { Text(".dalyoko 聊天记录完整备份与恢复", fontWeight = FontWeight.Bold) },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    clearPickedCache()
                    onClose()
                },
            ) { Text("关闭") }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "备份范围：选定或全部会话的聊天记录（完整消息树含所有分支、可读取的本地附件字节、固定事实、手动引用与检查点元数据），标准 ZIP 容器（.dalyoko）附逐条目 SHA-256 清单。\n绝不导出 API Key：不读取应用凭据库。聊天正文及附件将按原内容导出，若你曾把密钥粘贴在聊天正文或附件中，仍可能随内容导出，请妥善保管备份文件。\n范围边界：不包含工作区全部文件、费用账本与任务调度记录；不等同于整机全量应用数据迁移。附件有缺失或仅有远程标识时会如实标为「部分备份 PARTIAL」并列出清单。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("导出聊天记录备份", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        exportLauncher.launch("dalyoko-backup-$stamp.dalyoko")
                    },
                ) { Text("选择位置导出 .dalyoko（先写临时文件校验，落盘后回读核验）") }

                Text("从备份恢复", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                ) { Text("选择 .dalyoko 备份文件并先校验完整性…") }

                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.heightIn(max = 28.dp))
                        Text("正在处理（一致性快照 / 流式写入 / 回读校验）…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                verifySummary?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { runRestore(RestoreMode.MERGE_ORIGINAL_IDS) }) {
                        Text("合并恢复（保留原 ID，不覆盖已有会话）")
                    }
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { runRestore(RestoreMode.INDEPENDENT_COPY) }) {
                        Text("作为独立副本导入（全新会话与消息 ID）")
                    }
                }

                statusText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

                if (missingItems.isNotEmpty()) {
                    TextButton(onClick = { showMissingList = !showMissingList }) {
                        Text(if (showMissingList) "收起未打包附件清单（${missingItems.size}）" else "查看未打包/远程附件清单（${missingItems.size}）")
                    }
                    if (showMissingList) {
                        Text(
                            missingItems.joinToString("\n") { "• ${it.fileName}（${it.category}）：${it.reason}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
    )
}
