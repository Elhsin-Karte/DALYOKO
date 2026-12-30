package com.example.dalyoko.ui.tasks

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.widget.Toast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.FileCommitState
import com.example.dalyoko.harness.FileRollbackManager
import com.example.dalyoko.ui.ApprovalDialog
import com.example.dalyoko.ui.chat.DiffLinesCard
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import androidx.compose.runtime.saveable.rememberSaveable

private fun label(status: String) = when (status) {
    RunStatuses.WAITING -> "待确认"
    RunStatuses.RUNNING -> "运行中"
    RunStatuses.COMPLETED -> "已完成"
    RunStatuses.CANCELLED -> "已停止"
    RunStatuses.MAX_STEPS -> "达到步骤上限"
    RunStatuses.TRUNCATED -> "已截断"
    RunStatuses.INTERRUPTED -> "已中断"
    else -> "失败"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    files: () -> Unit,
    onOpenPersistentTasks: () -> Unit = {},
) {
    val runs by remember { container.database.agentRunDao().observeAll() }.collectAsStateWithLifecycle(emptyList())
    val sessions by remember { container.repository.observeConversationSummaries() }.collectAsStateWithLifecycle(emptyList())
    val titles = remember(sessions) { sessions.associate { it.id to it.title } }
    val pending by container.taskCoordinator.pendingApprovals.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var rollbackTarget by remember { mutableStateOf<AgentRunEntity?>(null) }
    var conflictReview by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    LaunchedEffect(Unit) { container.recovered.await() }
    var confirm by remember { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf("全部") }
    val active = setOf(RunStatuses.RUNNING, RunStatuses.WAITING)
    val rows = runs.filter { when (filter) {
        "待确认" -> it.status == RunStatuses.WAITING
        "执行任务" -> it.taskMode
        "已中断" -> it.status !in active && it.status != RunStatuses.COMPLETED
        else -> true
    } }.sortedByDescending { it.status in active }
    Scaffold(topBar = { TopAppBar(title = { Text("任务记录") }, navigationIcon = {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
    }, actions = {
        TextButton(onClick = onOpenPersistentTasks) { Text("持久任务中心") }
        IconButton(files) { Icon(Icons.Outlined.Folder, "工作区文件") }
    }) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("全部", "待确认", "执行任务", "已中断").forEach { name -> FilterChip(filter == name, { filter = name }, { Text(name) }) }
            }
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (rows.isEmpty()) item { Text("这里暂时没有记录。发起任务后，可在这里查看进度和结果。", style = MaterialTheme.typography.bodyMedium) }
                items(rows, key = { it.id }) { run ->
                    var expanded by remember(run.id) { mutableStateOf(run.status in active) }
                    val snapshots by remember(run.id) {
                        container.database.fileSnapshotDao().observeByRun(run.id)
                    }.collectAsStateWithLifecycle(emptyList())
                    val pendingSnapshots = snapshots.filter { it.rolledBackAt == null }
                    val ops by remember(run.id) { container.database.fileOperationDao().observeByRun(run.id) }.collectAsStateWithLifecycle(emptyList())
                    val pendingReviewCount = ops.count { it.commitState == FileCommitState.PENDING_REVIEW }
                    val request = pending.firstOrNull { it.runId == run.id }
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(titles[run.conversationId] ?: "对话", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                                Text(label(run.status), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            }
                            Text("${if (run.taskMode) "任务" else "聊天"} · ${run.modelId} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(run.startedAt))}", style = MaterialTheme.typography.bodySmall)
                            run.error?.let { Text(it, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                            if (pendingReviewCount > 0) {
                                Text(
                                    "结果待核对（$pendingReviewCount 项）：写入中断后无法确认最终状态，已保留当前文件，不会自动重写或删除。",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            RunLedgerSection(container, run.id)
                            if (expanded) {
                                val steps by remember(run.id) { container.database.agentRunDao().observeSteps(run.id) }.collectAsStateWithLifecycle(emptyList())
                                val outputs by remember(run.id) { container.database.outputFileDao().observeByRun(run.id) }.collectAsStateWithLifecycle(emptyList())
                                steps.forEachIndexed { i, step -> Text("${i + 1}. ${step.title}  ${step.detail}", style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                                if (outputs.isNotEmpty()) {
                                    Text("产出文件（路径与打开方式）：", style = MaterialTheme.typography.labelMedium)
                                    outputs.forEach { file ->
                                        if (file.workspaceId.startsWith("run-outputs/")) {
                                            com.example.dalyoko.ui.files.RunOutputDurableCard(
                                                workspaceId = file.workspaceId,
                                                relativePath = file.relativePath,
                                                sizeBytes = file.sizeBytes,
                                            )
                                        } else {
                                            com.example.dalyoko.ui.files.WorkspaceFileLinkCard(
                                                relativePath = file.relativePath,
                                                preferDemo = file.workspaceId == "demo",
                                                sizeBytes = file.sizeBytes,
                                            )
                                        }
                                    }
                                    TextButton(files) { Text("浏览工作区文件夹") }
                                }
                                if (steps.isEmpty()) Text("暂无步骤记录", style = MaterialTheme.typography.bodySmall)
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                if (request != null) Button({ container.taskCoordinator.reopenApproval(request.id); confirm = request.id }) { Text("查看请求") }
                                TextButton({ onOpenConversation(run.conversationId) }) { Text("打开对话") }
                                TextButton({ expanded = !expanded }) { Text(if (expanded) "收起" else "查看步骤") }
                                if (run.status in active) TextButton({
                                    container.taskCoordinator.stopIfCurrent(run.conversationId, run.id)
                                }) { Text("停止") }
                                if (run.status !in active && pendingSnapshots.isNotEmpty()) {
                                    TextButton({ rollbackTarget = run }) { Text("回滚文件 (${pendingSnapshots.size})") }
                                } else if (snapshots.isNotEmpty() && pendingSnapshots.isEmpty()) {
                                    Text("已回滚", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    rollbackTarget?.let { target ->
        var paths by remember(target.id) { mutableStateOf<List<FileSnapshotEntity>>(emptyList()) }
        LaunchedEffect(target.id) {
            paths = container.database.fileSnapshotDao().getByRun(target.id).filter { it.rolledBackAt == null }
        }
        AlertDialog(
            onDismissRequest = { rollbackTarget = null },
            title = { Text("回滚该轮文件改动？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    paths.forEach { s ->
                        Text(
                            "• ${s.relativePath}" + if (s.existedBefore) "（恢复修改前内容）" else "（将删除新建文件）",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        "仅回滚本轮 files_write / files_edit 的改动；回滚前会核对当前文件是否仍是本轮最终版本，若被后续修改则保留当前文件并列为冲突（可查看差异或恢复为副本）。terminal_run 及外部操作副作用不会回滚。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton({
                    val runId = target.id
                    rollbackTarget = null
                    scope.launch {
                        val msg = try {
                            container.recovered.await()
                            val res = FileRollbackManager(container.database).rollback(runId)
                            if (res.conflictPaths.isNotEmpty()) conflictReview = runId to res.conflictPaths
                            "回滚完成：恢复 ${res.restored}，删除新建 ${res.deleted}，失败 ${res.failed}，冲突保留 ${res.conflicts}"
                        } catch (e: Exception) {
                            "回滚失败：${e.message ?: "未知错误"}"
                        }
                        Toast.makeText(container.context, msg, Toast.LENGTH_LONG).show()
                    }
                }) { Text("确认回滚") }
            },
            dismissButton = { TextButton({ rollbackTarget = null }) { Text("取消") } },
        )
    }
    conflictReview?.let { (runId, paths) ->
        var diffTitle by remember(runId) { mutableStateOf<String?>(null) }
        var diffLines by remember(runId) { mutableStateOf<List<DiffLine>>(emptyList()) }
        AlertDialog(
            onDismissRequest = { conflictReview = null },
            title = { Text("冲突文件处理（已保留当前内容）") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("以下文件在本轮写入后又被修改或状态待核对，未自动覆盖：", style = MaterialTheme.typography.bodySmall)
                    paths.forEach { path ->
                        Text(path, style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton({
                                scope.launch {
                                    runCatching {
                                        val lines = FileRollbackManager(container.database).rollbackDiff(runId, path)
                                        diffLines = lines
                                        diffTitle = path
                                    }.onFailure {
                                        Toast.makeText(container.context, "无法生成差异：${it.message}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }) { Text("查看差异") }
                            TextButton({
                                scope.launch {
                                    runCatching {
                                        FileRollbackManager(container.database).restoreAsCopy(runId, path)
                                    }.onSuccess { copyPath ->
                                        Toast.makeText(container.context, "已恢复为副本：$copyPath", Toast.LENGTH_LONG).show()
                                    }.onFailure {
                                        Toast.makeText(container.context, "恢复副本失败：${it.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }) { Text("恢复为副本") }
                        }
                    }
                    val title = diffTitle
                    if (title != null) {
                        val added = diffLines.count { it.kind == DiffKind.RIGHT_ONLY }
                        val deleted = diffLines.count { it.kind == DiffKind.LEFT_ONLY }
                        DiffLinesCard("$title（当前 → 本轮前快照）", diffLines, added, deleted)
                    }
                }
            },
            confirmButton = { TextButton({ conflictReview = null }) { Text("关闭") } },
        )
    }
    pending.firstOrNull { it.id == confirm }?.let { req ->
        ApprovalDialog(container, req) {
            confirm = null
            container.taskCoordinator.deferApproval(req.id)
        }
    }
}
