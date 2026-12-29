package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.budget.AttemptContextElement
import com.example.dalyoko.data.budget.AttemptMeta
import com.example.dalyoko.data.budget.AttemptResult
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.BudgetGate
import com.example.dalyoko.data.budget.BudgetGateConfig
import com.example.dalyoko.data.budget.BudgetLimits
import com.example.dalyoko.data.budget.PriceCatalog
import com.example.dalyoko.data.budget.PriceRule
import com.example.dalyoko.data.budget.RoomBudgetStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.trial.BranchExecResult
import com.example.dalyoko.harness.trial.TrialManager
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V861PendingBudgetAndBinaryInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    @Test
    fun concurrentReserve80WithPool100GrantsAtMostOneAcrossGateInstances(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val store = RoomBudgetStore(db)
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity("pool-c", 100L, 20, 1L, 1L))
            val rule = PriceRule(
                ruleId = "r-concur", providerMatch = "concurprov", modelPattern = "concur-m",
                cacheMissMicrosPerMillion = 0L, cacheHitMicrosPerMillion = 0L, outputMicrosPerMillion = 2_000_000L,
            )
            val limits = BudgetLimits(dailyLimitMicros = 100_000L, taskLimitMicros = 100L, taskMaxRequests = 20, strictMode = false)
            val gateA = BudgetGate(store, { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule))) })
            val gateB = BudgetGate(store, { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule))) })
            val gateC = BudgetGate(store, { BudgetGateConfig(limits = limits, catalog = PriceCatalog(customRules = listOf(rule))) })

            val entered = AtomicInteger(0)
            val holdFirst = CompletableDeferred<Unit>()
            val ctx = AttemptContextElement(AttemptMeta(poolKey = "pool-c", providerProfileId = "concurprov", poolLimitMicros = 100L, poolMaxRequests = 20))

            suspend fun attemptOne(g: BudgetGate): String = withContext(ctx) {
                g.withAttempt(
                    baseUrl = "https://concurprov.example/v1", host = "concurprov.example",
                    providerType = "OPENAI_COMPAT", model = "concur-m",
                    messages = listOf(AgentMessage(AgentRole.USER, "hi")), tools = emptyList(),
                    defaultMaxTokens = 40, minOutputTokens = 30,
                ) { _ ->
                    val n = entered.incrementAndGet()
                    holdFirst.await()
                    AttemptResult("done-$n", usageJson = """{"prompt_tokens":0,"completion_tokens":0}""")
                }
            }

            val a1 = async(Dispatchers.Default) { runCatching { attemptOne(gateA) }.exceptionOrNull() }
            val a2 = async(Dispatchers.Default) { runCatching { attemptOne(gateB) }.exceptionOrNull() }
            val a3 = async(Dispatchers.Default) { runCatching { attemptOne(gateC) }.exceptionOrNull() }
            delay(800)
            holdFirst.complete(Unit)
            withTimeout(10_000) {
                val errs = listOf(a1.await(), a2.await(), a3.await())
                assertTrue("至少两个并发预留应被预算拒绝（实际异常 ${errs.filterNotNull()}）", errs.count { it is BudgetExceededException } >= 2)
            }
            assertEquals("同池余额 100 并发各预留 80（跨 3 个 BudgetGate 实例共享同一 Room 库）：最多放行一次", 1, entered.get())
            assertEquals("账本只应有成功放行的请求记录", 1, store.getEntriesByPool("pool-c").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun threeMiBBinaryAdoptUndoExactAndEightMiBNotSilentlyDamaged(): Unit = runBlocking {
        val orig3M = ByteArray(3 * 1024 * 1024).also { Random(701L).nextBytes(it) }
        val new3M = ByteArray(3 * 1024 * 1024).also { Random(702L).nextBytes(it) }
        val orig8M = ByteArray(8 * 1024 * 1024).also { Random(703L).nextBytes(it) }
        val sha8Before = sha(orig8M)

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = WorkspaceFiles(File(context.cacheDir, "bin3m-real-ws-${UUID.randomUUID()}"))
        val workRoot = File(context.cacheDir, "bin3m-work-${UUID.randomUUID()}")
        val resRoot = File(context.cacheDir, "bin3m-res-${UUID.randomUUID()}")
        try {
            db.conversationDao().insert(ConversationEntity("bin3m-conv", "二进制源", "m-bin3m", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m-bin3m", "bin3m-conv", null, MessageRoles.USER, "二进制资料", createdAt = 1L))
            ws.restoreBytes("blob3m.bin", orig3M)
            ws.restoreBytes("blob8m.bin", orig8M)
            val m = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, trialWs ->
                    trialWs.restoreBytes("blob3m.bin", new3M)
                    trialWs.restoreBytes("blob8m.bin", ByteArray(8 * 1024 * 1024).also { Random(704L).nextBytes(it) })
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
                },
                trialWorkRootProvider = { workRoot },
                trialResultRootProvider = { resRoot },
            )
            val (group, branches) = m.createTrialGroup("bin3m-conv", "m-bin3m", "二进制", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            m.executeBranch(group.id, bA.id)
            assertEquals("分支必须真实执行完成而非准备失败：${bA.status} / ${db.trialBranchDao().get(bA.id)?.error}", TrialStatuses.COMPLETED, db.trialBranchDao().get(bA.id)?.status)

            assertEquals("基线中的 8 MiB 文件在试做后字节绝不可被改动", sha8Before, sha(ws.readBytesIfExists("blob8m.bin", 16L * 1024 * 1024)!!))

            val branch3 = m.resolveBranchFileContent(bA.id, "blob3m.bin")
            assertTrue("前置校验：3 MiB 分支二进制变更必须真实存在且逐字节为新字节", branch3 != null && branch3.contentEquals(new3M))

            val part = m.adopt(bA.id, null, "blob3m.bin", segmentIndices = listOf(0), confirmConflict = true)
            assertFalse(part.success)
            assertTrue(orig3M.contentEquals(ws.readBytesIfExists("blob3m.bin", 4L * 1024 * 1024)!!))

            val whole = m.adopt(bA.id, null, "blob3m.bin", segmentIndices = null)
            assertTrue("3 MiB 二进制整文件采用应成功：${whole.message}", whole.success)
            assertTrue(new3M.contentEquals(ws.readBytesIfExists("blob3m.bin", 4L * 1024 * 1024)!!))
            val undo = m.undoAdoption(whole.adoptionId!!)
            assertTrue("3 MiB 二进制撤销应成功：${undo.message}", undo.success)
            assertTrue("撤销后 3 MiB 原始字节必须逐字节一致", orig3M.contentEquals(ws.readBytesIfExists("blob3m.bin", 4L * 1024 * 1024)!!))

            val ad8 = m.adopt(bA.id, null, "blob8m.bin", segmentIndices = null, confirmConflict = true)
            assertFalse("超过 4 MiB 快照上限的 8 MiB 文件不得被无保护采用", ad8.success)
            assertEquals(sha8Before, sha(ws.readBytesIfExists("blob8m.bin", 16L * 1024 * 1024)!!))
        } finally {
            scope.cancel()
            db.close()
            ws.root.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }

    @Test
    fun malformedUtf8FfFeByteSequencePartialRefusedAndOriginalNeverCorrupted(): Unit = runBlocking {
        val orig = "原始有效 UTF-8 文本\n第二行\n".toByteArray(Charsets.UTF_8)
        val badBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41, 0x00)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = WorkspaceFiles(File(context.cacheDir, "utf8bad-ws-${UUID.randomUUID()}"))
        val workRoot = File(context.cacheDir, "utf8bad-work-${UUID.randomUUID()}")
        val resRoot = File(context.cacheDir, "utf8bad-res-${UUID.randomUUID()}")
        try {
            db.conversationDao().insert(ConversationEntity("utf8bad-conv", "编码源", "m-u8", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m-u8", "utf8bad-conv", null, MessageRoles.USER, "资料", createdAt = 1L))
            ws.restoreBytes("t.txt", orig)
            val m = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, trialWs ->
                    trialWs.restoreBytes("t.txt", badBytes)
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
                },
                trialWorkRootProvider = { workRoot },
                trialResultRootProvider = { resRoot },
            )
            val (group, branches) = m.createTrialGroup("utf8bad-conv", "m-u8", "编码测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            m.executeBranch(group.id, bA.id)
            val branchContent = m.resolveBranchFileContent(bA.id, "t.txt")
            assertTrue("前置校验：分支必须真实包含 FF FE 41 00 变更", branchContent != null && branchContent.contentEquals(badBytes))

            val partial = m.adopt(bA.id, null, "t.txt", segmentIndices = listOf(0), confirmConflict = true)
            assertFalse("FF FE 41 00 非法 UTF-8/NUL 内容按段合入必须被拒绝", partial.success)
            assertTrue("按段合入被拒后原件逐字节保持不变", orig.contentEquals(ws.readBytesIfExists("t.txt")!!))

            val whole = m.adopt(bA.id, null, "t.txt", segmentIndices = null, confirmConflict = true)
            if (whole.success) {
                assertTrue("整文件采用若按二进制成功则必须逐字节等于分支字节", badBytes.contentEquals(ws.readBytesIfExists("t.txt")!!))
                val undo = m.undoAdoption(whole.adoptionId!!)
                assertTrue(undo.success)
                assertTrue("撤销后必须恢复原始字节", orig.contentEquals(ws.readBytesIfExists("t.txt")!!))
            } else {
                assertTrue("整文件采用若拒绝则原件必须保持不变", orig.contentEquals(ws.readBytesIfExists("t.txt")!!))
            }
        } finally {
            scope.cancel()
            db.close()
            ws.root.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }
}
