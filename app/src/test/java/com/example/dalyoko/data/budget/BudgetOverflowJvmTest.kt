package com.example.dalyoko.data.budget

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetOverflowJvmTest {
    @Test
    fun hugeAffordableQuotientDoesNotWrapToZeroOrNegative() = runBlocking {
        val store = InMemoryBudgetStore()
        val rule = PriceRule(
            ruleId = "usd-tiny-out", providerMatch = "deepseek", modelPattern = "deepseek-flash",
            currency = "USD", cacheMissMicrosPerMillion = 0L, cacheHitMicrosPerMillion = 0L,
            outputMicrosPerMillion = 1L, fxRateToCny = "0.000001",
        )
        val limits = BudgetLimits(dailyLimitMicros = 20_000_000L, taskLimitMicros = 10_000_000L, taskMaxRequests = 40, strictMode = false, maxOutputTokens = 4096)
        val gate = BudgetGate(store, { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule))) })
        var permitMax = -1
        val out = gate.withAttempt(
            baseUrl = "https://api.deepseek.com", host = "api.deepseek.com", providerType = "DEEPSEEK", model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
            defaultMaxTokens = 4096, minOutputTokens = 1,
        ) { p -> permitMax = p.maxTokens; AttemptResult("ok") }
        assertEquals("ok", out)
        assertEquals("巨额可负担输出上界必须封顶在 targetDefault，而不能 BigDecimal.toLong 回绕成 0", 4096, permitMax)
    }

    @Test
    fun thinkingBudgetPlusOutputCapDoesNotOverflowInt() = runBlocking {
        val store = InMemoryBudgetStore()
        val rule = PriceRule(
            ruleId = "cny-out", providerMatch = "deepseek", modelPattern = "deepseek-flash",
            currency = "CNY", cacheMissMicrosPerMillion = 0L, cacheHitMicrosPerMillion = 0L,
            outputMicrosPerMillion = 3_000_000L, fxRateToCny = "1",
        )
        val limits = BudgetLimits(dailyLimitMicros = 20_000_000L, taskLimitMicros = 10_000_000L, taskMaxRequests = 40, strictMode = false, maxOutputTokens = 4096)
        val gate = BudgetGate(store, { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule))) })
        var permitMax = -1
        val out = gate.withAttempt(
            baseUrl = "https://api.deepseek.com", host = "api.deepseek.com", providerType = "DEEPSEEK", model = "deepseek-flash",
            messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
            defaultMaxTokens = 4096, minOutputTokens = 1, thinkingBudgetTokens = Int.MAX_VALUE,
        ) { p -> permitMax = p.maxTokens; AttemptResult("ok") }
        assertEquals("ok", out)
        assertEquals("thinkingBudgetTokens + maxOutputTokens 溢出为负时必须仍得到正常正上限", 4096, permitMax)
    }
}
