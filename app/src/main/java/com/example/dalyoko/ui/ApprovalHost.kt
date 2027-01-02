package com.example.dalyoko.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ApprovalDecision
import com.example.dalyoko.harness.*
import com.example.dalyoko.ui.chat.DiffLinesCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable
fun ApprovalHost(container: AppContainer) {
    val pending by container.taskCoordinator.pendingApprovals.collectAsStateWithLifecycle()
    val deferred by container.taskCoordinator.deferredApprovalIds.collectAsStateWithLifecycle()
    pending.firstOrNull { it.id !in deferred }?.let { request ->
        key(request.id) { ApprovalDialog(container, request) { container.taskCoordinator.deferApproval(request.id) } }
    }
}

@Composable
fun ApprovalDialog(container: AppContainer, request: TaskApproval, dismiss: () -> Unit) {
    if (request.call.name == AskUserQuestionTool.TOOL_NAME) {
        val questions = remember(request.id) { runCatching { AskQuestionCodec.parse(request.call.argumentsJson) }.getOrNull() }
        if (questions != null) {
            val autoSkipAsk by container.settingsStore.autoSkipAskUserQuestion.collectAsStateWithLifecycle(initialValue = false)
            if (autoSkipAsk) {
                LaunchedEffect(request.id) {
                    container.taskCoordinator.resolveApproval(request.id, ApprovalDecision.DENY)
                }
            } else {
                val askScope = rememberCoroutineScope()
                AskUserQuestionDialog(
                    questions = questions,
                    onSubmit = { json -> container.taskCoordinator.resolveQuestionAnswers(request.id, json) },
                    onDeny = { container.taskCoordinator.resolveApproval(request.id, ApprovalDecision.DENY) },
                    dismiss = dismiss,
                    onDisableFutureQuestions = {
                        askScope.launch { withContext(Dispatchers.IO) { container.settingsStore.setAutoSkipAskUserQuestion(true) } }
                        container.taskCoordinator.resolveApproval(request.id, ApprovalDecision.DENY)
                    },
                )
            }
        } else {
            LaunchedEffect(request.id) {
                container.taskCoordinator.resolveApproval(request.id, ApprovalDecision.DENY)
                dismiss()
            }
        }
        return
    }
    if (request.exitPlanContent != null) {
        ExitPlanApprovalDialog(container, request, dismiss)
        return
    }
    val chat by remember(request.id) { container.repository.observeConversation(request.conversationId) }.collectAsStateWithLifecycle(null)
    fun respond(choice: ApprovalDecision) {
        container.taskCoordinator.resolveApproval(request.id, choice)
        dismiss()
    }
    val isFileTool = request.spec.name == "files_edit" || request.spec.name == "files_write"
    val isExportTool = request.spec.name == FileExportTool.TOOL_NAME
    val action = when (request.spec.risk) {
        ToolRisk.WRITE -> when {
            isExportTool -> if (request.overwrites) "导出并覆盖同名文件" else "导出 PDF/Word 文件"
            isFileTool -> "修改工作区文件"
            request.overwrites -> "覆盖已有文件"
            else -> "写入工作区"
        }
        ToolRisk.EXECUTE -> "执行终端命令"
        ToolRisk.NETWORK -> "访问网站"
        ToolRisk.DEVICE -> "操作手机"
        ToolRisk.CONTROL -> "执行控制操作"
        ToolRisk.READ_ONLY -> "读取数据"
    }
    val params = remember(request.id) { runCatching {
        val json = Json { prettyPrint = true }
        json.encodeToString(JsonElement.serializer(), json.parseToJsonElement(request.call.argumentsJson))
    }.getOrDefault(request.call.argumentsJson) }
    val editPreview by produceState<EditPreview?>(initialValue = null, request.id) {
        if (isFileTool) {
            value = withContext(Dispatchers.IO) {
                computeEditPreview(
                    request.spec.name,
                    request.call.argumentsJson,
                    workspaceProvider = {
                        val cr = request.customWorkspaceRoot
                        if (cr != null) WorkspaceFiles(java.io.File(cr))
                        else if (request.offlineDemo) WorkspaceFiles.demoWorkspace()
                        else WorkspaceFiles.appWorkspace()
                    },
                )
            }
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("允许$action？") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${chat?.title.orEmpty()} · 本机", style = MaterialTheme.typography.titleSmall)
            Text(request.spec.name, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            request.site?.let { Text("目标：$it") }
            if (request.spec.risk == ToolRisk.EXECUTE) Text("命令拥有应用自身的权限，可能访问工作区外的应用数据。", color = MaterialTheme.colorScheme.error)
            if (request.overwrites && isFileTool) Text("原文件内容会被替换；下方红绿 Diff 为本次真实改动预览。", color = MaterialTheme.colorScheme.error)
            if (isExportTool) Text("将把 Markdown 渲染为真实二进制 PDF/Word 文件原子写入工作区（非文本行级修改）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (request.spec.risk == ToolRisk.DEVICE) {
                val summary = remember(request.id) { DeviceActionPlanner.summaryFor(request.spec.name, request.call.argumentsJson) }
                if (summary != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(summary, Modifier.padding(10.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            val preview = editPreview
            if (preview != null && preview.error == null) {
                DiffLinesCard(preview.title, preview.lines, preview.added, preview.deleted, maxHeight = 260.dp)
            } else if (preview?.error != null) {
                Text("预览提示：${preview.error}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Text(params, style = MaterialTheme.typography.bodySmall)
            } else if (isFileTool) {
                Text("正在计算行级 Diff 预览…", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Text(params, style = MaterialTheme.typography.bodySmall)
            }
            val revInfo = remember(request.id, request.overwrites) {
                describeOperationReversibility(request.spec.name, request.call.argumentsJson, request.overwrites)
            }
            Text(reversibilityBadgeText(revInfo), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Text("可稍后在任务记录中处理，5 分钟后自动拒绝。", style = MaterialTheme.typography.labelSmall)
        }
    }, confirmButton = {
        TextButton({ respond(ApprovalDecision.ALLOW_ONCE) }) { Text("允许本次") }
        if (request.site != null) TextButton({ respond(ApprovalDecision.ALLOW_CONVERSATION) }) { Text("本对话允许此站") }
    }, dismissButton = {
        TextButton(dismiss) { Text("稍后") }
        TextButton({ respond(ApprovalDecision.DENY) }) { Text("拒绝") }
    })
}

@Composable
fun AskUserQuestionDialog(
    questions: List<AskQuestion>,
    onSubmit: (String) -> Unit,
    onDeny: () -> Unit,
    dismiss: () -> Unit,
    onDisableFutureQuestions: (() -> Unit)? = null,
) {
    var selected by remember(questions) { mutableStateOf(List(questions.size) { emptySet<String>() }) }
    var custom by remember(questions) { mutableStateOf(List(questions.size) { "" }) }
    val canSubmit = questions.indices.all { idx -> selected[idx].isNotEmpty() || custom[idx].isNotBlank() }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("模型向你提问") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                questions.forEachIndexed { idx, q ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (q.header.isNotBlank()) {
                            Text(q.header, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(q.question, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (q.multiSelect) "可多选" else "单选",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        q.options.forEach { opt ->
                            val checked = opt.label in selected[idx]
                            Row(
                                modifier = Modifier.fillMaxWidth().toggleable(
                                    value = checked,
                                    onValueChange = {
                                        selected = selected.toMutableList().also { list ->
                                            list[idx] = when {
                                                !q.multiSelect && it -> setOf(opt.label)
                                                it -> selected[idx] + opt.label
                                                else -> selected[idx] - opt.label
                                            }
                                        }
                                    },
                                ).padding(vertical = 4.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (q.multiSelect) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                } else {
                                    RadioButton(selected = checked, onClick = null)
                                }
                                Column {
                                    Text(opt.label, style = MaterialTheme.typography.bodyMedium)
                                    if (opt.description.isNotBlank()) {
                                        Text(opt.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = custom[idx],
                            onValueChange = { v -> custom = custom.toMutableList().also { it[idx] = v } },
                            label = { Text("补充说明（可选）") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = false,
                            maxLines = 3,
                        )
                    }
                }
                Button(
                    onClick = {
                        val answers = questions.mapIndexed { idx, q ->
                            val ordered = q.options.map { it.label }.filter { it in selected[idx] }
                            AskAnswer(q.question, ordered, custom[idx].trim())
                        }
                        onSubmit(AskQuestionCodec.buildResultJson(answers))
                        dismiss()
                    },
                    enabled = canSubmit,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("提交回答") }
                TextButton(
                    onClick = {
                        onDeny()
                        dismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("拒绝并跳过") }
                Text(
                    "点「稍后回答」或外部收起后，可在输入框上方「待你处理」横幅随时去回答或一键拒绝跳过。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onDisableFutureQuestions != null) {
                    TextButton(onClick = onDisableFutureQuestions, modifier = Modifier.fillMaxWidth()) {
                        Text("以后自动跳过提问，不再弹窗（本次直接跳过）")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(dismiss) { Text("稍后回答") } },
    )
}

@Composable
private fun ExitPlanApprovalDialog(container: AppContainer, request: TaskApproval, dismiss: () -> Unit) {
    val permissionState by container.settingsStore.permissionState
        .collectAsStateWithLifecycle(initialValue = AgentPermissionMode.PLAN to (request.permissionRevision ?: 0L))
    val promptRevision = request.permissionRevision ?: 0L
    val stale = permissionState.second != promptRevision || permissionState.first != AgentPermissionMode.PLAN

    fun respond(choice: ApprovalDecision) {
        container.taskCoordinator.resolveApproval(request.id, choice)
        dismiss()
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("批准实施计划并退出计划模式？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("模型已通过 exit_plan_mode 提交实施计划。批准后只读计划限制解除，并按你选择的档位执行。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Text(
                        request.exitPlanContent.orEmpty(),
                        modifier = Modifier.padding(10.dp).heightIn(max = 210.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (stale) {
                    Text(
                        "检测到权限档位在审批期间已被手动修改（版本号已变化）。为防止批准过期计划，本次批准已锁定，请让模型重新提交。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else {
                    Button(onClick = { respond(ApprovalDecision.PLAN_APPROVE_AUTO_EDIT) }, modifier = Modifier.fillMaxWidth()) {
                        Text("批准并切到「自动改文件」执行")
                    }
                    OutlinedButton(onClick = { respond(ApprovalDecision.PLAN_APPROVE_ASK) }, modifier = Modifier.fillMaxWidth()) {
                        Text("批准并切到「逐次确认」执行")
                    }
                    TextButton(onClick = { respond(ApprovalDecision.PLAN_CONTINUE) }, modifier = Modifier.fillMaxWidth()) {
                        Text("继续完善计划（留在计划模式）")
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            Row {
                TextButton(dismiss) { Text("稍后处理") }
                if (stale) TextButton({ respond(ApprovalDecision.DENY) }) { Text("忽略本次") }
            }
        },
    )
}
