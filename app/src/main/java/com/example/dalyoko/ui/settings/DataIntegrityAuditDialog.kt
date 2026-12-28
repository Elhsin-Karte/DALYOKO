package com.example.dalyoko.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.AuditSeverities
import com.example.dalyoko.harness.DataIntegrityAudit
import com.example.dalyoko.harness.DataIntegrityAuditReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DataIntegrityAuditDialog(container: AppContainer, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var report by remember { mutableStateOf<DataIntegrityAuditReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var runTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(runTick) {
        loading = true
        error = null
        try {
            val r = withContext(Dispatchers.IO) { DataIntegrityAudit(container.database).runAudit() }
            report = r
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            error = e.message ?: "自检执行失败"
        } finally {
            loading = false
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("数据完整性自检（只读）", fontWeight = FontWeight.Bold) },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val curReport = report
                if (curReport != null) {
                    TextButton(onClick = {
                        runCatching {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("DALYOKO 自检报告", curReport.toPlainText()))
                            Toast.makeText(context, "自检报告已复制到剪贴板", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("复制报告") }
                }
                TextButton(onClick = onClose) { Text("关闭") }
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "本自检仅执行只读检查，未修改任何数据库记录或文件。发现问题时不会自动修复，修复操作需由你在对应功能页面确认后执行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator()
                        Text("正在执行只读检查…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                error?.let { Text("检查失败：$it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                report?.let { r ->
                    val passCount = r.results.count { it.severity == AuditSeverities.PASS }
                    Text(
                        if (passCount == r.results.size) "7 项检查全部通过 ✓" else "7 项中 $passCount 项正常，${r.results.size - passCount} 项需关注",
                        fontWeight = FontWeight.Bold,
                        color = if (passCount == r.results.size) Color(0xFF1B7A3D) else Color(0xFFB26A00),
                    )
                    r.results.forEach { item ->
                        val color = when (item.severity) {
                            AuditSeverities.PASS -> Color(0xFF1B7A3D)
                            AuditSeverities.WARN -> Color(0xFFB26A00)
                            else -> MaterialTheme.colorScheme.error
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    Text(item.severity, color = color, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
                                }
                                Text(item.summary, style = MaterialTheme.typography.bodySmall)
                                if (item.detail.isNotBlank()) {
                                    Text(item.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    TextButton(onClick = { runTick++ }, enabled = !loading) { Text("重新只读检查") }
                }
            }
        },
    )
}
