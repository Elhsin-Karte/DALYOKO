package com.example.dalyoko.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.LedgerGroupBy
import com.example.dalyoko.data.budget.LedgerQuery
import com.example.dalyoko.data.budget.PriceCalculator
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.PriceCatalog
import com.example.dalyoko.data.budget.UsageCsvExporter
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun LedgerSummaryPanel(
    entries: List<UsageLedgerEntryEntity>,
    groupBy: LedgerGroupBy,
    onGroupByChange: (LedgerGroupBy) -> Unit,
    onExport: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("费用汇总（仅聚合账本，不含会话正文；删除对话不会重置）", style = MaterialTheme.typography.labelMedium)
        Text("术语对照：已预留≈预估冻结额度；已结算=已确认费用；待核对=已发出但结果未知的待确认费用。重试待核对/未确认请求前会提示可能重复计费。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(LedgerGroupBy.DAY to "按日期", LedgerGroupBy.PROVIDER to "按服务商", LedgerGroupBy.MODEL to "按模型", LedgerGroupBy.WORKSPACE to "按工作区").forEach { (g, label) ->
                FilterChip(groupBy == g, { onGroupByChange(g) }, { Text(label, style = MaterialTheme.typography.labelSmall) })
            }
        }
        val rows = remember(entries, groupBy) { LedgerQuery.summarize(entries, groupBy) }
        if (rows.isEmpty()) Text("暂无费用账本记录", style = MaterialTheme.typography.bodySmall)
        rows.take(30).forEach { r ->
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(r.key, style = MaterialTheme.typography.bodySmall)
                Text(
                    "${r.count} 次尝试 · 已结算 ${LedgerQuery.formatCost(r.settledMicros)} · 待核对 ${r.pendingCount} · 未定价 ${r.unpricedCount}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedButton(onClick = onExport, modifier = Modifier.fillMaxWidth()) { Text("导出 CSV（不含会话正文）") }
    }
}

