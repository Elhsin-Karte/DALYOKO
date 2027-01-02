package com.example.dalyoko.ui.chat

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.ArtifactDeliveryChannels
import com.example.dalyoko.data.local.RunAcceptanceStatuses
import com.example.dalyoko.data.local.RunArtifactStatuses
import com.example.dalyoko.harness.ExpectedArtifactSpec
import com.example.dalyoko.harness.isRetryableWorkspaceArtifact
import com.example.dalyoko.ui.files.WorkspaceFileActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object V8BatchParser {
    fun parse(line: String): ExpectedArtifactSpec? {
        val t = line.trim()
        if (t.isEmpty()) return null
        if (t.contains('|')) {
            val parts = t.split('|').map { it.trim() }
            val path = parts[0]
            val rawFmt = parts.getOrNull(1).orEmpty()
            val fmt = if (rawFmt.isBlank()) formatOf(path) else (normalizeFormat(rawFmt) ?: return null)
            val kw = parts.getOrNull(2).orEmpty()
                .split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }
            return ExpectedArtifactSpec(label = labelFor(path), relativePath = path, format = fmt, requiredSubstrings = kw)
        }
        val tokens = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val path = tokens[0]
        val explicitFmt = if (tokens.size > 1) normalizeFormat(tokens[1]) else null
        val fmt = explicitFmt ?: formatOf(path)
        val kwStart = if (explicitFmt != null) 2 else 1
        val kw = if (tokens.size > kwStart) tokens.drop(kwStart).joinToString(" ")
            .split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
        return ExpectedArtifactSpec(label = labelFor(path), relativePath = path, format = fmt, requiredSubstrings = kw)
    }

    private fun formatOf(path: String): String = ExpectedArtifactSpec.formatForPath(path)

    private fun normalizeFormat(raw: String): String? = when (raw.trim().uppercase()) {
        "MD", "MARKDOWN" -> "MD"
        "TXT", "TEXT" -> "TXT"
        "CSV" -> "CSV"
        "PDF" -> "PDF"
        "DOCX", "WORD" -> "DOCX"
        "JSON" -> "JSON"
        else -> null
    }

    private fun labelFor(path: String): String = path.substringAfterLast('/').ifBlank { path }
}

