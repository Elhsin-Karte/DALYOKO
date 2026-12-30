package com.example.dalyoko.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.*
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveCGreenGuardsTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun writeFile(dir: File, rel: String, bytes: ByteArray): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    private fun writeFile(dir: File, rel: String, content: String): File =
        writeFile(dir, rel, content.toByteArray(Charsets.UTF_8))

    @Test
    fun externalResultFieldsAndPartialPreferenceFailureKeepActivatedWorkspaceAndAttachments(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "wcg-pref-$tag").apply { mkdirs() }
        val srcDb = newDb()
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val envAFiles = File(work, "devA/files")
            val envBFiles = File(work, "devB/files")
            val wsA = File(envAFiles, "workspace")
            writeFile(wsA, "probe.txt", "pref-test-probe".toByteArray())
            val abytes = "external-attachment-payload".toByteArray()
            val af = writeFile(envAFiles, "chat-files/$tag/a.pdf", abytes)
            srcDb.conversationDao().insert(ConversationEntity("cp", "偏好失败会话", null, "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "cp", null, MessageRoles.USER, "附件消息", createdAt = 1L))
            srcDb.attachmentDao().insert(AttachmentEntity("attP", "cp", "m1", "fp", "a.pdf", "application/pdf", af.length(), af.absolutePath, createdAt = 1L))
            val zip = File(work, "full.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context).ok)

            FullMigrationEngine.preferenceRestoreOverrideForTest = { _, _ -> throw java.io.IOException("injected pref write failure") }
            val r = try {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dstDb, envBFiles, settings, applyPreferences = true)
            } finally {
                FullMigrationEngine.preferenceRestoreOverrideForTest = null
            }
            assertEquals("部分偏好失败应返回 PARTIAL_PREFERENCES_FAILED，实际 ${r.reason}", FullMigrationStatus.PARTIAL_PREFERENCES_FAILED, r.status)
            assertTrue(r.databaseAndWorkspaceRestored)
            assertFalse(r.ok)
            assertEquals(1, r.externalFileCount)
            assertEquals(1, r.tableCount.let { srcDb.attachmentDao().getByConversation("cp").size })
            assertEquals("pref-test-probe", File(envBFiles, "workspace/probe.txt").readText())
            val restored = dstDb.attachmentDao().getByConversation("cp").single()
            assertNotNull(restored.localPath)
            assertArrayEquals(abytes, File(restored.localPath!!).readBytes())

            // retryFullMigrationPreferences must not touch DB or files; after retry attachment bytes unchanged
            val retry = FullMigrationEngine.retryFullMigrationPreferences(zip, dstDb, settings)
            assertTrue("偏好重试应成功：${retry.reason}", retry.ok)
            assertArrayEquals(abytes, File(restored.localPath!!).readBytes())
            assertEquals("pref-test-probe", File(envBFiles, "workspace/probe.txt").readText())
            Unit
        } finally {
            FullMigrationEngine.preferenceRestoreOverrideForTest = null
            srcDb.close()
            dstDb.close()
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun existingDifferentExternalFileAtDestinationIsNeverOverwritten(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "wcg-coll-$tag").apply { mkdirs() }
        val srcDb = newDb()
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val envAFiles = File(work, "devA/files")
            val envBFiles = File(work, "devB/files")
            val wsA = File(envAFiles, "workspace")
            val wsB = File(envBFiles, "workspace")
            writeFile(wsA, "w.txt", "w".toByteArray())
            val origBytes = "ORIGINAL_MIGRATED_BYTES".toByteArray()
            val af = writeFile(envAFiles, "chat-files/$tag/collide.bin", origBytes)
            srcDb.conversationDao().insert(ConversationEntity("cc", "冲突会话", null, "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "cc", null, MessageRoles.USER, "附件消息", createdAt = 1L))
            srcDb.attachmentDao().insert(AttachmentEntity("attC", "cc", "m1", "fc", "collide.bin", "application/octet-stream", af.length(), af.absolutePath, createdAt = 1L))
            val zip = File(work, "full.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context).ok)

            var entryRel: String? = null
            ZipFile(zip).use { z ->
                val m = Json.parseToJsonElement(z.getInputStream(z.getEntry("full_migration_manifest.json")).use { it.readBytes() }.toString(Charsets.UTF_8)).jsonObject
                entryRel = m["externalFiles"]!!.jsonArray[0].jsonObject["path"]!!.jsonPrimitive.content
            }
            assertNotNull(entryRel)
            val preExisting = writeFile(envBFiles, entryRel!!, "PREEXISTING_UNRELATED_DEVICE_B_BYTES".toByteArray())
            val preSha = preExisting.readBytes().contentHashCode()

            val r = FullMigrationEngine.restoreFullMigration(zip, dstDb, wsB, settings, applyPreferences = false, targetExternalFilesDir = envBFiles)
            assertTrue("目标同名不同内容文件存在时不应失败，应改用非冲突名称：${r.reason}", r.ok)
            assertEquals("目标设备原有不同内容文件绝不能被覆盖", preSha, File(preExisting.absolutePath).readBytes().contentHashCode())
            assertEquals("PREEXISTING_UNRELATED_DEVICE_B_BYTES", preExisting.readText())

            val restored = dstDb.attachmentDao().getByConversation("cc").single()
            assertNotNull(restored.localPath)
            val restoredFile = File(restored.localPath!!)
            assertTrue(restoredFile.canonicalPath != preExisting.canonicalPath)
            assertArrayEquals(origBytes, restoredFile.readBytes())
            Unit
        } finally {
            srcDb.close()
            dstDb.close()
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun externalFilesEntryOutsideAllowedRootsIsRejected(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "wcg-root-$tag").apply { mkdirs() }
        val srcDb = newDb()
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val envAFiles = File(work, "devA/files")
            val wsA = File(envAFiles, "workspace")
            writeFile(wsA, "w.txt", "w".toByteArray())
            val af = writeFile(envAFiles, "chat-files/$tag/a.bin", "abc".toByteArray())
            srcDb.conversationDao().insert(ConversationEntity("cr", "根校验会话", null, "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "cr", null, MessageRoles.USER, "附件消息", createdAt = 1L))
            srcDb.attachmentDao().insert(AttachmentEntity("attR", "cr", "m1", "fr", "a.bin", "application/octet-stream", af.length(), af.absolutePath, createdAt = 1L))
            val orig = File(work, "orig.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(orig, srcDb, wsA, settings, context).ok)

            val bad = File(work, "badroot.zip")
            ZipFile(orig).use { zin ->
                val oldRel = Json.parseToJsonElement(zin.getInputStream(zin.getEntry("full_migration_manifest.json")).use { it.readBytes() }.toString(Charsets.UTF_8))
                    .jsonObject["externalFiles"]!!.jsonArray[0].jsonObject["path"]!!.jsonPrimitive.content
                val newRel = "workspace/hijack.txt"
                ZipOutputStream(bad.outputStream().buffered()).use { zout ->
                    val en = zin.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        val name = when (e.name) {
                            "external_files/$oldRel" -> "external_files/$newRel"
                            else -> e.name
                        }
                        val bytes = if (e.name == "full_migration_manifest.json") {
                            val obj = Json.parseToJsonElement(zin.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)).jsonObject
                            val arr = obj["externalFiles"]!!.jsonArray.mapIndexed { idx, el ->
                                if (idx == 0) JsonObject(el.jsonObject + ("path" to JsonPrimitive(newRel))) else el
                            }
                            JsonObject(obj + ("externalFiles" to JsonArray(arr))).toString().toByteArray(Charsets.UTF_8)
                        } else {
                            zin.getInputStream(e).use { it.readBytes() }
                        }
                        zout.putNextEntry(java.util.zip.ZipEntry(name))
                        zout.write(bytes)
                        zout.closeEntry()
                    }
                }
            }
            val v = FullMigrationEngine.verifyFullMigration(bad, dstDb)
            assertFalse("externalFiles 指向 workspace/ 等非附件根目录必须被拒绝：${v.reason}", v.ok)
            val r = FullMigrationEngine.restoreFullMigration(bad, dstDb, File(work, "ws-dst"), settings, applyPreferences = false, targetExternalFilesDir = File(work, "dstFiles"))
            assertFalse("非法 externalFiles 路径恢复也必须拒绝", r.ok)
            assertFalse("目标工作区绝不能被 externalFiles 条目写入", File(work, "dstFiles/workspace/hijack.txt").exists())
            Unit
        } finally {
            srcDb.close()
            dstDb.close()
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun restoreRollbackOnDbFailureAlsoCleansCreatedExternalFiles(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "wcg-rb-$tag").apply { mkdirs() }
        val srcDb = newDb()
        val dstDb = newDb()
        val settings = SettingsStore(context)
        try {
            val envAFiles = File(work, "devA/files")
            val wsA = File(envAFiles, "workspace")
            writeFile(wsA, "w.txt", "w".toByteArray())
            val af = writeFile(envAFiles, "chat-files/$tag/rb.bin", "ROLLBACK_EXTERNAL_BYTES".toByteArray())
            srcDb.conversationDao().insert(ConversationEntity("cb", "回滚会话", null, "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "cb", null, MessageRoles.USER, "附件消息", createdAt = 1L))
            srcDb.attachmentDao().insert(AttachmentEntity("attB", "cb", "m1", "fb", "rb.bin", "application/octet-stream", af.length(), af.absolutePath, createdAt = 1L))
            val zip = File(work, "full.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context).ok)

            val dstFiles = File(work, "devB/files")
            val wsB = File(dstFiles, "workspace")
            FullMigrationEngine.beforeDbCommitHookForTest = { throw IllegalStateException("injected db commit failure") }
            val r = try {
                FullMigrationEngine.restoreFullMigration(zip, dstDb, wsB, settings, applyPreferences = false, targetExternalFilesDir = dstFiles)
            } finally {
                FullMigrationEngine.beforeDbCommitHookForTest = null
            }
            assertFalse("注入 DB 提交失败时恢复必须失败：${r.reason}", r.ok)
            assertEquals(0L, dstDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM attachments").use { if (it.moveToFirst()) it.getLong(0) else -1L })
            assertFalse("回滚不得留下迁移的 probe 工作区文件", File(wsB, "w.txt").exists())
            val leftoverAtts = File(dstFiles, "chat-files").walkTopDown().filter { it.isFile }.toList()
            assertTrue("回滚后不应残留本次迁移创建的聊天附件文件：$leftoverAtts", leftoverAtts.isEmpty())
            assertTrue("回滚后不应留下外部暂存目录", dstFiles.listFiles().orEmpty().none { it.name.startsWith(".ext-restore-staging-") })
            Unit
        } finally {
            FullMigrationEngine.beforeDbCommitHookForTest = null
            srcDb.close()
            dstDb.close()
            work.deleteRecursively()
        }
        Unit
    }
}
