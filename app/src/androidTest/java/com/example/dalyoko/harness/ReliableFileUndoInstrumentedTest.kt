package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.FileSnapshotDao
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.RunStatuses
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReliableFileUndoInstrumentedTest {
    private lateinit var context: android.content.Context
    private lateinit var db: AppDatabase
    private lateinit var rootDir: File
    private lateinit var ws: WorkspaceFiles

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rootDir = File(context.cacheDir, "reliable-undo-${UUID.randomUUID()}")
        ws = WorkspaceFiles(File(rootDir, "workspace"))
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        rootDir.deleteRecursively()
    }

    private suspend fun insertRun(id: String, status: String = RunStatuses.COMPLETED) {
        db.conversationDao().insert(
            ConversationEntity(id = "c-$id", title = "t", currentLeafId = null, modelId = "m", createdAt = 1L, updatedAt = 1L),
        )
        db.agentRunDao().insert(
            AgentRunEntity(id = id, conversationId = "c-$id", userMessageId = "m-$id", status = status, modelId = "m", startedAt = 1L),
        )
    }

    private fun writeTool(runId: String, snapshotDao: FileSnapshotDao = db.fileSnapshotDao()) = SnapshottingTool(
        FileWriteTool { ws },
        runId,
        snapshotDao,
        workspaceProvider = { ws },
        operations = db.fileOperationDao(),
        conversationId = "c-$runId",
    )

    private fun expectFailure(block: suspend () -> Unit): Throwable {
        var caught: Throwable? = null
        try {
            runBlocking { block() }
        } catch (t: Throwable) {
            caught = t
        }
        assertNotNull("expected operation to fail", caught)
        return caught!!
    }

    @Test
    fun snapshotOversizeAndDbFailureRefuseWriteWithZeroMutation() = runBlocking<Unit> {
        insertRun("run-a")
        val bigBytes = ByteArray(WorkspaceFiles.MAX_SNAPSHOT_BYTES.toInt() + 1024) { 65 }
        ws.restoreBytes("big.txt", bigBytes)
        val tool = writeTool("run-a")

        val oversizeErr = try {
            tool.execute("""{"path":"big.txt","content":"should never land"}""")
            throw AssertionError("expected oversize snapshot failure")
        } catch (t: Throwable) {
            t
        }
        assertTrue(oversizeErr.message.orEmpty().contains("另存为新文件"))
        assertEquals(bigBytes.size.toLong(), File(ws.root, "big.txt").length())
        assertNull(db.fileOperationDao().getLatestForPath("run-a", "big.txt")?.takeIf { it.commitState == FileCommitState.COMMITTED })

        val closedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        closedDb.close()
        ws.writeText("keep.txt", "original")
        val failingTool = SnapshottingTool(
            FileWriteTool { ws }, "run-a", closedDb.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-run-a",
        )
        try {
            failingTool.execute("""{"path":"keep.txt","content":"mutated"}""")
            throw AssertionError("expected db failure")
        } catch (_: Throwable) {
        }
        assertEquals("original", ws.readText("keep.txt").text)
    }

    @Test
    fun snapshotReadBackVerificationFailureRefusesWrite() = runBlocking<Unit> {
        insertRun("run-a")
        ws.writeText("target.txt", "before")
        val corruptDao = object : FileSnapshotDao {
            override suspend fun insertIgnore(snapshot: FileSnapshotEntity): Long = 1L
            override fun observeByRun(runId: String): Flow<List<FileSnapshotEntity>> = flowOf(emptyList())
            override suspend fun getByRun(runId: String): List<FileSnapshotEntity> = emptyList()
            override suspend fun markRolledBack(ids: List<String>, rolledBackAt: Long): Int = 0
            override suspend fun getForPath(runId: String, relativePath: String): FileSnapshotEntity? = null
        }
        val tool = SnapshottingTool(
            FileWriteTool { ws }, "run-a", corruptDao,
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-run-a",
        )
        try {
            tool.execute("""{"path":"target.txt","content":"after"}""")
            throw AssertionError("expected readback failure")
        } catch (_: Throwable) {
        }
        assertEquals("before", ws.readText("target.txt").text)
    }

    @Test
    fun fileOperationsTrackHashesAdvanceAndConflictSafeRollback() = runBlocking<Unit> {
        insertRun("run-a")
        ws.writeText("a.txt", "v0\n")
        val tool = writeTool("run-a")
        tool.execute("""{"path":"a.txt","content":"v1\n"}""")
        tool.execute("""{"path":"a.txt","content":"v2\n"}""")
        tool.execute("""{"path":"new.txt","content":"created-by-A"}""")

        val opsA = db.fileOperationDao().getAllForPath("run-a", "a.txt")
        assertEquals(2, opsA.size)
        assertTrue(opsA.all { it.commitState == FileCommitState.COMMITTED && it.id.isNotBlank() })
        assertEquals(opsA[0].actualPostHash, opsA[1].preHash)
        assertEquals(1, db.fileSnapshotDao().getByRun("run-a").count { it.relativePath == "a.txt" })

        // External actor B edits a.txt and edits the file created by run A.
        ws.writeText("a.txt", "B external edit\n")
        ws.writeText("new.txt", "B extended new file\n")

        val manager = FileRollbackManager(db) { ws }
        val res = manager.rollback("run-a")
        assertEquals(0, res.restored)
        assertEquals(0, res.deleted)
        assertEquals(2, res.conflicts)
        assertEquals("B external edit\n", ws.readText("a.txt").text)
        assertEquals("B extended new file\n", ws.readText("new.txt").text)

        val diff = manager.rollbackDiff("run-a", "a.txt")
        assertTrue(diff.any { it.text.contains("B external edit") })
        assertTrue(diff.any { it.text.contains("v0") })

        val copy1 = manager.restoreAsCopy("run-a", "a.txt")
        assertEquals("a.rollback-copy.txt", copy1)
        assertEquals("v0\n", ws.readText(copy1).text)
        assertEquals("B external edit\n", ws.readText("a.txt").text)
        val copy2 = manager.restoreAsCopy("run-a", "a.txt")
        assertTrue(copy2 != copy1)
        assertEquals("v0\n", ws.readText(copy2).text)

        // Repeating rollback while still conflicting has no destructive side effects.
        val again = manager.rollback("run-a")
        assertEquals(2, again.conflicts)
        assertEquals("B external edit\n", ws.readText("a.txt").text)
    }

    @Test
    fun cleanStateRollbackDeletesOnlyUntouchedNewFilesAndIsIdempotent() = runBlocking<Unit> {
        insertRun("run-a")
        ws.writeText("a.txt", "before")
        val tool = writeTool("run-a")
        tool.execute("""{"path":"a.txt","content":"after"}""")
        tool.execute("""{"path":"new.txt","content":"fresh"}""")

        val manager = FileRollbackManager(db) { ws }
        val first = manager.rollback("run-a")
        assertEquals(1, first.restored)
        assertEquals(1, first.deleted)
        assertEquals(0, first.conflicts)
        assertEquals("before", ws.readText("a.txt").text)
        assertFalse(File(ws.root, "new.txt").exists())
        assertEquals(2, db.fileOperationDao().getByRun("run-a").count { it.commitState == FileCommitState.ROLLED_BACK })

        val second = manager.rollback("run-a")
        assertEquals(0, second.restored + second.deleted + second.conflicts + second.failed)
        assertEquals(1, db.agentRunDao().getSteps("run-a").count { it.kind == "ROLLBACK" })
    }

    @Test
    fun externalChangeBetweenApprovalAndWriteIsRefusedUntilReConfirmed() = runBlocking<Unit> {
        insertRun("run-a")
        ws.writeText("a.txt", "v0")
        val registry = ApprovedWriteHashRegistry()
        val tool = SnapshottingTool(
            FileWriteTool { ws }, "run-a", db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(),
            conversationId = "c-run-a", approvedHashes = registry,
        )
        // User confirmed while file had content "v0", but B changed it before execution.
        registry.record(ws, "a.txt", sha256HexBytes("v0".toByteArray()))
        ws.writeText("a.txt", "B changed after prompt")
        try {
            tool.execute("""{"path":"a.txt","content":"planned"}""")
            throw AssertionError("expected stale approval hash rejection")
        } catch (e: Throwable) {
            assertTrue(e.message.orEmpty().contains("确认"))
        }
        assertEquals("B changed after prompt", ws.readText("a.txt").text)

        // User re-confirms on fresh content -> write proceeds.
        registry.record(ws, "a.txt", sha256HexBytes("B changed after prompt".toByteArray()))
        tool.execute("""{"path":"a.txt","content":"planned"}""")
        assertEquals("planned", ws.readText("a.txt").text)
    }

    @Test
    fun concurrentWritesSerializeAndChainPreHashes() = runBlocking<Unit> {
        insertRun("run-a")
        val tool = writeTool("run-a")
        (1..12).map { i ->
            async(Dispatchers.Default) {
                tool.execute("""{"path":"shared.txt","content":"writer-$i"}""")
            }
        }.awaitAll()
        val ops = db.fileOperationDao().getAllForPath("run-a", "shared.txt")
        assertEquals(12, ops.size)
        assertTrue(ops.all { it.commitState == FileCommitState.COMMITTED })
        for (i in 1 until ops.size) {
            assertEquals("chain broken at $i", ops[i - 1].actualPostHash, ops[i].preHash)
        }
        assertEquals(ops.last().actualPostHash, sha256HexBytes(ws.readBytesIfExists("shared.txt")!!))
    }

    @Test
    fun crashBeforeCommitRecoveryNeverRewritesOrDeletesFiles() = runBlocking<Unit> {
        insertRun("run-a")
        val pre = "initial".toByteArray()
        val post = "written-before-crash".toByteArray()
        ws.restoreBytes("written.txt", post)
        val snapId = "snap-1"
        db.fileSnapshotDao().insertIgnore(FileSnapshotEntity(snapId, "run-a", "written.txt", true, pre, 1L))
        val expectedPostHash = sha256HexBytes(post)
        db.fileOperationDao().insertIgnore(
            FileOperationEntity(
                id = "op-crash", runId = "run-a", conversationId = "c-run-a",
                workspaceKey = ws.root.canonicalPath, relativePath = "written.txt", toolName = "files_write",
                existedBefore = true, preHash = sha256HexBytes(pre), expectedPostHash = expectedPostHash,
                actualPostHash = null, commitState = FileCommitState.PREPARED, createdAt = 1L, updatedAt = 1L, snapshotId = snapId,
            ),
        )

        // Unrelated third content -> must stay PENDING_REVIEW ("结果待核对").
        ws.restoreBytes("unknown.txt", "third party".toByteArray())
        db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("snap-2", "run-a", "unknown.txt", false, null, 2L))
        db.fileOperationDao().insertIgnore(
            FileOperationEntity(
                id = "op-unknown", runId = "run-a", conversationId = "c-run-a",
                workspaceKey = ws.root.canonicalPath, relativePath = "unknown.txt", toolName = "files_write",
                existedBefore = false, preHash = null, expectedPostHash = sha256HexBytes("planned".toByteArray()),
                actualPostHash = null, commitState = FileCommitState.PREPARED, createdAt = 2L, updatedAt = 2L, snapshotId = null,
            ),
        )

        val recovery = FileOperationRecovery(db) { ws }
        recovery.recover()

        val recoveredOp = db.fileOperationDao().get("op-crash")
        assertEquals(FileCommitState.COMMITTED, recoveredOp?.commitState)
        assertEquals(expectedPostHash, recoveredOp?.actualPostHash)
        assertEquals(String(post), ws.readText("written.txt").text)
        assertNull(db.fileSnapshotDao().getForPath("run-a", "written.txt")?.rolledBackAt)

        assertEquals(FileCommitState.PENDING_REVIEW, db.fileOperationDao().get("op-unknown")?.commitState)
        assertEquals("third party", ws.readText("unknown.txt").text)

        // Second restart is a no-op.
        recovery.recover()
        assertEquals(String(post), ws.readText("written.txt").text)
        assertEquals("third party", ws.readText("unknown.txt").text)

        // Rollback on PENDING_REVIEW path also refuses to touch the file.
        val res = FileRollbackManager(db) { ws }.rollback("run-a")
        assertEquals("third party", ws.readText("unknown.txt").text)
        assertTrue(res.conflicts >= 1 || res.failed >= 1)
    }
}
