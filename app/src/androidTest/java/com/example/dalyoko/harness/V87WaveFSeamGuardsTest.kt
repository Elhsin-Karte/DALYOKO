package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.*
import java.io.File
import java.util.UUID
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
        val realDir = File(context.cacheDir, "n55-real-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val fA = File(realDir, "A.pdf").apply { writeBytes("REAL_BYTES_A_101".toByteArray(Charsets.UTF_8)) }
        val fB = File(realDir, "B.pdf").apply { writeBytes("REAL_BYTES_B_202".toByteArray(Charsets.UTF_8)) }
        val fC = File(realDir, "C.pdf").apply { writeBytes("REAL_BYTES_C_303".toByteArray(Charsets.UTF_8)) }
        val expectedBytes = mapOf("A.pdf" to fA.readBytes(), "C.pdf" to fC.readBytes())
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
            // N65 fix: real localPath non-null and real files on disk (previously null made selectedFiles empty and test vacuous).
            val attA = AttachmentEntity("attA", cid, "m0", "fa", "A.pdf", "application/pdf", fA.length(), fA.absolutePath, createdAt = 1L)
            val attB = AttachmentEntity("attB", cid, "m0", "fb", "B.pdf", "application/pdf", fB.length(), fB.absolutePath, createdAt = 1L)
            val attC = AttachmentEntity("attC", cid, "m0", "fc", "C.pdf", "application/pdf", fC.length(), fC.absolutePath, createdAt = 1L)
            db.attachmentDao().insertAll(listOf(attA, attB, attC))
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
            assertEquals("N65 非空精确断言：快照投影附件必须恰为 A.pdf 与 C.pdf（空集必失败，消除 vacuous pass）", setOf("A.pdf", "C.pdf"), snapPlan.selectedFiles.map { it.fileName }.toSet())
            assertEquals(2, snapPlan.selectedFiles.size)
            assertEquals("N65 非空精确断言：执行计划附件必须恰为 A.pdf 与 C.pdf", setOf("A.pdf", "C.pdf"), execPlan.selectedFiles.map { it.fileName }.toSet())
            assertEquals(2, execPlan.selectedFiles.size)
            assertEquals(setOf("attA", "attC"), execPlan.selectedAttachmentIds)
            for (f in execPlan.selectedFiles) {
                val exp = expectedBytes[f.fileName] ?: error("意外的附件文件：${f.fileName}")
                assertArrayEquals("附件字节内容必须与选中文件一致：${f.fileName}", exp, File(f.localPath!!).readBytes())
            }
            assertEquals("持久任务执行计划预算池键必须固定为 task:scheduled:<id>", "task:scheduled:${task.id}", execPlan.budgetPoolKey)
            assertEquals("固定分支标记开启供 admitForExecution 使用", true, execPlan.fixedBranchAnchor)
            assertEquals("preserveBrowserLeaf 开启保护用户浏览位置", true, execPlan.preserveBrowserLeaf)
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            db.close()
            realDir.deleteRecursively()
        }
        Unit
    }
}
