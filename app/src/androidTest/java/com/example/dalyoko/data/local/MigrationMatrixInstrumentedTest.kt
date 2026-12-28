package com.example.dalyoko.data.local

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Reviewer section 五.4: non-adjacent migration matrix v7/v8/v9/v10 -> latest (v11) on real file databases. */
@RunWith(AndroidJUnit4::class)
class MigrationMatrixInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun createLegacyVersionedDb(name: String, version: Int) {
        when (version) {
            7 -> LegacyDatabaseFixture.createV7(context, name)
            8 -> LegacyDatabaseFixture.createV8(context, name)
            9, 10 -> LegacyDatabaseFixture.createV9(context, name)
            else -> throw IllegalArgumentException("unsupported fixture version $version")
        }
        if (version == 10) {
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(name)
                    .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                            if (oldVersion == 9 && newVersion == 10) AppDatabase.MIGRATION_9_10.migrate(db)
                        }
                    })
                    .build(),
            )
            try {
                val sdb = helper.writableDatabase
                sdb.execSQL("PRAGMA user_version = 10")
            } finally {
                helper.close()
            }
        }
    }

    private fun seedBranchAndLegacySnapshotInRawDb(name: String, tag: String): ByteArray {
        val path = context.getDatabasePath(name).absolutePath
        val raw = android.database.sqlite.SQLiteDatabase.openDatabase(path, null, 0)
        try {
            raw.execSQL("INSERT INTO conversations (id, title, currentLeafId, modelId, createdAt, updatedAt, workspaceId) VALUES (?, ?, ?, 'deepseek-flash', 1, 2, 'default')",
                arrayOf("mc-$tag", "矩阵会话-$tag", "ma-$tag"))
            raw.execSQL("INSERT INTO messages (id, conversationId, parentId, role, content, source, createdAt, status) VALUES (?, ?, NULL, 'USER', ?, 'HARNESS', 1, 'COMPLETED')",
                arrayOf("mu-$tag", "mc-$tag", "矩阵根问题-$tag"))
            raw.execSQL("INSERT INTO messages (id, conversationId, parentId, role, content, source, createdAt, status) VALUES (?, ?, ?, 'ASSISTANT', ?, 'HARNESS', 2, 'COMPLETED')",
                arrayOf("ma-$tag", "mc-$tag", "mu-$tag", "分支A回答正文-$tag"))
            raw.execSQL("INSERT INTO messages (id, conversationId, parentId, role, content, source, createdAt, status) VALUES (?, ?, ?, 'ASSISTANT', ?, 'HARNESS', 3, 'COMPLETED')",
                arrayOf("mb-$tag", "mc-$tag", "mu-$tag", "分支B另一回答正文-$tag"))
            raw.execSQL("INSERT INTO agent_runs (id, conversationId, userMessageId, status, modelId, startedAt, finishedAt, taskMode) VALUES (?, ?, ?, 'COMPLETED', 'deepseek-flash', 1, 4, 1)",
                arrayOf("mrun-$tag", "mc-$tag", "mu-$tag"))
            val snapBytes = byteArrayOf(10, 20, 30, 40, 50, 60, 70)
            raw.execSQL("INSERT INTO file_snapshots (id, runId, relativePath, existedBefore, content, createdAt) VALUES (?, ?, ?, 1, ?, 5)",
                arrayOf("msnap-$tag", "mrun-$tag", "pre-$tag.bin", snapBytes))
            return snapBytes
        } finally {
            raw.close()
        }
    }

    private fun verifyMatrix(version: Int) = runBlocking {
        val tag = "v$version"
        val name = "migration-matrix-$version-${UUID.randomUUID()}.db"
        createLegacyVersionedDb(name, version)
        val snapBytes = seedBranchAndLegacySnapshotInRawDb(name, tag)
        var db: AppDatabase? = null
        try {
            db = AppDatabase.build(context, name)
            val uv = db.openHelper.writableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); c.getInt(0) }
            assertEquals("v$version 应非破坏连续升级到 v11", 11, uv)
            assertEquals("矩阵会话-$tag", db.conversationDao().get("mc-$tag")!!.title)
            assertEquals(3, db.messageDao().getByConversation("mc-$tag").size)
            val all = db.messageDao().getByConversation("mc-$tag")
            val pathA = reconstructPath(all, "ma-$tag").map { it.id }
            val pathB = reconstructPath(all, "mb-$tag").map { it.id }
            assertEquals(listOf("mu-$tag", "ma-$tag"), pathA)
            assertEquals(listOf("mu-$tag", "mb-$tag"), pathB)
            assertEquals("分支A回答正文-$tag", db.messageDao().get("ma-$tag")!!.content)
            assertEquals("分支B另一回答正文-$tag", db.messageDao().get("mb-$tag")!!.content)

            val snap = db.fileSnapshotDao().getForPath("mrun-$tag", "pre-$tag.bin")
            assertNotNull(snap)
            assertTrue("原始快照字节在升级后不得改变", snap!!.content!!.contentEquals(snapBytes))
            assertEquals("迁移必须回填快照原始 SHA-256", sha256Hex(snapBytes), snap.originalSha256)
            assertEquals(snapBytes.size.toLong(), snap.originalSizeBytes)

            db.close()
            db = null

            // Repeat launch / reopen idempotency (reviewer matrix column: 重复启动与幂等恢复).
            db = AppDatabase.build(context, name)
            val uv2 = db.openHelper.writableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); c.getInt(0) }
            assertEquals(11, uv2)
            val snap2 = db.fileSnapshotDao().getForPath("mrun-$tag", "pre-$tag.bin")!!
            assertEquals(sha256Hex(snapBytes), snap2.originalSha256)
            assertEquals(3, db.messageDao().getByConversation("mc-$tag").size)
            assertNotNull(db.conversationDao().get("mc-$tag"))
        } finally {
            db?.close()
            LegacyDatabaseFixture.delete(context, name)
        }
    }

    @Test fun v7ToLatestMigrationMatrixPreservesBranchesAndBackfillsHash() = verifyMatrix(7)
    @Test fun v8ToLatestMigrationMatrixPreservesBranchesAndBackfillsHash() = verifyMatrix(8)
    @Test fun v9ToLatestMigrationMatrixPreservesBranchesAndBackfillsHash() = verifyMatrix(9)
    @Test fun v10ToLatestMigrationMatrixPreservesBranchesAndBackfillsHash() = verifyMatrix(10)

    @Test
    fun freshV11OpenIdempotentAndStoresSnapshotHashOnNewWrites() = runBlocking {
        val name = "fresh-v11-${UUID.randomUUID()}.db"
        var db: AppDatabase? = null
        try {
            db = AppDatabase.build(context, name)
            db.conversationDao().insert(ConversationEntity("fc11", "新库", "m11", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("m11", "fc11", null, MessageRoles.USER, "内容", createdAt = 1L))
            db.agentRunDao().insert(AgentRunEntity("fr11", "fc11", "m11", RunStatuses.COMPLETED, null, "deepseek-flash", 1L, 2L, false))
            val pre = "fresh-original".toByteArray(Charsets.UTF_8)
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity("fs11", "fr11", "x.txt", true, pre, 10L, null, sha256Hex(pre), pre.size.toLong()),
            )
            db.close(); db = null
            db = AppDatabase.build(context, name)
            assertEquals(11, db.openHelper.writableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); c.getInt(0) })
            assertEquals("fresh-original", String(db.fileSnapshotDao().getForPath("fr11", "x.txt")!!.content!!, Charsets.UTF_8))
            assertEquals(sha256Hex(pre), db.fileSnapshotDao().getForPath("fr11", "x.txt")!!.originalSha256)
            assertEquals(1, db.messageDao().getByConversation("fc11").size)
        } finally {
            db?.close()
            context.deleteDatabase(name)
        }
    }
}
