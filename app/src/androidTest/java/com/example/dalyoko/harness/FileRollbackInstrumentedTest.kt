package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.RunStatuses
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileRollbackInstrumentedTest {
    private lateinit var db: AppDatabase
    private lateinit var rootDir: File
    private lateinit var ws: WorkspaceFiles

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rootDir = File(context.cacheDir, "rollback-test-${UUID.randomUUID()}")
        ws = WorkspaceFiles(File(rootDir, "workspace"))
    }

    @After
    fun tearDown() {
        db.close()
        rootDir.deleteRecursively()
    }

    private suspend fun insertRun(id: String, status: String = RunStatuses.COMPLETED) {
        db.conversationDao().insert(
            ConversationEntity(
                id = "c-$id",
                title = "t",
                currentLeafId = null,
                modelId = "deepseek-flash",
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        db.agentRunDao().insert(
            AgentRunEntity(
                id = id,
                conversationId = "c-$id",
                userMessageId = "m-$id",
                status = status,
                modelId = "deepseek-flash",
                startedAt = 1L,
            ),
        )
    }

    @Test
    fun snapshotsFirstPreImagePerRunAndRollsBackIdempotently() = runBlocking {
        insertRun("run-a")
        val write = SnapshottingTool(
            FileWriteTool { ws }, "run-a", db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-run-a", db = db,
        )
        val edit = SnapshottingTool(
            FileEditTool { ws },
            "run-a",
            db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-run-a", db = db,
        )

        ws.writeText("existing.txt", "初始版本")
        write.execute("""{"path":"./existing.txt","content":"第二次"}""")
        write.execute("""{"path":"existing.txt","content":"第三次"}""")
        edit.execute("""{"path":"workspace/existing.txt","oldText":"第三次","newText":"第四次"}""")
        write.execute("""{"path":"brand-new.txt","content":"新建文件"}""")
        write.execute("""{"path":"空文件.txt","content":""}""")

        val rows = db.fileSnapshotDao().getByRun("run-a")
        assertEquals(3, rows.size)
        assertEquals(3, rows.map { it.relativePath }.distinct().size)
        val original = rows.first { it.relativePath == "existing.txt" }
        assertTrue(original.existedBefore)
        assertEquals("初始版本", String(original.content!!, Charsets.UTF_8))

        db.agentRunDao().finish("run-a", RunStatuses.COMPLETED, null, 10L)
        val manager = FileRollbackManager(db) { ws }
        val first = manager.rollback("run-a")
        assertEquals(1, first.restored)
        assertEquals(2, first.deleted)
        assertEquals(0, first.failed)
        assertEquals("初始版本", ws.readText("existing.txt").text)
        assertFalse(File(ws.root, "brand-new.txt").exists())
        assertFalse(File(ws.root, "空文件.txt").exists())

        val second = manager.rollback("run-a")
        assertEquals(0, second.restored + second.deleted + second.failed)
        val steps = db.agentRunDao().getSteps("run-a").filter { it.kind == "ROLLBACK" }
        assertEquals(1, steps.size)
        assertTrue(steps.first().detail.contains("恢复 1 个文件"))
    }

    @Test
    fun rejectsRollbackWhileRunningAndPreservesPreExistingNewlineBytes() = runBlocking {
        insertRun("run-live", RunStatuses.RUNNING)
        val write = SnapshottingTool(
            FileWriteTool { ws }, "run-live", db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-run-live", db = db,
        )
        write.execute("""{"path":"live.txt","content":"changed"}""")

        var threw = false
        try {
            FileRollbackManager(db) { ws }.rollback("run-live")
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals("changed", ws.readText("live.txt").text)

        db.agentRunDao().finish("run-live", RunStatuses.CANCELLED, null, 20L)
        val res = FileRollbackManager(db) { ws }.rollback("run-live")
        assertEquals(1, res.deleted)
        assertFalse(File(ws.root, "live.txt").exists())
    }
}
