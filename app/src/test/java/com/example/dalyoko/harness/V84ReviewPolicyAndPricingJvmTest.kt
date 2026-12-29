package com.example.dalyoko.harness

import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.formatBudgetRunError
import com.example.dalyoko.data.budget.isBudgetRelatedErrorText
import com.example.dalyoko.ui.settings.formatCustomRulePriceLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V84ReviewPolicyAndPricingJvmTest {
    private val baseInput = SendReviewInput(
        attachmentCount = 0,
        contextCharCount = 120L,
        providerChanged = false,
        autoEditPermission = false,
        crossBranchReferenceCount = 0,
        estimatedHighCostCnyMicros = 10_000L,
        strictModeUnboundedEstimate = false,
        recoveredSource = null,
    )

    @Test
    fun plainShortChatNeverNeedsReviewButEachHighRiskItemTriggersSpecificReason() {
        assertTrue(highRiskReviewReasons(baseInput).isEmpty())
        assertTrue(highRiskReviewReasons(baseInput.copy(attachmentCount = 1)).any { it.contains("附件") })
        assertTrue(highRiskReviewReasons(baseInput.copy(contextCharCount = 100_001L)).any { it.contains("上下文") })
        assertFalse(highRiskReviewReasons(baseInput.copy(contextCharCount = 100_000L)).any { it.contains("复核阈值") })
        assertTrue(highRiskReviewReasons(baseInput.copy(providerChanged = true)).any { it.contains("服务商") })
        assertTrue(highRiskReviewReasons(baseInput.copy(autoEditPermission = true)).any { it.contains("自动编辑") })
        assertTrue(highRiskReviewReasons(baseInput.copy(crossBranchReferenceCount = 2)).any { it.contains("跨分支") || it.contains("其他分支") })
        assertTrue(highRiskReviewReasons(baseInput.copy(estimatedHighCostCnyMicros = 1_000_000L)).any { it.contains("费用") })
        assertTrue(highRiskReviewReasons(baseInput.copy(strictModeUnboundedEstimate = true)).any { it.contains("严格预算") })
        assertTrue(highRiskReviewReasons(baseInput.copy(recoveredSource = "排队")).any { it.contains("排队") })
    }

    @Test
    fun permissionCeilingCapsEffectiveModeAndAutoApprovalEvenWhenPolicyLoosens() {
        assertEquals(AgentPermissionMode.ASK, ExecutionPolicy.capMode(AgentPermissionMode.AUTO_EDIT, AgentPermissionMode.ASK))
        assertEquals(AgentPermissionMode.CHAT, ExecutionPolicy.capMode(AgentPermissionMode.ASK, AgentPermissionMode.CHAT))
        assertEquals(AgentPermissionMode.AUTO_EDIT, ExecutionPolicy.capMode(AgentPermissionMode.AUTO_EDIT, null))
        assertEquals(AgentPermissionMode.PLAN, ExecutionPolicy.minMode(AgentPermissionMode.PLAN, AgentPermissionMode.AUTO_EDIT))
        assertEquals(AgentPermissionMode.ASK, ExecutionPolicy.minMode(AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT))

        val writeSpec = ToolSpec("files_write", "write", "{}", ToolRisk.WRITE)
        val loosenedWithCeiling = ExecutionPolicy(
            requestedMode = AgentPermissionMode.AUTO_EDIT,
            taskMode = true,
            permissionCeiling = AgentPermissionMode.ASK,
        )
        assertEquals(AgentPermissionMode.ASK, loosenedWithCeiling.effectiveMode)
        assertFalse("ASK 上限下写工具不得自动批准", loosenedWithCeiling.autoApproves(writeSpec))
        assertTrue(loosenedWithCeiling.isToolExposed("files_write", ToolRisk.WRITE))

        val loosenedAgain = loosenedWithCeiling.withMode(AgentPermissionMode.AUTO_EDIT, taskModeFlag = true)
        assertEquals("动态放宽档位仍不得突破 permissionCeiling", AgentPermissionMode.ASK, loosenedAgain.effectiveMode)
    }

    @Test
    fun maxRequestsBudgetErrorHasStructuredCodeAndNonBudgetErrorsAreNotMisclassified() {
        val ex = BudgetExceededException("MAX_REQUESTS", "本任务模型请求次数已达上限（1 次），已暂停发送", "task:user:u1", 5_000_000L, 0L)
        val formatted = formatBudgetRunError(ex)
        assertTrue(formatted.startsWith("[BUDGET:MAX_REQUESTS]"))
        assertTrue(isBudgetRelatedErrorText(formatted))
        assertTrue(isBudgetRelatedErrorText("离线预算不足已暂停"))
        assertFalse(isBudgetRelatedErrorText("HTTP 502 Bad Gateway 网络波动"))
        assertFalse(isBudgetRelatedErrorText(null))
    }

    @Test
    fun usdCustomPriceShowsDollarOriginalFxMetadataAndCnyConvertedLinesWhileCnyShowsYuanOnly() {
        val usd = PriceRule(
            ruleId = "r-usd", providerMatch = "openai", modelPattern = "gpt-*",
            currency = "USD", effectiveFrom = "2026-12-01",
            cacheHitMicrosPerMillion = 300_000L, cacheMissMicrosPerMillion = 3_000_000L,
            cacheWriteMicrosPerMillion = 3_750_000L, outputMicrosPerMillion = 15_000_000L,
            fxRateToCny = "7.20", fxSource = "测试汇率源", fxDate = "2026-12-01", isCustom = true,
        )
        val line = formatCustomRulePriceLine(usd)
        assertTrue(line.contains('$'))
        assertTrue(line.contains("原币 USD"))
        assertTrue(line.contains("7.20"))
        assertTrue(line.contains("2026-12-01"))
        assertTrue(line.contains("测试汇率源"))
        assertTrue(line.contains('¥'))
        assertTrue("人民币折算须包含 3*7.2=21.6 每百万未命中", line.contains("21.6"))

        val cny = usd.copy(currency = "CNY", fxRateToCny = "1", fxSource = "人民币原币")
        val cnyLine = formatCustomRulePriceLine(cny)
        assertTrue(cnyLine.contains('¥'))
        assertFalse(cnyLine.contains('$'))
        assertFalse(cnyLine.contains("参考汇率"))
    }
}
