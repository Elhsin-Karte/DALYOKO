package com.example.dalyoko.harness

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppBuildInfo
import com.example.dalyoko.AppContainer
import com.example.dalyoko.BuildConfig
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.theme.DalyokoTheme
import com.example.dalyoko.ui.chat.ChatScreen
import com.example.dalyoko.ui.chat.ChatViewModel
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V832WelcomeRetryAndVersionInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun resetSharedSettings() {
        runBlocking {
            val store = com.example.dalyoko.data.SettingsStore(context)
            store.setDemoMode(false)
            store.setProUiModeEnabled(false)
        }
    }

    private class LocalVmOwner : ViewModelStoreOwner {
        val store = ViewModelStore()
        override val viewModelStore: ViewModelStore get() = store
    }

    private suspend fun disposeComposeWithStore(owner: LocalVmOwner) {
        runCatching { composeRule.setContent {} }
        runCatching { composeRule.waitForIdle() }
        runCatching { composeRule.runOnUiThread { owner.store.clear() } }
        delay(150)
    }

    @Test
    fun welcomeSeedArchiveExplicitlyEnablesDemoModeAndCanSendOfflineImmediately() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            container.demoArchiveSeeder.clear()

            val ids = withTimeout(20_000) { container.enableOfflineDemoAndSeedArchive() }
            assertEquals("演示播种应生成 3 个演示会话", 3, ids.size)
            assertTrue("一键体验/生成演示档案入口必须显式开启离线演示环境，返回时 isDemoModeActive 已生效", container.isDemoModeActive())
            assertTrue(container.settingsStore.demoModeEnabled.first { it })

            val targetCid = ids.first()
            val conv = db.conversationDao().get(targetCid)!!
            val rows = db.messageDao().getByConversation(targetCid)
            val plan = planTurn(targetCid, conv, rows, emptyList(), "进入演示档案后直接发送测试", emptyList(), conv.modelId, "auto", false, permissionMode = AgentPermissionMode.AUTO_EDIT)
                .copy(historyLimit = 20, expectedDemoMode = true)
            val runId = container.taskCoordinator.startWithRunId(plan)
            assertNotNull("演示环境下应能直接启动发送，不需要 API Key", runId)
            assertTrue("演示消息应执行完成", container.taskCoordinator.awaitRun(runId!!, 30_000))
            withTimeout(10_000) { while (container.taskCoordinator.busy(targetCid)) delay(30) }
            assertEquals(RunStatuses.COMPLETED, db.agentRunDao().get(runId)?.status)
            assertTrue(db.messageDao().getByConversation(targetCid).any { it.runId == runId && it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" })
        } finally {
            runCatching { container.demoArchiveSeeder.clear() }
            runCatching {
                container.settingsStore.setDemoMode(false)
                withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            }
            container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            runCatching { db.close() }
        }
    }

    @Test
    fun welcomeComposeInDemoModeStillShowsArchiveButtonAndFourEntriesAndVersionInfo() {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val owner = LocalVmOwner()
        val cid = "empty-welcome-compose"
        try {
            runBlocking {
                container.recovered.await()
                db.conversationDao().insert(ConversationEntity(cid, "空会话", null, "deepseek-flash", 1L, 1L))
                container.settingsStore.setDemoMode(true)
                withTimeout(5_000) { container.settingsStore.demoModeEnabled.first { it } }
            }
            composeRule.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    DalyokoTheme(darkTheme = false) {
                        ChatScreen(container, cid, fresh = false, onMenu = {}, onNew = {}, onNavigate = {})
                    }
                }
            }
            composeRule.onNodeWithText("生成演示档案").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("立即体验", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("连接 AI 服务", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("导入历史对话", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("恢复已有数据", substring = true).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("Database 11", substring = true).performScrollTo().assertIsDisplayed()
        } finally {
            runBlocking { disposeComposeWithStore(owner) }
            runBlocking {
                runCatching { container.settingsStore.setDemoMode(false) }
                container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            }
            runCatching { db.close() }
        }
    }

    @Test
    fun retryAfterFailureBindsToFailedBranchUserMessageNotCurrentBrowsingBranch() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val tcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "retry-branch-isolation"
        val requestsSeen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val aAttempts = AtomicInteger(0)
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }

            val r0 = MessageEntity("r0", cid, null, MessageRoles.USER, "共同根提问", createdAt = 1L, status = "COMPLETED")
            val b1 = MessageEntity("b1", cid, "r0", MessageRoles.ASSISTANT, "共同根回答", createdAt = 2L, status = "COMPLETED")
            val ub = MessageEntity("ub-branch-b", cid, "r0", MessageRoles.USER, "分支B私人标记问题BETA_991", createdAt = 3L, status = "COMPLETED")
            val ab = MessageEntity("ab-branch-b", cid, "ub-branch-b", MessageRoles.ASSISTANT, "分支B回答", createdAt = 4L, status = "COMPLETED")
            db.conversationDao().insert(ConversationEntity(cid, "重试分支会话", b1.id, "deepseek-flash", 1L, 4L))
            db.messageDao().insertAll(listOf(r0, b1, ub, ab))

            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    val userText = request.messages.filter { it.role == AgentRole.USER }.joinToString("\n") { it.content }
                    requestsSeen += userText
                    if (userText.contains("分支A原始提问键长研究")) {
                        val n = aAttempts.incrementAndGet()
                        if (n == 1) throw RuntimeException("HTTP 401 synthetic failure on branch A")
                        return ModelResponse("分支A重试成功回复OK")
                    }
                    return ModelResponse("其他分支回复")
                }
            }
            val tc = TaskCoordinator(
                container = container, scope = tcScope,
                provider = { _, _ -> fake },
                loadKey = { "sk-synthetic-offline-fake" },
                loadKeyForProfile = { "sk-synthetic-offline-fake" },
                tools = { emptyList() },
            )
            val vm = ChatViewModel(container, cid, fresh = false, coordinatorOverride = tc)
            val collectJob = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                launch { vm.path.collect {} }
                launch { vm.conversation.collect {} }
                launch { vm.task.collect {} }
            }

            try {
                val conv = db.conversationDao().get(cid)!!
                val planA = planTurn(cid, conv, db.messageDao().getByConversation(cid), emptyList(), "分支A原始提问键长研究", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.AUTO_EDIT)
                    .copy(expectedDemoMode = false)
                val runA = tc.startWithRunId(planA)!!
                assertTrue(tc.awaitRun(runA, 20_000))
                withTimeout(10_000) { while (tc.busy(cid)) delay(30) }
                val runARow = db.agentRunDao().get(runA)!!
                assertEquals(RunStatuses.FAILED, runARow.status)
                val failedAUserId = runARow.userMessageId
                assertEquals("分支A原始提问键长研究", db.messageDao().get(failedAUserId)!!.content)

                // User switches browser leaf to branch B while failed task error banner is visible.
                db.conversationDao().updateLeaf(cid, ab.id, System.currentTimeMillis())
                withTimeout(5_000) { while (vm.path.value.lastOrNull()?.id != ab.id || vm.task.value?.error == null) delay(40) }

                val started = withTimeout(20_000) { vm.retryLastErrorSuspend() }
                assertTrue("应启动针对失败消息的重试", started)
                withTimeout(20_000) {
                    while (true) {
                        val st = db.agentRunDao().getLatestForConversation(cid)?.status
                        if (!vm.busy.value && !tc.busy(cid) && st != "RUNNING" && st != "WAITING") break
                        delay(50)
                    }
                }
                val latestRun = db.agentRunDao().getLatestForConversation(cid)!!
                assertEquals("重试必须针对分支 A 失败的那条用户消息，绝不能拿当前分支 B 的最后一条消息重试", failedAUserId, latestRun.userMessageId)
                assertEquals(RunStatuses.COMPLETED, latestRun.status)
                val lastPrompt = requestsSeen.last()
                assertTrue("重试请求上下文应来自失败分支 A（包含分支 A 提问）：${lastPrompt.take(200)}", lastPrompt.contains("分支A原始提问键长研究"))
                assertFalse("重试请求绝不能混入当前浏览分支 B 的提问内容", lastPrompt.contains("分支B私人标记问题BETA_991"))
            } finally {
                collectJob.cancelAndJoin()
                vm.viewModelScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            }
        } finally {
            tcScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            container.appScope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
            runCatching { db.close() }
        }
    }

    @Test
    fun runtimeVersionAndDatabaseVersionMatchExpectedRelease() = runBlocking {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals("8.6.1", BuildConfig.VERSION_NAME)
        assertEquals("8.6.1", pi.versionName)
        assertTrue("versionCode 应递增到 80610 及以上：${BuildConfig.VERSION_CODE}", BuildConfig.VERSION_CODE >= 80_610)
        val longVc = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        assertTrue(longVc >= 80_610L)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), longVc)

        val info = AppBuildInfo.fromContext(context)
        assertEquals(11, info.roomDbVersion)
        val lines = com.example.dalyoko.versionDisplayLines(info)
        assertEquals(4, lines.size)
        assertTrue(lines[0].contains("DALЁKO 8.6.1"))
        assertEquals("Build ${BuildConfig.VERSION_CODE} · ${BuildConfig.GIT_SHA}", lines[1])
        assertEquals("Database 11", lines[2])
        assertTrue(lines[3].startsWith("更新日期 ") && lines[3].length > 6)

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val uv = db.openHelper.writableDatabase.query("PRAGMA user_version", emptyArray<Any?>()).use { c -> c.moveToFirst(); c.getInt(0) }
            assertEquals(info.roomDbVersion, uv)
        } finally {
            containerCleanupDb(db)
        }
    }

    private suspend fun containerCleanupDb(db: AppDatabase) {
        runCatching { db.close() }
    }
}
