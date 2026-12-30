package com.example.dalyoko.data.backup

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.settings.writeFileToUriShaVerified
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.SendSnapshotStatuses
import com.example.dalyoko.harness.PersistentDraftStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveDExistingApiRedTest {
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

    private fun readManifest(zipFile: File): JsonObject = ZipFile(zipFile).use { z ->
        val e = z.getEntry("full_migration_manifest.json") ?: throw AssertionError("缺 manifest")
        Json.parseToJsonElement(z.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)).jsonObject
    }

    private fun rewriteBundle(
        src: File,
        dst: File,
        manifestTransform: (JsonObject) -> JsonObject,
        tablesAttachmentsTransform: ((JsonArray) -> JsonArray)? = null,
        dropExternalFiles: Boolean = false,
    ) {
        ZipFile(src).use { zin ->
            ZipOutputStream(dst.outputStream().buffered()).use { zout ->
                val en = zin.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    val name = e.name
                    if (dropExternalFiles && name.startsWith("external_files/")) continue
                    val bytes = when {
                        name == "full_migration_manifest.json" -> {
                            val m = Json.parseToJsonElement(zin.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)).jsonObject
                            manifestTransform(m).toString().toByteArray(Charsets.UTF_8)
                        }
                        name == "tables/attachments.json" && tablesAttachmentsTransform != null -> {
                            val arr = Json.parseToJsonElement(zin.getInputStream(e).use { it.readBytes() }.toString(Charsets.UTF_8)).jsonArray
                            tablesAttachmentsTransform(arr).toString().toByteArray(Charsets.UTF_8)
                        }
                        else -> zin.getInputStream(e).use { it.readBytes() }
                    }
                    zout.putNextEntry(java.util.zip.ZipEntry(name))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
        }
    }

    @Test
    fun n36WriteFileToUriShaVerifiedDoesZeroIoOnMainThread(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val src = File(context.cacheDir, "n36-src-$tag.bin").apply { writeBytes(ByteArray(256 * 1024) { (it % 251).toByte() }) }
        val dst = File(context.cacheDir, "n36-dst-$tag.bin")
        val mainIoCount = AtomicInteger(0)
        try {
            val res = withContext(Dispatchers.Main) {
                writeFileToUriShaVerified(
                    src, Uri.fromFile(dst),
                    openOutput = {
                        if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                        object : FilterOutputStream(FileOutputStream(dst)) {
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                                `out`.write(b, off, len)
                            }
                            override fun write(b: Int) {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                                `out`.write(b)
                            }
                            override fun flush() {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                                `out`.flush()
                            }
                        }
                    },
                    openInput = {
                        if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                        object : FilterInputStream(FileInputStream(dst)) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                                return `in`.read(b, off, len)
                            }
                            override fun read(): Int {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainIoCount.incrementAndGet()
                                return `in`.read()
                            }
                        }
                    },
                )
            }
            assertTrue("内容正确时应校验通过：${res.reason}", res.ok)
            assertEquals("N36 回读/复制/摘要的文件打开、读取、写入、flush 不得在 Android 主线程执行（主线程 I/O 次数）", 0, mainIoCount.get())
            assertArrayEquals(src.readBytes(), dst.readBytes())
            Unit
        } finally {
            src.delete()
            dst.delete()
        }
        Unit
    }

    @Test
    fun n38ConsumedSnapshotCleanedStagedRefNotCountedAsMissingWhileActiveMissingCounted(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val envA = File(context.cacheDir, "n38-devA-$tag")
        val transfer = File(context.cacheDir, "n38-transfer-$tag").apply { mkdirs() }
        val zip = File(transfer, "full.zip")
        val srcDb = newDb()
        val c = AppContainer(context, srcDb)
        try {
            c.recovered.await()
            val wsA = File(envA, "files/workspace")
            writeFile(wsA, "w.txt", "w".toByteArray())
            val realBytes = "REAL_COMMITTED_ATTACHMENT_BYTES".toByteArray()
            val realFile = writeFile(envA, "files/chat-files/c1/$tag-real.pdf", realBytes)
            val cleanedPath = File(envA, "files/queued-drafts/$tag/cleaned-after-commit.bin").absolutePath
            val activeMissingPath = File(envA, "files/queued-drafts/$tag/truly-missing-active.bin").absolutePath
            assertFalse(File(cleanedPath).exists())
            assertFalse(File(activeMissingPath).exists())

            srcDb.conversationDao().insert(ConversationEntity("c1", "N38会话", "m1", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "c1", null, MessageRoles.USER, "正文", createdAt = 1L))
            srcDb.attachmentDao().insert(
                AttachmentEntity("attReal", "c1", "m1", "fsR", "真实报告.pdf", "application/pdf", realFile.length(), realFile.absolutePath, createdAt = 1L),
            )
            // Consumed snapshot whose old queued-drafts staged copy was cleaned up after commit
            val snapConsumed = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = "c1", draftText = "已消费历史快照", draftAttachments = emptyList(),
                model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = "m1",
            )
            val consumedManifest = buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive("stOld"))
                    put("fileName", JsonPrimitive("历史暂存.bin"))
                    put("localPath", JsonPrimitive(cleanedPath))
                    put("sizeBytes", JsonPrimitive(123L))
                    put("sha256", JsonNull)
                    put("isImage", JsonPrimitive(false))
                    put("remoteFileId", JsonNull)
                })
            }.toString()
            srcDb.sendSnapshotDao().upsert(snapConsumed.copy(status = SendSnapshotStatuses.CONSUMED, attachmentManifestJson = consumedManifest))

            // Active QUEUED snapshot with a genuinely missing attachment (positive control so count must be exactly 1, not vacuous 0)
            val activeSnap = c.sendSnapshotManager.createQueuedSnapshot(
                conversationId = "c1", draftText = "活跃排队缺附件", draftAttachments = emptyList(),
                model = "deepseek-chat", thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                profileId = DEEPSEEK_PROFILE_ID, previousRunId = null, expectedLeaf = "m1",
            )
            val activeManifest = buildJsonArray {
                add(buildJsonObject {
                    put("id", JsonPrimitive("stMiss"))
                    put("fileName", JsonPrimitive("活跃缺失.pdf"))
                    put("localPath", JsonPrimitive(activeMissingPath))
                    put("sizeBytes", JsonPrimitive(456L))
                    put("sha256", JsonNull)
                    put("isImage", JsonPrimitive(false))
                    put("remoteFileId", JsonNull)
                })
            }.toString()
            srcDb.sendSnapshotDao().upsert(activeSnap.copy(attachmentManifestJson = activeManifest))

            val settings = SettingsStore(context)
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, settings, context)
            assertTrue("导出本身应成功：${exp.reason}", exp.ok)
            assertEquals("只有 1 处活跃有效附件缺失；已 CONSUMED 快照早被正常清理的暂存引用绝不能误报为缺失", 1L, exp.externalMissingCount)
            val dstDb = newDb()
            try {
                val v = FullMigrationEngine.verifyFullMigration(zip, dstDb)
                assertTrue("导出包预检应通过：${v.reason}", v.ok)
                assertEquals("verify 返回的有效缺失统计同样必须只算活跃引用", 1L, v.externalMissingCount)
            } finally {
                dstDb.close()
            }
            Unit
        } finally {
            runCatching { c.appScope.cancel() }
            srcDb.close()
            envA.deleteRecursively()
            transfer.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n40aNewExportUsesFormatVersion2AndDeclaresExternalFeature(): Unit = runBlocking {
        val work = File(context.cacheDir, "n40a-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val db = newDb()
        try {
            val ws = File(work, "ws")
            writeFile(ws, "a.txt", "a".toByteArray())
            val exp = FullMigrationEngine.exportFullMigration(File(work, "full.zip"), db, ws, SettingsStore(context), context)
            assertTrue(exp.reason, exp.ok)
            val m = readManifest(File(work, "full.zip"))
            assertEquals("新版完整迁移包清单 formatVersion 应为 2（roomDbVersion 仍 11），实际 ${m["formatVersion"]}", 2L, m["formatVersion"]?.jsonPrimitive?.long)
            val feats = m["features"] as? JsonArray
            assertNotNull("formatVersion=2 应声明 features 数组：$m", feats)
            assertTrue("features 应包含 external_attachments：$feats", feats!!.any { it.jsonPrimitive.content == "external_attachments" })
            assertNotNull("v2 清单应声明 missingExternalPaths 数组以精确区分映射与缺失", m["missingExternalPaths"] as? JsonArray)
            Unit
        } finally {
            db.close()
            work.deleteRecursively()
        }
        Unit
    }

    private suspend fun buildLegacyZipWithoutExternalSupport(work: File): Triple<File, AppDatabase, AppDatabase> {
        val envA = File(work, "devA")
        val wsA = File(envA, "files/workspace")
        writeFile(wsA, "keep.txt", "legacy-ws".toByteArray())
        val realFile = writeFile(envA, "files/chat-files/cleg/legacy-att.pdf", "LEGACY_ATTACHMENT_BYTES".toByteArray())
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cleg", "旧包会话", "m1", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("m1", "cleg", null, MessageRoles.USER, "旧包消息", createdAt = 1L))
        srcDb.attachmentDao().insert(
            AttachmentEntity("attLeg", "cleg", "m1", "fleg", "旧包附件.pdf", "application/pdf", realFile.length(), realFile.absolutePath, createdAt = 1L),
        )
        val origZip = File(work, "orig.zip")
        val exp = FullMigrationEngine.exportFullMigration(origZip, srcDb, wsA, SettingsStore(context), context)
        assertTrue(exp.reason, exp.ok)
        val legacyZip = File(work, "legacy.zip")
        rewriteBundle(
            origZip, legacyZip,
            manifestTransform = { m ->
                val filtered = m.filterKeys { it !in setOf("externalFiles", "externalMissingCount", "missingExternalPaths", "features") }
                JsonObject(filtered + ("formatVersion" to JsonPrimitive(1)))
            },
            dropExternalFiles = true,
        )
        return Triple(legacyZip, srcDb, newDb())
    }

    @Test
    fun n40bLegacyFormat1PrecheckAllowsVerifyButWarnsAndEstimatesMissingCount(): Unit = runBlocking {
        val work = File(context.cacheDir, "n40b-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        var srcDb: AppDatabase? = null
        var dstDb: AppDatabase? = null
        try {
            val (legacyZip, sdb, ddb) = buildLegacyZipWithoutExternalSupport(work)
            srcDb = sdb; dstDb = ddb
            val v = FullMigrationEngine.verifyFullMigration(legacyZip, dstDb)
            assertTrue("旧格式迁移包仍应允许查看/恢复可用内容（ok=true）：${v.reason}", v.ok)
            assertTrue(
                "旧包预检必须明确提示由旧版本创建、未包含完整聊天附件原文件且估算缺失数=1（实际 reason=${v.reason}, externalMissingCount=${v.externalMissingCount}）",
                (v.reason.contains("旧版本") || v.reason.contains("未包含完整")) && v.externalMissingCount == 1L,
            )
            Unit
        } finally {
            runCatching { srcDb?.close() }
            runCatching { dstDb?.close() }
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n40cLegacyFormat1RestoreResultAlsoCarriesMissingWarning(): Unit = runBlocking {
        val work = File(context.cacheDir, "n40c-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        var srcDb: AppDatabase? = null
        var dstDb: AppDatabase? = null
        try {
            val (legacyZip, sdb, ddb) = buildLegacyZipWithoutExternalSupport(work)
            srcDb = sdb; dstDb = ddb
            val wsB = File(work, "devB/files/workspace")
            val r = FullMigrationEngine.restoreFullMigration(legacyZip, dstDb, wsB, SettingsStore(context), applyPreferences = false)
            assertTrue("旧格式包恢复可用内容应成功：${r.reason}", r.ok)
            assertEquals("legacy 包中 DB 行已恢复", 1L, countRows(dstDb, "attachments"))
            assertEquals("legacy 包恢复后工作区已恢复", "legacy-ws", File(wsB, "keep.txt").readText())
            assertTrue(
                "旧包恢复结果也必须给出旧版本缺附件警告和估算缺失数=1（实际 reason=${r.reason}, count=${r.externalMissingCount}）",
                (r.reason.contains("旧版本") || r.reason.contains("未包含完整")) && r.externalMissingCount == 1L,
            )
            Unit
        } finally {
            runCatching { srcDb?.close() }
            runCatching { dstDb?.close() }
            work.deleteRecursively()
        }
        Unit
    }

    private suspend fun exportBundleWithTwoFiles(work: File): Pair<File, AppDatabase> {
        val envA = File(work, "devA")
        val wsA = File(envA, "files/workspace")
        writeFile(wsA, "w.txt", "w".toByteArray())
        val f1 = writeFile(envA, "files/chat-files/cn/a1.bin", "FIRST_FILE_CONTENT_111".toByteArray())
        val f2 = writeFile(envA, "files/chat-files/cn/a2.bin", "SECOND_FILE_CONTENT_222".toByteArray())
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cn", "N41会话", "m1", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("m1", "cn", null, MessageRoles.USER, "消息", createdAt = 1L))
        srcDb.attachmentDao().insert(AttachmentEntity("attN1", "cn", "m1", "fn1", "a1.bin", "application/octet-stream", f1.length(), f1.absolutePath, createdAt = 1L))
        srcDb.attachmentDao().insert(AttachmentEntity("attN2", "cn", "m1", "fn2", "a2.bin", "application/octet-stream", f2.length(), f2.absolutePath, createdAt = 2L))
        val zip = File(work, "orig.zip")
        val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, SettingsStore(context), context)
        assertTrue(exp.reason, exp.ok)
        return zip to srcDb
    }

    @Test
    fun n41aEmptySourcePathsOnExternalEntryRejectedBeforeAnyTargetWrite(): Unit = runBlocking {
        val work = File(context.cacheDir, "n41a-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        var srcDb: AppDatabase? = null
        var dstDb: AppDatabase? = null
        try {
            val (orig, sdb) = exportBundleWithTwoFiles(work)
            srcDb = sdb
            val bad = File(work, "bad-empty-sp.zip")
            rewriteBundle(orig, bad, { m ->
                val arr = m["externalFiles"]!!.jsonArray.mapIndexed { i, el ->
                    if (i == 0) JsonObject(el.jsonObject + ("sourcePaths" to JsonArray(emptyList()))) else el
                }
                JsonObject(m + ("externalFiles" to JsonArray(arr)))
            })
            val dst = newDb()
            dstDb = dst
            val v = FullMigrationEngine.verifyFullMigration(bad, dst)
            assertFalse("N41 反例一：sourcePaths 为空导致数据库旧路径映射不上，预检必须拒绝", v.ok)
            val wsB = File(work, "dst/files/workspace")
            val r = FullMigrationEngine.restoreFullMigration(bad, dst, wsB, SettingsStore(context), applyPreferences = false, targetExternalFilesDir = File(work, "dst/files"))
            assertFalse("restoreFullMigration 同样必须在写任何文件前拒绝空 sourcePaths：${r.reason}", r.ok)
            assertEquals(0L, countRows(dst, "attachments"))
            assertFalse(File(wsB, "w.txt").exists())
            Unit
        } finally {
            runCatching { srcDb?.close() }
            runCatching { dstDb?.close() }
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n41bSameSourcePathMappedToTwoDifferentEntriesRejectedEvenWhenUnionMatchesDb(): Unit = runBlocking {
        val work = File(context.cacheDir, "n41b-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        var srcDb: AppDatabase? = null
        var dstDb: AppDatabase? = null
        try {
            val (orig, sdb) = exportBundleWithTwoFiles(work)
            srcDb = sdb
            val m0 = readManifest(orig)
            val ext0 = m0["externalFiles"]!!.jsonArray
            assertTrue("至少应有 2 个外部文件条目：$ext0", ext0.size >= 2)
            val bad = File(work, "bad-dup-source.zip")
            rewriteBundle(orig, bad, { m ->
                val extArr = m["externalFiles"]!!.jsonArray
                val extOut = extArr.mapIndexed { idx, e ->
                    if (idx == 0) e else JsonObject(e.jsonObject + ("sourcePaths" to JsonArray(
                        (extArr[0].jsonObject["sourcePaths"]!!.jsonArray.toList() + e.jsonObject["sourcePaths"]!!.jsonArray.toList()).distinct()
                    )))
                }
                JsonObject(m + ("externalFiles" to JsonArray(extOut)))
            })
            // Ensure bad manifest differs from orig
            assertNotEquals(readManifest(orig).toString(), readManifest(bad).toString())
            val dst = newDb()
            dstDb = dst
            val v = FullMigrationEngine.verifyFullMigration(bad, dst)
            assertFalse("N41 反例二：同一来源路径被映射到两个不同文件条目时，即使来源集合覆盖 DB 也必须拒绝后写覆盖（reason=${v.reason}）", v.ok)
            Unit
        } finally {
            runCatching { srcDb?.close() }
            runCatching { dstDb?.close() }
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n41cDbLocalPathReferenceAbsentFromBothMappingAndMissingListRejected(): Unit = runBlocking {
        val work = File(context.cacheDir, "n41c-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        var srcDb: AppDatabase? = null
        var dstDb: AppDatabase? = null
        try {
            val (orig, sdb) = exportBundleWithTwoFiles(work)
            srcDb = sdb
            val extraPath = "/old-device-only/chat-files/unmapped-never-declared.bin"
            val bad = File(work, "bad-uncovered-ref.zip")
            var origAttCount = 0
            rewriteBundle(
                orig, bad,
                manifestTransform = { m ->
                    val tObj = m["tables"]!!.jsonObject
                    val attObj = tObj["attachments"] as JsonPrimitive
                    val newCount = attObj.content.toLong() + 1L
                    JsonObject(m + ("tables" to JsonObject(tObj + ("attachments" to JsonPrimitive(newCount)))))
                },
                tablesAttachmentsTransform = { arr ->
                    origAttCount = arr.size
                    val base = arr[0].jsonObject
                    val extra = JsonObject(base + mapOf(
                        "id" to JsonPrimitive("att-extra-unmapped-${UUID.randomUUID().toString().take(6)}"),
                        "localPath" to JsonPrimitive(extraPath),
                        "fileName" to JsonPrimitive("未声明映射.bin"),
                    ))
                    JsonArray(arr.toList() + extra)
                },
            )
            val dst = newDb()
            dstDb = dst
            val v = FullMigrationEngine.verifyFullMigration(bad, dst)
            assertFalse("N41 验收 1：数据库新增的本地附件引用既不在映射也不在缺失声明中，预检必须拒绝", v.ok)
            val r = FullMigrationEngine.restoreFullMigration(bad, dst, File(work, "dst/files/workspace"), SettingsStore(context), applyPreferences = false, targetExternalFilesDir = File(work, "dst/files"))
            assertFalse("未覆盖引用在恢复前也必须拒绝：${r.reason}", r.ok)
            assertEquals(0L, countRows(dst, "attachments"))
            Unit
        } finally {
            runCatching { srcDb?.close() }
            runCatching { dstDb?.close() }
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n56aPrefixPathInAnotherManifestMustNotProtectUnreferencedFile(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repo = HarnessRepository(db)
        val f1 = writeFile(context.filesDir, "chat-files/n56-$tag/file1", "DELETE_ME".toByteArray())
        val f123 = File(f1.canonicalPath + "23").apply { parentFile?.mkdirs(); writeBytes("KEEP_ME_123".toByteArray()) }
        assertTrue(f123.canonicalPath.startsWith(f1.canonicalPath))
        try {
            // C1 owns file1 via attachments; C2 (remaining) has a snapshot referencing file123 (whose path string contains file1 as prefix)
            db.conversationDao().insert(ConversationEntity("c56-1-$tag", "C1", null, "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m56-1-$tag", "c56-1-$tag", null, MessageRoles.USER, "a", createdAt = 1L))
            db.attachmentDao().insert(
                AttachmentEntity("att56f1", "c56-1-$tag", "m56-1-$tag", "fs56", "file1", null, f1.length(), f1.absolutePath, createdAt = 1L),
            )
            db.conversationDao().insert(ConversationEntity("c56-2-$tag", "C2", null, "deepseek-chat", 1L, 1L))
            db.sendSnapshotDao().upsert(
                SendSnapshotEntity(
                    id = "snap56-$tag", conversationId = "c56-2-$tag", providerProfileId = DEEPSEEK_PROFILE_ID, providerLabel = "DeepSeek",
                    baseUrl = "https://api.deepseek.com/", endpointHost = "api.deepseek.com", credentialVersion = "1",
                    model = "deepseek-chat", thinking = "off", expectedLeaf = null, permissionMode = "chat",
                    taskMode = false, policyRevision = 1L,
                    attachmentManifestJson = """[{"localPath":"${f123.canonicalPath}"}]""",
                    demoMode = false, draftText = "other", status = SendSnapshotStatuses.PAUSED, createdAt = 1L, updatedAt = 1L,
                ),
            )
            repo.deleteConversation("c56-1-$tag")
            kotlinx.coroutines.delay(300)
            assertFalse("N56 前缀误判：只有 file123 被引用时，不被引用的 file1 必须被清理（不能被 blob.contains 子串误保护）", f1.exists())
            assertTrue("真正被 C2 快照引用的 file123 绝不能被误删", f123.exists())
            Unit
        } finally {
            f1.delete()
            f123.delete()
            f1.parentFile?.delete()
            db.close()
        }
        Unit
    }

    @Test
    fun n56bPersistentDraftReferenceAlsoProtectsSharedFileFromCleanup(): Unit = runBlocking {
        val tag = UUID.randomUUID().toString().take(8)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repo = HarnessRepository(db)
        val shared = writeFile(context.filesDir, "chat-files/n56s-$tag/shared.pdf", "SHARED_DRAFT_BYTES".toByteArray())
        try {
            // Shared file in C1's attachments (C1 to be deleted), and ALSO referenced in C2's remaining persistent_drafts.stagedJson
            db.conversationDao().insert(ConversationEntity("c56s-1-$tag", "C1", null, "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m56s-1-$tag", "c56s-1-$tag", null, MessageRoles.USER, "a", createdAt = 1L))
            db.attachmentDao().insert(
                AttachmentEntity("attS1", "c56s-1-$tag", "m56s-1-$tag", "fsS", "shared.pdf", "application/pdf", shared.length(), shared.absolutePath, createdAt = 1L),
            )
            db.conversationDao().insert(ConversationEntity("c56s-2-$tag", "C2", null, "deepseek-chat", 1L, 1L))
            val staged = PersistentDraftStore.serializeStaged(
                listOf(
                    AttachmentEntity("dAtt", "c56s-2-$tag", "", "fdS", "shared.pdf", "application/pdf", shared.length(), shared.absolutePath, createdAt = 2L),
                ),
            )
            db.persistentDraftDao().upsert(PersistentDraftEntity("c56s-2-$tag", "C2草稿", staged, null, 2L))

            repo.deleteConversation("c56s-1-$tag")
            kotlinx.coroutines.delay(300)
            assertTrue("仍被另一会话 persistent_drafts 暂存草稿引用的共享文件绝不能被删除清理误删", shared.exists())
            assertEquals(1L, db.persistentDraftDao().getAll().count { it.conversationId == "c56s-2-$tag" }.toLong())
            Unit
        } finally {
            shared.delete()
            shared.parentFile?.delete()
            db.close()
        }
        Unit
    }
}
