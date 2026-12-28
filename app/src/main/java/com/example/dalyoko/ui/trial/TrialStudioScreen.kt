package com.example.dalyoko.ui.trial

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.LedgerQuery
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.TrialAdoptionStatuses
import com.example.dalyoko.data.local.TrialBranchEntity
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialResultCardEntity
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.trial.AdoptOutcome
import com.example.dalyoko.harness.trial.TrialCompareReport
import com.example.dalyoko.harness.trial.TrialManager
import com.example.dalyoko.harness.trial.TrialResultVerifier
import com.example.dalyoko.harness.trial.TrialVerificationItem
import java.io.File
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun toast(ctx: Context, msg: String) {
    val app = ctx.applicationContext
    android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrialStudioScreen(
    container: AppContainer,
    initialConversationId: String?,
    initialBaseNodeId: String?,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { container.trialManager }

    val groups by manager.observeGroups().collectAsState(initial = emptyList())
    val conversations by container.repository.observeConversationSummaries().collectAsState(initial = emptyList())

    var selectedGroupId by remember { mutableStateOf<String?>(null) }
    var sourceConvId by remember { mutableStateOf(initialConversationId ?: "") }
    var baseNodeId by remember { mutableStateOf(initialBaseNodeId ?: "") }
    var budgetYuan by remember { mutableStateOf("1.00") }
    var instA by remember { mutableStateOf("方案 A：在当前资料基础上给出修改方案并修改工作区目标文件。") }
    var instB by remember { mutableStateOf("方案 B：给出另一种不同的实现/修改方案并修改同名工作区文件。") }
    var showSourcePicker by remember { mutableStateOf(false) }
    var showBasePicker by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(conversations, sourceConvId) {
        if (sourceConvId.isBlank() && conversations.isNotEmpty()) sourceConvId = conversations.first().id
    }
    LaunchedEffect(sourceConvId, baseNodeId) {
        if (sourceConvId.isNotBlank() && baseNodeId.isBlank()) {
            baseNodeId = container.database.conversationDao().get(sourceConvId)?.currentLeafId.orEmpty()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selectedGroupId == null) "分支试做（A/B）" else "分支试做对比与采用") },
                navigationIcon = {
                    IconButton(onClick = { if (selectedGroupId != null) selectedGroupId = null else onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (selectedGroupId != null) TextButton(onClick = { selectedGroupId = null }) { Text("试做列表") }
                },
            )
        },
    ) { padding ->
        val gid = selectedGroupId
        if (gid == null) {
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("从任意完整节点创建 A、B 两个试做分支：共享总预算、只存相对基准的增量变化，只允许受控文件工具。", style = MaterialTheme.typography.bodySmall)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("新建分支试做", fontWeight = FontWeight.SemiBold)
                        val srcTitle = conversations.firstOrNull { it.id == sourceConvId }?.title ?: sourceConvId
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("来源会话：${srcTitle.ifBlank { "未选择" }}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { showSourcePicker = true }) { Text("选择") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("基准节点：${if (baseNodeId.isBlank()) "默认当前末端" else baseNodeId.take(8)}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { showBasePicker = true }) { Text("选节点") }
                        }
                        OutlinedTextField(budgetYuan, { budgetYuan = it }, label = { Text("A/B 共享总预算（元）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(instA, { instA = it }, label = { Text("分支 A 试做指令") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(instB, { instB = it }, label = { Text("分支 B 试做指令") }, modifier = Modifier.fillMaxWidth())
                        Button(
                            onClick = {
                                if (busy) return@Button
                                val yuan = budgetYuan.toBigDecimalOrNull()
                                if (yuan == null || yuan <= BigDecimal.ZERO) { toast(context, "请输入大于 0 的预算金额"); return@Button }
                                if (sourceConvId.isBlank()) { toast(context, "请先选择来源会话"); return@Button }
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val micros = yuan.multiply(BigDecimal(1_000_000)).toLong()
                                        val (group, _) = manager.createTrialGroup(
                                            sourceConversationId = sourceConvId, baseNodeId = baseNodeId,
                                            title = srcTitle.ifBlank { "分支试做" }, sharedBudgetLimitMicros = micros,
                                            instructionA = instA, instructionB = instB,
                                        )
                                        withContext(Dispatchers.Main) { selectedGroupId = group.id }
                                    } catch (e: Exception) {
                                        toast(context, e.message ?: "创建失败")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (busy) "处理中…" else "创建 A/B 试做分支") }
                    }
                }

                Text("已有试做组（点击展开对比）", fontWeight = FontWeight.SemiBold)
                if (groups.isEmpty()) Text("暂无试做记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                groups.forEach { g ->
                    OutlinedCard(onClick = { selectedGroupId = g.id }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(g.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("共享预算上限 ${LedgerQuery.formatCost(g.sharedBudgetLimitMicros)} · 基准 ${g.baseNodeId.take(8)}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        } else {
            TrialGroupDetail(container, gid, Modifier.padding(padding), busy, { b -> busy = b }, onOpenConversation)
        }
    }

    if (showSourcePicker) {
        AlertDialog(
            onDismissRequest = { showSourcePicker = false },
            title = { Text("选择来源会话") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    conversations.take(30).forEach { c ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = sourceConvId == c.id, onClick = { sourceConvId = c.id; baseNodeId = ""; showSourcePicker = false })
                            Text(c.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSourcePicker = false }) { Text("关闭") } },
        )
    }

    if (showBasePicker) {
        val nodes by produceState(initialValue = emptyList(), sourceConvId) {
            value = if (sourceConvId.isBlank()) emptyList() else withContext(Dispatchers.IO) {
                val rows = container.database.messageDao().getByConversation(sourceConvId)
                com.example.dalyoko.data.local.reconstructPath(rows, container.database.conversationDao().get(sourceConvId)?.currentLeafId)
                    .filter { it.role != com.example.dalyoko.data.local.MessageRoles.TOOL && it.content.isNotBlank() }.takeLast(16)
            }
        }
        AlertDialog(
            onDismissRequest = { showBasePicker = false },
            title = { Text("选择基准完整节点") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    nodes.forEach { m ->
                        TextButton(onClick = { baseNodeId = m.id; showBasePicker = false }, modifier = Modifier.fillMaxWidth()) {
                            Text(m.content.take(50), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showBasePicker = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun TrialGroupDetail(
    container: AppContainer,
    groupId: String,
    modifier: Modifier,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    onOpenConversation: (String) -> Unit,
    manager: TrialManager = container.trialManager,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val branches by manager.observeBranches(groupId).collectAsState(initial = emptyList())
    val adoptions by manager.observeAdoptions(groupId).collectAsState(initial = emptyList())
    val cards by manager.observeCards(groupId).collectAsState(initial = emptyList())
    val report by produceState<TrialCompareReport?>(initialValue = null, groupId, branches, adoptions, cards) {
        try {
            value = withContext(Dispatchers.IO) { manager.buildCompareReport(groupId) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
        }
    }

    var tab by remember { mutableStateOf("overview") }
    var sourceSide by remember { mutableStateOf("B") }
    var targetChoice by remember { mutableStateOf("A") } // "A" / "B" / "WORKSPACE"
    var selectedSegByPath by remember { mutableStateOf<Map<String, Set<Int>>>(emptyMap()) }
    var pendingConflict by remember { mutableStateOf<Pair<AdoptOutcome, () -> Unit>?>(null) }
    var previewCard by remember { mutableStateOf<TrialResultCardEntity?>(null) }
    var cardToSave by remember { mutableStateOf<TrialResultCardEntity?>(null) }

    val saveCardLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val card = cardToSave
        cardToSave = null
        if (uri != null && card != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val f = File(card.filePath)
                    if (!f.isFile) throw IllegalStateException("结果卡持久文件不可用（未另存任何同名文件）")
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        f.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("无法写入所选位置")
                }.onSuccess { withContext(Dispatchers.Main) { toast(context, "已另存到所选位置") } }
                    .onFailure { toast(context, it.message ?: "另存失败") }
            }
        }
    }

    var actionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun runAction(label: String, block: suspend () -> Unit) {
        if (busy) return
        setBusy(true)
        val j = scope.launch {
            try { block() }
            catch (c: kotlinx.coroutines.CancellationException) { throw c }
            catch (e: Exception) { toast(context, "$label 失败：${e.message ?: "未知错误"}") }
            finally { setBusy(false); actionJob = null }
        }
        actionJob = j
    }

    Column(modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = {
                val a = branches.firstOrNull { it.side == "A" }; val b = branches.firstOrNull { it.side == "B" }
                if (a != null && b != null) runAction("并行试做") {
                    withContext(Dispatchers.IO) {
                        kotlinx.coroutines.coroutineScope {
                            val ja = async(kotlinx.coroutines.Dispatchers.IO) { manager.executeBranch(groupId, a.id) }
                            val jb = async(kotlinx.coroutines.Dispatchers.IO) { manager.executeBranch(groupId, b.id) }
                            ja.join(); jb.join()
                        }
                    }
                    toast(context, "A/B 试做执行结束，可查看对比与采用")
                }
            }, enabled = !busy) { Text("并行运行 A 与 B") }
            OutlinedButton(onClick = {
                branches.firstOrNull { it.side == "A" }?.let { a -> runAction("A 试做") { manager.executeBranch(groupId, a.id) } }
            }, enabled = !busy) { Text("单跑 A") }
            OutlinedButton(onClick = {
                branches.firstOrNull { it.side == "B" }?.let { b -> runAction("B 试做") { manager.executeBranch(groupId, b.id) } }
            }, enabled = !busy) { Text("单跑 B") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(tab == "overview", { tab = "overview" }, { Text("对比总览") })
            FilterChip(tab == "files", { tab = "files" }, { Text("文件差异与采用") })
            FilterChip(tab == "cards", { tab = "cards" }, { Text("结果卡 (${cards.size})") })
        }
        if (busy) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(Modifier.weight(1f))
                OutlinedButton(
                    onClick = {
                        actionJob?.cancel()
                        toast(context, "正在停止试做并清理沙盒…")
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("停止当前试做") }
            }
        }

        val r = report
        if (r == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (tab) {
                "overview" -> {
                    Text("共享总预算：已占用 ${LedgerQuery.formatCost(r.sharedUsedMicros)} / 上限 ${LedgerQuery.formatCost(r.group.sharedBudgetLimitMicros)}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    Text("分支 A：${r.branchA.status} · 增量成本 ${LedgerQuery.formatCost(r.costMicrosA)}", style = MaterialTheme.typography.bodySmall)
                    Text("分支 B：${r.branchB.status} · 增量成本 ${LedgerQuery.formatCost(r.costMicrosB)}", style = MaterialTheme.typography.bodySmall)
                    if (r.baseline == null) {
                        Text("旧版本试做无可靠冻结基准：可查看与导出结果，采用写回已锁定（请重新试做）。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    Text("A 回答摘要：${r.branchA.resultSummary.take(160).ifBlank { "（本轮无新回答输出）" }}", style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    Text("B 回答摘要：${r.branchB.resultSummary.take(160).ifBlank { "（本轮无新回答输出）" }}", style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)

                    Text("回答差异（A vs B 行级 Diff）", fontWeight = FontWeight.SemiBold)
                    SimpleDiffBlock(r.answerDiff, maxLines = 40)

                    Text("引用来源", fontWeight = FontWeight.SemiBold)
                    Text("原会话 ${r.sourceInfo.sourceConversationId.take(8)} · 基准节点 ${r.sourceInfo.baseNodeId.take(8)} · 继承共同前缀 ${r.sourceInfo.commonPrefixMessageCount} 条消息（不落重复行）", style = MaterialTheme.typography.labelSmall)
                    Text("引用/变更文件：" + (if (r.sourceInfo.changedPaths.isEmpty()) "无" else r.sourceInfo.changedPaths.joinToString("、")), style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onOpenConversation(r.sourceInfo.branchAConversationId) }) { Text("打开 A 来源对话") }
                        TextButton(onClick = { onOpenConversation(r.sourceInfo.branchBConversationId) }) { Text("打开 B 来源对话") }
                    }

                    Text("验证结果", fontWeight = FontWeight.SemiBold)
                    r.verification.forEach { v ->
                        val (tag, color) = when (v.level) {
                            TrialVerificationItem.LEVEL_PASS -> "[通过]" to Color(0xFF1B7A3D)
                            TrialVerificationItem.LEVEL_WARN -> "[提示]" to Color(0xFFB26A00)
                            else -> "[未过]" to MaterialTheme.colorScheme.error
                        }
                        Text("$tag ${v.branchSide} · ${v.label}：${v.detail}", style = MaterialTheme.typography.labelSmall, color = color)
                    }
                    if (r.attempts.isNotEmpty()) {
                        Text("最近尝试：" + r.attempts.take(4).joinToString("；") { att ->
                            val sideLabel = when (att.branchId) { r.branchA.id -> "A" ; r.branchB.id -> "B" ; else -> "?" }
                            val shortStatus = when (att.status) {
                                TrialStatuses.COMPLETED -> "已完成"
                                TrialStatuses.BUDGET_STOPPED -> "预算停止"
                                TrialStatuses.RESULT_REVIEW -> "待核对"
                                TrialStatuses.STOPPED -> "已停止"
                                TrialStatuses.FAILED -> "失败"
                                else -> att.status
                            }
                            "$sideLabel·${shortStatus}(#${att.id.take(6)})"
                        }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (r.branchA.status != TrialStatuses.COMPLETED && r.lastSuccessA != null) {
                        Text("A 历史成功成果（非本轮冒充）：${r.lastSuccessA.resultSummary.take(120)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    if (r.branchB.status != TrialStatuses.COMPLETED && r.lastSuccessB != null) {
                        Text("B 历史成功成果（非本轮冒充）：${r.lastSuccessB.resultSummary.take(120)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }

                "files" -> {
                    if (r.baseline == null) {
                        Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
                            Text("旧试做无可靠冻结基准：查看与导出可用，写回采用已锁定（请重新创建试做）。", Modifier.padding(8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("跳过/未纳入比较项（${r.skippedFiles.size}）：未复制/读取失败/沙盒缺失均不视为删除", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                            if (r.skippedFiles.isEmpty()) Text("无跳过项（所有纳入清单的基准文件均已参与比较）", style = MaterialTheme.typography.labelSmall)
                            r.skippedFiles.take(30).forEach { sk ->
                                Text("· ${sk.relativePath}：${sk.reason}", style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (r.skippedFiles.size > 30) Text("…（其余 ${r.skippedFiles.size - 30} 项按相同规则跳过，完整记录已存数据库）", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Text("选择采用方向（默认从 B 采用合入 A）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(sourceSide == "A", { sourceSide = "A" }, { Text("来源 A") })
                        FilterChip(sourceSide == "B", { sourceSide = "B" }, { Text("来源 B") })
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(targetChoice == "A", { targetChoice = "A" }, { Text("合入分支 A") })
                        FilterChip(targetChoice == "B", { targetChoice = "B" }, { Text("合入分支 B") })
                        FilterChip(targetChoice == "WORKSPACE", { targetChoice = "WORKSPACE" }, { Text("采用到真实工作区") })
                    }
                    if (r.fileDiffs.isEmpty()) Text("两个分支当前均无文件增量变化（运行试做或修改文件后此处展示差异）", style = MaterialTheme.typography.bodySmall)

                    r.fileDiffs.forEach { fd ->
                        val srcSegs = if (sourceSide == "B") fd.segmentsFromB else fd.segmentsFromA
                        val defaultSel = srcSegs.indices.toSet()
                        val curSel = selectedSegByPath[fd.relativePath] ?: defaultSel
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${fd.relativePath}（A:${fd.changeTypeA} / B:${fd.changeTypeB}）", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodySmall)
                                SimpleDiffBlock(fd.diffAB, maxLines = 20)
                                val srcIsBinary = TrialChangeTypes.isBinary((if (sourceSide == "B") fd.changeTypeB else fd.changeTypeA).orEmpty())
                                if (srcIsBinary) {
                                    Text("二进制/非 UTF-8 文件：已保留原始字节，仅支持整文件采用（禁止按段文本合入）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                } else {
                                    Text("可选差异段（勾选部分段 = 按段采用；全选 = 整文件采用）：", style = MaterialTheme.typography.labelSmall)
                                    srcSegs.forEachIndexed { idx, seg ->
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(checked = idx in curSel, onCheckedChange = { checked ->
                                                val next = if (checked) curSel + idx else curSel - idx
                                                selectedSegByPath = selectedSegByPath + (fd.relativePath to next)
                                            }, modifier = Modifier.size(28.dp))
                                            Text("段$idx: ${seg.oldText.take(30)} → ${seg.newText.take(30)}", style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                                val targetBranchId = when (targetChoice) { "A" -> r.branchA.id; "B" -> r.branchB.id; else -> null }
                                val srcBranchId = if (sourceSide == "B") r.branchB.id else r.branchA.id

                                fun doAdopt(indices: List<Int>?, confirm: Boolean) {
                                    scope.launch {
                                        val outcome = withContext(Dispatchers.IO) {
                                            manager.adopt(srcBranchId, targetBranchId, fd.relativePath, indices, confirm)
                                        }
                                        if (outcome.conflict) {
                                            pendingConflict = outcome to { doAdopt(indices, true) }
                                        } else {
                                            toast(context, outcome.message)
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = {
                                        val allSelected = curSel.size == srcSegs.size
                                        doAdopt(if (allSelected) null else curSel.sorted().toList(), false)
                                    }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                                        Text(if (curSel.size == srcSegs.size) "整文件采用" else "按所选段采用(${curSel.size})", style = MaterialTheme.typography.labelSmall)
                                    }
                                    TextButton(onClick = { doAdopt(null, false) }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("纯整文件", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                    }

                    HorizontalDivider()
                    Text("采用记录（支持撤销并逐字节恢复）", fontWeight = FontWeight.SemiBold)
                    if (adoptions.isEmpty()) Text("暂无采用记录", style = MaterialTheme.typography.labelSmall)
                    adoptions.forEach { ad ->
                        Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${ad.targetLabel} · ${ad.relativePath} · ${ad.appliedIndicesJson}", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val (stText, stColor) = when (ad.status) {
                                    TrialAdoptionStatuses.ACTIVE -> "已采用" to Color(0xFF1B7A3D)
                                    TrialAdoptionStatuses.UNDONE -> "已撤销（逐字节恢复）" to Color.Gray
                                    TrialAdoptionStatuses.PREPARED -> "采用准备中（未确认提交）" to Color(0xFFB26A00)
                                    else -> "采用结果待核对（未自动覆盖）" to Color(0xFFB26A00)
                                }
                                Text(stText, style = MaterialTheme.typography.labelSmall, color = stColor)
                            }
                            if (ad.status == TrialAdoptionStatuses.ACTIVE) {
                                TextButton(onClick = {
                                    runAction("撤销采用") {
                                        val res = manager.undoAdoption(ad.id)
                                        toast(context, res.message)
                                    }
                                }) { Text("撤销采用", style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }

                "cards" -> {
                    val bA = r.branchA; val bB = r.branchB
                    Text("从试做分支生成结果卡（MD / 文本 / CSV / PDF）", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    for ((label, br) in listOf("分支 A" to bA, "分支 B" to bB)) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (fmt in listOf(TrialResultFormats.MD, TrialResultFormats.TXT, TrialResultFormats.CSV, TrialResultFormats.PDF)) {
                                OutlinedButton(onClick = {
                                    runAction("生成结果卡") {
                                        val card = manager.generateResultCard(br.id, fmt)
                                        toast(context, "已生成检查：${card.statusLabel}（${card.checkDetail}）")
                                    }
                                }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("${label.takeLast(1)}·$fmt", style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                    cards.forEach { card ->
                        val liveLabel = remember(card.id, card.fileExists) { TrialResultVerifier.liveStatusLabel(card) }
                        val isReady = liveLabel == "已生成"
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${card.format} · ${File(card.filePath).name}", Modifier.weight(1f), fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (isReady) "已生成" else "未生成", color = if (isReady) Color(0xFF1B7A3D) else MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                                }
                                Text(card.checkDetail + if (!isReady) "（仅在存在、可读、格式检查全通过时显示已生成）" else "", style = MaterialTheme.typography.labelSmall)
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    TextButton(onClick = { openResultFile(context, card) }) { Text("直接打开", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = { previewCard = card }) { Text("预览", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = { cardToSave = card; saveCardLauncher.launch(File(card.filePath).name) }) { Text("另存", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = { shareResultFile(context, card) }) { Text("分享", style = MaterialTheme.typography.labelSmall) }
                                    TextButton(onClick = { onOpenConversation(card.sourceConversationId) }) { Text("回到来源", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingConflict?.let { (outcome, onConfirm) ->
        AlertDialog(
            onDismissRequest = { pendingConflict = null },
            title = { Text("冲突预览（未静默覆盖）") },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    Text(outcome.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    SimpleDiffBlock(outcome.conflictDiff, maxLines = 80)
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingConflict = null; onConfirm() }) { Text("我已查看预览，确认合入") }
            },
            dismissButton = { TextButton(onClick = { pendingConflict = null }) { Text("放弃本次") } },
        )
    }

    previewCard?.let { card ->
        var contentText by remember(card.id) { mutableStateOf("正在读取预览…") }
        LaunchedEffect(card.id) {
            contentText = withContext(Dispatchers.IO) {
                runCatching {
                    val f = File(card.filePath)
                    if (!f.isFile) "文件不存在（当前状态：${TrialResultVerifier.liveStatusLabel(card)}）"
                    else if (card.format == TrialResultFormats.PDF) {
                        val c = TrialResultVerifier.checkFile(f, card.format)
                        "PDF 预览摘要：${f.length()} 字节\n${c.detail}\n可直接点「直接打开」用系统 PDF 查看器阅读。"
                    } else f.readText(Charsets.UTF_8).take(6000)
                }.getOrElse { "预览失败：${it.message}" }
            }
        }
        AlertDialog(
            onDismissRequest = { previewCard = null },
            title = { Text("预览 · ${card.statusLabel}") },
            text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { Text(contentText, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) } },
            confirmButton = { TextButton(onClick = { previewCard = null }) { Text("关闭") } },
        )
    }
}


@Composable
private fun SimpleDiffBlock(lines: List<DiffLine>, maxLines: Int = 30) {
    if (lines.isEmpty()) {
        Text("（无差异）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), shape = MaterialTheme.shapes.small) {
        Column(Modifier.fillMaxWidth().padding(6.dp)) {
            lines.take(maxLines).forEach { dl ->
                val (prefix, color) = when (dl.kind) {
                    DiffKind.LEFT_ONLY -> "-" to Color(0xFFB3261E)
                    DiffKind.RIGHT_ONLY -> "+" to Color(0xFF1B7A3D)
                    else -> " " to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text("$prefix ${dl.text}", color = color, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (lines.size > maxLines) Text("…（其余 ${lines.size - maxLines} 行差异省略）", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun openResultFile(context: Context, card: TrialResultCardEntity) {
    try {
        val f = File(card.filePath)
        if (!f.isFile) {
            toast(context, "结果卡持久文件不可用（已丢失），未打开任何同名原件")
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val mime = when (card.format) {
            TrialResultFormats.PDF -> "application/pdf"
            TrialResultFormats.CSV -> "text/csv"
            else -> "text/plain"
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "打开方式：${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    } catch (e: Exception) {
        toast(context, "打开失败：${e.message ?: "文件不存在或不可读"}")
    }
}

private fun shareResultFile(context: Context, card: TrialResultCardEntity) {
    try {
        val f = File(card.filePath)
        if (!f.isFile) {
            toast(context, "结果卡持久文件不可用，无法分享同名文件")
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val mime = when (card.format) {
            TrialResultFormats.PDF -> "application/pdf"
            TrialResultFormats.CSV -> "text/csv"
            else -> "text/plain"
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "分享 ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        toast(context, "分享失败：${e.message ?: "文件不可用"}")
    }
}
