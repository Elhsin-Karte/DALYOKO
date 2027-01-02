package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.RunStatuses
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RollbackCurrentCopyNameRedInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seedRun(db: AppDatabase, runId: String) {
        val cid = "c-" + runId
        db.conversationDao().insert(ConversationEntity(cid, "会话-" + runId, null, "deepseek-flash", 1L, 1L))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "m-" + runId, RunStatuses.COMPLETED, null, "deepseek-flash", 1L, 2L, true))
    }

    private suspend fun writeViaJournal(db: AppDatabase, ws: WorkspaceFiles, runId: String, path: String, content: String) {
        val tool = SnapshottingTool(
            FileWriteTool { ws }, runId, db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = "c-" + runId, db = db,
        )
        tool.execute(org.json.JSONObject().put("path", path).put("content", content).toString())
    }

    @Test
    fun c36DottedParentDirectoryNameDoesNotRedirectCopyIntoNewSiblingDir() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "c36-m1-" + UUID.randomUUID()).apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r36-m1"
            seedRun(db, runId)
            writeViaJournal(db, ws, runId, "v1.2/README", "RELEASE_NOTES_BODY")
            writeViaJournal(db, ws, runId, "src.v2/lib/pkg/notes", "NESTED_NOTES_BODY")
            val mgr = FileRollbackManager(db) { ws }
            val r1 = runCatching { mgr.saveCurrentVersionAsCopy(runId, "v1.2/README") }
            assertEquals("含点父目录中的无扩展名文件副本应放在原目录内", "v1.2/README.current-copy", r1.getOrDefault("<ERR>"))
            assertFalse("不得因父目录含点而新建错误的兄弟目录 v1.current-copy.2", File(ws.root, "v1.current-copy.2").exists())
            assertEquals("RELEASE_NOTES_BODY", ws.readText("v1.2/README.current-copy").text)

            val r2 = runCatching { mgr.saveCurrentVersionAsCopy(runId, "src.v2/lib/pkg/notes") }
            assertEquals("多层路径外层目录含点时副本仍应放原文件所在目录", "src.v2/lib/pkg/notes.current-copy", r2.getOrDefault("<ERR>"))
            assertFalse("不得新建 src.current-copy.v2 垃圾目录", File(ws.root, "src.current-copy.v2").exists())
            assertEquals("NESTED_NOTES_BODY", ws.readText("src.v2/lib/pkg/notes.current-copy").text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun c36SubdirectoryDotfileKeepsFullDotfileBaseNameInCopy() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "c36-m2-" + UUID.randomUUID()).apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r36-m2"
            seedRun(db, runId)
            writeViaJournal(db, ws, runId, "dir/.env", "APP_MODE=demo")
            writeViaJournal(db, ws, runId, "dir/.gitignore", "build/")
            val mgr = FileRollbackManager(db) { ws }
            val r1 = runCatching { mgr.saveCurrentVersionAsCopy(runId, "dir/.env") }
            assertEquals("子目录点文件副本必须保留完整 .env 原名", "dir/.env.current-copy", r1.getOrDefault("<ERR>"))
            assertFalse("不得生成丢失原名的 .current-copy.env", File(ws.root, "dir/.current-copy.env").exists())
            assertEquals("APP_MODE=demo", ws.readText("dir/.env.current-copy").text)

            val r2 = runCatching { mgr.saveCurrentVersionAsCopy(runId, "dir/.gitignore") }
            assertEquals("dir/.gitignore.current-copy", r2.getOrDefault("<ERR>"))
            assertEquals("build/", ws.readText("dir/.gitignore.current-copy").text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun c36NormalNamesRootDotfilesAndCollisionSuffixesPositiveControl() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "c36-m3-" + UUID.randomUUID()).apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r36-m3"
            seedRun(db, runId)
            writeViaJournal(db, ws, runId, "plain", "PLAIN_BODY")
            writeViaJournal(db, ws, runId, ".env", "ROOT_ENV_BODY")
            writeViaJournal(db, ws, runId, "notes/a.txt", "TEXT_BODY")
            writeViaJournal(db, ws, runId, "archive.tar.gz", "TAR_GZ_BODY")
            val mgr = FileRollbackManager(db) { ws }
            assertEquals("plain.current-copy", mgr.saveCurrentVersionAsCopy(runId, "plain"))
            assertEquals(".env.current-copy", mgr.saveCurrentVersionAsCopy(runId, ".env"))
            assertEquals("notes/a.current-copy.txt", mgr.saveCurrentVersionAsCopy(runId, "notes/a.txt"))
            assertEquals("notes/a.current-copy-2.txt", mgr.saveCurrentVersionAsCopy(runId, "notes/a.txt"))
            assertEquals("archive.tar.current-copy.gz", mgr.saveCurrentVersionAsCopy(runId, "archive.tar.gz"))
            assertEquals("PLAIN_BODY", ws.readText("plain.current-copy").text)
            assertEquals("ROOT_ENV_BODY", ws.readText(".env.current-copy").text)
            assertEquals("TEXT_BODY", ws.readText("notes/a.current-copy.txt").text)
            assertEquals("TEXT_BODY", ws.readText("notes/a.current-copy-2.txt").text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }
}
