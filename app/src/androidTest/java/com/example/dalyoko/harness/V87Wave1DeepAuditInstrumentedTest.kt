package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.backup.*
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87Wave1DeepAuditInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    private fun conv(id: String, leaf: String? = "m1", title: String = "会话-$id") =
        ConversationEntity(id, title, leaf, "deepseek-chat", 100L, 100L)

    @Test
    fun b64blobPrefixedUserTextSurvivesBackupAndRestoreVerbatim(): Unit = runBlocking {
        val srcDb = newDb()
        val dstDb = newDb()
        val work = File(context.cacheDir, "w1-b64-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            srcDb.conversationDao().insert(conv("b64-c", "m2"))
            srcDb.messageDao().insertAll(listOf(
                MessageEntity("m1", "b64-c", null, MessageRoles.USER, "b64blob:SGVsbG8=", createdAt = 1L),
                MessageEntity("m2", "b64-c", "m1", MessageRoles.USER, "b64blob:%%%not-base64", createdAt = 2L),
            ))
            val zip = File(work, "b64.dalyoko")
            val exp = DalyokoBackupEngine(srcDb, context).exportBackup(zip)
            assertTrue("导出失败：${exp.error}", exp.ok)
            assertTrue(DalyokoBackupEngine(srcDb, context).verifyBackup(zip).ok)
            val res = DalyokoBackupEngine(dstDb, context).restoreBackupIntoTarget(zip, dstDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertTrue("恢复应成功但失败了：${res.reason}", res.ok)
            assertEquals("b64blob:SGVsbG8=", dstDb.messageDao().get("m1")!!.content)
            assertEquals("b64blob:%%%not-base64", dstDb.messageDao().get("m2")!!.content)
        } finally {
            srcDb.close(); dstDb.close(); work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun mergeConflictPinsAndRefsFollowConflictRemappedNode(): Unit = runBlocking {
        val srcDb = newDb()
        val dstDb = newDb()
        val work = File(context.cacheDir, "w1-merge-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            dstDb.conversationDao().insert(conv("C", "m1", "目标库旧会话"))
            dstDb.messageDao().insert(MessageEntity("m1", "C", null, MessageRoles.USER, "OLD-原始内容", createdAt = 1L))

            srcDb.conversationDao().insert(conv("C", "m1", "源库冲突会话"))
            srcDb.messageDao().insert(MessageEntity("m1", "C", null, MessageRoles.USER, "NEW-冲突新内容", createdAt = 1L))
            srcDb.contextPinDao().upsert(ContextPinEntity("p-c1", "C", "固定约束内容", "m1", "m1", 10L))
            srcDb.contextReferenceDao().upsert(ContextReferenceEntity("r-c1", "C", ContextReferenceKinds.MESSAGE, "m1", "m1", "显式引用", 11L))

            val zip = File(work, "merge.dalyoko")
            assertTrue(DalyokoBackupEngine(srcDb, context).exportBackup(zip).ok)
            val res = DalyokoBackupEngine(dstDb, context).restoreBackupIntoTarget(zip, dstDb, RestoreMode.MERGE_ORIGINAL_IDS)
            assertTrue("MERGE 恢复失败：${res.reason}", res.ok)
            val newMsg = dstDb.messageDao().getByConversation("C").first { it.content == "NEW-冲突新内容" }
            assertNotEquals("m1", newMsg.id)
            assertEquals("OLD-原始内容", dstDb.messageDao().get("m1")!!.content)

            val pinSrc = dstDb.openHelper.readableDatabase.query("SELECT sourceMessageId FROM context_pins WHERE id = 'p-c1'").use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            val refTarget = dstDb.openHelper.readableDatabase.query("SELECT targetId FROM context_references WHERE id = 'r-c1'").use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            assertEquals("冲突另存的新消息必须成为恢复 pin 的 sourceMessageId，而不是错指到旧 m1", newMsg.id, pinSrc)
            assertEquals("冲突另存的新消息必须成为恢复 ref 的 targetId", newMsg.id, refTarget)
        } finally {
            srcDb.close(); dstDb.close(); work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun independentCopyRemapsTrialBranchResultMessageId(): Unit = runBlocking {
        val srcDb = newDb()
        val dstDb = newDb()
        val work = File(context.cacheDir, "w1-trial-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
            srcDb.conversationDao().insert(ConversationEntity("c-src", "源会话", "mSrc", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("mSrc", "c-src", null, MessageRoles.USER, "源基准问题", createdAt = 1L))
            srcDb.conversationDao().insert(ConversationEntity("c-trial", "试做分支会话", "mTrial", "deepseek-chat", 1L, 2L))
            srcDb.messageDao().insert(MessageEntity("mTrial", "c-trial", null, MessageRoles.ASSISTANT, "试做分支的回答正文", status = "COMPLETED", createdAt = 2L))
            srcDb.trialGroupDao().upsert(TrialGroupEntity("g1", "c-src", "mSrc", "trial:g1", 1_000_000L, 40, "试做组", 1L))
            srcDb.trialBranchDao().upsert(
                TrialBranchEntity("b1", "g1", "A", "c-trial", "改文件", TrialStatuses.COMPLETED, null, "A结果", "mTrial", 0L, null, 1L, 1L),
            )

            val zip = File(work, "trial.dalyoko")
            assertTrue(DalyokoBackupEngine(srcDb, context).exportBackup(zip).ok)
            val res = DalyokoBackupEngine(dstDb, context).restoreBackupIntoTarget(zip, dstDb, RestoreMode.INDEPENDENT_COPY)
            assertTrue("INDEPENDENT_COPY 恢复失败：${res.reason}", res.ok)
            val rmId = dstDb.openHelper.readableDatabase.query("SELECT resultMessageId FROM trial_branches WHERE groupId IS NOT NULL").use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            assertNotNull("独立副本应恢复 trial_branches 行且保留 resultMessageId", rmId)
            assertNotEquals("独立副本 resultMessageId 不能仍指向源库旧消息 ID mTrial", "mTrial", rmId)
            val mappedMsg = dstDb.messageDao().get(rmId!!)
            assertNotNull("resultMessageId 必须指向恢复后库中真实存在的消息，实际 $rmId 查不到", mappedMsg)
            assertEquals("试做分支的回答正文", mappedMsg!!.content)
        } finally {
            srcDb.close(); dstDb.close(); work.deleteRecursively()
        }
        Unit
    }

    @Test
    fun exportCancellationNotWrappedIntoIOException(): Unit = runBlocking {
        val db = newDb()
        val zip = File(context.cacheDir, "cancel-${UUID.randomUUID().toString().take(8)}.dalyoko")
        try {
            var caught: Throwable? = null
            try {
                DalyokoBackupEngine(db, context).exportBackup(zip, afterSnapshotReadHook = { throw CancellationException("stop-export-1") })
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue("期望 CancellationException 向上传播，实际捕获到：${caught?.javaClass?.name} ($caught)", caught is CancellationException)
        } finally {
            runCatching { zip.delete() }
            db.close()
        }
        Unit
    }

    @Test
    fun exportServiceCancellationAndRetainedCopyTruthful(): Unit = runBlocking {
        val db = newDb()
        val work = File(context.cacheDir, "w1-svc-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val beforeRetained = context.cacheDir.listFiles()?.mapTo(HashSet()) { it.name } ?: emptySet()
        try {
            var cancelThrown = false
            try {
                exportChatBackupToStreams(
                    context = context, db = db, workTmpDir = File(work, "w1"),
                    openOutput = { throw CancellationException("abort-saf-write") },
                    openInput = { null },
                )
            } catch (ce: CancellationException) {
                cancelThrown = true
            }
            assertTrue("openOutput 抛出的 CancellationException 必须向上传播而不是被吞成失败 summary", cancelThrown)

            val summary = exportChatBackupToStreams(
                context = context, db = db, workTmpDir = File(work, "w2"),
                openOutput = { ByteArrayOutputStream() },
                openInput = { null },
            )
            assertFalse(summary.ok)
            assertTrue("提示必须说明临时副本保留情况：${summary.reason}", summary.reason.contains("已保留临时校验副本") || summary.reason.contains("临时副本未保留"))
            if (summary.reason.contains("已保留临时校验副本")) {
                val retained = context.cacheDir.listFiles()?.filter { it.name.startsWith("retained-unverified-backup-") && it.name !in beforeRetained } ?: emptyList()
                assertTrue("文案承诺已保留临时校验副本时磁盘必须真实存在该副本", retained.isNotEmpty() && retained.all { it.isFile && it.length() > 0L })
            }
        } finally {
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("retained-unverified-backup-") && f.name !in beforeRetained) runCatching { f.delete() }
            }
            work.deleteRecursively()
            db.close()
        }
        Unit
    }

    @Test
    fun sendSnapshotNowRefusesCancelledConsumedAndDoesNotStopHealthyRun(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        c.recovered.await()
        val settings = c.settingsStore
        settings.setDemoMode(false)
        withTimeout(5_000) { while (c.isDemoModeActive()) delay(20) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enteredProvider = CompletableDeferred<Unit>()
        val releaseProvider = CompletableDeferred<Unit>()
        val modelCalls = AtomicInteger(0)
        val fake = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                modelCalls.incrementAndGet()
                enteredProvider.complete(Unit)
                releaseProvider.await()
                return ModelResponse("后台健康运行完成")
            }
        }
        val coord = TaskCoordinator(
            container = c, scope = scope, provider = { _, _ -> fake },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
        )
        val cid = "queue-guard-conv"
        try {
            db.conversationDao().insert(ConversationEntity(cid, "队列测试会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "已有消息", createdAt = 1L))
            val convRow = db.conversationDao().get(cid)!!
            val plan1 = planTurn(cid, convRow, listOf(db.messageDao().get("m0")!!), emptyList(), "正在运行的提问", emptyList(), "deepseek-chat", "auto", false, permissionMode = com.example.dalyoko.harness.AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
            val runId = coord.startWithRunId(plan1)
            assertNotNull("健康 run 应能启动", runId)
            withTimeout(5_000) { enteredProvider.await() }

            val snap = c.sendSnapshotManager.createFromPlan(plan1, status = SendSnapshotStatuses.QUEUED)
            db.sendSnapshotDao().upsert(snap.copy(status = SendSnapshotStatuses.CANCELLED))
            val userCountBefore = db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER }

            val drainer = ChatQueueDrainer(c, scope) { coord }
            val okCancelled = drainer.sendSnapshotNow(snap.id, coord)
            assertFalse("CANCELLED 快照绝不许 sendSnapshotNow 重新发送", okCancelled)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)!!.status)
            assertTrue("拒绝不可发送快照时绝不应先把会话上健康的运行停掉", coord.busy(cid))

            db.sendSnapshotDao().upsert(snap.copy(status = SendSnapshotStatuses.CONSUMED))
            val okConsumed = drainer.sendSnapshotNow(snap.id, coord)
            assertFalse("CONSUMED 快照绝不许重复发送扣费", okConsumed)
            assertEquals(SendSnapshotStatuses.CONSUMED, db.sendSnapshotDao().get(snap.id)!!.status)
            assertTrue("拒绝 CONSUMED 快照时健康运行仍应继续", coord.busy(cid))
            assertEquals("用户消息数不得增加", userCountBefore, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
        } finally {
            releaseProvider.complete(Unit)
            scope.coroutineContext[Job]?.cancelAndJoin()
            runCatching { c.appScope.coroutineContext[Job]?.cancel() }
            delay(100)
            db.close()
        }
        Unit
    }

    @Test
    fun stopTaskCancelsRegisteredJobBeforeRunningStateWindow(): Unit = runBlocking {
        val db = newDb()
        val singleThread = Executors.newSingleThreadExecutor()
        val dispatcher = singleThread.asCoroutineDispatcher()
        val schedScope = CoroutineScope(SupervisorJob() + dispatcher)
        val blockLatch = CountDownLatch(1)
        val threadBusy = CountDownLatch(1)
        val calls = AtomicInteger(0)
        try {
            singleThread.submit {
                threadBusy.countDown()
                blockLatch.await(8, TimeUnit.SECONDS)
            }
            assertTrue(threadBusy.await(3, TimeUnit.SECONDS))
            val scheduler = PersistentTaskScheduler(
                db = db, scope = schedScope,
                executor = {
                    calls.incrementAndGet()
                    TaskRunOutcome(TaskRunOutcome.COMPLETED, "r-1")
                },
            )
            val task = scheduler.enqueue("stop-c", "草稿内容", "预算窗口任务", initialState = ScheduleStates.WAITING_BUDGET)
            assertTrue("confirmAndRun 从 WAITING_BUDGET 应接受启动", scheduler.confirmAndRun(task.id))
            // Thread still occupied by blockLatch so job is registered in activeJobs but DB state still WAITING_BUDGET.
            assertEquals(ScheduleStates.WAITING_BUDGET, db.scheduledTaskDao().get(task.id)!!.state)
            scheduler.stopTask(task.id)
            blockLatch.countDown()
            withTimeout(5_000) { while (scheduler.isActive(task.id)) delay(30) }
            delay(150)
            assertEquals("stopTask 在启动窗口返回后绝不能再执行计费 executor", 0, calls.get())
            assertEquals(ScheduleStates.INTERRUPTED, db.scheduledTaskDao().get(task.id)!!.state)
        } finally {
            blockLatch.countDown()
            schedScope.coroutineContext[Job]?.cancel()
            singleThread.shutdownNow()
            db.close()
        }
        Unit
    }

    @Test
    fun deleteFromMainThreadCleansStagedFilesAndDoesNotResurrectDraft(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        c.recovered.await()
        val tag = UUID.randomUUID().toString().take(8)
        val cid = "del-main-$tag"
        val aFile = File(context.filesDir, "queued-drafts/$tag/a.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(64) { 1 }) }
        val bFile = File(context.filesDir, "scheduled-drafts/$tag/b.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(64) { 2 }) }
        val vm = ChatViewModel(c, cid, fresh = false)
        try {
            db.conversationDao().insert(ConversationEntity(cid, "待删除会话", "m1", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1", cid, null, MessageRoles.USER, "消息", createdAt = 1L))
            db.sendSnapshotDao().upsert(
                SendSnapshotEntity(
                    id = "snap-$tag", conversationId = cid, providerProfileId = DEEPSEEK_PROFILE_ID, providerLabel = "DeepSeek",
                    baseUrl = "https://api.deepseek.com/", endpointHost = "api.deepseek.com", credentialVersion = "1",
                    model = "deepseek-chat", thinking = "off", expectedLeaf = "m1", permissionMode = "CHAT",
                    taskMode = false, policyRevision = 1L,
                    attachmentManifestJson = """[{"localPath":"${aFile.absolutePath}"}]""",
                    demoMode = false, draftText = "排队草稿", status = SendSnapshotStatuses.PAUSED, createdAt = 1L, updatedAt = 1L,
                ),
            )
            db.scheduledTaskDao().upsert(
                ScheduledTaskEntity(
                    id = "sched-$tag", conversationId = cid, snapshotId = "snap-$tag", state = ScheduleStates.PENDING_CONFIRM,
                    title = "定时任务", draftText = "定时草稿", attachmentRefsJson = """[{"localPath":"${bFile.absolutePath}"}]""",
                    providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-chat", permissionMode = "CHAT", createdAt = 1L, updatedAt = 1L,
                ),
            )

            // 1. Direct HarnessRepository.deleteConversation invoked on Main thread (like HomeViewModel / ChatViewModel)
            val repo = HarnessRepository(db)
            withContext(Dispatchers.Main) { repo.deleteConversation(cid) }
            assertNull("会话行应已删除", db.conversationDao().get(cid))
            assertFalse("Main 线程调用 deleteConversation 时快照清单引用的暂存文件也必须清理（a.bin 残留）", aFile.exists())
            assertFalse("Main 线程调用 deleteConversation 时定时任务引用的暂存文件也必须清理（b.bin 残留）", bFile.exists())

            // 2. VM delete() followed by flushDraftToDisk (called in onCleared) must never recreate persistent_drafts row
            val cid2 = "del-draft-$tag"
            db.conversationDao().insert(ConversationEntity(cid2, "草稿删除会话", null, "deepseek-flash", 1L, 1L))
            val vm2 = ChatViewModel(c, cid2, fresh = false)
            try {
                vm2.draft.value = "删除后绝不能复活的草稿文本"
                vm2.flushDraftToDisk()
                withTimeout(4_000) { while (c.persistentDraftStore.load(cid2) == null) delay(25) }
                assertTrue("删除前应确有落盘草稿行（前置条件）", c.persistentDraftStore.load(cid2) != null)
                vm2.delete { }
                withTimeout(8_000) { while (db.conversationDao().get(cid2) != null) delay(30) }
                delay(300)
                vm2.flushDraftToDisk()
                withTimeoutOrNull(1_500) { while (c.persistentDraftStore.load(cid2) == null) delay(25) }
                assertNull("删除会话后 flushDraftToDisk（onCleared 路径）绝不能重新写入孤儿 persistent_drafts 行", c.persistentDraftStore.load(cid2))
            } finally {
                vm2.viewModelScope.cancel()
            }
        } finally {
            vm.viewModelScope.cancel()
            runCatching { c.appScope.coroutineContext[Job]?.cancel() }
            aFile.delete(); bFile.delete()
            aFile.parentFile?.delete(); bFile.parentFile?.delete()
            db.close()
        }
        Unit
    }

    @Test
    fun restorePermissionModeDomainValidationAndBundleRejection(): Unit = runBlocking {
        val settings = SettingsStore(context)
        val prevMode = settings.permissionMode.first()
        val prevDaily = settings.dailyBudgetMicros.first()
        val prevRate = settings.usdToCnyRate.first()
        try {
            // Fresh pm-clear state has policyMigratedKey absent -> previously restore left mode CHAT despite writing permission_mode
            settings.restoreWhitelistedPreferences(mapOf("permission_mode" to "str:auto_edit"))
            val snap = settings.policySnapshot()
            assertEquals("恢复 permission_mode 后 policySnapshot().mode 必须真实生效为 AUTO_EDIT（不能被 policyMigratedKey 掩盖）", AgentPermissionMode.AUTO_EDIT, snap.mode)
            assertTrue("策略修订号必须递增", snap.revision > 0L)

            val badValues = listOf(
                mapOf("daily_budget_micros" to "long:-500"),
                mapOf("usd_to_cny_rate" to "str:abc"),
                mapOf("permission_mode" to "str:super_admin"),
                mapOf("task_max_requests" to "int:9999"),
                mapOf("context_window_tokens" to "int:12345"),
                mapOf("max_output_tokens_budget" to "int:99999"),
            )
            for (bad in badValues) {
                val err = runCatching { settings.restoreWhitelistedPreferences(bad) }.exceptionOrNull()
                assertTrue("非法偏好 $bad 必须抛 IllegalArgumentException 拒绝，实际 $err", err is IllegalArgumentException)
            }
            assertEquals("非法写入失败后原有预算不被破坏", prevDaily, settings.dailyBudgetMicros.first())

            // FullMigrationEngine verify must reject bundle with domain-invalid preference before any restore
            val srcDb = newDb()
            val dstDb = newDb()
            val work = File(context.cacheDir, "w1-pref-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            try {
                srcDb.conversationDao().insert(conv("pref-c"))
                val wsSrc = File(work, "ws").apply { mkdirs(); File(this, "ok.txt").writeText("x") }
                val origZip = File(work, "orig.zip")
                assertTrue(FullMigrationEngine.exportFullMigration(origZip, srcDb, wsSrc, settings, context).ok)
                val badZip = File(work, "badpref.zip")
                rewriteZipEntry(origZip, badZip, "preferences.json", """{"usd_to_cny_rate":"str:abc"}""".toByteArray(Charsets.UTF_8))
                val v = FullMigrationEngine.verifyFullMigration(badZip, dstDb)
                assertFalse("域值非法（汇率 abc）的迁移包 verifyFullMigration 必须拒绝", v.ok)
                assertTrue("拒绝原因应指出偏好：${v.reason}", v.reason.contains("偏好"))
            } finally {
                srcDb.close(); dstDb.close(); work.deleteRecursively()
            }
        } finally {
            runCatching { settings.setPermissionMode(prevMode) }
            runCatching { settings.setDailyBudgetMicros(prevDaily) }
            runCatching { settings.setUsdToCnyRate(prevRate) }
        }
        Unit
    }

    @Test
    fun taskCoordinatorOldCompletionDoesNotFlipNewRunRunningFalse(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        c.recovered.await()
        c.settingsStore.setDemoMode(false)
        withTimeout(5_000) { while (c.isDemoModeActive()) delay(20) }
        try {
            var overwritesSeen = 0
            repeat(20) { round ->
                val cid = "tc-race-$round-${UUID.randomUUID().toString().take(6)}"
                db.conversationDao().insert(ConversationEntity(cid, "并发测试", null, "deepseek-chat", 1L, 1L))
                val run1Entered = CompletableDeferred<Unit>()
                val run1Release = CompletableDeferred<Unit>()
                val run2Entered = CompletableDeferred<Unit>()
                val run2Release = CompletableDeferred<Unit>()
                val calls = AtomicInteger(0)
                val fake = object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                        if (calls.incrementAndGet() == 1) {
                            run1Entered.complete(Unit)
                            run1Release.await()
                        } else {
                            run2Entered.complete(Unit)
                            run2Release.await()
                        }
                        return ModelResponse("回复-$round")
                    }
                }
                val iterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val coord = TaskCoordinator(
                    container = c, scope = iterScope, provider = { _, _ -> fake },
                    loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
                )
                try {
                    val convRow = db.conversationDao().get(cid)!!
                    val plan1 = planTurn(cid, convRow, emptyList(), emptyList(), "第一轮问题 $round", emptyList(), "deepseek-chat", "auto", false, permissionMode = com.example.dalyoko.harness.AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
                    val r1 = coord.startWithRunId(plan1)
                    assertNotNull(r1)
                    withTimeout(5_000) { run1Entered.await() }
                    run1Release.complete(Unit)
                    val winner = AtomicReference<String?>(null)
                    val spinUntil = System.currentTimeMillis() + 3_000L
                    val threads = (1..6).map {
                        async(Dispatchers.IO) {
                            while (System.currentTimeMillis() < spinUntil && winner.get() == null) {
                                val fc = db.conversationDao().get(cid) ?: continue
                                val msgs = db.messageDao().getByConversation(cid)
                                val p2 = planTurn(cid, fc, msgs, emptyList(), "第二轮紧接问题 $round", emptyList(), "deepseek-chat", "auto", false, permissionMode = com.example.dalyoko.harness.AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID)
                                val id = coord.startWithRunId(p2)
                                if (id != null) winner.compareAndSet(null, id)
                            }
                        }
                    }
                    withTimeout(5_000) { run2Entered.await() }
                    threads.forEach { it.join() }
                    delay(25)
                    val st = coord.tasks.value[cid]
                    if (st != null && st.runId == winner.get() && !st.running) overwritesSeen++
                } finally {
                    run1Release.complete(Unit)
                    run2Release.complete(Unit)
                    iterScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
            assertEquals("run2 仍阻塞在模型调用中时，旧 run1 的 invokeOnCompletion 绝不能把 run2 翻成 running=false（观察到次数）", 0, overwritesSeen)
        } finally {
            runCatching { c.appScope.coroutineContext[Job]?.cancel() }
            db.close()
        }
        Unit
    }

    private fun rewriteZipEntry(src: File, dst: File, targetName: String, newBytes: ByteArray) {
        ZipInputStream(src.inputStream().buffered()).use { zin ->
            ZipOutputStream(dst.outputStream().buffered()).use { zos ->
                var e = zin.nextEntry
                while (e != null) {
                    val bytes = if (e.name == targetName) {
                        newBytes
                    } else {
                        val baos = ByteArrayOutputStream()
                        zin.copyTo(baos)
                        baos.toByteArray()
                    }
                    zos.putNextEntry(ZipEntry(e.name))
                    zos.write(bytes)
                    zos.closeEntry()
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }
        }
    }
}
