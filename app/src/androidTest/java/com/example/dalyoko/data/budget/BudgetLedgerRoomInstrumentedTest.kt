package com.example.dalyoko.data.budget

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.FileListTool
import com.example.dalyoko.harness.FileReadTool
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.TaskState
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.planTurn
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BudgetLedgerRoomInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val deepSeekUsage = """{"prompt_tokens":1000,"completion_tokens":500}"""

    private fun config(dailyMicros: Long = 20_000_000L, taskMicros: Long = 1_000_000L) = BudgetGateConfig(
        limits = BudgetLimits(
            dailyLimitMicros = dailyMicros,
            taskLimitMicros = taskMicros,
            taskMaxRequests = 40,
            strictMode = false,
            maxOutputTokens = 4_096,
        ),
        catalog = PriceCatalog(),
    )

    private suspend fun BudgetGate.attemptOnce(messages: List<com.example.dalyoko.harness.AgentMessage> = listOf(com.example.dalyoko.harness.AgentMessage(AgentRole.USER, "合成问题"))) =
        withAttempt(
            baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
            model = "deepseek-flash", messages = messages, tools = emptyList(), defaultMaxTokens = 1_000,
            block = { permit -> AttemptResult("ok:${permit.maxTokens}", deepSeekUsage) },
        )

    @Test
    fun deletingConversationAndRunKeepsLedgerAndDailyBudgetConsumption() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val store = RoomBudgetStore(db)
            val gate = BudgetGate(store, { config(dailyMicros = 10_000L, taskMicros = 50_000L) }, dayKeyProvider = { "2026-12-26" })
            db.conversationDao().insert(ConversationEntity("c-b1", "合成会话", null, "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m-b1", "c-b1", null, MessageRoles.USER, "正文绝不应进账本", createdAt = 2L))
            db.agentRunDao().insert(AgentRunEntity(id = "r-b1", conversationId = "c-b1", userMessageId = "m-b1", status = RunStatuses.COMPLETED, modelId = "deepseek-flash", startedAt = 3L))

            withContext(AttemptContextElement(AttemptMeta(poolKey = "run:r-b1", runId = "r-b1", conversationId = "c-b1"))) {
                gate.attemptOnce()
                gate.attemptOnce()
            }
            // Two settled calls: each 3500 micros -> 7000 micros, under 10000 daily cap.
            assertEquals(2, db.budgetDao().getByRun("r-b1").size)
            assertEquals(7_000L, store.sumOccupiedByDay("2026-12-26"))

            db.openHelper.writableDatabase.execSQL("DELETE FROM agent_runs WHERE id = 'r-b1'")
            db.conversationDao().delete("c-b1")
            assertNull(db.conversationDao().get("c-b1"))
            assertEquals(2, db.budgetDao().getAll().size)
            assertEquals(7_000L, store.sumOccupiedByDay("2026-12-26"))
            assertEquals(2, db.budgetDao().getReservationsByPool("run:r-b1").size)

            // Remaining daily budget is only 3000 micros, so a fresh conversation still cannot bypass the cap.
            withContext(AttemptContextElement(AttemptMeta(poolKey = "run:r-other", runId = "r-other", conversationId = "c-other"))) {
                try {
                    gate.withAttempt(
                        baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                        model = "deepseek-flash", messages = listOf(com.example.dalyoko.harness.AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                        defaultMaxTokens = 2_000, minOutputTokens = 1_500,
                        block = { permit -> AttemptResult("never", deepSeekUsage) },
                    )
                    throw AssertionError("expected daily budget block")
                } catch (e: BudgetExceededException) {
                    assertEquals("DAILY_LIMIT", e.reasonCode)
                }
            }

            val cols = mutableListOf<String>()
            db.openHelper.readableDatabase.query("PRAGMA table_info(usage_ledger_entries)").use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            assertFalse(cols.any { it.contains("content", ignoreCase = true) || it.contains("draft", ignoreCase = true) })
        } finally {
            db.close()
        }
    }

    @Test
    fun restartDatabasePreservesPendingReservationAndReconcileIsIdempotent() = runBlocking {
        val name = "budget-restart-${UUID.randomUUID()}.db"
        val day = "2026-12-26"
        var db1: AppDatabase? = AppDatabase.build(context, name)
        var attemptId = ""
        try {
            val gate1 = BudgetGate(RoomBudgetStore(db1!!), { config(dailyMicros = 50_000L, taskMicros = 50_000L) }, dayKeyProvider = { day })
            withContext(AttemptContextElement(AttemptMeta(poolKey = "run:r-p", runId = "r-p", conversationId = "c-p"))) {
                val out = gate1.withAttempt(
                    baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                    model = "deepseek-flash", messages = listOf(com.example.dalyoko.harness.AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                    defaultMaxTokens = 1_000,
                    block = { permit ->
                        attemptId = permit.attemptId
                        AttemptResult("partial-stream", usageJson = null)
                    },
                )
                assertEquals("partial-stream", out)
            }
            assertEquals(PricingStatuses.PRICED, db1.budgetDao().getEntry(attemptId)!!.pricingStatus)
            assertEquals(SettlementStates.PENDING_REVIEW, db1.budgetDao().getEntry(attemptId)!!.settlementState)
            db1.close()
            db1 = null

            val db2 = AppDatabase.build(context, name)
            try {
                val store2 = RoomBudgetStore(db2)
                val gate2 = BudgetGate(store2, { config(dailyMicros = 50_000L, taskMicros = 50_000L) }, dayKeyProvider = { day })
                val summaryBefore = gate2.getPoolSummary("run:r-p", 50_000L, 40)
                assertTrue(summaryBefore.pendingMicros > 0L)
                assertTrue(summaryBefore.remainingMicros < 50_000L)
                val reservedBefore = store2.sumOccupiedByDay(day)

                assertTrue(gate2.reconcileAttempt(attemptId, """{"prompt_tokens":200,"completion_tokens":100}"""))
                assertEquals(200L * 2 + 100L * 3, db2.budgetDao().getEntry(attemptId)!!.settledCostMicros)
                assertEquals(0L, gate2.getPoolSummary("run:r-p", 50_000L, 40).pendingMicros)
                val settledTotal = store2.sumOccupiedByDay(day)
                assertTrue(settledTotal < reservedBefore)
                assertFalse(gate2.reconcileAttempt(attemptId, deepSeekUsage))
                assertEquals(settledTotal, store2.sumOccupiedByDay(day))
            } finally {
                db2.close()
            }
        } finally {
            db1?.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun twoGateInstancesContendingOnRoomPoolAllowAtMostOneHttpAttempt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val gateA = BudgetGate(RoomBudgetStore(db), { config(dailyMicros = 50_000L, taskMicros = 3_000L) })
            val gateB = BudgetGate(RoomBudgetStore(db), { config(dailyMicros = 50_000L, taskMicros = 3_000L) })
            val httpCount = AtomicInteger(0)
            coroutineScope {
                val a = async {
                    withContext(AttemptContextElement(AttemptMeta(poolKey = "run:shared"))) {
                        runCatching {
                            gateA.withAttempt(
                                baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                                model = "deepseek-flash", messages = listOf(com.example.dalyoko.harness.AgentMessage(AgentRole.USER, "并发")), tools = emptyList(),
                                defaultMaxTokens = 800, minOutputTokens = 700,
                                block = {
                                    httpCount.incrementAndGet()
                                    delay(150)
                                    AttemptResult("A", deepSeekUsage)
                                },
                            )
                        }
                    }
                }
                val b = async {
                    withContext(AttemptContextElement(AttemptMeta(poolKey = "run:shared"))) {
                        runCatching {
                            gateB.withAttempt(
                                baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                                model = "deepseek-flash", messages = listOf(com.example.dalyoko.harness.AgentMessage(AgentRole.USER, "并发")), tools = emptyList(),
                                defaultMaxTokens = 800, minOutputTokens = 700,
                                block = {
                                    httpCount.incrementAndGet()
                                    delay(150)
                                    AttemptResult("B", deepSeekUsage)
                                },
                            )
                        }
                    }
                }
                val ra = a.await()
                val rb = b.await()
                assertEquals(1, listOf(ra, rb).count { it.isSuccess })
                val rejected = listOf(ra, rb).first { it.isFailure }.exceptionOrNull()
                assertTrue(rejected is BudgetExceededException)
            }
            assertEquals(1, httpCount.get())
            assertEquals(1, db.budgetDao().getByPool("run:shared").size)
            assertEquals(1, db.budgetDao().getReservationsByPool("run:shared").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun coordinatorRunRecordsMainSteerAndSubagentKindsIntoSharedRunPool() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            container.settingsStore.setSubagentEnabled(true)
            val gate = container.budgetGate
            val firstStarted = CompletableDeferred<Unit>()
            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    val meta = kotlinx.coroutines.currentCoroutineContext()[AttemptContextElement]?.meta
                    val toolNames = request.tools.map { it.name }.toSet()
                    val isChild = "task" !in toolNames
                    val response = when {
                        isChild -> ModelResponse("子任务结论", usageJson = """{"prompt_tokens":200,"completion_tokens":50}""")
                        meta?.kind == AttemptKinds.STEER -> ModelResponse(
                            "插话后调用子代理",
                            toolCalls = listOf(ToolCall("tc-1", "task", """{"description":"只读查看","prompt":"查看工作区"}""")),
                            usageJson = """{"prompt_tokens":120,"completion_tokens":30}""",
                        )
                        request.messages.any { it.role == AgentRole.TOOL && it.content.contains("子任务结论") } ->
                            ModelResponse("主循环整合完成", usageJson = """{"prompt_tokens":300,"completion_tokens":80}""")
                        else -> {
                            onDelta(ModelStreamDelta(content = "先输出草稿"))
                            firstStarted.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    return gate.withAttempt(
                        baseUrl = "https://api.deepseek.com/", host = "api.deepseek.com", providerType = "DEEPSEEK",
                        model = "deepseek-flash", messages = request.messages, tools = request.tools, defaultMaxTokens = 1_000,
                    ) { _ -> AttemptResult(response, response.usageJson) }
                }
            }
            val coordinator = TaskCoordinator(
                container, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileListTool(), FileReadTool()) },
            )
            val cid = UUID.randomUUID().toString()
            val plan = planTurn(
                cid, null, emptyList(), emptyList(), "初始问题", emptyList(), "deepseek-flash", "off", true,
                permissionMode = AgentPermissionMode.AUTO_EDIT,
            )
            assertTrue(coordinator.start(plan))
            withTimeout(10_000) { firstStarted.await() }
            assertTrue(coordinator.steer(cid, "插话预算补充"))
            val final = withTimeout(25_000) {
                while (true) {
                    val s = coordinator.tasks.first { st -> st[cid]?.running == false }[cid]
                    if (s != null && !coordinator.busy(cid)) return@withTimeout s
                    delay(50)
                }
                throw IllegalStateException("unreachable")
            }
            assertEquals("COMPLETED", final.outcome)
            val runId = final.runId
            val entries = db.budgetDao().getByRun(runId)
            val kinds = entries.map { it.kind }.toSet()
            assertTrue("expected ledger kinds MAIN/STEER/SUBAGENT in $kinds ($entries)", kinds.containsAll(setOf(AttemptKinds.MAIN, AttemptKinds.STEER, AttemptKinds.SUBAGENT)))
            assertTrue(entries.all { it.poolKey == "run:$runId" })
            assertTrue(entries.all { it.settlementState == SettlementStates.SETTLED })
            val sub = entries.filter { it.kind == AttemptKinds.SUBAGENT }
            assertTrue(sub.isNotEmpty() && sub.all { it.parentAttemptId != null && it.parentAttemptId != it.logicalRequestId })
            val summary = gate.getPoolSummary("run:$runId", 1_000_000L, 40)
            assertEquals(entries.size, summary.requestCount)
            assertEquals(entries.sumOf { it.settledCostMicros ?: 0L }, summary.settledMicros)
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
