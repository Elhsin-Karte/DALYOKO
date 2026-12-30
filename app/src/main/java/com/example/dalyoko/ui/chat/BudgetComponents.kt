package com.example.dalyoko.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.CostEstimatePreview
import com.example.dalyoko.data.budget.LedgerQuery
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn

@Composable
fun BudgetSummaryBar(
    preview: CostEstimatePreview?,
    scopeLimit: Int?,
    maxOutputTokens: Int,
    onScopeLimitChange: (Int?) -> Unit,
    onMaxOutputChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val headline = preview?.let {
        LedgerQuery.previewHeadline(it.lowCnyMicros, it.highCnyMicros, it.taskLimitMicros, priced = it.rule != null)
    } ?: "费用预估计算中 · 上限待定"
    Surface(
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
        shape = RoundedCornerShape(14.dp), tonalElevation = 1.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                Text(headline, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Text(if (expanded) "收起" else "明细", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            if (expanded && preview != null) {
                val e = preview.estimate
                Text("正文约 ${e.bodyTokens} Token · 工具说明约 ${e.toolSpecTokens} Token · 附件约 ${e.attachmentTokens} Token", style = MaterialTheme.typography.bodySmall)
                Text("输出预留 ${e.outputReserveTokens} Token（上限 $maxOutputTokens）· 输入上界约 ${e.upperInputTokens} Token", style = MaterialTheme.typography.bodySmall)
                Text("缓存假设：预留按 0% 缓存命中保守估算；展示区间下限假设部分缓存命中。本地预算为客户端限制，最终以服务商账单为准。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                preview.rule?.let { r ->
                    Text("价目：${r.ruleId}（${r.currency}，汇率 ${r.fxRateToCny}，来源 ${r.fxSource}，生效 ${r.effectiveFrom}）", style = MaterialTheme.typography.labelSmall)
                }
                Text("缩短范围：", style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
                    FilterChip(scopeLimit == null, { onScopeLimitChange(null) }, { Text("全部", style = MaterialTheme.typography.labelSmall) })
                    FilterChip(scopeLimit == 20, { onScopeLimitChange(20) }, { Text("近 20 条", style = MaterialTheme.typography.labelSmall) })
                    FilterChip(scopeLimit == 5, { onScopeLimitChange(5) }, { Text("近 5 条", style = MaterialTheme.typography.labelSmall) })
                }
                Text("调低输出上限：", style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(512, 1024, 2048, 4096).forEach { n ->
                        FilterChip(maxOutputTokens == n, { onMaxOutputChange(n) }, { Text("$n", style = MaterialTheme.typography.labelSmall) })
                    }
                }
            }
        }
    }
}

@Composable
fun BudgetChoiceDialog(
    error: BudgetExceededException,
    onStopAndKeep: () -> Unit,
    onShrinkScope: () -> Unit,
    onAddBudget: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var amount by remember(error) { mutableStateOf("1.00") }
    val canAdd = error.reasonCode == "TASK_LIMIT"
    val isUnboundedAttachment = error.reasonCode == "NO_UPPER_BOUND_STRICT"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isUnboundedAttachment) "严格预算保护：已在上传前暂停" else "预算不足，已暂停本次请求") },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(error.message ?: "已达到本地预算上限", style = MaterialTheme.typography.bodyMedium)
                if (isUnboundedAttachment) {
                    Text(
                        "远程文件 ID 很短，但文档在服务端解析后的 Token 可能高达数十万，本地无法可靠预估上界。你的输入草稿与附件已完整保留；可移除附件、改用纯文本提问，或到「设置 → 费用账本」关闭严格预算模式后再发送。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (canAdd || error.reasonCode == "DAILY_LIMIT") {
                    val label = if (canAdd) "任务上限" else "今日上限"
                    Text("$label ${LedgerQuery.formatCost(error.limitMicros)} · 剩余 ${LedgerQuery.formatCost(error.remainingMicros)}", style = MaterialTheme.typography.bodySmall)
                }
                Text("成果、部分草稿与已写文件均保留；不会自动切换服务商续跑。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (canAdd) {
                    Text("本次追加预算（人民币元）：", style = MaterialTheme.typography.labelMedium)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("0.50", "1.00", "5.00").forEach { v ->
                            FilterChip(amount == v, { amount = v }, { Text("¥$v", style = MaterialTheme.typography.labelSmall) })
                        }
                    }
                    OutlinedTextField(value = amount, onValueChange = { amount = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            if (!isUnboundedAttachment) {
                Column(horizontalAlignment = Alignment.End) {
                    if (canAdd) TextButton(onClick = { onAddBudget(amount) }) { Text("本次追加预算") }
                    TextButton(onClick = onShrinkScope) { Text("缩减范围（最近 20 条并重新预览）") }
                    TextButton(onClick = onStopAndKeep) { Text("停止并保留成果") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
