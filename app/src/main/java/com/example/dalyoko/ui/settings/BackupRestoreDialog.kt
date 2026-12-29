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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.backup.BackupHealthState
import com.example.dalyoko.data.backup.BackupHealthStore
import com.example.dalyoko.data.backup.BackupStatus
import com.example.dalyoko.data.backup.BackupVerification
import com.example.dalyoko.data.backup.DalyokoBackupCrypto
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.MissingAttachmentInfo
import com.example.dalyoko.data.backup.RestoreMode
import com.example.dalyoko.data.backup.exportChatBackupToStreams
import com.example.dalyoko.data.backup.formatAttachmentCoverageSummary
import com.example.dalyoko.data.backup.summarizeBackupHealth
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
    val healthStore = remember { BackupHealthStore(context) }

    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var verifiedFile by remember { mutableStateOf<File?>(null) }
    var verifySummary by remember { mutableStateOf<String?>(null) }
    var missingItems by remember { mutableStateOf<List<MissingAttachmentInfo>>(emptyList()) }
    var showMissingList by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }

    var encryptEnabled by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var passwordConfirm by remember { mutableStateOf("") }

    var encryptedPickedFile by remember { mutableStateOf<File?>(null) }
    var decryptPassword by remember { mutableStateOf("") }

    var healthText by remember { mutableStateOf("正在读取备份健康状态…") }
    var healthRefresh by remember { mutableStateOf(0) }

    LaunchedEffect(healthRefresh) {
        healthText = withContext(Dispatchers.IO) {
            val stored = healthStore.load()
            val db = container.database
            val msgCount = runCatching {
                db.query("SELECT COUNT(*) FROM messages", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            val attCount = runCatching {
                db.query("SELECT COUNT(*) FROM attachments", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            val wsCount = runCatching { File(context.filesDir, "workspace").walkTopDown().count { it.isFile } }.getOrDefault(0)
            summarizeBackupHealth(BackupHealthState(stored, msgCount, attCount, wsCount, System.currentTimeMillis())).fullText
        }
    }

    fun clearPickedCache() {
        verifiedFile?.let { runCatching { it.delete() } }
        verifiedFile = null
        verifySummary = null
        missingItems = emptyList()
        showMissingList = false
        encryptedPickedFile?.let { runCatching { it.delete() } }
        encryptedPickedFile = null
        decryptPassword = ""
    }

    fun verifyAndShow(file: File) {
        scope.launch {
            val engine = DalyokoBackupEngine(container.database, context)
            val verify: BackupVerification = withContext(Dispatchers.IO) { engine.verifyBackup(file) }
            if (verify.ok) {
                verifiedFile = file
                val statusLabel = if (verify.status == BackupStatus.PARTIAL) "部分备份（有附件未包含本地字节）" else "全部本地附件完整"
                missingItems = verify.missingAttachments
                verifySummary = buildString {
                    append("结构与完整性检查通过【$statusLabel】：${verify.conversationCount} 个会话、${verify.messageCount} 条消息、已打包附件 ${verify.coverage.includedFiles}/${verify.coverage.totalRecords} 个。")
                    if (verify.status == BackupStatus.PARTIAL) {
                        append('\n').append("部分附件未备份：请查看下方缺失清单。")
                    }
                }
            } else {
                runCatching { file.delete() }
                statusText = "备份完整性检查未通过（未修改任何数据）：${verify.reason}"
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                val pwdChars: CharArray? = if (encryptEnabled) password.toCharArray() else null
                val work = File(context.cacheDir, "backup-export-work-${UUID.randomUUID()}").apply { mkdirs() }
                try {
                    val summary = withContext(Dispatchers.IO) {
                        exportChatBackupToStreams(
                            context = context, db = container.database, workTmpDir = work,
                            openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
                            openInput = { runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
                            encryptPassword = pwdChars,
                            healthStore = healthStore,
                        )
                    }
                    missingItems = summary.missingAttachments
                    showMissingList = false
                    healthRefresh++
                    statusText = summary.reason + if (!summary.ok) "（上次成功备份时间未被刷新）" else ""
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    statusText = "导出失败：${e.message ?: "未知错误"}"
                } finally {
                    pwdChars?.fill('0')
                    password = ""
                    passwordConfirm = ""
                    runCatching { work.deleteRecursively() }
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
                    if (DalyokoBackupCrypto.isEncryptedBackupFile(picked)) {
                        encryptedPickedFile = picked
                        statusText = "检测到密码加密的聊天备份。请在下方输入备份密码，点击「解密并检查完整性」（不会修改你的原始备份文件）。"
                    } else {
                        verifyAndShow(picked)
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
                if (res.ok) {
                    val verifiedCount = withContext(Dispatchers.IO) {
                        val latest = container.database.conversationDao().getAll().size
                        val msgs = runCatching {
                            container.database.query("SELECT COUNT(*) FROM messages", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                        }.getOrDefault(-1L)
                        latest to msgs
                    }
                    statusText = "恢复完成并已做恢复后核对：新增会话 ${res.importedConversations} 个、消息 ${res.importedMessages} 条、恢复附件文件 ${res.restoredAttachments} 个（模式：${if (mode == RestoreMode.MERGE_ORIGINAL_IDS) "合并到现有记录" else "恢复为独立副本"}；恢复后本地库当前共 ${verifiedCount.first} 个会话、${verifiedCount.second} 条消息可正常读取；已清除旧远程附件 ID，下次使用时按当前服务商重新上传）。"
                    clearPickedCache()
                } else {
                    statusText = "恢复未完成（数据未损坏）：${res.reason}"
                }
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
            TextButton(enabled = !busy, onClick = { clearPickedCache(); onClose() }) { Text("关闭") }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "绝不导出 API Key（不读取应用凭据库）。聊天正文与附件按原内容导出，若曾把密钥粘贴进聊天正文或附件仍可能随内容导出，请妥善保管文件。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (encryptEnabled) {
                            if (password.length < 8) { statusText = "密码长度至少 8 位，未开始导出。"; return@OutlinedButton }
                            if (password != passwordConfirm) { statusText = "两次输入的密码不一致，未开始导出。"; return@OutlinedButton }
                        }
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        val suffix = if (encryptEnabled) ".dalyoko.enc" else ".dalyoko"
                        exportLauncher.launch("dalyoko-backup-$stamp$suffix")
                    },
                ) { Text("创建聊天备份") }
                Text("保存后将自动检查文件是否完整。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                    Text("选择备份文件并先检查完整性…")
                }

                TextButton(onClick = { showDetails = !showDetails }, enabled = !busy) { Text("查看详细信息") }
                if (showDetails) {
                    Text(
                        "技术细节：采用单一一致性事务快照读取消息与分支；逐条目与流式 SHA-256 校验；附件先复制暂存副本并核对长度稳定；写入目标后回读比对 SHA-256；独立副本恢复按映射表重标全部消息与引用 ID；远程附件 ID 绑定服务商与账号 Key 指纹范围，恢复后自动清除。技术缩写对照：PARTIAL = 部分附件未备份，MERGE_ORIGINAL_IDS = 合并到现有记录，INDEPENDENT_COPY = 恢复为独立副本。\n范围边界：包含消息树、本地附件、固定事实、引用、检查点元数据与试做来源关系；不包含工作区全部文件、费用账本与任务调度记录。\n数据类别预览（加密开启时同样适用）：会话与消息正文、分支父子关系、可读取本地附件字节、固定事实、引用与检查点元数据、备份清单校验值。不含 API Key、费用明细与工作区非聊天文件。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("密码加密备份", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("使用 PBKDF2 + AES-GCM 加密文件（不新增依赖）。密码不会保存，忘记密码无法找回。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = encryptEnabled, enabled = !busy, onCheckedChange = { encryptEnabled = it })
                }
                if (encryptEnabled) {
                    OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("备份密码（至少 8 位）") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = passwordConfirm, onValueChange = { passwordConfirm = it }, label = { Text("确认备份密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                }

                encryptedPickedFile?.let {
                    Text("输入加密备份的密码：", style = MaterialTheme.typography.labelMedium)
                    OutlinedTextField(value = decryptPassword, onValueChange = { decryptPassword = it }, label = { Text("解密密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                        val rawEnc = encryptedPickedFile ?: return@OutlinedButton
                        scope.launch {
                            busy = true
                            val decTarget = File(context.cacheDir, "decrypted-picked-${UUID.randomUUID()}.dalyoko")
                            val pwd = decryptPassword.toCharArray()
                            try {
                                val r = withContext(Dispatchers.IO) { DalyokoBackupCrypto.decryptEncryptedToPlain(rawEnc, decTarget, pwd) }
                                pwd.fill('0')
                                decryptPassword = ""
                                if (r.ok) {
                                    runCatching { rawEnc.delete() }
                                    encryptedPickedFile = null
                                    verifyAndShow(decTarget)
                                } else {
                                    runCatching { decTarget.delete() }
                                    statusText = "解密未通过：${r.reason}（原始备份文件与目标库均未改动）"
                                }
                            } finally {
                                pwd.fill('0')
                                busy = false
                            }
                        }
                    }) { Text("解密并检查完整性") }
                }

                Text("备份健康状态", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                Text(healthText, style = MaterialTheme.typography.bodySmall)

                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.heightIn(max = 28.dp))
                        Text("正在处理（一致性快照 / 流式写入 / 回读校验）…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                verifySummary?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { runRestore(RestoreMode.MERGE_ORIGINAL_IDS) }) {
                        Text("合并到现有记录（保留原 ID，不覆盖已有会话）")
                    }
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { runRestore(RestoreMode.INDEPENDENT_COPY) }) {
                        Text("恢复为独立副本（全新会话与消息 ID）")
                    }
                }

                statusText?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

                if (missingItems.isNotEmpty()) {
                    TextButton(onClick = { showMissingList = !showMissingList }) {
                        Text(if (showMissingList) "收起未打包附件清单（${missingItems.size}）" else "查看未打包/远程附件清单（${missingItems.size}）")
                    }
                    if (showMissingList) {
                        Text(missingItems.joinToString("\n") { "• ${it.fileName}（${it.category}）：${it.reason}" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
    )
}
