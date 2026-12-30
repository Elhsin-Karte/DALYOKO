package com.example.dalyoko.ui.files

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.studio.LocalOpenInStudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import androidx.compose.material3.minimumInteractiveComponentSize

data class WorkspaceFileLocation(
    val demo: Boolean,
    val relativePath: String,
    val fullPath: String,
    val exists: Boolean,
) {
    val fileName: String get() = relativePath.substringAfterLast('/')
}

private fun workspaceFor(demo: Boolean): WorkspaceFiles =
    if (demo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()

fun resolveWorkspaceFileLocation(relativePath: String, preferDemo: Boolean = false): WorkspaceFileLocation? {
    val order = if (preferDemo) listOf(true, false) else listOf(false, true)
    var fallback: WorkspaceFileLocation? = null
    for (demo in order) {
        val ws = try {
            workspaceFor(demo)
        } catch (_: Exception) {
            continue
        }
        val file = try {
            ws.resolve(relativePath)
        } catch (_: Exception) {
            continue
        }
        if (file.isDirectory) continue
        val rel = try {
            ws.relativePath(file)
        } catch (_: Exception) {
            relativePath
        }
        val loc = WorkspaceFileLocation(demo, rel, file.absolutePath, file.isFile)
        if (file.isFile) return loc
        if (fallback == null) fallback = loc
    }
    return fallback
}

private fun mimeTypeForFile(file: File): String {
    val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
    if (ext.isNotEmpty()) {
        val fromMap = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (!fromMap.isNullOrBlank() && fromMap != "application/octet-stream") {
            return if (fromMap == "text/markdown") "text/plain" else fromMap
        }
        if (ext in setOf("txt", "md", "markdown", "log", "json", "csv", "xml", "html", "htm", "yaml", "yml", "toml", "ini", "sql", "py", "kt", "js", "ts", "sh")) {
            return when (ext) {
                "html", "htm" -> "text/html"
                "csv" -> "text/csv"
                else -> "text/plain"
            }
        }
    }
    return "application/octet-stream"
}

object WorkspaceFileActions {
    private fun requireExistingFile(context: Context, relativePath: String, preferDemo: Boolean): File? {
        val loc = runCatching { resolveWorkspaceFileLocation(relativePath, preferDemo) }.getOrNull()
        if (loc == null || !loc.exists) {
            Toast.makeText(context, "文件不存在或已被移动/回滚：$relativePath", Toast.LENGTH_LONG).show()
            return null
        }
        return File(loc.fullPath)
    }

    private fun viewIntent(context: Context, file: File, mime: String): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun open(context: Context, relativePath: String, preferDemo: Boolean = false) {
        val file = requireExistingFile(context, relativePath, preferDemo) ?: return
        val mime = mimeTypeForFile(file)
        try {
            context.startActivity(viewIntent(context, file, mime))
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(
                    Intent.createChooser(viewIntent(context, file, "*/*"), "打开方式：${file.name}")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: Exception) {
                Toast.makeText(context, "没有可打开此文件的应用，可先安装文本编辑器后重试。", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "打开失败：${e.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    fun openWith(context: Context, relativePath: String, preferDemo: Boolean = false) {
        val file = requireExistingFile(context, relativePath, preferDemo) ?: return
        val mime = mimeTypeForFile(file)
        try {
            val chooser = Intent.createChooser(viewIntent(context, file, mime), "打开方式：${file.name}").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(
                    Intent.createChooser(viewIntent(context, file, "*/*"), "打开方式：${file.name}")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: Exception) {
                Toast.makeText(context, "没有可用的打开方式：${e.message ?: "未安装可处理该格式的应用"}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "打开方式启动失败：${e.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    fun share(context: Context, relativePath: String, preferDemo: Boolean = false) {
        val file = requireExistingFile(context, relativePath, preferDemo) ?: return
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = mimeTypeForFile(file)
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(share, "分享/保存文件").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(context, "分享失败：${e.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    fun copyPath(context: Context, relativePath: String, preferDemo: Boolean = false) {
        val loc = resolveWorkspaceFileLocation(relativePath, preferDemo)
        val text = loc?.fullPath ?: relativePath
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("文件路径", text))
        Toast.makeText(context, "已复制文件路径", Toast.LENGTH_SHORT).show()
    }

    suspend fun saveToUri(context: Context, relativePath: String, preferDemo: Boolean, uri: Uri): Result<Long> =
        withContext(Dispatchers.IO) {
            runCatching {
                val loc = resolveWorkspaceFileLocation(relativePath, preferDemo)
                if (loc == null || !loc.exists) throw IllegalStateException("文件不存在或已被移动/回滚")
                val file = File(loc.fullPath)
                val out = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("无法写入所选位置")
                file.inputStream().use { input -> out.use { output -> input.copyTo(output) } }
                file.length()
            }
        }

    fun openWorkspaceLink(context: Context, url: String) {
        val rel = extractWorkspaceRelativeLink(url)
        if (rel == null) {
            Toast.makeText(context, "不是有效的工作区文件链接", Toast.LENGTH_SHORT).show()
            return
        }
        open(context, rel, preferDemo = false)
    }
}

@Composable
private fun LinkText(text: String, style: TextStyle = MaterialTheme.typography.labelMedium, onClick: () -> Unit) {
    Text(
        text = text,
        style = style,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.heightIn(min = 48.dp).clickable(onClick = onClick),
    )
}

@Composable
fun WorkspaceOpenWithDialog(
    relativePath: String,
    preferDemo: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val location = remember(relativePath, preferDemo) {
        runCatching { resolveWorkspaceFileLocation(relativePath, preferDemo) }.getOrNull()
    }
    val rel = location?.relativePath ?: relativePath
    val fullPath = location?.fullPath ?: relativePath
    val scope = rememberCoroutineScope()
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(mimeTypeForFile(File(rel))),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = WorkspaceFileActions.saveToUri(context, rel, preferDemo, uri)
                val msg = result.fold(
                    onSuccess = { "已另存到所选位置（$it 字节）" },
                    onFailure = { "另存失败：${it.message ?: "未知错误"}" },
                )
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
    var loadPreview by rememberSaveable(relativePath) { mutableStateOf(false) }
    var previewText by remember(relativePath) { mutableStateOf<String?>(null) }
    var previewError by remember(relativePath) { mutableStateOf<String?>(null) }
    var previewLoading by remember(relativePath) { mutableStateOf(false) }

    LaunchedEffect(relativePath, preferDemo, loadPreview) {
        if (!loadPreview) return@LaunchedEffect
        previewLoading = true
        previewError = null
        try {
            val loc = resolveWorkspaceFileLocation(relativePath, preferDemo)
            if (loc == null || !loc.exists) {
                previewError = "文件不存在或已被移动/回滚。"
            } else {
                val ws = if (loc.demo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
                val read = withContext(Dispatchers.IO) {
                    ws.readText(loc.relativePath, 32_768)
                }
                if (read.binary) {
                    previewError = "这是二进制文件，请在下方选择外部应用或分享后打开。"
                } else {
                    previewText = read.text + if (read.truncated) "\n…（仅预览前 32 KiB）" else ""
                }
            }
        } catch (e: Exception) {
            previewError = "读取失败：${e.message ?: "未知错误"}"
        } finally {
            previewLoading = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("打开方式 · ${location?.fileName ?: rel.substringAfterLast('/')}") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("相对路径：$rel", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("完整路径：$fullPath", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = if (loadPreview) "▾ 收起 App 内文本预览" else "▸ 在 App 内直接预览文本（无需安装其他应用）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    modifier = Modifier.heightIn(min = 48.dp).clickable { loadPreview = !loadPreview },
                )
                if (loadPreview) {
                    when {
                        previewLoading -> Text("正在读取文件…", style = MaterialTheme.typography.bodySmall)
                        previewError != null -> Text(previewError.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        previewText != null -> Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(
                                text = previewText.orEmpty().ifEmpty { "（空文件）" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                }
                LinkText("选择外部应用打开（系统选择器）", MaterialTheme.typography.bodyMedium) {
                    onDismiss()
                    WorkspaceFileActions.openWith(context, rel, preferDemo)
                }
                LinkText("另存为…（选 Download 目录或任意文件夹）", MaterialTheme.typography.bodyMedium) {
                    if (location?.exists == true) saveLauncher.launch(rel.substringAfterLast('/'))
                    else Toast.makeText(context, "文件不存在，无法另存", Toast.LENGTH_SHORT).show()
                }
                LinkText("分享文件", MaterialTheme.typography.bodyMedium) {
                    onDismiss()
                    WorkspaceFileActions.share(context, rel, preferDemo)
                }
                LinkText("复制完整路径", MaterialTheme.typography.bodyMedium) {
                    WorkspaceFileActions.copyPath(context, rel, preferDemo)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
fun WorkspaceFileLinkCard(
    relativePath: String,
    modifier: Modifier = Modifier,
    preferDemo: Boolean = false,
    sizeBytes: Long? = null,
) {
    val context = LocalContext.current
    val location = remember(relativePath, preferDemo) {
        runCatching { resolveWorkspaceFileLocation(relativePath, preferDemo) }.getOrNull()
    }
    val rel = location?.relativePath ?: relativePath
    val fullPath = location?.fullPath ?: relativePath
    val exists = remember(fullPath) { runCatching { File(fullPath).isFile }.getOrDefault(false) }
    val scope = rememberCoroutineScope()
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(mimeTypeForFile(File(rel))),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = WorkspaceFileActions.saveToUri(context, rel, preferDemo, uri)
                val msg = result.fold(
                    onSuccess = { "已另存到所选位置（$it 字节）" },
                    onFailure = { "另存失败：${it.message ?: "未知错误"}" },
                )
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
    var showOpenWith by remember { mutableStateOf(false) }
    if (showOpenWith) {
        WorkspaceOpenWithDialog(relativePath = rel, preferDemo = preferDemo, onDismiss = { showOpenWith = false })
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    Icons.Outlined.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = location?.fileName ?: rel.substringAfterLast('/'),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable { WorkspaceFileActions.open(context, rel, preferDemo) },
                )
                if (sizeBytes != null) {
                    Text("${sizeBytes} B", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text("工作区相对路径：$rel", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("完整路径：$fullPath", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!exists) {
                Text("提示：文件当前不在磁盘上（可能已回滚或删除）。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            val openInStudio = LocalOpenInStudio.current
            val canEditInStudio = rel.endsWith(".md", true) || rel.endsWith(".markdown", true) || rel.endsWith(".txt", true) || rel.endsWith(".docx", true)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                LinkText("打开") { WorkspaceFileActions.open(context, rel, preferDemo) }
                LinkText("打开方式") { showOpenWith = true }
                LinkText("另存为") {
                    if (exists) saveLauncher.launch(rel.substringAfterLast('/'))
                    else Toast.makeText(context, "文件不存在，无法另存", Toast.LENGTH_SHORT).show()
                }
                if (openInStudio != null && canEditInStudio) {
                    LinkText("编辑") {
                        openInStudio((if (location?.demo == true) "demo:" else "") + rel)
                    }
                }
                LinkText("分享") { WorkspaceFileActions.share(context, rel, preferDemo) }
                LinkText("复制路径") { WorkspaceFileActions.copyPath(context, rel, preferDemo) }
            }
        }
    }
}
