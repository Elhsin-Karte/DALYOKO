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

@RunWith(AndroidJUnit4::class)
class V87WaveHExistingApiRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun writeFile(dir: File, rel: String, bytes: ByteArray): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    private fun writeText(dir: File, rel: String, text: String): File =
        writeFile(dir, rel, text.toByteArray(Charsets.UTF_8))

    private fun countRows(db: AppDatabase, table: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM \"$table\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

    private class BundleFixture(
        val root: File,
        val zip: File,
        val srcDb: AppDatabase,
        val attBytes: ByteArray,
    )

    private suspend fun buildBundle(tag: String): BundleFixture {
        val root = File(context.cacheDir, "wh-$tag-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val wsA = File(root, "devA/files/workspace")
        writeText(wsA, "new.txt", "R5_WORKSPACE_PAYLOAD")
        val attBytes = "R5_ATTACHMENT_PAYLOAD_BYTES".toByteArray(Charsets.UTF_8)
        val af = writeFile(File(root, "devA/files"), "chat-files/cwh/a.pdf", attBytes)
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cwh", "迁移会话", "mwh", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("mwh", "cwh", null, MessageRoles.USER, "附件消息", createdAt = 1L))
        srcDb.attachmentDao().insert(AttachmentEntity("awh", "cwh", "mwh", "fwh", "a.pdf", "application/pdf", af.length(), af.absolutePath, createdAt = 1L))
        val zip = File(root, "full.zip")
        assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, SettingsStore(context), context).ok)
        return BundleFixture(root, zip, srcDb, attBytes)
    }

    @Test
    fun n58PostCommitCallbackFailureKeepsCommittedRowsAndAllFiles(): Unit = runBlocking {
        val f = buildBundle("t01")
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val filesB = File(f.root, "devB/files")
            val wsB = File(filesB, "workspace")
            val r = FullMigrationEngine.restoreFullMigration(
                f.zip, dstDb, wsB, settings, applyPreferences = false, targetExternalFilesDir = filesB,
                onDatabaseCommitted = { throw IOException("Simulated failure after commit (disk full writing marker)") },
            )
            assertEquals(1L, countRows(dstDb, "conversations"))
            val newF = File(wsB, "new.txt")
            assertTrue("N58: DB 已提交后写标记失败绝不能删除已恢复工作区文件；实际 reason=${r.reason}", newF.isFile && newF.readText() == "R5_WORKSPACE_PAYLOAD")
            val restoredAtt = dstDb.attachmentDao().getByConversation("cwh").single()
            assertNotNull(restoredAtt.localPath)
            val attFile = File(restoredAtt.localPath!!)
            assertTrue("N58: DB 已提交后附件文件必须保留且字节一致", attFile.isFile && attFile.readBytes().contentEquals(f.attBytes))
            assertTrue("N58: 结果必须如实标明数据库与工作区已恢复保留", r.databaseAndWorkspaceRestored)
            assertFalse("N58: 严禁提示数据库 0 行残留误导用户再次导入", r.reason.contains("0 行残留"))
            assertEquals("N58: 提交后收尾失败应返回 NEEDS_REPAIR 状态而非 FAILED", "NEEDS_REPAIR", r.status.name)

            // Simulate restart startup recovery: must never delete committed files or delete/reimport rows
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(filesB) {
                FullMigrationEngine.hasCommittedRowsBeyondDefaultWorkspace(dstDb)
            }
            assertTrue("重启恢复不得删除已提交工作区文件", newF.isFile && newF.readText() == "R5_WORKSPACE_PAYLOAD")
            assertTrue("重启恢复后附件仍可读", attFile.isFile && attFile.readBytes().contentEquals(f.attBytes))
            val r2 = FullMigrationEngine.restoreFullMigration(f.zip, dstDb, wsB, settings, applyPreferences = false, targetExternalFilesDir = filesB)
            assertFalse("非空目标重复导入必须拒绝", r2.ok)
            assertEquals("重复修复不得重复导入行", 1L, countRows(dstDb, "conversations"))
            assertTrue("重复修复不得删除已有文件", newF.isFile)
            Unit
        } finally {
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59MarkerWriteFailureDoesNotLoseOldWorkspace(): Unit = runBlocking {
        val f = buildBundle("t02")
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val filesB = File(f.root, "devB/files")
            writeText(filesB, "workspace/old.txt", "OLD_PRE_MIGRATION")
            val markerPath = File(filesB, ".dalyoko-full-mig-pending.json")
            writeText(markerPath, "blocker.txt", "block rename onto non-empty dir")
            val err = runCatching {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesB, settings, applyPreferences = false)
            }.exceptionOrNull()
            val oldF = File(filesB, "workspace/old.txt")
            assertTrue("MIG-02/N59: 标记写入失败时原工作区 old.txt 必须仍在默认路径可访问（实际 err=$err）", oldF.isFile && oldF.readText() == "OLD_PRE_MIGRATION")
            assertEquals("标记写失败时数据库未导入保持 0 行", 0L, countRows(dstDb, "conversations"))
            Unit
        } finally {
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59CorruptMarkerIsPreservedNotDeleted(): Unit = runBlocking {
        val root = File(context.cacheDir, "wh-corrupt-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            writeText(root, "workspace/old.txt", "KEEP_OLD")
            writeText(root, "workspace-pre-migration-backup-abcd1234/old.txt", "BK_OLD")
            val corruptText = "{\"backupName\":\"workspace-pre-migration-backup-abcd1234\",\"dbComm"
            val marker = writeText(root, ".dalyoko-full-mig-pending.json", corruptText)
            val ret = FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(root) { false }
            assertFalse("损坏标记不得触发自动清理恢复", ret)
            assertTrue("MIG-04/T05: 损坏迁移标记必须作为现场记录保留，不得直接删除", marker.isFile && marker.readText(Charsets.UTF_8) == corruptText)
            assertEquals("KEEP_OLD", File(root, "workspace/old.txt").readText())
            assertTrue(File(root, "workspace-pre-migration-backup-abcd1234").isDirectory)
            Unit
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59UnreadableDbKeepsMarkerAndBackupWithoutMoving(): Unit = runBlocking {
        val root = File(context.cacheDir, "wh-dbunk-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val bk = writeText(root, "workspace-pre-migration-backup-bb11cc22/old.txt", "BK_DATA").parentFile!!
            val marker = writeText(
                root, ".dalyoko-full-mig-pending.json",
                "{\"backupName\":\"workspace-pre-migration-backup-bb11cc22\",\"hadEmptyWs\":false,\"dbCommitted\":false,\"wsShas\":{}}",
            )
            val ret = FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(root) {
                throw IllegalStateException("simulated database temporarily unreadable")
            }
            assertFalse("MIG-05/T04: DB 无法读取（UNKNOWN）时不得执行回滚或声称恢复完成", ret)
            assertTrue("DB 未知态时迁移标记必须保留以便下次重试", marker.isFile)
            assertTrue("DB 未知态时备份目录必须原样保留不得移走", bk.isDirectory && File(bk, "old.txt").readText() == "BK_DATA")
            assertFalse("DB 未知态时不应擅自创建 defaultWs 改变现场", File(root, "workspace").exists())
            Unit
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n59IncompleteRollbackKeepsMarkerAndBackupForRetry(): Unit = runBlocking {
        val root = File(context.cacheDir, "wh-rbfail-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            val bk = writeText(root, "workspace-pre-migration-backup-cc22dd33/old.txt", "OLD_BK").parentFile!!
            writeText(root, "workspace/keep.txt", "EXTERNAL_CONCURRENT_FILE")
            val marker = writeText(
                root, ".dalyoko-full-mig-pending.json",
                "{\"backupName\":\"workspace-pre-migration-backup-cc22dd33\",\"hadEmptyWs\":false,\"dbCommitted\":false,\"wsShas\":{}}",
            )
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(root) { false }
            assertTrue("T03/MIG-06: 工作区回滚未能完成时迁移标记必须保留供重试，不得删除", marker.isFile)
            assertTrue("回滚未完成时备份目录不得被删除或丢失", bk.isDirectory && File(bk, "old.txt").readText() == "OLD_BK")
            assertEquals("外部并发写入文件必须保留", "EXTERNAL_CONCURRENT_FILE", File(root, "workspace/keep.txt").readText())
            Unit
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
