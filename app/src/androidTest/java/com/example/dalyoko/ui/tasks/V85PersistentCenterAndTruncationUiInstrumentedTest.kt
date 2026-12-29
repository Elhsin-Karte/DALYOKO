package com.example.dalyoko.ui.tasks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.planTurn
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V85PersistentCenterAndTruncationUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun task(id: String, conv: String, title: String, state: String, updatedAt: Long, snapId: String? = null) =
        ScheduledTaskEntity(
            id = id, conversationId = conv, snapshotId = snapId, state = state,
            title = title, draftText = "草稿正文-$title", providerProfileId = "deepseek", model = "deepseek-flash",
            permissionMode = "chat", createdAt = updatedAt, updatedAt = updatedAt,
        )

    @Test
    fun persistentTasksCenterFiltersAndRebindWorkWithRealRoomRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val phase = mutableStateOf(0)
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity("cA", "会话甲标题", null, "deepseek-flash", 1L, 1L))
            db.conversationDao().insert(ConversationEntity("cB", "会话乙标题", null, "deepseek-flash", 1L, 1L))
            val plan = planTurn("cA", db.conversationDao().get("cA"), emptyList(), emptyList(), "任务草稿", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.CHAT)
            val snap = c.sendSnapshotManager.createFromPlan(plan)

            db.scheduledTaskDao().upsert(task("tA1", "cA", "唯一任务Alpha甲", ScheduleStates.PENDING_CONFIRM, 300L, snap.id))
            db.scheduledTaskDao().upsert(task("tA2", "cA", "Alpha乙已完成任务", ScheduleStates.COMPLETED, 200L))
            db.scheduledTaskDao().upsert(task("tB1", "cB", "另一会话Beta任务", ScheduleStates.RESULT_REVIEW, 100L))

            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    when (phase.value) {
                        0 -> PersistentTasksCenterScreen(container = c, onBack = {}, onOpenConversation = {})
                        else -> Unit
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 3 项 / 全部 3 项").assertIsDisplayed()
            composeRule.onNodeWithText("唯一任务Alpha甲", substring = true).assertExists()
            composeRule.onNodeWithText("另一会话Beta任务", substring = true).assertExists()

            // Full-text search filter.
            composeRule.onNodeWithTag("persistent-task-search").performTextReplacement("Beta")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 1 项 / 全部 3 项").assertExists()
            composeRule.onNodeWithText("另一会话Beta任务", substring = true).assertExists()
            composeRule.onNodeWithText("唯一任务Alpha甲", substring = true).assertDoesNotExist()
            composeRule.onNodeWithTag("persistent-task-search").performTextReplacement("")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 3 项 / 全部 3 项").assertExists()

            // State filter chip toggle (scroll into viewport inside horizontalScroll row first).
            composeRule.onNodeWithText("已完成").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 1 项 / 全部 3 项").assertExists()
            composeRule.onNodeWithText("Alpha乙已完成任务", substring = true).assertExists()
            composeRule.onNodeWithText("已完成").performScrollTo().performClick()
            composeRule.waitForIdle()

            // Conversation dropdown filter.
            composeRule.onNodeWithText("全部会话").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("会话乙标题").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 1 项 / 全部 3 项").assertExists()
            composeRule.onNodeWithText("另一会话Beta任务", substring = true).assertExists()
            composeRule.onNodeWithText("唯一任务Alpha甲", substring = true).assertDoesNotExist()

            // Back to all conversations, expand tA1 (latest updatedAt) and trigger real rebind.
            composeRule.onNodeWithText("会话：会话乙标题").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("全部会话").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("筛选结果 3 项 / 全部 3 项").assertExists()

            assertTrue(composeRule.onAllNodesWithText("查看结果与快照详情").fetchSemanticsNodes().isNotEmpty())
            composeRule.onAllNodesWithText("查看结果与快照详情")[0].performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("绑定发送快照：", substring = true).assertExists()

            composeRule.onAllNodesWithText("按当前环境重绑")[0].performScrollTo().performClick()
            withTimeout(10_000) {
                var t = db.scheduledTaskDao().get("tA1")
                while (t?.reason?.contains("重新绑定") != true) {
                    delay(100)
                    t = db.scheduledTaskDao().get("tA1")
                }
            }
            assertTrue(db.scheduledTaskDao().get("tA1")!!.reason!!.contains("重新绑定"))
        } finally {
            phase.value = -1
            composeRule.waitForIdle()
            delay(200)
            db.close()
        }
    }

    @Test
    fun taskScreenShowsTruncatedLabelAndPersistentCenterEntry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        val phase = mutableStateOf(0)
        var openedCenter = false
        try {
            db.conversationDao().insert(ConversationEntity("c-tr", "截断会话", "u-tr", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("u-tr", "c-tr", null, MessageRoles.USER, "写长报告", createdAt = 1L))
            db.agentRunDao().insert(AgentRunEntity("r-tr", "c-tr", "u-tr", RunStatuses.TRUNCATED, null, "deepseek-flash", 1L, 2L, true))

            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    when (phase.value) {
                        0 -> TaskScreen(container = c, onBack = {}, onOpenConversation = {}, files = {}, onOpenPersistentTasks = { openedCenter = true })
                        else -> Unit
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("已截断").assertIsDisplayed()
            composeRule.onNodeWithText("持久任务中心").performClick()
            assertTrue(openedCenter)
        } finally {
            phase.value = -1
            composeRule.waitForIdle()
            delay(150)
            db.close()
        }
        Unit
    }
}
