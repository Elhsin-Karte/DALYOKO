package com.example.dalyoko.data.backup

import android.content.ContentValues
import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.RemoteFileScopeRegistry
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.harness.toRequestMessages
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V84BackupIntegrityInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256Hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class DbHandle(val db: AppDatabase, val name: String, val workDir: File)

    private fun newFileDb(prefix: String): DbHandle {
        val name = "$prefix-${UUID.randomUUID()}.db"
        val workDir = File(context.cacheDir, "$prefix-files-${UUID.randomUUID()}").apply { mkdirs() }
        return DbHandle(AppDatabase.build(context, name), name, workDir)
    }

    private fun cleanup(h: DbHandle) {
        runCatching { h.db.close() }
        context.deleteDatabase(h.name)
        h.workDir.deleteRecursively()
    }

    private suspend fun seedSimple(db: AppDatabase, cid: String, leaf: String = "a1") {
        db.conversationDao().insert(ConversationEntity(cid, "会话-$cid", leaf, "deepseek-flash", 1L, 2L))
        db.messageDao().insert(MessageEntity("u-$cid", cid, null, MessageRoles.USER, "提问-$cid", createdAt = 1L))
        db.messageDao().insert(MessageEntity(leaf, cid, "u-$cid", MessageRoles.ASSISTANT, "回答-$cid", createdAt = 2L))
    }

    private fun cursorCv(table: String, db: AppDatabase, id: String): ContentValues {
        val cv = ContentValues()
        db.openHelper.writableDatabase.query("SELECT * FROM $table WHERE id = ?", arrayOf(id)).use { c ->
            check(c.moveToFirst())
            for (i in 0 until c.getColumnCount()) {
                val k = c.getColumnName(i)
                when (c.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> cv.putNull(k)
                    android.database.Cursor.FIELD_TYPE_INTEGER -> cv.put(k, c.getLong(i))
                    android.database.Cursor.FIELD_TYPE_FLOAT -> cv.put(k, c.getDouble(i))
                    android.database.Cursor.FIELD_TYPE_BLOB -> cv.put(k, c.getBlob(i))
                    else -> cv.put(k, c.getString(i))
                }
            }
        }
        return cv
    }

    private fun rewriteZipUpdatingChecksums(src: File, dst: File, transform: (String, ByteArray) -> ByteArray) {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(src.inputStream().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name != "checksums.json") entries[e.name] = zin.readBytes()
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        val out = LinkedHashMap<String, ByteArray>()
        for ((k, v) in entries) out[k] = transform(k, v)
        val checks = JSONObject()
        for ((k, v) in out) checks.put(k, JSONObject().put("sha256", sha256Hex(v)).put("sizeBytes", v.size.toLong()))
        ZipOutputStream(dst.outputStream().buffered()).use { zip ->
            for ((k, v) in out) {
                zip.putNextEntry(ZipEntry(k))
                zip.write(v)
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("checksums.json"))
            zip.write(checks.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private fun readZipEntry(file: File, name: String): ByteArray? {
        ZipInputStream(file.inputStream().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == name) return zin.readBytes()
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        return null
    }

    @Test
    fun t56_1_threeMissingOutOf100MarkedPartialWith97of100AndQueryableMissingList() = runBlocking {
        val src = newFileDb("t56-1-src")
        var dst: DbHandle? = null
        val outDir = File(context.cacheDir, "t56-1-out-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            seedSimple(src.db, "c56", "m-leaf")
            val atts = ArrayList<AttachmentEntity>()
            for (i in 0 until 100) {
                val present = i < 97
                val f = File(src.workDir, "att-file-$i.bin")
                if (present) f.writeBytes(ByteArray(128 + i) { ((i * 31 + it) and 0xff).toByte() })
                atts += AttachmentEntity(
                    id = "att56-$i", conversationId = "c56", messageId = "m-leaf", fileId = "fid-$i",
                    fileName = "att-file-$i.bin", mimeType = "application/octet-stream",
                    sizeBytes = if (present) f.length() else 100L, localPath = f.absolutePath, createdAt = 100L + i,
                )
            }
            src.db.attachmentDao().insertAll(atts)

            val engine = DalyokoBackupEngine(src.db, context)
            val backup = File(outDir, "partial.dalyoko")
            val exp = engine.exportBackup(backup)
            assertTrue("导出本身应完成（部分备份也是合法产出）：${exp.error}", exp.ok)
            assertEquals(100, exp.coverage.totalRecords)
            assertEquals(97, exp.coverage.includedFiles)
            assertEquals(3, exp.coverage.missingLocalFiles)
            assertEquals(0, exp.coverage.remoteOnlyFiles)
            assertEquals(0, exp.coverage.unreadableFiles)
            assertEquals("有 3 个附件缺失时状态必须是 PARTIAL 而非 COMPLETE", BackupStatus.PARTIAL, exp.status)
            assertEquals(3, exp.missingAttachments.size)
            assertEquals(setOf("att56-97", "att56-98", "att56-99"), exp.missingAttachments.map { it.id }.toSet())

            val summary = formatAttachmentCoverageSummary(exp.conversationCount, 2, exp.coverage)
            assertTrue("摘要应明确写出 97/100：$summary", summary.contains("97/100"))
            assertTrue("摘要应明确说明 3 个附件缺失：$summary", summary.contains("3 个附件缺失"))
            assertTrue("摘要应提示备份仅保留历史记录：$summary", summary.contains("仅保留其历史记录"))

            val verify = engine.verifyBackup(backup)
            assertTrue("ZIP 结构与已打包条目哈希校验应通过：${verify.reason}", verify.ok)
            assertEquals("校验结果同样必须如实报告 PARTIAL 而非默认 COMPLETE", BackupStatus.PARTIAL, verify.status)
            assertEquals(97, verify.coverage.includedFiles)
            assertEquals(3, verify.coverage.missingLocalFiles)
            assertEquals(3, verify.missingAttachments.size)

            val fresh = newFileDb("t56-1-dst").also { dst = it }
            val res = engine.restoreBackupIntoTarget(backup, fresh.db, RestoreMode.INDEPENDENT_COPY)
            assertTrue("部分备份恢复其它内容应成功：${res.reason}", res.ok)
            assertEquals(97, res.restoredAttachments)
            val restoredAtts = fresh.db.attachmentDao().getByConversation(fresh.db.conversationDao().getAll().single().id)
            assertEquals("100 条附件历史记录都保留", 100, restoredAtts.size)
            assertEquals("97 条有恢复后的本地字节路径", 97, restoredAtts.count { it.localPath != null && File(it.localPath!!).isFile })
            assertEquals("3 条缺失附件记录 localPath 置空而非指向源机失效路径", 3, restoredAtts.count { it.localPath == null })
        } finally {
            cleanup(src)
            dst?.let { cleanup(it) }
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t56_2_remoteOnlyAttachmentMarkedSeparatelyAsRemoteOnly() = runBlocking {
        val src = newFileDb("t56-2-src")
        val outDir = File(context.cacheDir, "t56-2-out-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            seedSimple(src.db, "c-remote")
            val f = File(src.workDir, "local-doc.txt").apply { writeText("本地文档内容") }
            src.db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("att-loc", "c-remote", "u-c-remote", "fl", "local-doc.txt", "text/plain", f.length(), f.absolutePath, createdAt = 1L),
                    AttachmentEntity("att-rem", "c-remote", "u-c-remote", "fr", "remote-only.pdf", "application/pdf", 50_000L, localPath = null, createdAt = 2L, remoteFileId = "file-remote-only-xyz"),
                ),
            )
            val engine = DalyokoBackupEngine(src.db, context)
            val backup = File(outDir, "remote-only.dalyoko")
            val exp = engine.exportBackup(backup)
            assertTrue(exp.ok)
            assertEquals(2, exp.coverage.totalRecords)
            assertEquals(1, exp.coverage.includedFiles)
            assertEquals("remote-only 不得算进 missingLocalFiles", 0, exp.coverage.missingLocalFiles)
            assertEquals(1, exp.coverage.remoteOnlyFiles)
            assertEquals(BackupStatus.PARTIAL, exp.status)
            assertFalse(exp.coverage.isComplete)
            val remoteEntry = exp.missingAttachments.firstOrNull { it.id == "att-rem" }
            assertNotNull("仅有远程 ID 的附件必须在未包含清单里单独标记", remoteEntry)
            assertEquals(MissingAttachmentInfo.CATEGORY_REMOTE_ONLY, remoteEntry!!.category)
            assertEquals(1, exp.missingAttachments.count { it.category == MissingAttachmentInfo.CATEGORY_REMOTE_ONLY })

            val v = engine.verifyBackup(backup)
            assertTrue(v.ok)
            assertEquals(1, v.coverage.remoteOnlyFiles)
            assertEquals(BackupStatus.PARTIAL, v.status)
        } finally {
            cleanup(src)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t58_1_truncatedFinalDestinationFailsReadbackWhileUnreadableSaysNotVerified() = runBlocking {
        val src = newFileDb("t58-1-src")
        val outDir = File(context.cacheDir, "t58-1-out-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            seedSimple(src.db, "c58")
            val engine = DalyokoBackupEngine(src.db, context)
            val tmp = File(outDir, "engine-verified.dalyoko")
            assertTrue(engine.exportBackup(tmp).ok)

            // Positive: intact destination passes read-back.
            val goodDest = File(outDir, "good.dalyoko")
            val good = engine.writeAndVerifyToDestination(tmp, { goodDest.outputStream() }, { goodDest.inputStream() })
            assertTrue("正常写入目标位置回读校验应通过：${good.reason}", good.ok)
            assertTrue(good.verifiedAtDestination)

            // T58-1: silent truncation when closing output stream (e.g. buggy/cloud/USB provider).
            val badDest = File(outDir, "truncated.dalyoko")
            val truncating = object : FilterOutputStream(badDest.outputStream()) {
                override fun close() {
                    super.close()
                    RandomAccessFile(badDest, "rw").use { raf -> raf.setLength(raf.length() * 2 / 3) }
                }
            }
            val bad = engine.writeAndVerifyToDestination(tmp, { truncating }, { badDest.inputStream() })
            assertFalse("最终保存文件被截断后回读校验必须失败", bad.ok)
            assertFalse(bad.verifiedAtDestination)
            assertTrue("失败原因应说明回读或校验不一致：${bad.reason}", bad.reason.contains("回读") || bad.reason.contains("校验"))

            // Provider does not allow read-back -> explicitly report not yet verified at destination.
            val unverifiable = engine.writeAndVerifyToDestination(tmp, { File(outDir, "nul-read.dalyoko").outputStream() }, { null })
            assertTrue("提供方不支持回读本身不等于导出失败", unverifiable.ok)
            assertFalse("未回读时绝不得声称 verifiedAtDestination=true", unverifiable.verifiedAtDestination)
            assertTrue("必须明确说明目标位置尚未完成回读验证：${unverifiable.reason}", unverifiable.reason.contains("回读") && unverifiable.reason.contains("未"))

            val throwingIn = engine.writeAndVerifyToDestination(
                tmp, { File(outDir, "throw-read.dalyoko").outputStream() },
                { throw SecurityException("模拟提供方禁止回读") },
            )
            assertTrue(throwingIn.ok)
            assertFalse(throwingIn.verifiedAtDestination)
        } finally {
            cleanup(src)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t59_1_concurrentMessageAndAttachmentWriteDuringExportProducesConsistentSnapshot() = runBlocking {
        val src = newFileDb("t59-1-src")
        val outDir = File(context.cacheDir, "t59-1-out-${UUID.randomUUID()}").apply { mkdirs() }
        var writer: Thread? = null
        try {
            seedSimple(src.db, "c59", "leaf59")
            src.db.messageDao().insert(MessageEntity("extra-root", "c59", "leaf59", MessageRoles.ASSISTANT, "第二条", createdAt = 3L))
            src.db.conversationDao().updateLeaf("c59", "leaf59", 4L)

            val templateMsg = cursorCv("messages", src.db, "u-c59").apply {
                put("id", "m-late"); put("conversationId", "c59"); put("parentId", "leaf59")
                put("content", "导出窗口内并发新增的提问"); put("createdAt", 999_999L)
            }
            val attTemplate = AttachmentEntity(
                "att-late", "c59", "m-late", "fid-late", "late.txt", "text/plain", 4L, null, createdAt = 999_999L,
            )
            val attCv = ContentValues().apply {
                put("id", attTemplate.id); put("conversationId", attTemplate.conversationId)
                put("messageId", attTemplate.messageId); put("fileId", attTemplate.fileId)
                put("fileName", attTemplate.fileName); put("mimeType", attTemplate.mimeType)
                put("sizeBytes", attTemplate.sizeBytes); putNull("localPath")
                put("isImage", false); put("createdAt", attTemplate.createdAt)
            }
            src.db.attachmentDao().insertAll(emptyList())

            val startSignal = CountDownLatch(1)
            val insertedLatch = CountDownLatch(1)
            writer = Thread {
                try {
                    if (startSignal.await(10, TimeUnit.SECONDS)) {
                        src.db.runInTransaction(Runnable {
                            val sdb = src.db.openHelper.writableDatabase
                            sdb.insert("messages", android.database.sqlite.SQLiteDatabase.CONFLICT_FAIL, templateMsg)
                            sdb.insert("attachments", android.database.sqlite.SQLiteDatabase.CONFLICT_FAIL, attCv)
                        })
                    }
                } finally {
                    insertedLatch.countDown()
                }
            }.apply { start() }

            val engine = DalyokoBackupEngine(src.db, context)
            val backup = File(outDir, "concurrent.dalyoko")
            val exp = engine.exportBackup(
                backup,
                afterSnapshotReadHook = {
                    startSignal.countDown()
                    assertTrue("并发写入线程应完成事务写入", insertedLatch.await(8, TimeUnit.SECONDS))
                },
            )
            writer.join(10_000)
            assertTrue("并发写入事务确实已在导出窗口内提交（测试前提）", src.db.messageDao().get("m-late") != null)
            assertTrue(src.db.openHelper.writableDatabase.query("SELECT 1 FROM attachments WHERE id='att-late'", emptyArray<Any?>()).use { it.moveToFirst() })

            assertTrue("导出应成功：${exp.error}", exp.ok)
            val msgArr = JSONArray(String(readZipEntry(backup, "tables/messages.json")!!, Charsets.UTF_8))
            val attArr = JSONArray(String(readZipEntry(backup, "tables/attachments.json")!!, Charsets.UTF_8))
            val convArr = JSONArray(String(readZipEntry(backup, "tables/conversations.json")!!, Charsets.UTF_8))
            val msgConv = HashMap<String, String>()
            for (i in 0 until msgArr.length()) {
                val o = msgArr.getJSONObject(i)
                msgConv[o.getString("id")] = o.getString("conversationId")
            }
            for (i in 0 until attArr.length()) {
                val a = attArr.getJSONObject(i)
                val mid = a.getString("messageId")
                assertTrue("导出内附件 ${a.getString("id")} 的所属消息 $mid 不在导出消息集合内（跨表时间点不一致）", msgConv.containsKey(mid))
                assertEquals(msgConv[mid], a.getString("conversationId"))
            }
            for (i in 0 until convArr.length()) {
                val c = convArr.getJSONObject(i)
                if (!c.isNull("currentLeafId")) {
                    val l = c.getString("currentLeafId")
                    assertTrue("导出会话 currentLeafId 必须在导出消息集合内", msgConv[l] == c.getString("id"))
                }
            }
            val hasLateAtt = (0 until attArr.length()).any { attArr.getJSONObject(it).getString("id") == "att-late" }
            val hasLateMsg = msgConv.containsKey("m-late")
            assertEquals("并发新增的附件与消息要么同属一个一致性快照要么都不在快照内", hasLateMsg, hasLateAtt)

            val verify = engine.verifyBackup(backup)
            assertTrue("结构一致性验证应通过：${verify.reason}", verify.ok)
        } finally {
            writer?.join(5_000)
            cleanup(src)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t59_2_orphanAttachmentBadLeafAndDanglingRefRejectedAtVerifyBeforeWrite() = runBlocking {
        val src = newFileDb("t59-2-src")
        val targetHandle = newFileDb("t59-2-dst")
        val outDir = File(context.cacheDir, "t59-2-out-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            seedSimple(src.db, "c-rel", "leaf-rel")
            val f = File(src.workDir, "a.txt").apply { writeText("附件内容") }
            src.db.attachmentDao().insert(AttachmentEntity("att-rel", "c-rel", "u-c-rel", "fa", "a.txt", "text/plain", f.length(), f.absolutePath, createdAt = 3L))
            src.db.contextReferenceDao().upsert(ContextReferenceEntity("ref-rel", "c-rel", ContextReferenceKinds.MESSAGE, "leaf-rel", "leaf-rel", "引用", 4L))
            val engine = DalyokoBackupEngine(src.db, context)
            val good = File(outDir, "good.dalyoko")
            assertTrue(engine.exportBackup(good).ok)
            assertTrue(engine.verifyBackup(good).ok)

            // A: Orphan attachment messageId, checksums recomputed legitimately.
            val orphanZip = File(outDir, "orphan-att.dalyoko")
            rewriteZipUpdatingChecksums(good, orphanZip) { name, bytes ->
                if (name == "tables/attachments.json") {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    arr.getJSONObject(0).put("messageId", "ghost-message-not-exist")
                    arr.toString().toByteArray(Charsets.UTF_8)
                } else bytes
            }
            val vA = engine.verifyBackup(orphanZip)
            assertFalse("孤立附件即使 checksums.json 哈希重算匹配也绝不能通过校验", vA.ok)
            assertEquals(BackupStatus.INVALID, vA.status)
            assertTrue("原因需指明附件关联问题：${vA.reason}", vA.reason.contains("附件"))

            val restoreA = engine.restoreBackupIntoTarget(orphanZip, targetHandle.db, RestoreMode.MERGE_ORIGINAL_IDS)
            assertFalse("校验失败时恢复必须整体拒绝", restoreA.ok)
            assertEquals(0, targetHandle.db.conversationDao().getAll().size)
            assertEquals(0, targetHandle.db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM attachments", emptyArray<Any?>()).use { it.moveToFirst(); it.getInt(0) })

            // B: Dangling conversation currentLeafId.
            val badLeafZip = File(outDir, "bad-leaf.dalyoko")
            rewriteZipUpdatingChecksums(good, badLeafZip) { name, bytes ->
                if (name == "tables/conversations.json") {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    arr.getJSONObject(0).put("currentLeafId", "ghost-leaf-xyz")
                    arr.toString().toByteArray(Charsets.UTF_8)
                } else bytes
            }
            assertFalse("currentLeafId 悬空必须拒绝校验", engine.verifyBackup(badLeafZip).ok)

            // C: Dangling MESSAGE reference targetId.
            val badRefZip = File(outDir, "bad-ref.dalyoko")
            rewriteZipUpdatingChecksums(good, badRefZip) { name, bytes ->
                if (name == "tables/context_references.json") {
                    val arr = JSONArray(String(bytes, Charsets.UTF_8))
                    arr.getJSONObject(0).put("targetId", "ghost-ref-target")
                    arr.toString().toByteArray(Charsets.UTF_8)
                } else bytes
            }
            assertFalse("MESSAGE 引用目标不存在必须拒绝校验", engine.verifyBackup(badRefZip).ok)
        } finally {
            cleanup(src)
            cleanup(targetHandle)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t60_1_restoredAttachmentClearsRemoteFileIdAndDoesNotReuseAcrossAccounts() = runBlocking {
        val src = newFileDb("t60-1-src")
        val dstMerge = newFileDb("t60-1-m")
        val dstCopy = newFileDb("t60-1-c")
        val outDir = File(context.cacheDir, "t60-1-out-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            seedSimple(src.db, "c60", "leaf60")
            val bytes = "远程附件对应的原始文档字节内容".toByteArray(Charsets.UTF_8)
            val f = File(src.workDir, "report-doc.txt").apply { writeBytes(bytes) }
            src.db.attachmentDao().insert(
                AttachmentEntity("att60", "c60", "u-c60", "fid60", "report-doc.txt", "text/plain", bytes.size.toLong(), f.absolutePath, isImage = false, createdAt = 3L, remoteFileId = "file-remote-old-account-001"),
            )
            val engine = DalyokoBackupEngine(src.db, context)
            val backup = File(outDir, "r60.dalyoko")
            assertTrue(engine.exportBackup(backup).ok)

            assertTrue(engine.restoreBackupIntoTarget(backup, dstMerge.db, RestoreMode.MERGE_ORIGINAL_IDS).ok)
            assertTrue(engine.restoreBackupIntoTarget(backup, dstCopy.db, RestoreMode.INDEPENDENT_COPY).ok)

            for (h in listOf(dstMerge, dstCopy)) {
                val row = h.db.attachmentDao().getByConversation(h.db.conversationDao().getAll().first().id).single()
                assertNull("恢复后必须清除旧设备/旧账号 remoteFileId", row.remoteFileId)
                assertNotNull(row.localPath)
                assertTrue(sha256Hex(File(row.localPath!!).readBytes()) == sha256Hex(bytes))

                val cidNew = row.conversationId
                val conv = h.db.conversationDao().get(cidNew)!!
                val msgs = h.db.messageDao().getByConversation(cidNew)
                val plan = TurnPlan(
                    conversationId = cidNew, expectedLeaf = conv.currentLeafId, isNew = false,
                    preferredModel = "deepseek-flash", thinking = "off", taskMode = true,
                    path = listOf(msgs.first { it.role == MessageRoles.USER }), files = listOf(row), insertUser = false,
                    permissionMode = com.example.dalyoko.harness.AgentPermissionMode.AUTO_EDIT, providerProfileId = DEEPSEEK_PROFILE_ID,
                )
                val uploads = java.util.concurrent.atomic.AtomicInteger(0)
                val req = plan.toRequestMessages(
                    upload = { _, _ -> uploads.incrementAndGet(); "file-remote-NEW-account-999" },
                )
                assertEquals("恢复后 remoteFileId 已清空，发送时必须重新上传而非引用旧远程 ID", 1, uploads.get())
                val blocksJson = req.last().contentBlocks.toString()
                assertTrue(blocksJson.contains("file-remote-NEW-account-999"))
                assertFalse(blocksJson.contains("file-remote-old-account-001"))
            }

            // Also verify canReuseRemoteFileId hook in toRequestMessages forbids reuse of stale ID when provider says no.
            val rowCopy = dstCopy.db.attachmentDao().getByConversation(dstCopy.db.conversationDao().getAll().first().id).single()
            val cidC = rowCopy.conversationId
            val uMsg = dstCopy.db.messageDao().getByConversation(cidC).first { it.role == MessageRoles.USER }
            val plan2 = TurnPlan(
                conversationId = cidC, expectedLeaf = rowCopy.messageId, isNew = false,
                preferredModel = "deepseek-flash", thinking = "off", taskMode = true,
                path = listOf(uMsg), files = listOf(rowCopy.copy(remoteFileId = "file-stale-legacy-id")), insertUser = false,
                permissionMode = com.example.dalyoko.harness.AgentPermissionMode.AUTO_EDIT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val uploads2 = java.util.concurrent.atomic.AtomicInteger(0)
            plan2.toRequestMessages(upload = { _, _ -> uploads2.incrementAndGet(); "reuploaded-id" }, canReuseRemoteFileId = { false })
            assertEquals(1, uploads2.get())

            val reg = RemoteFileScopeRegistry(context)
            reg.record("rid-scope-1", "deepseek", "sk-synthetic-account-A")
            assertTrue(reg.canReuse("rid-scope-1", "deepseek", "sk-synthetic-account-A"))
            assertFalse("同一服务商不同账号 Key 不得复用旧远程 ID", reg.canReuse("rid-scope-1", "deepseek", "sk-synthetic-account-B"))
            assertFalse("不同服务商不得复用旧远程 ID", reg.canReuse("rid-scope-1", "openai-compatible-x", "sk-synthetic-account-A"))
            assertFalse("未记录归属来源的远程 ID 默认不复用（保守重传）", reg.canReuse("rid-unrecorded", "deepseek", "sk-synthetic-account-A"))
        } finally {
            cleanup(src); cleanup(dstMerge); cleanup(dstCopy)
            outDir.deleteRecursively()
        }
    }

    @Test
    fun t61_1_checkpointMetaRefsPinsAndAttachmentsRebuildAcrossDevicesWithIdMapping() = runBlocking {
        val src = newFileDb("t61-1-src")
        val dstMerge = newFileDb("t61-1-m")
        val dstCopy = newFileDb("t61-1-c")
        val outDir = File(context.cacheDir, "t61-1-out-${UUID.randomUUID()}").apply { mkdirs() }
        val cid = "c61"
        try {
            src.db.conversationDao().insert(ConversationEntity(cid, "T61富数据会话", "a2b", "deepseek-flash", 1L, 50L))
            val msgs = listOf(
                MessageEntity("u1", cid, null, MessageRoles.USER, "唯一剧情消息内容-u1", createdAt = 1L),
                MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "唯一剧情消息内容-a1", createdAt = 2L),
                MessageEntity("u2b", cid, "a1", MessageRoles.USER, "唯一剧情消息内容-u2b", createdAt = 3L),
                MessageEntity("a2b", cid, "u2b", MessageRoles.ASSISTANT, "唯一剧情消息内容-a2b", createdAt = 4L),
                MessageEntity("u2c", cid, "a1", MessageRoles.USER, "唯一剧情消息内容-u2c", createdAt = 5L),
                MessageEntity("a2c", cid, "u2c", MessageRoles.ASSISTANT, "唯一剧情消息内容-a2c", createdAt = 6L),
                MessageEntity("ck-root", cid, null, MessageRoles.USER, "上下文压缩检查点 · 已接续前序 3 条对话\n\n唯一检查点摘要内容-ck", createdAt = 7L),
                MessageEntity("ck-ack", cid, "ck-root", MessageRoles.ASSISTANT, "唯一检查点确认-ck-ack", createdAt = 8L),
            )
            src.db.messageDao().insertAll(msgs)
            val f1 = File(src.workDir, "paper-a.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, -1, 0)) }
            val f2 = File(src.workDir, "paper-b.bin").apply { writeBytes("第二份附件字节".repeat(20).toByteArray(Charsets.UTF_8)) }
            src.db.attachmentDao().insertAll(
                listOf(
                    AttachmentEntity("att1", cid, "u2b", "f1", "paper-a.bin", "application/octet-stream", f1.length(), f1.absolutePath, createdAt = 10L),
                    AttachmentEntity("att2", cid, "a2b", "f2", "paper-b.bin", "application/octet-stream", f2.length(), f2.absolutePath, createdAt = 11L, remoteFileId = "file-remote-keep-out"),
                ),
            )
            src.db.contextPinDao().upsert(ContextPinEntity("pin1", cid, "固定事实甲", "u1", "a2b", 12L))
            src.db.contextPinDao().upsert(ContextPinEntity("pin2", cid, "固定事实乙", "u2b", null, 13L))
            src.db.contextReferenceDao().upsert(ContextReferenceEntity("refM", cid, ContextReferenceKinds.MESSAGE, "a2c", "a2c", "label-refM", 14L))
            src.db.contextReferenceDao().upsert(ContextReferenceEntity("refA", cid, ContextReferenceKinds.ATTACHMENT, "att1", "u2b", "label-refA", 15L))
            src.db.contextReferenceDao().upsert(ContextReferenceEntity("refB", cid, ContextReferenceKinds.MESSAGE, "u1", null, "label-refB", 16L))
            val itemsJson = JSONArray().put(
                JSONObject().put("label", "前序要点").put("text", "摘要条目").put("sourceMessageIds", JSONArray(listOf("u1", "u2b"))).put("segmentKey", "seg-61"),
            ).toString()
            src.db.contextCheckpointMetaDao().upsert(
                ContextCheckpointMetaEntity(
                    id = "ckm-61", conversationId = cid, sourceLeafId = "a2b", rootMessageId = "ck-root",
                    summaryItemsJson = itemsJson, selectedToolGroupsJson = "[]", selectedAttachmentIdsJson = JSONArray(listOf("att1")).toString(),
                    recentTurns = 3, v4InputTokens = 8_000L, v6InputTokens = 2_000L, createdAt = 20L,
                ),
            )

            val engine = DalyokoBackupEngine(src.db, context)
            val backup = File(outDir, "rich61.dalyoko")
            val exp = engine.exportBackup(backup)
            assertTrue("导出应成功且附件完整：${exp.error}", exp.ok)
            assertEquals(BackupStatus.COMPLETE, exp.status)
            assertEquals(2, exp.coverage.includedFiles)

            // 1) MERGE_ORIGINAL_IDS into fresh empty DB: exact IDs & checkpoint meta preserved.
            assertTrue(engine.restoreBackupIntoTarget(backup, dstMerge.db, RestoreMode.MERGE_ORIGINAL_IDS).ok)
            val ckMetaMerge = dstMerge.db.contextCheckpointMetaDao().getLatestForConversation(cid)
            assertNotNull("MERGE 恢复必须包含独立检查点元数据表行", ckMetaMerge)
            assertEquals("ck-root", ckMetaMerge!!.rootMessageId)
            assertEquals("a2b", ckMetaMerge.sourceLeafId)
            assertEquals(2, dstMerge.db.contextPinDao().getByConversation(cid).size)
            assertEquals(3, dstMerge.db.contextReferenceDao().getByConversation(cid).size)

            // 2) INDEPENDENT_COPY into fresh empty DB: verify full relational isomorphism via ID mapping.
            assertTrue(engine.restoreBackupIntoTarget(backup, dstCopy.db, RestoreMode.INDEPENDENT_COPY).ok)
            val newConv = dstCopy.db.conversationDao().getAll().single { it.title == "T61富数据会话" }
            val newCid = newConv.id
            val newMsgs = dstCopy.db.messageDao().getByConversation(newCid)
            assertEquals(msgs.size, newMsgs.size)
            val oldById = msgs.associateBy { it.id }
            val newByContent = newMsgs.associateBy { it.content }
            val idMap = HashMap<String, String>()
            for (old in msgs) {
                val n = newByContent[old.content] ?: throw AssertionError("缺少映射消息：${old.id}")
                assertEquals(newCid, n.conversationId)
                idMap[old.id] = n.id
            }
            for (old in msgs) {
                val n = newMsgs.single { it.content == old.content }
                val expectedParent = old.parentId?.let { pid -> newByContent[oldById[pid]!!.content]!!.id }
                assertEquals(expectedParent, n.parentId)
            }
            assertEquals(idMap[src.db.conversationDao().get(cid)!!.currentLeafId], newConv.currentLeafId)

            val newAtts = dstCopy.db.attachmentDao().getByConversation(newCid)
            assertEquals(2, newAtts.size)
            val attMap = HashMap<String, String>()
            for (oldA in listOf("att1" to "paper-a.bin", "att2" to "paper-b.bin")) {
                val n = newAtts.single { it.fileName == oldA.second }
                assertEquals(idMap[src.db.attachmentDao().getByConversation(cid).single { it.id == oldA.first }.messageId], n.messageId)
                assertNull(n.remoteFileId)
                assertNotNull(n.localPath)
                assertTrue(File(n.localPath!!).isFile)
                attMap[oldA.first] = n.id
            }

            val ckMetaNew = dstCopy.db.contextCheckpointMetaDao().getLatestForConversation(newCid)
            assertNotNull("INDEPENDENT_COPY 恢复后必须重建检查点独立元数据", ckMetaNew)
            assertNotEquals("ckm-61", ckMetaNew!!.id)
            assertEquals("ck-root 根消息 ID 必须重映射到新 ID", idMap["ck-root"], ckMetaNew.rootMessageId)
            assertEquals("sourceLeafId 必须重映射到新 ID", idMap["a2b"], ckMetaNew.sourceLeafId)
            val selAttIds = JSONArray(ckMetaNew.selectedAttachmentIdsJson)
            assertEquals(1, selAttIds.length())
            assertEquals("selectedAttachmentIdsJson 里的附件 ID 必须重映射到新附件 ID", attMap["att1"], selAttIds.getString(0))
            val itemsNew = JSONArray(ckMetaNew.summaryItemsJson)
            val srcIdsNew = itemsNew.getJSONObject(0).getJSONArray("sourceMessageIds")
            val srcIdsList = (0 until srcIdsNew.length()).map { srcIdsNew.getString(it) }
            assertEquals(listOf(idMap["u1"], idMap["u2b"]), srcIdsList)

            val newPins = dstCopy.db.contextPinDao().getByConversation(newCid)
            assertEquals(2, newPins.size)
            assertEquals(idMap["u1"], newPins.single { it.text == "固定事实甲" }.sourceMessageId)
            assertEquals(idMap["a2b"], newPins.single { it.text == "固定事实甲" }.sourceBranchLeafId)
            assertNull(newPins.single { it.text == "固定事实乙" }.sourceBranchLeafId)

            val newRefs = dstCopy.db.contextReferenceDao().getByConversation(newCid)
            assertEquals(3, newRefs.size)
            assertEquals(idMap["a2c"], newRefs.single { it.label == "label-refM" }.targetId)
            assertEquals(attMap["att1"], newRefs.single { it.label == "label-refA" }.targetId)
            assertEquals(idMap["u1"], newRefs.single { it.label == "label-refB" }.targetId)
            assertEquals(newCid, newRefs.first().conversationId)
        } finally {
            cleanup(src); cleanup(dstMerge); cleanup(dstCopy)
            outDir.deleteRecursively()
        }
    }
}
