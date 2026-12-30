package com.example.dalyoko.ui.tasks

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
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
                if (entries.isNotEmpty() && (summary.poolKey == "run:${entries.first().runId}" || summary.poolKey.startsWith("task:")) && summary.remainingMicros < summary.limitMicros / 10) {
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
        var missTokens by remember(target.attemptId) { mutableStateOf(target.cacheMissTokens?.toString() ?: "") }
        var hitTokens by remember(target.attemptId) { mutableStateOf((target.cacheHitTokens ?: 0L).toString()) }
        var writeTokens by remember(target.attemptId) { mutableStateOf((target.cacheWriteTokens ?: 0L).toString()) }
        var outTokens by remember(target.attemptId) { mutableStateOf(target.completionTokens?.toString() ?: "") }
        var confirmedAmountYuan by remember(target.attemptId) { mutableStateOf("") }
        var askZeroConfirm by remember(target.attemptId) { mutableStateOf(false) }
        val parsedAmountMicros: Long? = runCatching {
            if (confirmedAmountYuan.isBlank()) null
            else java.math.BigDecimal(confirmedAmountYuan.trim()).movePointRight(6).setScale(0, java.math.RoundingMode.UNNECESSARY).toLong().also { require(it >= 0L) }
        }.getOrNull()
        val amountInputInvalid = confirmedAmountYuan.isNotBlank() && parsedAmountMicros == null
        val parsedCounts: LongArray? = runCatching {
            val hit = if (hitTokens.isBlank()) 0L else hitTokens.toLong().also { require(it >= 0L) }
            val miss = if (missTokens.isBlank()) 0L else missTokens.toLong().also { require(it >= 0L) }
            val write = if (writeTokens.isBlank()) 0L else writeTokens.toLong().also { require(it >= 0L) }
            val out = if (outTokens.isBlank()) 0L else outTokens.toLong().also { require(it >= 0L) }
            val total = Math.addExact(Math.addExact(hit, write), miss)
            longArrayOf(total, hit, miss, write, out)
        }.getOrNull()
        AlertDialog(
            onDismissRequest = { reconcileEntry = null },
            title = { Text("核对尝试 ${target.attemptId.take(8)} 用量") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("方式一：按服务商账单分类填写缓存命中、缓存未命中、缓存写入与输出 Token，本地按价格快照分项单价核算；方式二：直接填入账单实际扣款人民币金额（优先采用，保留原预留记录）。重复核对不会重复扣减。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = confirmedAmountYuan, onValueChange = { confirmedAmountYuan = it }, label = { Text("账单实际扣款 ¥（可选，填写后优先采用）") }, singleLine = true, isError = amountInputInvalid)
                    OutlinedTextField(value = hitTokens, onValueChange = { hitTokens = it.filter(Char::isDigit) }, label = { Text("缓存命中 Token") }, singleLine = true)
                    OutlinedTextField(value = missTokens, onValueChange = { missTokens = it.filter(Char::isDigit) }, label = { Text("缓存未命中 Token") }, singleLine = true)
                    OutlinedTextField(value = writeTokens, onValueChange = { writeTokens = it.filter(Char::isDigit) }, label = { Text("缓存写入 Token") }, singleLine = true)
                    OutlinedTextField(value = outTokens, onValueChange = { outTokens = it.filter(Char::isDigit) }, label = { Text("输出 Token") }, singleLine = true)
                    TextButton(onClick = { askZeroConfirm = true }) { Text("零费用确认（释放该笔预留）") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val amount = parsedAmountMicros
                    val v = parsedCounts
                    when {
                        amount != null -> {
                            reconcileEntry = null
                            scope.launch(Dispatchers.IO) {
                                val usageJson = v?.let { """{"prompt_tokens":${it[0]},"prompt_cache_hit_tokens":${it[1]},"prompt_cache_miss_tokens":${it[2]},"prompt_cache_write_tokens":${it[3]},"completion_tokens":${it[4]}}""" }
                                val ok = container.budgetGate.reconcileConfirmedAmount(target.attemptId, amount, usageJson)
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(container.context, if (ok) "已按账单确认金额结算（原预留已记录保留）" else "状态已变化，未修改账本", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        amountInputInvalid -> Toast.makeText(container.context, "请输入有效的非负金额（最多 6 位小数）", Toast.LENGTH_SHORT).show()
                        v != null -> {
                            reconcileEntry = null
                            scope.launch(Dispatchers.IO) {
                                val ok = container.budgetGate.reconcileAttempt(
                                    target.attemptId,
                                    """{"prompt_tokens":${v[0]},"prompt_cache_hit_tokens":${v[1]},"prompt_cache_miss_tokens":${v[2]},"prompt_cache_write_tokens":${v[3]},"completion_tokens":${v[4]}}""",
                                )
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(container.context, if (ok) "已核对用量（含缓存分项）" else "用量无效或状态已变化，未修改账本", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        else -> Toast.makeText(container.context, "请填写实际扣款金额或有效的 Token 用量", Toast.LENGTH_SHORT).show()
                    }
                }, enabled = parsedAmountMicros != null || (!amountInputInvalid && parsedCounts != null)) { Text("确认核对") }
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
