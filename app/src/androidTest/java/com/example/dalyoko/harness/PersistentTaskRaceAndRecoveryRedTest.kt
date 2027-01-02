package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.ScheduleStates
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PersistentTaskRaceAndRecoveryRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seedConv(db: AppDatabase, cid: String) {
        db.conversationDao().insert(ConversationEntity(cid, "定时恢复测试", "u1", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("u1", cid, null, MessageRoles.USER, "定时任务输入", createdAt = 1L))
    }

    private suspend fun insertCompletedRunWithAnswer(
        db: AppDatabase, runId: String, cid: String, ansId: String, answerText: String,
        snapId: String?, startedAt: Long,
    ) {
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "u1", RunStatuses.COMPLETED, null, "deepseek-flash", startedAt, startedAt + 100L, true))
        if (snapId != null) {
            val env = JSONObject().put("sendSnapshotId", snapId).put("permissionMode", "auto_edit").toString()
            db.agentRunDao().addStep(RunStepEntity("st-" + runId + "-" + UUID.randomUUID().toString().take(4), runId, "RUN_ENV", "运行环境快照", env, startedAt))
        }
        db.messageDao().insert(MessageEntity(ansId, cid, "u1", MessageRoles.ASSISTANT, answerText, runId = runId, status = "COMPLETED", createdAt = startedAt + 100L))
    }

    @Test
    fun recoverLinksCompletedCurrentSnapshotRunWhenLastRunIdNull(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cid = "c-rec-1"
            seedConv(db, cid)
            val scheduler = PersistentTaskScheduler(
                db = db, scope = scope,
                executor = { throw IllegalStateException("recoverOnStartup must never auto-execute") },
            )
            val snapId = "snap-rec-unique-1"
            val task = scheduler.enqueue(
                conversationId = cid, draftText = "定时汇总", title = "定时汇总",
                snapshotId = snapId, initialState = ScheduleStates.RUNNING,
            )
            // Older completed run from an earlier attempt sharing snapshotId (must NOT be attached).
            insertCompletedRunWithAnswer(db, "run-old-attempt", cid, "ans-old-attempt", "上一轮旧答案", snapId, task.updatedAt - 60_000L)
            // Current attempt's completed run after crash before scheduler wrote COMPLETED to scheduled_tasks.
            val curStarted = task.updatedAt + 50L
            insertCompletedRunWithAnswer(db, "run-current-attempt", cid, "ans-current-attempt", "本轮最终完整答案", snapId, curStarted)

            scheduler.recoverOnStartup()
            val after = db.scheduledTaskDao().get(task.id)!!
            assertEquals("崩溃重启恢复应识别本轮已完成运行并关联结果而不是转 RESULT_REVIEW 诱导重复扣费重跑，实际 state=" + after.state + " reason=" + after.reason, ScheduleStates.COMPLETED, after.state)
            assertEquals("必须关联本轮新 run 而不是上一轮旧 run", "run-current-attempt", after.lastRunId)
            assertEquals("ans-current-attempt", after.lastResultNodeId)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun stopTaskBetweenConfirmCheckAndJobRegistrationPreventsExecutor(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runs = AtomicInteger(0)
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        try {
            val cid = "c-race-1"
            seedConv(db, cid)
            val scheduler = PersistentTaskScheduler(
                db = db, scope = scope,
                executor = {
                    runs.incrementAndGet()
                    TaskRunOutcome(TaskRunOutcome.COMPLETED, runId = "r-fake", resultNodeId = null, reason = "ok")
                },
            )
            val task = scheduler.enqueue(
                conversationId = cid, draftText = "竞态任务", title = "竞态任务",
                initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val field = PersistentTaskScheduler::class.java.getDeclaredField("activeJobs").apply { isAccessible = true }
            val monitorObj = field.get(scheduler)!!
            val holder = Thread {
                synchronized(monitorObj) {
                    holderEntered.countDown()
                    try {
                        releaseHolder.await(6, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                    }
                }
            }.apply { isDaemon = true }
            holder.start()
            assertTrue("前置：测试线程已持有 activeJobs 监视器", holderEntered.await(2, TimeUnit.SECONDS))

            val confirmDeferred = scope.async(Dispatchers.Default) { scheduler.confirmAndRun(task.id) }
            var sawBlockedConfirm = false
            for (i in 0 until 100) {
                val found = Thread.getAllStackTraces().keys.any { th ->
                    th.state == Thread.State.BLOCKED && th.stackTrace.any { el ->
                        el.className == "com.example.dalyoko.harness.PersistentTaskScheduler" && el.methodName == "confirmAndRun"
                    }
                }
                if (found) {
                    sawBlockedConfirm = true
                    break
                }
                delay(20)
            }
            assertTrue("前置：confirmAndRun 线程已阻塞在 activeJobs 监视器入口", sawBlockedConfirm)

            withTimeout(3_000) { scheduler.stopTask(task.id) }
            assertEquals("前置：stopTask 后任务状态已为 INTERRUPTED", ScheduleStates.INTERRUPTED, db.scheduledTaskDao().get(task.id)!!.state)
            releaseHolder.countDown()
            confirmDeferred.await()
            withTimeoutOrNull(3_000) { while (scheduler.isActive(task.id)) delay(30) }
            delay(200)

            assertEquals("用户已停止（状态已落 INTERRUPTED）后，confirmAndRun 启动窗口里创建的任务绝不能再执行扣费 executor，runs=" + runs.get(), 0, runs.get())
            assertEquals("最终状态必须保持用户停止的 INTERRUPTED 而非被覆盖为 COMPLETED", ScheduleStates.INTERRUPTED, db.scheduledTaskDao().get(task.id)!!.state)
        } finally {
            releaseHolder.countDown()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun ambiguousMultipleCurrentRunsStillStayResultReviewPositiveControl() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cid = "c-rec-amb"
            seedConv(db, cid)
            val scheduler = PersistentTaskScheduler(
                db = db, scope = scope,
                executor = { throw IllegalStateException("must not run") },
            )
            val snapId = "snap-amb-1"
            val task = scheduler.enqueue(
                conversationId = cid, draftText = "t", title = "t",
                snapshotId = snapId, initialState = ScheduleStates.RUNNING,
            )
            insertCompletedRunWithAnswer(db, "run-amb-1", cid, "ans-amb-1", "答案一", snapId, task.updatedAt + 10L)
            insertCompletedRunWithAnswer(db, "run-amb-2", cid, "ans-amb-2", "答案二", snapId, task.updatedAt + 20L)
            scheduler.recoverOnStartup()
            val after = db.scheduledTaskDao().get(task.id)!!
            assertEquals("两个候选当前运行都存在时无法无歧义判定，必须保持 RESULT_REVIEW 不猜答案", ScheduleStates.RESULT_REVIEW, after.state)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun explicitRetryOfInterruptedTaskStillRunsPositiveControl() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runs = AtomicInteger(0)
        try {
            val cid = "c-retry-1"
            seedConv(db, cid)
            val scheduler = PersistentTaskScheduler(
                db = db, scope = scope,
                executor = {
                    runs.incrementAndGet()
                    TaskRunOutcome(TaskRunOutcome.COMPLETED, runId = null, resultNodeId = null, reason = "ok")
                },
            )
            val task = scheduler.enqueue(
                conversationId = cid, draftText = "中断后重试", title = "中断后重试",
                initialState = ScheduleStates.INTERRUPTED,
            )
            val started = scheduler.confirmAndRun(task.id)
            assertTrue(started)
            withTimeout(3_000) { while (runs.get() < 1 || scheduler.isActive(task.id)) delay(30) }
            assertEquals(1, runs.get())
            assertEquals(ScheduleStates.COMPLETED, db.scheduledTaskDao().get(task.id)!!.state)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun recoverLastRunIdCompletedStillLinksPositiveControl() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cid = "c-rec-last"
            seedConv(db, cid)
            val scheduler = PersistentTaskScheduler(
                db = db, scope = scope,
                executor = { throw IllegalStateException("must not run") },
            )
            val task = scheduler.enqueue(
                conversationId = cid, draftText = "t", title = "t",
                initialState = ScheduleStates.RUNNING,
            )
            insertCompletedRunWithAnswer(db, "run-known", cid, "ans-known", "已知关联答案", null, task.updatedAt + 5L)
            db.scheduledTaskDao().updateState(task.id, ScheduleStates.RUNNING, "r", "run-known", null, System.currentTimeMillis())
            scheduler.recoverOnStartup()
            val after = db.scheduledTaskDao().get(task.id)!!
            assertEquals(ScheduleStates.COMPLETED, after.state)
            assertEquals("ans-known", after.lastResultNodeId)
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
