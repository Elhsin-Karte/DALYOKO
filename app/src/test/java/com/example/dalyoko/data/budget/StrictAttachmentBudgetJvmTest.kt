package com.example.dalyoko.data.budget

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictAttachmentBudgetJvmTest {
    private val rule = PriceRule(
        ruleId = "custom-local", providerMatch = "127.0.0.1", modelPattern = "test-model",
        cacheHitMicrosPerMillion = 500_000L, cacheMissMicrosPerMillion = 2_000_000L,
        cacheWriteMicrosPerMillion = 2_000_000L, outputMicrosPerMillion = 3_000_000L,
        isCustom = true,
    )

    private fun blocksJson(raw: String) = JsonArray(listOf(Json.parseToJsonElement(raw)))

    @Test
    fun unboundedInputDetectorFlagsFileAndImageBlocksButNotPlainTextOrTools() {
        val plain = AgentMessage(AgentRole.USER, "纯文本问题，不含附件")
        val tool = AgentMessage(AgentRole.TOOL, "tool result text", toolCallId = "c1")
        assertFalse(InputEstimator.hasUnboundedInput(listOf(plain, tool)))

        val fileMsg = plain.copy(contentBlocks = blocksJson("""{"type":"file","file_id":"file-123"}"""))
        val imageMsg = plain.copy(contentBlocks = blocksJson("""{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}"""))
        val anthropicImg = plain.copy(contentBlocks = blocksJson("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AAAA"}}"""))
        assertTrue(InputEstimator.hasUnboundedInput(listOf(plain, fileMsg)))
        assertTrue(InputEstimator.hasUnboundedInput(listOf(imageMsg)))
        assertTrue(InputEstimator.hasUnboundedInput(listOf(anthropicImg)))
    }

    @Test
    fun strictPrecheckThrowsNoUpperBoundWithoutWritingLedgerOrWarningNormalMode(): Unit = runBlocking {
        val strictStore = InMemoryBudgetStore()
        val strictGate = BudgetGate(strictStore, { BudgetGateConfig(BudgetLimits(strictMode = true), PriceCatalog(customRules = listOf(rule))) })
        val err = runCatching {
            strictGate.precheckUnboundedAttachments("run:r-strict", 2, "2 个文档/图片附件")
        }.exceptionOrNull()
        assertTrue("expected BudgetExceededException, got $err", err is BudgetExceededException)
        assertEquals("NO_UPPER_BOUND_STRICT", (err as BudgetExceededException).reasonCode)
        assertTrue(err.message.orEmpty().contains("草稿") && err.message.orEmpty().contains("附件"))
        assertTrue(strictStore.getAllEntries().isEmpty())

        val normalStore = InMemoryBudgetStore()
        val normalGate = BudgetGate(normalStore, { BudgetGateConfig(BudgetLimits(), PriceCatalog(customRules = listOf(rule))) })
        coroutineScope {
            val warnDeferred = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                withTimeout(3_000) { normalGate.attachmentCostWarnings.first() }
            }
            val blockDeferred = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                kotlinx.coroutines.withTimeoutOrNull(300) { normalGate.budgetBlocks.first() }
            }
            normalGate.precheckUnboundedAttachments("run:r-normal", 2, "2 个文档/图片附件")
            val warn = warnDeferred.await()
            assertTrue("warning should mention cost uncertainty: $warn", warn.contains("超出") && warn.contains("费用"))
            assertEquals(null, blockDeferred.await())
        }
        assertTrue(normalStore.getAllEntries().isEmpty())
    }

    @Test
    fun normalPrecheckBlocksWhenDailyBudgetAlreadyExhaustedWithoutLedgerWrite(): Unit = runBlocking {
        val store = InMemoryBudgetStore()
        val gate = BudgetGate(store, { BudgetGateConfig(BudgetLimits(dailyLimitMicros = 0L, strictMode = false), PriceCatalog(customRules = listOf(rule))) })
        val err = runCatching { gate.precheckUnboundedAttachments("run:r-zero", 1, "1 个文档") }.exceptionOrNull()
        assertTrue(err is BudgetExceededException)
        assertEquals("DAILY_LIMIT", (err as BudgetExceededException).reasonCode)
        assertTrue(store.getAllEntries().isEmpty())
    }
}
