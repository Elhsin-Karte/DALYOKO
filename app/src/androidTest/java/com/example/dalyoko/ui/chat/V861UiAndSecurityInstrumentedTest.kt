package com.example.dalyoko.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.local.*
import com.example.dalyoko.ui.theme.DalyokoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V861UiAndSecurityInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private class TestVmOwner : ViewModelStoreOwner {
        val store = ViewModelStore()
        override val viewModelStore: ViewModelStore get() = store
    }

    @Test
    fun memoryCenterUiEditTogglePeekAndProjectionWithoutChangingLeaf(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        val phase = mutableStateOf(true)
        try {
            container.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!container.isDemoModeActive()) delay(30) }
            val cid = "mc-ui-c"
            val msgs = listOf(
                MessageEntity("u1", cid, null, MessageRoles.USER, "第一条用户原文约束内容", createdAt = 1),
                MessageEntity("a1", cid, "u1", MessageRoles.ASSISTANT, "回答一", createdAt = 2),
                MessageEntity("u2", cid, "a1", MessageRoles.USER, "第二条提问", createdAt = 3),
                MessageEntity("a2", cid, "u2", MessageRoles.ASSISTANT, "当前回答", createdAt = 4),
            )
            db.conversationDao().insert(ConversationEntity(cid, "记忆中心UI", "a2", "offline", 1L, 1L))
            db.messageDao().insertAll(msgs)
            db.contextPinDao().upsert(ContextPinEntity("p1", cid, "固定来源约束_AAA", "u1", "a2", 10L))
            val model = ChatViewModel(container, cid, fresh = false)
            vm = model

            composeRule.setContent {
                DalyokoTheme(darkTheme = false) {
                    if (phase.value) MemoryCenterDialog(vm = model, onClose = {})
                }
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("记忆中心统计", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("查看实际发送内容", substring = true).performScrollTo().performClick()
            composeRule.waitUntil(8_000) {
                composeRule.onAllNodesWithText("实际发送内容投影（只读，未上传未发送）", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("关闭投影").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("实际发送内容投影（只读，未上传未发送）", substring = false).fetchSemanticsNodes().isEmpty()
            }

            composeRule.onNodeWithTag("memory-pin-edit-p1").performScrollTo().performClick()
            composeRule.onNodeWithTag("memory-edit-input").performTextReplacement("固定来源约束_BBB")
            composeRule.onNodeWithText("保存编辑").performClick()
            withTimeout(5_000) {
                while (withContext(Dispatchers.IO) { db.contextPinDao().getByConversation(cid).first { it.id == "p1" }.text } != "固定来源约束_BBB") delay(50)
            }

            composeRule.onNodeWithTag("memory-pin-toggle-p1").performScrollTo().performClick()
            withTimeout(5_000) { while ("p1" !in container.settingsStore.disabledContextPinIds.first()) delay(50) }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("状态：已失效（不进入后续压缩/检查点上下文）", substring = false).fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("memory-pin-peek-p1").performScrollTo().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("查看原文（只读，不改续聊位置）", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("关闭原文预览").performClick()
            assertEquals("a2", withContext(Dispatchers.IO) { db.conversationDao().get(cid)!!.currentLeafId })

            model.setPinDisabled("p1", false)
            withTimeout(5_000) { while ("p1" in container.settingsStore.disabledContextPinIds.first()) delay(40) }
        } finally {
            phase.value = false
            runCatching { composeRule.waitForIdle() }
            delay(150)
            vm?.let { runCatching { it.viewModelScope.cancel() } }
            runCatching { container.settingsStore.setPinDisabledCleanupForTest() }
            runCatching { container.settingsStore.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
        Unit
    }

    private suspend fun com.example.dalyoko.data.SettingsStore.setPinDisabledCleanupForTest() {
        for (id in disabledContextPinIds.first().toList()) setContextPinDisabled(id, false)
    }

    @Test
    fun chatScreenDynamicNonDeepseekKeyPromptDoesNotHardcodeDeepSeek(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val owner = TestVmOwner()
        val phase = mutableStateOf(true)
        val cid = "chat-dyn-key"
        val profile = ProviderProfile("custom-claude-x", ProviderType.ANTHROPIC, "Claude内测服务商X", "https://api.anthropic.com/", "claude-test-model")
        val prevProvider = container.settingsStore.activeProviderId.first()
        val prevModel = container.settingsStore.defaultModel.first()
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        try {
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(30) }
            container.apiKeyStore.clear(profile.id)
            container.settingsStore.upsertProviderProfile(profile)
            container.settingsStore.selectActiveProvider(profile.id, profile.defaultModel)
            container.selectProfile(profile.id)
            db.conversationDao().insert(ConversationEntity(cid, "动态服务商提示", null, profile.defaultModel, 1L, 1L))
            withTimeout(5_000) { while (container.activeProfile.value.id != profile.id) delay(30) }

            composeRule.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    DalyokoTheme(darkTheme = false) {
                        if (phase.value) ChatScreen(container, cid, fresh = false, onMenu = {}, onNew = {}, onNavigate = {})
                    }
                }
            }
            composeRule.waitUntil(12_000) {
                composeRule.onAllNodesWithText("尚未为 Claude内测服务商X", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("尚未为 Claude内测服务商X", substring = true)[0].assertIsDisplayed()
            assertTrue(composeRule.onAllNodesWithText("添加 DeepSeek API 密钥后即可发送", substring = true).fetchSemanticsNodes().isEmpty())
        } finally {
            phase.value = false
            runCatching { composeRule.waitForIdle() }
            runCatching { composeRule.runOnUiThread { owner.store.clear() } }
            delay(200)
            runCatching {
                container.settingsStore.selectActiveProvider(prevProvider, prevModel)
                container.selectProfile(prevProvider)
                container.settingsStore.deleteProviderProfile(profile.id)
                container.apiKeyStore.clear(profile.id)
                container.settingsStore.setDemoMode(prevDemo)
            }
            delay(200)
            runCatching { db.close() }
        }
        Unit
    }
}
