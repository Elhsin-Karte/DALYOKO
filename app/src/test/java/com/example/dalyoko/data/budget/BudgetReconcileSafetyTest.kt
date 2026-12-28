package com.example.dalyoko.data.budget

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fault-injection tests for Bug 33 (budget reconcile interface safety). Pure JVM, no network. */
class BudgetReconcileSafetyTest {
    private val host = "custom-budget-host.example.com"
    private val day = "2026-12-26"

    private fun gate(store: BudgetStore): BudgetGate {
        val rule = PriceRule(
            ruleId = "sim-fixed-safety", providerMatch = host, modelPattern = "sim-model*",
            currency = "CNY", effectiveFrom = "2026-01-01",
            cacheHitMicrosPerMillion = 1_000_000L, cacheMissMicrosPerMillion = 10_000_000L,
            cacheWriteMicrosPerMillion = 10_000_000L, outputMicrosPerMillion = 20_000_000L,
            fxRateToCny = "1", isCustom = true,
        )
        val limits = BudgetLimits(dailyLimitMicros = 50_000_000L, taskLimitMicros = 10_000_000L, taskMaxRequests = 40)
        return BudgetGate(
            store,
            { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule), usdToCnyRate = "7", fxDate = day)) },
            dayKeyProvider = { day },
        )
    }

    @Test
    fun activeInFlightReservationCannotBeManuallyReconciled(): Unit = runBlocking {
        coroutineScope {
            val store = InMemoryBudgetStore()
            val g = gate(store)
            val entered = CompletableDeferred<String>()
            val release = CompletableDeferred<Unit>()
            val job = async {
                g.withAttempt(
                    baseUrl = "https://$host/v1/", host = host, providerType = "OPENAI_COMPAT",
                    model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "测试")), tools = emptyList(),
                    defaultMaxTokens = 100,
                ) { permit ->
                    entered.complete(permit.attemptId)
                    release.await()
                    AttemptResult("ok", """{"prompt_tokens":100,"completion_tokens":10}""")
                }
            }
            val attemptId = withTimeout(5_000) { entered.await() }
            assertEquals(SettlementStates.RESERVED, store.getEntry(attemptId)!!.settlementState)

            val early = g.reconcileAttempt(attemptId, """{"prompt_tokens":1,"completion_tokens":1}""")
            assertFalse("仍在 activePermits 中的在飞请求禁止人工提前结算", early)
            assertEquals("提前结算被拒后必须仍保持 RESERVED 等待真实返回", SettlementStates.RESERVED, store.getEntry(attemptId)!!.settlementState)

            release.complete(Unit)
            job.await()
            assertEquals("真实请求返回后仍能正常结算", SettlementStates.SETTLED, store.getEntry(attemptId)!!.settlementState)
        }
    }

    @Test
    fun corruptOrNullUsageOnPendingReviewStaysPendingNotZeroSettled(): Unit = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        lateinit var id: String
        g.withAttempt(
            baseUrl = "https://$host/v1/", host = host, providerType = "OPENAI_COMPAT",
            model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "测试")), tools = emptyList(),
            defaultMaxTokens = 100,
        ) { p -> id = p.attemptId; AttemptResult("partial", usageJson = null) }
        assertEquals(SettlementStates.PENDING_REVIEW, store.getEntry(id)!!.settlementState)
        assertEquals(ReservationStatuses.ACTIVE, store.getReservation(id)!!.status)

        for (bad in listOf<String?>(
            null, "{corrupt-usage", "not-json", "[1,2,3]", """{"prompt_tokens":"not-a-number"}""",
            """{"prompt_tokens":null}""", """{"prompt_tokens":-5,"completion_tokens":10}""", "{}",
        )) {
            val ok = g.reconcileAttempt(id, bad)
            assertFalse("usage 解析失败 ($bad) 绝不能按 0 费用结算", ok)
            val entry = store.getEntry(id)!!
            assertEquals("解析失败后必须保留 PENDING_REVIEW 待核对状态", SettlementStates.PENDING_REVIEW, entry.settlementState)
            assertEquals(ReservationStatuses.ACTIVE, store.getReservation(id)!!.status)
        }

        assertTrue("有效 usage 的人工核对结算仍应正常允许", g.reconcileAttempt(id, """{"prompt_tokens":100,"completion_tokens":10}"""))
        val settled = store.getEntry(id)!!
        assertEquals(SettlementStates.SETTLED, settled.settlementState)
        assertTrue(settled.settledCostMicros ?: 0L > 0L)
    }

    @Test
    fun explicitZeroCostConfirmationIsSeparateActionAndOnlyOnPending(): Unit = runBlocking {
        val store = InMemoryBudgetStore()
        val g = gate(store)
        lateinit var id: String
        g.withAttempt(
            baseUrl = "https://$host/v1/", host = host, providerType = "OPENAI_COMPAT",
            model = "sim-model-1", messages = listOf(AgentMessage(AgentRole.USER, "测试")), tools = emptyList(),
            defaultMaxTokens = 100,
        ) { p -> id = p.attemptId; AttemptResult("partial", usageJson = null) }
        assertEquals(SettlementStates.PENDING_REVIEW, store.getEntry(id)!!.settlementState)

        assertTrue("独立显式零费用确认允许处理 PENDING_REVIEW 并释放预留", g.confirmZeroCostAttempt(id))
        assertEquals(SettlementStates.RELEASED, store.getEntry(id)!!.settlementState)
        assertEquals(ReservationStatuses.RELEASED, store.getReservation(id)!!.status)
        assertFalse("重复操作幂等拒绝", g.confirmZeroCostAttempt(id))
    }
}
