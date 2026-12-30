package com.example.dalyoko.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveCExistingApiRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun countRows(db: AppDatabase, table: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM \"$table\"").use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        }

    private fun writeFile(dir: File, rel: String, bytes: ByteArray): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    private fun writeFile(dir: File, rel: String, content: String): File =
        writeFile(dir, rel, content.toByteArray(Charsets.UTF_8))

    private fun rebuildZipWithTransform(src: File, dst: File, drop: Set<String>, replace: Map<String, ByteArray>, rename: Map<String, String> = emptyMap()) {
        ZipFile(src).use { zin ->
            ZipOutputStream(dst.outputStream().buffered()).use { zout ->
                val entries = zin.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.name in drop) continue
                    val targetName = rename[e.name] ?: e.name
                    val bytes = if (replace.containsKey(e.name)) {
                        replace.getValue(e.name)
                    } else {
                        zin.getInputStream(e).use { ins -> ins.readBytes() }
                    }
                    zout.putNextEntry(java.util.zip.ZipEntry(targetName))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
        }
    }

    @Test
    fun n21ChatAndImportAttachmentBinariesSurviveSourceDeletionAndRemap(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val envA = File(context.cacheDir, "n21-devA-$tag")
        val envB = File(context.cacheDir, "n21-devB-$tag")
        val transferDir = File(context.cacheDir, "n21-transfer-$tag").apply { mkdirs() }
        val zip = File(transferDir, "full.dalyoko-full.zip")
        val srcDb = newDb()
        var dstDb: AppDatabase? = null
        try {
            val filesA = File(envA, "files")
            val wsA = File(filesA, "workspace")
            writeFile(wsA, "probe.txt", "DALYOKO MIGRATION TEST".toByteArray())
            val chatBytes = ("CHAT_PDF_BYTES_$tag|".repeat(64)).toByteArray(Charsets.UTF_8)
            val impBytes = ("IMPORTED_DEEPSEEK_$tag|".repeat(40)).toByteArray(Charsets.UTF_8)
            val chatFile = writeFile(filesA, "chat-files/conv1/$tag-chatA.pdf", chatBytes)
            val impFile = writeFile(filesA, "imports/convImp/$tag/impB.txt", impBytes)

            srcDb.conversationDao().insert(ConversationEntity("c1", "设备A会话", "m1", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "c1", null, MessageRoles.USER, "查看附件", createdAt = 1L))
            srcDb.attachmentDao().insert(
                AttachmentEntity("att-chat-1", "c1", "m1", "fs1", "实验报告1.pdf", "application/pdf", chatFile.length(), chatFile.absolutePath, createdAt = 1L),
            )
            srcDb.attachmentDao().insert(
                AttachmentEntity("att-imp-1", "c1", "m1", "fs2", "导入讲义讲义讲义.txt", "text/plain", impFile.length(), impFile.absolutePath, createdAt = 2L),
            )
            val settings = SettingsStore(context)
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context)
            assertTrue("源端导出完整迁移包应成功：${exp.reason}", exp.ok)
            srcDb.close()

            // Simulate moving to device B and wiping device A completely before any restore runs
            assertTrue("前置条件：删除源设备 A 目录", envA.deleteRecursively())
            assertFalse(chatFile.exists())
            assertFalse(impFile.exists())

            val dst = newDb()
            dstDb = dst
            val wsB = File(envB, "files/workspace")
            val r = FullMigrationEngine.restoreFullMigration(zip, dst, wsB, settings, applyPreferences = false)
            assertTrue("空白设备 B 恢复完整迁移应成功：${r.reason}", r.ok)

            val atts = dst.attachmentDao().getByConversation("c1")
            assertEquals(2, atts.size)
            val aRow = atts.first { it.fileName == "实验报告1.pdf" }
            val bRow = atts.first { it.fileName == "导入讲义讲义讲义.txt" }

            assertNotNull(aRow.localPath)
            val aNew = File(aRow.localPath!!)
            assertTrue("迁移后设备 B 聊天附件原文件必须存在（不能指向已删除源路径 $aNew）", aNew.isFile)
            assertTrue("设备 B 附件必须落在新环境目录内：${aNew.canonicalPath}", aNew.canonicalPath.startsWith(envB.canonicalPath + File.separator))
            assertArrayEquals("聊天附件字节必须与原设备逐项一致", chatBytes, aNew.readBytes())

            assertNotNull(bRow.localPath)
            val bNew = File(bRow.localPath!!)
            assertTrue("迁移后设备 B 导入附件原文件必须存在（$bNew）", bNew.isFile)
            assertTrue(bNew.canonicalPath.startsWith(envB.canonicalPath + File.separator))
            assertArrayEquals("导入附件字节必须与原设备逐项一致", impBytes, bNew.readBytes())

            assertEquals("DALYOKO MIGRATION TEST", File(wsB, "probe.txt").readText())
            Unit
        } finally {
            runCatching { dstDb?.close() }
            runCatching { srcDb.close() }
            envA.deleteRecursively()
            envB.deleteRecursively()
            transferDir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n21SnapshotDraftAndScheduledReferencesRemappedToReadableFiles(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val envA = File(context.cacheDir, "n21r-devA-$tag")
        val envB = File(context.cacheDir, "n21r-devB-$tag")
        val transferDir = File(context.cacheDir, "n21r-transfer-$tag").apply { mkdirs() }
        val zip = File(transferDir, "full.dalyoko-full.zip")
        val srcDb = newDb()
        val c = AppContainer(context, srcDb)
        var dstDb: AppDatabase? = null
        try {
            c.recovered.await()
            val filesA = File(envA, "files")
            val wsA = File(filesA, "workspace")
            writeFile(wsA, "ws.txt", "workspace-ok")
            val qBytes = ("QUEUED_DOC_$tag|".repeat(50)).toByteArray(Charsets.UTF_8)
            val sBytes = ("SCHEDULED_DOC_$tag|".repeat(60)).toByteArray(Charsets.UTF_8)
            val qFile = writeFile(filesA, "queued-drafts/$tag/qdoc.pdf", qBytes)
            val sFile = writeFile(filesA, "scheduled-drafts/batch-$tag/sdoc.pdf", sBytes)

            srcDb.conversationDao().insert(ConversationEntity("c2", "队列与调度会话", "m0", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m0", "c2", null, MessageRoles.USER, "基准", createdAt = 1L))
            val attQ = AttachmentEntity(
                "attQ", "c2", "m0", "fsQ", "排队报告.pdf", "application/pdf", qFile.length(), qFile.absolutePath, createdAt = 1L,
            )
            srcDb.attachmentDao().insert(attQ)
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = "c2", draftText = "排队附件消息", draftAttachments = listOf(attQ),
                model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = "m0",
            )
            srcDb.persistentDraftDao().upsert(
                PersistentDraftEntity("c2", "草稿正文", PersistentDraftStore.serializeStaged(listOf(attQ)), "m0", System.currentTimeMillis()),
            )
            val refsJson = buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive("attS"))
                    put("fileName", JsonPrimitive("定时报告.pdf"))
                    put("localPath", JsonPrimitive(sFile.absolutePath))
                    put("sizeBytes", JsonPrimitive(sFile.length()))
                    put("isImage", JsonPrimitive(false))
                    put("mimeType", JsonPrimitive("application/pdf"))
                })
            }.toString()
            val task = c.persistentTaskScheduler.enqueue(
                conversationId = "c2", draftText = "定时分析", title = "定时分析", attachmentRefsJson = refsJson,
                branchLeafId = "m0", providerProfileId = DEEPSEEK_PROFILE_ID,
                model = "deepseek-chat", permissionMode = "chat", snapshotId = snap.id, initialState = ScheduleStates.PENDING_CONFIRM,
            )
            val settings = SettingsStore(context)
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context)
            assertTrue("导出应成功：${exp.reason}", exp.ok)
            c.appScope.cancel()
            srcDb.close()
            assertTrue(envA.deleteRecursively())

            val dst = newDb()
            dstDb = dst
            val wsB = File(envB, "files/workspace")
            val r = FullMigrationEngine.restoreFullMigration(zip, dst, wsB, settings, applyPreferences = false)
            assertTrue("恢复应成功：${r.reason}", r.ok)

            val restSnap = dst.sendSnapshotDao().get(snap.id)!!
            val stamps = decodeAttachmentStampsOrThrow(restSnap.attachmentManifestJson)
            assertEquals(1, stamps.size)
            val stPath = stamps[0].localPath
            assertNotNull("快照清单附件 localPath 不应为空", stPath)
            val stFile = File(stPath!!)
            assertTrue("恢复后快照附件原文件必须存在（不能指向已删除源设备路径 $stPath）", stFile.isFile)
            assertEquals(stamps[0].sizeBytes, stFile.length())
            assertEquals(sha256Hex(stFile), stamps[0].sha256)
            assertArrayEquals(qBytes, stFile.readBytes())

            val restDraft = dst.persistentDraftDao().get("c2")!!
            val ds = PersistentDraftStore.deserializeStagedDetailed(restDraft.stagedJson)
            assertFalse("暂存草稿 JSON 不应判为损坏", ds.corrupt)
            assertTrue("排队草稿附件在目标设备必须可读取，不能丢失：missing=${ds.missingNames}", ds.missingNames.isEmpty())
            assertEquals(1, ds.available.size)
            val draftFile = File(ds.available[0].localPath!!)
            assertTrue(draftFile.isFile)
            assertArrayEquals(qBytes, draftFile.readBytes())
            assertEquals("同一物理文件在 attachments/快照清单/草稿中应去重映射到同一目标文件", stFile.canonicalPath, draftFile.canonicalPath)

            val restTask = dst.scheduledTaskDao().get(task.id)!!
            val parsedRefs = ScheduledTaskPayloadCodec.parseAttachmentRefsStrict(restTask.attachmentRefsJson)
            assertEquals(1, parsedRefs.size)
            val dc = parsedRefs[0] as ScheduledAttachmentSpec.DurableCopy
            val df = File(dc.localPath)
            assertTrue("定时任务持久副本原文件必须存在（$df）", df.isFile)
            assertEquals(dc.sizeBytes, df.length())
            assertArrayEquals(sBytes, df.readBytes())
            val expectedSchedRoot = File(wsB.parentFile, "scheduled-drafts").canonicalPath + File.separator
            assertTrue("定时任务持久副本必须落在目标环境 scheduled-drafts 根下以通过执行守卫：${df.canonicalPath}", df.canonicalPath.startsWith(expectedSchedRoot))
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            runCatching { dstDb?.close() }
            runCatching { srcDb.close() }
            envA.deleteRecursively()
            envB.deleteRecursively()
            transferDir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n21MissingOrTamperedExternalBinaryFailsVerifyAndRestore(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "n21bad-$tag").apply { mkdirs() }
        val envA = File(work, "devA")
        val filesA = File(envA, "files")
        val wsA = File(filesA, "workspace")
        val srcDb = newDb()
        val dstDb = newDb()
        try {
            val bytes = ("IMPORTANT_BINARY_$tag|".repeat(100)).toByteArray(Charsets.UTF_8)
            val af = writeFile(filesA, "chat-files/c3/$tag-bin.dat", bytes)
            writeFile(wsA, "keep.txt", "ws-keep")
            srcDb.conversationDao().insert(ConversationEntity("c3", "坏包校验会话", "m3", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m3", "c3", null, MessageRoles.USER, "附件消息", createdAt = 1L))
            srcDb.attachmentDao().insert(AttachmentEntity("attB3", "c3", "m3", "fsB3", "bin.dat", "application/octet-stream", af.length(), af.absolutePath, createdAt = 1L))
            val settings = SettingsStore(context)
            val origZip = File(work, "orig.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(origZip, srcDb, wsA, settings, context).ok)

            var extEntry: String? = null
            ZipFile(origZip).use { z ->
                val en = z.entries()
                while (en.hasMoreElements()) {
                    val n = en.nextElement().name
                    if (n.startsWith("external_files/") && !n.endsWith("/")) { extEntry = n; break }
                }
            }
            assertNotNull("完整迁移包 ZIP 必须包含 external_files/ 外部附件原文件条目（当前未打包任何外部附件二进制）", extEntry)
            val entryName = extEntry!!

            val missingZip = File(work, "missing.zip")
            rebuildZipWithTransform(origZip, missingZip, setOf(entryName), emptyMap())
            val corruptBytes = bytes.clone()
            corruptBytes[corruptBytes.size / 2] = (corruptBytes[corruptBytes.size / 2].toInt() xor 0xFF).toByte()
            val corruptZip = File(work, "corrupt.zip")
            rebuildZipWithTransform(origZip, corruptZip, emptySet(), mapOf(entryName to corruptBytes))

            assertFalse("缺少外部附件条目的迁移包 verifyFullMigration 必须拒绝", FullMigrationEngine.verifyFullMigration(missingZip, dstDb).ok)
            assertFalse("外部附件字节被篡改（等长）的迁移包 verifyFullMigration 必须拒绝", FullMigrationEngine.verifyFullMigration(corruptZip, dstDb).ok)

            val wsM = File(work, "ws-missing")
            val rm = FullMigrationEngine.restoreFullMigration(missingZip, dstDb, wsM, settings, applyPreferences = false)
            assertFalse("缺少必要附件文件的恢复必须明确失败并报告缺失：${rm.reason}", rm.ok)
            assertEquals("恢复校验失败时目标库不得写入任何行", 0L, countRows(dstDb, "attachments"))
            assertEquals(0L, countRows(dstDb, "conversations"))
            assertFalse("恢复校验失败时不得写入目标工作区文件", File(wsM, "keep.txt").exists())

            val wsC = File(work, "ws-corrupt")
            val rc = FullMigrationEngine.restoreFullMigration(corruptZip, dstDb, wsC, settings, applyPreferences = false)
            assertFalse("附件字节损坏的恢复必须失败：${rc.reason}", rc.ok)
            assertEquals(0L, countRows(dstDb, "attachments"))
            assertFalse(File(wsC, "keep.txt").exists())
            Unit
        } finally {
            srcDb.close()
            dstDb.close()
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n22RealRestoreActivatesDefaultWorkspaceForAgentToolsAndReexport(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val defaultWs = File(context.filesDir, "workspace")
        val defaultWsBackup = File(context.cacheDir, "ws-pre-backup-$tag")
        val defaultWsExisted = defaultWs.isDirectory
        if (defaultWsExisted) defaultWs.copyRecursively(defaultWsBackup, overwrite = true)
        val work = File(context.cacheDir, "n22-work-$tag").apply { mkdirs() }
        val srcDb = newDb()
        var dstDb: AppDatabase? = null
        var dst2Db: AppDatabase? = null
        try {
            if (defaultWs.exists()) defaultWs.deleteRecursively()
            assertTrue(defaultWs.mkdirs())
            // Target device has stale decoy file with same name as a migrated file
            File(defaultWs, "analysis.txt").writeText("OLD_STALE_TARGET_ANALYSIS")

            val wsSrc = File(work, "src-ws")
            File(wsSrc, "nested").mkdirs()
            File(wsSrc, "probe.txt").writeText("DALYOKO MIGRATION TEST")
            File(wsSrc, "analysis.txt").writeText("NEW_MIGRATED_ANALYSIS")
            File(wsSrc, "nested/keep.md").writeText("nested-keep")
            srcDb.conversationDao().insert(ConversationEntity("c22", "N22会话", null, "deepseek-chat", 1L, 1L))

            val settings = SettingsStore(context)
            val zip = File(work, "full.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context).ok)

            val targetDb = newDb()
            dstDb = targetDb
            val r = FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, targetDb, context.filesDir, settings, applyPreferences = false)

            assertTrue("完整迁移恢复应成功：${r.reason}", r.ok)
            val listOut = FileListTool().execute("""{"path":"."}""")
            assertTrue("恢复后默认 Agent 文件工具 files_list 必须能看到 probe.txt，实际输出：$listOut", listOut.contains("probe.txt"))
            val readOut = FileReadTool().execute("""{"path":"probe.txt"}""")
            assertTrue("默认文件工具 files_read 必须读到迁移内容：$readOut", readOut.contains("DALYOKO MIGRATION TEST"))
            assertEquals("NEW_MIGRATED_ANALYSIS", File(defaultWs, "analysis.txt").readText())
            assertTrue("默认 Agent 文件工具目录不得残留旧目标工作区的陈旧内容混淆", !File(defaultWs, "stale-only.txt").exists())

            val writeOut = FileWriteTool().execute("""{"path":"probe.txt","content":"DALYOKO MIGRATION TEST v2"}""")
            assertTrue("files_write 修改默认工作区文件应成功：$writeOut", writeOut.contains("probe.txt"))
            assertTrue(File(defaultWs, "probe.txt").readText().contains("v2"))

            // Re-export from formalWorkspaceDir (filesDir/workspace) and restore into a fresh environment C
            val zip2 = File(work, "reexport.zip")
            val exp2 = FullMigrationEngine.exportFullMigration(zip2, targetDb, File(context.filesDir, "workspace"), settings, context)
            assertTrue("再次备份必须成功：${exp2.reason}", exp2.ok)
            val envC = File(work, "envC")
            val dst2 = newDb()
            dst2Db = dst2
            val wsC = File(envC, "files/workspace")
            val r2 = FullMigrationEngine.restoreFullMigration(zip2, dst2, wsC, settings, applyPreferences = false)
            assertTrue("再次恢复必须成功：${r2.reason}", r2.ok)
            assertEquals("DALYOKO MIGRATION TEST v2", File(wsC, "probe.txt").readText())
            assertEquals("nested-keep", File(wsC, "nested/keep.md").readText())
            assertEquals("NEW_MIGRATED_ANALYSIS", File(wsC, "analysis.txt").readText())
            Unit
        } finally {
            runCatching { dst2Db?.close() }
            runCatching { dstDb?.close() }
            runCatching { srcDb.close() }
            // Remove workspace-full-migrated-* dirs created by this test
            context.filesDir.listFiles()?.filter { it.name.startsWith("workspace-full-migrated-$tag") || it.name.startsWith("workspace-pre-migration-backup-") }?.forEach { it.deleteRecursively() }
            if (defaultWs.exists()) defaultWs.deleteRecursively()
            if (defaultWsExisted && defaultWsBackup.exists()) defaultWsBackup.renameTo(defaultWs)
            if (!defaultWsExisted) defaultWs.delete()
            defaultWsBackup.deleteRecursively()
            work.deleteRecursively()
        }
        Unit
    }
}
