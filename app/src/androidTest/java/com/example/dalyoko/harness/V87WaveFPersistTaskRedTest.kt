package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveFPersistTaskRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    @Test
    fun n46NewBlankChatScheduledTaskCreatesConversationAndExecutes(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n46-brandnew"
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        val prevPerm = s.permissionMode.first()
        try {
            c.recovered.await()
            s.setPermissionMode(AgentPermissionMode.CHAT)
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }
            assertNull("前置条件：全新聊天还没有 ConversationEntity 行", db.conversationDao().get(cid))

            val vm = ChatViewModel(c, cid, fresh = true)
            try {
                withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }
                vm.draft.value = "请帮我总结三条学习建议"
                vm.staged.value = emptyList()
                vm.enqueueCurrentDraftToPersistentSchedule()

                var task: ScheduledTaskEntity? = null
                withTimeout(8_000) {
                    while (task == null) {
                        task = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                        if (task == null) delay(30)
                    }
                }
                assertNotNull("方案 A：新聊天直接加入持久任务必须同步建立会话行（不能执行时才报会话已不存在）", db.conversationDao().get(cid))
                assertNull("不应有创建错误提示：${vm.localError.value}", vm.localError.value)

                val tRow = db.scheduledTaskDao().get(task!!.id)!!
                val outcome = c.executeScheduledTask(tRow)
                assertEquals("持久任务首次执行应真实完成离线 demo 回合：$outcome", TaskRunOutcome.COMPLETED, outcome.kind)
                assertTrue(
                    "任务结果应写入该会话消息树",
                    db.messageDao().getByConversation(cid).any { it.role == MessageRoles.ASSISTANT },
                )
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            runCatching { s.setDemoMode(prevDemo) }
            runCatching { s.setPermissionMode(prevPerm) }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n47ReboundBranchATaskExecutesWhileUserBrowsingBranchB(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n47-branch-ab"
        val s = c.settingsStore
        val prevDemo = s.demoModeEnabled.first()
        try {
            c.recovered.await()
            s.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(30) }

            db.conversationDao().insert(ConversationEntity(cid, "双分支执行会话", "mB", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "共同起点", createdAt = 1_000L, status = "COMPLETED"),
                    MessageEntity("mA", cid, "m0", MessageRoles.USER, "分支A独有ALPHA_ONLY内容", createdAt = 2_000L, status = "COMPLETED"),
                    MessageEntity("mB", cid, "m0", MessageRoles.USER, "分支B独有BETA_ONLY内容", createdAt = 3_000L, status = "COMPLETED"),
                ),
            )
            val convA = db.conversationDao().get(cid)!!.copy(currentLeafId = "mA")
            val planA = planTurn(
                cid, convA, listOf(db.messageDao().get("m0")!!, db.messageDao().get("mA")!!), emptyList(),
                "任务问题", emptyList(), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val snap = c.sendSnapshotManager.createFromPlan(planA)
            assertEquals("mA", snap.expectedLeaf)
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "任务问题", title = "分支任务", attachmentRefsJson = "[]",
                branchLeafId = "mA", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = AgentPermissionMode.CHAT.storageKey,
                snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity("task:scheduled:${task.id}", 5_000_000L, 10, 1L, 1L))

            // Boss sequence: rebind succeeds while browsing B -> then actually execute task
            assertTrue("重绑应成功", c.rebindScheduledTaskSnapshot(task.id))
            val snapAfter = db.sendSnapshotDao().get(snap.id)!!
            assertEquals("mA", snapAfter.expectedLeaf)
            val taskAfter = db.scheduledTaskDao().get(task.id)!!
            assertEquals("mA", taskAfter.branchLeafId)

            val outcome = c.executeScheduledTask(taskAfter)
            assertTrue(
                "重绑成功后绑定 A 的任务在用户浏览 B 时绝不能仍被 conv.currentLeafId 分支锚点检查拒绝：$outcome",
                !(outcome.kind == TaskRunOutcome.RESULT_UNKNOWN && outcome.reason.orEmpty().contains("分支锚点已变化")),
            )
            assertEquals("持久任务应真实执行完成离线 demo 回合：$outcome", TaskRunOutcome.COMPLETED, outcome.kind)
            assertEquals("用户当前浏览位置必须保持为 B（不被后台任务切走）", "mB", db.conversationDao().get(cid)!!.currentLeafId)
            assertNotNull(outcome.resultNodeId)
            val allMsgs = db.messageDao().getByConversation(cid)
            val pathIds = reconstructPath(allMsgs, outcome.resultNodeId).map { it.id }.toSet()
            assertTrue("结果必须接入 A 分支消息链：$pathIds", "mA" in pathIds)
            assertFalse("结果链绝不能混入 B 分支独有节点 mB", "mB" in pathIds)
            Unit
        } finally {
            runCatching { s.setDemoMode(prevDemo) }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n48ScheduledTaskAdmittedSnapshotNotRecoveredIntoNormalChatQueue(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n48-owner"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "持久任务恢复会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "基准", createdAt = 1L))
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = cid, draftText = "持久任务被中断的草稿", draftAttachments = emptyList(),
                model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = "m0",
            )
            val now = System.currentTimeMillis()
            db.sendSnapshotDao().upsert(snap.copy(status = SendSnapshotStatuses.ADMITTED, updatedAt = now))
            db.queuedSendDao().deleteBySnapshot(snap.id)
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "持久任务被中断的草稿", title = "中断任务", attachmentRefsJson = "[]",
                branchLeafId = "m0", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = AgentPermissionMode.CHAT.storageKey,
                snapshotId = snap.id, initialState = ScheduleStates.RUNNING,
            )

            // Process restart recovery: both scheduler and queue drainer run
            c.persistentTaskScheduler.recoverOnStartup()
            val drainer = ChatQueueDrainer(c, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO))
            drainer.recoverOrphanAdmittedSnapshots()

            assertNull(
                "属于持久化任务的 ADMITTED 快照绝不能被恢复成普通聊天队列项（避免两个页面操作同一任务）",
                db.queuedSendDao().getBySnapshot(snap.id),
            )
            assertEquals("持久任务应由自己的恢复流程接管为 RESULT_REVIEW", ScheduleStates.RESULT_REVIEW, db.scheduledTaskDao().get(task.id)!!.state)
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n54RebindingTask100TimesDoesNotCreateGarbageBudgetPools(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-n54-pools"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "预算池数量会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "基础消息", createdAt = 1L, status = "COMPLETED"))
            val convRow = db.conversationDao().get(cid)!!
            val plan = planTurn(
                cid, convRow, listOf(db.messageDao().get("m0")!!), emptyList(), "任务",
                emptyList(), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val snap = c.sendSnapshotManager.createFromPlan(plan)
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "任务", title = "预算池任务", attachmentRefsJson = "[]",
                branchLeafId = "m0", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity("task:scheduled:${task.id}", 1_000_000L, 5, 1L, 1L))
            val before = db.budgetDao().getAllPools().size
            val taskPoolKey = "task:scheduled:${task.id}"
            val taskPoolBefore = db.budgetDao().getPool(taskPoolKey)

            withTimeout(120_000) {
                repeat(100) { assertTrue(c.rebindScheduledTaskSnapshot(task.id)) }
            }

            val after = db.budgetDao().getAllPools().size
            assertEquals("同一任务重绑 100 次预算池总数绝不能增长（旧代码每次泄漏 1 个临时 task:user 池）", before, after)
            val taskPoolAfter = db.budgetDao().getPool(taskPoolKey)!!
            assertEquals(taskPoolBefore!!.limitMicros, taskPoolAfter.limitMicros)
            assertEquals(c.settingsStore.budgetConfigSnapshot().limits.taskMaxRequests, taskPoolAfter.maxRequests)
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
