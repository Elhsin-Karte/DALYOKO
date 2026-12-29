package com.example.dalyoko.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V861MigrationRedReproInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun rewriteZip(src: File, dst: File, transform: (String, ByteArray) -> ByteArray?, extraEntries: Map<String, ByteArray> = emptyMap()) {
        ZipInputStream(src.inputStream().buffered()).use { zin ->
            ZipOutputStream(dst.outputStream().buffered()).use { zos ->
                var e = zin.nextEntry
                while (e != null) {
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = zin.read(buf)
                        if (n < 0) break
                        if (n > 0) baos.write(buf, 0, n)
                    }
                    zin.closeEntry()
                    val newBytes = transform(e.name, baos.toByteArray())
                    if (newBytes != null) {
                        zos.putNextEntry(ZipEntry(e.name))
                        zos.write(newBytes)
                        zos.closeEntry()
                    }
                    e = zin.nextEntry
                }
                for ((name, bytes) in extraEntries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }
    }

    private suspend fun seedMinimalSource(srcDb: AppDatabase, wsSrc: File) {
        srcDb.conversationDao().insert(ConversationEntity("n1-conv", "迁移测试会话", "a1", "deepseek-chat", 100L, 200L))
        srcDb.messageDao().insertAll(listOf(
            MessageEntity("u1", "n1-conv", null, MessageRoles.USER, "问题", createdAt = 110L),
            MessageEntity("a1", "n1-conv", "u1", MessageRoles.ASSISTANT, "回答", createdAt = 120L),
        ))
        File(wsSrc, "ok.txt").apply { parentFile?.mkdirs(); writeText("正常文件内容", Charsets.UTF_8) }
    }

    @Test
    fun n1MissingWholeTableAndCompensatingRowCountsMustBeRejected(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val wsSrc = File(context.filesDir, "n1-ws-src-$tag")
        val work = File(context.cacheDir, "n1-work-$tag").apply { mkdirs() }
        try {
            seedMinimalSource(srcDb, wsSrc)
            val orig = File(work, "orig.zip")
            val expOrig = FullMigrationEngine.exportFullMigration(orig, srcDb, wsSrc, settings, context)
            assertTrue(expOrig.reason, expOrig.ok)
            assertTrue(FullMigrationEngine.verifyFullMigration(orig, dstDb).ok)

            // Repro A: manifest tables -> {} while keeping all table files untouched
            val emptyTables = File(work, "empty-tables.zip")
            rewriteZip(orig, emptyTables, { name, bytes ->
                if (name == "full_migration_manifest.json") {
                    val obj = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject.toMutableMap()
                    obj["tables"] = buildJsonObject { }
                    JsonObject(obj).toString().toByteArray(Charsets.UTF_8)
                } else bytes
            })
            val vA = FullMigrationEngine.verifyFullMigration(emptyTables, dstDb)
            assertFalse("复现 A：清单漏掉全部表却通过校验！reason=${vA.reason}", vA.ok)
            assertTrue("复现 A 拒绝原因应指出缺表或表集合不一致：${vA.reason}", vA.reason.contains("表") || vA.reason.contains("缺"))
            val rA = FullMigrationEngine.restoreFullMigration(emptyTables, dstDb, File(work, "ws-a"), settings)
            assertFalse("复现 A：缺表包恢复必须被拒绝", rA.ok)
            assertEquals(0, dstDb.conversationDao().getAll().size)

            // Repro B: conversations +1, messages -1 (total unchanged, entries kept)
            val compCounts = File(work, "comp-counts.zip")
            rewriteZip(orig, compCounts, { name, bytes ->
                if (name == "full_migration_manifest.json") {
                    val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                    val tObj = root["tables"]!!.jsonObject
                    val cCnt = tObj["conversations"]!!.jsonPrimitive.content.toLong()
                    val mCnt = tObj["messages"]!!.jsonPrimitive.content.toLong()
                    assertTrue("测试需要 conversations 与 messages 均非空", cCnt >= 1 && mCnt >= 1)
                    val newT = tObj.toMutableMap()
                    newT["conversations"] = JsonPrimitive(cCnt + 1)
                    newT["messages"] = JsonPrimitive(mCnt - 1)
                    val obj = root.toMutableMap()
                    obj["tables"] = JsonObject(newT)
                    JsonObject(obj).toString().toByteArray(Charsets.UTF_8)
                } else bytes
            })
            val vB = FullMigrationEngine.verifyFullMigration(compCounts, dstDb)
            assertFalse("复现 B：两表行数一增一减总数不变却通过校验！reason=${vB.reason}", vB.ok)
            assertTrue("复现 B 错误原因应点名不符的表 conversations/messages：${vB.reason}", vB.reason.contains("conversations") || vB.reason.contains("messages"))

            // Negative / non-integer row count declaration rejected
            val negCount = File(work, "neg-count.zip")
            rewriteZip(orig, negCount, { name, bytes ->
                if (name == "full_migration_manifest.json") {
                    val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                    val tObj = root["tables"]!!.jsonObject.toMutableMap()
                    tObj["conversations"] = JsonPrimitive(-1)
                    val obj = root.toMutableMap()
                    obj["tables"] = JsonObject(tObj)
                    JsonObject(obj).toString().toByteArray(Charsets.UTF_8)
                } else bytes
            })
            assertFalse("负数声明行数必须拒绝", FullMigrationEngine.verifyFullMigration(negCount, dstDb).ok)

            // Orphan extra workspace entry not declared in manifest -> reject
            val orphanWs = File(work, "orphan-ws.zip")
            rewriteZip(orig, orphanWs, { _, bytes -> bytes }, extraEntries = mapOf("workspace/unlisted-extra.txt" to "未声明内容".toByteArray(Charsets.UTF_8)))
            val vOrphan = FullMigrationEngine.verifyFullMigration(orphanWs, dstDb)
            assertFalse("压缩包中存在清单未声明的 workspace/ 文件必须拒绝：${vOrphan.reason}", vOrphan.ok)

            // Positive control: normal valid bundle passes; empty source bundle declares all user tables with 0 rows and restores
            assertTrue(FullMigrationEngine.verifyFullMigration(orig, dstDb).ok)
            val emptySrcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                val emptyZip = File(work, "empty-src.zip")
                val eExp = FullMigrationEngine.exportFullMigration(emptyZip, emptySrcDb, File(work, "empty-ws"), settings, context)
                assertTrue("空源库包导出应成功：${eExp.reason}", eExp.ok)
                assertTrue("空源库包校验应成功：${FullMigrationEngine.verifyFullMigration(emptyZip, dstDb).reason}", FullMigrationEngine.verifyFullMigration(emptyZip, dstDb).ok)
                val emptyRestore = FullMigrationEngine.restoreFullMigration(emptyZip, dstDb, File(work, "empty-ws-dst"), settings)
                assertTrue("空源库包恢复到空库应成功：${emptyRestore.reason}", emptyRestore.ok)
            } finally {
                emptySrcDb.close()
            }
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            wsSrc.deleteRecursively()
            work.deleteRecursively()
        }
    }

    @Test
    fun n3FullMigrationPreservesDotPartialPrefixedFiles(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val wsSrc = File(context.filesDir, "n3-full-ws-src-$tag")
        val wsDst = File(context.filesDir, "n3-full-ws-dst-$tag")
        val work = File(context.cacheDir, "n3-full-$tag").apply { mkdirs() }
        try {
            wsSrc.mkdirs()
            val files = mapOf(
                "ok.txt" to "ok-正文-111".toByteArray(Charsets.UTF_8),
                ".partial-notes/a.txt" to "notes-正文-222".toByteArray(Charsets.UTF_8),
                ".partial-draft" to "draft-正文-333".toByteArray(Charsets.UTF_8),
            )
            for ((rel, b) in files) File(wsSrc, rel).apply { parentFile?.mkdirs(); writeBytes(b) }
            val zip = File(work, "full.zip")
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context)
            assertTrue(exp.ok)
            assertEquals("完整迁移包工作区文件数必须包含全部 3 个文件", 3, exp.workspaceFileCount)
            val res = FullMigrationEngine.restoreFullMigration(zip, dstDb, wsDst, settings, applyPreferences = false)
            assertTrue("恢复失败：${res.reason}", res.ok)
            for ((rel, expected) in files) {
                val out = File(wsDst, rel)
                assertTrue("恢复缺少文件 $rel", out.isFile)
                assertArrayEquals(expected, out.readBytes())
            }
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            wsSrc.deleteRecursively(); wsDst.deleteRecursively(); work.deleteRecursively()
        }
    }

    @Test
    fun residualLedgerRowsInOtherwiseEmptyDbMustBlockMigrationRestore(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = SettingsStore(context)
        val tag = UUID.randomUUID().toString().take(8)
        val work = File(context.cacheDir, "ledger-empty-$tag").apply { mkdirs() }
        try {
            seedMinimalSource(srcDb, File(work, "ws-src"))
            val zip = File(work, "src.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, File(work, "ws-src"), settings, context).ok)

            // Target has ONLY a leftover ledger row (e.g. conversation deleted but ledger intentionally retained);
            // conversations, messages, agent_runs, send_snapshots, queued_sends, scheduled_tasks are ALL 0.
            dstDb.openHelper.writableDatabase.execSQL(
                "INSERT INTO usage_ledger_entries (attemptId, logicalRequestId, parentAttemptId, poolKey, runId, conversationId, workspaceKey, kind, providerProfileId, providerLabel, baseUrl, endpointHost, model, currency, pricingStatus, settlementState, promptTokens, cacheHitTokens, cacheMissTokens, cacheWriteTokens, completionTokens, reasoningTokens, originalAmountMicros, settledCostMicros, reservedCostMicros, maxTokensReserved, dayKey, priceSnapshotJson, estimateBreakdownJson, createdAt, updatedAt, settledAt) VALUES ('att-leftover','lr1',NULL,'pool1',NULL,'deleted-conv','ws','CHAT','deepseek','DeepSeek','https://api.deepseek.com','api.deepseek.com','deepseek-chat','CNY','PRICED','SETTLED',NULL,NULL,NULL,NULL,NULL,NULL,1000,1000,1000,100,'2026-12-29',NULL,NULL,1,1,1)",
            )
            val res = FullMigrationEngine.restoreFullMigration(zip, dstDb, File(work, "ws-dst"), settings, applyPreferences = false)
            assertFalse("目标库残留历史账本时完整迁移必须拒绝混入，绝不能返回 ok=true：${res.reason}", res.ok)
            assertTrue("拒绝原因应明确点明残留账本表 usage_ledger_entries 或历史账本：${res.reason}", res.reason.contains("usage_ledger_entries") || res.reason.contains("历史账本"))
            assertEquals("原有账本行必须保留不被改动", 1, dstDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM usage_ledger_entries").use { c -> c.moveToFirst(); c.getInt(0) })
            assertEquals(0, dstDb.conversationDao().getAll().size)
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            work.deleteRecursively()
        }
    }

    private fun unusedJsonGuard() { JsonPrimitive(1) }
}
