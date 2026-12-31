package com.example.dalyoko.ui.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.PendingSendReview
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.ui.theme.DalyokoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExtensionReviewFullTextUiRedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun longTemplatePromptMustRenderFullExpandedTextInReviewDialog() {
        val tailToken = "UNIQUE_TEMPLATE_TAIL_TOKEN_887766"
        val longBody = "模板指令段落：" + "请严格依据上下文整理要点。".repeat(220)
        val longText = longBody + "\n\n" + tailToken
        val plan = TurnPlan(
            conversationId = "c-ext-review-red",
            expectedLeaf = null,
            isNew = true,
            preferredModel = "deepseek-chat",
            thinking = "auto",
            taskMode = false,
            path = listOf(MessageEntity(id = "m-ext-1", conversationId = "c-ext-review-red", parentId = null, role = MessageRoles.USER, content = longText, createdAt = 1_700_000_000_000L)),
            files = emptyList(),
            insertUser = true,
            permissionMode = AgentPermissionMode.CHAT,
            toolWhitelist = emptySet(),
            permissionCeiling = AgentPermissionMode.CHAT,
        )
        val review = PendingSendReview(
            snapshotId = "snap-ext-red-1",
            plan = plan,
            reasons = listOf("用户选用的模板：项目交接（v1.0.0）", "模板本身免费，发送后可能产生模型费用；提交的模板会成为本轮聊天记录"),
            providerLabel = "DeepSeek",
            endpointHost = "api.deepseek.com",
            budgetLimitCnyMicros = 2_000_000L,
            estimatedHighCnyMicros = 12_345L,
            demoMode = false,
            clearDraftAfterSend = false,
            draftTextSnapshot = longText,
            stagedSnapshot = emptyList(),
        )
        composeRule.setContent {
            DalyokoTheme(darkTheme = false) {
                SendReviewDialog(review = review, onConfirm = {}, onDismiss = {})
            }
        }
        composeRule.onNodeWithText(tailToken, substring = true, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(tailToken, substring = true, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }
}
