package com.example.dalyoko.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.FileEditTool
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.TaskApproval
import com.example.dalyoko.harness.collectDiagnosticReport
import com.example.dalyoko.ui.ApprovalDialog
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
class V832DiagnosticApprovalAndSettingsUiInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun resetProMode() {
        runBlocking { com.example.dalyoko.data.SettingsStore(context).setProUiModeEnabled(false) }
    }

    private class LocalOwner : ViewModelStoreOwner {
        val store = ViewModelStore()
        override val viewModelStore: ViewModelStore get() = store
    }

    @Test
    fun diagnosticCollectorAndDialogExcludeSecretsAndCopyOnlyOnUserClick() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        try {
            container.recovered.await()
            val cid = "diag-conv-secret"
            db.conversationDao().insert(ConversationEntity(cid, "会话标题秘密CANARY_TITLE_55", "m-ok", "deepseek-flash", 1L, 2L))
            db.messageDao().insertAll(
                listOf(
                    MessageEntity("m-ok", cid, null, MessageRoles.USER, "聊天正文秘密ENC_CHAT_CANARY_9911", createdAt = 1L, status = "COMPLETED"),
                    MessageEntity("m-2", cid, "m-ok", MessageRoles.USER, "第二条提问", createdAt = 2L, status = "COMPLETED"),
                ),
            )
            db.agentRunDao().insert(AgentRunEntity("run-ok", cid, "m-ok", RunStatuses.COMPLETED, null, "deepseek-flash", 1L, 2L))
            db.agentRunDao().insert(
                AgentRunEntity(
                    "run-fail-secret", cid, "m-2", RunStatuses.FAILED,
                    error = "HTTP 401 invalid key sk-canary-diag-77777 Authorization: Bearer bearer-canary-888 https://api.deepseek.com/v1?api_key=query-canary-123 at /storage/emulated/0/私人秘密文件.txt",
                    modelId = "deepseek-flash", startedAt = 3L, finishedAt = 4L,
                ),
            )

            val report = collectDiagnosticReport(context, db)
            assertTrue(report.contains("8.6.2"))
            assertTrue("报告应含数据库版本行", report.contains("数据库版本") || report.contains("Database"))
            assertTrue(report.contains("可用存储") && report.contains("HTTP_401") && report.contains("内存") && report.contains("备份"))
            for (secret in listOf("ENC_CHAT_CANARY_9911", "sk-canary-diag-77777", "bearer-canary-888", "query-canary-123", "私人秘密文件", "CANARY_TITLE_55")) {
                assertFalse("诊断报告绝不能包含敏感哨兵 $secret：\n$report", report.contains(secret))
            }

            val visible = androidx.compose.runtime.mutableStateOf(true)
            composeRule.setContent {
                if (visible.value) {
                    DalyokoTheme(darkTheme = false) {
                        DiagnosticReportDialog(container = container, onClose = {})
                    }
                }
            }
            try {
                composeRule.waitUntil(8_000) {
                    composeRule.onAllNodesWithText("数据库版本", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("diagnostic-report-preview").assertExists()
                composeRule.onNodeWithText("复制到剪贴板").performClick()
                // Button writes clipboard inside scope.launch before setting copied=true UI label.
                composeRule.waitUntil(6_000) {
                    composeRule.onAllNodesWithText("已复制到系统剪贴板。").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.waitForIdle()

                val cm = context.getSystemService(ClipboardManager::class.java)
                var clip = cm?.primaryClip
                kotlinx.coroutines.withTimeout(6_000) {
                    while (clip == null || clip!!.itemCount == 0) {
                        kotlinx.coroutines.delay(80)
                        composeRule.waitForIdle()
                        clip = cm?.primaryClip
                    }
                }
                assertNotNull("用户点击复制后剪贴板应有内容", clip)
                val clipText = clip!!.getItemAt(0).coerceToText(context).toString()
                assertTrue("复制到剪贴板的应是预览的脱敏报告全文（实际长度=${clipText.length}）", clipText.contains("数据库版本") && clipText.length > 200)
                assertFalse("剪贴板内容同样不得含聊天哨兵", clipText.contains("ENC_CHAT_CANARY_9911") || clipText.contains("sk-canary-diag"))
            } finally {
                runCatching { visible.value = false }
                runCatching { composeRule.waitForIdle() }
                runCatching { kotlinx.coroutines.delay(150) }
            }
        } finally {
            runCatching { context.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip() }
            container.appScope.coroutineContext[Job]?.let { it.cancelAndJoin() }
            runCatching { db.close() }
        }
    }

    @Test
    fun approvalDialogShowsReversibilityAndSettingsBasicVsProGroupingReactive() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val owner = LocalOwner()
        val phase = androidx.compose.runtime.mutableStateOf(0)
        try {
            container.recovered.await()
            val request = TaskApproval(
                id = "ap-v832", conversationId = "c-ap", runId = "r-ap", messageId = "m-ap",
                call = ToolCall("tc1", FileEditTool.TOOL_NAME, """{"path":"note.txt","oldText":"a","newText":"b"}"""),
                spec = FileEditTool().spec, site = null, overwrites = true,
            )
            composeRule.setContent {
                when (phase.value) {
                    0 -> DalyokoTheme(darkTheme = false) { ApprovalDialog(container, request) {} }
                    1 -> CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                        DalyokoTheme(darkTheme = false) {
                            SettingsScreen(container = container, onBack = {})
                        }
                    }
                    else -> Unit
                }
            }
            composeRule.onNodeWithText("可恢复程度", substring = true).performScrollTo().assertIsDisplayed()
            phase.value = 1
            composeRule.waitForIdle()

            container.settingsStore.setProUiModeEnabled(false)
            composeRule.waitUntil(8_000) {
                composeRule.onAllNodesWithText("专业模式", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("基础模式默认应直接展示聊天记录备份入口", composeRule.onAllNodesWithText("聊天记录完整备份与恢复", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertEquals("基础模式下不展示专业审计按钮（非 Lazy 布局中不存在即未组合）", 0, composeRule.onAllNodesWithText("数据完整性自检（只读）").fetchSemanticsNodes().size)
            assertTrue("基础模式应提供生成脱敏诊断报告入口供普通用户排障", composeRule.onAllNodesWithText("生成脱敏诊断报告", substring = true).fetchSemanticsNodes().isNotEmpty())

            container.settingsStore.setProUiModeEnabled(true)
            withTimeout(5_000) {
                while (composeRule.onAllNodesWithText("数据完整性自检（只读）").fetchSemanticsNodes().isEmpty()) delay(60)
            }
            assertTrue(composeRule.onAllNodesWithText("数据完整性自检（只读）").fetchSemanticsNodes().isNotEmpty())
            assertTrue(composeRule.onAllNodesWithText("工具", substring = false).fetchSemanticsNodes().isNotEmpty())
        } finally {
            runCatching { phase.value = -1 }
            runCatching { composeRule.waitForIdle() }
            runCatching { composeRule.runOnUiThread { owner.store.clear() } }
            withContext(Dispatchers.IO) {
                runCatching { container.settingsStore.setProUiModeEnabled(false) }
            }
            delay(150)
            container.appScope.coroutineContext[Job]?.let { it.cancelAndJoin() }
            runCatching { db.close() }
        }
    }
}
