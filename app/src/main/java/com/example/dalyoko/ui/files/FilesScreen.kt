package com.example.dalyoko.ui.files

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.WorkspaceEntry
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.harness.WorkspacePreview
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable

const val FILES_ROUTE = "files"

/**
 * Workspace file manager.
 *
 * - SAF (`ACTION_OPEN_DOCUMENT`) imports files into the current workspace directory.
 * - Tapping a file opens a bounded, text-only preview (no HTML/WebView rendering).
 * - Export uses SAF (`ACTION_CREATE_DOCUMENT`); share uses a FileProvider URI.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("UNUSED_PARAMETER")
@Composable
fun FilesScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var currentDir by rememberSaveable { mutableStateOf(".") }
    var entries by remember { mutableStateOf<List<WorkspaceEntry>>(emptyList()) }
    var listingTruncated by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var listingError by remember { mutableStateOf<String?>(null) }
    var refreshToken by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }

    var preview by remember { mutableStateOf<WorkspacePreview?>(null) }
    var previewPath by remember { mutableStateOf<String?>(null) }
    var openWithDialogPath by remember { mutableStateOf<String?>(null) }
    var previewName by remember { mutableStateOf("") }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewLoading by remember { mutableStateOf(false) }

    var pendingExportPath by rememberSaveable { mutableStateOf<String?>(null) }

    fun showMessage(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    fun closePreview() {
        previewPath = null
        preview = null
        previewError = null
        previewLoading = false
    }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val targetDir = currentDir
            busy = true
            scope.launch {
                try {
                    val result = runCatchingIo {
                        withContext(Dispatchers.IO) {
                            val workspace = WorkspaceFiles.appWorkspace()
                            val displayName = resolveDisplayName(context, uri)
                            val input = context.contentResolver.openInputStream(uri)
                                ?: throw IllegalStateException("无法读取所选文件")
                            input.use { stream ->
                                workspace.importStream(targetDir, displayName, stream)
                            }
                        }
                    }
                    result.onSuccess { entry ->
                        refreshToken += 1
                        showMessage("已导入 ${entry.name}")
                    }.onFailure { error ->
                        showMessage("导入失败：${error.message ?: "未知错误"}")
                    }
                } finally {
                    busy = false
                }
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val path = pendingExportPath
        pendingExportPath = null
        if (uri != null && path != null) {
            busy = true
            scope.launch {
                try {
                    val result = runCatchingIo {
                        withContext(Dispatchers.IO) {
                            val workspace = WorkspaceFiles.appWorkspace()
                            val output = context.contentResolver.openOutputStream(uri)
                                ?: throw IllegalStateException("无法写入所选位置")
                            output.use { stream -> workspace.copyTo(path, stream) }
                        }
                    }
                    result.onSuccess {
                        showMessage("已导出到所选位置")
                    }.onFailure { error ->
                        showMessage("导出失败：${error.message ?: "未知错误"}")
                    }
                } finally {
                    busy = false
                }
            }
        }
    }

    fun openPreview(entry: WorkspaceEntry) {
        val path = entry.relativePath
        previewPath = path
        previewName = entry.name
        preview = null
        previewError = null
        previewLoading = true
        scope.launch {
            val result = runCatchingIo {
                withContext(Dispatchers.IO) { WorkspaceFiles.appWorkspace().readText(path) }
            }
            if (previewPath == path) {
                previewLoading = false
                result.onSuccess { read ->
                    preview = read
                    previewError = null
                }.onFailure { error ->
                    preview = null
                    previewError = error.message ?: "无法读取文件"
                }
            }
        }
    }

    fun shareFile(path: String, name: String) {
        try {
            val workspace = WorkspaceFiles.appWorkspace()
            val file = workspace.resolve(path)
            if (!file.isFile) throw IllegalStateException("文件不存在")
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val mimeType = context.contentResolver.getType(uri) ?: mimeTypeFor(name)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(share, "分享文件").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (failure: ActivityNotFoundException) {
            showMessage("没有可用的分享目标")
        } catch (failure: Throwable) {
            showMessage("分享失败：${failure.message ?: "未知错误"}")
        }
    }

    fun requestExport(path: String, name: String) {
        pendingExportPath = path
        exportLauncher.launch(name)
    }

    // Re-list whenever the directory or refresh token changes. Cancellation is
    // rethrown by runCatchingIo so a stale listing can never win a race.
    LaunchedEffect(currentDir, refreshToken) {
        loading = true
        listingError = null
        val dir = currentDir
        val result = runCatchingIo {
            withContext(Dispatchers.IO) { WorkspaceFiles.appWorkspace().list(dir) }
        }
        if (currentDir == dir) {
            result.onSuccess { listing ->
                entries = listing.entries
                listingTruncated = listing.truncated
                listingError = null
            }.onFailure { error ->
                entries = emptyList()
                listingTruncated = false
                listingError = error.message ?: "无法读取工作区"
            }
            loading = false
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("工作区文件") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .size(22.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        IconButton(
                            onClick = { refreshToken += 1 },
                            enabled = !loading,
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "刷新")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (currentDir != ".") {
                    IconButton(
                        onClick = { currentDir = parentDirectory(currentDir) },
                        enabled = !busy,
                    ) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "上级目录")
                    }
                }
                Text(
                    text = if (currentDir == ".") "工作区" else "工作区 / $currentDir",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { importPicker.launch(arrayOf("*/*")) },
                    enabled = !busy,
                ) {
                    Icon(
                        Icons.Outlined.FileOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.size(6.dp))
                    Text("导入")
                }
            }
            HorizontalDivider()

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    loading -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }

                    listingError != null -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("无法读取工作区", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = listingError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        TextButton(onClick = { refreshToken += 1 }) {
                            Text("重试")
                        }
                    }

                    entries.isEmpty() -> Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            Icons.Outlined.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "工作区还是空的",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                        Text(
                            text = "点击“导入”从手机选择文件，或让助手用 files_write 在工作区里创建文件。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }

                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(entries, key = { it.relativePath }) { entry ->
                            WorkspaceFileRow(
                                entry = entry,
                                onOpen = {
                                    if (entry.isDirectory) {
                                        currentDir = entry.relativePath
                                    } else {
                                        openPreview(entry)
                                    }
                                },
                                onShare = { shareFile(entry.relativePath, entry.name) },
                                onExport = { requestExport(entry.relativePath, entry.name) },
                                onOpenWith = { openWithDialogPath = entry.relativePath },
                            )
                        }
                        if (listingTruncated) {
                            item {
                                Text(
                                    text = "仅显示前 ${WorkspaceFiles.MAX_LIST_ENTRIES} 项，更多条目已省略。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val shownPreviewPath = previewPath
    if (shownPreviewPath != null) {
        val shownPreview = preview
        AlertDialog(
            onDismissRequest = { closePreview() },
            title = {
                Text(
                    text = previewName,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val fullPath = runCatching {
                        WorkspaceFiles.appWorkspace().resolve(shownPreviewPath).absolutePath
                    }.getOrDefault(shownPreviewPath)
                    Text("完整路径：$fullPath", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    when {
                        previewLoading -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text("正在读取…", style = MaterialTheme.typography.bodySmall)
                        }

                        previewError != null -> Text(
                            text = "无法预览：${previewError.orEmpty()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )

                        shownPreview != null -> {
                            Text(
                                text = buildString {
                                    append(formatBytes(shownPreview.sizeBytes))
                                    if (shownPreview.truncated) {
                                        append(" · 仅预览前 ${WorkspaceFiles.MAX_READ_BYTES / 1024} KiB")
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (shownPreview.binary) {
                                Text(
                                    text = "这是二进制文件，不提供文本预览。可以导出或分享后交给其他应用打开。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            } else {
                                Text(
                                    text = shownPreview.text.ifEmpty { "（空文件）" },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { WorkspaceFileActions.open(context, shownPreviewPath) }) {
                        Text("打开")
                    }
                    TextButton(onClick = { val p = shownPreviewPath; closePreview(); openWithDialogPath = p }) {
                        Text("打开方式")
                    }
                    TextButton(onClick = { shareFile(shownPreviewPath, previewName) }) {
                        Text("分享")
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { requestExport(shownPreviewPath, previewName) }) {
                        Text("导出")
                    }
                    TextButton(onClick = { closePreview() }) {
                        Text("关闭")
                    }
                }
            },
        )
    }
    openWithDialogPath?.let { target ->
        WorkspaceOpenWithDialog(relativePath = target, preferDemo = false, onDismiss = { openWithDialogPath = null })
    }
}

@Composable
private fun WorkspaceFileRow(
    entry: WorkspaceEntry,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onExport: () -> Unit,
    onOpenWith: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (entry.isDirectory) {
                Icons.Outlined.Folder
            } else {
                Icons.Outlined.InsertDriveFile
            },
            contentDescription = null,
            tint = if (entry.isDirectory) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (entry.isDirectory) {
                    "文件夹"
                } else {
                    "${formatBytes(entry.sizeBytes)} · ${formatTime(entry.lastModified)}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!entry.isDirectory) {
            IconButton(onClick = onOpenWith) {
                Icon(Icons.Outlined.FileOpen, contentDescription = "打开方式 ${entry.name}")
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Outlined.Share, contentDescription = "分享 ${entry.name}")
            }
            IconButton(onClick = onExport) {
                Icon(Icons.Outlined.Download, contentDescription = "导出 ${entry.name}")
            }
        }
    }
}

private fun parentDirectory(path: String): String =
    if (!path.contains('/')) "." else path.substringBeforeLast('/').ifEmpty { "." }

private fun mimeTypeFor(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.US)
    if (extension.isEmpty()) return "application/octet-stream"
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        ?: "application/octet-stream"
}

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    val queried = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()
    return queried?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1_024L -> "$bytes B"
    bytes < 1_024L * 1_024L -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1_024.0)
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1_024.0 * 1_024.0))
}

private val fileTimeFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
}

private fun formatTime(timestamp: Long): String =
    if (timestamp <= 0L) {
        "—"
    } else {
        fileTimeFormatThreadLocal.get()!!.format(Date(timestamp))
    }

/**
 * Like `runCatching`, but cancellation is rethrown so cancelled screen work cannot
 * overwrite newer state or show a toast after leaving the screen.
 */
private suspend fun <T> runCatchingIo(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        Result.failure(error)
    }
