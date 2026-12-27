package com.example.dalyoko.data.budget

import com.example.dalyoko.data.local.UsageLedgerEntryEntity

enum class LedgerGroupBy { DAY, PROVIDER, MODEL, WORKSPACE }

data class LedgerGroupRow(
    val key: String,
    val count: Int,
    val settledMicros: Long,
    val pendingCount: Int,
    val unpricedCount: Int,
)

object LedgerQuery {
    fun kindLabel(kind: String): String = when (kind) {
        AttemptKinds.MAIN -> "主模型"
        AttemptKinds.SUBAGENT -> "子任务"
        AttemptKinds.SUMMARY -> "手动摘要"
        AttemptKinds.PREWARM -> "自动预热"
        AttemptKinds.STEER -> "打断重采样"
        AttemptKinds.COMPAT_RETRY -> "兼容重试"
        AttemptKinds.SETTINGS_TEST -> "设置测试"
        else -> "未知任务"
    }

    fun statusLabel(entry: UsageLedgerEntryEntity): String = when {
        entry.settlementState == SettlementStates.PENDING_REVIEW -> "待核对"
        entry.pricingStatus == PricingStatuses.UNPRICED -> "未定价"
        entry.settlementState == SettlementStates.SETTLED -> "已结算"
        entry.settlementState == SettlementStates.RESERVED -> "已预留"
        entry.settlementState == SettlementStates.RELEASED -> "已释放"
        else -> "待核对"
    }

    private fun amountNumber(micros: Long): String = when {
        micros == 0L -> "0"
        micros < 1_000_000L -> PriceCalculator.formatYuan(micros, 4)
        else -> PriceCalculator.formatYuan(micros, 2)
    }

    fun formatCost(micros: Long): String = "¥${amountNumber(micros)}"

    fun previewHeadline(lowMicros: Long?, highMicros: Long?, taskLimitMicros: Long, priced: Boolean): String {
        val limit = "任务上限 ¥${PriceCalculator.formatYuan(taskLimitMicros, 2)}"
        return if (!priced || lowMicros == null || highMicros == null) {
            "未定价 · $limit"
        } else {
            "预计 ${formatCost(lowMicros)}–${amountNumber(highMicros)} · $limit"
        }
    }

    fun filter(
        entries: List<UsageLedgerEntryEntity>,
        day: String? = null,
        provider: String? = null,
        model: String? = null,
        workspace: String? = null,
    ): List<UsageLedgerEntryEntity> = entries.filter { e ->
        (day.isNullOrBlank() || e.dayKey == day) &&
            (provider.isNullOrBlank() || e.providerProfileId == provider) &&
            (model.isNullOrBlank() || e.model == model) &&
            (workspace.isNullOrBlank() || e.workspaceKey == workspace)
    }

    fun summarize(entries: List<UsageLedgerEntryEntity>, by: LedgerGroupBy): List<LedgerGroupRow> =
        entries.distinctBy { it.attemptId }
            .groupBy { e ->
                when (by) {
                    LedgerGroupBy.DAY -> e.dayKey
                    LedgerGroupBy.PROVIDER -> "${e.providerLabel} (${e.providerProfileId})"
                    LedgerGroupBy.MODEL -> e.model
                    LedgerGroupBy.WORKSPACE -> e.workspaceKey
                }
            }
            .map { (k, list) ->
                LedgerGroupRow(
                    key = k,
                    count = list.size,
                    settledMicros = list.filter { it.settlementState == SettlementStates.SETTLED }.sumOf { it.settledCostMicros ?: 0L },
                    pendingCount = list.count { it.settlementState == SettlementStates.PENDING_REVIEW },
                    unpricedCount = list.count { it.pricingStatus == PricingStatuses.UNPRICED },
                )
            }
            .sortedByDescending { it.key }
}
