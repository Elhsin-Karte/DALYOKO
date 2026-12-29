package com.example.dalyoko.harness

import android.content.Context
import android.os.StatFs
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.backup.*
import com.example.dalyoko.data.local.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87FullMigrationAndSafetyInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun zipContainsBytes(zipFile: File, needle: ByteArray): Boolean {
        ZipFile(zipFile).use { zip ->
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (e.isDirectory) continue
                val buf = ByteArray(64 * 1024)
                var window = ByteArray(0)
                zip.getInputStream(e).use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val combined = window + buf.copyOf(n)
                        if (indexOfBytes(combined, needle) >= 0) return true
                        window = if (combined.size >= needle.size) combined.copyOfRange(combined.size - (needle.size - 1), combined.size) else combined
                    }
                }
            }
        }
        return false
    }

    private fun indexOfBytes(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || hay.size < needle.size) return -1
        for (i in 0..(hay.size - needle.size)) {
            var ok = true
            for (j in needle.indices) if (hay[i + j] != needle[j]) { ok = false; break }
            if (ok) return i
        }
        return -1
    }

    private suspend fun seedRichSource(db: AppDatabase, cid: String, wsDir: File) {
        db.conversationDao().insert(ConversationEntity(cid, "迁移源会话", "a1", "deepseek-chat", 100L, 200L))
        db.messageDao().insertAll(listOf(
            MessageEntity("u1", cid, null, MessageRoles.USER, "原始问题", createdAt = 110L),
            MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "原始回答", createdAt = 120L),
        ))
        db.contextPinDao().upsert(ContextPinEntity("pin-m1", cid, "迁移固定约束", "u1", "a1", 130L))
        db.agentRunDao().insert(AgentRunEntity("run-run", cid, "u1", RunStatuses.RUNNING, null, "deepseek-chat", 140L, null, false))
        db.sendSnapshotDao().upsert(SendSnapshotEntity(
            id = "snap-q", conversationId = cid, providerProfileId = DEEPSEEK_PROFILE_ID, providerLabel = "DeepSeek",
            baseUrl = "https://api.deepseek.com/", endpointHost = "api.deepseek.com", credentialVersion = "1",
            model = "deepseek-chat", thinking = "off", expectedLeaf = "a1", permissionMode = "CHAT",
            taskMode = false, policyRevision = 1L, attachmentManifestJson = "[]", demoMode = false,
            draftText = "排队草稿", status = SendSnapshotStatuses.QUEUED, createdAt = 150L, updatedAt = 150L,
        ))
        db.queuedSendDao().insert(QueuedSendEntity("q1", "snap-q", cid, 1L, 150L, 150L))
        db.scheduledTaskDao().upsert(ScheduledTaskEntity(
            id = "sched-1", conversationId = cid, snapshotId = "snap-q", state = ScheduleStates.RUNNING,
            title = "定时任务", draftText = "定时草稿", providerProfileId = DEEPSEEK_PROFILE_ID,
            model = "deepseek-chat", permissionMode = "CHAT", createdAt = 160L, updatedAt = 160L,
        ))
        File(wsDir, "成果/实验报告.txt").apply { parentFile?.mkdirs(); writeText("换机必须保留的实验成果文件内容\n".repeat(10), Charsets.UTF_8) }
        File(wsDir, "data.csv").writeText("1,2,3\n")
    }

    @Test
    fun fullMigrationRoundTripSafetyResetWhitelistAndZeroAutoRun(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb3 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val tag = UUID.randomUUID().toString().take(8)
        val wsSrc = File(context.filesDir, "mig-ws-src-$tag")
        val wsDst = File(context.filesDir, "mig-ws-dst-$tag")
        val wsDst3 = File(context.filesDir, "mig-ws-dst3-$tag")
        val work = File(context.cacheDir, "fullmig-$tag").apply { mkdirs() }
        val container = AppContainer(context, srcDb)
        val settings = container.settingsStore
        val prevModel = settings.defaultModel.first()
        val prevStrict = settings.strictBudgetMode.first()
        var c2: AppContainer? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            seedRichSource(srcDb, "mig-conv-a", wsSrc)
            settings.setDefaultModel("deepseek-reasoner")
            settings.setStrictBudgetMode(true)
            container.apiKeyStore.save("sk-canary-fullmig-778899", DEEPSEEK_PROFILE_ID)

            val zip = File(work, "full.dalyoko-full.zip")
            val exp = FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context)
            assertTrue("导出失败：${exp.reason}", exp.ok)
            assertTrue(exp.rowCount >= 6L)
            assertFalse("迁移包绝不能包含任何 API Key 字节", zipContainsBytes(zip, "sk-canary-fullmig-778899".toByteArray()))
            val ver = FullMigrationEngine.verifyFullMigration(zip, dstDb)
            assertTrue("校验失败：${ver.reason}", ver.ok)

            settings.setDefaultModel("deepseek-flash")
            val rest = FullMigrationEngine.restoreFullMigration(zip, dstDb, wsDst, settings, applyPreferences = true)
            assertTrue("恢复失败：${rest.reason}", rest.ok)
            assertEquals("deepseek-reasoner", settings.defaultModel.first())
            assertEquals(1, dstDb.conversationDao().getAll().size)
            assertEquals(2, dstDb.messageDao().getByConversation("mig-conv-a").size)
            assertEquals(RunStatuses.INTERRUPTED, dstDb.agentRunDao().get("run-run")!!.status)
            assertEquals(SendSnapshotStatuses.PAUSED, dstDb.sendSnapshotDao().get("snap-q")!!.status)
            assertEquals(ScheduleStates.PENDING_CONFIRM, dstDb.scheduledTaskDao().get("sched-1")!!.state)
            assertTrue(File(wsDst, "成果/实验报告.txt").readText(Charsets.UTF_8).contains("换机必须保留的实验成果"))

            // Non-empty target DB must be refused with zero changes.
            val second = FullMigrationEngine.restoreFullMigration(zip, dstDb, File(context.filesDir, "mig-ws-dst2-$tag"), settings)
            assertFalse(second.ok)
            assertEquals(2, dstDb.messageDao().getByConversation("mig-conv-a").size)

            // Boot real container/drainer with counting fake provider: restored PAUSED items must never auto-run.
            c2 = AppContainer(context, dstDb)
            c2.recovered.await()
            val modelCalls = AtomicInteger(0)
            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls.incrementAndGet(); return ModelResponse("不应自动运行")
                }
            }
            val coord = TaskCoordinator(c2, scope, { _, _ -> fake }, { "fake" })
            val drainer = ChatQueueDrainer(c2, scope, { coord })
            drainer.start()
            delay(2_500)
            assertEquals("迁移恢复后的暂停队列绝不能自动触发模型请求", 0, modelCalls.get())
            assertEquals(1, dstDb.agentRunDao().observeAll().first().count { it.conversationId == "mig-conv-a" })
        } finally {
            runCatching { scope.cancel() }
            runCatching { c2?.let { it.appScope.coroutineContext[Job]?.cancel() } }
            runCatching { settings.setDefaultModel(prevModel) }
            runCatching { settings.setStrictBudgetMode(prevStrict) }
            runCatching { container.apiKeyStore.clear(DEEPSEEK_PROFILE_ID) }
            delay(200)
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            runCatching { dstDb3.close() }
            wsSrc.deleteRecursively(); wsDst.deleteRecursively(); wsDst3.deleteRecursively()
            File(context.filesDir, "mig-ws-dst2-$tag").deleteRecursively()
            work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun fullMigrationTamperAndVersionMismatchRejectedBeforeAnyWrite(): Unit = runBlocking {
        val srcDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dstDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = (context.applicationContext as com.example.dalyoko.DalyokoApplication).container.settingsStore
        val wsSrc = File(context.filesDir, "tamper-ws-${UUID.randomUUID().toString().take(6)}")
        val work = File(context.cacheDir, "tamper-${UUID.randomUUID().toString().take(6)}").apply { mkdirs() }
        try {
            seedRichSource(srcDb, "tamper-c", wsSrc)
            val orig = File(work, "orig.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(orig, srcDb, wsSrc, settings, context).ok)

            // 1) Tamper one workspace entry payload without updating manifest sha -> verify & restore must reject before write.
            val tampered = File(work, "tampered.zip")
            ZipInputStream(orig.inputStream().buffered()).use { zin ->
                ZipOutputStream(tampered.outputStream().buffered()).use { zos ->
                    var e = zin.nextEntry
                    while (e != null) {
                        zos.putNextEntry(ZipEntry(e.name))
                        if (e.name.startsWith("workspace/")) zos.write("TAMPERED_BYTES_DIFFERENT_LENGTH".toByteArray(Charsets.UTF_8))
                        else while (true) { val b = zin.read(); if (b < 0) break; zos.write(b) }
                        zos.closeEntry()
                        zin.closeEntry()
                        e = zin.nextEntry
                    }
                }
            }
            assertFalse(FullMigrationEngine.verifyFullMigration(tampered, dstDb).ok)
            val wsT = File(work, "ws-t")
            val r1 = FullMigrationEngine.restoreFullMigration(tampered, dstDb, wsT, settings)
            assertFalse(r1.ok)
            assertEquals(0, dstDb.conversationDao().getAll().size)
            assertFalse(wsT.exists() && !wsT.listFiles().isNullOrEmpty())

            // 2) roomDbVersion mismatch must be rejected with clear cross-version guidance.
            val wrongVer = File(work, "wrongver.zip")
            ZipInputStream(orig.inputStream().buffered()).use { zin ->
                ZipOutputStream(wrongVer.outputStream().buffered()).use { zos ->
                    var e = zin.nextEntry
                    while (e != null) {
                        zos.putNextEntry(ZipEntry(e.name))
                        if (e.name == "full_migration_manifest.json") {
                            val baos = ByteArrayOutputStream()
                            zin.copyTo(baos)
                            val obj = Json.parseToJsonElement(baos.toString(Charsets.UTF_8)).jsonObject.toMutableMap()
                            obj["roomDbVersion"] = JsonPrimitive(10)
                            zos.write(buildJsonObject { for ((k, v) in obj) put(k, v) }.toString().toByteArray(Charsets.UTF_8))
                        } else {
                            val buf = ByteArray(64 * 1024)
                            while (true) { val n = zin.read(buf); if (n < 0) break; zos.write(buf, 0, n) }
                        }
                        zos.closeEntry()
                        zin.closeEntry()
                        e = zin.nextEntry
                    }
                }
            }
            val v2 = FullMigrationEngine.verifyFullMigration(wrongVer, dstDb)
            assertFalse(v2.ok)
            assertTrue(v2.reason.contains("版本") || v2.reason.contains("跨版本"))
            assertEquals(0, dstDb.conversationDao().getAll().size)
        } finally {
            srcDb.close(); dstDb.close()
            wsSrc.deleteRecursively(); work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun chatBackupQuotaFailurePreservesOldBackupAndStartupInterruptsRunningRun(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val work = File(context.cacheDir, "quota-${UUID.randomUUID().toString().take(6)}").apply { mkdirs() }
        try {
            val cid = "q-keep"
            db.conversationDao().insert(ConversationEntity(cid, "旧备份保护", "u1", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("u1", cid, null, MessageRoles.USER, "保护消息", createdAt = 1))
            val engine = DalyokoBackupEngine(db, context)
            val target = File(work, "existing.dalyoko")
            assertTrue(engine.exportBackup(target).ok)
            val oldSha = WorkspaceBackupEngine.sha256File(target)
            val r = runCatching { engine.exportBackup(target, simulateQuotaBytes = 32L) }.getOrNull()
            assertTrue("配额不足导出应失败返回或抛异常", r == null || !r.ok)
            assertEquals("旧有效备份绝不被失败的新备份破坏", oldSha, WorkspaceBackupEngine.sha256File(target))
            assertTrue(engine.verifyBackup(target).ok)

            // Startup recovery interrupts stale RUNNING run without auto-resuming.
            db.agentRunDao().insert(AgentRunEntity("stale-run", cid, "u1", RunStatuses.RUNNING, null, "deepseek-flash", 2L, null, false))
            val c = AppContainer(context, db)
            c.recovered.await()
            assertNotEquals(RunStatuses.RUNNING, db.agentRunDao().get("stale-run")!!.status)
            c.appScope.coroutineContext[Job]?.cancel()
        } finally {
            db.close()
            work.deleteRecursively()
        }
        Unit
    }
}
