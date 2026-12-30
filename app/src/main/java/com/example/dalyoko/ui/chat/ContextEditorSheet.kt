package com.example.dalyoko.ui.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.harness.ContextToolGroups
import com.example.dalyoko.harness.ConversationSegment
import com.example.dalyoko.harness.EditableContextEngine
import com.example.dalyoko.harness.SummarySourceItem

data class ContextEditorDraft(
    val focus: String = "",
    val explicitSegmentKeys: Set<String> = emptySet(),
    val recentTurns: Int = 3,
    val selectedToolGroups: Set<String> = ContextToolGroups.DEFAULT_KEYS,
    val selectedAttachmentIds: Set<String> = emptySet(),
    val browseLeafId: String? = null,
)

data class ContextPreview(
    val branchMessageCount: Int = 0,
    val segmentCount: Int = 0,
    val selectedSegmentCount: Int = 0,
    val cachedSegmentCount: Int = 0,
    val v4Tokens: Long = 0L,
    val estimatedV6Tokens: Long = 0L,
    val reductionRatio: Double = 0.0,
    val explicitRefCount: Int = 0,
    val selectionWarning: String? = null,
)

@Composable
fun ContextEditorSheet(vm: ChatViewModel, onClose: () -> Unit) {
    val draft by vm.contextEditorDraft.collectAsState()
    val pins by vm.contextPins.collectAsState()
    val refs by vm.contextRefs.collectAsState()
    val path by vm.path.collectAsState()
    val all by vm.all.collectAsState()
    val conversation by vm.conversation.collectAsState()
    val attachments by vm.attachments.collectAsState()
    val compacting by vm.compacting.collectAsState()
    val summaryItems by vm.lastCheckpointSummaryItems.collectAsState()
    val localError by vm.localError.collectAsState()

    var pinInput by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ContextPreview?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var showAllAtts by remember { mutableStateOf(false) }
    var peekState by remember { mutableStateOf<Triple<String, String?, List<MessageEntity>>?>(null) }
    var peekLoadingId by remember { mutableStateOf<String?>(null) }
    var peekRequest by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var sourceListItem by remember { mutableStateOf<SummarySourceItem?>(null) }
    val previewTick by vm.contextPreviewTick.collectAsState()

    LaunchedEffect(Unit) { vm.loadContextEditorDefaults() }

    LaunchedEffect(peekRequest) {
        val req = peekRequest ?: return@LaunchedEffect
        peekLoadingId = req.first
        try {
            val ctx = vm.loadSourcePeek(req.first, req.second)
            if (ctx.isEmpty()) notice = "未找到该原文消息（可能已删除）" else peekState = Triple(req.first, req.second, ctx)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } finally {
            peekLoadingId = null
        }
    }

    fun openSourcePeek(messageId: String, branchLeafId: String?) {
        peekRequest = messageId to branchLeafId
    }

    LaunchedEffect(draft, previewTick, pins, refs) {
        preview = try { vm.computeContextPreview() } catch (ce: kotlinx.coroutines.CancellationException) { throw ce } catch (e: Exception) { null }
    }

    val currentLeafId = conversation?.currentLeafId
    val parentIds = all.mapNotNull { it.parentId }.toSet()
    val otherLeaves = all.filter { it.id !in parentIds && it.role != MessageRoles.TOOL && it.id != currentLeafId }
        .sortedByDescending { it.createdAt }.take(6)
    val browseLeaf = draft.browseLeafId?.takeIf { id -> otherLeaves.any { it.id == id } } ?: otherLeaves.firstOrNull()?.id
    val browsePath = remember(browseLeaf, all) {
        if (browseLeaf == null) emptyList() else reconstructPath(all, browseLeaf).filter { it.role != MessageRoles.TOOL }.takeLast(12)
    }
    val explicitRefIds = refs.filter { it.kind == "MESSAGE" }.map { it.targetId }.toSet()

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("可编辑上下文（/compact 升级）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (localError != null) Text(localError.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                notice?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }

                Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f), shape = MaterialTheme.shapes.small) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("发送预览（同口径 Token 估算）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                        val p = preview
                        if (p != null) {
                            Text("当前分支 ${p.branchMessageCount} 条消息 · 本机分段 ${p.segmentCount} 段 · 选中摘要 ${p.selectedSegmentCount} 段（缓存复用 ${p.cachedSegmentCount} 段，其余 ${(p.selectedSegmentCount - p.cachedSegmentCount).coerceAtLeast(0)} 段待新生成）", style = MaterialTheme.typography.labelSmall)
                            Text("V4 完整分支约 ${p.v4Tokens} tok → 本次上下文约 ${p.estimatedV6Tokens} tok · ${com.example.dalyoko.harness.reductionSummaryText(p.reductionRatio)}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                            if (p.explicitRefCount > 0) Text("已计入 ${p.explicitRefCount} 条显式引用消息原文（与实际生成一致）", style = MaterialTheme.typography.labelSmall)
                            if (p.selectionWarning != null) Text(p.selectionWarning.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        } else Text("正在计算预览…", style = MaterialTheme.typography.labelSmall)
                        Text("默认只取当前分支；其他分支消息仅在下方显式勾选引用后才进入。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                var showMemoryCenter by remember { mutableStateOf(false) }
                OutlinedButton(onClick = { showMemoryCenter = true }, modifier = Modifier.fillMaxWidth()) { Text("当前对话记忆") }
                if (showMemoryCenter) MemoryCenterDialog(vm = vm, onClose = { showMemoryCenter = false })

                Text("固定事实 / 硬约束（逐条关联原文，可点击溯源）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(pinInput, { pinInput = it }, placeholder = { Text("添加固定约束，如：预算不超 ¥50") }, singleLine = true, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        if (pinInput.isNotBlank()) { vm.addPin(pinInput.trim()); pinInput = ""; notice = "已添加固定事实" }
                    }) { Text("添加") }
                }
                if (pins.isEmpty()) Text("暂无固定事实（也可在下方消息列表对某条消息点「固定」生成带原文来源的约束）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                pins.forEach { pin ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(pin.text, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (pin.sourceMessageId != null) "溯源消息：${pin.sourceMessageId.take(8)}" else "手动添加", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (pin.sourceMessageId != null) {
                            TextButton(onClick = { openSourcePeek(pin.sourceMessageId!!, pin.sourceBranchLeafId) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("原文", style = MaterialTheme.typography.labelSmall) }
                        }
                        TextButton(onClick = { vm.deletePin(pin.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("删", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
                    }
                }

                Text("最近几轮完整对话保留（含助手回答与工具结果）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 3, 5, 8).forEach { n ->
                        FilterChip(selected = draft.recentTurns == n, onClick = { vm.setEditorRecentTurns(n) }, label = { Text("最近 $n 轮") })
                    }
                }

                Text("按需附件（仅勾选的附件 ID 进入后续模型请求与预算）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                if (attachments.isEmpty()) Text("当前会话暂无附件", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val sortedAtts = remember(attachments, draft.selectedAttachmentIds) {
                    attachments.sortedWith(compareByDescending<com.example.dalyoko.data.local.AttachmentEntity> { it.id in draft.selectedAttachmentIds }.thenBy { it.createdAt }.thenBy { it.id })
                }
                val shownAtts = if (showAllAtts) sortedAtts else sortedAtts.take(20)
                shownAtts.forEach { att ->
                    val checked = att.id in draft.selectedAttachmentIds
                    val owner = all.firstOrNull { it.id == att.messageId }
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { vm.toggleAttachmentInEditor(att.id) })
                            Column(Modifier.weight(1f)) {
                                Text(att.fileName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val originText = if (owner != null) {
                                    "来源消息 ${att.messageId.take(8)}（${owner.role}）：${owner.content.replace('\n', ' ').take(28)}"
                                } else {
                                    "来源消息 ${att.messageId.take(8)}（不在当前分支路径）"
                                }
                                Text("$originText · ${att.sizeBytes / 1024} KB", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (sortedAtts.size > 20) {
                    TextButton(onClick = { showAllAtts = !showAllAtts }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(if (showAllAtts) "收起附件列表" else "展开全部 ${sortedAtts.size} 个附件", style = MaterialTheme.typography.labelSmall)
                    }
                }

                Text("工具组（与权限档位取交集）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ContextToolGroups.ALL.forEach { g ->
                        FilterChip(selected = g.key in draft.selectedToolGroups, onClick = { vm.toggleEditorToolGroup(g.key) }, label = { Text(g.label) })
                    }
                }

                Text("消息引用与「固定为约束」（当前分支）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                path.filter { it.role != MessageRoles.TOOL && it.content.isNotBlank() }.takeLast(5).forEach { msg ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(msg.content, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { vm.addPin(msg.content.take(120), sourceMessageId = msg.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("固定", style = MaterialTheme.typography.labelSmall) }
                    }
                }

                Text("显式引用其他分支（未勾选绝不混入）· 已选 ${explicitRefIds.size} 条", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                if (otherLeaves.isEmpty()) {
                    Text("暂无其他分支可引用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        otherLeaves.forEach { leaf ->
                            FilterChip(selected = browseLeaf == leaf.id, onClick = { vm.setEditorBrowseBranch(leaf.id) }, label = { Text("分支 ${leaf.id.take(6)}") })
                        }
                    }
                    browsePath.forEach { msg ->
                        val checked = msg.id in explicitRefIds
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { vm.toggleExplicitMessageRef(msg.id, browseLeaf, msg.content.take(40)) })
                            Text(msg.content, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                Text("本机分段索引与选段（缓存段自动复用不重请求）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(draft.focus, { vm.setEditorFocus(it) }, label = { Text("关注点关键词（选段索引匹配）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                val segs = remember(path) { com.example.dalyoko.harness.buildSegments(path) }
                segs.take(10).forEach { seg ->
                    val selected = if (draft.explicitSegmentKeys.isEmpty()) null else seg.segmentKey in draft.explicitSegmentKeys
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected ?: false, onCheckedChange = { vm.toggleEditorSegment(seg.segmentKey) })
                        Column(Modifier.weight(1f)) {
                            Text("段 ${seg.index + 1} · ${seg.title}（${seg.messageIds.size} 节点）", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("关键词：" + seg.keywords.take(4).joinToString("、"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                if (summaryItems.isNotEmpty()) {
                    HorizontalDivider()
                    Text("最近一次检查点摘要 · 逐条关联原文可跳转（${summaryItems.size} 条）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                    summaryItems.forEach { item ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(item.label, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { sourceListItem = item }, enabled = item.sourceMessageIds.isNotEmpty(), contentPadding = PaddingValues(horizontal = 4.dp)) {
                                    Text("跳原文(${item.sourceMessageIds.size})", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            Text(item.text, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    onClick = {
                        notice = "正在本机分段索引、复用缓存并生成可编辑检查点…"
                        vm.runEditableCompact(onDone = { statsText -> notice = statsText })
                    },
                    enabled = !compacting,
                ) { Text(if (compacting) "生成中…" else "生成可编辑上下文") }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("完成 / 关闭") } },
    )

    sourceListItem?.let { item ->
        AlertDialog(
            onDismissRequest = { sourceListItem = null },
            title = { Text("摘要来源列表（${item.sourceMessageIds.size} 条）", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("对应摘要句：", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelSmall)
                    Text(item.text, style = MaterialTheme.typography.bodySmall)
                    item.sourceMessageIds.forEachIndexed { idx, mid ->
                        val msg = all.firstOrNull { it.id == mid }
                        Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                            val roleName = when (msg?.role) {
                                MessageRoles.USER -> "用户"
                                MessageRoles.ASSISTANT -> "助手"
                                MessageRoles.SYSTEM -> "系统"
                                null -> "已删除"
                                else -> msg?.role ?: "未知"
                            }
                            val dateStr = msg?.let { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it.createdAt)) } ?: "-"
                            Text("${idx + 1}. [$roleName] $dateStr · 分支 ${item.sourceBranchLeafId?.take(8) ?: "-"}", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.labelSmall)
                            if (msg == null) {
                                Text("已删除（原文已不存在，不可跳转）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            } else {
                                Text(msg.content.replace('\n', ' ').take(60), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { sourceListItem = null; openSourcePeek(msg.id, item.sourceBranchLeafId) }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                        Text("查看原文", style = MaterialTheme.typography.labelSmall)
                                    }
                                    TextButton(onClick = { sourceListItem = null; vm.continueFromSourceMessage(msg.id, item.sourceBranchLeafId); onClose() }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                        Text("从这里继续", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            },
            confirmButton = { TextButton(onClick = { sourceListItem = null }) { Text("关闭") } },
        )
    }

    peekState?.let { state ->
        val (mid, leafId, ctxMsgs) = state
        val targetMsg = ctxMsgs.firstOrNull { it.id == mid } ?: ctxMsgs.lastOrNull()
        AlertDialog(
            onDismissRequest = { peekState = null; peekRequest = null },
            title = { Text("查看原文（只读，不改变续聊位置）", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("当前分支锚点保持不变；点击下方「从这里继续」才会显式切换分支。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    ctxMsgs.takeLast(12).forEach { m ->
                        val highlight = m.id == mid
                        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            val rName = when (m.role) { MessageRoles.USER -> "用户"; MessageRoles.ASSISTANT -> "助手"; MessageRoles.SYSTEM -> "系统"; else -> m.role }
                            Text("${if (highlight) "▶ " else ""}$rName · ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(m.createdAt))}", fontWeight = if (highlight) FontWeight.Bold else FontWeight.Medium, style = MaterialTheme.typography.labelSmall)
                            Text(m.content.take(if (highlight) 600 else 120), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    peekState = null
                    targetMsg?.let { vm.continueFromSourceMessage(it.id, leafId) }
                    onClose()
                }) { Text("从这里继续") }
            },
            dismissButton = { TextButton(onClick = { peekState = null; peekRequest = null }) { Text("关闭（不改位置）") } },
        )
    }
}

@Composable
fun PersistentScheduleCard(
    tasks: List<ScheduledTaskEntity>,
    allTasks: List<ScheduledTaskEntity>,
    onConfirm: (String) -> Unit,
    onStop: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRebind: (String) -> Unit = {},
    onOpenAll: () -> Unit = {},
) {
    if (tasks.isEmpty()) return
    var showAllInConv by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("本会话持久化调度队列（离开本页与重启均保留，不自动扣费）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
            val counts = ScheduleStates.DISPLAY_STATES.joinToString(" · ") { st ->
                val n = tasks.count { it.state == st }
                "${ScheduleStates.label(st)} $n"
            }
            Text("本会话统计：$counts", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            val ordered = tasks.sortedByDescending { it.updatedAt }
            val display = if (showAllInConv) ordered else ordered.take(3)
            display.forEach { t ->
                Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("[${ScheduleStates.label(t.state)}] ${t.title}", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    t.reason?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (t.state in setOf(ScheduleStates.PENDING_CONFIRM, ScheduleStates.WAITING_BUDGET, ScheduleStates.INTERRUPTED, ScheduleStates.RESULT_REVIEW)) {
                            TextButton(onClick = { onConfirm(t.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                Text(if (t.state == ScheduleStates.RESULT_REVIEW) "已核对重试" else "确认执行", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        if (t.snapshotId != null && t.state in setOf(ScheduleStates.PENDING_CONFIRM, ScheduleStates.RESULT_REVIEW, ScheduleStates.WAITING_BUDGET)) {
                            TextButton(onClick = { onRebind(t.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                Text("按当前环境重绑", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        if (t.state == ScheduleStates.RUNNING || t.state == ScheduleStates.PENDING_CONFIRM) {
                            TextButton(onClick = { onStop(t.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("停止", style = MaterialTheme.typography.labelSmall) }
                        }
                        TextButton(onClick = { onDelete(t.id) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("移除", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
            if (ordered.size > 3) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showAllInConv = !showAllInConv }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(if (showAllInConv) "收起" else "展开本会话全部 ${ordered.size} 项", style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = onOpenAll, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text("持久任务中心", style = MaterialTheme.typography.labelSmall)
                    }
                }
            } else {
                TextButton(onClick = onOpenAll, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text("持久任务中心", style = MaterialTheme.typography.labelSmall)
                }
            }
            Text("后台类别：进程内与切页执行持续有效；JobScheduler 唤醒只做状态核对。未确认完成的任务重启后进入「结果待核对」，绝不自动重跑扣费。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
