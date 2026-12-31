package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderBaseUrlValidator
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.chat.ChatViewModel
import com.example.dalyoko.ui.chat.ManualSnapshotDiffDialog
import com.example.dalyoko.ui.theme.DalyokoTheme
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveLConfirmSeamTest {
    @get:Rule
    val composeRule = createComposeRule()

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

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching { c.appScope.coroutineContext[Job]?.cancelAndJoin() }
        g.restore()
        db.close()
    }

    private fun modelCounting(counter: AtomicInteger): ModelProvider = object : ModelProvider {
        override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
            counter.incrementAndGet()
            return ModelResponse(content = "ok")
        }
    }

    private data class ProfEnv(val id: String, val profile: ProviderProfile, val urlA: String, val urlB: String, val urlC: String)

    private suspend fun setupProfileA(c: AppContainer, tag: String): ProfEnv {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val id = "r7$tag$suffix"
        val urlA = "https://a-$suffix.invalid/"
        val urlB = "https://b-$suffix.invalid/"
        val urlC = "https://c-$suffix.invalid/"
        val p = ProviderProfile(id = id, type = ProviderType.OPENAI_COMPAT, label = "接缝测试商", baseUrl = urlA, defaultModel = "model-$tag")
        c.saveProfile(p)
        c.selectProfile(id)
        withTimeout(5_000) { while (c.activeProfile.value.id != id) delay(20) }
        return ProfEnv(id, p, urlA, urlB, urlC)
    }

    @Test
    fun confirmDiffWithUnchangedEnvUpdatesSnapshotAndSends(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        var env: ProfEnv? = null
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            env = setupProfileA(c, "cf")
            val cid = "c-confirm-1"
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "确认差异后发送的正文", emptyList(), "model-cf", "auto",
                AgentPermissionMode.CHAT, env!!.id, null, null,
            )
            c.saveProfile(env!!.profile.copy(baseUrl = env!!.urlB))
            withTimeout(5_000) { while (c.profileForIdOrNull(env!!.id)?.baseUrl != env!!.urlB) delay(20) }

            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> modelCounting(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            assertFalse(c.chatQueueDrainer.sendSnapshotNow(snap.id, coord))
            val review = c.chatQueueDrainer.pendingManualDiffReview.value
            assertNotNull("端点变化应产生差异确认状态", review)
            assertEquals(snap.id, review!!.snapshotId)
            assertTrue(review.diffs.any { it.field == "baseUrl" && it.before == env!!.urlA })
            assertEquals(0, modelCalls.get())

            val confirmed = c.chatQueueDrainer.confirmManualSnapshotDiffAndSend(coord)
            assertTrue("确认差异后应能启动发送", confirmed)
            withTimeout(12_000) {
                while (modelCalls.get() == 0 || coord.busy(cid)) delay(50)
            }
            assertNull(c.chatQueueDrainer.pendingManualDiffReview.value)
            val after = db.sendSnapshotDao().get(snap.id)!!
            assertEquals(ProviderBaseUrlValidator.normalize(env!!.urlB), after.baseUrl)
        } finally {
            runCatching { c.deleteProfile(env?.id ?: "nonexistent") }
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun confirmDiffRejectsSecondEnvChangeBetweenDialogAndConfirm(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        var env: ProfEnv? = null
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            env = setupProfileA(c, "cc")
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                "c-confirm-2", "二次变化测试", emptyList(), "model-cc", "auto",
                AgentPermissionMode.CHAT, env!!.id, null, null,
            )
            c.saveProfile(env!!.profile.copy(baseUrl = env!!.urlB))
            withTimeout(5_000) { while (c.profileForIdOrNull(env!!.id)?.baseUrl != env!!.urlB) delay(20) }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> modelCounting(modelCalls) },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            assertFalse(c.chatQueueDrainer.sendSnapshotNow(snap.id, coord))
            val r1 = c.chatQueueDrainer.pendingManualDiffReview.value!!

            c.saveProfile(env!!.profile.copy(baseUrl = env!!.urlC))
            withTimeout(5_000) { while (c.profileForIdOrNull(env!!.id)?.baseUrl != env!!.urlC) delay(20) }

            assertFalse("弹窗确认后环境再次变化时不得直接发送", c.chatQueueDrainer.confirmManualSnapshotDiffAndSend(coord))
            assertEquals(0, modelCalls.get())
            assertEquals(env!!.urlA, db.sendSnapshotDao().get(snap.id)!!.baseUrl)
            val r2 = c.chatQueueDrainer.pendingManualDiffReview.value!!
            assertNotEquals(r1.reviewId, r2.reviewId)
            assertEquals(ProviderBaseUrlValidator.normalize(env!!.urlC), r2.diffs.first { it.field == "baseUrl" }.after)

            c.chatQueueDrainer.cancelManualSnapshotDiff()
            assertNull(c.chatQueueDrainer.pendingManualDiffReview.value)
        } finally {
            runCatching { c.deleteProfile(env?.id ?: "nonexistent") }
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun cancelDiffKeepsOriginalSnapshotAndRunningTaskUntouched(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val modelCalls = AtomicInteger(0)
        var vm: ChatViewModel? = null
        var env: ProfEnv? = null
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.CHAT)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            env = setupProfileA(c, "cd")
            val slow = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls.incrementAndGet()
                    gate.await()
                    return ModelResponse(content = "done")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> slow },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val cid = "c-cancel-diff"
            vm = ChatViewModel(c, cid, fresh = true, coordinatorOverride = coord)
            vm!!.draft.value = "正在生成的回答"
            vm!!.prepare()
            withTimeout(8_000) { while (modelCalls.get() == 0 || !coord.busy(cid)) delay(25) }

            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                cid, "候选排队消息不应发出", emptyList(), "model-cd", "auto",
                AgentPermissionMode.CHAT, env!!.id, null, c.repository.getConversation(cid)?.currentLeafId,
            )
            c.saveProfile(env!!.profile.copy(baseUrl = env!!.urlB))
            withTimeout(5_000) { while (c.profileForIdOrNull(env!!.id)?.baseUrl != env!!.urlB) delay(20) }

            assertFalse(c.chatQueueDrainer.sendSnapshotNow(snap.id, coord))
            assertNotNull(c.chatQueueDrainer.pendingManualDiffReview.value)
            c.chatQueueDrainer.cancelManualSnapshotDiff()
            assertNull(c.chatQueueDrainer.pendingManualDiffReview.value)
            assertEquals(env!!.urlA, db.sendSnapshotDao().get(snap.id)!!.baseUrl)
            assertTrue("取消差异确认后原运行任务必须仍在运行", coord.busy(cid))
            assertEquals(1, modelCalls.get())
            assertEquals(0, db.messageDao().getByConversation(cid).count { it.content == "候选排队消息不应发出" && it.role == MessageRoles.USER })
        } finally {
            gate.complete(Unit)
            runCatching { vm?.viewModelScope?.cancel() }
            runCatching { c.deleteProfile(env?.id ?: "nonexistent") }
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun casGuardsNeverOverwriteCancelledSnapshot(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                "c-cas", "终态保护", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            c.sendSnapshotManager.removeFromQueue(snap.id)
            assertEquals(0, db.sendSnapshotDao().updateChainAnchorIfQueued(snap.id, "r", "l", "l", 1L))
            assertEquals(0, db.sendSnapshotDao().updateChainLeafIfNotCancelled(snap.id, "l", "l", 1L))
            assertEquals(0, db.sendSnapshotDao().admitUnlessCancelled(snap.id, 1L))
            c.sendSnapshotManager.markPaused(snap.id, "late pause")
            c.sendSnapshotManager.markConsumed(snap.id)
            c.sendSnapshotManager.requeue(snap.id)
            assertFalse(c.sendSnapshotManager.admit(snap.id).ok)
            assertFalse(c.sendSnapshotManager.admitForAutoQueue(snap.id).ok)
            assertFalse(c.sendSnapshotManager.admitForManualQueue(snap.id).ok)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertEquals(null, db.sendSnapshotDao().get(snap.id)?.previousRunId)
            assertNull(db.queuedSendDao().getBySnapshot(snap.id))
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun admitForExecutionAfterCancelBetweenAutoAdmitAndStartBlocks(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val snap = c.sendSnapshotManager.createQueuedSnapshot(
                "c-window", "准入与执行间隙取消", emptyList(), "deepseek-flash", "auto",
                AgentPermissionMode.CHAT, "deepseek", null, null,
            )
            val admitted = c.sendSnapshotManager.admitForAutoQueue(snap.id)
            assertTrue("前置自动准入应成功", admitted.ok)
            assertEquals(SendSnapshotStatuses.ADMITTED, db.sendSnapshotDao().get(snap.id)?.status)

            c.sendSnapshotManager.removeFromQueue(snap.id)
            assertEquals(SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)

            val fresh = db.sendSnapshotDao().get(snap.id)!!
            val plan = c.sendSnapshotManager.buildPlanForSnapshot(fresh)
            var threw = false
            try {
                c.sendSnapshotManager.admitForExecution(snap.id, plan)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("取消后 admitForExecution 必须抛 IllegalStateException", threw)
            assertEquals("admitForExecution 失败分支不得把 CANCELLED 改成 PAUSED", SendSnapshotStatuses.CANCELLED, db.sendSnapshotDao().get(snap.id)?.status)
            assertNull(db.queuedSendDao().getBySnapshot(snap.id))
        } finally {
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun manualSnapshotDiffDialogRendersBeforeAfterAndCostWarning() {
        val review = ManualSnapshotDiffReview(
            reviewId = "r-ui-1", snapshotId = "s-ui-1", conversationId = "c-ui-1",
            diffs = listOf(
                ManualSnapshotDiffItem("baseUrl", "端点", "https://old.invalid/", "https://new.invalid/"),
                ManualSnapshotDiffItem(
                    "demoMode", "环境与费用（演示模式）",
                    "离线演示（不产生真实 API 费用）", "真实环境（可能产生实际 API 费用）",
                ),
            ),
            draftPreview = "比较两篇论文", model = "model-x", providerLabel = "测试服务商", createdAt = 1L,
        )
        val visible = mutableStateOf(true)
        var confirmed = 0
        var dismissed = 0
        try {
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    if (visible.value) {
                        ManualSnapshotDiffDialog(review = review, onConfirm = { confirmed++ }, onDismiss = { dismissed++ })
                    }
                }
            }
            composeRule.onNodeWithText("发送环境已变化，请核对差异").assertIsDisplayed()
            composeRule.onNodeWithText("端点").assertIsDisplayed()
            composeRule.onNodeWithText("最初入队：https://old.invalid/").assertIsDisplayed()
            composeRule.onNodeWithText("当前发送：https://new.invalid/").assertIsDisplayed()
            composeRule.onNodeWithText("演示与真实环境切换会改变是否产生真实 API 费用，确认后才按新环境发送。").assertIsDisplayed()
            composeRule.onNodeWithText("保留原任务").performClick()
            composeRule.runOnIdle {
                assertEquals(1, dismissed)
                assertEquals(0, confirmed)
                visible.value = false
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("发送环境已变化，请核对差异").assertDoesNotExist()
        } finally {
            visible.value = false
            composeRule.waitForIdle()
        }
    }
}
