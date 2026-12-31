package com.example.dalyoko.harness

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
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.backup.FullMigrationEngine
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private class R7PowerLossSimErr : Error("simulated power loss in PREPARED before workspace move")

@RunWith(AndroidJUnit4::class)
class R7WaveLRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private fun writeText(dir: File, rel: String, text: String): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    private data class Pack(val root: File, val zip: File, val srcDb: AppDatabase)

    private suspend fun buildPack(tag: String): Pack {
        val root = File(context.cacheDir, "r7-wl-$tag-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val wsA = File(root, "src/ws")
        writeText(wsA, "new.txt", "NEW_AFTER_MIG")
        val srcDb = newDb()
        srcDb.conversationDao().insert(ConversationEntity("cw", "迁移", "mw", "deepseek-chat", 1L, 1L))
        srcDb.messageDao().insert(MessageEntity("mw", "cw", null, MessageRoles.USER, "hi", createdAt = 1L))
        val zip = File(root, "bundle.zip")
        assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsA, SettingsStore(context), context).ok)
        return Pack(root, zip, srcDb)
    }

    private class SharedSettingsGuard(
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

    private suspend fun captureSettings(c: AppContainer): SharedSettingsGuard {
        val s = c.settingsStore
        return SharedSettingsGuard(s, s.demoModeEnabled.first(), s.permissionMode.first(), s.activeProviderId.first(), s.defaultModel.first())
    }

    private fun countingModel(counter: AtomicInteger, content: String = "ok"): ModelProvider = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
            counter.incrementAndGet()
            return ModelResponse(content = content)
        }
    }

    private suspend fun cleanupContainer(c: AppContainer, scope: CoroutineScope, guard: SharedSettingsGuard, db: AppDatabase) {
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching { c.appScope.coroutineContext[Job]?.cancelAndJoin() }
        guard.restore()
        db.close()
    }

    @Test
    fun t31_preparedPowerLossOriginalSameHashFileMustSurvive(): Unit = runBlocking {
        val f = buildPack("t31")
        val dstDb = newDb()
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/new.txt", "NEW_AFTER_MIG")
        writeText(filesDir, "workspace/personal.txt", "USER_DATA")
        try {
            FullMigrationEngine.afterPreparedMarkerHookForTest = { throw R7PowerLossSimErr() }
            val err = runCatching {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false)
            }.exceptionOrNull()
            assertTrue("模拟断电应抛出 Error，实际 $err", err is R7PowerLossSimErr)
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            val recovered = FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks ->
                FullMigrationEngine.probeMigrationCommitState(dstDb, pks)
            }
            assertTrue("PREPARED 未移动现场恢复应正常完成并清理标记", recovered)
            val f31 = File(filesDir, "workspace/new.txt")
            assertTrue("同名同哈希原文件在 PREPARED 未移动恢复中绝不可被删除", f31.isFile && f31.readText() == "NEW_AFTER_MIG")
            assertEquals("USER_DATA", File(filesDir, "workspace/personal.txt").readText())
        } finally {
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
    }

    @Test
    fun t32_preparedPowerLossDifferentContentFileMustSurvive(): Unit = runBlocking {
        val f = buildPack("t32")
        val dstDb = newDb()
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/new.txt", "USER_ORIGINAL_DIFFERENT_CONTENT")
        writeText(filesDir, "workspace/personal.txt", "USER_DATA")
        try {
            FullMigrationEngine.afterPreparedMarkerHookForTest = { throw R7PowerLossSimErr() }
            runCatching {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false)
            }
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(filesDir) { pks ->
                FullMigrationEngine.probeMigrationCommitState(dstDb, pks)
            }
            assertEquals("USER_ORIGINAL_DIFFERENT_CONTENT", File(filesDir, "workspace/new.txt").readText())
            assertEquals("USER_DATA", File(filesDir, "workspace/personal.txt").readText())
        } finally {
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
    }

    @Test
    fun t33_preparedIOExceptionBeforeMoveMustNotDeleteOriginalSameHashFile(): Unit = runBlocking {
        val f = buildPack("t33")
        val dstDb = newDb()
        val filesDir = File(f.root, "dst/files")
        writeText(filesDir, "workspace/new.txt", "NEW_AFTER_MIG")
        writeText(filesDir, "workspace/personal.txt", "USER_DATA")
        try {
            FullMigrationEngine.afterPreparedMarkerHookForTest = { throw IOException("simulated io failure before workspace move") }
            val err = runCatching {
                FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(f.zip, dstDb, filesDir, SettingsStore(context), applyPreferences = false)
            }.exceptionOrNull()
            assertTrue("移动前 I/O 异常应向上抛出 IOException，实际 $err", err is IOException)
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            val f33 = File(filesDir, "workspace/new.txt")
            assertTrue("移动前普通异常回滚也不得按迁移包哈希删除未动过的原文件", f33.isFile && f33.readText() == "NEW_AFTER_MIG")
            assertEquals("USER_DATA", File(filesDir, "workspace/personal.txt").readText())
        } finally {
            FullMigrationEngine.afterPreparedMarkerHookForTest = null
            f.srcDb.close()
            dstDb.close()
            f.root.deleteRecursively()
        }
    }

    @Test
    fun n72_cancelledQueueSnapshotMustNotBeReadmittedToAdmitted(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        c.recovered.await()
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val cid = "c-r7-n72"
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "用户准备移除的排队消息", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            assertEquals(SendSnapshotStatuses.QUEUED, db.sendSnapshotDao().get(snap.id)?.status)
            c.sendSnapshotManager.removeFromQueue(snap.id)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertEquals(null, db.queuedSendDao().getBySnapshot(snap.id))

            val res = c.sendSnapshotManager.admit(snap.id)
            assertFalse("已 CANCELLED 的快照绝不允许被 admit 重新置为 ADMITTED", res.ok)
            assertEquals("快照状态必须保持 CANCELLED", SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertEquals("已删除的队列行不得因准入而复活", null, db.queuedSendDao().getBySnapshot(snap.id))
        } finally {
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun t34_cancelDuringAutoAdmitValidationMustNotEnterAdmittedOrStartModel(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val hookCalls = AtomicInteger(0)
        val cid = "c-r7-t34"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "自动准入校验期间被用户取消", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val drainer = ChatQueueDrainer(c, scope)
            c.sendSnapshotManager.afterAdmitValidateBeforeCommitHookForTest = { id ->
                c.sendSnapshotManager.afterAdmitValidateBeforeCommitHookForTest = null
                hookCalls.incrementAndGet()
                c.sendSnapshotManager.removeFromQueue(id)
            }
            drainer.drain(cid, coord)
            delay(1_000)
            assertEquals("时序钩子必须在准入提交前命中一次", 1, hookCalls.get())
            assertEquals("已取消任务不得进入 ADMITTED/CONSUMED，必须保持 CANCELLED", SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertEquals("已取消任务模型请求次数必须为 0", 0, modelCalls.get())
            assertNull("已取消任务不得重新出现在队列", db.queuedSendDao().getBySnapshot(snap.id))
        } finally {
            c.sendSnapshotManager.afterAdmitValidateBeforeCommitHookForTest = null
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun t35_clearAllQueueDuringAutoAdmitMustNotStartAnyDeletedTask(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val hookCalls = AtomicInteger(0)
        val cid = "c-r7-t35"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val q1 = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "队列第一条", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val q2 = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "队列第二条", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val drainer = ChatQueueDrainer(c, scope)
            c.sendSnapshotManager.afterAdmitValidateBeforeCommitHookForTest = {
                hookCalls.incrementAndGet()
                val rows = db.queuedSendDao().getByConversation(cid)
                rows.forEach { c.sendSnapshotManager.removeFromQueue(it.snapshotId) }
                db.queuedSendDao().deleteByConversation(cid)
            }
            drainer.drain(cid, coord)
            drainer.drain(cid, coord)
            delay(1_000)
            assertTrue("清空操作必须在准入过程中发生", hookCalls.get() >= 1)
            assertEquals("校验期间清空全部队列后不得启动任何已删除任务的模型请求", 0, modelCalls.get())
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(q1.id)?.status)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(q2.id)?.status)
            assertTrue("清空后队列行必须保持为空", db.queuedSendDao().getByConversation(cid).isEmpty())
        } finally {
            c.sendSnapshotManager.afterAdmitValidateBeforeCommitHookForTest = null
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun t36_preCommitFailureAfterUserRemoveMustNotReinsertDeletedQueueRow(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r7-t36"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "先被后台准入随后被用户删除的任务", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val qRow = db.queuedSendDao().getBySnapshot(snap.id)!!
            val admitted = c.sendSnapshotManager.admit(snap.id)
            assertTrue("前置准入应成功", admitted.ok)
            assertEquals(SendSnapshotStatuses.ADMITTED, db.sendSnapshotDao().get(snap.id)?.status)

            c.sendSnapshotManager.removeFromQueue(snap.id)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertNull(db.queuedSendDao().getBySnapshot(snap.id))

            val drainer = ChatQueueDrainer(c, scope)
            drainer.finalizePreCommitFailure(cid, snap.id, qRow, "simulated pre-commit failure after user removal")
            delay(200)

            assertNull("用户删除后发生提交前失败不得重新插入已删除队列记录", db.queuedSendDao().getBySnapshot(snap.id))
            assertEquals("用户已取消的任务不得被提交前失败回调改成 PAUSED", SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
        } finally {
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun t37_manualResendWithChangedEndpointMustRequireDiffConfirmBeforeOverwritingOrSending(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r7p$suffix"
        val urlA = "https://endpoint-a-$suffix.invalid/"
        val urlB = "https://endpoint-b-$suffix.invalid/"
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val profA = ProviderProfile(id = profId, type = ProviderType.OPENAI_COMPAT, label = "测试兼容商", baseUrl = urlA, defaultModel = "model-r7")
            c.saveProfile(profA)
            c.selectProfile(profId)
            withTimeout(5_000) { while (c.activeProfile.value.id != profId) delay(20) }

            val cid = "c-r7-n73a"
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "改端点前入队的消息", emptyList(), "model-r7", "auto",
                AgentPermissionMode.CHAT, profId, null, null,
            )
            val frozenBaseUrlBefore = db.sendSnapshotDao().get(snap.id)!!.baseUrl
            assertEquals("https://endpoint-a-$suffix.invalid/", frozenBaseUrlBefore)

            c.saveProfile(profA.copy(baseUrl = urlB))
            withTimeout(5_000) { while (c.profileForIdOrNull(profId)?.baseUrl != urlB) delay(20) }

            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )

            val startedImmediatelyWithoutDiffConfirm = c.chatQueueDrainer.sendSnapshotNow(snap.id, coord)
            delay(500)

            val afterRow = db.sendSnapshotDao().get(snap.id)!!
            assertFalse("端点已变化时，未经用户显式确认差异不得直接发送成功", startedImmediatelyWithoutDiffConfirm)
            assertEquals("未经确认差异不得先覆盖原快照的 baseUrl", frozenBaseUrlBefore, afterRow.baseUrl)
            assertEquals("未经确认差异不得调用模型", 0, modelCalls.get())
        } finally {
            runCatching { c.deleteProfile(profId) }
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun n73_manualResendInvalidCandidateMustNotKillCurrentRunningTaskBeforeValidation(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val modelCalls = AtomicInteger(0)
        var vm: ChatViewModel? = null
        val cid = "c-r7-n73b"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val slowModel = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls.incrementAndGet()
                    gate.await()
                    return ModelResponse(content = "慢任务完成")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slowModel },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm!!.draft.value = "正在生成的原回答"
            vm!!.prepare()
            withTimeout(8_000) { while (modelCalls.get() == 0 || !coord.busy(cid)) delay(25) }

            val attFile = File(c.context.cacheDir, "drafts/missing-r7-${UUID.randomUUID().toString().take(6)}.txt")
            attFile.parentFile?.mkdirs()
            attFile.writeText("temporary-content")
            val chatNow = c.repository.getConversation(cid)
            val att = AttachmentEntity(
                id = "att-r7-missing", conversationId = cid, messageId = "", fileId = "local-miss",
                fileName = "missing.txt", mimeType = "text/plain", sizeBytes = attFile.length(),
                localPath = attFile.absolutePath, createdAt = System.currentTimeMillis(),
            )
            val badSnap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "候选坏队列项", listOf(att), chatNow?.modelId ?: "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, c.activeProfile.value.id, null, chatNow?.currentLeafId,
            )
            assertTrue(attFile.delete())

            val ok = c.chatQueueDrainer.sendSnapshotNow(badSnap.id, coord)
            assertFalse("候选附件缺失时立即发送应失败返回 false", ok)
            assertTrue("候选任务校验失败之前绝不能先杀掉正在运行的原任务", coord.busy(cid))
        } finally {
            gate.complete(Unit)
            runCatching { vm?.viewModelScope?.cancel() }
            cleanupContainer(c, scope, guard, db)
        }
    }

    @Test
    fun t38_demoQueuedTaskManualSendIntoRealEnvMustRequireExplicitCostReview(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val guard = captureSettings(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "r7demo$suffix"
        val fakeKey = "sk-synthetic-r7t38-$suffix"
        try {
            c.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            val prof = ProviderProfile(
                id = profId, type = ProviderType.OPENAI_COMPAT, label = "T38回环测试商",
                baseUrl = "https://t38-$suffix.invalid/v1/", defaultModel = "model-t38",
            )
            c.saveProfile(prof)
            c.apiKeyStore.save(fakeKey, profId)
            c.selectProfile(profId)
            withTimeout(5_000) { while (c.activeProfile.value.id != profId) delay(20) }

            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                "c-r7-t38", "离线演示时入队的消息", emptyList(), "model-t38", "auto",
                AgentPermissionMode.CHAT, profId, null, null, demoModeOverride = true,
            )
            assertEquals(true, db.sendSnapshotDao().get(snap.id)?.demoMode)
            assertFalse("前置条件：当前已切到非演示真实环境", c.isDemoModeActive())

            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> countingModel(modelCalls, "real reply") },
                loadKey = { fakeKey }, loadKeyForProfile = { fakeKey }, tools = { emptyList() },
            )
            val started = c.chatQueueDrainer.sendSnapshotNow(snap.id, coord)
            delay(800)

            val afterRow = db.sendSnapshotDao().get(snap.id)!!
            assertFalse("演示任务切到真实计费环境未经显式费用/环境复核不得直接发送", started)
            assertEquals("未经费用复核不得发起模型请求", 0, modelCalls.get())
            assertEquals("未经确认不得覆盖原快照冻结的 demoMode=true", true, afterRow.demoMode)
        } finally {
            runCatching { c.apiKeyStore.clear(profId) }
            runCatching { c.deleteProfile(profId) }
            cleanupContainer(c, scope, guard, db)
        }
    }
}
