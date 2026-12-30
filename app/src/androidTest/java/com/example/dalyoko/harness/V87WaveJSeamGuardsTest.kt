package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import com.example.dalyoko.ui.chat.afterScheduledDraftCopyHookForTest
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveJSeamGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    @Test
    fun t19PermissionModeFrozenOnceAndEnvChangeDuringCopyPausesSnapshotConsistently(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wj-t19"
        val settings = c.settingsStore
        val prevPerm = settings.permissionMode.first()
        val f = File(context.cacheDir, "t19-${UUID.randomUUID().toString().take(6)}.txt").apply { writeText("T19 attachment bytes") }
        try {
            c.recovered.await()
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            db.conversationDao().insert(ConversationEntity(cid, "权限冻结测试", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "起点", createdAt = 1L))
            val att = AttachmentEntity("att-t19", cid, "m0", "ft19", f.name, "text/plain", f.length(), f.absolutePath, createdAt = 1L)
            db.attachmentDao().insert(att)
            val vm = ChatViewModel(c, cid, fresh = false)
            try {
                withTimeout(5_000) { while (vm.permissionMode.value != AgentPermissionMode.CHAT) delay(20) }
                afterScheduledDraftCopyHookForTest = {
                    // User switches permission mode to ASK during attachment copy
                    settings.setPermissionMode(AgentPermissionMode.ASK)
                }
                vm.draft.value = "权限切换中创建的持久任务"
                vm.staged.value = listOf(att)
                vm.enqueueCurrentDraftToPersistentSchedule()
                var task: ScheduledTaskEntity? = null
                withTimeout(8_000) {
                    while (task == null) {
                        task = db.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                        if (task == null) delay(30)
                    }
                }
                val tRow = task!!
                val snapRow = db.sendSnapshotDao().get(tRow.snapshotId!!)!!
                assertEquals("ScheduledTaskEntity 与快照权限模式必须一致（不允许一份 CHAT 一份 AUTO_EDIT）", tRow.permissionMode, snapRow.permissionMode)
                assertEquals("权限以创建点击时的 CHAT 为准冻结，不被复制后切换的 ASK 偷换", AgentPermissionMode.CHAT.storageKey, tRow.permissionMode)
                assertEquals("检测到创建期间环境变化，快照必须暂停", SendSnapshotStatuses.PAUSED, snapRow.status)
                assertNotNull(snapRow.pauseReason)
                assertEquals("任务仍保持待确认，绝不自动执行", ScheduleStates.PENDING_CONFIRM, tRow.state)
                Unit
            } finally {
                afterScheduledDraftCopyHookForTest = null
                runCatching { vm.viewModelScope.cancel() }
            }
        } finally {
            afterScheduledDraftCopyHookForTest = null
            runCatching { settings.setPermissionMode(prevPerm) }
            runCatching { c.appScope.cancel() }
            db.close()
            f.delete()
        }
        Unit
    }

    @Test
    fun t20SwitchingActiveProviderWhileTaskWaitingPausesBeforeAnyModelRun(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wj-t20"
        val otherId = "other-test-provider-${UUID.randomUUID().toString().take(6)}"
        val settings = c.settingsStore
        val prevProvider = settings.activeProviderId.first()
        val prevModel = settings.defaultModel.first()
        val prevDemo = settings.demoModeEnabled.first()
        try {
            c.recovered.await()
            settings.setDemoMode(true)
            db.conversationDao().insert(ConversationEntity(cid, "切换服务商测试", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            val snap = c.sendSnapshotManager.createFromPlan(
                planTurn(cid, db.conversationDao().get(cid), listOf(db.messageDao().get("m0")!!), emptyList(), "切换服务商前确认的任务", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID),
            )
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = snap.draftText, title = "T20任务", attachmentRefsJson = "[]",
                branchLeafId = "m0", providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-chat",
                permissionMode = AgentPermissionMode.CHAT.storageKey, snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val otherProfile = ProviderProfile(id = otherId, type = ProviderType.OPENAI_COMPAT, label = "其他兼容服务商", baseUrl = "https://example.invalid/v1/", defaultModel = "model-x")
            settings.upsertProviderProfile(otherProfile)
            settings.selectActiveProvider(otherId, "model-x")
            withTimeout(5_000) { while (c.activeProfile.value.id != otherId) delay(30) }

            val outcome = c.executeScheduledTask(db.scheduledTaskDao().get(task.id)!!)
            assertEquals("T20: 等待期间切换激活服务商后必须暂停待重新确认而非直接跨服务商执行", TaskRunOutcome.RESULT_UNKNOWN, outcome.kind)
            assertTrue("原因应说明服务商已切换：${outcome.reason}", outcome.reason.orEmpty().contains("服务商"))
            val runs = db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM agent_runs WHERE conversationId = ?", arrayOf(cid)).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            assertEquals("切换服务商守卫触发时不得启动任何模型运行", 0L, runs)
            val afterTask = db.scheduledTaskDao().get(task.id)!!
            assertEquals(ScheduleStates.PENDING_CONFIRM, afterTask.state)
            Unit
        } finally {
            runCatching { settings.selectActiveProvider(prevProvider, prevModel) }
            runCatching { settings.deleteProviderProfile(otherId) }
            runCatching { settings.setDemoMode(prevDemo) }
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun ctx03EmptyCheckpointAttachmentSelectionProducesNoExtraAttachments(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val cid = "c-wj-ctx03"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "CTX03空选择", "m4", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "根", createdAt = 1L),
                    MessageEntity("m2", cid, "m0", MessageRoles.USER, "二", createdAt = 2L),
                    MessageEntity("m3", cid, "m2", MessageRoles.USER, "三", createdAt = 3L),
                    MessageEntity("m4", cid, "m3", MessageRoles.USER, "四", createdAt = 4L),
                ),
            )
            val f = File(context.cacheDir, "ctx03-${UUID.randomUUID().toString().take(6)}.txt").apply { writeText("A") }
            db.attachmentDao().insert(AttachmentEntity("att0", cid, "m0", "f0", "a.txt", "text/plain", 1L, f.absolutePath, createdAt = 1L))
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ck-empty", conversationId = cid, sourceLeafId = "m4", rootMessageId = "m0",
                    summaryItemsJson = "[]", selectedToolGroupsJson = "[]",
                    selectedAttachmentIdsJson = "[]", recentTurns = 1,
                    v4InputTokens = 10, v6InputTokens = 5, createdAt = 10L,
                ),
            )
            val conv = db.conversationDao().get(cid)!!
            val base = planTurn(cid, conv, db.messageDao().getByConversation(cid), db.attachmentDao().getByConversation(cid), "任务", emptyList(), "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID).copy(historyLimit = 2)
            val enriched = base.withCheckpointAttachmentSelection(db)
            assertTrue("CTX-03: 检查点显式空附件选择不应补入额外历史附件", enriched.selectedFiles.isEmpty())
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
