package com.example.dalyoko.ui.extensions

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.extension.BundledCatalog
import com.example.dalyoko.extension.ExtensionRepository
import com.example.dalyoko.extension.ExtensionScope
import com.example.dalyoko.extension.ExtensionStateStore
import com.example.dalyoko.extension.ExtensionStatus
import com.example.dalyoko.ui.home.WorkDrawer
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class UiMemStore : ExtensionStateStore {
    private val flow = MutableStateFlow<Map<String, String>>(emptyMap())
    override val updates: Flow<Map<String, String>> = flow.map { it.toMap() }
    override suspend fun readAll(): Map<String, String> = flow.value.toMap()
    override suspend fun put(key: String, value: String) { flow.value = flow.value + (key to value) }
    override suspend fun remove(key: String) { flow.value = flow.value - key }
}

@RunWith(AndroidJUnit4::class)
class ExtensionCenterUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun extensionCenterBrowseSearchAddDefaultDisabledToggleDetailPreviewAndRemove() {
        val repo = ExtensionRepository(UiMemStore(), catalogLoader = { BundledCatalog.loadFromAssets(context) })
        val scopeFlow = MutableStateFlow(ExtensionScope.of(false, "ui-test-ws"))
        val scope = scopeFlow.value
        val backClicks = intArrayOf(0)

        composeRule.setContent {
            val states by remember { repo.observeStates(scopeFlow) }.collectAsState(initial = emptyMap())
            var query by remember { mutableStateOf("") }
            var tab by remember { mutableStateOf(0) }
            var notice by remember { mutableStateOf<String?>(null) }
            DalyokoTheme(darkTheme = false) {
                ExtensionCenterContent(
                    items = repo.items,
                    states = states,
                    query = query,
                    onQueryChange = { query = it },
                    selectedTab = tab,
                    onTabSelected = { tab = it },
                    environmentLabel = "当前管理：测试环境",
                    catalogError = repo.catalogError,
                    notice = notice,
                    onAdd = { id -> runBlocking { notice = repo.add(id, scope) } },
                    onEnable = { id -> runBlocking { notice = repo.enable(id, scope) } },
                    onReviewAndEnable = { id -> runBlocking { notice = repo.reviewAndEnable(id, scope) } },
                    onDisable = { id -> runBlocking { notice = repo.disable(id, scope) } },
                    onRemove = { id -> runBlocking { notice = repo.remove(id, scope) } },
                    onAcknowledgeReview = { id -> runBlocking { notice = repo.acknowledgeReview(id, scope) } },
                    onBack = { backClicks[0]++ },
                    onClearNotice = { notice = null },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("本机技能 · 仅提供文字模板").assertExists()
        composeRule.onNodeWithText("发现").assertExists()
        composeRule.onNodeWithText("已添加").assertExists()
        composeRule.onAllNodesWithText("下载", substring = false).let { assertEquals(0, it.fetchSemanticsNodes().size) }

        // Add -> default disabled
        composeRule.onNodeWithTag("ext-add-dalyoko.handoff").performScrollTo().performClick()
        composeRule.waitUntil(3_000) { runBlocking { repo.stateOf("dalyoko.handoff", scope)?.isAdded == true } }
        assertEquals(ExtensionStatus.ADDED_DISABLED, runBlocking { repo.stateOf("dalyoko.handoff", scope)!!.status })
        assertTrue(runBlocking { repo.enabledItems(scope).isEmpty() })

        // Enable from list -> ENABLED
        composeRule.onNodeWithTag("ext-enable-dalyoko.handoff").performScrollTo().performClick()
        composeRule.waitUntil(3_000) { runBlocking { repo.stateOf("dalyoko.handoff", scope)?.enabledEffective == true } }
        assertTrue(runBlocking { repo.enabledItems(scope).isNotEmpty() })

        // Switch to Added tab -> only added item appears
        composeRule.onNodeWithTag("ext-tab-added").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ext-card-dalyoko.handoff").assertExists()
        composeRule.onNodeWithTag("ext-card-dalyoko.study").assertDoesNotExist()

        // Open detail -> full text, preset example label, author/version/scope & cost notes
        composeRule.onNodeWithTag("ext-open-dalyoko.handoff").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ext-detail-body").assertExists()
        composeRule.onNodeWithText("预置示例").assertExists()
        composeRule.onNodeWithText("完整正文（只读纯文本模板）").assertExists()

        // Local preview is pure text only and does not change repo enabled state
        composeRule.onNodeWithTag("ext-local-preview-toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("ext-local-preview-output").assertExists()
        assertEquals(ExtensionStatus.ENABLED, runBlocking { repo.stateOf("dalyoko.handoff", scope)!!.status })

        // Remove confirmation dialog explains preserved records, then removes -> NOT_ADDED
        composeRule.onNodeWithTag("ext-detail-remove").performScrollTo().performClick()
        composeRule.onNodeWithText("移除只清除本扩展在当前环境下的选择与启停状态", substring = true).assertExists()
        composeRule.onNodeWithTag("ext-confirm-remove").performClick()
        composeRule.waitUntil(3_000) { runBlocking { repo.stateOf("dalyoko.handoff", scope)?.isAdded == false } }
        assertEquals(ExtensionStatus.NOT_ADDED, runBlocking { repo.stateOf("dalyoko.handoff", scope)!!.status })

        // Back to list and search filters to study item
        composeRule.onNodeWithContentDescription("返回列表").performClick()
        composeRule.onNodeWithTag("ext-tab-discover").performClick()
        composeRule.onNodeWithTag("ext-search-input").performClick()
        composeRule.onNodeWithTag("ext-search-input").performTextInput("错题")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ext-card-dalyoko.study").assertExists()
        composeRule.onNodeWithTag("ext-card-dalyoko.handoff").assertDoesNotExist()
    }

    @Test
    fun workDrawerContainsExtensionCenterEntryNearWorkspaceFiles() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        c.recovered.await()
        val opened = mutableListOf<String>()
        try {
            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    WorkDrawer(container = c, newChat = {}, openChat = {}, open = { opened.add(it) })
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("扩展中心").assertExists().assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            assertTrue("点击侧栏扩展中心必须导航到 extensions 路由，实际回调 $opened", opened.contains("extensions"))
        } finally {
            db.close()
        }
    }
}
