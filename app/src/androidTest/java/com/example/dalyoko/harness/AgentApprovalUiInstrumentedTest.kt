package com.example.dalyoko.harness

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.ui.ApprovalDialog
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentApprovalUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var db: AppDatabase? = null
    private var container: AppContainer? = null
    private var contentVisible by mutableStateOf(true)

    @After
    fun tearDown() {
        contentVisible = false
        composeRule.waitForIdle()
        runBlocking {
            withTimeout(20_000) {
                container?.appScope?.let { scope ->
                    runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
                }
                runCatching { SettingsStore(context).setPermissionMode(AgentPermissionMode.ASK) }
                container = null
                db?.close()
                db = null
            }
        }
    }

    private suspend fun containerForTest(): AppContainer {
        val existing = container
        if (existing != null) return existing
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also { db = it }
        return AppContainer(context, database).also { c ->
            container = c
            withTimeout(20_000) {
                c.recovered.await()
                c.awaitStartupRecoveryForTest()
            }
        }
    }

    @Test
    fun filesEditApprovalShowsLineDiffPreviewInsteadOfRawJson(): Unit = runBlocking {
        val relPath = "ui-diff-${newId().take(8)}.txt"
        val file = resolveWorkspaceFile(relPath)
        val container = containerForTest()
        try {
            file.parentFile?.mkdirs()
            file.writeText("keep\nbefore line\ntail\n")
            val request = TaskApproval(
                id = newId(), conversationId = newId(), runId = newId(), messageId = newId(),
                call = ToolCall("e1", FileEditTool.TOOL_NAME, """{"path":"$relPath","oldText":"before line","newText":"after line"}"""),
                spec = FileEditTool().spec, site = null, overwrites = true,
            )
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) { if (contentVisible) ApprovalDialog(container, request) {} }
            }
            composeRule.onNodeWithText("允许修改工作区文件？").assertIsDisplayed()
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("+1").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithText("+1").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("- before line").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("+ after line").performScrollTo().assertIsDisplayed()
        } finally {
            contentVisible = false
            composeRule.waitForIdle()
            if (file.exists()) file.delete()
        }
    }

    @Test
    fun exitPlanDialogLocksApproveButtonsWhenPermissionRevisionChanged(): Unit = runBlocking {
        val container = containerForTest()
        val settings: SettingsStore = container.settingsStore
        settings.setPermissionMode(AgentPermissionMode.PLAN)
        assertEquals(AgentPermissionMode.PLAN, settings.permissionMode.first())
        val snapshotRevision = settings.permissionModeSnapshot().second
        try {
            val staleRequest = TaskApproval(
                id = newId(), conversationId = newId(), runId = newId(), messageId = newId(),
                call = ToolCall("p1", ExitPlanModeTool.TOOL_NAME, """{"plan":"1. 修改 A\n2. 验证 B"}"""),
                spec = ExitPlanModeTool().spec, site = null, overwrites = false,
                exitPlanContent = "1. 修改 A\n2. 验证 B", permissionRevision = snapshotRevision - 1,
            )
            var currentRequest by mutableStateOf(staleRequest)
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) { if (contentVisible) ApprovalDialog(container, currentRequest) {} }
            }
            composeRule.onNodeWithText("批准实施计划并退出计划模式？").assertIsDisplayed()
            composeRule.onNodeWithText("批准并切到「自动改文件」执行").assertDoesNotExist()
            composeRule.onNodeWithText("忽略本次").assertIsDisplayed()

            composeRule.runOnIdle { currentRequest = staleRequest.copy(id = newId(), permissionRevision = snapshotRevision) }
            composeRule.onNodeWithText("批准并切到「自动改文件」执行").assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithText("批准并切到「逐次确认」执行").assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithText("继续完善计划（留在计划模式）").assertIsDisplayed()
        } finally {
            contentVisible = false
            composeRule.waitForIdle()
            settings.setPermissionMode(AgentPermissionMode.ASK)
        }
    }
}
