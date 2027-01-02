package com.example.dalyoko.ui.chat

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.export.ConversationExporter
import kotlinx.coroutines.flow.first
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.AskUserQuestionTool
import com.example.dalyoko.harness.unifiedModeTitle
import com.example.dalyoko.harness.TodoPlanCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val modes = linkedMapOf("auto" to "自动", "off" to "关闭", "low" to "低", "medium" to "中", "high" to "高")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    container: AppContainer, conversationId: String, fresh: Boolean,
    onMenu: () -> Unit, onNew: () -> Unit, onNavigate: (String) -> Unit,
) {
    val vm: ChatViewModel = viewModel(key = conversationId, factory = ChatViewModel.factory(container, conversationId, fresh))
    val chat by vm.conversation.collectAsStateWithLifecycle()
    val messages by vm.path.collectAsStateWithLifecycle()
    val all by vm.all.collectAsStateWithLifecycle()
    val attachments by vm.attachments.collectAsStateWithLifecycle()
    val approvals by vm.approvals.collectAsStateWithLifecycle()
    val key by vm.hasKey.collectAsStateWithLifecycle()
    val draft by vm.draft.collectAsStateWithLifecycle()
    val failedDraftList by vm.failedDrafts.collectAsStateWithLifecycle()
    val task by vm.task.collectAsStateWithLifecycle()
    val taskMode by vm.taskMode.collectAsStateWithLifecycle()
    val loading by vm.busy.collectAsStateWithLifecycle()
    val localError by vm.localError.collectAsStateWithLifecycle()
    val thinking by vm.thinking.collectAsStateWithLifecycle()
    val defaultModel by vm.defaultModel.collectAsStateWithLifecycle()
    val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel
    val models by vm.models.collectAsStateWithLifecycle()
    val staged by vm.staged.collectAsStateWithLifecycle()
    val demoMode by vm.demoMode.collectAsStateWithLifecycle()
    val queued by vm.queued.collectAsStateWithLifecycle()
    val permissionMode by vm.permissionMode.collectAsStateWithLifecycle()
    val compacting by vm.compacting.collectAsStateWithLifecycle()
    val pendingApprovals by container.taskCoordinator.pendingApprovals.collectAsStateWithLifecycle()
    val currentPendingApprovals = pendingApprovals.filter { it.conversationId == (chat?.id ?: conversationId) }
    val skills by vm.skills.collectAsStateWithLifecycle()
    val activeProfile by vm.activeProfile.collectAsStateWithLifecycle()
    val contextRatio by vm.contextRatio.collectAsStateWithLifecycle()
    val showContextBanner by vm.showContextBanner.collectAsStateWithLifecycle()
    val budgetPreview by vm.budgetPreview.collectAsStateWithLifecycle()
    val latestV8Spec by remember(conversationId) { container.runAcceptanceManager.observeLatestSpec(conversationId) }.collectAsState(initial = null)
    val previewScopeLimit by vm.previewScopeLimit.collectAsStateWithLifecycle()
    val budgetBlock by vm.budgetBlock.collectAsStateWithLifecycle()
    val scheduledTasks by vm.scheduledTasks.collectAsStateWithLifecycle()
    val allScheduledTasks by vm.allScheduledTasks.collectAsStateWithLifecycle()
    val maxOutputBudget by container.settingsStore.maxOutputTokensBudget.collectAsState(initial = 4096)
    val todos = remember(messages) { TodoPlanCodec.latestFromPath(messages) }
    val slashMatches = remember(draft, skills) { SlashCommandCatalog.matching(draft, skills) }
    val running = task?.running == true
    val idle = !running && !loading
    val focus = remember { FocusRequester() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.pick(it) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var exportAllFlag by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val latestExportAll by androidx.compose.runtime.rememberUpdatedState(all)
    val latestExportChat by androidx.compose.runtime.rememberUpdatedState(chat)
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = try {
                    val content = withContext(Dispatchers.Default) {
                        if (exportAllFlag) ConversationExporter.exportAllBranches(latestExportChat, latestExportAll)
                        else ConversationExporter.exportBranch(latestExportChat, latestExportAll, latestExportChat?.currentLeafId)
                    }
                    withContext(Dispatchers.IO) {
                        container.context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                            stream.write(content.toByteArray(Charsets.UTF_8))
                        } ?: error("无法写入文件")
                    }
                    true
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    false
                }
                Toast.makeText(context, if (ok) "Markdown 已保存" else "导出失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }
    fun startExport(allBranches: Boolean) {
        val snapshot = chat
        exportAllFlag = allBranches
        val safeTitle = (snapshot?.title ?: "conversation").replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-").take(28)
        val suffix = if (allBranches) "-全部分支" else "-当前分支"
        exporter.launch("dalyoko-$safeTitle$suffix.md")
    }
    var sheet by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var showContinueConfirm by remember { mutableStateOf(false) }
    val autoSkipContinueConfirm by container.settingsStore.autoSkipContinueConfirm.collectAsStateWithLifecycle(initialValue = false)
    var editId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val edit = editId?.let { eid -> all.firstOrNull { m -> m.id == eid } }
    var value by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val branches = remember(all) { val parents = all.mapNotNull { it.parentId }.toSet(); all.count { it.id !in parents && it.status != "STREAMING" } }
    LifecycleResumeEffect(vm) { vm.refreshKey(); vm.refreshSkills(); onPauseOrDispose { } }
    LaunchedEffect(draft.startsWith("/")) { if (draft.startsWith("/")) vm.refreshSkills() }
    fun runSlash(cmd: SlashCommand, args: String) {
        vm.draft.value = ""
        cmd.skillName?.let { skill ->
            vm.runSkillCommand(skill, args)
            return
        }
        when (cmd.name) {
            "compact" -> { if (args.isBlank()) sheet = "contextEditor" else vm.compactContext(args) }
            "plan" -> vm.setPermissionMode(if (permissionMode == AgentPermissionMode.PLAN) AgentPermissionMode.ASK else AgentPermissionMode.PLAN)
            "permission" -> when (args.trim().lowercase()) {
                "ask", "default" -> vm.setPermissionMode(AgentPermissionMode.ASK)
                "auto", "auto_edit", "acceptEdits".lowercase() -> vm.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
                "plan" -> vm.setPermissionMode(AgentPermissionMode.PLAN)
                else -> sheet = "permission"
            }
            "todo" -> {
                vm.draft.value = args.ifBlank { "请基于当前对话进展调用 todo_write 工具整理或更新剩余任务清单，并简要说明下一步。" }
                vm.prepare()
            }
            "branch" -> sheet = "branches"
            "compare" -> sheet = "branchCompare"
            "export" -> startExport(false)
            "demo" -> scope.launch { container.settingsStore.setDemoMode(!demoMode) }
            "clear" -> onNew()
            "help" -> sheet = "slashHelp"
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.statusBars.add(WindowInsets.navigationBars),
        topBar = {
        TopAppBar(title = {
            Column {
                Text(chat?.title ?: "DALЁKO", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (demoMode) "离线演示模式 · 本地合成回复不联网" else "本机 · 默认工作区",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (demoMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }, navigationIcon = { IconButton(onMenu) { Icon(Icons.Outlined.Menu, "打开侧栏") } }, actions = {
            IconButton(onNew) { Icon(Icons.Outlined.AddComment, "新对话") }
            Box {
                IconButton({ sheet = "menu" }) { Icon(Icons.Outlined.MoreVert, "更多操作") }
                DropdownMenu(sheet == "menu", { sheet = "" }) {
                    DropdownMenuItem({ Text("任务记录") }, { sheet = ""; onNavigate("tasks") })
                    DropdownMenuItem({ Text("工作区文件") }, { sheet = ""; onNavigate("files") })
                    DropdownMenuItem({ Text("跨应用与提醒（备忘录/闹钟）") }, { sheet = ""; onNavigate("device") })
                    if (all.isNotEmpty()) {
                        DropdownMenuItem({ Text("分支对比") }, { sheet = "branchCompare" })
                        DropdownMenuItem({ Text("压缩上下文（快捷 /compact）") }, { sheet = ""; vm.compactContext() }, enabled = idle && !compacting)
                        DropdownMenuItem({ Text("可编辑上下文（选段/约束/附件）") }, { sheet = "contextEditor" }, enabled = idle && !compacting)
                        DropdownMenuItem({ Text("当前对话记忆") }, { sheet = "memoryCenter" }, enabled = idle)
                        DropdownMenuItem({ Text("导出当前分支 Markdown") }, { sheet = ""; startExport(false) })
                        DropdownMenuItem({ Text("导出全部分支 Markdown") }, { sheet = ""; startExport(true) })
                    }
                    DropdownMenuItem(
                        { Text("创建分支试做（A/B 对比）") },
                        {
                            sheet = ""
                            val cId = chat?.id ?: ""
                            val bId = chat?.currentLeafId ?: ""
                            onNavigate("trials?conv=${Uri.encode(cId)}&base=${Uri.encode(bId)}")
                        },
                        enabled = chat?.currentLeafId != null,
                    )
                    DropdownMenuItem(
                        { Text("草稿加入持久队列（重启可恢复）") },
                        { sheet = ""; vm.enqueueCurrentDraftToPersistentSchedule() },
                        enabled = draft.isNotBlank() || staged.isNotEmpty(),
                    )
                    DropdownMenuItem(
                        { Text("成果验收与补缺（预期/部分完成）") },
                        { sheet = "runAcceptance" },
                    )
                    DropdownMenuItem(
                        { Text(if (demoMode) "关闭离线演示模式" else "开启离线演示模式（免密钥）") },
                        { scope.launch { container.settingsStore.setDemoMode(!demoMode) }; sheet = "" },
                    )
                    if (chat != null) {
                        DropdownMenuItem({ Text("重命名") }, { value = chat?.title.orEmpty(); sheet = "rename" })
                        DropdownMenuItem({ Text("撤销本对话的网站授权") }, { vm.revoke(); sheet = "" }, enabled = idle && approvals.any { it.scope.startsWith("SITE:") })
                        DropdownMenuItem({ Text("删除对话", color = MaterialTheme.colorScheme.error) }, { sheet = "delete" }, enabled = idle)
                    }
                    DropdownMenuItem({ Text("设置") }, { sheet = ""; onNavigate("settings") })
                }
            }
        })
    }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).imePadding()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                AssistChip(onClick = { sheet = "model"; vm.loadModels() }, label = { Text(if (activeProfile.id == "deepseek") model else "${activeProfile.label} · $model") }, enabled = idle,
                    trailingIcon = { Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(16.dp)) })
                FilterChip(selected = permissionMode != AgentPermissionMode.CHAT, onClick = { sheet = "permission" },
                    label = { Text(unifiedModeTitle(permissionMode)) },
                    leadingIcon = {
                        Icon(
                            when (permissionMode) {
                                AgentPermissionMode.CHAT -> Icons.Outlined.ChatBubbleOutline
                                AgentPermissionMode.PLAN -> Icons.Outlined.FactCheck
                                AgentPermissionMode.AUTO_EDIT -> Icons.Outlined.EditNote
                                AgentPermissionMode.ASK -> Icons.Outlined.Shield
                            },
                            contentDescription = null, modifier = Modifier.size(16.dp),
                        )
                    })
                if (all.isNotEmpty()) AssistChip(onClick = { sheet = "branches" }, label = { Text("分支 $branches") }, enabled = idle,
                    leadingIcon = { Icon(Icons.Outlined.AccountTree, null, Modifier.size(16.dp)) })
                if (branches > 1) AssistChip(onClick = { sheet = "branchCompare" }, label = { Text("分支对比") },
                    leadingIcon = { Icon(Icons.Outlined.CompareArrows, null, Modifier.size(16.dp)) })
                if (demoMode) AssistChip(onClick = { sheet = "model" }, label = { Text("演示模式") },
                    leadingIcon = { Icon(Icons.Outlined.Science, null, Modifier.size(16.dp)) })
                if (running) TextButton({ onNavigate("tasks") }) { Text(task?.step.orEmpty()) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (messages.isEmpty() && !running) {
                    var showWelcomeBackup by remember { mutableStateOf(false) }
                    Column(
                        Modifier.align(Alignment.Center).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(if (taskMode) "今天想完成什么？" else "从这里开始", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (demoMode) "离线演示模式已开启：可直接进入示例档案体验，或选择其他入口。"
                            else "选择一种方式开始使用；示例档案会自动开启离线演示，无需密钥。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    val ids = container.enableOfflineDemoAndSeedArchive()
                                    ids.firstOrNull()?.let { onNavigate("chat/${Uri.encode(it)}") }
                                }
                            },
                        ) { Text("立即体验（离线演示示例）") }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    val ids = container.enableOfflineDemoAndSeedArchive()
                                    ids.firstOrNull()?.let { onNavigate("chat/${Uri.encode(it)}") }
                                }
                            },
                        ) { Text("生成演示档案") }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { onNavigate("settings") }) { Text("连接 AI 服务") }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { onNavigate("import") }) { Text("导入历史对话") }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { showWelcomeBackup = true }) { Text("恢复已有数据") }
                        TextButton(onClick = { onNavigate(if (taskMode) "files" else "history") }) { Text(if (taskMode) "工作区文件" else "查看历史") }
                        val vLines = remember { com.example.dalyoko.versionDisplayLines(com.example.dalyoko.AppBuildInfo.fromContext(context)) }
                        Text(vLines.joinToString("\n"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (showWelcomeBackup) {
                            com.example.dalyoko.ui.settings.BackupRestoreDialog(container = container, onClose = { showWelcomeBackup = false })
                        }
                    }
                } else Timeline(messages, all, attachments, approvals, running, task?.streamingContent.orEmpty(),
                    task?.streamingReasoning.orEmpty(), onSelect = vm::select,
                    onEdit = { editId = it.id; value = it.content; sheet = "edit" }, onRetry = { vm.prepare(retry = it) },
                    onContinue = { vm.select(it.id); focus.requestFocus() })
            }
            val latestRun by vm.latestRun.collectAsStateWithLifecycle()
            if (latestRun?.status == com.example.dalyoko.data.local.RunStatuses.TRUNCATED && !running) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("truncated-banner"),
                ) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "回答已截断：达到单次输出上限，已输出内容已保留，不会自动追加扣费调用。",
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = {
                            if (autoSkipContinueConfirm) vm.continueTruncatedConfirmed() else showContinueConfirm = true
                        }) { Text("继续生成") }
                    }
                }
            }
            val issue = localError ?: task?.error
            var showRetryCostConfirm by remember { mutableStateOf(false) }
            if (issue != null || !key) {
                val guide = remember(issue) { com.example.dalyoko.harness.guideForError(issue) }
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                issue ?: "尚未为 ${activeProfile.label} 配置 API 密钥。配置密钥或开启离线演示后即可发送。",
                                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = if (issue != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (issue != null) {
                                Text("${guide.title}｜${guide.detail}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        TextButton(vm::clearError) { Text("关闭") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!key) {
                            TextButton({ onNavigate("settings") }) { Text("设置密钥") }
                        } else {
                            if (guide.kind in setOf("OPEN_API_SETTINGS", "BALANCE_INSUFFICIENT", "STORAGE_FULL")) {
                                TextButton({ onNavigate("settings") }) { Text(if (guide.kind == "BALANCE_INSUFFICIENT") "设置" else guide.actionLabel.take(8)) }
                            }
                            if (guide.kind in setOf("MODEL_UNAVAILABLE", "IMAGE_MODEL_UNSUPPORTED")) {
                                TextButton({ sheet = "model"; vm.loadModels() }) { Text("切换模型") }
                            }
                            if (guide.kind == "COMPACT_CONTEXT") {
                                TextButton({ sheet = "contextEditor" }, enabled = idle) { Text("去压缩上下文") }
                            }
                            if (messages.isNotEmpty() && task?.error != null) {
                                TextButton({
                                    scope.launch {
                                        if (vm.isLastErrorRetryCostUncertain()) showRetryCostConfirm = true else vm.retryLastErrorSuspend()
                                    }
                                }, enabled = idle) { Text("重试") }
                            }
                        }
                    }
                }
            }
            if (showRetryCostConfirm) {
                AlertDialog(
                    onDismissRequest = { showRetryCostConfirm = false },
                    title = { Text("重试前确认可能重复计费") },
                    text = { Text("上次请求的模型调用已发出或存在未结算预留，服务端最终用量尚未完全确认。直接重试可能再次产生模型费用（详情见费用账本「待核对/已预留」项）。是否继续？") },
                    confirmButton = {
                        TextButton(onClick = { showRetryCostConfirm = false; scope.launch { vm.retryLastErrorSuspend() } }) { Text("确认承担风险重试") }
                    },
                    dismissButton = { TextButton(onClick = { showRetryCostConfirm = false }) { Text("先看账本/取消") } },
                )
            }
            if (queued.isNotEmpty()) {
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "待发送队列 · ${queued.size} 条" + when {
                                    queued.any { it.status == "QUEUED" } && running -> "（本轮自然完成后自动续发）"
                                    queued.any { it.status == "QUEUED" } -> "（空闲时将复核后自动续发）"
                                    else -> "（已暂停，需重新确认）"
                                },
                                Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                            )
                            TextButton(onClick = vm::clearQueue, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                Text("清空", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        queued.forEach { item ->
                            Column(Modifier.fillMaxWidth()) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        item.text.ifBlank { "[附件] ${item.attachments.size} 个文件" },
                                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    TextButton(
                                        onClick = { vm.sendQueuedNow(item.id) },
                                        enabled = item.status != "ADMITTED",
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Text(
                                            when (item.status) {
                                                "QUEUED" -> "立即发送"
                                                "ADMITTED" -> "发送中…"
                                                else -> "复核发送"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                    IconButton(onClick = { vm.removeQueued(item.id) }, modifier = Modifier.size(30.dp)) {
                                        Icon(Icons.Outlined.Close, "移除该排队消息", Modifier.size(16.dp))
                                    }
                                }
                                val meta = listOfNotNull(
                                    item.providerLabel.takeIf { it.isNotBlank() }?.let { "服务商：$it" },
                                    item.pauseReason,
                                ).joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    Text(meta, style = MaterialTheme.typography.labelSmall,
                                        color = if (item.pauseReason != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
            LaunchedEffect(vm) {
                vm.uiMessage.collect { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
            }
            currentPendingApprovals.take(2).forEach { req ->
                val isAsk = req.call.name == AskUserQuestionTool.TOOL_NAME
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                ) {
                    Row(
                        Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (isAsk) "模型有提问等待你处理" else "有操作审批等待你确认",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                if (isAsk) "可去回答，或拒绝跳过并结束本轮等待" else "任务正在等待，可去处理或直接拒绝",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { container.taskCoordinator.reopenApproval(req.id) }) {
                            Text(if (isAsk) "去回答" else "去处理")
                        }
                        TextButton(onClick = { container.taskCoordinator.resolveApproval(req.id, ApprovalDecision.DENY) }) {
                            Text(if (isAsk) "拒绝跳过" else "拒绝")
                        }
                    }
                }
            }
            if (showContextBanner) {
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.tertiaryContainer,
                ) {
                    Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("上下文已用约 ${(contextRatio * 100).toInt()}%，接近窗口上限", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                        TextButton(onClick = { vm.compactContext() }, enabled = idle && !compacting) { Text("立即压缩") }
                        IconButton(onClick = { vm.dismissContextBanner() }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Outlined.Close, "关闭上下文提示", Modifier.size(16.dp))
                        }
                    }
                }
            }
            if (compacting) {
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("正在压缩上下文为新检查点分支…（原分支完整保留）", style = MaterialTheme.typography.labelMedium)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
            if ((scheduledTasks.isNotEmpty() || allScheduledTasks.isNotEmpty()) && sheet.isEmpty()) {
                Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 4.dp).heightIn(max = 210.dp).verticalScroll(rememberScrollState())) {
                    PersistentScheduleCard(
                        tasks = scheduledTasks,
                        allTasks = allScheduledTasks,
                        onConfirm = { vm.confirmScheduledTask(it) },
                        onStop = { vm.stopScheduledTask(it) },
                        onDelete = { vm.deleteScheduledTask(it) },
                        onRebind = { vm.rebindScheduledTask(it) },
                        onOpenAll = { onNavigate("persistent-tasks") },
                    )
                }
            }
            if (todos.isNotEmpty() && slashMatches.isEmpty()) {
                TodoPlanCard(items = todos, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp))
            }
            if (slashMatches.isNotEmpty() && !running) {
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp), tonalElevation = 3.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.heightIn(max = 232.dp).verticalScroll(rememberScrollState())) {
                        slashMatches.forEach { cmd ->
                            Row(
                                Modifier.fillMaxWidth().height(56.dp).clickable { runSlash(cmd, "") }.padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(cmd.fullTrigger, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelLarge, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.width(98.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(cmd.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1)
                                    Text(cmd.description, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
            latestV8Spec?.let { vs ->
                TextButton(
                    onClick = { sheet = "runAcceptance" },
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 2.dp).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(
                        "成果验收：${vs.statusLabel} · 未交付 ${vs.expectedCount - vs.deliveredCount} 项（点击查看原因与补缺）",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (vs.status == RunAcceptanceStatuses.VERIFIED_ALL) com.example.dalyoko.ui.statusSuccessColor() else MaterialTheme.colorScheme.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (failedDraftList.isNotEmpty()) {
                Surface(
                    Modifier.padding(horizontal = 12.dp, vertical = 2.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp), tonalElevation = 1.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "有 ${failedDraftList.size} 条消息入队失败或未能恢复已单独保存（不会自动发送）",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        )
                        failedDraftList.take(5).forEach { item ->
                            var expanded by remember(item.key) { mutableStateOf(false) }
                            Column(Modifier.fillMaxWidth()) {
                                Text(
                                    item.text.ifBlank { "（纯附件草稿）" },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = if (expanded) 20 else 2, overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${item.attachments.size} 个可读附件" + if (item.missingCount > 0) "（另有 ${item.missingCount} 项附件缺失/清单损坏，重试已默认拦截）" else "" +
                                        (if (item.attachments.isNotEmpty()) "：" + item.attachments.take(3).joinToString("、") { it.fileName } else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (item.missingCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "查看内容") }
                                    TextButton(onClick = { vm.restoreFailedDraft(item.key) }) { Text("恢复草稿") }
                                    TextButton(onClick = { vm.retryFailedDraft(item.key) }) { Text("重试入队") }
                                    if (item.missingCount > 0 && item.attachments.isNotEmpty()) {
                                        TextButton(onClick = { vm.retryFailedDraftAllowMissing(item.key) }) { Text("确认仅发可读项") }
                                    }
                                    TextButton(onClick = { vm.deleteFailedDraft(item.key) }) { Text("删除") }
                                }
                            }
                        }
                        if (failedDraftList.size > 5) {
                            Text("其余 ${failedDraftList.size - 5} 条请先处理上方记录后查看", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            BudgetSummaryBar(
                preview = budgetPreview, scopeLimit = previewScopeLimit, maxOutputTokens = maxOutputBudget,
                onScopeLimitChange = { vm.previewScopeLimit.value = it },
                onMaxOutputChange = { n -> scope.launch { container.settingsStore.setMaxOutputTokensBudget(n) } },
            )
            Surface(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp).fillMaxWidth(),
                shape = RoundedCornerShape(24.dp), tonalElevation = 2.dp, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(6.dp)) {
                    if (staged.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        staged.forEach { a -> InputChip(selected = true, onClick = { vm.remove(a) }, enabled = idle,
                            label = { Text(a.fileName, Modifier.widthIn(max = 160.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { Icon(Icons.Outlined.Close, "移除附件", Modifier.size(16.dp)) }) }
                    }
                    TextField(value = draft, onValueChange = { vm.draft.value = it }, modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        placeholder = { Text(if (running) "生成中可直接输入：↳=插话续本轮，⚡=打断，↑=排队…" else if (permissionMode == AgentPermissionMode.PLAN) "计划模式（只读）：输入 / 查看命令…" else if (taskMode) "描述任务或指定工作区文件…" else "发送消息…（输入 / 唤起命令）") }, maxLines = 5,
                        readOnly = false, colors = TextFieldDefaults.colors(focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent, focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent))
                    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ picker.launch(arrayOf("*/*")) }, enabled = idle) { Icon(Icons.Outlined.AttachFile, "添加附件") }
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(selected = taskMode, onClick = { sheet = "permission" },
                                label = { Text(unifiedModeTitle(permissionMode)) }, leadingIcon = { Icon(if (taskMode) Icons.Outlined.Build else Icons.Outlined.ChatBubbleOutline, null, Modifier.size(16.dp)) })
                            AssistChip(onClick = { sheet = "thinking" }, label = { Text("思考 · ${modes[thinking]}") })
                        }
                        if (running) {
                            IconButton(onClick = vm::stop, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.Stop, "停止当前回复", Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(4.dp))
                            OutlinedIconButton(
                                onClick = vm::steerDraft,
                                enabled = draft.isNotBlank() && staged.isEmpty(),
                                shape = CircleShape, modifier = Modifier.size(36.dp),
                            ) { Icon(Icons.Outlined.SubdirectoryArrowRight, "插话并继续当前回合", Modifier.size(18.dp)) }
                            Spacer(Modifier.width(4.dp))
                            OutlinedIconButton(
                                onClick = vm::interruptAndSendDraft,
                                enabled = draft.isNotBlank() || staged.isNotEmpty(),
                                shape = CircleShape, modifier = Modifier.size(36.dp),
                            ) { Icon(Icons.Outlined.Bolt, "打断并立即发送", Modifier.size(18.dp)) }
                            Spacer(Modifier.width(4.dp))
                            FilledIconButton(
                                onClick = vm::enqueueDraft,
                                enabled = draft.isNotBlank() || staged.isNotEmpty(),
                                shape = CircleShape, modifier = Modifier.size(36.dp),
                            ) { Icon(Icons.AutoMirrored.Filled.Send, "排队发送", Modifier.size(18.dp)) }
                        } else {
                            FilledIconButton(onClick = {
                                val slash = SlashCommandCatalog.parse(draft, skills)
                                if (slash != null) runSlash(slash.first, slash.second)
                                else if (!key) onNavigate("settings") else vm.prepare()
                            }, enabled = idle && !compacting && (draft.isNotBlank() || staged.isNotEmpty()), shape = CircleShape) {
                                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Icon(Icons.AutoMirrored.Filled.Send, "发送", Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
    when (sheet) {
        "branches" -> BranchExplorer(all, chat?.currentLeafId, { vm.select(it); sheet = "" }, { sheet = "" })
        "branchCompare" -> BranchCompareSheet(
            allMessages = all,
            currentLeafId = chat?.currentLeafId,
            onSelectBranch = { target -> sheet = ""; vm.selectBranchLeaf(target) },
            onDismiss = { sheet = "" },
        )
        "thinking", "model" -> ModalBottomSheet(onDismissRequest = { sheet = "" }) {
            val isModel = sheet == "model"
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp)) {
                Text(if (isModel) "选择模型" else "思考强度", style = MaterialTheme.typography.titleLarge)
                if (isModel && loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                val options = if (isModel) (listOf(model) + models).distinct().associateWith { it } else modes
                options.forEach { (id, label) ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = idle) {
                        if (isModel) vm.chooseModel(id) else vm.thinking.value = id
                        sheet = ""
                    }.padding(vertical = 18.dp)) {
                        Text(label, Modifier.weight(1f))
                        if (id == (if (isModel) model else thinking)) Icon(Icons.Outlined.Check, "当前", tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (isModel) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("离线演示模式（免 API Key）", style = MaterialTheme.typography.bodyLarge)
                            Text("本地合成流式回复与只读演示工具，不发送任何网络请求。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = demoMode, onCheckedChange = { enabled -> scope.launch { container.settingsStore.setDemoMode(enabled) } })
                    }
                    TextButton(onClick = {
                        scope.launch {
                            val ids = container.demoArchiveSeeder.seed()
                            sheet = ""
                            ids.firstOrNull()?.let { onNavigate("chat/${Uri.encode(it)}") }
                        }
                    }) { Text("生成本地演示分支档案并进入") }
                    TextButton({ sheet = ""; onNavigate("settings") }) { Text("配置模型和密钥") }
                }
            }
        }
        "permission" -> ModalBottomSheet(onDismissRequest = { sheet = "" }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp)) {
                Text("权限模式", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("聊天零工具、零工作区注入；计划只读；执行可写入当前工作区，Shell 与设备操作始终逐次确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp))
                val options = listOf(
                    AgentPermissionMode.CHAT to AgentPermissionMode.CHAT.summary,
                    AgentPermissionMode.PLAN to AgentPermissionMode.PLAN.summary,
                    AgentPermissionMode.ASK to "执行模式：开放当前工作区工具。子代理默认关闭，可在设置中单独开启。",
                )
                options.forEach { (mode, summary) ->
                    val selected = if (mode == AgentPermissionMode.ASK) {
                        permissionMode == AgentPermissionMode.ASK || permissionMode == AgentPermissionMode.AUTO_EDIT
                    } else permissionMode == mode
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = idle) { vm.setPermissionMode(mode); if (mode != AgentPermissionMode.ASK) sheet = "" }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                when (mode) {
                                    AgentPermissionMode.CHAT -> "聊天"
                                    AgentPermissionMode.PLAN -> "计划"
                                    else -> "执行"
                                },
                                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                            )
                            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (selected) Icon(Icons.Outlined.Check, "当前模式", tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (permissionMode == AgentPermissionMode.ASK || permissionMode == AgentPermissionMode.AUTO_EDIT) {
                    Text("执行子选项", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
                    listOf(AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT).forEach { sub ->
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp).clickable(enabled = idle) {
                                vm.setPermissionMode(sub); sheet = ""
                            }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(if (sub == AgentPermissionMode.ASK) "逐次确认" else "自动改工作区文件",
                                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (sub == AgentPermissionMode.ASK) "写入文件、联网、Shell 与设备操作前都单独确认"
                                    else "仅自动写入工作区文件（不逐次确认写入）；Shell 与设备操作仍需逐次确认",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (permissionMode == sub) Icon(Icons.Outlined.Check, "当前子选项", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                Spacer(Modifier.size(24.dp))
            }
        }
        "slashHelp" -> ModalBottomSheet(onDismissRequest = { sheet = "" }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp)) {
                Text("Slash 命令速查", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("输入框输入 / 即可实时筛选；带参数命令（如 /compact 保留化学数据）直接回车发送。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp))
                SlashCommandCatalog.all.forEach { cmd ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(cmd.fullTrigger, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.widthIn(min = 92.dp))
                        Text(cmd.description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.size(24.dp))
            }
        }
        "edit", "rename", "delete" -> AlertDialog(onDismissRequest = { sheet = "" }, title = {
            Text(when (sheet) { "edit" -> "编辑并新建分支"; "rename" -> "重命名对话"; else -> "删除这段对话？" })
        }, text = {
            if (sheet == "delete") Text("本机的全部分支、审批和任务记录会一起删除。")
            else Column {
                OutlinedTextField(value, { value = it }, maxLines = 8, modifier = Modifier.fillMaxWidth())
                if (sheet == "edit") Text("原消息和分支保留。原附件会随新提问保留。", style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = { TextButton({
            when (sheet) { "edit" -> vm.prepare(edit = edit, edited = value); "rename" -> vm.rename(value); else -> vm.delete(onNew) }
            sheet = ""
        }, enabled = idle && (sheet == "delete" || value.isNotBlank())) { Text(when (sheet) { "delete" -> "删除"; "edit" -> "继续发送"; else -> "保存" }) } },
            dismissButton = { TextButton({ sheet = "" }) { Text("取消") } })
    }
    if (sheet == "contextEditor") ContextEditorSheet(vm, onClose = { sheet = "" })
    if (sheet == "memoryCenter") MemoryCenterDialog(vm, onClose = { sheet = "" })
    if (sheet == "runAcceptance") {
        RunAcceptanceSheet(container, conversationId, task?.runId, onClose = { sheet = "" })
    }
    val pendingReviewState by vm.pendingReview.collectAsStateWithLifecycle()
    pendingReviewState?.let { review ->
        SendReviewDialog(
            review = review,
            onConfirm = { vm.confirmPendingReview() },
            onDismiss = { vm.cancelPendingReview() },
            onDisableFutureReviews = {
                scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoApproveSendReview(true) } }
                vm.confirmPendingReview()
            },
        )
    }
    val manualDiffState by vm.manualSnapshotDiffReview.collectAsStateWithLifecycle()
    manualDiffState?.let { diffReview ->
        ManualSnapshotDiffDialog(
            review = diffReview,
            onConfirm = { vm.confirmManualSnapshotDiffSend(useOriginalBranch = true, expectedReviewId = diffReview.reviewId) },
            onDismiss = { vm.cancelManualSnapshotDiffSend() },
            onSendToCurrentBranch = { vm.confirmManualSnapshotDiffSend(useOriginalBranch = false, expectedReviewId = diffReview.reviewId) },
        )
    }
    if (showContinueConfirm) {
        var estimateText by remember { mutableStateOf("正在计算新增预计费用…") }
        LaunchedEffect(Unit) { estimateText = vm.previewContinueTruncatedEstimate() }
        AlertDialog(
            onDismissRequest = { showContinueConfirm = false },
            title = { Text("继续生成被截断的回答？") },
            text = {
                Column {
                    Text("$estimateText\n\n仅在确认后手动发起一次新的模型请求，不会自动追加调用。")
                    TextButton(onClick = {
                        scope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoSkipContinueConfirm(true) } }
                        showContinueConfirm = false
                        vm.continueTruncatedConfirmed()
                    }) { Text("直接继续，以后不再弹此确认") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showContinueConfirm = false
                    vm.continueTruncatedConfirmed()
                }) { Text("确认继续生成") }
            },
            dismissButton = {
                TextButton(onClick = { showContinueConfirm = false }) { Text("暂不继续") }
            },
        )
    }
    budgetBlock?.let { block ->
        BudgetChoiceDialog(
            error = block,
            onStopAndKeep = { vm.stopAndKeepBudgetResults() },
            onShrinkScope = { vm.shrinkScopeForBudget() },
            onAddBudget = { amount -> vm.addBudgetToBlockedPool(amount) },
            onDismiss = { vm.dismissBudgetBlock() },
        )
    }
}

@Composable
fun ManualSnapshotDiffDialog(
    review: com.example.dalyoko.harness.ManualSnapshotDiffReview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onSendToCurrentBranch: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发送环境已变化，请核对差异") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("消息：${review.draftPreview}", style = MaterialTheme.typography.bodySmall)
                Text("模型：${review.model} · 服务商：${review.providerLabel}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                review.diffs.forEach { d ->
                    Column {
                        Text(d.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        Text("最初入队：${d.before}", style = MaterialTheme.typography.bodySmall)
                        Text("当前发送：${d.after}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (review.diffs.any { it.field == "demoMode" }) {
                    Text("演示与真实环境切换会改变是否产生真实 API 费用，确认后才按新环境发送。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
                Text("确认后才会更新发送快照并重新校验；取消则保留原任务不变。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onSendToCurrentBranch != null && review.diffs.any { it.field == "branch" }) {
                    TextButton(onClick = { onSendToCurrentBranch.invoke() }) { Text("发到当前分支") }
                }
                TextButton(onClick = onConfirm) { Text("确认差异并发送") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("保留原任务") }
        },
    )
}
