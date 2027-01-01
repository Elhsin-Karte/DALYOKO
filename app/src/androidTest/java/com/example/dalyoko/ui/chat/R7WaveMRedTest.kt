package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskCoordinator
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveMRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private class Guard(
        private val s: SettingsStore,
        private val demo: Boolean,
        private val perm: AgentPermissionMode,
        private val provider: String,
        private val model: String,
    ) {
        suspend fun restore() {
            runCatching { s.setDemoMode(demo) }
            runCatching { s.setPermissionMode(perm) }
            runCatching { s.selectActiveProvider(provider, model) }
        }
    }

    private suspend fun guard(c: AppContainer): Guard = Guard(
        c.settingsStore, c.settingsStore.demoModeEnabled.first(), c.settingsStore.permissionMode.first(),
        c.settingsStore.activeProviderId.first(), c.settingsStore.defaultModel.first(),
    )

    private val cleanupVms = mutableListOf<ChatViewModel>()
    private val cleanupFiles = mutableListOf<File>()

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        afterPrepareSnapshotBeforeReviewHookForTest = null
        afterInterruptSnapshotBeforeStartHookForTest = null
        afterRestoreClearBeforeMainHookForTest = null
        afterRetryCopyHookForTest = null
        afterScheduledDraftCopyHookForTest = null
        cleanupVms.forEach { vm -> runCatching { withTimeout(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } } }
        cleanupVms.clear()
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching { withTimeout(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        cleanupFiles.forEach { runCatching { it.delete() } }
        cleanupFiles.clear()
        g.restore()
        db.close()
    }

    private fun makeAttFile(cid: String, name: String, content: String): Pair<File, AttachmentEntity> {
        val f = File(File(context.cacheDir, "drafts"), "r7wm-${UUID.randomUUID().toString().take(8)}-$name")
        f.parentFile?.mkdirs()
        f.writeText(content, Charsets.UTF_8)
        cleanupFiles.add(f)
        val att = AttachmentEntity(
            id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "local-${f.name}",
            fileName = name, mimeType = "text/plain", sizeBytes = f.length(), localPath = f.absolutePath,
            isImage = false, createdAt = System.currentTimeMillis(),
        )
        return f to att
    }

    private fun countingModel(counter: AtomicInteger): ModelProvider = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
            counter.incrementAndGet()
            return ModelResponse(content = "合成回复-${counter.get()}")
        }
    }

    private fun rawCount(db: AppDatabase, sql: String, args: Array<Any?> = emptyArray()): Int =
        db.query(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    @Test
    fun t39_reviewWindowNewTextKeepsBInComposerAndPersistsB(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val cid = "c-wm-t39"
        var vm: ChatViewModel? = null
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val (_, attA) = makeAttFile(cid, "t39-a.txt", "method-content")
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = viewModel
            cleanupVms.add(viewModel)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterPrepareSnapshotBeforeReviewHookForTest = { entered.complete(Unit); release.await() }
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "A总结实验方法"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.prepare()
            withTimeoutOrNull(8_000) { entered.await() }
            assertTrue("复核生成暂停钩子必须命中", entered.isCompleted)
            withContext(Dispatchers.Main) { viewModel.draft.value = "B下一条找不足" }
            afterPrepareSnapshotBeforeReviewHookForTest = null
            release.complete(Unit)
            withTimeoutOrNull(8_000) { while (viewModel.pendingReview.value == null || viewModel.busy.value) delay(25) }
            assertNotNull("应弹出高风险复核窗口", viewModel.pendingReview.value)
            viewModel.confirmPendingReview()
            withTimeoutOrNull(15_000) {
                while (modelCalls.get() == 0 || coord.busy(cid) || viewModel.busy.value) delay(40)
            }
            withTimeoutOrNull(5_000) {
                while (db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER }) delay(40)
            }
            delay(600)
            val users = db.messageDao().getByConversation(cid).filter { it.role == MessageRoles.USER }
            assertEquals("实际发送内容必须是原快照 A", listOf("A总结实验方法"), users.map { it.content })
            assertEquals("复核生成期间输入的新正文 B 绝不得被清空", "B下一条找不足", viewModel.draft.value)
            withTimeoutOrNull(6_000) {
                while (c.persistentDraftStore.load(cid)?.text != "B下一条找不足" &&
                    c.persistentDraftStore.load("new:$cid")?.text != "B下一条找不足"
                ) delay(60)
            }
            val persisted = (c.persistentDraftStore.load(cid) ?: c.persistentDraftStore.load("new:$cid"))?.text
            assertEquals("持久化草稿也必须保存新正文 B", "B下一条找不足", persisted)
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t39b_reviewWindowStagedUpdateKeepsComposerSelectionAndSendsOnlyA(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val cid = "c-wm-t39b"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val (_, attA) = makeAttFile(cid, "t39b-a.txt", "file-A")
            val (_, attB) = makeAttFile(cid, "t39b-b.txt", "file-B")
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterPrepareSnapshotBeforeReviewHookForTest = { entered.complete(Unit); release.await() }
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "A带附件初稿"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.prepare()
            withTimeoutOrNull(8_000) { entered.await() }
            assertTrue(entered.isCompleted)
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "B修改后正文"
                viewModel.staged.update { it + attB }
            }
            afterPrepareSnapshotBeforeReviewHookForTest = null
            release.complete(Unit)
            withTimeoutOrNull(8_000) { while (viewModel.pendingReview.value == null || viewModel.busy.value) delay(25) }
            viewModel.confirmPendingReview()
            withTimeoutOrNull(15_000) { while (modelCalls.get() == 0 || coord.busy(cid)) delay(40) }
            withTimeoutOrNull(5_000) { while (db.messageDao().getByConversation(cid).none { it.role == MessageRoles.USER }) delay(40) }
            delay(500)
            assertEquals("B修改后正文", viewModel.draft.value)
            assertEquals(setOf(attA.id, attB.id), viewModel.staged.value.map { it.id }.toSet())
            val userMsg = db.messageDao().getByConversation(cid).first { it.role == MessageRoles.USER }
            assertEquals("A带附件初稿", userMsg.content)
            val sentAttNames = db.attachmentDao().getByConversation(cid).filter { it.messageId == userMsg.id }.map { it.fileName }
            assertTrue("发送请求只能包含 A 快照的附件，不能混入后来添加的 attB：$sentAttNames", "t39b-b.txt" !in sentAttNames)
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t40_interruptFailureNewTextDoesNotMixOldAttachments(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val slowCalls = AtomicInteger(0)
        val cid = "c-wm-t40"
        var vm: ChatViewModel? = null
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val slow = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    slowCalls.incrementAndGet()
                    gate.await()
                    return ModelResponse(content = "原任务迟到回复")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slow },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = viewModel
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "正在生成的原回答" }
            viewModel.prepare()
            withTimeout(8_000) { while (slowCalls.get() == 0 || !coord.busy(cid)) delay(25) }

            val (_, attA) = makeAttFile(cid, "成绩单.txt", "score-pdf-content")
            val hookDone = CompletableDeferred<Unit>()
            afterInterruptSnapshotBeforeStartHookForTest = {
                afterInterruptSnapshotBeforeStartHookForTest = null
                // Environment changes causing admit() to fail, and user types new text B meanwhile.
                c.settingsStore.setPermissionMode(AgentPermissionMode.ASK)
                withContext(Dispatchers.Main) { viewModel.draft.value = "B帮导师写邮件正文" }
                hookDone.complete(Unit)
            }
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "A帮我分析成绩单"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.interruptAndSendDraft()
            withTimeoutOrNull(6_000) { hookDone.await() }
            assertTrue("打断发送计划快照后钩子必须执行", hookDone.isCompleted)
            withTimeoutOrNull(4_000) {
                while (viewModel.failedDrafts.value.none { it.text == "A帮我分析成绩单" }) delay(40)
            }
            delay(300)

            assertEquals("用户新输入的正文 B 必须保留", "B帮导师写邮件正文", viewModel.draft.value)
            assertTrue("正文已变为新内容 B 时，绝不得把旧附件成绩单混入输入框", viewModel.staged.value.isEmpty())
            assertTrue(
                "原草稿 A（正文+附件）应完整转存到失败草稿列表而不是丢失：${viewModel.failedDrafts.value.map { it.text }}",
                viewModel.failedDrafts.value.any { it.text == "A帮我分析成绩单" && it.attachments.isNotEmpty() },
            )
        } finally {
            gate.complete(Unit)
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t41_interruptFailureNewStagedOnlyDoesNotMixOldText(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val slowCalls = AtomicInteger(0)
        val cid = "c-wm-t41"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val slow = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    slowCalls.incrementAndGet()
                    gate.await()
                    return ModelResponse(content = "原任务迟到回复")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slow },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "正在生成的原回答" }
            viewModel.prepare()
            withTimeout(8_000) { while (slowCalls.get() == 0 || !coord.busy(cid)) delay(25) }

            val (_, attA) = makeAttFile(cid, "old-a.txt", "old-A")
            val (_, attB) = makeAttFile(cid, "new-b.txt", "new-B")
            val hookDone = CompletableDeferred<Unit>()
            afterInterruptSnapshotBeforeStartHookForTest = {
                afterInterruptSnapshotBeforeStartHookForTest = null
                c.settingsStore.setPermissionMode(AgentPermissionMode.ASK)
                withContext(Dispatchers.Main) { viewModel.staged.value = listOf(attB) }
                hookDone.complete(Unit)
            }
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "A旧草稿正文"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.interruptAndSendDraft()
            withTimeoutOrNull(6_000) { hookDone.await() }
            assertTrue(hookDone.isCompleted)
            withTimeoutOrNull(4_000) {
                while (viewModel.failedDrafts.value.none { it.text == "A旧草稿正文" }) delay(40)
            }
            delay(300)

            assertEquals("用户只添加了新附件 B 时不得把 A 的旧正文混入输入框", "", viewModel.draft.value)
            assertEquals(listOf(attB.id), viewModel.staged.value.map { it.id })
            assertTrue("原草稿 A 正文与附件必须保留在失败列表", viewModel.failedDrafts.value.any { it.text == "A旧草稿正文" })
        } finally {
            gate.complete(Unit)
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun n78b_nonDemoInterruptUnsupportedDocRejectedBeforeStopAndKeepsDraft(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val originalCancelled = AtomicInteger(0)
        val interruptModelCalls = AtomicInteger(0)
        val cid = "c-wm-n78b-neg"
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r7wmnb$suffix"
        val fakeKey = "sk-synthetic-n78b-$suffix"
        var vm: ChatViewModel? = null
        try {
            c.settingsStore.setDemoMode(false)
            withTimeoutOrNull(5_000) { while (c.isDemoModeActive()) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            val prof = ProviderProfile(id = profId, type = ProviderType.OPENAI_COMPAT, label = "N78负向测试商", baseUrl = "https://n78b-$suffix.invalid/v1/", defaultModel = "model-n78b")
            c.saveProfile(prof)
            c.apiKeyStore.save(fakeKey, profId)
            c.selectProfile(profId)
            withTimeoutOrNull(5_000) { while (c.activeProfile.value.id != profId) delay(20) }

            val slow = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    if (request.messages.any { it.content.contains("带附件打断复核正文") }) {
                        interruptModelCalls.incrementAndGet()
                        return ModelResponse(content = "不应执行的新任务回复")
                    }
                    try {
                        gate.await()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        originalCancelled.incrementAndGet()
                        throw ce
                    }
                    return ModelResponse(content = "原任务回复")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slow },
                loadKey = { fakeKey }, loadKeyForProfile = { fakeKey }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm = viewModel
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "非演示纯文本原任务" }
            viewModel.prepare()
            withTimeoutOrNull(8_000) { while (!coord.busy(cid)) delay(30) }
            assertTrue("前置条件：原长任务必须正在运行", coord.busy(cid))

            val (_, attA) = makeAttFile(cid, "n78-att.txt", "n78-content")
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "带附件打断复核正文"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.interruptAndSendDraft()
            withTimeoutOrNull(4_000) { while (viewModel.localError.value == null && viewModel.pendingReview.value == null) delay(30) }
            if (viewModel.pendingReview.value != null) {
                viewModel.confirmPendingReview()
            }
            withTimeoutOrNull(2_500) { delay(2_500) }

            assertTrue(
                "非演示非 DeepSeek 加普通文档应在停原任务前拒绝且原任务继续运行（busy=${coord.busy(cid)}, cancelled=${originalCancelled.get()}）",
                coord.busy(cid) && originalCancelled.get() == 0,
            )
            assertTrue("未支持附件不得发起新模型请求，实际=${interruptModelCalls.get()}", interruptModelCalls.get() == 0)
            val newUserCount = db.messageDao().getByConversation(cid).count { it.content == "带附件打断复核正文" }
            assertTrue("未通过预检的任务不得写入用户消息（$newUserCount）", newUserCount == 0)
            assertTrue("草稿正文必须原样保留，实际='${viewModel.draft.value}'", viewModel.draft.value == "带附件打断复核正文")
            assertTrue("草稿附件引用必须保留", viewModel.staged.value.map { it.id } == listOf(attA.id))
            assertTrue("草稿附件实体文件必须仍可读", attA.localPath != null && File(attA.localPath!!).isFile)
        } finally {
            gate.complete(Unit)
            runCatching { c.apiKeyStore.clear(profId) }
            runCatching { c.deleteProfile(profId) }
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t42_realViewModelStoreClearDuringRestoreKeepsDraftRecoverable(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-wm-t42"
        val key = "$cid#failed_enqueue"
        val textA = "真实销毁窗口中恢复的失败草稿A正文"
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            c.database.conversationDao().insert(ConversationEntity(cid, "t42", null, "deepseek-flash", 1L, 1L))
            val store = c.persistentDraftStore
            store.save(key, textA, emptyList(), null)

            val vmStore = ViewModelStore()
            val vm = ViewModelProvider(vmStore, ChatViewModel.factory(c, cid, false)).get(ChatViewModel::class.java)
            afterRestoreClearBeforeMainHookForTest = {
                afterRestoreClearBeforeMainHookForTest = null
                // Real lifecycle clear (invokes onCleared() + cancels viewModelScope) inside the handoff window.
                vmStore.clear()
                Thread.sleep(400)
            }
            vm.restoreFailedDraft(key)
            delay(1_500)

            val targetRow = store.load(cid)
            val failedRow = store.load(key)
            assertEquals(
                "真实 ViewModelStore.clear() 销毁后持久草稿必须仍保存恢复正文 A（target=$targetRow, failed=$failedRow）",
                textA, targetRow?.text ?: failedRow?.text,
            )
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t43_pureAttachmentFailedDraftMissingFilesAndCorruptKeepOriginalRows(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-wm-t43"
        val keyPure = "$cid#failed_enqueue:pure"
        val keyCorrupt = "$cid#failed_enqueue:corrupt"
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val missingAtt = AttachmentEntity(
                id = "att-missing-t43", conversationId = cid, messageId = "", fileId = "f-miss",
                fileName = "失效论文.pdf", mimeType = "application/pdf", sizeBytes = 4096L,
                localPath = File(context.cacheDir, "nonexistent-t43-失效论文.pdf").absolutePath,
                createdAt = System.currentTimeMillis(),
            )
            val store = c.persistentDraftStore
            store.save(keyPure, "", listOf(missingAtt), null)
            db.persistentDraftDao().upsert(PersistentDraftEntity(keyCorrupt, "", "{broken-staged-json", null, System.currentTimeMillis()))

            val viewModel = ChatViewModel(c, cid, fresh = true)
            cleanupVms.add(viewModel)
            withTimeoutOrNull(4_000) {
                while (viewModel.failedDrafts.value.none { it.key == keyPure } || viewModel.failedDrafts.value.none { it.key == keyCorrupt }) delay(40)
            }
            viewModel.restoreFailedDraft(keyPure)
            delay(700)
            viewModel.restoreFailedDraft(keyCorrupt)
            delay(900)

            val rPure = store.load(keyPure)
            assertNotNull("纯附件全部失效时原失败草稿记录绝不得删除", rPure)
            assertEquals("", rPure!!.text)
            assertTrue("原附件文件名线索必须保留在原始记录中", rPure.stagedJson.contains("失效论文.pdf"))

            val rCorrupt = store.load(keyCorrupt)
            assertNotNull("附件清单 JSON 损坏时原始记录必须保留供核对", rCorrupt)
            assertTrue(viewModel.failedDrafts.value.any { it.key == keyPure && it.missingCount >= 1 })
            assertTrue(viewModel.draft.value.isBlank() && viewModel.staged.value.isEmpty())
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t44_retryCopyABASameKeyReplaceDoesNotSendAOrDeleteB(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-wm-t44"
        val key = "new:$cid#failed_enqueue"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val store = c.persistentDraftStore
            val (_, attA) = makeAttFile(cid, "aba-a.txt", "attachment-A-content")
            store.save(key, "失败草稿A原始正文", listOf(attA), null)

            val viewModel = ChatViewModel(c, cid, fresh = true)
            cleanupVms.add(viewModel)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterRetryCopyHookForTest = { entered.complete(Unit); release.await() }

            viewModel.retryFailedDraft(key)
            withTimeoutOrNull(8_000) { entered.await() }
            assertTrue("重试必须到达附件复制完成钩子", entered.isCompleted)

            // User deletes A; a new failure B writes to the SAME freed key.
            store.clear(key)
            val (_, attB) = makeAttFile(cid, "aba-b.txt", "attachment-B-content")
            store.save(key, "替换后的B草稿正文", listOf(attB), null)
            val rowB = store.load(key)
            assertNotNull(rowB)

            afterRetryCopyHookForTest = null
            release.complete(Unit)
            delay(1_800)

            val after = store.load(key)
            assertEquals("同键写入的 B 记录绝不得被 A 的旧重试事务删除", rowB!!.text, after?.text)
            assertEquals("stagedJson 也必须仍是 B 的附件清单", rowB.stagedJson, after?.stagedJson)
            assertTrue("B 的附件文件不得被误删", File(attB.localPath!!).isFile)
            val aSnapshots = rawCount(db, "SELECT COUNT(*) FROM send_snapshots WHERE conversationId = ? AND draftText = ?", arrayOf(cid, "失败草稿A原始正文"))
            assertEquals("旧重试不得把已被替换的 A 快照加入队列", 0, aSnapshots)
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t45_stagedUpdateBumpsViewModelComposerRevision(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val viewModel = ChatViewModel(c, "c-wm-t45", fresh = true)
            cleanupVms.add(viewModel)
            val cid = "c-wm-t45"
            val (_, attA) = makeAttFile(cid, "rev-a.txt", "a")
            val (_, attB) = makeAttFile(cid, "rev-b.txt", "b")

            val r0 = viewModel.composerRevision.get()
            viewModel.staged.update { it + attA }
            assertTrue("staged.update 添加附件必须递增 composerRevision", viewModel.composerRevision.get() > r0)

            val r1 = viewModel.composerRevision.get()
            viewModel.staged.update { it - attA }
            assertTrue("staged.update 移除附件必须递增 composerRevision", viewModel.composerRevision.get() > r1)

            val r2 = viewModel.composerRevision.get()
            val ok = viewModel.staged.compareAndSet(viewModel.staged.value, listOf(attB))
            assertTrue(ok)
            assertTrue(viewModel.composerRevision.get() > r2)

            val r3 = viewModel.composerRevision.get()
            val bad = viewModel.staged.compareAndSet(emptyList(), emptyList())
            assertFalse(bad)
            assertEquals(r3, viewModel.composerRevision.get())
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t46_doubleTapPersistentScheduleCreatesOnlyOneTask(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-wm-t46"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val viewModel = ChatViewModel(c, cid, fresh = true)
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "持久任务防连击正文" }

            val firstEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val hookCalls = AtomicInteger(0)
            afterScheduledDraftCopyHookForTest = {
                hookCalls.incrementAndGet()
                firstEntered.complete(Unit)
                release.await()
            }
            withContext(Dispatchers.Main) { viewModel.enqueueCurrentDraftToPersistentSchedule() }
            withTimeoutOrNull(8_000) { firstEntered.await() }
            assertTrue("第一次持久任务创建必须进入复制后钩子", firstEntered.isCompleted)

            // Double-click while first submission is in flight.
            withContext(Dispatchers.Main) {
                viewModel.enqueueCurrentDraftToPersistentSchedule()
                viewModel.enqueueCurrentDraftToPersistentSchedule()
            }
            delay(400)
            afterScheduledDraftCopyHookForTest = null
            release.complete(Unit)
            delay(2_000)

            val taskCount = rawCount(db, "SELECT COUNT(*) FROM scheduled_tasks WHERE conversationId = ?", arrayOf(cid))
            assertEquals("同一次提交重复点击最多生成 1 个持久任务（实际=$taskCount）", 1, taskCount)
            assertEquals("重复点击不得并发进入持久任务创建临界区", 1, hookCalls.get())
        } finally {
            cleanup(c, scope, g, db)
        }
    }
}
