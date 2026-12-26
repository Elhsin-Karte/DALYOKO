package com.example.dalyoko.data.budget

import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class LedgerQueryTest {
    private fun entry(
        id: String,
        kind: String = AttemptKinds.MAIN,
        state: String = SettlementStates.SETTLED,
        pricing: String = PricingStatuses.PRICED,
        cost: Long? = 3500L,
        reserved: Long = 5000L,
        day: String = "2026-12-26",
        provider: String = "deepseek",
        model: String = "deepseek-flash",
        ws: String = "default",
    ) = UsageLedgerEntryEntity(
        attemptId = id, logicalRequestId = "lr-$id", parentAttemptId = null,
        poolKey = "run:r1", runId = "r1", conversationId = "c1", workspaceKey = ws,
        kind = kind, providerProfileId = provider, providerLabel = provider, baseUrl = "https://api.deepseek.com/",
        endpointHost = "api.deepseek.com", model = model, currency = "CNY",
        pricingStatus = pricing, settlementState = state,
        promptTokens = 1000, cacheHitTokens = 0, cacheMissTokens = 1000, cacheWriteTokens = 0,
        completionTokens = 500, reasoningTokens = 0,
        originalAmountMicros = cost, settledCostMicros = cost, reservedCostMicros = reserved,
        maxTokensReserved = 1000, dayKey = day, priceSnapshotJson = null, estimateBreakdownJson = null,
        createdAt = 1L, updatedAt = 1L, settledAt = 1L,
    )

    @Test
    fun labelsCoverAllKindsAndPricingOrMissingUsageStates() {
        assertEquals("主模型", LedgerQuery.kindLabel(AttemptKinds.MAIN))
        assertEquals("子任务", LedgerQuery.kindLabel(AttemptKinds.SUBAGENT))
        assertEquals("手动摘要", LedgerQuery.kindLabel(AttemptKinds.SUMMARY))
        assertEquals("自动预热", LedgerQuery.kindLabel(AttemptKinds.PREWARM))
        assertEquals("打断重采样", LedgerQuery.kindLabel(AttemptKinds.STEER))
        assertEquals("兼容重试", LedgerQuery.kindLabel(AttemptKinds.COMPAT_RETRY))
        assertEquals("设置测试", LedgerQuery.kindLabel(AttemptKinds.SETTINGS_TEST))

        assertEquals("已结算", LedgerQuery.statusLabel(entry("1")))
        assertEquals("待核对", LedgerQuery.statusLabel(entry("2", state = SettlementStates.PENDING_REVIEW)))
        assertEquals("未定价", LedgerQuery.statusLabel(entry("3", pricing = PricingStatuses.UNPRICED)))
        assertEquals("已预留", LedgerQuery.statusLabel(entry("4", state = SettlementStates.RESERVED)))
        assertEquals("已释放", LedgerQuery.statusLabel(entry("5", state = SettlementStates.RELEASED)))
        assertEquals("未知任务", LedgerQuery.kindLabel("OTHER"))
    }

    @Test
    fun microFormattingKeepsSmallYuanAmountsVisible() {
        assertEquals("¥0", LedgerQuery.formatCost(0L))
        assertEquals("¥0.0035", LedgerQuery.formatCost(3500L))
        assertEquals("¥12.50", LedgerQuery.formatCost(12_500_000L))
        assertEquals("¥0.0008", LedgerQuery.formatCost(800L))
    }

    @Test
    fun summaryDeduplicatesAttemptIdsAndSeparatesUnknownFromSettled() {
        val items = listOf(
            entry("a", cost = 3500L),
            entry("a", cost = 3500L),
            entry("b", kind = AttemptKinds.SUBAGENT, state = SettlementStates.PENDING_REVIEW, cost = null, reserved = 6000L),
            entry("c", pricing = PricingStatuses.UNPRICED, cost = null, reserved = 0L),
            entry("d", state = SettlementStates.RELEASED, cost = null, reserved = 2000L),
        )
        val grouped = LedgerQuery.summarize(items, LedgerGroupBy.DAY)
        assertEquals(1, grouped.size)
        val row = grouped.single()
        assertEquals("2026-12-26", row.key)
        assertEquals(4, row.count)
        assertEquals(3500L, row.settledMicros)
        assertEquals(1, row.pendingCount)
        assertEquals(1, row.unpricedCount)

        assertEquals("¥12.50", LedgerQuery.formatCost(12_500_000L))
    }

    @Test
    fun filtersAndPreviewHeadlineBehaveDeterministically() {
        val items = listOf(
            entry("1", day = "2026-12-25", provider = "p1", model = "m1", ws = "w1"),
            entry("2", day = "2026-12-26", provider = "p2", model = "m2", ws = "w2"),
        )
        assertEquals(listOf("2"), LedgerQuery.filter(items, day = "2026-12-26").map { it.attemptId })
        assertEquals(listOf("1"), LedgerQuery.filter(items, provider = "p1", model = "m1", workspace = "w1").map { it.attemptId })
        assertEquals(2, LedgerQuery.filter(items, day = "").size)
        assertEquals("m2", LedgerQuery.summarize(items, LedgerGroupBy.MODEL).firstOrNull { it.key == "m2" }?.key)

        assertEquals("预计 ¥0.0035–0.0120 · 任务上限 ¥1.00", LedgerQuery.previewHeadline(3500L, 12_000L, 1_000_000L, priced = true))
        assertEquals("未定价 · 任务上限 ¥1.00", LedgerQuery.previewHeadline(null, null, 1_000_000L, priced = false))
    }
}
