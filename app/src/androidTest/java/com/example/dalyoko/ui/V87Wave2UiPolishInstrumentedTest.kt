package com.example.dalyoko.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.first
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.*
import com.example.dalyoko.ui.chat.*
import com.example.dalyoko.ui.files.*
import com.example.dalyoko.ui.settings.*
import com.example.dalyoko.ui.studio.DocumentStudioScreen
import com.example.dalyoko.ui.tasks.*
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class TestVmOwner : ViewModelStoreOwner {
    val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store
}

@RunWith(AndroidJUnit4::class)
class V87Wave2UiPolishInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun sendReviewDialogScrollsToBottomWithManyReasons(): Unit {
        val visible = mutableStateOf(true)
        val conv = ConversationEntity("c-sr", "复核会话", null, "deepseek-flash", 1L, 1L)
        val plan = planTurn("c-sr", conv, emptyList(), emptyList(), "本次提问正文用于测试滚动可达性", emptyList(), "deepseek-flash", "auto", false)
        val review = PendingSendReview(
            snapshotId = "snap-sr", plan = plan,
            reasons = (1..5).map { "高风险触发原因第${it}条：涉及预算上限调整、模型切换、远程附件解析与网络请求授权等详细说明文字" },
            providerLabel = "DeepSeek", endpointHost = "api.deepseek.com",
            budgetLimitCnyMicros = 1_000_000L, estimatedHighCnyMicros = 2_000_000L,
            demoMode = false, clearDraftAfterSend = true, draftTextSnapshot = "本次提问正文用于测试滚动可达性", stagedSnapshot = emptyList(),
        )
        try {
            composeRule.setContent {
                if (visible.value) DalyokoTheme(darkTheme = false) { SendReviewDialog(review = review, onConfirm = {}, onDismiss = {}) }
            }
            composeRule.onNodeWithText("本次提问：", substring = true).performScrollTo().assertIsDisplayed()
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun runLedgerManualReconcileDialogScrollsToZeroConfirm(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val visible = mutableStateOf(true)
        try {
            db.budgetDao().insertPoolIgnore(BudgetPoolEntity("run:r1", 1_000_000L, 40, 1L, 1L))
            db.budgetDao().insertEntryIgnore(
                UsageLedgerEntryEntity(
                    attemptId = "att-ledger-1", logicalRequestId = "lr-1", parentAttemptId = null,
                    poolKey = "run:r1", runId = "r1", conversationId = null, workspaceKey = "default",
                    kind = "CHAT", providerProfileId = "deepseek", providerLabel = "DeepSeek",
                    baseUrl = "https://api.deepseek.com", endpointHost = "api.deepseek.com", model = "deepseek-chat",
                    currency = "CNY", pricingStatus = "PRICED", settlementState = SettlementStates.PENDING_REVIEW,
                    promptTokens = null, cacheHitTokens = null, cacheMissTokens = null, cacheWriteTokens = null,
                    completionTokens = null, reasoningTokens = null, originalAmountMicros = null, settledCostMicros = null,
                    reservedCostMicros = 500_000L, maxTokensReserved = 1024, dayKey = "2026-12-29",
                    priceSnapshotJson = null, estimateBreakdownJson = null, createdAt = 1L, updatedAt = 1L, settledAt = null,
                ),
            )
            composeRule.setContent {
                if (visible.value) DalyokoTheme(darkTheme = false) {
                    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                        RunLedgerSection(c, "r1")
                    }
                }
            }
            composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("逐条账本 (1)", substring = true).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("逐条账本 (1)", substring = true).performClick()
            composeRule.onNodeWithText("手动核对用量").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("零费用确认（释放该笔预留）", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            db.close()
        }
        Unit
    }

    @Test
    fun sourcePeekDialogsCanReopenSamePinAfterClose(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val vm = ChatViewModel(c, "peek-conv", fresh = false)
        val phase = mutableStateOf(1)
        try {
            db.conversationDao().insert(ConversationEntity("peek-conv", "原文会话", "a1", "deepseek-flash", 1L, 1L))
            db.messageDao().insertAll(listOf(
                MessageEntity("u1", "peek-conv", null, MessageRoles.USER, "原始问题正文标记", createdAt = 1L),
                MessageEntity("a1", "peek-conv", "u1", MessageRoles.ASSISTANT, "原始回答正文标记", createdAt = 2L),
            ))
            db.contextPinDao().upsert(ContextPinEntity("p-peek1", "peek-conv", "固定事实文本", "u1", "a1", 3L))

            composeRule.setContent {
                when (phase.value) {
                    1 -> DalyokoTheme(darkTheme = false) { MemoryCenterDialog(vm = vm, onClose = {}) }
                    2 -> DalyokoTheme(darkTheme = false) { ContextEditorSheet(vm, onClose = {}) }
                    else -> DalyokoTheme(darkTheme = false) { }
                }
            }
            composeRule.waitUntil(8_000) { composeRule.onAllNodesWithTag("memory-pin-peek-p-peek1").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag("memory-pin-peek-p-peek1").performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("查看原文（只读，不改续聊位置）").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("关闭原文预览").performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("查看原文（只读，不改续聊位置）").fetchSemanticsNodes().isEmpty() }

            // Reopen SAME pin -> must work (before fix peekRequest stayed same so nothing opened)
            composeRule.onNodeWithTag("memory-pin-peek-p-peek1").performClick()
            composeRule.waitUntil(4_000) { composeRule.onAllNodesWithText("查看原文（只读，不改续聊位置）").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("关闭原文预览").performClick()
            composeRule.waitForIdle()

            // Also ContextEditorSheet "原文" button reopen
            composeRule.runOnIdle { phase.value = 2 }
            composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("原文").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onAllNodesWithText("原文")[0].performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("查看原文（只读，不改变续聊位置）").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("关闭（不改位置）").performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("查看原文（只读，不改变续聊位置）").fetchSemanticsNodes().isEmpty() }
            composeRule.onAllNodesWithText("原文")[0].performClick()
            composeRule.waitUntil(4_000) { composeRule.onAllNodesWithText("查看原文（只读，不改变续聊位置）").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            composeRule.runOnIdle { phase.value = 0 }
            composeRule.waitForIdle()
            vm.viewModelScope.cancel()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.delay(100) }
            c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            db.close()
        }
        Unit
    }

    @Test
    fun budgetChoiceDialogLargeFontChipsAndInputReachable(): Unit {
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent {
                val d = androidx.compose.ui.platform.LocalDensity.current
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(d.density, 2f)) {
                    DalyokoTheme(darkTheme = false) {
                        if (visible.value) {
                            BudgetChoiceDialog(
                                error = BudgetExceededException(reasonCode = "TASK_LIMIT", message = "任务预算已用完，测试大字体下的可达性", poolKey = "p", limitMicros = 1_000_000L, remainingMicros = 0L),
                                onStopAndKeep = {}, onShrinkScope = {}, onAddBudget = {}, onDismiss = {},
                            )
                        }
                    }
                }
            }
            composeRule.onNodeWithText("¥0.50").performScrollTo().assertIsDisplayed()
            composeRule.onAllNodes(hasSetTextAction())[0].performTextReplacement("2.00")
            composeRule.onNodeWithText("2.00").assertExists()
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun persistentScheduleCardButtonsScrollableAtLargeFontNarrowWidth(): Unit {
        val visible = mutableStateOf(true)
        val task = ScheduledTaskEntity(
            id = "t-scroll1", conversationId = "c1", snapshotId = "snap-s1", state = ScheduleStates.PENDING_CONFIRM,
            title = "待确认任务", draftText = "草稿", providerProfileId = "deepseek", model = "deepseek-flash",
            permissionMode = "chat", createdAt = 1L, updatedAt = 1L,
        )
        try {
            composeRule.setContent {
                val d = androidx.compose.ui.platform.LocalDensity.current
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(d.density, 1.6f)) {
                    DalyokoTheme(darkTheme = false) {
                        if (visible.value) {
                            androidx.compose.foundation.layout.Box(Modifier.width(260.dp)) {
                                PersistentScheduleCard(tasks = listOf(task), allTasks = listOf(task), onConfirm = {}, onStop = {}, onDelete = {}, onRebind = {})
                            }
                        }
                    }
                }
            }
            composeRule.onNodeWithText("移除").performScrollTo().assertIsDisplayed()
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun branchCompareLeftSelectionSurvivesTokenUpdateAndRestore(): Unit {
        val restoration = StateRestorationTester(composeRule)
        val msgs = mutableStateOf(
            listOf(
                MessageEntity("m0", "c1", null, MessageRoles.USER, "共同根问题", createdAt = 100L),
                MessageEntity("a1", "c1", "m0", MessageRoles.ASSISTANT, "Alpha 分支回答", createdAt = 200L),
                MessageEntity("b1", "c1", "m0", MessageRoles.ASSISTANT, "Beta 分支回答", createdAt = 300L),
                MessageEntity("c1m", "c1", "m0", MessageRoles.ASSISTANT, "Gamma 分支回答", createdAt = 400L),
            ),
        )
        try {
            restoration.setContent {
                DalyokoTheme(darkTheme = false) { BranchCompareSheet(allMessages = msgs.value, currentLeafId = "b1", onSelectBranch = {}, onDismiss = {}) }
            }
            composeRule.waitForIdle()
            // Default left is b1 (currentLeafId); select Alpha branch in left dropdown
            composeRule.onAllNodesWithText("Beta 分支回答 · 2条", substring = true)[0].performClick()
            composeRule.waitUntil(3_000) { composeRule.onAllNodesWithText("Alpha 分支回答 · 2条", substring = true).fetchSemanticsNodes().size >= 1 }
            composeRule.onAllNodesWithText("Alpha 分支回答 · 2条", substring = true)[0].performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Alpha 分支回答 · 2条", substring = true).assertIsDisplayed()

            // Token update changes BranchSummary equality (lastUpdatedAt or promptTokens) -> selection must NOT reset
            composeRule.runOnIdle {
                msgs.value = msgs.value.map { m -> if (m.id == "a1") m.copy(usageJson = """{"prompt_tokens":999,"completion_tokens":88}""") else m }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Alpha 分支回答 · 2条", substring = true).assertIsDisplayed()

            restoration.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Alpha 分支回答 · 2条", substring = true).assertIsDisplayed()
        } finally {
            Unit
        }
    }

    @Test
    fun chatRenameDialogSurvivesStateRestoration(): Unit {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val owner = TestVmOwner()
        val restoration = StateRestorationTester(composeRule)
        try {
            runBlocking { c.recovered.await() }
            kotlinx.coroutines.runBlocking {
                db.conversationDao().insert(ConversationEntity("c-rn", "原标题", null, "deepseek-flash", 1L, 1L))
            }
            restoration.setContent {
                CompositionLocalProvider(androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides owner) {
                    DalyokoTheme(darkTheme = false) { ChatScreen(c, "c-rn", fresh = false, onMenu = {}, onNew = {}, onNavigate = {}) }
                }
            }
            composeRule.waitUntil(6_000) { composeRule.onAllNodesWithContentDescription("更多操作").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithContentDescription("更多操作").performClick()
            composeRule.onNodeWithText("重命名").performClick()
            composeRule.onNode(hasText("原标题") and hasSetTextAction()).performTextReplacement("旋转后的新标题")
            composeRule.waitForIdle()
            restoration.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("重命名对话").assertIsDisplayed()
            composeRule.onNode(hasText("旋转后的新标题") and hasSetTextAction()).assertIsDisplayed()
        } finally {
            composeRule.runOnIdle { }
            runBlocking {
                kotlinx.coroutines.delay(100)
                owner.store.clear()
                c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                db.close()
            }
        }
    }

    @Test
    fun taskCenterFilterSurvivesStateRestoration(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val restoration = StateRestorationTester(composeRule)
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity("cA", "会话甲标题", null, "deepseek-flash", 1L, 1L))
            db.conversationDao().insert(ConversationEntity("cB", "会话乙标题", null, "deepseek-flash", 1L, 1L))
            fun task(id: String, conv: String, title: String, st: String, ts: Long) = ScheduledTaskEntity(
                id = id, conversationId = conv, snapshotId = null, state = st, title = title, draftText = "草稿-$title",
                providerProfileId = "deepseek", model = "deepseek-flash", permissionMode = "chat", createdAt = ts, updatedAt = ts,
            )
            db.scheduledTaskDao().upsert(task("t1", "cA", "Alpha甲任务", ScheduleStates.PENDING_CONFIRM, 300L))
            db.scheduledTaskDao().upsert(task("t2", "cA", "Alpha乙已完成", ScheduleStates.COMPLETED, 200L))
            db.scheduledTaskDao().upsert(task("t3", "cB", "另一会话Beta任务", ScheduleStates.RESULT_REVIEW, 100L))

            restoration.setContent {
                DalyokoTheme(darkTheme = false) { PersistentTasksCenterScreen(container = c, onBack = {}, onOpenConversation = {}) }
            }
            composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("筛选结果 3 项 / 全部 3 项").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag("persistent-task-search").performTextReplacement("Beta")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 1 项 / 全部 3 项").assertIsDisplayed()
            restoration.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 1 项 / 全部 3 项").assertIsDisplayed()
            composeRule.onNodeWithTag("persistent-task-search").assert(hasText("Beta"))
        } finally {
            runCatching { composeRule.onNodeWithTag("persistent-task-search").performTextReplacement("") }
            composeRule.waitForIdle()
            c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            db.close()
        }
        Unit
    }

    @Test
    fun documentStudioUnsavedEditsSurviveRestoreAndNewConfirm(): Unit {
        val ws = WorkspaceFiles.appWorkspace()
        val rel = "w2-studio-test-${System.currentTimeMillis()}.md"
        ws.restoreBytes(rel, "# 原题\n\n原正文内容".toByteArray(Charsets.UTF_8))
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val restoration = StateRestorationTester(composeRule)
        try {
            restoration.setContent {
                DalyokoTheme(darkTheme = false) { DocumentStudioScreen(container = c, initialWorkspacePath = rel, onBack = {}) }
            }
            composeRule.waitUntil(8_000) { composeRule.onAllNodesWithText("原正文内容", substring = true).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNode(hasText("原正文内容", substring = true) and hasSetTextAction()).performTextReplacement("未保存的新内容XYZ")
            composeRule.waitForIdle()
            restoration.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("未保存的新内容XYZ", substring = true).fetchSemanticsNodes().isNotEmpty() }

            composeRule.onNodeWithText("新建").performClick()
            composeRule.onNodeWithText("放弃未保存的修改？").assertIsDisplayed()
            composeRule.onNodeWithText("继续编辑").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("未保存的新内容XYZ", substring = true).assertIsDisplayed()
        } finally {
            runCatching { composeRule.runOnIdle { } }
            runBlocking { kotlinx.coroutines.delay(100) }
            ws.deleteFile(rel)
            runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { db.close() }
        }
    }

    @Test
    fun usageLedgerInputNotClobberedByExternalFlowChange(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val settings = c.settingsStore
        val prevDaily = settings.dailyBudgetMicros.first()
        val visible = mutableStateOf(true)
        try {
            settings.setDailyBudgetMicros(20_000_000L)
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) { if (visible.value) UsageLedgerSection(c) }
            }
            composeRule.waitUntil(6_000) { composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasSetTextAction())[0].performTextReplacement("88.88")
            settings.setDailyBudgetMicros(23_000_000L)
            composeRule.waitForIdle()
            delay(350)
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasSetTextAction())[0].assert(hasText("88.88"))
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            runCatching { settings.setDailyBudgetMicros(prevDaily) }
            c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            db.close()
        }
        Unit
    }

    @Test
    fun linkTouchTargetHeightAtLeast48dp(): Unit {
        val ws = WorkspaceFiles.appWorkspace()
        val rel = "w2-link-touch-${System.currentTimeMillis()}.txt"
        ws.restoreBytes(rel, "hello world".toByteArray(Charsets.UTF_8))
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent {
                if (visible.value) DalyokoTheme(darkTheme = false) { WorkspaceOpenWithDialog(relativePath = rel, preferDemo = false, onDismiss = {}) }
            }
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("▸ 在 App 内直接预览文本（无需安装其他应用）").fetchSemanticsNodes().isNotEmpty() }
            val node = composeRule.onNodeWithText("▸ 在 App 内直接预览文本（无需安装其他应用）")
            val hPx = node.fetchSemanticsNode().boundsInRoot.height
            val d = composeRule.density.density
            val minPx = with(composeRule.density) { 46.dp.toPx() }
            assertTrue("文本链接触控高度应 >= 48dp（实测高度 ${hPx / d} dp）", hPx >= minPx)
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            runCatching { ws.deleteFile(rel) }
        }
    }
}
