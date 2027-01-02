package com.example.dalyoko.ui.chat

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.dataStore
import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.AskUserQuestionTool
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.ModelStreamDelta
import com.example.dalyoko.harness.TaskApproval
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.TerminalRunTool
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.ToolCatalog
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.ui.ApprovalDialog
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewAutomationInstrumentedRedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun db(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private suspend fun runPrepareScenario(flagValue: Boolean, block: suspend (ChatViewModel, AtomicInteger) -> Unit) {
        val database = db()
        val c = AppContainer(context, database)
        val oldDemo = c.settingsStore.demoModeEnabled.first()
        val oldPerm = c.settingsStore.permissionMode.first()
        val oldProv = c.settingsStore.activeProviderId.first()
        val oldModel = c.settingsStore.defaultModel.first()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val modelCalls = AtomicInteger(0)
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val profId = "autoRev" + suffix
        val cid = "auto-rev-" + suffix
        var vm: ChatViewModel? = null
        try {
            context.dataStore.edit { it[booleanPreferencesKey("auto_approve_send_review")] = flagValue }
            c.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (c.isDemoModeActive()) delay(20) }
            c.settingsStore.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            val prof = ProviderProfile(id = profId, type = ProviderType.OPENAI_COMPAT, label = "离线回环测试商", baseUrl = "https://autorev-" + suffix + ".invalid/v1/", defaultModel = "model-auto")
            c.saveProfile(prof)
            c.apiKeyStore.save("sk-synthetic-autorev-" + suffix, profId)
            withTimeout(5_000) { while (c.profileForIdOrNull(profId) == null) delay(20) }
            c.selectProfile(profId)
            withTimeout(5_000) { while (c.activeProfile.value.id != profId) delay(20) }
            val provider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelCalls.incrementAndGet()
                    return ModelResponse(content = "离线桩回复")
                }
            }
            val tc = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> provider },
                loadKey = { "sk-synthetic-autorev-" + suffix }, loadKeyForProfile = { "sk-synthetic-autorev-" + suffix }, tools = { emptyList() },
            )
            val viewModel = ChatViewModel(c, cid, fresh = true, coordinatorOverride = tc)
            vm = viewModel
            withTimeout(5_000) { viewModel.permissionMode.first { it == AgentPermissionMode.AUTO_EDIT } }
            withContext(Dispatchers.Main) { viewModel.draft.value = "自动复核开关测试文本" }
            viewModel.prepare()
            block(viewModel, modelCalls)
        } finally {
            runCatching { vm?.cancelPendingReview() }
            runCatching { withTimeout(5_000) { vm?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin() } }
            scope.coroutineContext[Job]?.cancelAndJoin()
            runCatching { c.apiKeyStore.clear(profId) }
            runCatching { c.deleteProfile(profId) }
            runCatching { c.settingsStore.setDemoMode(oldDemo) }
            runCatching { c.settingsStore.setPermissionMode(oldPerm) }
            if (oldProv.isNotBlank()) runCatching { c.settingsStore.selectActiveProvider(oldProv, oldModel) }
            context.dataStore.edit { it[booleanPreferencesKey("auto_approve_send_review")] = false }
            database.close()
        }
    }

    @Test
    fun autoApproveSendReviewToggleSkipsHighRiskReviewAndSends(): Unit = runBlocking {
        runPrepareScenario(flagValue = true) { viewModel, modelCalls ->
            withTimeoutOrNull(4_000) { while (viewModel.pendingReview.value == null && modelCalls.get() == 0) delay(30) }
            assertNull("开启取消发送前复核后不应再弹出待确认复核窗", viewModel.pendingReview.value)
            assertTrue("开启取消发送前复核后应直接准入并请求模型", modelCalls.get() > 0)
        }
    }

    @Test
    fun reviewStillPromptsWhenAutoApproveFlagIsFalsePositiveControl(): Unit = runBlocking {
        runPrepareScenario(flagValue = false) { viewModel, _ ->
            withTimeoutOrNull(5_000) { while (viewModel.pendingReview.value == null) delay(30) }
            val review = viewModel.pendingReview.value
            assertNotNull("关闭开关时高风险自动编辑复核必须照常弹出", review)
            assertTrue("复核理由应说明自动编辑权限", review!!.reasons.any { it.contains("自动编辑") })
        }
    }

    @Test
    fun continueConfirmTogglePersistedInSettingsStore() = runBlocking {
        val database = db()
        val s = com.example.dalyoko.data.SettingsStore(context)
        try {
            val beforeDefault = context.dataStore.data.first()[booleanPreferencesKey("auto_skip_continue_confirm")] ?: false
            assertEquals("DataStore 默认必须保留原二次确认以兼容既有契约", false, beforeDefault)
            val getMethod = try {
                s.javaClass.getMethod("getAutoSkipContinueConfirm")
            } catch (e: Exception) {
                throw AssertionError("SettingsStore 必须提供 autoSkipContinueConfirm Flow 属性", e)
            }
            val setter = try {
                s.javaClass.getMethod("setAutoSkipContinueConfirm", Boolean::class.javaObjectType)
            } catch (e: Exception) {
                throw AssertionError("SettingsStore 必须提供 setAutoSkipContinueConfirm(Boolean)", e)
            }
            @Suppress("UNCHECKED_CAST")
            val flow = getMethod.invoke(s) as Flow<Boolean>
            assertEquals(false, flow.first())
            setter.invoke(s, true)
            assertEquals(true, flow.first())
            assertEquals(true, context.dataStore.data.first()[booleanPreferencesKey("auto_skip_continue_confirm")])
            setter.invoke(s, false)
            assertEquals(false, flow.first())
        } finally {
            context.dataStore.edit { it[booleanPreferencesKey("auto_skip_continue_confirm")] = false }
            database.close()
        }
    }

    @Test
    fun autoSkipAskUserQuestionToggleHidesQuestionDialog() = runBlocking {
        val database = db()
        val c = AppContainer(context, database)
        context.dataStore.edit { it[booleanPreferencesKey("auto_skip_ask_user_question")] = true }
        val visible = mutableStateOf(true)
        val args = buildJsonObject {
            putJsonArray("questions") {
                addJsonObject {
                    put("question", "想让我做哪件事？")
                    put("header", "确认意图")
                    put("multiSelect", false)
                    putJsonArray("options") {
                        addJsonObject { put("label", "只是随口咕咕咕"); put("description", "闲聊") }
                        addJsonObject { put("label", "有新任务"); put("description", "交给模型处理") }
                    }
                }
            }
        }.toString()
        val approval = TaskApproval(
            id = "ask-toggle-" + UUID.randomUUID().toString().take(6),
            conversationId = "conv-ask-toggle",
            runId = "run-ask-toggle",
            messageId = "msg-ask-toggle",
            call = ToolCall("tc-ask-toggle", AskUserQuestionTool.TOOL_NAME, args),
            spec = AskUserQuestionTool().spec,
            site = null,
            overwrites = false,
        )
        try {
            composeRule.setContent {
                if (visible.value) {
                    ApprovalDialog(container = c, request = approval, dismiss = {})
                }
            }
            runCatching {
                composeRule.waitUntil(2_500) {
                    composeRule.onAllNodesWithText("模型向你提问").fetchSemanticsNodes().isEmpty()
                }
            }
            assertTrue("开启自动跳过提问开关后不应再显示模型提问弹窗", composeRule.onAllNodesWithText("模型向你提问").fetchSemanticsNodes().isEmpty())
            composeRule.runOnUiThread { visible.value = false }
            composeRule.waitForIdle()
        } finally {
            runCatching { composeRule.runOnUiThread { visible.value = false } }
            runCatching { composeRule.waitForIdle() }
            context.dataStore.edit { it[booleanPreferencesKey("auto_skip_ask_user_question")] = false }
            database.close()
        }
    }

    @Test
    fun dangerousToolApprovalStillShowsEvenWhenAskSkipEnabledPositiveControl() = runBlocking {
        val database = db()
        val c = AppContainer(context, database)
        context.dataStore.edit { it[booleanPreferencesKey("auto_skip_ask_user_question")] = true }
        val visible = mutableStateOf(true)
        val approval = TaskApproval(
            id = "exec-toggle-" + UUID.randomUUID().toString().take(6),
            conversationId = "conv-exec-toggle",
            runId = "run-exec-toggle",
            messageId = "msg-exec-toggle",
            call = ToolCall("tc-exec-toggle", TerminalRunTool.TOOL_NAME, buildJsonObject { put("command", "echo hi") }.toString()),
            spec = TerminalRunTool().spec,
            site = null,
            overwrites = false,
        )
        try {
            composeRule.setContent {
                if (visible.value) {
                    ApprovalDialog(container = c, request = approval, dismiss = {})
                }
            }
            composeRule.waitForIdle()
            runCatching {
                composeRule.waitUntil(3_000) {
                    composeRule.onAllNodesWithText("允许执行终端命令？").fetchSemanticsNodes().isNotEmpty()
                }
            }
            assertTrue("危险终端命令审批弹窗必须保留，不受提问跳过开关影响", composeRule.onAllNodesWithText("允许执行终端命令？").fetchSemanticsNodes().isNotEmpty())
            composeRule.runOnUiThread { visible.value = false }
            composeRule.waitForIdle()
        } finally {
            runCatching { composeRule.runOnUiThread { visible.value = false } }
            runCatching { composeRule.waitForIdle() }
            context.dataStore.edit { it[booleanPreferencesKey("auto_skip_ask_user_question")] = false }
            database.close()
        }
    }

    @Test
    fun filesExportToolProducesRealPdfAndRealDocxNotFakeText() = runBlocking {
        val tool = ToolCatalog.tools.firstOrNull { it.spec.name == "files_export" }
        assertNotNull("必须向 Agent 提供 files_export 工具以生成真实 PDF 与 Word", tool)
        val t = tool!!
        val ws = WorkspaceFiles.appWorkspace()
        val sub = "kc-export-test/" + UUID.randomUUID().toString().take(8)
        val lf = 10.toChar().toString()
        val md = "# 请假条" + lf + lf + "尊敬的张老师：您好，学生小明因身体不适请假一天。"
        val pdfPath = sub + "/leave.pdf"
        val docxPath = sub + "/leave.docx"
        val mdPath = sub + "/source.md"
        try {
            val pdfArgs = buildJsonObject {
                put("format", "pdf")
                put("path", pdfPath)
                put("title", "请假条")
                put("markdown", md)
            }.toString()
            t.execute(pdfArgs)
            val pdfBytes = ws.readBytesIfExists(pdfPath)
            assertNotNull("PDF 导出后工作区必须存在目标文件", pdfBytes)
            assertEquals("%PDF-", String(pdfBytes!!, 0, 5, Charsets.ISO_8859_1))
            val f = ws.resolve(pdfPath)
            val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            try {
                assertTrue("真实 PDF 至少包含一页", renderer.pageCount >= 1)
                val page = renderer.openPage(0)
                page.close()
            } finally {
                renderer.close()
            }

            val docxArgs = buildJsonObject {
                put("format", "docx")
                put("path", docxPath)
                put("markdown", md)
            }.toString()
            t.execute(docxArgs)
            val docxBytes = ws.readBytesIfExists(docxPath)
            assertNotNull("DOCX 导出后工作区必须存在目标文件", docxBytes)
            assertTrue("真实 docx 必须是 ZIP(OOXML) 字节", docxBytes!![0] == 0x50.toByte() && docxBytes[1] == 0x4B.toByte())
            val readBack = DocxCodec.readToMarkdown(ByteArrayInputStream(docxBytes))
            assertTrue("docx 内容应含标题", readBack.contains("请假条"))
            assertTrue("docx 内容应含正文", readBack.contains("张老师"))

            ws.restoreBytes(mdPath, md.toByteArray(Charsets.UTF_8))
            val fromSrcArgs = buildJsonObject {
                put("format", "docx")
                put("path", sub + "/from-source")
                put("sourcePath", mdPath)
            }.toString()
            t.execute(fromSrcArgs)
            assertNotNull("未写扩展名时应自动补 .docx 并支持 sourcePath 读取", ws.readBytesIfExists(sub + "/from-source.docx"))
        } finally {
            runCatching { ws.deleteFile(pdfPath) }
            runCatching { ws.deleteFile(docxPath) }
            runCatching { ws.deleteFile(mdPath) }
            runCatching { ws.deleteFile(sub + "/from-source.docx") }
        }
    }
}
