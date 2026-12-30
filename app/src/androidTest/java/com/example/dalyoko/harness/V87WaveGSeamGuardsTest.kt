package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.backup.FullMigrationEngine
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private class SimulatedPowerLossError : Error("simulated sudden power loss (Error bypasses Exception rollback handlers)")

@RunWith(AndroidJUnit4::class)
class V87WaveGSeamGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun countRows(db: AppDatabase, table: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM \"$table\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

    private suspend fun buildBundle(root: File): Pair<File, AppDatabase> {
        val wsSrc = File(root, "ws-src").apply { mkdirs() }
        File(wsSrc, "new.txt").writeText("NEW_WORKSPACE_DATA")
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("c39", "会话", "m1", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("m1", "c39", null, MessageRoles.USER, "hi", createdAt = 1L))
        val zip = File(root, "full.zip")
        assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, SettingsStore(context), context).ok)
        return zip to srcDb
    }

    @Test
    fun n39CancellationAfterDbCommitDuringPreferencesKeepsCommittedNewWorkspace(): Unit = runBlocking {
        val root = File(context.cacheDir, "n39-postcommit-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val simFilesDir = File(root, "files").apply { mkdirs() }
        val defaultWs = File(simFilesDir, "workspace").apply { mkdirs() }
        File(defaultWs, "old.txt").writeText("OLD_WORKSPACE_DATA")
        val (zip, srcDb) = buildBundle(root)
        val dstDb = newDb()
        try {
            FullMigrationEngine.preferenceRestoreOverrideForTest = { _, _ -> throw CancellationException("injected cancel after db commit") }
            val err = try {
                runCatching {
                    FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb, simFilesDir, SettingsStore(context), applyPreferences = true)
                }.exceptionOrNull()
            } finally {
                FullMigrationEngine.preferenceRestoreOverrideForTest = null
            }
            assertTrue("偏好阶段取消应向上传播，实际 $err", err is CancellationException)
            assertTrue("DB 已提交，恢复结果不得回退工作区造成 DB/文件错配", FullMigrationEngine.hasCommittedRowsBeyondDefaultWorkspace(dstDb))
            assertEquals(1L, countRows(dstDb, "conversations"))
            val newF = File(simFilesDir, "workspace/new.txt")
            assertTrue("DB 已提交后默认工作区必须保留新恢复的 new.txt，绝不能切回旧备份覆盖", newF.isFile && newF.readText() == "NEW_WORKSPACE_DATA")
            assertFalse("DB 已提交时不应把旧工作区换回默认目录", File(simFilesDir, "workspace/old.txt").exists())
            assertFalse("已干净处理的中断标记文件应已清除", File(simFilesDir, ".dalyoko-full-mig-pending.json").exists())

            // Startup recovery afterwards must also leave new workspace untouched
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(simFilesDir) {
                FullMigrationEngine.hasCommittedRowsBeyondDefaultWorkspace(dstDb)
            }
            assertTrue("启动恢复不得在 DB 已提交时误切回旧工作区", File(simFilesDir, "workspace/new.txt").isFile)
            Unit
        } finally {
            FullMigrationEngine.preferenceRestoreOverrideForTest = null
            srcDb.close()
            dstDb.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n39PowerLossBeforeAndAfterDbCommitStartupRecoveryBothConsistent(): Unit = runBlocking {
        // Case A: sudden power loss BEFORE DB commit (Error bypasses Exception rollback) -> startup restores old workspace
        run {
            val root = File(context.cacheDir, "n39-plA-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            val simFilesDir = File(root, "files").apply { mkdirs() }
            File(simFilesDir, "workspace").mkdirs()
            File(simFilesDir, "workspace/old.txt").writeText("OLD_WORKSPACE_DATA")
            val (zip, srcDb) = buildBundle(root)
            val dstDb = newDb()
            try {
                FullMigrationEngine.beforeDbCommitHookForTest = { throw SimulatedPowerLossError() }
                val err = try {
                    runCatching { FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb, simFilesDir, SettingsStore(context), applyPreferences = false) }.exceptionOrNull()
                } finally {
                    FullMigrationEngine.beforeDbCommitHookForTest = null
                }
                assertTrue("模拟断电 Error 应原样抛出，实际 $err", err is SimulatedPowerLossError)
                assertTrue("模拟断电现场应留下迁移事务标记文件", File(simFilesDir, ".dalyoko-full-mig-pending.json").isFile)

                val recovered = FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(simFilesDir) {
                    FullMigrationEngine.hasCommittedRowsBeyondDefaultWorkspace(dstDb)
                }
                assertTrue("发现断电标记且 DB 未提交时必须执行恢复并返回 true", recovered)
                val oldF = File(simFilesDir, "workspace/old.txt")
                assertTrue("断电恢复后 old.txt 回到默认工作区", oldF.isFile && oldF.readText() == "OLD_WORKSPACE_DATA")
                assertFalse("断电恢复后未提交的 new.txt 被清理", File(simFilesDir, "workspace/new.txt").exists())
                assertFalse("恢复完成后标记文件删除", File(simFilesDir, ".dalyoko-full-mig-pending.json").exists())
                assertTrue("旧工作区备份目录已归位清理", simFilesDir.listFiles().orEmpty().none { it.name.startsWith("workspace-pre-migration-backup-") })
                assertEquals("断电前未提交的 DB 保持空", 0L, countRows(dstDb, "conversations"))
                Unit
            } finally {
                srcDb.close(); dstDb.close(); root.deleteRecursively()
            }
        }

        // Case B: sudden power loss AFTER DB commit -> marker dbCommitted flag preserves new workspace even if lambda returns false
        run {
            val root = File(context.cacheDir, "n39-plB-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            val simFilesDir = File(root, "files").apply { mkdirs() }
            File(simFilesDir, "workspace").mkdirs()
            File(simFilesDir, "workspace/old.txt").writeText("OLD_WORKSPACE_DATA")
            val (zip, srcDb) = buildBundle(root)
            val dstDb = newDb()
            try {
                FullMigrationEngine.preferenceRestoreOverrideForTest = { _, _ -> throw SimulatedPowerLossError() }
                val err = try {
                    runCatching { FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb, simFilesDir, SettingsStore(context), applyPreferences = true) }.exceptionOrNull()
                } finally {
                    FullMigrationEngine.preferenceRestoreOverrideForTest = null
                }
                assertTrue(err is SimulatedPowerLossError)
                assertTrue("断电后 DB 已提交", FullMigrationEngine.hasCommittedRowsBeyondDefaultWorkspace(dstDb))
                // Pass false to isDatabaseCommitted lambda to prove persisted marker flag alone protects committed workspace
                FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(simFilesDir) { false }
                assertTrue("标记记录 DB 已提交时启动恢复必须保留新工作区 new.txt", File(simFilesDir, "workspace/new.txt").isFile)
                assertFalse("旧工作区绝不能覆盖已提交的新工作区", File(simFilesDir, "workspace/old.txt").exists())
                assertFalse("标记文件已清理", File(simFilesDir, ".dalyoko-full-mig-pending.json").exists())
                Unit
            } finally {
                srcDb.close(); dstDb.close(); root.deleteRecursively()
            }
        }
        Unit
    }

    @Test
    fun steerInboxAckMultisetAndReturnUnackedAccounting(): Unit = runBlocking {
        val inbox = SteerInbox()
        inbox.offer("继续")
        inbox.offer("继续")
        inbox.offer("第三条")
        val taken = inbox.drain()
        assertEquals(listOf("继续", "继续", "第三条"), taken)
        inbox.acknowledge(listOf("继续")) // ack only ONE of the two identical strings (multiset)
        val rest = inbox.closeAndDrain()
        assertEquals("只 ack 掉一条后，剩余未 ack 插话应恰好剩 1 条「继续」和 1 条「第三条」", 2, rest.size)
        assertEquals(1, rest.count { it == "继续" })
        assertEquals(1, rest.count { it == "第三条" })
        assertFalse(inbox.offer("关闭后拒绝"))

        val inbox2 = SteerInbox()
        inbox2.offer("A")
        inbox2.offer("B")
        val r = inbox2.receive()
        assertEquals("A", r)
        inbox2.returnUnackedToFront(r)
        val rest2 = inbox2.closeAndDrain()
        assertEquals("returnUnackedToFront 后 closeAndDrain 不得把同一条同时算两次", listOf("A", "B"), rest2)
        Unit
    }

    @Test
    fun n39FreshNonExistentTargetFilesDirCreatesParentsAndRestoresCleanly(): Unit = runBlocking {
        val root = File(context.cacheDir, "n39-bare-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val wsSrc = File(root, "ws-src").apply { mkdirs() }
        File(wsSrc, "new.txt").writeText("NEW_WORKSPACE_DATA")
        val attBytes = "BARE_DIR_ATTACHMENT".toByteArray()
        val srcAtt = File(root, "src-files/chat-files/cb/att.pdf").apply { parentFile?.mkdirs(); writeBytes(attBytes) }
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cb", "会话", "m1", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("m1", "cb", null, MessageRoles.USER, "hi", createdAt = 1L))
        srcDb.attachmentDao().insert(com.example.dalyoko.data.local.AttachmentEntity("attB", "cb", "m1", "fb", "att.pdf", "application/pdf", srcAtt.length(), srcAtt.absolutePath, createdAt = 1L))
        val zip = File(root, "full.zip")
        assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, SettingsStore(context), context).ok)

        // 1) Complete restore into a targetFilesDir that does not exist on disk at all
        val bareFiles = File(root, "brand-new-device/files")
        assertFalse("前置条件：目标 filesDir 尚未在磁盘创建", bareFiles.exists())
        val dstDb = newDb()
        val dstDb2 = newDb()
        val cancelFiles = File(root, "brand-new-device-2/files")
        assertFalse("前置条件：取消场景目标 filesDir 尚未创建", cancelFiles.exists())
        try {
            val r = FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb, bareFiles, SettingsStore(context), applyPreferences = true)
            assertTrue("全新未创建的目标 filesDir 恢复必须成功：${r.reason}", r.ok)
            assertTrue(r.databaseAndWorkspaceRestored)
            assertEquals("NEW_WORKSPACE_DATA", File(bareFiles, "workspace/new.txt").readText())
            val restoredAtt = dstDb.attachmentDao().getByConversation("cb").single()
            assertNotNull(restoredAtt.localPath)
            assertArrayEquals(attBytes, File(restoredAtt.localPath!!).readBytes())
            assertTrue(File(restoredAtt.localPath!!).canonicalPath.startsWith(bareFiles.canonicalPath + File.separator))
            assertFalse(File(bareFiles, ".dalyoko-full-mig-pending.json").exists())

            // 2) Cancellation before DB commit on another bare non-existent targetFilesDir must not fail with ENOENT and must leave no marker/backup shell
            FullMigrationEngine.beforeDbCommitHookForTest = { throw CancellationException("cancel before commit on bare dir") }
            val err = try {
                runCatching { FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb2, cancelFiles, SettingsStore(context), applyPreferences = false) }.exceptionOrNull()
            } finally {
                FullMigrationEngine.beforeDbCommitHookForTest = null
            }
            assertTrue("取消异常应原样传播而非 ENOENT，实际 $err", err is CancellationException)
            assertFalse(File(cancelFiles, ".dalyoko-full-mig-pending.json").exists())
            assertFalse("原本不存在的工作区取消后不应留下新文件 new.txt", File(cancelFiles, "workspace/new.txt").exists())
            assertTrue(cancelFiles.listFiles().orEmpty().none { it.name.startsWith("workspace-pre-migration-backup-") })
            assertEquals(0L, countRows(dstDb2, "conversations"))
            Unit
        } finally {
            FullMigrationEngine.beforeDbCommitHookForTest = null
            srcDb.close()
            dstDb.close()
            dstDb2.close()
            root.deleteRecursively()
        }
        Unit
    }
}