private fun itemStatusText(item: com.example.dalyoko.data.local.RunExpectedArtifactEntity): String = when (item.status) {
    RunArtifactStatuses.DELIVERED -> "已交付"
    RunArtifactStatuses.MISSING -> "未生成"
    RunArtifactStatuses.FORMAT_INVALID -> "格式不合格"
    RunArtifactStatuses.CONTENT_UNQUALIFIED -> "内容不合格"
    RunArtifactStatuses.PENDING_USER_CONFIRM -> "待用户确认"
    RunArtifactStatuses.CONTENT_UNVERIFIED -> "待人工核对正文"
    RunArtifactStatuses.INVALID_CONDITION -> "条件损坏（禁止自动验收/补缺）"
    else -> item.status
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RunAcceptanceSheet(
    container: AppContainer,
    conversationId: String,
    initialRunId: String?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { container.runAcceptanceManager }

    var runId by remember(conversationId) { mutableStateOf(initialRunId) }
    var runStatusText by remember { mutableStateOf("加载中") }
    var batchText by remember { mutableStateOf("") }
    var externalPath by remember { mutableStateOf("") }
    var retrying by remember { mutableStateOf(false) }
    var actionMsg by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(conversationId) {
        if (runId == null) {
            val latest = withContext(Dispatchers.IO) { container.database.agentRunDao().getLatestForConversation(conversationId) }
            runId = latest?.id
        }
    }

    val rid = runId
    LaunchedEffect(rid) {
        runStatusText = if (rid == null) "尚无运行记录"
        else withContext(Dispatchers.IO) { container.database.agentRunDao().get(rid)?.status ?: "未知" }
    }

    val spec by (rid?.let { manager.observeSpec(it) } ?: flowOf(null)).collectAsState(initial = null)
    val items by (rid?.let { manager.observeItems(it) } ?: flowOf(emptyList())).collectAsState(initial = emptyList())

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("成果验收与补缺", fontWeight = FontWeight.Bold) },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        text = {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("运行 ID：${rid?.take(12) ?: "无"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("运行状态（独立保存）：$runStatusText", style = MaterialTheme.typography.bodySmall)

            val curSpec = spec
            if (curSpec == null) {
                Text("为用户确认的预期成果做本地验收：文件存在、格式合格且满足内容条件才算交付（默认不调用模型）。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = batchText, onValueChange = { batchText = it },
                    label = { Text("预期文件（每行：路径 | 格式 | 关键词）") },
                    placeholder = { Text("report.md | MD | 催化剂\nsummary.csv | CSV") },
                    minLines = 3, modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = rid != null && batchText.isNotBlank(),
                        onClick = {
                            val r = rid ?: return@Button
                            val specs = batchText.lineSequence().mapNotNull { V8BatchParser.parse(it) }.toList()
                            if (specs.isEmpty()) {
                                actionError = "请至少输入一行有效预期文件"
                                return@Button
                            }
                            scope.launch {
                                try {
                                    actionError = null
                                    withContext(Dispatchers.IO) {
                                        manager.declareExpectations(
                                            runId = r, specs = specs, userConfirmed = true,
                                        )
                                    }
                                    actionMsg = "已确认预期成果并完成本地核验"
                                } catch (e: Exception) {
                                    actionError = e.message ?: "保存预期成果失败"
                                }
                            }
                        },
                    ) { Text("确认预期成果") }
                    OutlinedButton(
                        onClick = {
                            batchText = "report.md | MD | 催化剂\nsummary.csv | CSV"
                        },
                    ) { Text("示例两份") }
                }
            } else {
                val labelColor = when (curSpec.status) {
                    RunAcceptanceStatuses.VERIFIED_ALL -> com.example.dalyoko.ui.statusSuccessColor()
                    RunAcceptanceStatuses.PARTIAL, RunAcceptanceStatuses.PENDING_USER_CONFIRM -> com.example.dalyoko.ui.statusWarningColor()
                    else -> MaterialTheme.colorScheme.error
                }
                Text(curSpec.statusLabel, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = labelColor)
                Text("成果验收与运行状态分开保存 · ${curSpec.deliveredCount}/${curSpec.expectedCount} 达标", style = MaterialTheme.typography.labelSmall)

                items.forEach { item ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(item.label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    itemStatusText(item),
                                    fontWeight = FontWeight.Bold,
                                    color = if (item.status == RunArtifactStatuses.DELIVERED) com.example.dalyoko.ui.statusSuccessColor() else MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            Text("${item.relativePath} · ${item.format}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("原因/核验：${item.detail}", style = MaterialTheme.typography.bodySmall)
                            Text("版本 sha256=${item.actualSha256?.take(12) ?: "-"} · ${item.actualSizeBytes} B · 失败计数 ${item.consecutiveFailures}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                TextButton(onClick = {
                                    scope.launch {
                                        // Record viewed version hash BEFORE launching external viewer (Bug 30).
                                        withContext(Dispatchers.IO) { runCatching { manager.recordWorkspaceContentViewed(item.id) } }
                                        runCatching { WorkspaceFileActions.open(context, item.relativePath, curSpec.preferDemo) }
                                            .onFailure { Toast.makeText(context, "打开失败：${it.message}", Toast.LENGTH_SHORT).show() }
                                    }
                                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("打开证据", style = MaterialTheme.typography.labelSmall) }
                                TextButton(onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { runCatching { manager.recordWorkspaceContentViewed(item.id) } }
                                        runCatching { WorkspaceFileActions.openWith(context, item.relativePath, curSpec.preferDemo) }
                                            .onFailure { Toast.makeText(context, "打开失败：${it.message}", Toast.LENGTH_SHORT).show() }
                                    }
                                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("打开方式", style = MaterialTheme.typography.labelSmall) }
                            }
                            if (item.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        scope.launch { runCatching { manager.markExternalPageOpened(item.id) }.onFailure { actionError = it.message } }
                                    }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("已打开外部编辑页", style = MaterialTheme.typography.labelSmall) }
                                    Button(onClick = {
                                        scope.launch { runCatching { manager.confirmExternalItem(item.id, true) }.onFailure { actionError = it.message } }
                                    }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("确认已交付", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                            if (item.status == RunArtifactStatuses.CONTENT_UNVERIFIED) {
                                Button(onClick = {
                                    scope.launch { runCatching { manager.confirmWorkspaceContentItem(item.id, true) }.onFailure { actionError = it.message } }
                                }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("确认内容达标（已人工核对 PDF 正文）", style = MaterialTheme.typography.labelSmall)
                                }
                            } else if (item.format.equals("PDF", true) && item.status == RunArtifactStatuses.DELIVERED && item.userConfirmedAt != null) {
                                OutlinedButton(onClick = {
                                    scope.launch { runCatching { manager.confirmWorkspaceContentItem(item.id, false) }.onFailure { actionError = it.message } }
                                }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("撤销人工内容确认", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

                val hasWorkspaceMissing = items.any { isRetryableWorkspaceArtifact(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val r = rid ?: return@OutlinedButton
                            scope.launch {
                                withContext(Dispatchers.IO) { runCatching { manager.verifyRun(r) } }
                                    .onFailure { actionError = it.message }
                            }
                        },
                    ) { Text("本地重新核验", style = MaterialTheme.typography.labelMedium) }
                    Button(
                        enabled = !retrying && hasWorkspaceMissing && rid != null,
                        onClick = {
                            val r = rid ?: return@Button
                            retrying = true
                            actionError = null
                            scope.launch {
                                try {
                                    val outcome = withContext(Dispatchers.IO) { manager.retryMissingItems(r, userTriggered = true) }
                                    actionMsg = outcome.reason
                                    if (outcome.stopped) actionError = outcome.reason
                                } catch (e: Exception) {
                                    actionError = "补缺失败：${e.message ?: "未知错误"}"
                                } finally {
                                    retrying = false
                                }
                            }
                        },
                    ) { Text(if (retrying) "正在补缺失项…" else "只补缺失项", style = MaterialTheme.typography.labelMedium) }
                }

                Text("补充外部交付预期（外部编辑页打开后只显示待用户确认）：", style = MaterialTheme.typography.labelSmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = externalPath, onValueChange = { externalPath = it },
                        label = { Text("相对路径/名称") }, singleLine = true, modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        enabled = externalPath.isNotBlank(),
                        onClick = {
                            val r = rid ?: return@OutlinedButton
                            val path = externalPath.trim()
                            if (path.isEmpty()) return@OutlinedButton
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching { manager.addExternalItem(r, path) }
                                }
                                res.onSuccess {
                                    actionError = null
                                    actionMsg = "已添加外部交付项（原有验收条件与失败历史保持不变）"
                                    externalPath = ""
                                }.onFailure {
                                    actionError = it.message ?: "添加外部项失败"
                                }
                            }
                        },
                    ) { Text("添加外部项", style = MaterialTheme.typography.labelSmall) }
                }
            }

            actionMsg?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            actionError?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        },
    )
}
