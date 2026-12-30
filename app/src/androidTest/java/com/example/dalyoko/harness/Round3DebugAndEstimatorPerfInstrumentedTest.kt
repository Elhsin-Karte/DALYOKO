package com.example.dalyoko.harness

import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.BudgetStore
import com.example.dalyoko.data.budget.InputEstimator
import com.example.dalyoko.data.budget.PriceCalculator
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.RoomBudgetStore
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.encodeToolCalls
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Round3DebugAndEstimatorPerfInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun reportPerf(json: String) {
        val b = Bundle()
        b.putString("perf", json)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
    }

    private fun row(id: String, cid: String, parent: String?, role: String, content: String, toolCallsJson: String? = null, toolCallId: String? = null) =
        MessageEntity(id = id, conversationId = cid, parentId = parent, role = role, content = content, toolCallsJson = toolCallsJson, toolCallId = toolCallId, createdAt = 1L, status = "COMPLETED")

    private fun assertStrictlyPaired(messages: List<AgentMessage>) {
        val pending = ArrayList<String>()
        for (m in messages) {
            if (m.role == AgentRole.TOOL) {
                val id = m.toolCallId
                assertTrue("出现孤儿 TOOL 结果 toolCallId=$id，序列=${messages.map { it.role to it.toolCallId }}", id != null && pending.remove(id))
            } else {
                assertTrue("非 TOOL 消息前存在未配对工具调用 $pending", pending.isEmpty())
                if (m.role == AgentRole.ASSISTANT && m.toolCalls.isNotEmpty()) {
                    pending.addAll(m.toolCalls.map { it.id })
                }
            }
        }
        assertTrue("序列末尾存在未配对工具调用 $pending", pending.isEmpty())
    }

    @Test
    fun planTurnAfterProcessKillMidToolBatchAllowsNewTurnAndPairsRequest(): Unit = runBlocking {
        val cid = "crash-pair-conv"
        val u1 = row("u1", cid, null, MessageRoles.USER, "查两个文件")
        val calls = listOf(ToolCall("c1", "files_read", "{\"path\":\"a.txt\"}"), ToolCall("c2", "files_read", "{\"path\":\"b.txt\"}"))
        val a1 = row("a1", cid, "u1", MessageRoles.ASSISTANT, "好的", toolCallsJson = encodeToolCalls(calls))
        val t1 = row("t1", cid, "a1", MessageRoles.TOOL, "文件A内容", toolCallId = "c1")
        val rows = listOf(u1, a1, t1)
        val conv = ConversationEntity(cid, "崩溃会话", "t1", "deepseek-flash", 1L, 1L)

        val planRes = runCatching {
            planTurn(cid, conv, rows, emptyList(), "继续处理剩下的事", emptyList(), "deepseek-flash", "auto", true)
        }
        assertTrue("进程被杀留下半截工具批次后，用户新提问不应被永久拦截（实际错误：${planRes.exceptionOrNull()?.message}）", planRes.isSuccess)
        val plan = planRes.getOrThrow()
        val reqMessages = plan.toRequestMessages { _, _ -> error("unexpected upload") }

        assertStrictlyPaired(reqMessages)
        val c2ToolResults = reqMessages.filter { it.role == AgentRole.TOOL && it.toolCallId == "c2" }
        assertEquals(1, c2ToolResults.size)
        assertTrue(c2ToolResults.single().content.startsWith("ERROR:"))
        val c1Results = reqMessages.filter { it.role == AgentRole.TOOL && it.toolCallId == "c1" }
        assertEquals(1, c1Results.size)
        assertEquals("文件A内容", c1Results.single().content)
        assertEquals("继续处理剩下的事", reqMessages.last().content)
        assertEquals(AgentRole.USER, reqMessages.last().role)
        // New user parent in DB plan must reference a REAL existing message id (never synthetic row id)
        val realIds = rows.map { it.id }.toSet()
        assertTrue(plan.user.parentId in realIds)
    }

    @Test
    fun toRequestMessagesDropsOrphanToolResultsInsteadOfEmittingUnpairedToolRole(): Unit = runBlocking {
        val cid = "orphan-tool-conv"
        val u1 = row("u1", cid, null, MessageRoles.USER, "问题")
        val orphanTool = row("orphan-t", cid, "u1", MessageRoles.TOOL, "孤儿工具输出", toolCallId = "ghost-id")
        val conv = ConversationEntity(cid, "孤儿工具", "orphan-t", "deepseek-flash", 1L, 1L)
        val planRes = runCatching { planTurn(cid, conv, listOf(u1, orphanTool), emptyList(), "继续", emptyList(), "deepseek-flash", "auto", false) }
        assertTrue("遇到孤儿工具结果不应把会话卡死", planRes.isSuccess)
        val req = planRes.getOrThrow().toRequestMessages { _, _ -> error("unexpected upload") }
        assertStrictlyPaired(req)
        assertTrue(req.none { it.role == AgentRole.TOOL && it.toolCallId == "ghost-id" })
    }

    @Test
    fun taskCoordinatorContinuesFromHalfPersistedToolBatchEndToEnd(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "e2e-crash-tool-${UUID.randomUUID().toString().take(8)}"
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var captured: List<AgentMessage> = emptyList()
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            val u1 = row("u1-$cid", cid, null, MessageRoles.USER, "读 a 和 b")
            val calls = listOf(ToolCall("call_a", "files_read", "{\"path\":\"a\"}"), ToolCall("call_b", "files_read", "{\"path\":\"b\"}"))
            val a1 = row("a1-$cid", cid, u1.id, MessageRoles.ASSISTANT, "", toolCallsJson = encodeToolCalls(calls))
            val t1 = row("t1-$cid", cid, a1.id, MessageRoles.TOOL, "A文件正文", toolCallId = "call_a")
            db.conversationDao().insert(ConversationEntity(cid, "崩溃半截工具会话", t1.id, "deepseek-flash", 1L, 1L))
            db.messageDao().insertAll(listOf(u1, a1, t1))

            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    captured = request.messages
                    return ModelResponse("已基于已有结果继续处理")
                }
            }
            val coordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> provider },
                loadKey = { "synthetic-offline-key" },
                tools = { emptyList() },
            )
            val conv = db.conversationDao().get(cid)
            val plan = runCatching { planTurn(cid, conv, listOf(u1, a1, t1), emptyList(), "请继续", emptyList(), "deepseek-flash", "auto", true) }
                .getOrNull()
            assertNotNull("planTurn 不应因半截工具批次抛错而拒绝发送", plan)
            assertTrue(coordinator.start(plan!!))
            withTimeout(10_000) { while (coordinator.busy(cid)) delay(30) }
            assertEquals("COMPLETED", coordinator.tasks.value[cid]?.outcome)
            assertStrictlyPaired(captured)
            assertEquals("A文件正文", captured.first { it.role == AgentRole.TOOL && it.toolCallId == "call_a" }.content)
            assertEquals("请继续", captured.last { it.role == AgentRole.USER }.content)
        } finally {
            scope.cancel()
            container.settingsStore.setDemoMode(prevDemo)
            db.close()
        }
    }

    private val testPriceSnapshot: String = PriceCalculator.snapshotJson(
        PriceRule(
            ruleId = "test-flash-snapshot", providerMatch = "deepseek", modelPattern = "deepseek-*", currency = "CNY",
            cacheHitMicrosPerMillion = 200_000L, cacheMissMicrosPerMillion = 2_000_000L,
            cacheWriteMicrosPerMillion = 0L, outputMicrosPerMillion = 8_000_000L,
        ),
    )

    private fun ledgerRow(
        attemptId: String, poolKey: String, dayKey: String, state: String, settled: Long?, reserved: Long, snapshot: String? = testPriceSnapshot,
    ) = UsageLedgerEntryEntity(
        attemptId = attemptId, logicalRequestId = "lr-$attemptId", parentAttemptId = null,
        poolKey = poolKey, runId = null, conversationId = null, workspaceKey = "default",
        kind = "MAIN", providerProfileId = "deepseek", providerLabel = "DeepSeek",
        baseUrl = "https://api.deepseek.com", endpointHost = "api.deepseek.com", model = "deepseek-flash",
        currency = "CNY", pricingStatus = "PRICED", settlementState = state,
        promptTokens = null, cacheHitTokens = null, cacheMissTokens = null, cacheWriteTokens = null,
        completionTokens = null, reasoningTokens = null, originalAmountMicros = null,
        settledCostMicros = settled, reservedCostMicros = reserved, maxTokensReserved = 1024,
        dayKey = dayKey, priceSnapshotJson = snapshot, estimateBreakdownJson = null,
        createdAt = System.currentTimeMillis() - 60_000, updatedAt = System.currentTimeMillis() - 60_000,
        settledAt = if (state == SettlementStates.SETTLED) System.currentTimeMillis() else null,
    )

    @Test
    fun appContainerStartupRecoveryMovesStaleReservedToReconcilablePendingReview(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val store = RoomBudgetStore(db)
        store.insertEntryIgnore(ledgerRow("dead-req-1", "conv:dead", today, SettlementStates.RESERVED, null, 300_000L))
        store.insertEntryIgnore(ledgerRow("today-other", "conv:other", today, SettlementStates.SETTLED, 120_000L, 0L))
        store.insertEntryIgnore(ledgerRow("old-day-dead", "conv:dead", "2020-01-01", SettlementStates.RESERVED, null, 400_000L))

        val container = AppContainer(context, db)
        try {
            container.recovered.await()
            val e1 = store.getEntry("dead-req-1")
            assertEquals("崩溃遗留的死 RESERVED 预留应在启动恢复时转为 PENDING_REVIEW，使其可在界面手动核对", SettlementStates.PENDING_REVIEW, e1?.settlementState)
            assertEquals("旧日期的死预留同样应转为待核对", SettlementStates.PENDING_REVIEW, store.getEntry("old-day-dead")?.settlementState)
            // While PENDING_REVIEW, budget hold remains (never silently treated as free before reconcile).
            assertEquals(300_000L + 120_000L, store.sumOccupiedByDay(today))

            val ok = container.budgetGate.reconcileAttempt("dead-req-1", "{\"prompt_tokens\":0,\"completion_tokens\":0}")
            assertTrue("转 PENDING_REVIEW 后用户应能执行 reconcileAttempt", ok)
            assertEquals(SettlementStates.SETTLED, store.getEntry("dead-req-1")?.settlementState)
            // Reconciling an already settled entry must be idempotent (no double mutation).
            assertTrue(!container.budgetGate.reconcileAttempt("dead-req-1", "{\"prompt_tokens\":0,\"completion_tokens\":0}"))
        } finally {
            db.close()
        }
    }

    @Test
    fun recoverStaleReservationsSkipsLiveInFlightPermitsAndDoesNotClobberSettlement(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val store = RoomBudgetStore(db)
        store.insertEntryIgnore(ledgerRow("stale-row", "conv:mix", today, SettlementStates.RESERVED, null, 200_000L))
        val gate = BudgetGate(store = store, configProvider = { com.example.dalyoko.data.budget.BudgetGateConfig() })
        val enteredLive = CompletableDeferred<String>()
        val releaseLive = CompletableDeferred<Unit>()
        val liveJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).let { s ->
            s.launch {
                try {
                    gate.withAttempt(
                        baseUrl = "https://api.deepseek.com", host = "api.deepseek.com", providerType = "DEEPSEEK",
                        model = "deepseek-flash",
                        messages = listOf(AgentMessage(AgentRole.USER, "在飞请求测试")), tools = emptyList(),
                        defaultMaxTokens = 256,
                    ) { permit ->
                        enteredLive.complete(permit.attemptId)
                        releaseLive.await()
                        com.example.dalyoko.data.budget.AttemptResult("ok", usageJson = "{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120}")
                    }
                } finally {
                    s.cancel()
                }
            }
        }
        try {
            val liveAttemptId = withTimeout(5_000) { enteredLive.await() }
            assertEquals(SettlementStates.RESERVED, store.getEntry(liveAttemptId)?.settlementState)

            val recoveredCount = gate.recoverStaleReservations()
            assertEquals("只应恢复非在飞的死预留，不碰正在执行的请求", 1, recoveredCount)
            assertEquals(SettlementStates.PENDING_REVIEW, store.getEntry("stale-row")?.settlementState)
            assertEquals("正在执行的请求必须保持 RESERVED 以便完成后正常 settle", SettlementStates.RESERVED, store.getEntry(liveAttemptId)?.settlementState)

            releaseLive.complete(Unit)
            withTimeout(5_000) { liveJob.join() }
            assertEquals("在飞请求完成后必须能正常结算为 SETTLED，不能被误判成 PENDING_REVIEW 而永久拒绝结算", SettlementStates.SETTLED, store.getEntry(liveAttemptId)?.settlementState)
        } finally {
            releaseLive.complete(Unit)
            db.close()
        }
    }

    private fun legacyTextTokens(text: String): Long {
        if (text.isEmpty()) return 0L
        var cjk = 0L
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0x2E80..0x9FFF || cp in 0x3000..0x303F || cp in 0xFF00..0xFFEF) cjk++
            i += Character.charCount(cp)
        }
        val totalBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        val nonCjkBytes = (totalBytes - cjk * 3L).coerceAtLeast(0L)
        return cjk * 2L + nonCjkBytes / 2L
    }

    @Test
    fun inputEstimatorExactParityAndLargeImageBenchmark() {
        val rng = Random(20261227L)
        val alphabet = listOf("a", "Z", "0", " ", "\n", "中", "文", "化", "学", "。", "，", "（", "）", "€", "💡", "🧪", "𝄞")
        repeat(5_000) {
            val sb = StringBuilder()
            val len = rng.nextInt(60)
            repeat(len) {
                when (rng.nextInt(20)) {
                    0 -> sb.append(rng.nextInt(0x20).toChar()) // control / boundary ASCII
                    1 -> sb.append((0x3000 + rng.nextInt(0x40)).toChar()) // CJK punct
                    2 -> sb.append(Character.toChars(0x2E80 + rng.nextInt(0x700)))
                    3 -> sb.append(Character.toChars(0x1F600 + rng.nextInt(80)))
                    4 -> sb.append((0xD800 + rng.nextInt(0x400)).toChar()) // lone high surrogate
                    5 -> sb.append((0xDC00 + rng.nextInt(0x400)).toChar()) // lone low surrogate
                    else -> sb.append(alphabet[rng.nextInt(alphabet.size)])
                }
            }
            val s = sb.toString()
            val tools = listOf(ToolSpec("t", "desc-$s", "{\"type\":\"object\"}", ToolRisk.READ_ONLY))
            val got = InputEstimator.estimate(listOf(AgentMessage(AgentRole.USER, s)), tools, 512)
            val toolTok = 16L + legacyTextTokens("t") + legacyTextTokens("desc-$s") + legacyTextTokens("{\"type\":\"object\"}")
            assertEquals("bodyTokens 必须与旧字节公式完全一致（样例长度 ${s.length}）", 8L + legacyTextTokens(s), got.bodyTokens)
            assertEquals("toolSpecTokens 必须完全一致", toolTok, got.toolSpecTokens)
            assertEquals(got.bodyTokens + got.toolSpecTokens + got.attachmentTokens + 128L, got.upperInputTokens)
        }

        // Image block attachmentTokens parity (including non-image blocks & missing base64 fallback)
        val bigB64 = "A".repeat(200_000)
        val imageBlock = kotlinx.serialization.json.buildJsonObject {
            put("type", kotlinx.serialization.json.JsonPrimitive("image_url"))
            put("image_url", kotlinx.serialization.json.buildJsonObject { put("url", kotlinx.serialization.json.JsonPrimitive("data:image/png;base64,$bigB64")) })
        }
        val imgMsgs = listOf(AgentMessage(AgentRole.USER, "看图", contentBlocks = kotlinx.serialization.json.buildJsonArray { add(imageBlock) }))
        val gotImg = InputEstimator.estimate(imgMsgs, emptyList(), 1024)
        val rawSer = imageBlock.toString()
        val expectedPayload = rawSer.substringAfter("base64,", "").substringBefore('"').length
        assertEquals((expectedPayload / 20L).coerceAtLeast(256L), gotImg.attachmentTokens)

        // ART micro-benchmark on realistic multi-image + long-text context
        val bigHistory = (0 until 40).map { i ->
            if (i % 10 == 5) AgentMessage(AgentRole.USER, "请分析这张图与上文", contentBlocks = kotlinx.serialization.json.buildJsonArray { add(imageBlock) })
            else AgentMessage(AgentRole.USER, ("第${i}段：" + "有机化学反应机理与分子轨道计算要点。".repeat(300)))
        }
        repeat(3) { InputEstimator.estimate(bigHistory, emptyList(), 4096) }
        val n = 30
        val t0 = android.os.SystemClock.elapsedRealtimeNanos()
        repeat(n) { InputEstimator.estimate(bigHistory, emptyList(), 4096) }
        val avgMs = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0 / n
        reportPerf("""{"metric":"inputEstimatorLargeContextMs","avgMs":$avgMs}""")
    }
}
