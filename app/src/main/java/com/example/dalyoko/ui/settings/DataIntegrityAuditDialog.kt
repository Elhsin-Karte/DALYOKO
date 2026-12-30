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
    var deepHashCheck by remember { mutableStateOf(true) }
    var showMaintenanceConfirm by remember { mutableStateOf(false) }
    var maintenanceBusy by remember { mutableStateOf(false) }
    var maintenanceMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(runTick, deepHashCheck) {
        loading = true
        error = null
        try {
            val r = withContext(Dispatchers.IO) { DataIntegrityAudit(container.database).runAudit(deepSnapshotHashCheck = deepHashCheck) }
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
                TextButton(onClick = { deepHashCheck = !deepHashCheck }, enabled = !loading) {
                    Text(if (deepHashCheck) "当前：深度自检（含快照字节哈希）· 点击切换快速自检" else "当前：快速自检（仅结构）· 点击切换深度哈希自检")
                }
                report?.let { r ->
                    val passCount = r.results.count { it.severity == AuditSeverities.PASS }
                    Text(
                        if (passCount == r.results.size) "${r.results.size} 项检查全部通过 ✓" else "${r.results.size} 项中 $passCount 项正常，${r.results.size - passCount} 项需关注",
                        fontWeight = FontWeight.Bold,
                        color = if (passCount == r.results.size) com.example.dalyoko.ui.statusSuccessColor() else com.example.dalyoko.ui.statusWarningColor(),
                    )
                    Text(
                        "一致性读事务完成 · 自检时活跃任务 ${r.activeTasksDuringAudit} · 耗时 ${r.finishedAt - r.startedAt} ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    r.results.forEach { item ->
                        val color = when (item.severity) {
                            AuditSeverities.PASS -> com.example.dalyoko.ui.statusSuccessColor()
                            AuditSeverities.WARN -> com.example.dalyoko.ui.statusWarningColor()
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { runTick++ }, enabled = !loading && !maintenanceBusy) { Text("重新只读检查") }
                        TextButton(onClick = { showMaintenanceConfirm = true }, enabled = !loading && !maintenanceBusy) {
                            Text("执行安全对账（需确认）", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                maintenanceMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            }
        },
    )

    if (showMaintenanceConfirm) {
        AlertDialog(
            onDismissRequest = { if (!maintenanceBusy) showMaintenanceConfirm = false },
            title = { Text("确认执行安全对账？") },
            confirmButton = {
                TextButton(
                    enabled = !maintenanceBusy,
                    onClick = {
                        maintenanceBusy = true
                        scope.launch {
                            try {
                                val (budgetCnt, opsCnt) = withContext(Dispatchers.IO) {
                                    com.example.dalyoko.harness.performConfirmedMaintenance(container.database, container.budgetGate)
                                }
                                maintenanceMsg = "已完成安全对账：$budgetCnt 条非在飞死预算预留转「待核对」（预算占用保留，未清零扣费），$opsCnt 条文件写操作按哈希完成状态对账；未改动任何消息、未修改任何文件内容、未调用任何模型。"
                                runTick++
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                maintenanceMsg = "安全对账未完成：${e.message ?: "未知异常"}"
                            } finally {
                                maintenanceBusy = false
                                showMaintenanceConfirm = false
                            }
                        }
                    },
                ) { Text(if (maintenanceBusy) "执行中…" else "确认执行") }
            },
            dismissButton = {
                TextButton(onClick = { showMaintenanceConfirm = false }, enabled = !maintenanceBusy) { Text("取消") }
            },
            text = {
                Text(
                    "此操作只执行两项已有的安全对账（不会删除聊天、不会自动改写或删除工作区文件、不会调用模型）：\n\n" +
                        "1. 将「非当前在飞请求」的残留预算预留转为「待核对」，预算占用继续保留，绝不提前结算或清零；\n" +
                        "2. 对未完结的文件写操作按当前文件哈希核对状态（只读文件判断状态，不写文件内容）。",
                )
            },
        )
    }
}
