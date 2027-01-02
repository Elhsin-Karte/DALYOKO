package com.example.dalyoko.data.budget

import org.junit.Assert.assertEquals
import org.junit.Test

class PriceCalculatorSingleRoundingRedTest {
    private fun usdRule(fx: String) = PriceRule(
        ruleId = "custom-usd-r",
        providerMatch = "custom",
        modelPattern = "m*",
        currency = "USD",
        cacheHitMicrosPerMillion = 1_250_000L,
        cacheMissMicrosPerMillion = 2_500_000L,
        cacheWriteMicrosPerMillion = 0L,
        outputMicrosPerMillion = 10_000_000L,
        fxRateToCny = fx,
        isCustom = true,
    )

    @Test
    fun cnyMicrosSingleRoundingMatchesExactCnyCostAtReservationCap() {
        // Exact sum = 137 * 2.5 + 1024 * 10 = 342.5 + 10240 = 10582.5 USD micros.
        // Exact CNY = 10582.5 * 7.2 = 76194.00 CNY micros, which is also reservation total (2466 + 73728).
        val usage = ParsedUsage(
            cacheHitTokens = 0L, cacheMissTokens = 137L, cacheWriteTokens = 0L,
            outputTokens = 1024L, reasoningTokens = 0L,
        )
        assertEquals("结算人民币微元不得先对原币四舍五入再乘汇率二次舍入而超出预算上限", 76_194L, PriceCalculator.cnyMicros(usdRule("7.2"), usage))
    }

    @Test
    fun cnyMicrosSingleRoundingMatchesExactDecimalSumWithOtherFraction() {
        // cacheHit 7 * 1.25 = 8.75, output 3 * 10 = 30 -> sum = 38.75 USD micros.
        // 38.75 * 7.23 = 280.1625 -> HALF_UP = 280. Old double rounding gives round(38.75)=39 -> round(39*7.23)=282.
        val usage = ParsedUsage(
            cacheHitTokens = 7L, cacheMissTokens = 0L, cacheWriteTokens = 0L,
            outputTokens = 3L, reasoningTokens = 0L,
        )
        assertEquals(280L, PriceCalculator.cnyMicros(usdRule("7.23"), usage))
    }

    @Test
    fun integerOriginalMicrosAndOriginalMicrosHelperUnchangedPositiveControl() {
        val rule = usdRule("7.25")
        val usage = ParsedUsage(
            cacheHitTokens = 0L, cacheMissTokens = 600L, cacheWriteTokens = 0L,
            outputTokens = 90L, reasoningTokens = 0L,
        )
        // sum = 600 * 2.5 + 90 * 10 = 1500 + 900 = 2400 exact USD micros; * 7.25 = 17400 exact CNY micros.
        assertEquals(2_400L, PriceCalculator.originalMicros(rule, usage))
        assertEquals(17_400L, PriceCalculator.cnyMicros(rule, usage))
        val frac = ParsedUsage(0L, 137L, 0L, 1024L, 0L)
        assertEquals("originalMicros 自身保留对原币微元的 HALF_UP 舍入契约不变", 10_583L, PriceCalculator.originalMicros(usdRule("7.2"), frac))
    }
}
