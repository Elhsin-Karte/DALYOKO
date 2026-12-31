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
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveOT59RollbackBenchmarkTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun t59Rollback1000Files10000OpsRecordsQueriesTimeAndQueryPlan(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val rootDir = File(context.cacheDir, "t59-perf-${UUID.randomUUID().toString().take(8)}")
        val ws = WorkspaceFiles(File(rootDir, "workspace").apply { mkdirs() })
        val runId = "run-t59"
        try {
            db.conversationDao().insert(ConversationEntity("c-$runId", "T59基准", null, "m", 1L, 1L))
            db.agentRunDao().insert(
                AgentRunEntity(id = runId, conversationId = "c-$runId", userMessageId = "m-$runId", status = RunStatuses.COMPLETED, modelId = "m", startedAt = 1L),
            )
            val allOps = ArrayList<FileOperationEntity>(10_000)
            val initContents = HashMap<String, String>()
            val seedT0 = System.nanoTime()
            for (fIdx in 0 until 1_000) {
                val path = "f_$fIdx.txt"
                val snapId = "snap-t59-$fIdx"
                val initText = "INIT_T59_$fIdx"
                val initBytes = initText.toByteArray(Charsets.UTF_8)
                initContents[path] = initText
                db.fileSnapshotDao().insertIgnore(
                    FileSnapshotEntity(
                        id = snapId, runId = runId, relativePath = path, existedBefore = true,
                        content = initBytes, createdAt = 1_000L, originalSha256 = sha(initBytes), originalSizeBytes = initBytes.size.toLong(),
                    ),
                )
                var prev = initText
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
            val seedMs = (System.nanoTime() - seedT0) / 1_000_000.0
            assertEquals(10_000, allOps.size)

            val planRows = ArrayList<String>()
            db.query("EXPLAIN QUERY PLAN SELECT * FROM file_operations WHERE runId = ? AND relativePath = ? ORDER BY rowid ASC", arrayOf(runId, "f_0.txt")).use { cur ->
                while (cur.moveToNext()) {
                    val cols = (0 until cur.columnCount).joinToString(" ") { c -> runCatching { cur.getString(c) }.getOrNull() ?: cur.getInt(c).toString() }
                    planRows.add(cols)
                }
            }

            val mgr = FileRollbackManager(db) { ws }
            val t0 = System.nanoTime()
            val res = mgr.rollback(runId)
            val rollbackMs = (System.nanoTime() - t0) / 1_000_000.0

            assertEquals("T59: 1000 个文件应全部成功恢复", 1_000, res.restored)
            assertEquals(0, res.failed)
            assertEquals(0, res.conflicts)
            for ((p, expected) in initContents) {
                assertEquals("回滚后内容必须与原始快照一致：$p", expected, File(ws.root, p).readText(Charsets.UTF_8))
            }
            assertEquals("T59: 全量操作记录查询次数必须为 1（不得逐文件全表重读）", 1, mgr.fullRunOpsFetchCountForTest)

            val metrics = buildString {
                append("{")
                append("\"files\":1000,\"ops\":10000,\"fullRunOpsFetchCount\":${mgr.fullRunOpsFetchCountForTest},")
                append("\"rollbackMs\":$rollbackMs,\"seedMs\":$seedMs,\"restored\":${res.restored},\"failed\":${res.failed},\"conflicts\":${res.conflicts},")
                append("\"perPathQueryPlan\":\"${planRows.joinToString(" | ").replace("\"", "'")}\"")
                append("}")
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "T59_METRICS $metrics") })
            File(context.filesDir, "t59_metrics_latest.json").writeText(metrics, Charsets.UTF_8)
            println("T59_METRICS $metrics")
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
        Unit
    }
}
