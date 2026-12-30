package com.example.dalyoko.harness

import android.os.Bundle
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
class V87FileRollbackPerfSeamTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun t30Rollback100Files1000OpsFetchesFullRunOnceAndRestoresAllCorrectly(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val rootDir = File(context.cacheDir, "t30-perf-${UUID.randomUUID().toString().take(8)}")
        val ws = WorkspaceFiles(File(rootDir, "workspace").apply { mkdirs() })
        val runId = "run-t30"
        try {
            db.conversationDao().insert(ConversationEntity("c-$runId", "T30压测", null, "m", 1L, 1L))
            db.agentRunDao().insert(
                AgentRunEntity(id = runId, conversationId = "c-$runId", userMessageId = "m-$runId", status = RunStatuses.COMPLETED, modelId = "m", startedAt = 1L),
            )
            val allOps = ArrayList<FileOperationEntity>(1000)
            val initContents = HashMap<String, String>()
            for (fIdx in 0 until 100) {
                val path = "file_$fIdx.txt"
                val snapId = "snap-$fIdx"
                val initText = "INIT_$fIdx"
                val initBytes = initText.toByteArray()
                initContents[path] = initText
                db.fileSnapshotDao().insertIgnore(
                    FileSnapshotEntity(
                        id = snapId, runId = runId, relativePath = path, existedBefore = true,
                        content = initBytes, createdAt = 1000L, originalSha256 = sha(initBytes), originalSizeBytes = initBytes.size.toLong(),
                    ),
                )
                var prev = initText
                for (step in 1..10) {
                    val next = "V${step}_$fIdx"
                    File(ws.root, path).writeText(next)
                    // Same createdAt timestamps within batches to also stress tie ordering via rowid/causal chain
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
            val t0 = System.nanoTime()
            val res = mgr.rollback(runId)
            val fullMs = (System.nanoTime() - t0) / 1_000_000.0

            assertEquals("T30: 100 个文件全部成功恢复", 100, res.restored)
            assertEquals(0, res.failed)
            assertEquals(0, res.conflicts)
            for ((p, expected) in initContents) {
                assertEquals("回滚后文件内容必须与快照一致：$p", expected, File(ws.root, p).readText())
            }
            assertEquals("全量操作记录查询次数必须为 1（不得在逐文件循环中重复全表查询）", 1, mgr.fullRunOpsFetchCountForTest)

            // In-process comparator-pattern baseline (clearly labeled as sort-loop comparison, not old full rollback):
            val sortLoop0 = System.nanoTime()
            repeat(100) {
                @Suppress("UNUSED_VARIABLE")
                val sorted = allOps.sortedWith(compareBy({ it.createdAt }, { it.id }))
            }
            val sortLoopMs = (System.nanoTime() - sortLoop0) / 1_000_000.0
            val summary = "T30_METRICS fullRunOpsQueries=${mgr.fullRunOpsFetchCountForTest} newFullRollbackMs=$fullMs oldPatternInMemSortLoopMs=$sortLoopMs files=${res.restored}"
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", summary) })
            Unit
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
        Unit
    }
}
