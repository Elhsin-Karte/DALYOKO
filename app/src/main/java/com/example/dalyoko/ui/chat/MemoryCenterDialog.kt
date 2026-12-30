package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.buildReadOnlyRequestProjection
import com.example.dalyoko.harness.planTurn
import com.example.dalyoko.harness.withCheckpointAttachmentSelection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun MemoryCenterDialog(vm: ChatViewModel, onClose: () -> Unit) {
    val pins by vm.contextPins.collectAsState()
    val disabledIds by vm.disabledPinIds.collectAsState()
    val path by vm.path.collectAsState()
    val all by vm.all.collectAsState()
    val refs by vm.contextRefs.collectAsState()
    val summaryItems by vm.lastCheckpointSummaryItems.collectAsState()
    val draft by vm.contextEditorDraft.collectAsState()

    var previewInfo by remember { mutableStateOf<ContextPreview?>(null) }
    var previewMessages by remember { mutableStateOf<List<AgentMessage>?>(null) }
    var previewTick by remember { mutableIntStateOf(0) }
    var previewLoading by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<ContextPinEntity?>(null) }
    var editInput by remember { mutableStateOf("") }
    var peekResult by remember { mutableStateOf<Pair<String, List<MessageEntity>>?>(null) }
    var peekRequest by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val activePins = remember(pins, disabledIds) { pins.filter { it.id !in disabledIds } }
    val duplicateGroups = remember(activePins) { activePins.groupingBy { it.text.trim() }.eachCount().values.count { it > 1 } }
    val totalChars = remember(all) { all.sumOf { it.content.length.toLong() } }
    val validMessageRefs = remember(refs, all) {
        refs.count { r -> r.kind == ContextReferenceKinds.MESSAGE && all.any { it.id == r.targetId } }
    }

    val vmPreviewTick by vm.contextPreviewTick.collectAsState()
    LaunchedEffect(pins, disabledIds, path, vmPreviewTick) {
        previewInfo = try {
            vm.computeContextPreview()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            null
        }
    }

    LaunchedEffect(previewTick) {
        if (previewTick == 0) return@LaunchedEffect
        previewLoading = true
        try {
            previewMessages = vm.buildCurrentRequestProjectionForMemory()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            notice = "生成发送投影失败：${e.message ?: "未知错误"}"
        } finally {
            previewLoading = false
        }
    }

    LaunchedEffect(peekRequest) {
        val mid = peekRequest ?: return@LaunchedEffect
        val ctx = vm.loadSourcePeek(mid, null)
        if (ctx.isEmpty()) notice = "未找到该原文（可能已删除）" else peekResult = mid to ctx
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("当前对话记忆", fontWeight = FontWeight.Bold) },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("记忆中心统计：本对话共 ${all.size} 条消息、$totalChars 字（当前分支 ${path.size} 条）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                Text(
                    "本次上下文构成参考：有效固定事实 ${activePins.size} 条（已失效 ${pins.size - activePins.size} 条） · 检查点摘要条目 ${summaryItems.size} 条 · 有效手动消息引用 $validMessageRefs 条 · 编辑器勾选附件 ${draft.selectedAttachmentIds.size} 个",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "分段预览 Token 估算：${previewInfo?.estimatedV6Tokens?.toString() ?: "计算中…"}（未压缩约 ${previewInfo?.v4Tokens?.toString() ?: "计算中…"}）",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (duplicateGroups > 0) {
                    Text("有 $duplicateGroups 组重复固定事实内容（完全相同的文本重复出现），可检查清理。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }

                OutlinedButton(
                    onClick = { previewTick++ }, enabled = !previewLoading,
                    modifier = Modifier.fillMaxWidth().testTag("memory-show-projection"),
                ) { Text(if (previewLoading) "正在生成只读投影…" else "查看实际发送内容") }
                Text("「查看原文」只读弹出预览，不改变当前续聊分支位置；「从这里继续」请在可编辑上下文来源列表中显式操作。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("固定事实列表（${pins.size} 条，含已失效项）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                if (pins.isEmpty()) Text("暂无固定事实", style = MaterialTheme.typography.bodySmall)
                val sortedPins = remember(pins) { pins.sortedWith(compareBy({ it.createdAt }, { it.id })) }
                val allIds = remember(all) { all.mapTo(HashSet()) { it.id } }
                sortedPins.forEach { pin ->
                    val disabled = pin.id in disabledIds
                    val sourceMissing = pin.sourceMessageId != null && pin.sourceMessageId !in allIds
                    val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(pin.createdAt))
                    Card(Modifier.fillMaxWidth().testTag("memory-pin-card-${pin.id}")) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(pin.text, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${if (pin.sourceMessageId != null) "来源消息固定" else "手动添加"}（用户确认） · $dateStr · 分支 ${pin.sourceBranchLeafId?.take(8) ?: "未指定"}",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val statusLabel = when {
                                disabled -> "状态：已失效（不进入后续压缩/检查点上下文）"
                                sourceMissing -> "状态：有效（来源原文已不在库，固定文本仍保留）"
                                else -> "状态：有效"
                            }
                            Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = if (disabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = { peekRequest = pin.sourceMessageId },
                                    enabled = pin.sourceMessageId != null,
                                    modifier = Modifier.testTag("memory-pin-peek-${pin.id}"),
                                ) { Text("查看原文", style = MaterialTheme.typography.labelSmall) }
                                TextButton(
                                    onClick = { editTarget = pin; editInput = pin.text },
                                    modifier = Modifier.testTag("memory-pin-edit-${pin.id}"),
                                ) { Text("编辑", style = MaterialTheme.typography.labelSmall) }
                                TextButton(
                                    onClick = { vm.setPinDisabled(pin.id, !disabled) },
                                    modifier = Modifier.testTag("memory-pin-toggle-${pin.id}"),
                                ) { Text(if (disabled) "恢复有效" else "标记失效", style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
                Text("说明：失效标记按本机 pin ID 存于偏好设置，不参与备份；独立副本恢复后 pin 获得新 ID，默认恢复有效。上方「手动引用/摘要/分支」具体勾选与选段可在「可编辑上下文」中继续调整。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            }
        },
    )

    editTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { editTarget = null },
            title = { Text("编辑固定事实") },
            text = {
                Column {
                    OutlinedTextField(value = editInput, onValueChange = { editInput = it }, label = { Text("固定事实内容") }, modifier = Modifier.fillMaxWidth().testTag("memory-edit-input"))
                    Text("保存后立即更新到后续压缩/检查点；原来源消息关联保持不变，文本以你当前修改为准。", style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.updatePinText(target.id, editInput); editTarget = null }) { Text("保存编辑") }
            },
            dismissButton = { TextButton(onClick = { editTarget = null }) { Text("取消编辑") } },
        )
    }

    previewMessages?.let { msgs ->
        AlertDialog(
            onDismissRequest = { previewMessages = null },
            title = { Text("实际发送内容投影（只读，未上传未发送）", style = MaterialTheme.typography.titleSmall) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("共 ${msgs.size} 条模型消息；文件块仅显示远端引用或占位信息，不执行真实上传。", style = MaterialTheme.typography.labelSmall)
                    msgs.forEachIndexed { idx, m ->
                        val blocks = m.contentBlocks?.size ?: 0
                        Text("${idx + 1}. [${m.role}] ${m.content.length} 字 · 附件/媒体块 $blocks 个", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.labelSmall)
                        if (m.content.isNotBlank()) Text(m.content.take(220), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { previewMessages = null }) { Text("关闭投影") } },
        )
    }

    peekResult?.let { (mid, list) ->
        AlertDialog(
            onDismissRequest = { peekResult = null; peekRequest = null },
            title = { Text("查看原文（只读，不改续聊位置）", style = MaterialTheme.typography.titleSmall) },
            text = {
                Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    list.takeLast(10).forEach { m ->
                        val tag = when (m.role) { MessageRoles.USER -> "用户"; MessageRoles.ASSISTANT -> "助手"; MessageRoles.SYSTEM -> "系统"; else -> m.role }
                        Text("${if (m.id == mid) "▶ " else ""}$tag · ${m.content.take(200)}", style = MaterialTheme.typography.bodySmall, fontWeight = if (m.id == mid) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { peekResult = null; peekRequest = null }) { Text("关闭原文预览") } },
        )
    }
}
