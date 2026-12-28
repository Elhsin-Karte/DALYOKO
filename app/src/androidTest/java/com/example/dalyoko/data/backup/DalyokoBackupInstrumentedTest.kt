package com.example.dalyoko.data.backup

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.reconstructPath
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DalyokoBackupInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private class SourceFixture(
        val db: AppDatabase,
        val name: String,
        val workDir: File,
        val convIds: List<String>,
        val attFiles: List<File>,
        val attBytes: List<ByteArray>,
    )

    private fun seedSource(): SourceFixture {
        val name = "backup-src-${UUID.randomUUID()}.db"
        val db = AppDatabase.build(context, name)
        val workDir = File(context.cacheDir, "backup-src-files-${UUID.randomUUID()}").apply { mkdirs() }
        val attFiles = listOf(
            File(workDir, "paper-data.bin"),
            File(workDir, "notes-draft.md"),
        )
        val attBytes = listOf(
            byteArrayOf(0, 1, 2, 3, 0, -1, -128, 127, 0, 42, 99),
            "附件正文稀土配体实验原始数据 XYZ".repeat(50).toByteArray(Charsets.UTF_8),
        )
        attFiles.forEachIndexed { i, f -> f.writeBytes(attBytes[i]) }

        val convIds = listOf("bc-one", "bc-two")
        runBlocking {
            db.conversationDao().insert(ConversationEntity("bc-one", "多分支长对话", "a2b", "deepseek-flash", 10L, 90L))
            val m = listOf(
                MessageEntity("u1", "bc-one", null, MessageRoles.USER, "初始设定：Nyxis 与 Kaelon 的世界观约束", createdAt = 1L),
                MessageEntity("a1", "bc-one", "u1", MessageRoles.ASSISTANT, "初始设定回答与边界条件", createdAt = 2L),
                MessageEntity("u2a", "bc-one", "a1", MessageRoles.USER, "分支A提问", createdAt = 3L),
                MessageEntity("a2a", "bc-one", "u2a", MessageRoles.ASSISTANT, "分支A独有剧情答案", createdAt = 4L),
                MessageEntity("u2b", "bc-one", "a1", MessageRoles.USER, "分支B提问", createdAt = 5L),
                MessageEntity("a2b", "bc-one", "u2b", MessageRoles.ASSISTANT, "分支B独有剧情答案（当前叶）", createdAt = 6L),
            )
            m.forEach { db.messageDao().insert(it) }
            db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("att-b1", "bc-one", "u2b", "file-b1", "paper-data.bin", "application/octet-stream", attBytes[0].size.toLong(), attFiles[0].absolutePath, createdAt = 7L),
                    AttachmentEntity("att-b2", "bc-one", "u1", "file-b2", "notes-draft.md", "text/markdown", attBytes[1].size.toLong(), attFiles[1].absolutePath, isImage = false, createdAt = 8L),
                ),
            )
            db.contextPinDao().upsert(ContextPinEntity("pin-b1", "bc-one", "硬约束：不可修改核心设定", "u1", "a2b", 9L))
            db.contextPinDao().upsert(ContextPinEntity("pin-b2", "bc-one", "第二条约束：预算上限与语气", "u2b", "a2b", 9L))
            db.contextReferenceDao().upsert(ContextReferenceEntity("ref-b1", "bc-one", ContextReferenceKinds.MESSAGE, "a2a", "a2a", "引用分支A剧情", 10L))

            db.conversationDao().insert(ConversationEntity("bc-two", "第二个会话", "t2a", "deepseek-flash", 11L, 12L))
            db.messageDao().insert(MessageEntity("t2u", "bc-two", null, MessageRoles.USER, "第二会话用户消息", createdAt = 11L))
            db.messageDao().insert(MessageEntity("t2a", "bc-two", "t2u", MessageRoles.ASSISTANT, "第二会话助手回答", createdAt = 12L))
        }
        return SourceFixture(db, name, workDir, convIds, attFiles, attBytes)
    }

    private fun cleanupSource(f: SourceFixture) {
        runCatching { f.db.close() }
        context.deleteDatabase(f.name)
        f.workDir.deleteRecursively()
    }

    @Test
    fun exportVerifyAndRestoreOnFreshDeviceDbRestoresAllBranchesAttachmentsPinsWithoutSecrets() = runBlocking {
        val src = seedSource()
        val outDir = File(context.cacheDir, "backup-out-${UUID.randomUUID()}").apply { mkdirs() }
        val backupFile = File(outDir, "portable.dalyoko")
        var freshDb: AppDatabase? = null
        val freshName = "backup-fresh-device-${UUID.randomUUID()}.db"
        try {
            val engine = DalyokoBackupEngine(src.db, context)
            val exp = engine.exportBackup(backupFile)
            assertTrue("导出失败：${exp.error}", exp.ok)
            assertTrue(backupFile.isFile && backupFile.length() > 0L)
            assertEquals(2, exp.conversationCount)

            // Never export API keys / secrets: decompress EVERY zip entry and scan.
            val secretCanary = "sk-synthetic-CANARY-NEVER-EXPORT-987654321"
            context.getSharedPreferences("backup_secret_canary_check", Context.MODE_PRIVATE)
                .edit().putString("api_key", secretCanary).commit()
            ZipInputStream(backupFile.inputStream().buffered()).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    assertFalse("备份包不得包含 keystore/shared_prefs/api_key 文件条目：${entry.name}",
                        entry.name.contains("shared_prefs") || entry.name.contains("keystore") || entry.name.contains("api_key"))
                    val bytes = zin.readBytes()
                    assertFalse("任何解压后的条目内容都不得包含密钥哨兵（${entry.name}）",
                        String(bytes, Charsets.ISO_8859_1).contains(secretCanary) || String(bytes, Charsets.UTF_8).contains(secretCanary))
                    entry = zin.nextEntry
                }
            }
            context.getSharedPreferences("backup_secret_canary_check", Context.MODE_PRIVATE).edit().clear().commit()

            val verify = engine.verifyBackup(backupFile)
            assertTrue("自检备份包应通过：${verify.reason}", verify.ok)
            assertEquals(2, verify.conversationCount)
            assertEquals(8, verify.messageCount)
            assertEquals(2, verify.attachmentCount)
            assertTrue(verify.checksumVerifiedEntries >= 5)

            // Fresh device: brand-new never-opened DB file, empty database.
            freshDb = AppDatabase.build(context, freshName)
            assertEquals(0, freshDb.conversationDao().getAll().size)
            val restore = engine.restoreBackupIntoTarget(backupFile, freshDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertTrue("恢复到新库失败：${restore.reason}", restore.ok)
            assertEquals(2, restore.importedConversations)
            assertEquals(2, restore.restoredAttachments)

            assertEquals(2, freshDb.conversationDao().getAll().size)
            val srcAllOne = src.db.messageDao().getByConversation("bc-one")
            val dstAllOne = freshDb.messageDao().getByConversation("bc-one")
            assertEquals("全部历史分支节点都必须恢复，不能只恢复当前叶", srcAllOne.size, dstAllOne.size)
            for (m in srcAllOne) {
                val copy = freshDb.messageDao().get(m.id)!!
                assertEquals(m.content, copy.content)
                assertEquals(m.parentId, copy.parentId)
                assertEquals(m.role, copy.role)
            }
            assertEquals("a2b", freshDb.conversationDao().get("bc-one")!!.currentLeafId)
            assertEquals(
                reconstructPath(srcAllOne, "a2b").map { it.id },
                reconstructPath(dstAllOne, "a2b").map { it.id },
            )
            assertEquals(2, freshDb.contextPinDao().getByConversation("bc-one").size)
            assertTrue(freshDb.contextReferenceDao().getByConversation("bc-one").any { it.targetId == "a2a" })

            // Simulate brand-new phone where source device files no longer exist: restored attachments must live on target paths.
            src.attFiles.forEach { it.delete() }
            val restoredAtts = freshDb.attachmentDao().getByConversation("bc-one")
            assertEquals(2, restoredAtts.size)
            for (ra in restoredAtts) {
                val rf = File(ra.localPath!!)
                assertTrue("恢复后的附件文件必须存在于新设备本地：${ra.localPath}", rf.isFile)
                assertEquals(ra.sizeBytes, rf.length())
            }
            assertTrue(restoredAtts.all { File(it.localPath!!).readBytes().size == it.sizeBytes.toInt() })

            // Second mode: independent copy into a DB that ALREADY has original conversations -> no collisions, originals untouched.
            val independent = engine.restoreBackupIntoTarget(backupFile, freshDb, RestoreMode.INDEPENDENT_COPY)
            assertTrue(independent.ok)
            assertEquals(4, freshDb.conversationDao().getAll().size)
            assertEquals(srcAllOne.size, dstAllOne.size)
            assertEquals("分支B独有剧情答案（当前叶）", freshDb.messageDao().get("a2b")!!.content)
        } finally {
            freshDb?.close()
            context.deleteDatabase(freshName)
            cleanupSource(src)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun tamperedMessageEntryOrAttachmentBlobFailsChecksumBeforeTouchingTargetDb() = runBlocking {
        val src = seedSource()
        val dir = File(context.cacheDir, "backup-tamper-${UUID.randomUUID()}").apply { mkdirs() }
        val good = File(dir, "good.dalyoko")
        val freshName = "tamper-target-${UUID.randomUUID()}.db"
        var freshDb: AppDatabase? = null
        try {
            val engine = DalyokoBackupEngine(src.db, context)
            assertTrue(engine.exportBackup(good).ok)
            freshDb = AppDatabase.build(context, freshName)

            fun tamperZip(modify: (MutableMap<String, ByteArray>) -> Unit): File {
                val entries = LinkedHashMap<String, ByteArray>()
                ZipInputStream(good.inputStream().buffered()).use { zin ->
                    var e = zin.nextEntry
                    while (e != null) {
                        entries[e.name] = zin.readBytes()
                        e = zin.nextEntry
                    }
                }
                modify(entries)
                val out = File(dir, "tampered-${UUID.randomUUID()}.dalyoko")
                ZipOutputStream(out.outputStream().buffered()).use { zos ->
                    for ((name, bytes) in entries) {
                        zos.putNextEntry(ZipEntry(name))
                        zos.write(bytes)
                        zos.closeEntry()
                    }
                }
                return out
            }

            val badMsg = tamperZip { entries ->
                val key = entries.keys.first { it.contains("messages") && it.endsWith(".json") }
                entries[key] = entries[key]!!.map { if (it == '原'.code.toByte()) '篡'.code.toByte() else it }.toByteArray()
            }
            assertFalse(engine.verifyBackup(badMsg).ok)
            val r1 = engine.restoreBackupIntoTarget(badMsg, freshDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertFalse(r1.ok)
            assertEquals("篡改备份校验失败时绝不能往目标库写入任何会话", 0, freshDb.conversationDao().getAll().size)

            val badBlob = tamperZip { entries ->
                val blobKey = entries.keys.first { it.startsWith("blobs/") }
                val b = entries[blobKey]!!.clone()
                b[0] = (b[0] + 1).toByte()
                entries[blobKey] = b
            }
            assertFalse(engine.verifyBackup(badBlob).ok)
            val r2 = engine.restoreBackupIntoTarget(badBlob, freshDb, RestoreMode.INDEPENDENT_COPY)
            assertFalse(r2.ok)
            assertEquals(0, freshDb.conversationDao().getAll().size)

            val missingEntry = tamperZip { entries ->
                val blobKey = entries.keys.first { it.startsWith("blobs/") }
                entries.remove(blobKey)
            }
            assertFalse("缺失 blob 条目必须被完整性校验拒绝", engine.verifyBackup(missingEntry).ok)
        } finally {
            freshDb?.close()
            context.deleteDatabase(freshName)
            cleanupSource(src)
            dir.deleteRecursively()
        }
    }

    @Test
    fun storageFullMidwayBackupPreservesOriginalDbAndPreviousGoodBackup() = runBlocking {
        val src = seedSource()
        val dir = File(context.cacheDir, "backup-diskfull-${UUID.randomUUID()}").apply { mkdirs() }
        val target = File(dir, "existing-good-backup.dalyoko")
        val freshTarget = File(dir, "never-created-backup.dalyoko")
        try {
            val engine = DalyokoBackupEngine(src.db, context)
            assertTrue(engine.exportBackup(target).ok)
            val oldSha = sha256Hex(target.readBytes())

            val r1 = runCatching { engine.exportBackup(target, simulateQuotaBytes = 600L) }
            assertTrue("模拟空间不足时必须中止并报告失败", r1.isFailure || r1.getOrNull()?.ok == false)
            assertTrue("旧备份文件必须保持字节完全不变", sha256Hex(target.readBytes()) == oldSha)
            assertTrue("不得残留半成品临时文件", dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            val r2 = runCatching { engine.exportBackup(freshTarget, simulateQuotaBytes = 600L) }
            assertTrue(r2.isFailure || r2.getOrNull()?.ok == false)
            assertFalse("全新目标路径在导出失败时不得留下半成品 .dalyoko", freshTarget.exists())

            assertEquals(2, src.db.conversationDao().getAll().size)
            assertEquals(6, src.db.messageDao().getByConversation("bc-one").size)
        } finally {
            cleanupSource(src)
            dir.deleteRecursively()
        }
    }

    @Test
    fun subsetExportRestoresOnlySelectedConversations() = runBlocking {
        val src = seedSource()
        val dir = File(context.cacheDir, "backup-subset-${UUID.randomUUID()}").apply { mkdirs() }
        val subsetFile = File(dir, "subset-bc-two.dalyoko")
        val targetName = "subset-target-${UUID.randomUUID()}.db"
        var targetDb: AppDatabase? = null
        try {
            val engine = DalyokoBackupEngine(src.db, context)
            val exp = engine.exportBackup(subsetFile, conversationIds = setOf("bc-two"))
            assertTrue("子集导出失败：${exp.error}", exp.ok)
            assertEquals(1, exp.conversationCount)
            val verify = engine.verifyBackup(subsetFile)
            assertTrue(verify.ok)
            assertEquals(1, verify.conversationCount)
            assertEquals(2, verify.messageCount)

            targetDb = AppDatabase.build(context, targetName)
            val r = engine.restoreBackupIntoTarget(subsetFile, targetDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertTrue("子集恢复失败：${r.reason}", r.ok)
            assertEquals(1, targetDb.conversationDao().getAll().size)
            assertEquals("第二个会话", targetDb.conversationDao().get("bc-two")!!.title)
            assertEquals("第二会话助手回答", targetDb.messageDao().get("t2a")!!.content)
            assertEquals("未选中的会话绝不能混入子集备份恢复结果", null, targetDb.messageDao().get("u1"))
        } finally {
            targetDb?.close()
            context.deleteDatabase(targetName)
            cleanupSource(src)
            dir.deleteRecursively()
        }
    }
}
