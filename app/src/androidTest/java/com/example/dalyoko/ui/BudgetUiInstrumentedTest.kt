package com.example.dalyoko.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.budget.AttemptKinds
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.CostEstimatePreview
import com.example.dalyoko.data.budget.InputEstimate
import com.example.dalyoko.data.budget.LedgerGroupBy
import com.example.dalyoko.data.budget.PoolBudgetSummary
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.ui.chat.BudgetChoiceDialog
import com.example.dalyoko.ui.chat.BudgetSummaryBar
import com.example.dalyoko.ui.settings.LedgerSummaryPanel
import com.example.dalyoko.ui.tasks.RunLedgerSummaryContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BudgetUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun preview(priced: Boolean = true) = CostEstimatePreview(
        lowCnyMicros = 3500L, highCnyMicros = 12_000L,
        estimate = InputEstimate(bodyTokens = 120, toolSpecTokens = 40, attachmentTokens = 0, outputReserveTokens = 512, upperInputTokens = 180),
        rule = if (priced) PriceRule("r1", "deepseek", "*") else null,
        taskLimitMicros = 1_000_000L, remainingDailyMicros = 20_000_000L,
    )

    @Test
    fun summaryBarExpandsBreakdownAndDispatchesScopeAndOutputChanges() {
        var scopePicked: Int? = -1
        var maxOutPicked = -1
        composeRule.setContent {
            BudgetSummaryBar(
                preview = preview(), scopeLimit = null, maxOutputTokens = 4096,
                onScopeLimitChange = { scopePicked = it }, onMaxOutputChange = { maxOutPicked = it },
            )
        }
        composeRule.onNodeWithText("预计 ¥0.0035–0.0120 · 任务上限 ¥1.00").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("正文约 120 Token · 工具说明约 40 Token · 附件约 0 Token").assertIsDisplayed()
        composeRule.onNodeWithText("近 5 条").performClick()
        assertEquals(5, scopePicked)
        composeRule.onNodeWithText("512").performClick()
        assertEquals(512, maxOutPicked)
    }

    @Test
    fun unpricedPreviewShowsUnpricedInsteadOfZero() {
        composeRule.setContent {
            BudgetSummaryBar(preview = preview(priced = false), scopeLimit = null, maxOutputTokens = 2048, {}, {})
        }
        composeRule.onNodeWithText("未定价 · 任务上限 ¥1.00").assertIsDisplayed()
    }

    @Test
    fun budgetChoiceDialogOffersExactlyThreeSafeChoicesWithoutAutoResume() {
        var action = ""
        val err = BudgetExceededException("TASK_LIMIT", "本次任务预算已用完", poolKey = "run:r1", limitMicros = 1_000_000L, remainingMicros = 1000L)
        composeRule.setContent {
            BudgetChoiceDialog(
                error = err,
                onStopAndKeep = { action = "stop" },
                onShrinkScope = { action = "shrink" },
                onAddBudget = { amount -> action = "add:$amount" },
                onDismiss = { action = "dismiss" },
            )
        }
        composeRule.onNodeWithText("停止并保留成果").performClick()
        assertEquals("stop", action)
        composeRule.onNodeWithText("缩减范围（最近 20 条并重新预览）").performClick()
        assertEquals("shrink", action)
        composeRule.onNodeWithText("¥0.50").performClick()
        composeRule.onNodeWithText("本次追加预算").performClick()
        assertEquals("add:0.50", action)
    }

    private fun ledgerEntry(id: String, state: String, pricing: String, kind: String) = UsageLedgerEntryEntity(
        attemptId = id, logicalRequestId = "lr-$id", parentAttemptId = null, poolKey = "run:r1",
        runId = "r1", conversationId = "c1", workspaceKey = "default", kind = kind,
        providerProfileId = "deepseek", providerLabel = "DeepSeek", baseUrl = "https://api.deepseek.com/",
        endpointHost = "api.deepseek.com", model = "deepseek-flash", currency = "CNY",
        pricingStatus = pricing, settlementState = state,
        promptTokens = 100, cacheHitTokens = 0, cacheMissTokens = 100, cacheWriteTokens = 0,
        completionTokens = 20, reasoningTokens = 0,
        originalAmountMicros = 3500, settledCostMicros = if (state == SettlementStates.SETTLED && pricing == PricingStatuses.PRICED) 3500 else null,
        reservedCostMicros = 2000, maxTokensReserved = 500, dayKey = "2026-12-26",
        priceSnapshotJson = null, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = 1L,
    )

    @Test
    fun runLedgerShowsFourTotalsKindsAndManualReconcileOnlyForPending() {
        val entries = listOf(
            ledgerEntry("a1", SettlementStates.SETTLED, PricingStatuses.PRICED, AttemptKinds.MAIN),
            ledgerEntry("b2", SettlementStates.PENDING_REVIEW, PricingStatuses.PRICED, AttemptKinds.COMPAT_RETRY),
            ledgerEntry("c3", SettlementStates.SETTLED, PricingStatuses.UNPRICED, AttemptKinds.SUBAGENT),
        )
        var reconciledId: String? = null
        var toggled = false
        composeRule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
            RunLedgerSummaryContent(
                summary = PoolBudgetSummary("run:r1", 1_000_000L, 40, settledMicros = 3500L, reservedMicros = 2000L, pendingMicros = 2000L, remainingMicros = 996_500L, requestCount = 3),
                entries = entries, expanded = true, onToggleExpand = { toggled = true }, onAddBudget = {},
                onReconcileClick = { reconciledId = it.attemptId },
            )
            }
        }
        composeRule.onNodeWithText("已结算 ¥0.0035 · 已预留 ¥0.0020").assertIsDisplayed()
        composeRule.onNodeWithText("待核对 ¥0.0020 · 剩余预算 ¥0.9965 / ¥1.00").assertIsDisplayed()
        composeRule.onNodeWithText("主模型 · deepseek-flash").assertIsDisplayed()
        composeRule.onNodeWithText("兼容重试 · deepseek-flash").assertIsDisplayed()
        composeRule.onNodeWithText("子任务 · deepseek-flash").assertIsDisplayed()
        composeRule.onNodeWithText("未定价").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("待核对").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("手动核对用量").performScrollTo().performClick()
        assertEquals("b2", reconciledId)
        composeRule.onNodeWithText("收起账本").performScrollTo().performClick()
        assertTrue(toggled)
    }

    @Test
    fun sharedPoolReflectsOtherBranchButListsOnlyOwnAttempts() = kotlinx.coroutines.runBlocking<Unit> {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.example.dalyoko.data.local.AppDatabase::class.java).build()
        val container = com.example.dalyoko.AppContainer(context, db)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        try {
            container.recovered.await()
            db.budgetDao().insertPoolIgnore(com.example.dalyoko.data.local.BudgetPoolEntity("trial:test", 500_000, 40, 1, 1))
            val a = ledgerEntry("a", SettlementStates.SETTLED, PricingStatuses.PRICED, AttemptKinds.MAIN).copy(poolKey = "trial:test")
            db.budgetDao().insertEntryIgnore(a)
            composeRule.setContent { if (visible.value) com.example.dalyoko.ui.tasks.RunLedgerSection(container, "r1") }
            fun awaitSummary(total: String) {
                composeRule.waitUntil(5000) {
                    composeRule.onAllNodes(androidx.compose.ui.test.hasText("已结算 ¥$total · 已预留 ¥0")).fetchSemanticsNodes().isNotEmpty()
                }
            }
            awaitSummary("0.0035")
            db.budgetDao().insertEntryIgnore(a.copy(attemptId = "b", runId = "r2"))
            awaitSummary("0.0070")
            composeRule.onNodeWithText("逐条账本 (1)").assertIsDisplayed()
            composeRule.onNodeWithText("待核对 ¥0 · 剩余预算 ¥0.4930 / ¥0.5000").assertIsDisplayed()
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            db.close()
        }
    }

    @Test
    fun dailyCapDoesNotOfferAnIneffectiveTaskTopUp() {
        composeRule.setContent {
            BudgetChoiceDialog(BudgetExceededException("DAILY_LIMIT", "已达日限额", "run:r1", 1_000_000L), {}, {}, {}, {})
        }
        composeRule.onNodeWithText("今日上限 ¥1.00 · 剩余 ¥0").assertIsDisplayed()
        composeRule.onNodeWithText("本次追加预算").assertDoesNotExist()
    }

    @Test
    fun ledgerSummaryPanelSwitchesDimensionsAndExports() {
        val items = listOf(
            ledgerEntry("x1", SettlementStates.SETTLED, PricingStatuses.PRICED, AttemptKinds.MAIN),
            ledgerEntry("y2", SettlementStates.PENDING_REVIEW, PricingStatuses.UNPRICED, AttemptKinds.SUMMARY),
        )
        var by = LedgerGroupBy.DAY
        var exported = false
        composeRule.setContent {
            LedgerSummaryPanel(entries = items, groupBy = by, onGroupByChange = { by = it }, onExport = { exported = true })
        }
        composeRule.onNodeWithText("按模型").performClick()
        assertEquals(LedgerGroupBy.MODEL, by)
        composeRule.onNodeWithText("导出 CSV（不含会话正文）").performClick()
        assertTrue(exported)
    }
}
