package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.RunStatuses
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87FileRollbackOrderRedTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private suspend fun insertRun(db: AppDatabase, runId: String) {
        db.conversationDao().insert(ConversationEntity("c-$runId", "回滚排序测试", null, "m", 1L, 1L))
        db.agentRunDao().insert(
            AgentRunEntity(id = runId, conversationId = "c-$runId", userMessageId = "m-$runId", status = RunStatuses.COMPLETED, modelId = "m", startedAt = 1L),
        )
    }

    @Test
    fun n70SameMillisecondUuidTieMustFollowCausalOrderABtoBC(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val rootDir = File(context.cacheDir, "n70-tie-${UUID.randomUUID().toString().take(8)}")
        val ws = WorkspaceFiles(File(rootDir, "workspace").apply { mkdirs() })
        val runId = "run-n70-tie"
        try {
            insertRun(db, runId)
            val a = "A".toByteArray()
            val b = "B".toByteArray()
            val c = "C".toByteArray()
            File(ws.root, "f.txt").writeBytes(c) // current disk state after A -> B -> C

            val snapId = "snap-n70-tie"
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity(
                    id = snapId, runId = runId, relativePath = "f.txt", existedBefore = true,
                    content = a, createdAt = 1000L, originalSha256 = sha(a), originalSizeBytes = a.size.toLong(),
                ),
            )
            // Insert in causal order op1(A->B) then op2(B->C), but same createdAt and IDs reverse in UUID lexicographic order:
            val op1Id = "zzzzzz-first-inserted-op"
            val op2Id = "aaaaaa-second-inserted-op"
            db.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = op1Id, runId = runId, conversationId = "c-$runId", workspaceKey = ws.root.canonicalPath,
                    relativePath = "f.txt", toolName = "files_write", existedBefore = true,
                    preHash = sha(a), expectedPostHash = sha(b), actualPostHash = sha(b),
                    commitState = FileCommitState.COMMITTED, createdAt = 1000L, updatedAt = 1000L, snapshotId = snapId,
                ),
            )
            db.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = op2Id, runId = runId, conversationId = "c-$runId", workspaceKey = ws.root.canonicalPath,
                    relativePath = "f.txt", toolName = "files_write", existedBefore = true,
                    preHash = sha(b), expectedPostHash = sha(c), actualPostHash = sha(c),
                    commitState = FileCommitState.COMMITTED, createdAt = 1000L, updatedAt = 1000L, snapshotId = snapId,
                ),
            )

            val res = FileRollbackManager(db) { ws }.rollback(runId)
            assertEquals("T28/N70: 用户未外改文件时同毫秒时间戳 + UUID 字典序不得造成误判冲突失败；errors=${res.errors} conflicts=${res.conflictPaths}", 0, res.failed)
            assertEquals("不得产生虚假冲突", 0, res.conflicts)
            assertEquals("文件应按真实因果链正确回滚到快照内容 A", "A", File(ws.root, "f.txt").readText())
            Unit
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun t29ClockMovedBackwardsBetweenOpsStillRollsBackInTrueOrder(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val rootDir = File(context.cacheDir, "n70-clock-${UUID.randomUUID().toString().take(8)}")
        val ws = WorkspaceFiles(File(rootDir, "workspace").apply { mkdirs() })
        val runId = "run-n70-clock"
        try {
            insertRun(db, runId)
            val a = "A".toByteArray()
            val b = "B".toByteArray()
            val c = "C".toByteArray()
            File(ws.root, "f.txt").writeBytes(c)
            val snapId = "snap-n70-clock"
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity(
                    id = snapId, runId = runId, relativePath = "f.txt", existedBefore = true,
                    content = a, createdAt = 1000L, originalSha256 = sha(a), originalSizeBytes = a.size.toLong(),
                ),
            )
            // System clock jumped BACKWARDS on second write: first op createdAt=20000, second op createdAt=10000
            db.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = "op-first-real", runId = runId, conversationId = "c-$runId", workspaceKey = ws.root.canonicalPath,
                    relativePath = "f.txt", toolName = "files_write", existedBefore = true,
                    preHash = sha(a), expectedPostHash = sha(b), actualPostHash = sha(b),
                    commitState = FileCommitState.COMMITTED, createdAt = 20_000L, updatedAt = 20_000L, snapshotId = snapId,
                ),
            )
            db.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = "op-second-real", runId = runId, conversationId = "c-$runId", workspaceKey = ws.root.canonicalPath,
                    relativePath = "f.txt", toolName = "files_write", existedBefore = true,
                    preHash = sha(b), expectedPostHash = sha(c), actualPostHash = sha(c),
                    commitState = FileCommitState.COMMITTED, createdAt = 10_000L, updatedAt = 10_000L, snapshotId = snapId,
                ),
            )
            val res = FileRollbackManager(db) { ws }.rollback(runId)
            assertEquals("T29: 系统时钟回拨导致后写操作时间戳更小时仍应按真实写入顺序回滚；errors=${res.errors}", 0, res.failed)
            assertEquals(0, res.conflicts)
            assertEquals("A", File(ws.root, "f.txt").readText())
            Unit
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
        Unit
    }
}
