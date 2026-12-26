package com.example.dalyoko.data.budget

import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.harness.ToolSpec
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceAndUsageTest {
    @Test
    fun builtinDeepSeekMatchesHostAndEffectiveDateAndSnapshotHasFx() {
        val catalog = PriceCatalog(usdToCnyRate = "7.20", fxDate = "2026-12-26")
        val rule = catalog.match("deepseek", "api.deepseek.com", "DEEPSEEK", "deepseek-flash", "2026-12-26")
        assertNotNull(rule)
        rule!!
        assertEquals("CNY", rule.currency)
        assertTrue(rule.outputMicrosPerMillion > 0)
        assertTrue(rule.effectiveFrom <= "2026-12-26")
        // Effective date before rule takes effect -> no match.
        assertNull(catalog.match("deepseek", "api.deepseek.com", "DEEPSEEK", "deepseek-flash", "2020-01-01"))
        val json = PriceCalculator.snapshotJson(rule)
        assertTrue(json.contains("outputMicrosPerMillion"))
        assertTrue(json.contains("fxRateToCny"))
    }

    @Test
    fun customRuleOverridesBuiltinAndDateSelectsLatestEffective() {
        val custom = PriceRule(
            ruleId = "custom-1",
            providerMatch = "my-proxy.example.com",
            modelPattern = "gpt-*",
            currency = "USD",
            effectiveFrom = "2026-12-01",
            cacheHitMicrosPerMillion = 500_000,
            cacheMissMicrosPerMillion = 2_000_000,
            cacheWriteMicrosPerMillion = 2_000_000,
            outputMicrosPerMillion = 10_000_000,
            fxRateToCny = "7.10",
            fxSource = "自定义汇率",
            fxDate = "2026-12-20",
            isCustom = true,
        )
        val newer = custom.copy(ruleId = "custom-2", effectiveFrom = "2026-12-20", outputMicrosPerMillion = 12_000_000)
        val catalog = PriceCatalog(customRules = listOf(custom, newer), fxDate = "2026-12-26")
        val matched = catalog.match("custom-p1", "my-proxy.example.com", "OPENAI_COMPAT", "gpt-4o", "2026-12-26")
        assertEquals("custom-2", matched?.ruleId)
        val olderDay = catalog.match("custom-p1", "my-proxy.example.com", "OPENAI_COMPAT", "gpt-4o", "2026-12-10")
        assertEquals("custom-1", olderDay?.ruleId)
        // Exact profile match beats wildcard host-only custom rules.
        val byProfile = PriceRule(
            ruleId = "by-profile", providerMatch = "custom-p1", modelPattern = "gpt-4o",
            currency = "CNY", effectiveFrom = "2026-01-01", cacheHitMicrosPerMillion = 1,
            cacheMissMicrosPerMillion = 2, cacheWriteMicrosPerMillion = 2, outputMicrosPerMillion = 3,
            isCustom = true,
        )
        val c2 = PriceCatalog(customRules = listOf(custom, byProfile), fxDate = "2026-12-26")
        assertEquals("by-profile", c2.match("custom-p1", "my-proxy.example.com", "OPENAI_COMPAT", "gpt-4o", "2026-12-26")?.ruleId)
        // Unknown model -> null (未定价).
        assertNull(catalog.match("custom-p1", "my-proxy.example.com", "OPENAI_COMPAT", "mystery-model", "2026-12-26"))
    }

    @Test
    fun microYuanMathSeparatesCacheCategoriesAndNeverDoubleCountsReasoningOrFx() {
        val rule = PriceRule(
            ruleId = "r", providerMatch = "api.deepseek.com", modelPattern = "deepseek*",
            currency = "CNY", cacheHitMicrosPerMillion = 500_000, cacheMissMicrosPerMillion = 2_000_000,
            cacheWriteMicrosPerMillion = 2_000_000, outputMicrosPerMillion = 3_000_000,
        )
        // 1M cacheHit (0.5 CNY) + 1M cacheMiss (2 CNY) + 1M output (3 CNY) = 5.5 CNY.
        val usage = ParsedUsage(cacheHitTokens = 1_000_000, cacheMissTokens = 1_000_000, cacheWriteTokens = 0, outputTokens = 1_000_000, reasoningTokens = 400_000)
        assertEquals(5_500_000L, PriceCalculator.originalMicros(rule, usage))
        assertEquals(5_500_000L, PriceCalculator.cnyMicros(rule, usage))
        assertEquals("5.50", PriceCalculator.formatYuan(5_500_000))

        val usd = rule.copy(currency = "USD", fxRateToCny = "7.25")
        // $15 output per 1M for 100k tokens = $1.5 -> 1_500_000 USD micros -> * 7.25 = 10.875 CNY.
        val usdUsage = ParsedUsage(0, 0, 0, 100_000, 50_000)
        assertEquals(1_500_000L, PriceCalculator.originalMicros(usd.copy(outputMicrosPerMillion = 15_000_000), usdUsage))
        val usdRule = usd.copy(outputMicrosPerMillion = 15_000_000)
        assertEquals(10_875_000L, PriceCalculator.cnyMicros(usdRule, usdUsage))
    }

    @Test
    fun usageParserHandlesDeepSeekOpenAiAndAnthropicShapes() {
        val ds = UsageParser.parse(
            """{"prompt_tokens":1000,"completion_tokens":200,"total_tokens":1200,"prompt_cache_hit_tokens":600,"prompt_cache_miss_tokens":400,"completion_tokens_details":{"reasoning_tokens":80}}""",
        )!!
        assertEquals(600L, ds.cacheHitTokens)
        assertEquals(400L, ds.cacheMissTokens)
        assertEquals(0L, ds.cacheWriteTokens)
        assertEquals(200L, ds.outputTokens)
        assertEquals(80L, ds.reasoningTokens)
        assertEquals(1000L, ds.totalInputTokens)

        val oai = UsageParser.parse(
            """{"prompt_tokens":800,"completion_tokens":50,"prompt_tokens_details":{"cached_tokens":300}}""",
        )!!
        assertEquals(300L, oai.cacheHitTokens)
        assertEquals(500L, oai.cacheMissTokens)

        // Anthropic: input_tokens is uncached only; cache read/write are separate.
        val ant = UsageParser.parse(
            """{"input_tokens":120,"output_tokens":42,"cache_read_input_tokens":800,"cache_creation_input_tokens":100,"prompt_tokens":1020,"completion_tokens":42,"total_tokens":1062}""",
        )!!
        assertEquals(800L, ant.cacheHitTokens)
        assertEquals(120L, ant.cacheMissTokens)
        assertEquals(100L, ant.cacheWriteTokens)
        assertEquals(42L, ant.outputTokens)
        assertEquals(1020L, ant.totalInputTokens)

        assertNull(UsageParser.parse(null))
        assertNull(UsageParser.parse(""))
        assertNull(UsageParser.parse("not-json"))
        assertNull(UsageParser.parse("""{"foo":1}"""))
    }

    @Test
    fun inputEstimatorUsesSerializedBytesAndSeparatesToolsAndAttachments() {
        val msgs = listOf(
            AgentMessage(AgentRole.SYSTEM, "你是助手"),
            AgentMessage(AgentRole.USER, "你好世界，请帮我检查文件。"),
        )
        val tools = listOf(ToolSpec("files_read", "读取文件内容", """{"type":"object","properties":{"path":{"type":"string"}}}""", ToolRisk.READ_ONLY))
        val est = InputEstimator.estimate(msgs, tools, maxOutputTokens = 1024)
        assertTrue(est.bodyTokens > msgs.sumOf { it.content.length })
        assertTrue(est.toolSpecTokens > 0)
        assertEquals(0L, est.attachmentTokens)
        assertEquals(1024L, est.outputReserveTokens)
        assertTrue(est.upperInputTokens >= est.bodyTokens + est.toolSpecTokens)

        val withImage = msgs + AgentMessage(
            AgentRole.USER,
            "看图",
            contentBlocks = buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", "看图") })
                add(buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", "data:image/png;base64," + "A".repeat(400_000)) }
                })
            },
        )
        val est2 = InputEstimator.estimate(withImage, tools, maxOutputTokens = 2048)
        assertTrue(est2.attachmentTokens > est.attachmentTokens + 10_000)
        assertTrue(est2.upperInputTokens > est.upperInputTokens)
    }

    @Test
    fun csvExportContainsLedgerColumnsAndNeverAnyConversationText() {
        val secretBody = "机密聊天正文-不该出现在CSV"
        val row = UsageLedgerEntryEntity(
            attemptId = "a1,quoted", logicalRequestId = "l1", parentAttemptId = "l1", poolKey = "run:r1",
            runId = "r1", conversationId = "c1", workspaceKey = "default", kind = "MAIN",
            providerProfileId = "deepseek", providerLabel = "DeepSeek,官方", baseUrl = "https://api.deepseek.com/",
            endpointHost = "api.deepseek.com", model = "deepseek-flash", currency = "CNY",
            pricingStatus = "PRICED", settlementState = "SETTLED",
            promptTokens = 1000, cacheHitTokens = 600, cacheMissTokens = 400, cacheWriteTokens = 0,
            completionTokens = 100, reasoningTokens = 20, originalAmountMicros = 1_100_000,
            settledCostMicros = 1_100_000, reservedCostMicros = 9_000_000, maxTokensReserved = 1024,
            dayKey = "2026-12-26", priceSnapshotJson = "{}", estimateBreakdownJson = "{}",
            createdAt = 1000L, updatedAt = 2000L, settledAt = 2000L,
        )
        val csv = UsageCsvExporter.export(listOf(row))
        val lines = csv.trim().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("attemptId"))
        assertFalse(lines[0].contains("正文") && !lines[0].contains("token"))
        assertFalse(lines[0].contains("draftText"))
        assertFalse(lines[0].contains("content"))
        assertTrue(csv.contains(""" "a1,quoted" """.trim()))
        assertTrue(csv.contains(""" "DeepSeek,官方" """.trim()))
        assertFalse(csv.contains(secretBody))
    }
}
