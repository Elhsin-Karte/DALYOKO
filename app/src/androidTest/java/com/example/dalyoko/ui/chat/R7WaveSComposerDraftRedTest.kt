package com.example.dalyoko.ui.chat

import android.content.Context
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
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveSComposerDraftRedTest {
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
    private val cleanupProfiles = mutableListOf<String>()

    private fun clearHooks() {
        afterPrepareSnapshotBeforeReviewHookForTest = null
        afterRestoreSourceReadHookForTest = null
    }

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        clearHooks()
        cleanupVms.forEach { vm -> runCatching { withTimeoutOrNull(3_000) { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } } }
        cleanupVms.clear()
        runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { withTimeoutOrNull(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        cleanupFiles.forEach { runCatching { it.delete() } }
        cleanupFiles.clear()
        cleanupProfiles.forEach { pid -> runCatching { c.apiKeyStore.clear(pid) }; runCatching { c.deleteProfile(pid) } }
        cleanupProfiles.clear()
        runCatching { g.restore() }
        runCatching { db.close() }
    }

    private fun makeAtt(cid: String, name: String, bytes: ByteArray, mime: String, isImage: Boolean): Pair<File, AttachmentEntity> {
        val f = File(File(context.cacheDir, "drafts"), "r9s-${UUID.randomUUID().toString().take(8)}-$name")
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        cleanupFiles.add(f)
        val att = AttachmentEntity(
            id = UUID.randomUUID().toString(), conversationId = cid, messageId = "", fileId = "local-${f.name}",
            fileName = name, mimeType = mime, sizeBytes = f.length(), localPath = f.absolutePath,
            isImage = isImage, createdAt = System.currentTimeMillis(),
        )
        return f to att
    }

    private fun pngBytes(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(24)

    private suspend fun setupNonDemoProfile(c: AppContainer, tag: String): String {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r9s$tag$suffix"
        val prof = ProviderProfile(
            id = profId, type = ProviderType.OPENAI_COMPAT, label = "R9S-$tag",
            baseUrl = "https://$profId.invalid/v1/", defaultModel = "model-$tag",
        )
        c.saveProfile(prof)
        cleanupProfiles.add(profId)
        c.apiKeyStore.save("sk-synthetic-$profId", profId)
        c.settingsStore.setDemoMode(false)
        withTimeoutOrNull(5_000) { while (c.isDemoModeActive()) delay(20) }
        c.selectProfile(profId)
        withTimeoutOrNull(5_000) { while (c.activeProfile.value.id != profId) delay(20) }
        c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
        return profId
    }

    @Test
    fun t61_retainedDraftAttachmentFilesMustExistAndSecondSendIncludesBoth(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val requests = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val cid = "c-r9s-t61"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val (fileA, attA) = makeAtt(cid, "t61-a.txt", "file-A-content".toByteArray(Charsets.UTF_8), "text/plain", false)
            val (_, attB) = makeAtt(cid, "t61-b.txt", "file-B-content".toByteArray(Charsets.UTF_8), "text/plain", false)
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    requests.add(request.messages.map { it.content })
                    return ModelResponse(content = "回复-${requests.size}")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterPrepareSnapshotBeforeReviewHookForTest = { entered.complete(Unit); release.await() }
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "A正文"
                viewModel.staged.value = listOf(attA)
            }
            viewModel.prepare()
            withTimeoutOrNull(5_000) { entered.await() }
            assertTrue("复核快照前钩子应命中", entered.isCompleted)
            withContext(Dispatchers.Main) {
                viewModel.draft.value = "B正文"
                viewModel.staged.update { it + attB }
            }
            afterPrepareSnapshotBeforeReviewHookForTest = null
            release.complete(Unit)
            withTimeoutOrNull(8_000) { while (viewModel.pendingReview.value == null) delay(30) }
            viewModel.confirmPendingReview()
            withTimeoutOrNull(12_000) {
                while (requests.isEmpty() || coord.busy(cid) || viewModel.busy.value) delay(40)
            }
            delay(800)
            assertTrue("第一次发送后 B 正文应保留，实际=${viewModel.draft.value}", viewModel.draft.value == "B正文")
            assertTrue("第一次发送后应保留 A、B 附件 ID", viewModel.staged.value.map { it.id }.toSet() == setOf(attA.id, attB.id))
            viewModel.staged.value.forEach { attachment ->
                val path = attachment.localPath
                assertTrue("当前草稿引用的文件必须仍存在: ${attachment.fileName}", path != null && File(path).isFile)
            }
            assertTrue("A 原始文件必须仍存在", fileA.isFile)

            viewModel.prepare()
            withTimeoutOrNull(8_000) { while (viewModel.pendingReview.value == null) delay(30) }
            viewModel.confirmPendingReview()
            withTimeoutOrNull(12_000) { while (requests.size < 2 || coord.busy(cid) || viewModel.busy.value) delay(40) }
            delay(500)
            val hasBRequest = requests.any { list -> list.any { it.contains("B正文") } }
            assertTrue("第二次发送必须成功调用模型并包含 B 正文，实际请求=$requests", hasBRequest)
        } finally {
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t62_interruptReviewProviderOrPermissionChangeMustNotSendWithoutReReview(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val originalCalls = AtomicInteger(0)
        val interruptCalls = AtomicInteger(0)
        val cid = "c-r9s-t62"
        try {
            setupNonDemoProfile(c, "t62a")
            val profBId = "r9sb" + UUID.randomUUID().toString().replace("-", "").take(8)
            val profB = ProviderProfile(
                id = profBId, type = ProviderType.OPENAI_COMPAT, label = "R9S-B",
                baseUrl = "https://$profBId.invalid/v1/", defaultModel = "model-t62b",
            )
            c.saveProfile(profB)
            cleanupProfiles.add(profBId)
            c.apiKeyStore.save("sk-synthetic-$profBId", profBId)
            val (_, pngAtt) = makeAtt(cid, "t62.png", pngBytes(), "image/png", true)
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    if (request.messages.any { it.content.contains("打断复核正文") }) {
                        interruptCalls.incrementAndGet()
                        return ModelResponse(content = "interrupt reply")
                    }
                    originalCalls.incrementAndGet()
                    gate.await()
                    return ModelResponse(content = "original reply")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "原任务内容" }
            viewModel.prepare()
            withTimeoutOrNull(8_000) { while (originalCalls.get() == 0 || !coord.busy(cid)) delay(30) }
            assertTrue("原任务应已开始运行", coord.busy(cid) && originalCalls.get() >= 1)

            withContext(Dispatchers.Main) {
                viewModel.draft.value = "打断复核正文"
                viewModel.staged.value = listOf(pngAtt)
            }
            viewModel.interruptAndSendDraft()
            withTimeoutOrNull(8_000) { while (viewModel.pendingReview.value == null) delay(30) }
            assertTrue("打断带附件发送应弹出复核框", viewModel.pendingReview.value != null)
            assertTrue("确认前原任务不得被停止", coord.busy(cid))

            c.selectProfile(profBId)
            withTimeoutOrNull(5_000) { while (c.activeProfile.value.id != profBId) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.ASK)
            withTimeoutOrNull(5_000) { while (c.settingsStore.permissionMode.first() != AgentPermissionMode.ASK) delay(20) }

            viewModel.confirmPendingReview()
            delay(2_500)
            assertTrue("复核期间切换服务商/权限后不得未经重新复核直接发送新任务（interruptCalls=${interruptCalls.get()}）", interruptCalls.get() == 0)
            val committedInterrupt = db.messageDao().getByConversation(cid).count { it.content == "打断复核正文" }
            assertTrue("未经重新复核不得写入新用户消息（实际 $committedInterrupt）", committedInterrupt == 0)
        } finally {
            gate.complete(Unit)
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t63_unsupportedDocInterruptRejectsBeforeStoppingOriginalAndKeepsDraft(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val originalCancelled = AtomicInteger(0)
        val interruptCalls = AtomicInteger(0)
        val cid = "c-r9s-t63"
        try {
            setupNonDemoProfile(c, "t63")
            val (_, docAtt) = makeAtt(cid, "unsupported.txt", "plain-doc-body".toByteArray(Charsets.UTF_8), "text/plain", false)
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    if (request.messages.any { it.content.contains("不支持文档打断正文") }) {
                        interruptCalls.incrementAndGet()
                        return ModelResponse(content = "should not happen")
                    }
                    try {
                        gate.await()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        originalCancelled.incrementAndGet()
                        throw ce
                    }
                    return ModelResponse(content = "原任务正常完成")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) { viewModel.draft.value = "非演示纯文本原任务" }
            viewModel.prepare()
            withTimeoutOrNull(8_000) { while (!coord.busy(cid)) delay(30) }
            assertTrue("原任务必须运行中", coord.busy(cid))

            withContext(Dispatchers.Main) {
                viewModel.draft.value = "不支持文档打断正文"
                viewModel.staged.value = listOf(docAtt)
            }
            viewModel.interruptAndSendDraft()
            withTimeoutOrNull(4_000) { while (viewModel.localError.value == null && viewModel.pendingReview.value == null) delay(30) }
            if (viewModel.pendingReview.value != null) {
                viewModel.confirmPendingReview()
            }
            delay(2_000)
            assertTrue(
                "原任务必须仍运行且未被取消（busy=${coord.busy(cid)}, cancelled=${originalCancelled.get()}）",
                coord.busy(cid) && originalCancelled.get() == 0,
            )
            assertTrue("新模型请求必须为 0，实际 ${interruptCalls.get()}", interruptCalls.get() == 0)
            val newMsgs = db.messageDao().getByConversation(cid).count { it.content == "不支持文档打断正文" }
            assertTrue("不得写入新用户消息（$newMsgs）", newMsgs == 0)
            assertTrue("草稿正文必须完整保留，实际='${viewModel.draft.value}'", viewModel.draft.value == "不支持文档打断正文")
            assertTrue("草稿附件引用必须保留", viewModel.staged.value.map { it.id } == listOf(docAtt.id))
            assertTrue("附件实体文件必须仍可读", docAtt.localPath != null && File(docAtt.localPath!!).isFile)
        } finally {
            gate.complete(Unit)
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t67_restoreDuringSourceOverwriteMustKeepNewSameKeyRecord(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r9s-t67"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val key = "$cid#failed_enqueue"
            c.persistentDraftStore.save(key, "旧草稿A", emptyList(), null)
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> object : ModelProvider {
                    override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse = ModelResponse(content = "ok")
                } },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            cleanupVms.add(viewModel)
            withContext(Dispatchers.Main) {
                viewModel.draft.value = ""
                viewModel.staged.value = emptyList()
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterRestoreSourceReadHookForTest = { entered.complete(Unit); release.await() }
            viewModel.restoreFailedDraft(key)
            withTimeoutOrNull(5_000) { entered.await() }
            assertTrue("恢复读取源草稿钩子应命中", entered.isCompleted)
            afterRestoreSourceReadHookForTest = null
            c.persistentDraftStore.save(key, "同键新草稿B", emptyList(), null)
            release.complete(Unit)
            delay(2_500)
            val after = c.persistentDraftStore.load(key)
            assertTrue("恢复期间同键写入的新草稿 B 绝不得被旧恢复 clear 删除，实际=$after", after != null && after.text == "同键新草稿B")
        } finally {
            clearHooks()
            cleanup(c, scope, g, db)
        }
    }
}
