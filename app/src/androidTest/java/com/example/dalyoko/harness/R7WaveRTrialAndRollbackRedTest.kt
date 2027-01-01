package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.harness.FileCommitState
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.harness.trial.BranchExecResult
import com.example.dalyoko.harness.trial.TrialManager
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveRTrialAndRollbackRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun t76_trialResultSnapshotMustEnforceCumulativeByteLimit(): Unit = runBlocking {
        val db = newDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(context.cacheDir, "r9-t76-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "ws").apply { mkdirs() })
        val workRoot = File(root, "work")
        val resRoot = File(root, "results")
        try {
            ws.restoreBytes("base.txt", "base".toByteArray(Charsets.UTF_8))
            val convId = "c-t76"
            val msgId = "m-t76"
            db.conversationDao().insert(ConversationEntity(convId, "t76", msgId, "m", 1L, 1L))
            db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同资料", createdAt = 1L))
            val chunk = ByteArray(1024 * 1024) { 0x55.toByte() }
            val executor: suspend (com.example.dalyoko.data.local.TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult = { _, _, trialWs ->
                for (i in 0 until 40) trialWs.restoreBytes("new_$i.bin", chunk)
                BranchExecResult(outcome = com.example.dalyoko.data.local.TrialStatuses.COMPLETED, summary = "wrote 40 MiB")
            }
            val manager = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws }, runBranchExecutor = executor,
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
            )
            val (group, branches) = manager.createTrialGroup(convId, msgId, "T76", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val runOutcome = runCatching { manager.executeBranch(group.id, bA.id) }
            val snapDir = File(File(resRoot, "branch-files"), bA.id)
            val totalBytes = if (snapDir.isDirectory) snapDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
            val oom = runOutcome.exceptionOrNull() as? OutOfMemoryError
            assertTrue("试做 40 MiB 新增结果不得 OOM 且持久副本字节不得超过 32 MiB 上限（totalBytes=$totalBytes, oom=$oom）", oom == null && totalBytes in 1L..(32L * 1024 * 1024))
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t78_postCheckpointNewAttachmentsShouldCarryToLaterTurnsUntilRebuilt(): Unit = runBlocking {
        val db = newDb()
        val root = File(context.cacheDir, "r9-t78-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val cid = "c-t78"
        try {
            val now = 100L
            db.conversationDao().insert(ConversationEntity(cid, "t78", "m0", "deepseek-flash", now, now))
            val m0 = MessageEntity("m0", cid, null, MessageRoles.USER, "初始提问", createdAt = 10L)
            val a0 = MessageEntity("a0", cid, m0.id, MessageRoles.ASSISTANT, "初始回答", createdAt = 11L)
            val mD = MessageEntity("mD", cid, a0.id, MessageRoles.USER, "看附件D", createdAt = 20L)
            val aD = MessageEntity("aD", cid, mD.id, MessageRoles.ASSISTANT, "收到D", createdAt = 21L)
            val mE = MessageEntity("mE", cid, aD.id, MessageRoles.USER, "再加E", createdAt = 30L)
            val aE = MessageEntity("aE", cid, mE.id, MessageRoles.ASSISTANT, "收到E", createdAt = 31L)
            db.messageDao().insertAll(listOf(m0, a0, mD, aD, mE, aE))

            val atts = listOf("attA" to m0.id, "attB" to m0.id, "attC" to m0.id, "attD" to mD.id, "attE" to mE.id).map { (id, mid) ->
                val f = File(root, "$id.txt").apply { writeText("content-$id") }
                AttachmentEntity(
                    id = id, conversationId = cid, messageId = mid, fileId = "fid-$id", fileName = "$id.txt",
                    mimeType = "text/plain", sizeBytes = f.length(), localPath = f.absolutePath, isImage = false, createdAt = now,
                )
            }
            db.attachmentDao().insertAll(atts)
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity("ck1", cid, "a0", "m0", "[]", "[]", "[\"attA\",\"attC\"]", 1, 1, 1, 15L),
            )
            db.conversationDao().updateLeaf(cid, aD.id, 40L)
            val conv1 = db.conversationDao().get(cid)!!
            val p1 = planTurn(cid, conv1, db.messageDao().getByConversation(cid), db.attachmentDao().getByConversation(cid), "继续分析刚才的 D", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = "deepseek")
                .withCheckpointAttachmentSelection(db)
            val ids1 = p1.selectedFiles.map { it.id }.toSet()
            assertEquals("T78 第二轮应包含检查点 A、C 及上一轮新增 D，不含 B，实际=$ids1", setOf("attA", "attC", "attD"), ids1)

            db.conversationDao().updateLeaf(cid, aE.id, 50L)
            val conv2 = db.conversationDao().get(cid)!!
            val p2 = planTurn(cid, conv2, db.messageDao().getByConversation(cid), db.attachmentDao().getByConversation(cid), "综合看", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = "deepseek")
                .withCheckpointAttachmentSelection(db)
            assertEquals("T78 第三轮应包含 A、C、D、E，实际=${p2.selectedFiles.map { it.id }}", setOf("attA", "attC", "attD", "attE"), p2.selectedFiles.map { it.id }.toSet())

            val mRoot2 = MessageEntity("mRoot2", cid, aE.id, MessageRoles.USER, "新检查点摘要", createdAt = 60L)
            db.messageDao().insert(mRoot2)
            db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity("ck2", cid, "aE", "mRoot2", "[]", "[]", "[\"attC\",\"attE\"]", 1, 1, 1, 61L),
            )
            db.conversationDao().updateLeaf(cid, mRoot2.id, 62L)
            val conv3 = db.conversationDao().get(cid)!!
            val p3 = planTurn(cid, conv3, db.messageDao().getByConversation(cid), db.attachmentDao().getByConversation(cid), "重建后提问", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = "deepseek")
                .withCheckpointAttachmentSelection(db)
            assertEquals("T78 重建检查点只选 C、E 后应精确为 C、E，实际=${p3.selectedFiles.map { it.id }}", setOf("attC", "attE"), p3.selectedFiles.map { it.id }.toSet())
        } finally {
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t79_rollbackMustNotRunPerPathRowSelectScans(): Unit = runBlocking {
        val perPathSelects = AtomicInteger(0)
        val cb = object : RoomDatabase.QueryCallback {
            override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                val s = sqlQuery.trim()
                if (s.startsWith("SELECT") && s.contains("FROM file_operations") && s.contains("relativePath = ?")) {
                    perPathSelects.incrementAndGet()
                }
            }
        }
        val exec = java.util.concurrent.Executor { it.run() }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(cb, exec)
            .build()
        val rootDir = File(context.cacheDir, "t79-${UUID.randomUUID().toString().take(8)}")
        val ws = WorkspaceFiles(File(rootDir, "workspace").apply { mkdirs() })
        val runId = "run-t79"
        val filesCount = 200
        try {
            db.conversationDao().insert(ConversationEntity("c-$runId", "T79", null, "m", 1L, 1L))
            db.agentRunDao().insert(AgentRunEntity(runId, "c-$runId", "m-$runId", RunStatuses.COMPLETED, modelId = "m", startedAt = 1L))
            val allOps = ArrayList<FileOperationEntity>()
            for (fIdx in 0 until filesCount) {
                val path = "f_$fIdx.txt"
                val snapId = "snap-t79-$fIdx"
                val initBytes = "INIT_$fIdx".toByteArray(Charsets.UTF_8)
                db.fileSnapshotDao().insertIgnore(
                    FileSnapshotEntity(
                        id = snapId, runId = runId, relativePath = path, existedBefore = true,
                        content = initBytes, createdAt = 1_000L, originalSha256 = sha(initBytes), originalSizeBytes = initBytes.size.toLong(),
                    ),
                )
                var prev = "INIT_$fIdx"
                for (step in 1..10) {
                    val next = "V${step}_$fIdx"
                    File(ws.root, path).writeText(next, Charsets.UTF_8)
                    val ts = 10_000L + step
                    allOps.add(
                        FileOperationEntity(
                            id = UUID.randomUUID().toString(), runId = runId, conversationId = "c-$runId",
                            workspaceKey = ws.root.canonicalPath, relativePath = path, toolName = "files_write",
                            existedBefore = true, preHash = sha(prev.toByteArray()), expectedPostHash = sha(next.toByteArray()),
                            actualPostHash = sha(next.toByteArray()), commitState = FileCommitState.COMMITTED,
                            createdAt = ts, updatedAt = ts, snapshotId = snapId,
                        ),
                    )
                    prev = next
                }
            }
            db.withTransaction { for (op in allOps) db.fileOperationDao().insertIgnore(op) }

            val mgr = FileRollbackManager(db) { ws }
            perPathSelects.set(0)
            val t0 = System.nanoTime()
            val res = mgr.rollback(runId)
            val rollbackMs = (System.nanoTime() - t0) / 1_000_000.0
            println("T79_METRICS files=$filesCount perPathRowSelectQueries=${perPathSelects.get()} fullFetch=${mgr.fullRunOpsFetchCountForTest} rollbackMs=$rollbackMs restored=${res.restored}")

            assertEquals("T79: $filesCount 个文件必须全部正确恢复", filesCount, res.restored)
            assertEquals(0, res.failed)
            assertEquals(0, res.conflicts)
            assertEquals("T79: 全量操作拉取仍应为 1 次", 1, mgr.fullRunOpsFetchCountForTest)
            assertEquals("T79: 不得再对 runId+relativePath 逐文件执行 SELECT * 扫描（Room v11 下改用内存分组）", 0, perPathSelects.get())
            assertEquals("INIT_0", File(ws.root, "f_0.txt").readText(Charsets.UTF_8))
        } finally {
            runCatching { db.close() }
            runCatching { rootDir.deleteRecursively() }
        }
    }
}
