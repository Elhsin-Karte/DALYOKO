package com.example.dalyoko.harness.trial

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.trial.TrialGroupDetail
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrialConcurrencyInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seedSource(db: AppDatabase, convId: String, msgId: String) {
        db.conversationDao().insert(ConversationEntity(convId, "并发试做来源", msgId, "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同基准", createdAt = 1L))
    }

    @Test
    fun sameBranchConcurrentExecuteBranchRunsSerializedWithoutStatusClobber(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tag = UUID.randomUUID().toString()
        val baseDir = File(context.cacheDir, "trial-serial-base-$tag")
        val ws = WorkspaceFiles(baseDir)
        ws.restoreBytes("base.txt", "原始内容".toByteArray())
        val workRoot = File(context.cacheDir, "trial-serial-work-$tag")
        val resRoot = File(context.cacheDir, "trial-serial-res-$tag")
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = { _, _, trialWs ->
                val n = calls.incrementAndGet()
                val cur = active.incrementAndGet()
                while (true) {
                    val prevMax = maxActive.get()
                    if (cur <= prevMax || maxActive.compareAndSet(prevMax, cur)) break
                }
                try {
                    if (n == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    } else {
                        delay(120)
                    }
                    trialWs.restoreBytes("base.txt", "第${n}次修改内容".toByteArray())
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "run-serial-$n", summary = "第${n}次摘要")
                } finally {
                    active.decrementAndGet()
                }
            },
            trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { resRoot },
        )
        var j1: kotlinx.coroutines.Deferred<com.example.dalyoko.data.local.TrialBranchEntity>? = null
        var j2: kotlinx.coroutines.Deferred<com.example.dalyoko.data.local.TrialBranchEntity>? = null
        try {
            val convId = "conv-serial-$tag"
            seedSource(db, convId, "m-base-$tag")
            val baseNodeId = db.conversationDao().get(convId)!!.currentLeafId!!
            val (group, branches) = manager.createTrialGroup(convId, baseNodeId, "同分支并发测试", 5_000_000L, "改A", "改B")
            val bA = branches.first { it.side == "A" }

            j1 = async(Dispatchers.IO) { manager.executeBranch(group.id, bA.id) }
            withTimeout(5_000) { firstStarted.await() }
            j2 = async(Dispatchers.IO) { manager.executeBranch(group.id, bA.id) }
            delay(400)

            assertEquals("同一 branchId 第二次触发不得与第一次并发进入执行器", 1, active.get())

            releaseFirst.complete(Unit)
            val r1 = withTimeout(15_000) { j1.await() }
            val r2 = withTimeout(15_000) { j2.await() }
            assertEquals(1, maxActive.get())
            assertEquals(TrialStatuses.COMPLETED, r1.status)
            assertEquals(TrialStatuses.COMPLETED, r2.status)
            val attempts = db.trialAttemptDao().getByBranch(bA.id)
            assertEquals(2, attempts.size)
            assertTrue(attempts.all { it.status == TrialStatuses.COMPLETED })
            val finalBranch = db.trialBranchDao().get(bA.id)!!
            assertEquals(TrialStatuses.COMPLETED, finalBranch.status)
            assertEquals("最后一次完成的结果应保留，不被并发尝试交叉覆盖", "第2次摘要", finalBranch.resultSummary)
        } finally {
            releaseFirst.complete(Unit)
            j1?.cancel()
            j2?.cancel()
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }

    @Test
    fun trialStudioStopButtonCancelsParallelBranchesAndMarksStopped() {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tag = UUID.randomUUID().toString()
        val baseDir = File(context.cacheDir, "trial-ui-base-$tag")
        val ws = WorkspaceFiles(baseDir)
        ws.restoreBytes("note.txt", "UI停止测试基准".toByteArray())
        val workRoot = File(context.cacheDir, "trial-ui-work-$tag")
        val resRoot = File(context.cacheDir, "trial-ui-res-$tag")
        val enteredCount = AtomicInteger(0)
        val cancelledCount = AtomicInteger(0)
        val container = AppContainer(context, db)
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = { _, _, _ ->
                enteredCount.incrementAndGet()
                try {
                    awaitCancellation()
                } catch (c: CancellationException) {
                    cancelledCount.incrementAndGet()
                    throw c
                }
                @Suppress("UNREACHABLE_CODE")
                BranchExecResult(TrialStatuses.COMPLETED)
            },
            trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { resRoot },
        )
        try {
            val convId = "conv-ui-stop-$tag"
            val baseNodeId = "m-ui-stop-$tag"
            runBlocking { seedSource(db, convId, baseNodeId) }
            val (group, branches) = runBlocking {
                manager.createTrialGroup(convId, baseNodeId, "UI停止试做组", 5_000_000L, "方案A", "方案B")
            }
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }

            val busyState = mutableStateOf(false)
            composeRule.setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        TrialGroupDetail(
                            container = container,
                            groupId = group.id,
                            modifier = Modifier.fillMaxSize(),
                            busy = busyState.value,
                            setBusy = { busyState.value = it },
                            onOpenConversation = {},
                            manager = manager,
                        )
                    }
                }
            }

            composeRule.onNodeWithText("并行运行 A 与 B").assertIsDisplayed().performClick()
            composeRule.waitUntil(8_000) { enteredCount.get() == 2 }

            composeRule.onNodeWithText("停止当前试做").assertIsDisplayed().performClick()

            composeRule.waitUntil(15_000) {
                busyState.value == false && cancelledCount.get() == 2 &&
                    runBlocking {
                        db.trialBranchDao().get(bA.id)?.status == TrialStatuses.STOPPED &&
                            db.trialBranchDao().get(bB.id)?.status == TrialStatuses.STOPPED
                    }
            }
            assertEquals(2, cancelledCount.get())
            assertEquals(TrialStatuses.STOPPED, runBlocking { db.trialBranchDao().get(bA.id)!!.status })
            assertEquals(TrialStatuses.STOPPED, runBlocking { db.trialBranchDao().get(bB.id)!!.status })
            val leftovers = workRoot.listFiles()?.flatMap { groupDir -> groupDir.listFiles()?.toList() ?: emptyList() }
                ?.filter { it.isDirectory && it.listFiles()?.isNotEmpty() == true } ?: emptyList()
            assertTrue("停止后不得残留非空沙盒目录：${leftovers.map { it.name }}", leftovers.isEmpty())
        } finally {
            scope.cancel()
            runBlocking {
                kotlinx.coroutines.delay(300)
            }
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
            baseDir.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }
}
