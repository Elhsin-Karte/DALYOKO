package com.example.dalyoko.harness

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.SendSnapshotEntity
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SendSnapshotInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun readOrderedUserContents(db: AppDatabase, conversationId: String): List<String> {
        val out = mutableListOf<String>()
        db.query("SELECT content FROM messages WHERE conversationId = ? AND role = 'USER' ORDER BY createdAt ASC, id ASC", arrayOf(conversationId)).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    private fun readSnapshots(db: AppDatabase, conversationId: String): List<Map<String, String?>> {
        val out = mutableListOf<Map<String, String?>>()
        db.query("SELECT * FROM send_snapshots WHERE conversationId = ? ORDER BY createdAt ASC", arrayOf(conversationId)).use { c ->
            while (c.moveToNext()) {
                out += mapOf(
                    "providerLabel" to c.getString(c.getColumnIndexOrThrow("providerLabel")),
                    "endpointHost" to c.getString(c.getColumnIndexOrThrow("endpointHost")),
                    "status" to c.getString(c.getColumnIndexOrThrow("status")),
                    "attachmentManifestJson" to c.getString(c.getColumnIndexOrThrow("attachmentManifestJson")),
                )
            }
        }
        return out
    }

    private fun fakeProvider(f: suspend (ModelRequest) -> ModelResponse) = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = f(request)
    }

    private suspend fun TaskCoordinator.awaitDone(id: String): TaskState {
        val result = withTimeout(20_000) { tasks.first { it[id]?.running == false }.getValue(id) }
        while (busy(id)) yield()
        return result
    }

    private data class ProfilePair(val a: ProviderProfile, val b: ProviderProfile, val suffix: String)

    private suspend fun seedProfiles(container: AppContainer): ProfilePair {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
        val a = ProviderProfile("pa_$suffix", ProviderType.OPENAI_COMPAT, "Provider A", "https://a-$suffix.example.com/v1/", "model-a")
        val b = ProviderProfile("pb_$suffix", ProviderType.OPENAI_COMPAT, "Provider B", "https://b-$suffix.example.com/v1/", "model-b")
        container.saveProfile(a)
        container.saveProfile(b)
        container.apiKeyStore.save("sk-synthetic-a-$suffix", a.id)
        container.apiKeyStore.save("sk-synthetic-b-$suffix", b.id)
        container.selectProfile(a.id)
        val settings = container.settingsStore
        settings.setDemoMode(false)
        settings.setPermissionMode(AgentPermissionMode.CHAT)
        return ProfilePair(a, b, suffix)
    }

    private suspend fun cleanupProfiles(container: AppContainer, pair: ProfilePair?) {
        val settings = container.settingsStore
        settings.setDemoMode(false)
        settings.setPermissionMode(AgentPermissionMode.CHAT)
        container.selectProfile(DEEPSEEK_PROFILE_ID)
        pair?.let {
            runCatching { container.deleteProfile(it.a.id) }
            runCatching { container.deleteProfile(it.b.id) }
        }
    }

    @Test
    fun queuedOnProviderAAfterSwitchingToBNeverSendsToBAndBypassIsRejected() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var pair: ProfilePair? = null
        var container: AppContainer? = null
        try {
            val container = AppContainer(context, db).also { container = it }
            container.recovered.await()
            pair = seedProfiles(container)
            val (a, b) = pair

            val calls = ConcurrentHashMap<String, AtomicInteger>()
            val coordinator = TaskCoordinator(
                container, scope,
                provider = { _, plan ->
                    calls.getOrPut(plan.providerProfileId) { AtomicInteger() }.incrementAndGet()
                    fakeProvider { ModelResponse("reply from ${plan.providerProfileId}") }
                },
                loadKey = { "fake-key" },
                loadKeyForProfile = { "fake-key" },
            )
            val manager = container.sendSnapshotManager
            val cid = newId()
            val plan1 = planTurn(cid, null, emptyList(), emptyList(), "第一轮", emptyList(), a.defaultModel,
                "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = a.id)
            val snap1 = manager.createFromPlan(plan1)
            assertTrue(manager.admit(snap1.id).ok)
            assertTrue(coordinator.start(plan1.copy(sendSnapshotId = snap1.id)))
            assertEquals(RunStatuses.COMPLETED, coordinator.awaitDone(cid).outcome)
            assertEquals(1, calls[a.id]?.get())
            val run1Id = db.messageDao().getByConversation(cid).first { it.role == MessageRoles.ASSISTANT }.runId!!

            val queued = manager.createQueuedSnapshot(
                conversationId = cid, draftText = "A 下的排队消息", draftAttachments = emptyList(),
                model = a.defaultModel, thinking = "auto", permissionMode = AgentPermissionMode.CHAT,
                profileId = a.id, previousRunId = run1Id, expectedLeaf = container.repository.getConversation(cid)!!.currentLeafId,
            )

            container.selectProfile(b.id)
            val admitResult = manager.admit(queued.id)
            assertFalse("Queue bound to A must not auto-admit after switching to B", admitResult.ok)
            assertEquals(SendSnapshotStatuses.PAUSED, db.sendSnapshotDao().get(queued.id)?.status)

            val rebuilt = manager.buildPlanForSnapshot(requireNotNull(db.sendSnapshotDao().get(queued.id)))
            if (coordinator.start(rebuilt.copy(sendSnapshotId = queued.id))) {
                assertEquals(RunStatuses.FAILED, coordinator.awaitDone(cid).outcome)
            }
            assertEquals(1, calls[a.id]?.get())
            assertEquals(0, calls[b.id]?.get() ?: 0)
            assertEquals(1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })

            // A never-admitted snapshot cannot bypass review/admit even with a fresh TurnPlan.
            val neverAdmitted = manager.createFromPlan(
                planTurn(cid, container.repository.getConversation(cid), db.messageDao().getByConversation(cid), emptyList(),
                    "绕过复核", emptyList(), b.defaultModel, "auto", false,
                    permissionMode = AgentPermissionMode.CHAT, providerProfileId = b.id),
            )
            assertTrue(coordinator.start(
                planTurn(cid, container.repository.getConversation(cid), db.messageDao().getByConversation(cid), emptyList(),
                    "绕过复核", emptyList(), b.defaultModel, "auto", false,
                    permissionMode = AgentPermissionMode.CHAT, providerProfileId = b.id)
                    .copy(sendSnapshotId = neverAdmitted.id),
            ))
            assertEquals(RunStatuses.FAILED, coordinator.awaitDone(cid).outcome)
            assertEquals(0, calls[b.id]?.get() ?: 0)

            // Explicitly preparing and admitting on B works for new content.
            val freshPlanB = planTurn(cid, container.repository.getConversation(cid), db.messageDao().getByConversation(cid), emptyList(),
                "明确发给 B", emptyList(), b.defaultModel, "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = b.id)
            val snapB = manager.createFromPlan(freshPlanB)
            assertTrue(manager.admit(snapB.id).ok)
            assertTrue(coordinator.start(freshPlanB.copy(sendSnapshotId = snapB.id)))
            assertEquals(RunStatuses.COMPLETED, coordinator.awaitDone(cid).outcome)
            assertEquals(1, calls[b.id]?.get())
        } finally {
            container?.let { cleanupProfiles(it, pair) }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun admitInvalidatedByBaseUrlCredentialDeletionDemoBranchAttachmentOrIncompletePreviousRun() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var pair: ProfilePair? = null
        var tempFile: File? = null
        var container: AppContainer? = null
        try {
            val c = AppContainer(context, db)
            container = c
            c.recovered.await()
            pair = seedProfiles(c)
            val a = pair.a
            val repo = c.repository
            val manager = c.sendSnapshotManager
            val convId = repo.createConversation(a.defaultModel)

            suspend fun seedChat(): ConversationEntity = repo.getConversation(convId)!!

            suspend fun baseSnap(): SendSnapshotEntity {
                val chat = seedChat()
                val all = db.messageDao().getByConversation(chat.id)
                val plan = planTurn(chat.id, chat, all, emptyList(), "固定快照问题", emptyList(), a.defaultModel,
                    "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = a.id)
                return manager.createFromPlan(plan)
            }

            // 1. baseUrl change
            var s = baseSnap()
            c.saveProfile(a.copy(baseUrl = "https://a-moved-${pair!!.suffix}.example.com/"))
            var r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("地址"))
            c.saveProfile(a)

            // 2. credential rotation and key removal
            s = baseSnap()
            c.apiKeyStore.save("sk-synthetic-rotated-${pair!!.suffix}", a.id)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("凭据"))
            s = baseSnap()
            c.apiKeyStore.clear(a.id)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            c.apiKeyStore.save("sk-synthetic-a-${pair!!.suffix}", a.id)

            // 3. profile deleted (active provider auto-falls back to deepseek)
            s = baseSnap()
            c.deleteProfile(a.id)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("服务商"))
            c.saveProfile(a)
            c.apiKeyStore.save("sk-synthetic-a-${pair!!.suffix}", a.id)
            c.selectProfile(a.id)

            // 4. demo toggle
            s = baseSnap()
            c.settingsStore.setDemoMode(true)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("演示"))
            c.settingsStore.setDemoMode(false)

            // 5. manual branch switch
            s = baseSnap()
            val chat = seedChat()
            val alt = MessageEntity(newId(), chat.id, null, MessageRoles.USER, "另一分支根", createdAt = System.currentTimeMillis())
            repo.appendMessage(alt)
            repo.updateCurrentLeaf(chat.id, alt.id)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("分支"))

            // 6. attachment content tampered with same byte length
            val dir = File(c.context.cacheDir, "drafts").apply { mkdirs() }
            val file = File(dir, "snap-att-${UUID.randomUUID()}.txt").apply { writeText("alpha-body", Charsets.UTF_8) }
            tempFile = file
            val att = AttachmentEntity("att-${UUID.randomUUID()}", chat.id, "", "file-x", "笔记.txt", "text/plain",
                file.length(), file.absolutePath, isImage = false, createdAt = System.currentTimeMillis())
            val chatNow = repo.getConversation(chat.id)!!
            val planAtt = planTurn(chat.id, chatNow, db.messageDao().getByConversation(chat.id), emptyList(),
                "带附件", listOf(att), a.defaultModel, "auto", false,
                permissionMode = AgentPermissionMode.CHAT, providerProfileId = a.id)
            s = manager.createFromPlan(planAtt)
            file.writeText("bravo-body", Charsets.UTF_8)
            r = manager.admit(s.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("附件"))

            // 7. previous run cancelled is not a natural completion
            val cancelledRun = "run-cancelled-${UUID.randomUUID()}"
            val leaf = repo.getConversation(chat.id)!!.currentLeafId ?: alt.id
            db.agentRunDao().insert(
                com.example.dalyoko.data.local.AgentRunEntity(cancelledRun, chat.id, alt.id, RunStatuses.CANCELLED,
                    modelId = a.defaultModel, startedAt = System.currentTimeMillis(), finishedAt = System.currentTimeMillis()),
            )
            c.selectProfile(a.id)
            val qs = manager.createQueuedSnapshot(chat.id, "下一轮", emptyList(), a.defaultModel, "auto",
                AgentPermissionMode.CHAT, a.id, cancelledRun, leaf)
            r = manager.admit(qs.id)
            assertFalse(r.ok)
            assertTrue(r.reason.orEmpty(), r.reason.orEmpty().contains("自然完成"))
        } finally {
            tempFile?.delete()
            cleanupProfiles(requireNotNull(container), pair)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun demoModeInterceptsDocumentUploadNetworkToolsSummaryAndUsesDemoSandbox() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var pair: ProfilePair? = null
        val networkExecutions = AtomicInteger()
        val modelCalls = AtomicInteger()
        var sawDemoDocBlock = false
        var container: AppContainer? = null
        try {
            val container = AppContainer(context, db).also { container = it }
            container.recovered.await()
            pair = seedProfiles(container)
            val customP = pair!!.b
            // Deliberately do NOT store a key for a demo-only profile.
            container.selectProfile(customP.id)
            container.settingsStore.setDemoMode(true)
            withTimeout(5_000) { container.settingsStore.demoModeEnabled.first { it } }
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(40) }
            container.settingsStore.setPermissionMode(AgentPermissionMode.AUTO_EDIT)

            val netTool = object : Tool {
                override val spec = ToolSpec("web_fetch", "count network calls", "{}", ToolRisk.NETWORK)
                override suspend fun execute(argumentsJson: String): String {
                    networkExecutions.incrementAndGet()
                    return "SHOULD_NOT_RUN"
                }
            }
            val provider = fakeProvider { req ->
                if (req.messages.any { it.contentBlocks != null && it.contentBlocks.toString().contains("demo-offline-file") }) {
                    sawDemoDocBlock = true
                }
                when (modelCalls.getAndIncrement()) {
                    0 -> ModelResponse("先尝试联网工具", toolCalls = listOf(ToolCall("call-net", "web_fetch", "{\"url\":\"https://example.com\"}")))
                    1 -> ModelResponse("再写演示文件", toolCalls = listOf(ToolCall("call-write", "files_write", "{\"path\":\"demo/sandbox-only.txt\",\"content\":\"sandbox-body\"}")))
                    else -> ModelResponse("离线演示完成")
                }
            }
            val coordinator = TaskCoordinator(
                container, scope, provider = { _, _ -> provider }, loadKey = { null },
                tools = { listOf(FileWriteTool(), netTool) }, loadKeyForProfile = { null },
            )
            val realWorkspaceFile = File(context.filesDir, "workspace/demo/sandbox-only.txt")
            val demoWorkspaceFile = File(context.filesDir, "demo-workspace/demo/sandbox-only.txt")
            realWorkspaceFile.delete()
            demoWorkspaceFile.delete()

            val draftDir = File(context.cacheDir, "drafts").apply { mkdirs() }
            val docFile = File(draftDir, "doc-${UUID.randomUUID()}.txt").apply { writeText("合成离线文档正文") }
            val att = AttachmentEntity("att-demo-${UUID.randomUUID()}", "", "", "file-d", "合成说明.txt", "text/plain",
                docFile.length(), docFile.absolutePath, isImage = false, createdAt = System.currentTimeMillis())
            val cid = newId()
            val plan = planTurn(cid, null, emptyList(), emptyList(), "请阅读这份合成说明并总结", listOf(att),
                "model-b", "auto", true, permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = customP.id)
            assertTrue(coordinator.start(plan))
            assertEquals(RunStatuses.COMPLETED, coordinator.awaitDone(cid).outcome)

            assertEquals(0, networkExecutions.get())
            assertTrue("Model should have received local demo file id instead of uploaded remote id", sawDemoDocBlock)
            val runId = db.messageDao().getByConversation(cid).first { it.role == MessageRoles.ASSISTANT }.runId!!
            assertTrue(db.agentRunDao().getSteps(runId).none { it.kind == "UPLOAD" })
            assertTrue("Demo file must exist in demo sandbox", demoWorkspaceFile.isFile)
            assertEquals("sandbox-body", demoWorkspaceFile.readText(Charsets.UTF_8))
            assertFalse("Real default workspace must not be modified by demo", realWorkspaceFile.exists())
            assertEquals(1, db.fileSnapshotDao().getByRun(runId).size)

            // completeOnce in demo must not call the provider or require a key.
            val beforeCalls = modelCalls.get()
            val summary = coordinator.completeOnce(
                ContextCompactor.SYSTEM_PROMPT,
                ContextCompactor.buildUserPrompt("【用户】\nN4 构型线索\n"),
                model = "model-b", providerProfileId = customP.id,
            )
            assertEquals(beforeCalls, modelCalls.get())
            assertTrue(summary.contains("## 1. 用户目标与约束"))

            docFile.delete()
            demoWorkspaceFile.delete()
            File(context.filesDir, "demo-workspace/demo").delete()
        } finally {
            container?.let { cleanupProfiles(it, pair) }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun chatViewModelNormalAndInterruptSendsSendDirectlyWithoutConfirmationDialogInDemo() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        var container: AppContainer? = null
        var stagedFile: File? = null
        try {
            val c = AppContainer(context, db)
            container = c
            c.recovered.await()
            val settings = c.settingsStore
            settings.setDemoMode(true)
            settings.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(40) }
            c.selectProfile(DEEPSEEK_PROFILE_ID)

            val cid = newId()
            val vm = ChatViewModel(c, cid, fresh = true)
            try {
                vm.draft.value = "演示普通发送免确认直发"
                vm.prepare()
                withTimeout(20_000) {
                    while (vm.busy.value || c.taskCoordinator.busy(cid) || db.messageDao().getByConversation(cid)
                        .none { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" }
                    ) delay(80)
                }
                assertNull(vm.localError.value)
                assertEquals(1, db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER })
                assertEquals("", vm.draft.value)
                val firstSnaps = readSnapshots(db, cid)
                assertEquals(1, firstSnaps.size)
                assertEquals("DeepSeek", firstSnaps[0]["providerLabel"])
                assertEquals("api.deepseek.com", firstSnaps[0]["endpointHost"])
                assertEquals(SendSnapshotStatuses.CONSUMED, firstSnaps[0]["status"])

                vm.draft.value = "演示工具扫描触发长任务"
                vm.prepare()
                val startedSecond = withTimeoutOrNull(10_000) {
                    while (!c.taskCoordinator.busy(cid) ||
                        db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } < 2) delay(30)
                    true
                }
                if (startedSecond != true) {
                    val dump = db.messageDao().getByConversation(cid).map { "${it.role}:${it.content.take(30)}:${it.status}" }
                    org.junit.Assert.fail("second send did not start; localError=${vm.localError.value}; vmBusy=${vm.busy.value}; coordinatorBusy=${c.taskCoordinator.busy(cid)}; msgs=$dump")
                }

                vm.draft.value = "打断后的合成问题"
                val f = File(c.context.cacheDir, "drafts/interrupt-${UUID.randomUUID()}.txt").apply { parentFile?.mkdirs(); writeText("interrupt attachment") }
                stagedFile = f
                vm.staged.value = listOf(
                    AttachmentEntity("st-${UUID.randomUUID()}", cid, "", "local-f", "打断附件.txt", "text/plain",
                        f.length(), f.absolutePath, isImage = false, createdAt = System.currentTimeMillis()),
                )
                vm.interruptAndSendDraft()
                val completed = withTimeoutOrNull(25_000) {
                    while ("打断后的合成问题" !in readOrderedUserContents(db, cid) ||
                        db.messageDao().getByConversation(cid).count { it.role == MessageRoles.USER } < 3 ||
                        c.taskCoordinator.busy(cid)
                    ) delay(80)
                    true
                }
                if (completed != true) {
                    val dump = db.messageDao().getByConversation(cid).map { "${it.role}:${it.content.take(30)}:${it.status}:p=${it.parentId?.take(6)}:id=${it.id.take(6)}" }
                    val runs = c.database.agentRunDao().observeAll().first()
                    org.junit.Assert.fail("interrupt send did not finish; localError=${vm.localError.value}; busy=${c.taskCoordinator.busy(cid)}; vmBusy=${vm.busy.value}; runs=$runs; msgs=$dump")
                }
                delay(300)
                assertNull(vm.localError.value)
                val orderedContents = readOrderedUserContents(db, cid)
                assertEquals(
                    "user rows dump: " + db.messageDao().getByConversation(cid).map { "${it.role}:${it.content.take(24)}:${it.status}" },
                    "打断后的合成问题",
                    orderedContents.lastOrNull(),
                )
                val snaps = readSnapshots(db, cid)
                assertTrue(snaps.any { it["attachmentManifestJson"]?.contains("打断附件.txt") == true })
            } finally {
                vm.viewModelScope.cancel()
            }
        } finally {
            stagedFile?.delete()
            container?.settingsStore?.setDemoMode(false)
            container?.settingsStore?.setPermissionMode(AgentPermissionMode.CHAT)
            db.close()
        }
    }
}
