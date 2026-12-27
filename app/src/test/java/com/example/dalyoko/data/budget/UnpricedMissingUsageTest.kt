package com.example.dalyoko.data.budget

import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnpricedMissingUsageTest {
    @Test
    fun unpricedMissingUsageStaysPendingUntilReconciledAndKeepsReservation() = runBlocking {
        val store = InMemoryBudgetStore()
        val gate = BudgetGate(store, { BudgetGateConfig(limits = BudgetLimits(dailyLimitMicros = 10_000_000L, taskLimitMicros = 5_000_000L)) })
        lateinit var id: String
        val out = gate.withAttempt(
            baseUrl = "https://custom.example.com/v1/", host = "custom.example.com", providerType = "OPENAI_COMPAT",
            model = "unknown-model", messages = listOf(AgentMessage(AgentRole.USER, "测试")), tools = emptyList(),
            defaultMaxTokens = 512,
            block = { p -> id = p.attemptId; AttemptResult("partial", usageJson = null) },
        )
        assertEquals("partial", out)
        val pending = store.getEntry(id)!!
        assertEquals(SettlementStates.PENDING_REVIEW, pending.settlementState)
        assertEquals(PricingStatuses.UNPRICED, pending.pricingStatus)
        assertEquals("待核对", LedgerQuery.statusLabel(pending))
        assertEquals(ReservationStatuses.ACTIVE, store.getReservation(id)!!.status)
        assertEquals(pending.reservedCostMicros, store.sumOccupiedByPool(pending.poolKey))

        assertTrue(gate.reconcileAttempt(id, """{"prompt_tokens":200,"completion_tokens":50}"""))
        val settled = store.getEntry(id)!!
        assertEquals(SettlementStates.SETTLED, settled.settlementState)
        assertEquals(200L, settled.promptTokens)
        assertEquals(50L, settled.completionTokens)
        assertEquals("未定价", LedgerQuery.statusLabel(settled))
    }
}
