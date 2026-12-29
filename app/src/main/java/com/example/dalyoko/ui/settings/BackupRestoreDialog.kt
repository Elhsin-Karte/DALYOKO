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
import com.example.dalyoko.data.backup.FullMigrationEngine
import com.example.dalyoko.data.backup.WorkspaceBackupEngine
import com.example.dalyoko.data.local.ConversationEntity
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
    var overviewText by remember { mutableStateOf("正在统计本机数据…") }
    var convItems by remember { mutableStateOf<List<ConversationEntity>>(emptyList()) }
    var selectedConvIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var convInit by remember { mutableStateOf(false) }
    var showConvSelector by remember { mutableStateOf(false) }
    var verifiedWsFile by remember { mutableStateOf<File?>(null) }
    var wsVerifyText by remember { mutableStateOf<String?>(null) }
    var verifiedFullFile by remember { mutableStateOf<File?>(null) }
    var fullVerifyText by remember { mutableStateOf<String?>(null) }
    var partialPrefRetryFile by remember { mutableStateOf<File?>(null) }
    val formalWorkspaceDir = remember { File(context.filesDir, "workspace") }

    LaunchedEffect(healthRefresh) {
        healthText = withContext(Dispatchers.IO) {
            val stored = healthStore.load()
            val db = container.database
            val convList = runCatching { db.conversationDao().getAll() }.getOrDefault(emptyList())
            convItems = convList
            if (!convInit) {
                selectedConvIds = convList.map { it.id }.toSet()
                convInit = true
            }
            val msgCount = runCatching {
                db.query("SELECT COUNT(*) FROM messages", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            val attCount = runCatching {
                db.query("SELECT COUNT(*) FROM attachments", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            val attBytes = runCatching {
                db.query("SELECT COALESCE(SUM(sizeBytes), 0) FROM attachments", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            val wsFiles = runCatching { formalWorkspaceDir.walkTopDown().filter { it.isFile }.toList() }.getOrDefault(emptyList())
            val wsCount = wsFiles.size
            val wsBytes = wsFiles.sumOf { it.length() }
            val lastAt = stored?.lastSuccessAtMs ?: 0L
            val newMsgsSince = if (lastAt > 0L) runCatching {
                db.query("SELECT COUNT(*) FROM messages WHERE createdAt > ?", arrayOf(lastAt)).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L) else msgCount
            val mb = String.format(Locale.US, "%.1f", attBytes / (1024.0 * 1024.0))
            val wsMb = String.format(Locale.US, "%.1f", wsBytes / (1024.0 * 1024.0))
            overviewText = "数据与备份概览：当前有 ${convList.size} 个会话、$msgCount 条消息、$attCount 个附件（约 $mb MB）；工作区 $wsCount 个文件（约 $wsMb MB）尚未包含在聊天备份内；自上次已验证备份以来新增消息约 $newMsgsSince 条。"
            summarizeBackupHealth(BackupHealthState(stored, msgCount, attCount, wsFiles.size, System.currentTimeMillis())).fullText
        }
    }

    suspend fun copyUriToCache(uri: Uri, suffix: String): File {
        val picked = File(context.cacheDir, "picked-mig-${UUID.randomUUID()}$suffix")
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
                        if (total > 8L * 1024 * 1024 * 1024) throw IOException("文件超过 8 GiB 上限")
                        output.write(buf, 0, n)
                    }
                }
            }
        }
        return picked
    }

    suspend fun writeLocalToUri(file: File, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: context.contentResolver.openOutputStream(uri)
            ?: throw IOException("无法打开保存位置")
        out.use { output ->
            file.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            output.flush()
        }
        val writtenLen = runCatching {
            context.contentResolver.openInputStream(uri)?.use { s -> var n = 0L; val b = ByteArray(64 * 1024); while (true) { val r = s.read(b); if (r < 0) break; n += r }; n } ?: -1L
        }.getOrDefault(-2L)
        writtenLen == file.length()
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
        verifiedWsFile?.let { runCatching { it.delete() } }
        verifiedWsFile = null
        wsVerifyText = null
        verifiedFullFile?.let { runCatching { it.delete() } }
        verifiedFullFile = null
        fullVerifyText = null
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
                val subsetToPass = if (!convInit || selectedConvIds.size == convItems.size) null else selectedConvIds
                try {
                    val summary = withContext(Dispatchers.IO) {
                        exportChatBackupToStreams(
                            context = context, db = container.database, workTmpDir = work,
                            openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
                            openInput = { runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
                            encryptPassword = pwdChars,
                            healthStore = healthStore,
                            conversationIds = subsetToPass,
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

    fun launchChatExport() {
        if (encryptEnabled) {
            if (password.length < 8) { statusText = "密码长度至少 8 位，未开始导出。"; return }
            if (password != passwordConfirm) { statusText = "两次输入的密码不一致，未开始导出。"; return }
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val suffix = if (encryptEnabled) ".dalyoko.enc" else ".dalyoko"
        exportLauncher.launch("dalyoko-backup-$stamp$suffix")
    }

    val wsExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                val tmp = File(context.cacheDir, "ws-backup-${UUID.randomUUID()}.dalyoko-ws.zip")
                try {
                    val r = WorkspaceBackupEngine.exportWorkspaceBackup(tmp, formalWorkspaceDir)
                    if (r.ok) {
                        val okCopy = writeLocalToUri(tmp, uri)
                        statusText = if (okCopy) "工作区备份已保存到所选位置并通过校验（${r.fileCount} 个文件）。" else "工作区备份写入目标位置后长度不一致，请重试保存"
                    } else statusText = r.reason
                    healthRefresh++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    statusText = "工作区备份导出异常：${e.message ?: "未知错误"}"
                } finally {
                    runCatching { tmp.delete() }
                    busy = false
                }
            }
        }
    }

    val fullExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                val tmp = File(context.cacheDir, "full-mig-${UUID.randomUUID()}.dalyoko-full.zip")
                try {
                    val r = FullMigrationEngine.exportFullMigration(tmp, container.database, formalWorkspaceDir, container.settingsStore, context)
                    if (r.ok) {
                        val okCopy = writeLocalToUri(tmp, uri)
                        statusText = if (okCopy) "完整迁移包已保存并通过校验（${r.tableCount} 张表、${r.rowCount} 行、${r.workspaceFileCount} 个工作区文件；不含 API Key）。" else "完整迁移包写入目标位置后长度不一致，请重试"
                    } else statusText = r.reason
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    statusText = "完整迁移导出异常：${e.message ?: "未知错误"}"
                } finally {
                    runCatching { tmp.delete() }
                    busy = false
                }
            }
        }
    }

    val wsImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                var picked: File? = null
                try {
                    val p = copyUriToCache(uri, ".dalyoko-ws.zip")
                    picked = p
                    val v = WorkspaceBackupEngine.verifyWorkspaceBackup(p)
                    if (v.ok) {
                        verifiedWsFile = p; picked = null
                        wsVerifyText = "工作区备份校验通过：${v.fileCount} 个文件、共 ${v.totalBytes} 字节。点击下方按钮恢复到全新目录（绝不覆盖现有工作区）。"
                    } else {
                        wsVerifyText = "工作区备份校验未通过（未修改数据）：${v.reason}"
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    wsVerifyText = "工作区备份读取失败：${e.message ?: "未知错误"}"
                } finally {
                    picked?.delete()
                    busy = false
                }
            }
        }
    }

    val fullImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                var picked: File? = null
                try {
                    val p = copyUriToCache(uri, ".dalyoko-full.zip")
                    picked = p
                    val v = FullMigrationEngine.verifyFullMigration(p, container.database)
                    if (v.ok) {
                        verifiedFullFile = p; picked = null
                        fullVerifyText = "完整迁移包校验通过：${v.tableCount} 张表、${v.rowCount} 行、${v.workspaceFileCount} 个工作区文件。完整迁移只恢复到全新空库（当前库非空时安全拒绝覆盖）；下方也可在隔离全新内存库做迁移预演验证。"
                    } else {
                        fullVerifyText = "完整迁移包校验未通过（未修改数据）：${v.reason}"
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    fullVerifyText = "完整迁移包读取失败：${e.message ?: "未知错误"}"
                } finally {
                    picked?.delete()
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
                Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "绝不导出 API Key（不读取应用凭据库）。聊天正文与附件按原内容导出，若曾把密钥粘贴进聊天正文或附件仍可能随内容导出，请妥善保管文件。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("数据与备份状态", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                Text(overviewText, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !busy, onClick = { launchChatExport() }, modifier = Modifier.weight(1f)) { Text("立即备份") }
                    OutlinedButton(enabled = !busy, onClick = { importLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("检查备份") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            if (verifiedFile != null) statusText = "已选中校验通过的聊天备份，请在下方选择「合并到现有记录」或「恢复为独立副本」。"
                            else importLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("恢复数据") }
                }

                Text("第一层：聊天记录备份（.dalyoko，可选密码加密）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                TextButton(enabled = !busy, onClick = { showConvSelector = !showConvSelector }) {
                    Text(if (showConvSelector) "收起会话选择（已选 ${selectedConvIds.size}/${convItems.size}）" else "选择导出会话（默认全部 ${convItems.size} 个，可排除敏感会话）")
                }
                if (showConvSelector) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { selectedConvIds = convItems.map { it.id }.toSet() }) { Text("全选") }
                    }
                    convItems.take(60).forEach { conv ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            androidx.compose.material3.Checkbox(
                                checked = conv.id in selectedConvIds,
                                onCheckedChange = { checked ->
                                    selectedConvIds = if (checked) selectedConvIds + conv.id else selectedConvIds - conv.id
                                },
                            )
                            Text(conv.title.ifBlank { conv.id.take(12) }.take(36), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (convItems.size > 60) Text("仅列出前 60 个会话供勾选；未展开部分保持原选中状态。", style = MaterialTheme.typography.labelSmall)
                }
                OutlinedButton(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { launchChatExport() },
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

                Text("第二层：工作区文件备份（.dalyoko-ws.zip，保护实验报告等成果文件）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Text("导出正式工作区目录内全部文件与 SHA-256 清单；恢复只允许到全新目录，绝不覆盖任何现有文件。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        wsExportLauncher.launch("dalyoko-workspace-$stamp.dalyoko-ws.zip")
                    },
                ) { Text("导出工作区文件备份（.dalyoko-ws.zip）") }
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { wsImportLauncher.launch(arrayOf("*/*")) }) {
                    Text("检查工作区备份文件…")
                }
                wsVerifyText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                verifiedWsFile?.let { target ->
                    OutlinedButton(
                        enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                busy = true
                                try {
                                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                                    val dest = File(context.filesDir, "restored-workspaces/ws-$stamp")
                                    val r = WorkspaceBackupEngine.restoreWorkspaceBackup(target, dest)
                                    statusText = if (r.ok) "工作区已恢复到全新目录：${dest.absolutePath}（${r.fileCount} 个文件）" else r.reason
                                } finally { busy = false }
                            }
                        },
                    ) { Text("恢复已校验工作区到新目录") }
                }

                Text("第三层：换机完整迁移（.dalyoko-full.zip，含聊天/账本/工作区/白名单偏好，不含 API Key）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Text("包含 Room 全部用户表与工作区文件、非敏感偏好；API Key 不在迁移包内。恢复仅限全新空库与空工作区目录，恢复后非终态任务全部进入待确认，绝不自动重跑扣费。跨版本请改用第一层聊天备份。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        fullExportLauncher.launch("dalyoko-full-$stamp.dalyoko-full.zip")
                    },
                ) { Text("导出换机完整迁移包（.dalyoko-full.zip）") }
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { fullImportLauncher.launch(arrayOf("*/*")) }) {
                    Text("检查完整迁移包…")
                }
                fullVerifyText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                verifiedFullFile?.let { target ->
                    OutlinedButton(
                        enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                busy = true
                                val tmpDb = androidx.room.Room.inMemoryDatabaseBuilder(context, com.example.dalyoko.data.local.AppDatabase::class.java).build()
                                val tmpWs = File(context.cacheDir, "full-rehearsal-ws-${UUID.randomUUID()}")
                                try {
                                    val r = FullMigrationEngine.restoreFullMigration(target, tmpDb, tmpWs, container.settingsStore, applyPreferences = false)
                                    statusText = (if (r.ok) "临时空库恢复演练成功：" else "临时空库恢复演练未通过：") + r.reason
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (e: Exception) {
                                    statusText = "临时空库演练异常：${e.message ?: "未知错误"}"
                                } finally {
                                    runCatching { tmpDb.close() }
                                    runCatching { tmpWs.deleteRecursively() }
                                    busy = false
                                }
                            }
                        },
                    ) { Text("在临时空库演练完整迁移恢复（不影响当前库）") }
                    OutlinedButton(
                        enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                busy = true
                                try {
                                    val destWs = File(context.filesDir, "workspace-full-migrated-${UUID.randomUUID().toString().take(8)}")
                                    val r = FullMigrationEngine.restoreFullMigration(target, container.database, destWs, container.settingsStore)
                                    partialPrefRetryFile = if (r.status == com.example.dalyoko.data.backup.FullMigrationStatus.PARTIAL_PREFERENCES_FAILED) target else null
                                    statusText = if (r.ok) r.reason else r.reason
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (e: Exception) {
                                    statusText = "完整迁移恢复异常：${e.message ?: "未知错误"}"
                                } finally { busy = false }
                            }
                        },
                    ) { Text("恢复到当前库（仅当前库完全为空时允许）") }
                    partialPrefRetryFile?.let { pf ->
                        OutlinedButton(
                            enabled = !busy, modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    try {
                                        val rr = FullMigrationEngine.retryFullMigrationPreferences(pf, container.database, container.settingsStore)
                                        if (rr.ok) partialPrefRetryFile = null
                                        statusText = rr.reason
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (e: Exception) {
                                        statusText = "偏好重试异常（未改动库与文件）：${e.message ?: "未知错误"}"
                                    } finally { busy = false }
                                }
                            },
                        ) { Text("仅重试写入白名单偏好（不改动已导入的库与文件）") }
                    }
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
