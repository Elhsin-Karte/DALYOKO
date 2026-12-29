package com.example.dalyoko.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.PendingSendReview
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.ui.theme.DalyokoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V84SendReviewDialogUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun sendReviewDialogShowsSummaryAndConfirmCancelCallbacksFire() {
        var confirmed = 0
        var cancelled = 0
        val msg = MessageEntity("u1", "c1", null, MessageRoles.USER, "帮我分析这批数据", provider = "deepseek", model = "deepseek-flash", createdAt = 1L)
        val plan = TurnPlan(
            conversationId = "c1", expectedLeaf = null, isNew = true,
            preferredModel = "deepseek-flash", thinking = "off", taskMode = true,
            path = listOf(msg), files = emptyList(), insertUser = true,
            permissionMode = AgentPermissionMode.AUTO_EDIT,
        )
        val review = PendingSendReview(
            snapshotId = "snap-ui-1", plan = plan,
            reasons = listOf("使用「自动编辑」权限：模型修改白名单文件不再逐次弹窗确认"),
            providerLabel = "DeepSeek", endpointHost = "api.deepseek.com",
            budgetLimitCnyMicros = 1_000_000L, estimatedHighCnyMicros = 12_345L, demoMode = true,
            clearDraftAfterSend = true, draftTextSnapshot = "帮我分析这批数据", stagedSnapshot = emptyList(),
        )
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                SendReviewDialog(review = review, onConfirm = { confirmed++ }, onDismiss = { cancelled++ })
            }
        }
        composeRule.onNodeWithText("发送前复核（高风险项需确认）").assertIsDisplayed()
        composeRule.onNodeWithText("• 使用「自动编辑」权限：模型修改白名单文件不再逐次弹窗确认").assertExists()
        composeRule.onNodeWithText("服务商：DeepSeek（主机 api.deepseek.com）").assertExists()
        composeRule.onNodeWithText("确认发送").assertExists()
        composeRule.onNodeWithText("返回编辑").assertExists()
        composeRule.onNodeWithTag("send-review-confirm").performClick()
        assertEquals(1, confirmed)
        composeRule.onNodeWithTag("send-review-cancel").performClick()
        assertEquals(1, cancelled)
    }

    @Test
    fun persistentScheduleCardShowsOnlyCurrentConversationAndSupportsRebindAndExpand() {
        fun task(id: String, conv: String, title: String, updatedAt: Long, state: String = ScheduleStates.PENDING_CONFIRM) =
            ScheduledTaskEntity(
                id = id, conversationId = conv, snapshotId = "snap-$id", state = state,
                title = title, draftText = title, providerProfileId = "deepseek", model = "deepseek-flash",
                permissionMode = "ask", createdAt = updatedAt, updatedAt = updatedAt,
            )
        val otherConvTask = task("other1", "conv-other", "OTHER_CONV_SECRET_TASK", 999L)
        val ownTasks = (1..4).map { i -> task("own$i", "conv-self", "本会话任务$i", i * 10L) }

        val convTasks = mutableStateOf(emptyList<ScheduledTaskEntity>())
        var reboundId: String? = null
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PersistentScheduleCard(
                        tasks = convTasks.value,
                        allTasks = ownTasks + otherConvTask,
                        onConfirm = {}, onStop = {}, onDelete = {},
                        onRebind = { reboundId = it },
                    )
                }
            }
        }
        // Even when global queue has tasks, an empty current-conversation list never leaks other conversations.
        composeRule.onNodeWithText("OTHER_CONV_SECRET_TASK").assertDoesNotExist()

        convTasks.value = ownTasks
        composeRule.waitForIdle()
        // Sorted updatedAt DESC -> first 3 are 4, 3, 2 (task 1 hidden until expanded).
        composeRule.onNodeWithText("[待确认] 本会话任务4").assertExists()
        composeRule.onNodeWithText("[待确认] 本会话任务3").assertExists()
        composeRule.onNodeWithText("[待确认] 本会话任务2").assertExists()
        composeRule.onNodeWithText("[待确认] 本会话任务1").assertDoesNotExist()
        composeRule.onNodeWithText("OTHER_CONV_SECRET_TASK").assertDoesNotExist()
        composeRule.onNodeWithText("本会话统计：待确认 4 · 等待预算 0 · 结果待核对 0 · 已中断 0 · 已完成 0").assertExists()
        assertEquals(3, composeRule.onAllNodesWithText("按当前环境重绑").fetchSemanticsNodes().size)
        composeRule.onAllNodesWithText("按当前环境重绑")[0].performClick()
        assertEquals("own4", reboundId)

        composeRule.onNodeWithText("展开本会话全部 4 项").performClick()
        composeRule.onNodeWithText("[待确认] 本会话任务1").assertExists()
        composeRule.onNodeWithText("OTHER_CONV_SECRET_TASK").assertDoesNotExist()
    }
}