@Composable
fun UsageLedgerSection(container: AppContainer) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings = container.settingsStore
    val dailyMicros by settings.dailyBudgetMicros.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_DAILY_BUDGET_MICROS)
    val taskMicros by settings.taskBudgetMicros.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_TASK_BUDGET_MICROS)
    val maxRequests by settings.taskMaxRequests.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_TASK_MAX_REQUESTS)
    val strict by settings.strictBudgetMode.collectAsStateWithLifecycle(initialValue = false)
    val maxOut by settings.maxOutputTokensBudget.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_MAX_OUTPUT_TOKENS_BUDGET)
    val rules by settings.customPriceRules.collectAsStateWithLifecycle(initialValue = emptyList())
    val usdRate by settings.usdToCnyRate.collectAsStateWithLifecycle(initialValue = PriceCatalog.DEFAULT_USD_TO_CNY)
    val profiles by settings.providerProfiles.collectAsStateWithLifecycle(initialValue = listOf(com.example.dalyoko.data.BUILT_IN_DEEPSEEK_PROFILE))
    val entries by container.database.budgetDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())

    var dailyDirty by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var taskDirty by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var reqDirty by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var rateDirty by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var dailyText by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(PriceCalculator.formatYuan(dailyMicros, 2)) }
    var taskText by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(PriceCalculator.formatYuan(taskMicros, 2)) }
    var reqText by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(maxRequests.toString()) }
    var rateText by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(usdRate) }
    LaunchedEffect(dailyMicros) { if (!dailyDirty) dailyText = PriceCalculator.formatYuan(dailyMicros, 2) }
    LaunchedEffect(taskMicros) { if (!taskDirty) taskText = PriceCalculator.formatYuan(taskMicros, 2) }
    LaunchedEffect(maxRequests) { if (!reqDirty) reqText = maxRequests.toString() }
    LaunchedEffect(usdRate) { if (!rateDirty) rateText = usdRate }
    var groupBy by remember { mutableStateOf(LedgerGroupBy.DAY) }
    var addRuleOpen by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) {
            val entriesSnapshot = entries
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    val csv = UsageCsvExporter.export(entriesSnapshot)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(csv.toByteArray(Charsets.UTF_8)) } ?: error("open failed")
                    true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, if (ok) "CSV 已导出（不含会话正文）" else "CSV 导出失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("预算与费用账本（人民币）", style = MaterialTheme.typography.titleMedium)
        Text(
            "客户端预算在每次真实 HTTP 发出前原子预留；最终扣费以服务商账单为准。子代理与自动预热默认关闭，开启「自动改工作区文件」不会附带消费授权。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(value = dailyText, onValueChange = { dailyText = it; dailyDirty = true }, label = { Text("每日预算上限（元）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = taskText, onValueChange = { taskText = it; taskDirty = true }, label = { Text("单任务默认预算（元）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = reqText, onValueChange = { reqText = it.filter(Char::isDigit); reqDirty = true }, label = { Text("单任务最大请求次数") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            scope.launch(Dispatchers.IO) {
                try {
                    val d = BigDecimal(dailyText.trim()).multiply(BigDecimal(1_000_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact()
                    val t = BigDecimal(taskText.trim()).multiply(BigDecimal(1_000_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact()
                    val r = reqText.toInt()
                    require(d > 0L && t > 0L && r > 0) { "预算和请求次数必须为正数" }
                    settings.setDailyBudgetMicros(d)
                    settings.setTaskBudgetMicros(t)
                    settings.setTaskMaxRequests(r)
                    withContext(Dispatchers.Main) { dailyDirty = false; taskDirty = false; reqDirty = false; Toast.makeText(context, "预算参数已保存", Toast.LENGTH_SHORT).show() }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { Toast.makeText(context, "保存失败：${e.message ?: "格式错误"}", Toast.LENGTH_LONG).show() }
                }
            }
        }) { Text("保存预算参数") }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("严格预算模式", style = MaterialTheme.typography.bodyLarge)
                Text("无可靠价格或输入上界时暂停发送，不按 0 元放行。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = strict, onCheckedChange = { scope.launch { settings.setStrictBudgetMode(it) } })
        }

        Text("单轮输出 Token 预算上限（影响输出预留）：当前 $maxOut", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingsStore.ALLOWED_OUTPUT_TOKEN_BUDGETS.sorted().forEach { n ->
                FilterChip(maxOut == n, { scope.launch { settings.setMaxOutputTokensBudget(n) } }, { Text("$n") })
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = rateText, onValueChange = { rateText = it; rateDirty = true }, label = { Text("USD→CNY 参考汇率") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = {
                scope.launch(Dispatchers.IO) {
                    try {
                        settings.setUsdToCnyRate(rateText.trim())
                        withContext(Dispatchers.Main) { rateDirty = false; Toast.makeText(context, "参考汇率已保存", Toast.LENGTH_SHORT).show() }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { Toast.makeText(context, e.message ?: "汇率无效", Toast.LENGTH_SHORT).show() }
                    }
                }
            }) { Text("保存") }
        }
        Text("外币账本保留原币金额并同时记录人民币折算值；折算汇率来源与日期写入价格快照。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Text("自定义单价（优先于内置参考价）", style = MaterialTheme.typography.titleSmall)
        rules.forEach { r ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${r.providerMatch} · ${r.modelPattern}（${r.currency}）", style = MaterialTheme.typography.bodySmall)
                    Text(
                        formatCustomRulePriceLine(r),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                TextButton(onClick = {
                    scope.launch {
                        try {
                            settings.deleteCustomPriceRule(r.ruleId)
                        } catch (e: Exception) {
                            Toast.makeText(context, e.message ?: "删除单价规则失败", Toast.LENGTH_LONG).show()
                        }
                    }
                }) { Text("删除") }
            }
        }
        OutlinedButton(onClick = { addRuleOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("添加自定义单价") }

        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        LedgerSummaryPanel(entries, groupBy, { groupBy = it }, { exportLauncher.launch("dalyoko-usage-ledger-${System.currentTimeMillis()}.csv") })
    }

    if (addRuleOpen) {
        CustomPriceDialog(
            profiles = profiles.map { it.label to it.id } + listOf("所有 OpenAI 兼容" to "OPENAI_COMPAT", "所有 Anthropic" to "ANTHROPIC"),
            usdRate = usdRate,
            onDismiss = { addRuleOpen = false },
            onSave = { rule ->
                scope.launch(Dispatchers.IO) {
                    try {
                        settings.upsertCustomPriceRule(rule)
                        addRuleOpen = false
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { Toast.makeText(context, "保存单价失败：${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            },
        )
    }
}

@Composable
fun CustomPriceDialog(
    profiles: List<Pair<String, String>>,
    usdRate: String,
    onDismiss: () -> Unit,
    onSave: (PriceRule) -> Unit,
) {
    var providerMatch by remember { mutableStateOf(profiles.firstOrNull()?.second ?: "deepseek") }
    var modelPattern by remember { mutableStateOf("*") }
    var currency by remember { mutableStateOf("CNY") }
    var effectiveFrom by remember { mutableStateOf(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())) }
    var hit by remember { mutableStateOf("0.5") }
    var miss by remember { mutableStateOf("2") }
    var write by remember { mutableStateOf("2") }
    var out by remember { mutableStateOf("3") }
    var err by remember { mutableStateOf<String?>(null) }

    fun parsePrice(s: String): Long = BigDecimal(s.trim()).multiply(BigDecimal(1_000_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact().also { require(it >= 0) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加自定义单价（每百万 Token）") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("匹配目标（选 profile 或接口类型）", style = MaterialTheme.typography.labelMedium)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    profiles.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { (label, id) -> FilterChip(providerMatch == id, { providerMatch = id }, { Text(label, style = MaterialTheme.typography.labelSmall) }) }
                        }
                    }
                }
                OutlinedTextField(value = modelPattern, onValueChange = { modelPattern = it }, label = { Text("模型名或前缀通配（如 deepseek-*）") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(currency == "CNY", { currency = "CNY" }, { Text("CNY 人民币") })
                    FilterChip(currency == "USD", { currency = "USD" }, { Text("USD 美元") })
                }
                OutlinedTextField(value = effectiveFrom, onValueChange = { effectiveFrom = it }, label = { Text("生效日期 YYYY-MM-DD") }, singleLine = true)
                OutlinedTextField(value = hit, onValueChange = { hit = it }, label = { Text("缓存命中单价") }, singleLine = true)
                OutlinedTextField(value = miss, onValueChange = { miss = it }, label = { Text("缓存未命中单价") }, singleLine = true)
                OutlinedTextField(value = write, onValueChange = { write = it }, label = { Text("缓存写入单价") }, singleLine = true)
                OutlinedTextField(value = out, onValueChange = { out = it }, label = { Text("输出单价") }, singleLine = true)
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                try {
                    val rule = PriceRule(
                        ruleId = "custom-" + UUID.randomUUID().toString().take(8),
                        providerMatch = providerMatch, modelPattern = modelPattern.trim().ifBlank { "*" },
                        currency = currency, effectiveFrom = effectiveFrom.trim(),
                        cacheHitMicrosPerMillion = parsePrice(hit), cacheMissMicrosPerMillion = parsePrice(miss),
                        cacheWriteMicrosPerMillion = parsePrice(write), outputMicrosPerMillion = parsePrice(out),
                        fxRateToCny = if (currency == "USD") usdRate else "1",
                        fxSource = if (currency == "USD") "用户在设置中配置的参考汇率（非实时）" else "人民币原币",
                        fxDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
                        isCustom = true,
                    )
                    onSave(rule)
                } catch (e: Exception) {
                    err = "单价或日期格式无效：${e.message}"
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
