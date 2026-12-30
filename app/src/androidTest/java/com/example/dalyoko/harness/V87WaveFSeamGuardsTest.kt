package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveFSeamGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun n55ScheduledExecutionPlanUsesExactSnapshotProjectionAndTaskBudgetPool(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n55-proj"
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "上下文投影会话", "m4", "deepseek-chat", 1L, 1L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m0", cid, null, MessageRoles.USER, "根问题", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("a1", cid, "m0", MessageRoles.ASSISTANT, "回答1", createdAt = 2L, status = "COMPLETED"),
                    MessageEntity("m2", cid, "a1", MessageRoles.USER, "第二轮问题", createdAt = 3L, status = "COMPLETED"),
                    MessageEntity("m3", cid, "m2", MessageRoles.USER, "第三轮问题", createdAt = 4L, status = "COMPLETED"),
                    MessageEntity("m4", cid, "m3", MessageRoles.USER, "第四轮问题", createdAt = 5L, status = "COMPLETED"),
                ),
            )
            val attA = AttachmentEntity("attA", cid, "m0", "fa", "A.pdf", "application/pdf", 10L, null, createdAt = 1L)
            val attB = AttachmentEntity("attB", cid, "m0", "fb", "B.pdf", "application/pdf", 10L, null, createdAt = 1L)
            val attC = AttachmentEntity("attC", cid, "m0", "fc", "C.pdf", "application/pdf", 10L, null, createdAt = 1L)
            db.attachmentDao().insertAll(listOf(attA, attB, attC))
            // Context checkpoint rooted at m0 selecting ONLY attA and attC (attB excluded)
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ckpt1", conversationId = cid, sourceLeafId = "m4", rootMessageId = "m0",
                    summaryItemsJson = "[]", selectedToolGroupsJson = "[]",
                    selectedAttachmentIdsJson = """["attA","attC"]""", recentTurns = 2,
                    v4InputTokens = 100, v6InputTokens = 50, createdAt = 10L,
                ),
            )
            val conv = db.conversationDao().get(cid)!!
            val plan0 = planTurn(
                cid, conv, db.messageDao().getByConversation(cid), listOf(attA, attB, attC),
                "任务指令", emptyList(), "deepseek-chat", "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            ).copy(historyLimit = 3, includeFiles = true)
            val snapBase = c.sendSnapshotManager.createFromPlan(plan0)
            // Force snapshot manifest/historyLimit fields as frozen configuration
            val snap = snapBase.copy(historyLimit = 3, includeFiles = true, status = SendSnapshotStatuses.PREPARED)
            db.sendSnapshotDao().upsert(snap)

            val task = c.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = snap.draftText, title = "投影任务", attachmentRefsJson = "[]",
                branchLeafId = conv.currentLeafId, providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = AgentPermissionMode.CHAT.storageKey,
                snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val snapStored = db.sendSnapshotDao().get(snap.id)!!
            val snapPlan = c.sendSnapshotManager.buildPlanForSnapshot(snapStored, branchLeafOverride = task.branchLeafId)
            val execPlan = c.buildScheduledExecutionTurnPlan(task, chosenDrafts = emptyList(), whitelist = null)

            assertEquals("historyLimit 必须与快照一致", snapPlan.historyLimit, execPlan.historyLimit)
            assertEquals("includeFiles 必须与快照一致", snapPlan.includeFiles, execPlan.includeFiles)
            assertEquals("selectedAttachmentIds 必须一致（attB 不得混入）", snapPlan.selectedAttachmentIds, execPlan.selectedAttachmentIds)
            assertEquals("selected 消息 ID 序列必须一致", snapPlan.selected.map { it.content }, execPlan.selected.map { it.content })
            assertEquals("最终 selectedFiles 集合必须与快照投影一致", snapPlan.selectedFiles.map { it.fileName }.toSet(), execPlan.selectedFiles.map { it.fileName }.toSet())
            assertEquals("检查点排除的 B.pdf 绝不能进入执行附件", false, execPlan.selectedFiles.any { it.fileName == "B.pdf" })
            assertEquals("持久任务执行计划预算池键必须固定为 task:scheduled:<id>", "task:scheduled:${task.id}", execPlan.budgetPoolKey)
            assertEquals("固定分支标记开启供 admitForExecution 使用", true, execPlan.fixedBranchAnchor)
            assertEquals("preserveBrowserLeaf 开启保护用户浏览位置", true, execPlan.preserveBrowserLeaf)
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
        }
        Unit
    }
}
