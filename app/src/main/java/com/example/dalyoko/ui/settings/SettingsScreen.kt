package com.example.dalyoko.ui.settings

import android.widget.Toast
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
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.ToolCatalog
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.ui.ApiSettingsSection
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val viewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(container),
    )
    val defaultModel by viewModel.defaultModel.collectAsStateWithLifecycle()
    val disabledTools by viewModel.disabledTools.collectAsStateWithLifecycle()
    val demoMode by container.settingsStore.demoModeEnabled.collectAsStateWithLifecycle(initialValue = false)
    val demoIds by container.settingsStore.demoConversationIds.collectAsStateWithLifecycle(initialValue = emptySet())
    val contextWindowTokens by container.settingsStore.contextWindowTokens.collectAsStateWithLifecycle(initialValue = 128_000)
    val prewarmEnabled by container.settingsStore.prewarmSummaryEnabled.collectAsStateWithLifecycle(initialValue = false)
    val subagentEnabled by container.settingsStore.subagentEnabled.collectAsStateWithLifecycle(initialValue = false)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showIntegrityAudit by remember { mutableStateOf(false) }
    var showBackupRestore by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ApiSettingsSection(
                container = container,
                model = defaultModel,
                onModelChange = viewModel::setDefaultModel,
            )

            HorizontalDivider()
            UsageLedgerSection(container)

            HorizontalDivider()

            Text("上下文窗口与压缩", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(32_000, 64_000, 128_000, 200_000).forEach { tokens ->
                    FilterChip(
                        selected = contextWindowTokens == tokens,
                        onClick = { scope.launch { container.settingsStore.setContextWindowTokens(tokens) } },
                        label = { Text("${tokens / 1000}K") },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自动预热压缩摘要", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "开启后接近阈值会在后台提前调用一次模型生成摘要草稿，可能消耗少量 token，默认关闭。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = prewarmEnabled,
                    onCheckedChange = { enabled -> scope.launch { container.settingsStore.setPrewarmSummaryEnabled(enabled) } },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("允许只读子代理（task）", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "默认关闭。开启后仅在执行模式下可见，且只能使用父任务已授权的 files_list 与 files_read，绝不回退默认工具。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = subagentEnabled,
                    onCheckedChange = { enabled -> scope.launch { container.settingsStore.setSubagentEnabled(enabled) } },
                )
            }

            HorizontalDivider()

            Text("离线演示与示例档案", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("离线演示模式（免 API Key）", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "模型回复由本机流式合成，工具调用使用只读演示工具 demo_workspace_scan，绝不发起网络请求。开启后聊天无需密钥即可发送。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = demoMode,
                    onCheckedChange = { enabled -> scope.launch { container.settingsStore.setDemoMode(enabled) } },
                )
            }
            Text(
                if (demoIds.isEmpty()) "尚未生成本地演示档案。生成后会创建 3 个带多处分叉、公式、表格、代码与工具运行记录的合成会话，可随时一键清除。"
                else "已生成本地演示档案（${demoIds.size} 个会话），可在侧栏「最近对话」或「历史与搜索」中打开，体验分支图与分支对比。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = {
                    scope.launch {
                        val ids = container.demoArchiveSeeder.seed()
                        Toast.makeText(context, "演示档案已就绪（${ids.size} 个会话），从侧栏最近对话打开", Toast.LENGTH_LONG).show()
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

            Text("工具", style = MaterialTheme.typography.titleMedium)
            Text(
                "只读工具自动执行。联网工具默认每次确认；写入、执行和设备工具同样需要确认。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ToolCatalog.tools.filterNot { it.spec.name == "demo_echo" }.forEach { tool ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(tool.spec.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            riskLabel(tool.spec.risk),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            tool.spec.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = tool.spec.name !in disabledTools,
                        onCheckedChange = { enabled ->
                            viewModel.setToolEnabled(tool.spec.name, enabled)
                        },
                    )
                }
            }

            HorizontalDivider()

            Text("数据安全与自检", style = MaterialTheme.typography.titleMedium)
            Text(
                "主动只读检查消息树、附件文件、文件快照、预算结算、任务状态、差异记录与验收条件完整性；只生成报告，不自动修改数据。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { showIntegrityAudit = true }) { Text("数据完整性自检（只读）") }
            OutlinedButton(onClick = { showBackupRestore = true }) { Text("完整备份与恢复（.dalyoko，不含密钥）") }

            HorizontalDivider()

            Text("关于", style = MaterialTheme.typography.titleMedium)
            Text(
                "DALЁKO · 手机工作台\n轻量引擎在本机运行，消息和已确认的附件由所选服务商模型 API 处理。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showIntegrityAudit) {
        DataIntegrityAuditDialog(container = container, onClose = { showIntegrityAudit = false })
    }
    if (showBackupRestore) {
        BackupRestoreDialog(container = container, onClose = { showBackupRestore = false })
    }
}

private fun riskLabel(risk: ToolRisk): String = when (risk) {
    ToolRisk.READ_ONLY -> "只读"
    ToolRisk.NETWORK -> "联网"
    ToolRisk.WRITE -> "写入"
    ToolRisk.EXECUTE -> "执行"
    ToolRisk.DEVICE -> "设备"
    ToolRisk.CONTROL -> "控制工具（需确认）"
}
