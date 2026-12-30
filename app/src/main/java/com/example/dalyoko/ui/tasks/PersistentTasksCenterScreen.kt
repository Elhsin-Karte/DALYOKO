package com.example.dalyoko.ui.tasks

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.SendSnapshotEntity
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable

/**
 * C10 persistent task management center: all tasks across conversations, filterable by conversation and state,
 * full-text search over title/draft/reason, sort order toggle, snapshot environment diff view and explicit actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PersistentTasksCenterScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    initialConversationId: String? = null,
) {
    val allTasks by remember { container.database.scheduledTaskDao().observeAll() }
        .collectAsStateWithLifecycle(emptyList())
    val sessions by remember { container.repository.observeConversationSummaries() }
        .collectAsStateWithLifecycle(emptyList())
    val convTitles = remember(sessions) { sessions.associate { it.id to it.title } }
    val scope = rememberCoroutineScope()

    var query by rememberSaveable { mutableStateOf("") }
    var convFilter by rememberSaveable(initialConversationId) { mutableStateOf<String?>(initialConversationId) }
    var stateFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var sortMode by rememberSaveable { mutableStateOf(0) } // 0: updated DESC, 1: created ASC, 2: created DESC
    var convMenuOpen by remember { mutableStateOf(false) }

    val filterStates = listOf(ScheduleStates.PENDING_CONFIRM, ScheduleStates.WAITING_BUDGET, ScheduleStates.RUNNING, ScheduleStates.RESULT_REVIEW, ScheduleStates.INTERRUPTED, ScheduleStates.COMPLETED)
    val conversationIdsInTasks = remember(allTasks) { allTasks.map { it.conversationId }.distinct() }

    val filtered = remember(allTasks, query, convFilter, stateFilter, sortMode) {
        val q = query.trim()
        allTasks.filter { t ->
            (convFilter == null || t.conversationId == convFilter) &&
                (stateFilter == null || t.state == stateFilter) &&
                (q.isEmpty() || t.title.contains(q, ignoreCase = true) || t.draftText.contains(q, ignoreCase = true) || t.reason.orEmpty().contains(q, ignoreCase = true))
        }.let { list ->
            when (sortMode) {
                1 -> list.sortedWith(compareBy({ it.createdAt }, { it.id }))
                2 -> list.sortedWith(compareByDescending<com.example.dalyoko.data.local.ScheduledTaskEntity> { it.createdAt }.thenBy { it.id })
                else -> list.sortedWith(compareByDescending<com.example.dalyoko.data.local.ScheduledTaskEntity> { it.updatedAt }.thenBy { it.id })
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("持久任务中心") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("persistent-task-search"),
                label = { Text("搜索标题、草稿正文或原因") },
                singleLine = true,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box {
                    FilterChip(
                        selected = convFilter != null,
                        onClick = { convMenuOpen = true },
                        label = {
                            Text(
                                when (val cf = convFilter) {
                                    null -> "全部会话"
                                    else -> "会话：" + (convTitles[cf] ?: cf).take(12)
                                },
                            )
                        },
                    )
                    DropdownMenu(expanded = convMenuOpen, onDismissRequest = { convMenuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("全部会话") },
                            onClick = { convFilter = null; convMenuOpen = false },
                        )
                        conversationIdsInTasks.forEach { cid ->
                            DropdownMenuItem(
                                text = { Text(convTitles[cid] ?: cid, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = { convFilter = cid; convMenuOpen = false },
                            )
                        }
                    }
                }
                FilterChip(
                    selected = stateFilter == null,
                    onClick = { stateFilter = null },
                    label = { Text("全部状态") },
                )
                filterStates.forEach { st ->
                    FilterChip(
                        selected = stateFilter == st,
                        onClick = { stateFilter = if (stateFilter == st) null else st },
                        label = { Text(ScheduleStates.label(st)) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "筛选结果 ${filtered.size} 项 / 全部 ${allTasks.size} 项",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { sortMode = (sortMode + 1) % 3 }) {
                    Text(
                        when (sortMode) {
                            1 -> "按创建时间 ↑"
                            2 -> "按创建时间 ↓"
                            else -> "按更新时间 ↓"
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (filtered.isEmpty()) {
                    item { Text("没有符合筛选条件的持久任务。持久任务离开聊天页与重启后仍保留，未经确认不会自动扣费执行。", style = MaterialTheme.typography.bodySmall) }
                }
                items(filtered, key = { it.id }) { task ->
                    PersistentTaskCenterItem(
                        container = container,
                        task = task,
                        convTitle = convTitles[task.conversationId] ?: task.conversationId,
                        onOpenConversation = { onOpenConversation(task.conversationId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PersistentTaskCenterItem(
    container: AppContainer,
    task: com.example.dalyoko.data.local.ScheduledTaskEntity,
    convTitle: String,
    onOpenConversation: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var expanded by remember(task.id) { mutableStateOf(false) }
    var snapInfo by remember(task.id) { mutableStateOf<SendSnapshotEntity?>(null) }
    LaunchedEffect(expanded, task.snapshotId, task.updatedAt) {
        val sid = task.snapshotId
        snapInfo = if (expanded && sid != null) {
            withContext(Dispatchers.IO) { runCatching { container.database.sendSnapshotDao().get(sid) }.getOrNull() }
        } else null
    }
    val confirmable = task.state in setOf(ScheduleStates.PENDING_CONFIRM, ScheduleStates.WAITING_BUDGET, ScheduleStates.INTERRUPTED, ScheduleStates.RESULT_REVIEW)
    val timeLabel = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(task.updatedAt))

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("[${ScheduleStates.label(task.state)}] ${task.title}", style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("所属会话：$convTitle · 更新 $timeLabel", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("模型 ${task.model} · 服务商 ${task.providerProfileId} · 权限 ${task.permissionMode}", style = MaterialTheme.typography.labelSmall)
            task.reason?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }

            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (confirmable) {
                    TextButton(onClick = { scope.launch(Dispatchers.IO) { container.persistentTaskScheduler.confirmAndRun(task.id) } }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(if (task.state == ScheduleStates.RESULT_REVIEW) "已核对重试" else "确认执行", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (task.state == ScheduleStates.RUNNING || task.state == ScheduleStates.PENDING_CONFIRM) {
                    TextButton(onClick = { scope.launch(Dispatchers.IO) { container.persistentTaskScheduler.stopTask(task.id) } }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text("停止", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (task.snapshotId != null && confirmable) {
                    TextButton(onClick = { scope.launch(Dispatchers.IO) { container.rebindScheduledTaskSnapshot(task.id) } }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text("按当前环境重绑", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenConversation, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text("打开会话", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text(if (expanded) "收起详情" else "查看结果与快照详情", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = { scope.launch(Dispatchers.IO) { container.deleteScheduledTaskWithFiles(task.id) } },
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Text("删除", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            if (expanded) {
                Text("草稿正文：${task.draftText.take(500)}", style = MaterialTheme.typography.bodySmall)
                task.lastRunId?.let { Text("最近运行 ID：$it（结果节点 ${task.lastResultNodeId ?: "无"}）", style = MaterialTheme.typography.labelSmall) }
                if (task.snapshotId != null) {
                    val s = snapInfo
                    if (s == null) {
                        Text("发送快照读取中或已清理（ID ${task.snapshotId}）", style = MaterialTheme.typography.labelSmall)
                    } else {
                        Text(
                            "绑定发送快照：状态 ${s.status} · 端点 ${s.baseUrl}（主机 ${s.endpointHost}）· 模型 ${s.model} · 演示环境=${s.demoMode} · 权限版本 rev=${s.policyRevision} · 预算上限=${s.budgetLimitMicros?.let { it / 1_000_000.0 } ?: "未记录"} 元 · 预估输入 Token=${s.estimatedInputTokens}" +
                                (s.pauseReason?.let { " · 快照暂停原因：$it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}
