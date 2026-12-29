package com.example.dalyoko.ui.tasks

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.LedgerQuery
import com.example.dalyoko.data.budget.PoolBudgetSummary
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RunLedgerSummaryContent(
    summary: PoolBudgetSummary,
    entries: List<UsageLedgerEntryEntity>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onAddBudget: () -> Unit,
    onReconcileClick: (UsageLedgerEntryEntity) -> Unit,
) {
    Surface(tonalElevation = 1.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "已结算 ${LedgerQuery.formatCost(summary.settledMicros)} · 已预留 ${LedgerQuery.formatCost(summary.reservedMicros)}",
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium,
            )
            Text(
                "待核对 ${LedgerQuery.formatCost(summary.pendingMicros)} · 剩余预算 ${LedgerQuery.formatCost(summary.remainingMicros)} / ${LedgerQuery.formatCost(summary.limitMicros)}",
                style = MaterialTheme.typography.labelMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onToggleExpand) { Text(if (expanded) "收起账本" else "逐条账本 (${entries.size})") }
                if (entries.isNotEmpty() && summary.poolKey == "run:${entries.first().runId}" && summary.remainingMicros < summary.limitMicros / 10) {
                    TextButton(onClick = onAddBudget) { Text("追加预算") }
                }
            }
            if (expanded) {
                if (entries.isEmpty()) {
                    Text("本轮尚无实际模型请求记录（离线演示或未出网）。", style = MaterialTheme.typography.labelSmall)
                }
                entries.forEach { e ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${LedgerQuery.kindLabel(e.kind)} · ${e.model}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            val status = LedgerQuery.statusLabel(e)
                            Text(
                                status + if (status == "已结算") " ${LedgerQuery.formatCost(e.settledCostMicros ?: 0L)}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (status == "待核对" || status == "未定价") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            "尝试 ${e.attemptId.take(8)} · 父 ${e.parentAttemptId?.take(8) ?: "-"} · max_tokens=${e.maxTokensReserved}" +
                                if (e.completionTokens != null) " · 出 ${e.completionTokens} tok" else "",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (e.settlementState == SettlementStates.PENDING_REVIEW) {
                            TextButton(onClick = { onReconcileClick(e) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                                Text("手动核对用量", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RunLedgerSection(container: AppContainer, runId: String) {
    val scope = rememberCoroutineScope()
    val entries by remember(runId) { container.database.budgetDao().observeByRun(runId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val poolKey = entries.firstOrNull()?.poolKey
    var summary by remember(runId, poolKey) { mutableStateOf<PoolBudgetSummary?>(null) }
    var expanded by remember(runId) { mutableStateOf(false) }
    var reconcileEntry by remember(runId) { mutableStateOf<UsageLedgerEntryEntity?>(null) }
    if (poolKey == null) {
        Text("本轮尚无模型用量记录。", style = MaterialTheme.typography.labelSmall)
        return
    }
    LaunchedEffect(runId, poolKey) {
        val dao = container.database.budgetDao()
        kotlinx.coroutines.flow.combine(dao.observePool(poolKey), dao.observeByPool(poolKey)) { _, _ ->
            withContext(Dispatchers.IO) { container.budgetGate.getPoolSummary(poolKey) }
        }.collect { summary = it }
    }
    summary?.let { s ->
        if (poolKey != "run:$runId") {
            Text("共享预算 · 金额为整个预算池合计，明细仅列本轮", style = MaterialTheme.typography.labelSmall)
        }
        RunLedgerSummaryContent(
            summary = s, entries = entries, expanded = expanded,
            onToggleExpand = { expanded = !expanded },
            onAddBudget = {
                scope.launch(Dispatchers.IO) {
                    container.budgetGate.addPoolBudget(s.poolKey, 1_000_000L, defaultLimitMicros = s.limitMicros, defaultMaxRequests = s.maxRequests)
                    withContext(Dispatchers.Main) { Toast.makeText(container.context, "已为该任务追加 ¥1.00 预算", Toast.LENGTH_SHORT).show() }
                }
            },
            onReconcileClick = { reconcileEntry = it },
        )
    }
    reconcileEntry?.let { target ->
        var inTokens by remember(target.attemptId) { mutableStateOf("") }
        var outTokens by remember(target.attemptId) { mutableStateOf("") }
        var askZeroConfirm by remember(target.attemptId) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { reconcileEntry = null },
            title = { Text("核对尝试 ${target.attemptId.take(8)} 用量") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请输入服务商账单中的非缓存输入 Token 与输出 Token，本地按价格快照核算；重复核对不会重复扣减。若已确认该请求未计费，可点下方「零费用确认」。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = inTokens, onValueChange = { inTokens = it.filter(Char::isDigit) }, label = { Text("输入 Token") }, singleLine = true)
                    OutlinedTextField(value = outTokens, onValueChange = { outTokens = it.filter(Char::isDigit) }, label = { Text("输出 Token") }, singleLine = true)
                    TextButton(onClick = { askZeroConfirm = true }) { Text("零费用确认（释放该笔预留）") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val i = inTokens.toLongOrNull() ?: -1L
                    val o = outTokens.toLongOrNull() ?: -1L
                    if (i >= 0L && o >= 0L) {
                        reconcileEntry = null
                        scope.launch(Dispatchers.IO) {
                            val ok = container.budgetGate.reconcileAttempt(target.attemptId, """{"prompt_tokens":$i,"completion_tokens":$o}""")
                            withContext(Dispatchers.Main) {
                                Toast.makeText(container.context, if (ok) "已核对用量" else "用量无效或状态已变化，未修改账本", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        Toast.makeText(container.context, "请输入有效的非负整数 Token", Toast.LENGTH_SHORT).show()
                    }
                }, enabled = inTokens.toLongOrNull() != null && outTokens.toLongOrNull() != null) { Text("确认核对") }
            },
            dismissButton = { TextButton(onClick = { reconcileEntry = null }) { Text("取消") } },
        )
        if (askZeroConfirm) {
            AlertDialog(
                onDismissRequest = { askZeroConfirm = false },
                title = { Text("确认该请求未产生费用？") },
                text = { Text("这会直接把尝试 ${target.attemptId.take(8)} 的待核对预留释放为「已释放」（0 元），不再按 Token 计费。请确认服务商账单未扣费后再操作。") },
                confirmButton = {
                    TextButton(onClick = {
                        askZeroConfirm = false
                        reconcileEntry = null
                        scope.launch(Dispatchers.IO) {
                            val ok = container.budgetGate.confirmZeroCostAttempt(target.attemptId)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(container.context, if (ok) "已按零费用释放预留" else "该尝试已处理或非待核对状态，未修改", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) { Text("确认零费用") }
                },
                dismissButton = { TextButton(onClick = { askZeroConfirm = false }) { Text("取消") } },
            )
        }
    }
}
