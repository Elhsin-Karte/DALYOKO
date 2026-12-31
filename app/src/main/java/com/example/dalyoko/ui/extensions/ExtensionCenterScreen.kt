package com.example.dalyoko.ui.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.dalyoko.AppContainer
import com.example.dalyoko.extension.ExtensionItem
import com.example.dalyoko.extension.ExtensionStateSnapshot
import com.example.dalyoko.extension.ExtensionStatus
import com.example.dalyoko.extension.renderExtensionPrompt

@Composable
fun ExtensionCenterScreen(container: AppContainer, onBack: () -> Unit) {
    val vm: ExtensionCenterViewModel = viewModel(factory = ExtensionCenterViewModel.factory(container))
    val states by vm.states.collectAsStateWithLifecycle()
    val scope by vm.currentScope.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val tab by vm.selectedTab.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val envLabel = if (scope.environment == "demo") "当前管理：离线演示区扩展状态（与正式区完全分开）" else "当前管理：正式区扩展状态（与演示区完全分开）"
    ExtensionCenterContent(
        items = vm.catalogItems,
        states = states,
        query = query,
        onQueryChange = { vm.query.value = it },
        selectedTab = tab,
        onTabSelected = { vm.selectedTab.value = it },
        environmentLabel = envLabel,
        catalogError = vm.catalogError,
        notice = notice,
        onAdd = { vm.add(it) },
        onEnable = { vm.enable(it) },
        onReviewAndEnable = { vm.reviewAndEnable(it) },
        onDisable = { vm.disable(it) },
        onRemove = { vm.remove(it) },
        onAcknowledgeReview = { vm.acknowledgeReview(it) },
        onBack = onBack,
        onClearNotice = { vm.clearNotice() },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtensionCenterContent(
    items: List<ExtensionItem>,
    states: Map<String, ExtensionStateSnapshot>,
    query: String,
    onQueryChange: (String) -> Unit,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    environmentLabel: String,
    catalogError: String?,
    notice: String?,
    onAdd: (String) -> Unit,
    onEnable: (String) -> Unit,
    onReviewAndEnable: (String) -> Unit = {},
    onDisable: (String) -> Unit,
    onRemove: (String) -> Unit,
    onAcknowledgeReview: (String) -> Unit,
    onBack: () -> Unit,
    onClearNotice: () -> Unit = {},
) {
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmRemoveId by remember { mutableStateOf<String?>(null) }

    val detailItem = detailId?.let { id -> items.firstOrNull { it.id == id } }
    if (detailItem != null) {
        val st = states[detailItem.id]
        var localArgs by remember(detailItem.id) { mutableStateOf(detailItem.exampleArgs) }
        var showLocalPreview by rememberSaveable(detailItem.id) { mutableStateOf(false) }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(detailItem.title) },
                    navigationIcon = {
                        IconButton(onClick = { detailId = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回列表")
                        }
                    },
                )
            },
        ) { pad ->
            Column(
                Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusBadge(st?.status ?: ExtensionStatus.NOT_ADDED)
                    Text("/${detailItem.command}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                    Text("v${detailItem.version}", style = MaterialTheme.typography.bodyMedium)
                }
                Text("作者：${detailItem.author}    分类：${detailItem.category}", style = MaterialTheme.typography.bodySmall)
                Text("来源：DALYOKO 内置扩展目录（随 APK 发布，正文摘要 ${detailItem.bodySha256.take(12)}…）", style = MaterialTheme.typography.bodySmall)

                notice?.let { n ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(n, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = onClearNotice) { Text("知道了") }
                        }
                    }
                }

                if (st?.reason != null) {
                    Text(st.reason.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("可用范围与费用说明", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "可用范围：仅限普通会话空闲状态下的纯文字聊天（当前轮 taskMode=false、权限封顶 CHAT、工具白名单为空）。不支持工具调用、附件、跨分支引用、插话、排队、持久任务或试做会话；遇到这些环境会说明原因并保留原输入，绝不自动移除附件或切换权限。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "费用说明：模板本身免费；确认发送后由所选模型服务商按 token 收取模型费用。发送前复核卡会展示完整展开文本与预计费用，未确认前 0 模型调用。提交的模板会成为本轮聊天记录，后续仍可能随上下文再次发送。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val currentStatus = st?.status ?: ExtensionStatus.NOT_ADDED
                    if (currentStatus == ExtensionStatus.NOT_ADDED) {
                        Button(onClick = { onAdd(detailItem.id) }, modifier = Modifier.testTag("ext-detail-add")) { Text("添加") }
                    } else {
                        when (currentStatus) {
                            ExtensionStatus.ENABLED -> Button(
                                onClick = { onDisable(detailItem.id) },
                                modifier = Modifier.testTag("ext-detail-toggle"),
                            ) { Text("停用") }
                            ExtensionStatus.NEEDS_REVIEW -> Button(
                                onClick = { onReviewAndEnable(detailItem.id) },
                                enabled = st?.hostSupported == true,
                                modifier = Modifier.testTag("ext-detail-ack-review"),
                            ) { Text("已阅读全文，确认复核并启用") }
                            ExtensionStatus.ADDED_DISABLED -> Button(
                                onClick = { onEnable(detailItem.id) },
                                enabled = st?.hostSupported == true,
                                modifier = Modifier.testTag("ext-detail-toggle"),
                            ) { Text("启用") }
                            else -> Unit
                        }
                        OutlinedButton(onClick = { confirmRemoveId = detailItem.id }, modifier = Modifier.testTag("ext-detail-remove")) { Text("移除") }
                    }
                }
                Text("完整正文（只读纯文本模板）", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                Card {
                    SelectionContainer {
                        Text(detailItem.body, modifier = Modifier.padding(12.dp).testTag("ext-detail-body"), style = MaterialTheme.typography.bodyMedium)
                    }
                }

                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("预置示例", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text("以下为随包预置的固定示例（未联网、未调用模型，仅展示输入输出格式约定）：", style = MaterialTheme.typography.labelSmall)
                        Text("示例输入：\n${detailItem.exampleInput.ifBlank { detailItem.exampleArgs.ifBlank { "/${detailItem.command}" } }}", style = MaterialTheme.typography.bodySmall)
                        Text("示例输出：\n${detailItem.exampleOutput.ifBlank { "见上方正文的输出格式约定。" }}", style = MaterialTheme.typography.bodySmall)
                    }
                }

                HorizontalDivider()
                Text("本地拼接预览（仅展示模板原文与补充要求的拼接结果，不上传、不调用模型）", style = MaterialTheme.typography.labelMedium)
                OutlinedTextField(
                    value = localArgs,
                    onValueChange = { localArgs = it },
                    label = { Text("补充要求（只存在本页内存）") },
                    modifier = Modifier.fillMaxWidth().testTag("ext-local-preview-args"),
                )
                OutlinedButton(onClick = { showLocalPreview = !showLocalPreview }, modifier = Modifier.testTag("ext-local-preview-toggle")) {
                    Text(if (showLocalPreview) "收起本地拼接预览" else "展开本地拼接预览")
                }
                if (showLocalPreview) {
                    SelectionContainer {
                        Text(renderExtensionPrompt(detailItem, localArgs), modifier = Modifier.testTag("ext-local-preview-output"), style = MaterialTheme.typography.bodySmall)
                    }
                }

                Button(onClick = onBack, modifier = Modifier.testTag("ext-back-to-chat")) { Text("返回聊天输入命令使用") }
                Text("提示：回到聊天输入框输入 /${detailItem.command} 加补充要求（或输入 / 从联想中选择已启用模板），发送前会先弹出完整复核卡。", style = MaterialTheme.typography.labelSmall)
            }
        }
    } else {
        val baseList = if (selectedTab == 0) items else items.filter { states[it.id]?.isAdded == true }
        val q = query.trim()
        val filtered = baseList.filter {
            q.isEmpty() || it.title.contains(q, ignoreCase = true) || it.command.contains(q, ignoreCase = true) ||
                it.description.contains(q, ignoreCase = true) || it.category.contains(q, ignoreCase = true) ||
                it.author.contains(q, ignoreCase = true)
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("扩展中心") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                )
            },
        ) { pad ->
            Column(Modifier.fillMaxSize().padding(pad)) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("本机技能 · 仅提供文字模板", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(environmentLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text("首版内置技能随 APK 发布，按钮为「添加」无需下载。添加后默认未启用；启用后才会出现在聊天输入框的 / 联想中。模板不写入工作区 skills 目录，安装几十项也不会向普通对话附带目录。", style = MaterialTheme.typography.bodySmall)
                }

                if (catalogError != null) {
                    Text("内置目录加载异常：$catalogError（已停止加载任何模板，不影响普通聊天）", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                notice?.let { n ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(n, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = onClearNotice) { Text("关闭") }
                        }
                    }
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    label = { Text("搜索模板名称、命令、分类或说明") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("ext-search-input"),
                )

                TabRow(selectedTabIndex = selectedTab) {
                    Tab(selected = selectedTab == 0, onClick = { onTabSelected(0) }, text = { Text("发现") }, modifier = Modifier.testTag("ext-tab-discover"))
                    Tab(selected = selectedTab == 1, onClick = { onTabSelected(1) }, text = { Text("已添加") }, modifier = Modifier.testTag("ext-tab-added"))
                }

                if (filtered.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopCenter) {
                        Text(if (selectedTab == 1 && q.isEmpty()) "尚未添加任何模板。切到「发现」页签点击「添加」，添加后默认处于未启用状态。" else "没有匹配的模板", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Spacer(Modifier.height(4.dp)) }
                        items(filtered, key = { it.id }) { item ->
                            val st = states[item.id]
                            Card(modifier = Modifier.fillMaxWidth().testTag("ext-card-${item.id}")) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(item.title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                        StatusBadge(st?.status ?: ExtensionStatus.NOT_ADDED)
                                    }
                                    Text("/${item.command} · v${item.version} · ${item.category} · ${item.author}", style = MaterialTheme.typography.labelSmall)
                                    Text(item.description, style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedButton(onClick = { detailId = item.id }, modifier = Modifier.testTag("ext-open-${item.id}")) { Text("详情") }
                                        val status = st?.status ?: ExtensionStatus.NOT_ADDED
                                        if (status == ExtensionStatus.NOT_ADDED) {
                                            Button(onClick = { onAdd(item.id) }, modifier = Modifier.testTag("ext-add-${item.id}")) { Text("添加") }
                                        } else if (status == ExtensionStatus.ENABLED) {
                                            OutlinedButton(onClick = { onDisable(item.id) }, modifier = Modifier.testTag("ext-disable-${item.id}")) { Text("停用") }
                                        } else if (status == ExtensionStatus.ADDED_DISABLED && st?.hostSupported == true) {
                                            Button(onClick = { onEnable(item.id) }, modifier = Modifier.testTag("ext-enable-${item.id}")) { Text("启用") }
                                        }
                                    }
                                }
                            }
                        }
                        item { Spacer(Modifier.height(12.dp)) }
                    }
                }
            }
        }
    }

    confirmRemoveId?.let { removeTarget ->
        val targetTitle = items.firstOrNull { it.id == removeTarget }?.title ?: removeTarget
        AlertDialog(
            onDismissRequest = { confirmRemoveId = null },
            title = { Text("移除模板「$targetTitle」？") },
            text = {
                Text("移除只清除本扩展在当前环境下的选择与启停状态，不删除任何历史消息、不删除你创建的用户技能、不删除工作区文件，也不删除账本记录。已经发送过的模板文字仍保留在聊天记录中（后续仍可能随上下文再次发送）。")
            },
            confirmButton = {
                TextButton(onClick = { onRemove(removeTarget); confirmRemoveId = null }, modifier = Modifier.testTag("ext-confirm-remove")) { Text("确认移除") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveId = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun StatusBadge(status: ExtensionStatus) {
    val (bg, fg) = when (status) {
        ExtensionStatus.ENABLED -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        ExtensionStatus.NEEDS_REVIEW, ExtensionStatus.HOST_UNSUPPORTED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = bg, shape = MaterialTheme.shapes.small) {
        Text(status.label, color = fg, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
    }
}
