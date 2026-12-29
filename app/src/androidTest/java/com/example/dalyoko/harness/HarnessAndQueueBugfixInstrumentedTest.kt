package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HarnessAndQueueBugfixInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun inMemoryDb(): AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = f(request)
    }

    @Test
    fun schedulerCancelledJobRegistryCannotOrphanNextRunningJob(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calls = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val firstCleaning = CompletableDeferred<Unit>()
        val releaseFirstCleanup = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val secondCancelled = AtomicBoolean(false)
        val scheduler = PersistentTaskScheduler(
            db = db, scope = scope,
            executor = { _ ->
                val n = calls.incrementAndGet()
                when (n) {
                    1 -> {
                        firstEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                firstCleaning.complete(Unit)
                                releaseFirstCleanup.await()
                            }
                        }
                    }
                    2 -> {
                        secondEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (c: CancellationException) {
                            secondCancelled.set(true)
                            throw c
                        }
                    }
                    else -> Unit
                }
                TaskRunOutcome(TaskRunOutcome.COMPLETED, "r-$n")
            },
        )
        try {
            val t = scheduler.enqueue("conv-reg-1", "测试任务", "并发注册测试", initialState = ScheduleStates.PENDING_CONFIRM)
            assertTrue(scheduler.confirmAndRun(t.id))
            withTimeout(3_000) { firstEntered.await() }
            assertTrue(scheduler.isActive(t.id))

            scheduler.stopTask(t.id)
            withTimeout(3_000) { firstCleaning.await() }
            assertEquals(ScheduleStates.INTERRUPTED, scheduler.get(t.id)!!.state)

            assertTrue("第二次确认应立即受理", scheduler.confirmAndRun(t.id))
            withTimeout(3_000) { secondEntered.await() }
            assertTrue("第二个执行器在跑时 isActive 必须为 true（不能还指向已死的旧 job）", scheduler.isActive(t.id))

            scheduler.stopTask(t.id)
            withTimeout(3_000) {
                while (!secondCancelled.get()) delay(20)
            }
            assertTrue(secondCancelled.get())
        } finally {
            releaseFirstCleanup.complete(Unit)
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun schedulerStaleCancelledJobCannotOverwriteNewJobRunningState(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calls = AtomicInteger(0)
        val staleCatchEntered = CompletableDeferred<Unit>()
        val releaseStaleCatch = CompletableDeferred<Unit>()
        val secondExecutorStarted = CompletableDeferred<Unit>()
        val scheduler = PersistentTaskScheduler(
            db = db, scope = scope,
            executor = { _ ->
                val n = calls.incrementAndGet()
                if (n == 1) {
                    try {
                        delay(Long.MAX_VALUE)
                    } catch (c: CancellationException) {
                        staleCatchEntered.complete(Unit)
                        withContext(kotlinx.coroutines.NonCancellable) { releaseStaleCatch.await() }
                        throw c
                    }
                }
                secondExecutorStarted.complete(Unit)
                awaitCancellation()
                TaskRunOutcome(TaskRunOutcome.COMPLETED)
            },
        )
        try {
            val t = scheduler.enqueue("conv-reg-2", "状态保护测试", "状态保护测试", initialState = ScheduleStates.PENDING_CONFIRM)
            assertTrue(scheduler.confirmAndRun(t.id))
            withTimeout(3_000) {
                while (db.scheduledTaskDao().get(t.id)?.state != ScheduleStates.RUNNING) delay(20)
            }
            scheduler.stopTask(t.id)
            withTimeout(3_000) { staleCatchEntered.await() }

            assertTrue(scheduler.confirmAndRun(t.id))
            withTimeout(3_000) { secondExecutorStarted.await() }
            assertEquals(ScheduleStates.RUNNING, db.scheduledTaskDao().get(t.id)?.state)

            releaseStaleCatch.complete(Unit)
            delay(600)
            assertEquals("旧 job 的取消收尾不得把新 job 的 RUNNING 覆盖为 INTERRUPTED", ScheduleStates.RUNNING, db.scheduledTaskDao().get(t.id)?.state)
        } finally {
            releaseStaleCatch.complete(Unit)
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun schedulerConcurrentConfirmStartsExecutorAtMostOnce(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executorCalls = AtomicInteger(0)
        val executorEntered = CompletableDeferred<Unit>()
        val scheduler = PersistentTaskScheduler(
            db = db, scope = scope,
            executor = { _ ->
                executorCalls.incrementAndGet()
                executorEntered.complete(Unit)
                delay(400)
                TaskRunOutcome(TaskRunOutcome.COMPLETED, "only-one")
            },
        )
        try {
            val t = scheduler.enqueue("conv-reg-3", "并发点击", "并发点击", initialState = ScheduleStates.PENDING_CONFIRM)
            val startGate = CompletableDeferred<Unit>()
            val results = kotlinx.coroutines.coroutineScope {
                val deferreds = (1..8).map {
                    async(Dispatchers.IO) { startGate.await(); scheduler.confirmAndRun(t.id) }
                }
                startGate.complete(Unit)
                deferreds.map { it.await() }
            }
            assertEquals("并发点击确认只能有一个受理者，其余返回 false", 1, results.count { it })
            withTimeout(3_000) { executorEntered.await() }
            delay(800)
            assertEquals(1, executorCalls.get())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun schedulerRecoverOnStartupLeavesLiveInProcessTaskRunning(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executorEntered = CompletableDeferred<Unit>()
        val scheduler = PersistentTaskScheduler(
            db = db, scope = scope,
            executor = { _ ->
                executorEntered.complete(Unit)
                awaitCancellation()
                TaskRunOutcome(TaskRunOutcome.COMPLETED)
            },
        )
        var taskId: String? = null
        try {
            val t = scheduler.enqueue("conv-rec-1", "后台唤醒", "后台唤醒不误判", initialState = ScheduleStates.PENDING_CONFIRM)
            taskId = t.id
            assertTrue(scheduler.confirmAndRun(t.id))
            withTimeout(3_000) { executorEntered.await() }
            assertEquals(ScheduleStates.RUNNING, scheduler.get(t.id)!!.state)

            scheduler.recoverOnStartup()
            assertEquals("本进程仍在运行的任务不得被后台唤醒恢复逻辑标成结果待核对", ScheduleStates.RUNNING, scheduler.get(t.id)!!.state)
            assertTrue(scheduler.isActive(t.id))
        } finally {
            taskId?.let { scheduler.stopTask(it) }
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    private fun cancelWakeJob() {
        context.getSystemService(android.app.job.JobScheduler::class.java)?.cancel(PersistentTaskScheduler.WAKE_JOB_ID)
    }

    @Test
    fun scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun(): Unit = runBlocking {
        val db = inMemoryDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevMode = settings.permissionMode.first()
        val cid = "sched-stale-conv-${UUID.randomUUID().toString().take(8)}"
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            container.selectProfile(DEEPSEEK_PROFILE_ID)
            settings.setDemoMode(false)
            // Ensure missing key for built-in DeepSeek would not reach network; force resolveKey failure via deleted custom profile instead:
            val badProfileId = "missing_prof_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val p = ProviderProfile(badProfileId, ProviderType.OPENAI_COMPAT, "临时失效源", "https://missing-${UUID.randomUUID().toString().take(8)}.example.com/v1/", "mock-model")
            container.saveProfile(p)
            container.deleteProfile(badProfileId)
            db.conversationDao().insert(ConversationEntity(cid, "已有历史会话", "m-old-a", "mock-model", 1L, 1L))
            db.messageDao().insert(MessageEntity("m-old-u", cid, null, MessageRoles.USER, "旧问题", createdAt = 10L))
            db.messageDao().insert(MessageEntity("m-old-a", cid, "m-old-u", MessageRoles.ASSISTANT, "旧回答", runId = "old-run", status = "COMPLETED", createdAt = 11L))
            db.agentRunDao().insert(AgentRunEntity("old-run", cid, "m-old-u", RunStatuses.COMPLETED, null, "mock-model", 10L, 20L, false))

            val task = container.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "定时任务新提问", title = "定时任务新提问",
                providerProfileId = badProfileId, model = "mock-model", permissionMode = "CHAT",
                initialState = ScheduleStates.PENDING_CONFIRM,
            )
            assertTrue(container.persistentTaskScheduler.confirmAndRun(task.id))
            withTimeout(15_000) {
                while (true) {
                    val st = container.persistentTaskScheduler.get(task.id)!!.state
                    if (st != ScheduleStates.RUNNING && st != ScheduleStates.PENDING_CONFIRM) break
                    delay(50)
                }
            }
            withTimeoutOrNull(5_000) { while (container.persistentTaskScheduler.isActive(task.id)) delay(50) }
            val after = container.persistentTaskScheduler.get(task.id)!!
            assertNotEquals("本次没落库失败绝不能用旧 COMPLETED 结果冒充成功", ScheduleStates.COMPLETED, after.state)
            assertNotEquals("old-run", after.lastRunId)
            assertEquals(2, db.messageDao().getByConversation(cid).size)
        } finally {
            cancelWakeJob()
            settings.setDemoMode(prevDemo)
            settings.setPermissionMode(prevMode)
            if (prevDemo) withTimeoutOrNull(3_000) { while (!container.isDemoModeActive()) delay(30) }
            db.close()
        }
    }

    @Test
    fun scheduledTaskDurableAttachmentsPreservedAcrossRunsAndMissingRefsRejected(): Unit = runBlocking {
        val db = inMemoryDb()
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevMode = settings.permissionMode.first()
        val cid = "sched-att-conv-${UUID.randomUUID().toString().take(8)}"
        val vm = ChatViewModel(container, cid, fresh = false)
        var stagedFile: File? = null
        try {
            container.recovered.await()
            container.selectProfile(DEEPSEEK_PROFILE_ID)
            settings.setDemoMode(true)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(30) }
            db.conversationDao().insert(ConversationEntity(cid, "定时附件会话", null, "deepseek-flash", 1L, 1L))

            val draftDir = File(context.cacheDir, "drafts").apply { mkdirs() }
            val f = File(draftDir, "sched-staged-${UUID.randomUUID()}.txt").apply { writeText("SCHEDULED_ATTACHMENT_BODY") }
            stagedFile = f
            val stagedId = UUID.randomUUID().toString()
            vm.draft.value = "请分析我附上的文件"
            vm.staged.value = listOf(
                AttachmentEntity(
                    id = stagedId, conversationId = cid, messageId = "", fileId = stagedId,
                    fileName = "定时附件.txt", mimeType = "text/plain", sizeBytes = f.length(),
                    localPath = f.absolutePath, isImage = false, createdAt = System.currentTimeMillis(),
                ),
            )
            vm.enqueueCurrentDraftToPersistentSchedule()
            val task = withTimeout(10_000) {
                var found = container.database.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                while (found == null) {
                    delay(60)
                    found = container.database.scheduledTaskDao().getAll().firstOrNull { it.conversationId == cid }
                }
                found
            }

            assertTrue(container.persistentTaskScheduler.confirmAndRun(task.id))
            withTimeout(25_000) {
                while (container.persistentTaskScheduler.get(task.id)!!.state != ScheduleStates.COMPLETED) delay(100)
            }
            withTimeoutOrNull(5_000) { while (container.persistentTaskScheduler.isActive(task.id)) delay(50) }
            val attached1 = db.attachmentDao().getByConversation(cid).filter { it.fileName == "定时附件.txt" }
            assertEquals("定时任务必须把用户附加的暂存附件带入消息并落 attachmentDao", 1, attached1.size)
            assertEquals("SCHEDULED_ATTACHMENT_BODY", File(attached1.single().localPath!!).readText())

            // Re-run the same durable task a second time: durable attachment source must not have been deleted by first commit.
            container.database.scheduledTaskDao().upsert(
                container.persistentTaskScheduler.get(task.id)!!.copy(state = ScheduleStates.PENDING_CONFIRM),
            )
            assertTrue(container.persistentTaskScheduler.confirmAndRun(task.id))
            withTimeout(25_000) {
                while (container.persistentTaskScheduler.isActive(task.id) || container.persistentTaskScheduler.get(task.id)!!.state == ScheduleStates.PENDING_CONFIRM) delay(100)
            }
            assertEquals(ScheduleStates.COMPLETED, container.persistentTaskScheduler.get(task.id)!!.state)
            assertEquals(2, db.attachmentDao().getByConversation(cid).count { it.fileName == "定时附件.txt" })

            // Missing durable ref must fail loudly instead of silently sending without the file.
            val missingPath = File(File(context.filesDir, "scheduled-drafts/nonexistent"), "gone.txt").absolutePath
            val refsJson = """[{"id":"missing-att","fileName":"gone.txt","mimeType":"text/plain","sizeBytes":12,"localPath":"$missingPath","isImage":false}]"""
            val t2 = container.persistentTaskScheduler.enqueue(
                conversationId = cid, draftText = "带缺失附件的任务", title = "缺失附件任务",
                attachmentRefsJson = refsJson, providerProfileId = DEEPSEEK_PROFILE_ID, model = "deepseek-flash",
                permissionMode = "CHAT", initialState = ScheduleStates.PENDING_CONFIRM,
            )
            assertTrue(container.persistentTaskScheduler.confirmAndRun(t2.id))
            withTimeout(15_000) {
                while (true) {
                    val st = container.persistentTaskScheduler.get(t2.id)!!.state
                    if (st != ScheduleStates.RUNNING && st != ScheduleStates.PENDING_CONFIRM) break
                    delay(60)
                }
            }
            withTimeoutOrNull(5_000) { while (container.persistentTaskScheduler.isActive(t2.id)) delay(50) }
            val after2 = container.persistentTaskScheduler.get(t2.id)!!
            assertNotEquals("附件已缺失时绝不能静默丢掉附件后照常执行成功", ScheduleStates.COMPLETED, after2.state)
        } finally {
            cancelWakeJob()
            runCatching { vm.viewModelScope.cancel() }
            stagedFile?.delete()
            settings.setDemoMode(prevDemo)
            settings.setPermissionMode(prevMode)
            withTimeoutOrNull(3_000) { while (container.taskCoordinator.busy(cid)) delay(50) }
            db.close()
        }
    }

    @Test
    fun interruptAndSendDraftTimeoutRestoresDraftAndStaged(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevMode = settings.permissionMode.first()
        val cid = "interrupt-draft-conv-${UUID.randomUUID().toString().take(8)}"
        val coordinator = TaskCoordinator(
            container = container, scope = scope,
            provider = { _, _ ->
                fakeProvider {
                    withContext(kotlinx.coroutines.NonCancellable) { delay(6_500) }
                    ModelResponse("不应出现的迟到回答")
                }
            },
            loadKey = { "synthetic-demo" },
            tools = { emptyList() },
        )
        val vm = ChatViewModel(container, cid, fresh = true, coordinatorOverride = coordinator)
        var stagedFile: File? = null
        try {
            container.recovered.await()
            settings.setDemoMode(true)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(30) }
            val firstPlan = planTurn(cid, null, emptyList(), emptyList(), "第一轮长任务", emptyList(), "mock", "auto", false, permissionMode = AgentPermissionMode.CHAT)
            assertTrue(coordinator.start(firstPlan))
            withTimeout(5_000) { while (!coordinator.busy(cid)) delay(30) }
            // Wait until model call started
            withTimeout(5_000) { while (coordinator.tasks.value[cid]?.step != "等待模型回复" && coordinator.tasks.value[cid]?.streamingContent.isNullOrEmpty()) delay(30) }
            delay(400)

            val f = File(File(context.cacheDir, "drafts"), "int-att-${UUID.randomUUID()}.txt").apply { parentFile?.mkdirs(); writeText("附件正文") }
            stagedFile = f
            val att = AttachmentEntity(
                id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "x",
                fileName = "草稿附件.txt", mimeType = "text/plain", sizeBytes = f.length(), localPath = f.absolutePath,
                createdAt = System.currentTimeMillis(),
            )
            vm.draft.value = "打断超时也不能弄丢的草稿"
            vm.staged.value = listOf(att)
            vm.interruptAndSendDraft()
            var waitedMs = 0
            while (vm.localError.value == null && waitedMs < 7_000) {
                delay(50)
                waitedMs += 50
            }
            assertNotNull("应在等待超时后给出提示", vm.localError.value)
            assertEquals("打断等待超时返回时必须恢复草稿文本", "打断超时也不能弄丢的草稿", vm.draft.value)
            assertEquals("打断等待超时返回时必须恢复暂存附件", 1, vm.staged.value.size)
            assertEquals(att.id, vm.staged.value.single().id)
            withTimeoutOrNull(10_000) { while (coordinator.busy(cid)) delay(80) }
        } finally {
            runCatching { vm.viewModelScope.cancel() }
            scope.coroutineContext.job.cancelAndJoin()
            stagedFile?.delete()
            settings.setDemoMode(prevDemo)
            settings.setPermissionMode(prevMode)
            db.close()
        }
    }

    private suspend fun seedSyntheticCustomProfile(container: AppContainer, suffix: String): String {
        val pid = "prof_$suffix"
        container.saveProfile(ProviderProfile(pid, ProviderType.OPENAI_COMPAT, "合成测试源", "https://$suffix.example.com/v1/", "mock-model"))
        container.apiKeyStore.save("sk-synthetic-$suffix", pid)
        container.selectProfile(pid)
        withTimeout(5_000) {
            while (container.settingsStore.activeProviderId.first() != pid || container.activeProfile.value.id != pid) delay(30)
        }
        return pid
    }

    private suspend fun cleanupSyntheticCustomProfile(container: AppContainer, pid: String) {
        runCatching { container.deleteProfile(pid) }
        runCatching { container.selectProfile(DEEPSEEK_PROFILE_ID) }
    }

    @Test
    fun prepareFailureBeforeCommitRestoresDraftAndAttachments(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevMode = settings.permissionMode.first()
        val suffix = "q1${UUID.randomUUID().toString().replace("-", "").take(10)}"
        var pid: String? = null
        var vm: ChatViewModel? = null
        var stagedFile: File? = null
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            pid = seedSyntheticCustomProfile(container, suffix)
            val cid = "precommit-normal-${UUID.randomUUID().toString().take(8)}"
            val brokenCoordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fakeProvider { ModelResponse("不应调用到模型") } },
                loadKey = { null },
                loadKeyForProfile = { null },
                tools = { emptyList() },
            )
            val model = ChatViewModel(container, cid, fresh = true, coordinatorOverride = brokenCoordinator)
            vm = model
            val f = File(File(context.cacheDir, "drafts"), "pre-att-${UUID.randomUUID()}.txt").apply { parentFile?.mkdirs(); writeText("草稿附件内容") }
            stagedFile = f
            val att = AttachmentEntity(
                id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "x",
                fileName = "提问附件.txt", mimeType = "text/plain", sizeBytes = f.length(), localPath = f.absolutePath,
                createdAt = System.currentTimeMillis(),
            )
            model.draft.value = "不能被吞掉的提问"
            model.staged.value = listOf(att)
            model.prepare(reviewConfirmed = true)
            var waitedMs = 0
            while ((model.busy.value || brokenCoordinator.busy(cid) || brokenCoordinator.tasks.value[cid]?.outcome == null) && waitedMs < 10_000) {
                delay(40)
                waitedMs += 40
            }
            delay(800)
            assertEquals(0, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
            assertEquals("未落库失败必须恢复草稿文本，不能清空后无声丢失", "不能被吞掉的提问", model.draft.value)
            assertEquals(1, model.staged.value.size)
            assertNotNull(model.localError.value)
        } finally {
            vm?.let { runCatching { it.viewModelScope.cancel() } }
            scope.coroutineContext.job.cancelAndJoin()
            stagedFile?.delete()
            pid?.let { cleanupSyntheticCustomProfile(container, it) }
            settings.setDemoMode(prevDemo)
            settings.setPermissionMode(prevMode)
            db.close()
        }
    }

    @Test
    fun queueDrainFailureBeforeCommitRequeuesPausedItemAndKeepsFilesAndCanResend(): Unit = runBlocking {
        val db = inMemoryDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val container = AppContainer(context, db)
        val settings = container.settingsStore
        val prevDemo = settings.demoModeEnabled.first()
        val prevMode = settings.permissionMode.first()
        val suffix = "q2${UUID.randomUUID().toString().replace("-", "").take(10)}"
        var pid: String? = null
        var vm: ChatViewModel? = null
        var vm2: ChatViewModel? = null
        var stagedFile: File? = null
        try {
            container.recovered.await()
            settings.setDemoMode(false)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            pid = seedSyntheticCustomProfile(container, suffix)
            val cid = "precommit-queue-${UUID.randomUUID().toString().take(8)}"
            val brokenCoordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fakeProvider { ModelResponse("不应调用到模型") } },
                loadKey = { null },
                loadKeyForProfile = { null },
                tools = { emptyList() },
            )
            val model = ChatViewModel(container, cid, fresh = true, coordinatorOverride = brokenCoordinator)
            vm = model
            val pngBytes = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(24) { (it + 1).toByte() }
            val f = File(File(context.cacheDir, "drafts"), "q-att-${UUID.randomUUID()}.png").apply { parentFile?.mkdirs(); writeBytes(pngBytes) }
            stagedFile = f
            model.draft.value = "排队附件提问"
            model.staged.value = listOf(
                AttachmentEntity(
                    id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "x",
                    fileName = "排队附件.png", mimeType = "image/png", sizeBytes = f.length(), localPath = f.absolutePath,
                    isImage = true, createdAt = System.currentTimeMillis(),
                ),
            )
            model.enqueueDraft()
            var waitedMs = 0
            while (brokenCoordinator.tasks.value[cid]?.outcome == null && waitedMs < 12_000) {
                delay(50)
                waitedMs += 50
            }
            assertNotNull("队列自动续发应确实进入 TaskCoordinator 执行（不能在准入前就被夹具弄丢）", brokenCoordinator.tasks.value[cid]?.outcome)
            assertEquals("FAILED", brokenCoordinator.tasks.value[cid]?.outcome)
            waitedMs = 0
            while (brokenCoordinator.busy(cid) && waitedMs < 5_000) {
                delay(50)
                waitedMs += 50
            }
            delay(1_200)
            val qRows = db.queuedSendDao().getByConversation(cid)
            assertEquals("未提交成功的队列消息不得静默从队列消失（draft=${model.draft.value}, err=${model.localError.value}）", 1, qRows.size)
            assertFalse(brokenCoordinator.busy(cid))
            val snap = container.database.sendSnapshotDao().get(qRows.single().snapshotId)!!
            assertEquals(SendSnapshotStatuses.PAUSED, snap.status)
            assertNotNull(snap.pauseReason)
            assertEquals(0, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })

            // Now resend the requeued item via a healthy coordinator; attachment file must still exist on disk.
            val goodCoordinator = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fakeProvider { ModelResponse("定时/队列恢复回答完成") } },
                loadKey = { "sk-synthetic-ok" },
                loadKeyForProfile = { "sk-synthetic-ok" },
                tools = { emptyList() },
            )
            val healthyVm = ChatViewModel(container, cid, fresh = false, coordinatorOverride = goodCoordinator)
            vm2 = healthyVm
            healthyVm.sendQueuedNow(snap.id)
            var rWait = 0
            while ((goodCoordinator.busy(cid) || !db.attachmentDao().getByConversation(cid).any { it.fileName == "排队附件.png" }) && rWait < 12_000) {
                delay(80)
                rWait += 80
            }
            val snapNow = container.database.sendSnapshotDao().get(snap.id)
            assertTrue(
                "重发后应落附件与任务执行；err=${healthyVm.localError.value}; snap=${snapNow?.status}/${snapNow?.pauseReason}; " +
                    "runs=${db.agentRunDao().observeAll().let { kotlinx.coroutines.runBlocking { it.first() } }.map { it.status + ':' + it.error }}; " +
                    "msgs=${db.messageDao().getByConversation(cid).map { it.role + ':' + it.content.take(20) }}; q=${db.queuedSendDao().getByConversation(cid)}",
                db.attachmentDao().getByConversation(cid).any { it.fileName == "排队附件.png" },
            )
            withTimeout(10_000) {
                while (db.queuedSendDao().getByConversation(cid).isNotEmpty() || goodCoordinator.busy(cid)) delay(80)
            }
            val userRows = db.messageDao().getByConversation(cid).filter { it.role == MessageRoles.USER }
            assertTrue(userRows.any { it.content == "排队附件提问" })
            val savedAtt = db.attachmentDao().getByConversation(cid).first { it.fileName == "排队附件.png" }
            assertTrue("队列附件字节必须完整保留并落库", File(savedAtt.localPath!!).readBytes().contentEquals(pngBytes))
        } finally {
            vm?.let { runCatching { it.viewModelScope.cancel() } }
            vm2?.let { runCatching { it.viewModelScope.cancel() } }
            scope.coroutineContext.job.cancelAndJoin()
            stagedFile?.delete()
            pid?.let { cleanupSyntheticCustomProfile(container, it) }
            settings.setDemoMode(prevDemo)
            settings.setPermissionMode(prevMode)
            db.close()
        }
    }
}
