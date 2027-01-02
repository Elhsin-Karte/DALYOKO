package com.example.dalyoko.ui.settings

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.dalyoko.AppBuildInfo
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.ToolCatalog
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.ui.ApiSettingsSection
import com.example.dalyoko.versionDisplayLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val viewModel: SettingsViewModel = viewModel(factory = SettingsViewModel.factory(container))
    val defaultModel by viewModel.defaultModel.collectAsStateWithLifecycle()
    val disabledTools by viewModel.disabledTools.collectAsStateWithLifecycle()
    val demoMode by container.settingsStore.demoModeEnabled.collectAsStateWithLifecycle(initialValue = false)
    val demoIds by container.settingsStore.demoConversationIds.collectAsStateWithLifecycle(initialValue = emptySet())
    val contextWindowTokens by container.settingsStore.contextWindowTokens.collectAsStateWithLifecycle(initialValue = 128_000)
    val prewarmEnabled by container.settingsStore.prewarmSummaryEnabled.collectAsStateWithLifecycle(initialValue = false)
    val subagentEnabled by container.settingsStore.subagentEnabled.collectAsStateWithLifecycle(initialValue = false)
    val proUiMode by container.settingsStore.proUiModeEnabled.collectAsStateWithLifecycle(initialValue = false)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showIntegrityAudit by remember { mutableStateOf(false) }
    var showBackupRestore by remember { mutableStateOf(false) }
    var showDiagnostic by remember { mutableStateOf(false) }
    val versionLines = remember { versionDisplayLines(AppBuildInfo.fromContext(context)) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") } },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("专业模式", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (proUiMode) "已开启：显示工具管理、压缩参数与数据审计等高级选项。" else "默认基础模式：只保留常用连接、费用、备份与排障入口。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = proUiMode, onCheckedChange = { scope.launch { container.settingsStore.setProUiModeEnabled(it) } })
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val privacySecure by container.settingsStore.privacySecureScreenEnabled.collectAsStateWithLifecycle(initialValue = false)
                    Text("隐私模式（禁止截屏与最近任务预览）", style = MaterialTheme.typography.bodyLarge)
                    Text("开启后系统会对本应用窗口设置 FLAG_SECURE：系统最近任务卡片不显示聊天内容，也无法截屏/录屏本应用。默认关闭，由你主动选择开启。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Switch(checked = privacySecure, onCheckedChange = { scope.launch { container.settingsStore.setPrivacySecureScreenEnabled(it) } })
                }
            }

            Text("工具审核档位（Qoder 式三档 + 跟随模式）", style = MaterialTheme.typography.titleMedium)
            Text("默认「跟随权限模式」完全保持原有权限模式行为；三档模式下按操作风险决定是否询问，切换档位会递增策略版本使未决旧审批失效（需处于任务模式以暴露写入/终端工具）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val approvalProfile by container.settingsStore.toolApprovalProfile.collectAsStateWithLifecycle(initialValue = "follow_mode")
            val profileOptions = listOf(
                Triple("follow_mode", "跟随权限模式（默认）", "按当前权限模式执行：询问模式逐次确认写入，自动编辑模式自动放行工作区文件写入。"),
                Triple("ask_all", "询问审批", "执行命令、修改文件或访问网络前始终询问（只读操作除外）。"),
                Triple("smart_auto", "自动审批", "仅在检测到潜在风险时询问：工作区文件写入/编辑/导出自动执行；终端命令、联网、跨应用设备操作仍需确认。"),
                Triple("full_access", "完全访问", "不再询问文件、终端与网络访问；跨应用对外设备操作与离线演示/禁用工具限制仍保留。"),
            )
            profileOptions.forEach { (pKey, pLabel, pDesc) ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setToolApprovalProfile(pKey) } }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = approvalProfile == pKey,
                        onClick = {
                            scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setToolApprovalProfile(pKey) } }
                        },
                    )
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(pLabel, style = MaterialTheme.typography.bodyLarge, color = if (pKey == "full_access") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        Text(pDesc, style = MaterialTheme.typography.bodySmall, color = if (pKey == "full_access") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Text("免打断自动执行（非危险审核可取消）", style = MaterialTheme.typography.titleMedium)
            Text("仿照 Codex / Qoder 习惯：常规确认自动执行；危险工具权限审批（终端执行、联网、跨应用对外操作、文件执行写入策略等）与预算硬上限始终保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val autoSendReview by container.settingsStore.autoApproveSendReview.collectAsStateWithLifecycle(initialValue = false)
                Column(Modifier.weight(1f)) {
                    Text("自动通过「发送前复核」弹窗", style = MaterialTheme.typography.bodyLarge)
                    Text("开启后发送、历史重试与打断发送不再弹发送前复核，直接完成快照准入与环境一致性校验后执行（预算硬上限与危险工具审批保留）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = autoSendReview, onCheckedChange = { scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoApproveSendReview(it) } } })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val autoContinue by container.settingsStore.autoSkipContinueConfirm.collectAsStateWithLifecycle(initialValue = false)
                Column(Modifier.weight(1f)) {
                    Text("「继续生成」免二次确认", style = MaterialTheme.typography.bodyLarge)
                    Text("开启后点击截断提示旁的「继续生成」立即发起一次续写，不再弹确认窗（仍由你手动点击触发一次，不会自动连续扣费）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = autoContinue, onCheckedChange = { scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoSkipContinueConfirm(it) } } })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val autoSkipAsk by container.settingsStore.autoSkipAskUserQuestion.collectAsStateWithLifecycle(initialValue = false)
                Column(Modifier.weight(1f)) {
                    Text("自动跳过「模型向你提问」弹窗", style = MaterialTheme.typography.bodyLarge)
                    Text("开启后模型发起追问时自动按「拒绝并跳过」返回，模型依据已有信息自行判断继续干活；本轮后续追问也不再弹窗（危险操作审批不受影响）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = autoSkipAsk, onCheckedChange = { scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoSkipAskUserQuestion(it) } } })
            }

            HorizontalDivider()
            ApiSettingsSection(container = container, model = defaultModel, onModelChange = viewModel::setDefaultModel)

            HorizontalDivider()
            UsageLedgerSection(container)

            HorizontalDivider()

            Text("离线演示与示例档案", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("离线演示模式（免 API Key）", style = MaterialTheme.typography.bodyLarge)
                    Text("模型回复由本机流式合成，工具调用使用只读演示工具，绝不发起模型网络请求。开启后聊天无需密钥即可发送。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = demoMode, onCheckedChange = { enabled -> scope.launch { container.settingsStore.setDemoMode(enabled) } })
            }
            Text(
                if (demoIds.isEmpty()) "尚未生成本地演示档案。生成后会创建 3 个合成会话，可随时一键清除。"
                else "已生成本地演示档案（${demoIds.size} 个会话），可在侧栏或历史页打开。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = {
                    scope.launch {
                        val ids = container.enableOfflineDemoAndSeedArchive()
                        Toast.makeText(context, "演示档案已就绪（${ids.size} 个会话）并已开启离线演示", Toast.LENGTH_LONG).show()
                    }
                }) { Text(if (demoIds.isEmpty()) "生成演示分支档案" else "查看/补齐演示档案") }
                if (demoIds.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            val removed = container.demoArchiveSeeder.clear()
                            Toast.makeText(context, "已清除 $removed 个演示会话", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("清除演示档案") }
                }
            }

            HorizontalDivider()

            Text("数据备份与排障", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { showBackupRestore = true }) { Text("聊天记录完整备份与恢复（.dalyoko）") }
            OutlinedButton(onClick = { showDiagnostic = true }) { Text("生成脱敏诊断报告") }

            if (proUiMode) {
                HorizontalDivider()
                Text("上下文窗口与压缩", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(32_000, 64_000, 128_000, 200_000).forEach { tokens ->
                        FilterChip(selected = contextWindowTokens == tokens, onClick = { scope.launch { container.settingsStore.setContextWindowTokens(tokens) } }, label = { Text("${tokens / 1000}K") })
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动预热压缩摘要", style = MaterialTheme.typography.bodyLarge)
                        Text("接近阈值时后台提前生成摘要草稿，可能消耗少量 token，默认关闭。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = prewarmEnabled, onCheckedChange = { enabled -> scope.launch { container.settingsStore.setPrewarmSummaryEnabled(enabled) } })
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("允许只读子代理（task）", style = MaterialTheme.typography.bodyLarge)
                        Text("仅在执行模式下可见，只能使用父任务已授权的只读文件工具。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = subagentEnabled, onCheckedChange = { enabled -> scope.launch { container.settingsStore.setSubagentEnabled(enabled) } })
                }

                HorizontalDivider()
                Text("工具", style = MaterialTheme.typography.titleMedium)
                Text("只读工具自动执行。联网工具默认每次确认；写入、执行和设备工具同样需要确认。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ToolCatalog.tools.filterNot { it.spec.name == "demo_echo" }.forEach { tool ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(tool.spec.name, style = MaterialTheme.typography.titleSmall)
                            Text(riskLabel(tool.spec.risk), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(tool.spec.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (tool.spec.name == "terminal_run" && tool.spec.name !in disabledTools) {
                                Text(
                                    "安全提示：终端命令以本应用沙箱权限运行，可读取应用私有目录中的数据库与凭据密文（不是 root 隔离沙箱）。请仅执行你信任的命令；开启后每次调用仍需审批，超时或停止时会连同派生子进程一并结束。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        Switch(checked = tool.spec.name !in disabledTools, onCheckedChange = { enabled -> viewModel.setToolEnabled(tool.spec.name, enabled) })
                    }
                }

                HorizontalDivider()
                Text("数据安全与自检", style = MaterialTheme.typography.titleMedium)
                Text("只读检查消息树、附件、文件快照、预算结算、任务状态、差异记录与验收条件完整性，不自动修改数据。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { showIntegrityAudit = true }) { Text("数据完整性自检（只读）") }
            }

            HorizontalDivider()
            Text("关于", style = MaterialTheme.typography.titleMedium)
            Text(versionLines.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("轻量引擎在本机运行，消息和已确认的附件由所选服务商模型 API 处理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (showIntegrityAudit) DataIntegrityAuditDialog(container = container, onClose = { showIntegrityAudit = false })
    if (showBackupRestore) BackupRestoreDialog(container = container, onClose = { showBackupRestore = false })
    if (showDiagnostic) DiagnosticReportDialog(container = container, onClose = { showDiagnostic = false })
}

private fun riskLabel(risk: ToolRisk): String = when (risk) {
    ToolRisk.READ_ONLY -> "只读"
    ToolRisk.NETWORK -> "联网"
    ToolRisk.WRITE -> "写入"
    ToolRisk.EXECUTE -> "执行"
    ToolRisk.DEVICE -> "设备"
    ToolRisk.CONTROL -> "控制工具（需确认）"
}
