package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveBGreenGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun steerInboxCloseAndDrainIsAtomicAndRejectsLaterOffers(): Unit = runBlocking {
        val inbox = SteerInbox()
        assertTrue(inbox.offer("第一条"))
        assertTrue(inbox.offer("第二条"))
        val drained = inbox.closeAndDrain()
        assertEquals(listOf("第一条", "第二条"), drained)
        assertFalse("关闭后 offer 必须返回 false", inbox.offer("迟到"))
        assertTrue(inbox.closeAndDrain().isEmpty())
        assertEquals(emptyList<String>(), inbox.drain())
        Unit
    }

    @Test
    fun scheduledExecutionRefusesBranchMismatchWithoutStartingAnyRunOrModelCall(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-guard-branch"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "守卫会话", "mB", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "起点", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("mA", cid, "m0", MessageRoles.USER, "分支 A", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("mB", cid, "m0", MessageRoles.USER, "分支 B", createdAt = 3L, status = "COMPLETED"),
                ),
            )
            val convA = db.conversationDao().get(cid)!!.copy(currentLeafId = "mA")
            val planA = planTurn(cid, convA, listOf(db.messageDao().get("m0")!!, db.messageDao().get("mA")!!), emptyList(), "任务", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
            val snap = c.sendSnapshotManager.createFromPlan(planA)
            // Simulate inconsistent stored state (task branch A vs snapshot expectedLeaf B)
            db.sendSnapshotDao().upsert(snap.copy(expectedLeaf = "mB", status = SendSnapshotStatuses.PREPARED))
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "任务", title = "分支守卫", attachmentRefsJson = "[]",
                branchLeafId = "mA", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val outcome = c.executeScheduledTask(db.scheduledTaskDao().get(task.id)!!)
            assertEquals("分支不一致时必须拒绝执行并返回 RESULT_UNKNOWN", TaskRunOutcome.RESULT_UNKNOWN, outcome.kind)
            assertTrue("原因应说明分支不一致：${outcome.reason}", outcome.reason.orEmpty().contains("分支"))
            val runsCount = withContext(Dispatchers.IO) {
                db.query("SELECT COUNT(*) FROM agent_runs WHERE conversationId = ?", arrayOf(cid)).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            }
            assertEquals("拒绝路径绝不能启动任何模型运行记录", 0L, runsCount)
        } finally {
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            db.close()
        }
        Unit
    }
}
