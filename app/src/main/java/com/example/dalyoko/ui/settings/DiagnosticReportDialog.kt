package com.example.dalyoko.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.collectDiagnosticReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DiagnosticReportDialog(container: AppContainer, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        try {
            val loaded = withContext(Dispatchers.IO) { collectDiagnosticReport(context, container.database) }
            report = loaded
            android.util.Log.d("DiagReport", "loaded len=${loaded.length} hasDb=${loaded.contains("数据库版本")}")
        } catch (t: Throwable) {
            android.util.Log.e("DiagReport", "collect failed", t)
            report = "诊断报告生成失败（已脱敏，不含聊天正文）：${t.javaClass.simpleName}。请重试或稍后关闭重开。"
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("脱敏诊断报告（预览后由你决定分享）") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("默认排除 API Key、请求鉴权头、聊天正文、附件内容、完整系统提示与私人文件路径。不会自动上传；只有点下方复制才会写入系统剪贴板。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    report ?: "正在生成脱敏报告…",
                    modifier = Modifier.testTag("diagnostic-report-preview"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                if (copied) Text("已复制到系统剪贴板。", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val text = report ?: return@TextButton
                scope.launch {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("DALYOKO 脱敏诊断报告", text))
                    copied = true
                    Toast.makeText(context, "已复制脱敏报告到剪贴板", Toast.LENGTH_SHORT).show()
                }
            }, enabled = report != null) { Text("复制到剪贴板") }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("关闭") }
        },
    )
}
