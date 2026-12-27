package com.example.dalyoko.ui.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Resolves a durable run-output file strictly inside its recorded run-output directory.
 * NEVER falls back to app/demo workspace files with the same relative name.
 */
fun resolveDurableRunOutput(context: Context, workspaceId: String, relativePath: String): File? {
    if (!workspaceId.startsWith("run-outputs/")) return null
    return runCatching {
        val baseDir = File(context.filesDir, workspaceId).canonicalFile
        val f = File(baseDir, relativePath).canonicalFile
        if (f.parentFile != baseDir && !f.path.startsWith(baseDir.path + File.separator)) return null
        f
    }.getOrNull()
}

@Composable
fun RunOutputDurableCard(
    workspaceId: String,
    relativePath: String,
    sizeBytes: Long,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val target = remember(workspaceId, relativePath) { resolveDurableRunOutput(context, workspaceId, relativePath) }
    val exists = target?.let { runCatching { it.isFile }.getOrDefault(false) } == true
    var preview by remember { mutableStateOf<String?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && target != null && exists) {
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        target.inputStream().use { it.copyTo(out) }
                    } ?: error("无法打开目标位置")
                    true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, if (ok) "已另存到所选位置" else "另存失败：文件不可用", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.small,
    ) {
        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(relativePath, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(target?.absolutePath ?: "(非法路径)", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!exists) {
                Text("产物持久副本不可用（已删除或丢失），不会打开同名工作区原件", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
            } else {
                Text("大小 ${target!!.length()} 字节（原索引 $sizeBytes）", style = MaterialTheme.typography.labelSmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    onClick = {
                        val f = target
                        if (f == null || !f.isFile) {
                            Toast.makeText(context, "文件不可用，未打开任何同名原件", Toast.LENGTH_LONG).show()
                            return@TextButton
                        }
                        runCatching {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "text/plain")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(Intent.createChooser(intent, "打开方式：${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { Toast.makeText(context, "打开失败：${it.message}", Toast.LENGTH_LONG).show() }
                    },
                    enabled = exists,
                ) { Text("直接打开", style = MaterialTheme.typography.labelSmall) }
                TextButton(
                    onClick = {
                        val f = target
                        if (f == null || !f.isFile) return@TextButton
                        scope.launch(Dispatchers.IO) {
                            val text = runCatching { f.readText(Charsets.UTF_8).take(6000) }.getOrElse { "预览不可用：${it.message}" }
                            withContext(Dispatchers.Main) { preview = text }
                        }
                    },
                    enabled = exists,
                ) { Text("预览", style = MaterialTheme.typography.labelSmall) }
                TextButton(
                    onClick = { saveLauncher.launch(relativePath.substringAfterLast('/')) },
                    enabled = exists,
                ) { Text("另存", style = MaterialTheme.typography.labelSmall) }
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("path", target?.absolutePath ?: ""))
                        Toast.makeText(context, "已复制路径", Toast.LENGTH_SHORT).show()
                    },
                ) { Text("复制路径", style = MaterialTheme.typography.labelSmall) }
            }
        }
    }

    preview?.let { content ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("预览 · $relativePath", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = { Column(Modifier.heightIn(max = 380.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())) { Text(content, style = MaterialTheme.typography.bodySmall) } },
            confirmButton = { TextButton(onClick = { preview = null }) { Text("关闭预览") } },
        )
    }
}
