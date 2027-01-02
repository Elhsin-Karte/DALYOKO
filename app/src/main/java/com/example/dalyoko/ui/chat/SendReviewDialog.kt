package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.dalyoko.harness.PendingSendReview
import java.util.Locale

private fun yuanLabel(micros: Long): String = "¥" + String.format(Locale.US, "%.4f", micros / 1_000_000.0)

@Composable
fun SendReviewDialog(
    review: PendingSendReview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onDisableFutureReviews: (() -> Unit)? = null,
) {
    val plan = review.plan
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("send-review-dialog"),
        title = { Text("发送前复核（高风险项需确认）") },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("触发复核原因：", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                review.reasons.forEach { reason ->
                    Text("• $reason", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Text("服务商：${review.providerLabel}（主机 ${review.endpointHost.ifBlank { "未知" }}）", style = MaterialTheme.typography.bodySmall)
                Text(
                    "模型：${plan.actualModel}" + if (plan.actualModel != plan.preferredModel) "（含图片自动切换视觉模型，原选 ${plan.preferredModel}）" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("演示环境：${if (review.demoMode) "是（离线演示，不调用真实付费接口）" else "否（真实接口，可能产生费用）"}", style = MaterialTheme.typography.bodySmall)
                Text("历史范围：${plan.selected.size} 条消息 / 约 ${plan.charCount} 字符（historyLimit=${plan.historyLimit ?: "全部当前分支"}）", style = MaterialTheme.typography.bodySmall)
                Text(
                    "附件：${plan.selectedFiles.size} 个" + if (plan.selectedFiles.isEmpty()) "" else "（" +
                        plan.selectedFiles.take(5).joinToString("、") { it.fileName } + (if (plan.selectedFiles.size > 5) " 等" else "") + "）",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "工具权限：${plan.permissionMode.label}（taskMode=${plan.taskMode}，白名单=${plan.toolWhitelist?.joinToString(",") ?: "默认"}）",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "预算上限：${review.budgetLimitCnyMicros?.let(::yuanLabel) ?: "跟随全局任务预算"}；预估输入高档费用：${review.estimatedHighCnyMicros?.let(::yuanLabel) ?: "暂无法估算"}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("本次提问：${plan.user.content.take(200)}", style = MaterialTheme.typography.bodySmall)
                Text("确认后仍会执行快照准入与环境一致性校验；点「返回编辑」不会发出任何请求，草稿与附件保留。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onDisableFutureReviews != null) {
                    TextButton(onClick = onDisableFutureReviews) { Text("以后免确认，本次直接发送（危险操作审批仍保留）") }
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, modifier = Modifier.testTag("send-review-confirm")) { Text("确认发送") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("send-review-cancel")) { Text("返回编辑") }
        },
    )
}
