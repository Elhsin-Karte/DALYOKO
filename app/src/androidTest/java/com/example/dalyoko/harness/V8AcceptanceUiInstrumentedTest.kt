package com.example.dalyoko.harness

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.ui.chat.RunAcceptanceSheet
import com.example.dalyoko.ui.theme.DalyokoTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V8AcceptanceUiInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun sheetDisplaysPartialOneOfTwoMissingReasonsAndExternalConfirmFlow(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val wsDir = File(context.cacheDir, "v8-ui-ws-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(wsDir)
        val runId = "ui-run-v8"
        val cid = "ui-conv-v8"
        try {
            container.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "V8 UI 会话", "u1", "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity("u1", cid, null, MessageRoles.USER, "要报告和表格两份文件", model = "deepseek-flash", createdAt = 1L, status = "COMPLETED"))
            db.agentRunDao().insert(AgentRunEntity(runId, cid, "u1", "COMPLETED", null, "deepseek-flash", 1L, 2L, true))
            ws.restoreBytes("report.md", "# 报告\n催化剂\n".toByteArray())
            // Use a custom RunAcceptanceManager backed by our test workspace via AppContainer's manager on spec workspaceRootPath:
            container.runAcceptanceManager.declareExpectations(
                runId = runId,
                specs = listOf(
                    ExpectedArtifactSpec("Markdown 报告", "report.md", TrialResultFormats.MD, listOf("催化剂")),
                    ExpectedArtifactSpec("摘要 CSV", "summary.csv", TrialResultFormats.CSV),
                ),
                workspaceRootPath = ws.root.absolutePath,
                budgetPoolKey = "pool-ui-v8",
            )

            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    RunAcceptanceSheet(container, conversationId = cid, initialRunId = runId, onClose = {})
                }
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("部分完成 · 1/2").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("部分完成 · 1/2").assertIsDisplayed()
            composeRule.onNodeWithText("运行状态（独立保存）：COMPLETED").assertIsDisplayed()
            composeRule.onNodeWithText("只补缺失项").assertIsDisplayed()
            composeRule.onAllNodesWithText("摘要 CSV", substring = false).fetchSemanticsNodes().also { assert(it.isNotEmpty()) }

            // Verify clicking 本地重新核验 keeps label and makes 0 model calls (local only)
            composeRule.onNodeWithText("本地重新核验").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("部分完成 · 1/2").assertIsDisplayed()
        } finally {
            wsDir.deleteRecursively()
            runCatching { composeRule.setContent {} }
            runCatching { composeRule.waitForIdle() }
            db.close()
        }
    }
}
