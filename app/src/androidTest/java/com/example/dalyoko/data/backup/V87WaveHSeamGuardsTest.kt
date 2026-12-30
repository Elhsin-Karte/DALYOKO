package com.example.dalyoko.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private class SimulatedPowerLossHErr : Error("simulated sudden power loss during workspace migration")

@RunWith(AndroidJUnit4::class)
class V87WaveHSeamGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun writeText(dir: File, rel: String, text: String): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    private fun countRows(db: AppDatabase, table: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM \"$table\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

    private data class Pack(val root: File, val zip: File, val srcDb: AppDatabase, val attBytes: ByteArray)

    private suspend fun buildPack(tag: String): Pack {
        val root = File(context.cacheDir, "wh-seam-$tag-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val wsA = File(root, "src/ws")
        writeText(wsA, "new.txt", "NEW_AFTER_MIG")
        val attBytes = "ATT_HASH_VERIFIED_BYTES".toByteArray(Charsets.UTF_8)
        val af = File(root, "src/files/chat-files/cw/a.bin").apply { parentFile?.mkdirs(); writeBytes(attBytes) }
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cw", "迁移", "mw", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("mw", "cw", null, MessageRoles.USER, "hi", createdAt = 1L))
        srcDb.attachmentDao().insert(AttachmentEntity("aw", "cw", "mw", "fw", "a.bin", "application/octet-stream", af.length(), af.absolutePath, createdAt = 1L))
        val zip = File(root, "bundle.zip")
        assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, SettingsStore(context), context).ok)
        return Pack(root, zip, srcDb, attBytes)
    }

    private fun clearHooks() {
        FullMigrationEngine.afterWorkspaceMovedHookForTest = null
        FullMigrationEngine.afterPreparedMarkerHookForTest = null
        FullMigrationEngine.beforePendingMarkerWriteHookForTest = null
        FullMigrationEngine.renameWorkspaceForRecoveryForTest = null
    }

    @Test
    fun n59PreparedBeforeMoveCrashKeepsOriginalWorkspaceUntouched(): Unit = runBlocking {
        val f = buildPack("prep")
        val dstDb = newDb()
        val settings = SettingsStore(context)
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/old.txt", "ORIGINAL_UNTOUCHED")
        try {
            FullMigrationEngine.afterPreparedMarkerHookForTest = { throw SimulatedPowerLossHErr() }
            val err = runCatching {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, settings, applyPreferences = false)
            }.exceptionOrNull()
            assertTrue("PREPARED 写入后未移动目录即断电应抛出 Error，实际 $err", err is SimulatedPowerLossHErr)
            val marker = File(filesDir, ".dalyoko-full-mig-pending.json")
            assertTrue("断电时 PREPARED 标记已持久化在磁盘上", marker.isFile)
            assertEquals("断电时原始目录尚未移动", "ORIGINAL_UNTOUCHED", File(filesDir, "workspace/old.txt").readText())

            val recovered = FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks ->
                FullMigrationEngine.probeMigrationCommitState(dstDb, pks)
            }
            assertTrue("PREPARED 未移动现场启动恢复应完成清理", recovered)
            assertEquals("绝不能删除尚未移动的原工作区内容", "ORIGINAL_UNTOUCHED", File(filesDir, "workspace/old.txt").readText())
            assertFalse("原目录未被改名且不应产生多余备份目录残留", filesDir.listFiles().orEmpty().any { it.name.startsWith("workspace-pre-migration-backup-") })
            assertFalse("恢复完成后标记已清理", marker.exists())
            assertEquals(0L, countRows(dstDb, "conversations"))
            Unit
        } finally {
            clearHooks()
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59MovedPowerLossThenRenameFalseThenRetryAndDoubleRecovery(): Unit = runBlocking {
        // Part A: power loss right after moving old workspace -> startup restores backup; second startup is no-op.
        run {
            val f = buildPack("movedA")
            val dstDb = newDb()
            val filesDir = File(f.root, "dst/files")
            writeText(filesDir, "workspace/old.txt", "OLD_BEFORE_MOVE")
            try {
                FullMigrationEngine.afterWorkspaceMovedHookForTest = { throw SimulatedPowerLossHErr() }
                val err = runCatching {
                    FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false)
                }.exceptionOrNull()
                assertTrue(err is SimulatedPowerLossHErr)
                FullMigrationEngine.afterWorkspaceMovedHookForTest = null
                assertTrue("移动后、数据库导入前断电现场应有标记文件", File(filesDir, ".dalyoko-full-mig-pending.json").isFile)
                assertTrue("第一次启动恢复应执行回滚", FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks -> FullMigrationEngine.probeMigrationCommitState(dstDb, pks) })
                assertEquals("OLD_BEFORE_MOVE", File(filesDir, "workspace/old.txt").readText())
                assertFalse(File(filesDir, "workspace/new.txt").exists())
                assertFalse(File(filesDir, ".dalyoko-full-mig-pending.json").exists())
                assertTrue(filesDir.listFiles().orEmpty().none { it.name.startsWith("workspace-pre-migration-backup-") })
                // Second consecutive startup recovery must be a no-op and keep old.txt intact
                assertFalse("第二次启动恢复为幂等空操作", FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks -> FullMigrationEngine.probeMigrationCommitState(dstDb, pks) })
                assertEquals("OLD_BEFORE_MOVE", File(filesDir, "workspace/old.txt").readText())
                assertEquals(0L, countRows(dstDb, "conversations"))
                Unit
            } finally {
                clearHooks()
                f.srcDb.close()
                dstDb.close()
                f.root.deleteRecursively()
            }
        }

        // Part B: renameTo returns false during recovery -> keep marker & backup; next run with real rename succeeds (T03/MIG-06).
        run {
            val f = buildPack("movedB")
            val dstDb = newDb()
            val filesDir = File(f.root, "dst/files")
            writeText(filesDir, "workspace/old.txt", "OLD_RETRY_TARGET")
            try {
                FullMigrationEngine.afterWorkspaceMovedHookForTest = { throw SimulatedPowerLossHErr() }
                runCatching { FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false) }
                FullMigrationEngine.afterWorkspaceMovedHookForTest = null
                FullMigrationEngine.renameWorkspaceForRecoveryForTest = { _, _ -> false }
                val firstOk = FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks -> FullMigrationEngine.probeMigrationCommitState(dstDb, pks) }
                assertFalse("renameTo 返回 false 时不得声称恢复成功", firstOk)
                assertTrue("rename 失败时必须保留标记供下次重试", File(filesDir, ".dalyoko-full-mig-pending.json").isFile)
                val bkDir = filesDir.listFiles().orEmpty().firstOrNull { it.name.startsWith("workspace-pre-migration-backup-") && it.isDirectory }
                assertNotNull("rename 失败时原备份目录绝不能丢失", bkDir)
                assertEquals("OLD_RETRY_TARGET", File(bkDir!!, "old.txt").readText())

                FullMigrationEngine.renameWorkspaceForRecoveryForTest = null
                assertTrue("恢复正常 rename 后第二次启动必须能重试成功", FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks -> FullMigrationEngine.probeMigrationCommitState(dstDb, pks) })
                assertEquals("OLD_RETRY_TARGET", File(filesDir, "workspace/old.txt").readText())
                assertFalse(File(filesDir, ".dalyoko-full-mig-pending.json").exists())
                Unit
            } finally {
                clearHooks()
                f.srcDb.close()
                dstDb.close()
                f.root.deleteRecursively()
            }
        }
        Unit
    }

    @Test
    fun n58OuterMarkerFailureAfterCommitKeepsDbFilesAndNonEmptyOldWorkspaceHandled(): Unit = runBlocking {
        val f = buildPack("outer58")
        val dstDb = newDb()
        val settings = SettingsStore(context)
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/old.txt", "OLD_WORKSPACE_SHOULD_NOT_OVERWRITE_COMMITTED")
        try {
            FullMigrationEngine.beforePendingMarkerWriteHookForTest = { dbCommitted ->
                if (dbCommitted) throw IOException("simulated disk full updating committed marker")
            }
            val r = FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, settings, applyPreferences = true)
            assertFalse(r.ok)
            assertEquals("NEEDS_REPAIR", r.status.name)
            assertTrue("外层结果必须标明数据库与工作区已提交保留：${r.reason}", r.databaseAndWorkspaceRestored)
            assertFalse("严禁出现数据库 0 行残留字样", r.reason.contains("0 行残留"))
            assertEquals(1L, countRows(dstDb, "conversations"))
            assertEquals("数据库已提交后默认工作区必须保留新文件而非旧备份", "NEW_AFTER_MIG", File(filesDir, "workspace/new.txt").readText())
            assertFalse("DB 已提交时不应把旧工作区换回来覆盖新工作区", File(filesDir, "workspace/old.txt").exists())
            val att = dstDb.attachmentDao().getByConversation("cw").single()
            assertNotNull(att.localPath)
            assertArrayEquals(f.attBytes, File(att.localPath!!).readBytes())
            assertFalse(File(filesDir, ".dalyoko-full-mig-pending.json").exists())

            // Restart recovery and preference retry never duplicate DB or delete files
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks -> FullMigrationEngine.probeMigrationCommitState(dstDb, pks) }
            val retry = FullMigrationEngine.retryFullMigrationPreferences(f.zip, dstDb, settings)
            assertTrue("提交后标记失败的数据可直接重试偏好且不重复导库：${retry.reason}", retry.ok)
            assertEquals(1L, countRows(dstDb, "conversations"))
            assertArrayEquals(f.attBytes, File(att.localPath!!).readBytes())
            Unit
        } finally {
            clearHooks()
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59FirstMarkerWriteFailureAbortsCleanlyBeforeAnyMove(): Unit = runBlocking {
        val f = buildPack("firstfail")
        val dstDb = newDb()
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/old.txt", "OLD_SAFE")
        try {
            FullMigrationEngine.beforePendingMarkerWriteHookForTest = { dbCommitted ->
                if (!dbCommitted) throw IOException("injected first marker write failure")
            }
            val r = FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false)
            assertFalse(r.ok)
            assertTrue("失败原因应指明预检标记写入失败：${r.reason}", r.reason.contains("预检标记"))
            assertEquals("OLD_SAFE", File(filesDir, "workspace/old.txt").readText())
            assertFalse(File(filesDir, ".dalyoko-full-mig-pending.json.tmp").exists())
            assertFalse(filesDir.listFiles().orEmpty().any { it.name.startsWith("workspace-pre-migration-backup-") })
            assertEquals(0L, countRows(dstDb, "conversations"))
            Unit
        } finally {
            clearHooks()
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
        Unit
    }
}
