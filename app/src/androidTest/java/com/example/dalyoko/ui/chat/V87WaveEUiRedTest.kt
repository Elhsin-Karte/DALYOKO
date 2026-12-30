package com.example.dalyoko.ui.chat

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.PersistentDraftStore
import com.example.dalyoko.ui.theme.DalyokoTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class WaveEVmOwner : ViewModelStoreOwner {
    val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store
}

@RunWith(AndroidJUnit4::class)
class V87WaveEUiRedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun n42PersistedFailedDraftIsVisibleAndRecoverableFromChatUi(): Unit {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val c = AppContainer(context, db)
        val cid = "c-n42-ui"
        val visible = mutableStateOf(true)
        val owner = WaveEVmOwner()
        val attFile = File(context.cacheDir, "ui-failed-${UUID.randomUUID()}.txt").apply { writeText("成绩单内容") }
        try {
            runBlocking {
                c.recovered.await()
                db.conversationDao().insert(ConversationEntity(cid, "失败草稿UI会话", "m0", "deepseek-chat", 1L, 1L))
                db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "hi", createdAt = 1L))
            }
            val att = AttachmentEntity(
                "att-ui-f", cid, "m0", "fui", "成绩单说明.txt", "text/plain", attFile.length(), attFile.absolutePath, createdAt = 1L,
            )
            runBlocking {
                PersistentDraftStore(db.persistentDraftDao()).save("$cid#failed_enqueue", "请分析我的个人成绩单失败草稿", listOf(att), null)
            }

            composeRule.setContent {
                if (visible.value) {
                    CompositionLocalProvider(androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides owner) {
                        DalyokoTheme(darkTheme = false) { ChatScreen(c, cid, fresh = false, onMenu = {}, onNew = {}, onNavigate = {}) }
                    }
                }
            }

            val found = runCatching {
                composeRule.waitUntil(6_000) {
                    composeRule.onAllNodesWithText("恢复草稿", substring = false).fetchSemanticsNodes().isNotEmpty()
                }
                true
            }.getOrDefault(false)
            assertTrue("重新进入聊天界面必须显示失败草稿恢复入口（「恢复草稿」按钮），用户不能只能靠数据库找回已保存失败内容", found)

            composeRule.onNodeWithText("恢复草稿", substring = false).performClick()
            runBlocking {
                withTimeout(5_000) {
                    while (PersistentDraftStore(db.persistentDraftDao()).load("$cid#failed_enqueue") != null) delay(40)
                }
            }
            composeRule.waitForIdle()
            val restoredNodes = composeRule.onAllNodes(androidx.compose.ui.test.hasText("请分析我的个人成绩单失败草稿", substring = true) and hasSetTextAction()).fetchSemanticsNodes()
            assertTrue("点击「恢复草稿」后失败正文必须进入输入框（实际匹配节点数 ${restoredNodes.size}）", restoredNodes.isNotEmpty())
            Unit
        } finally {
            composeRule.runOnIdle { visible.value = false }
            composeRule.waitForIdle()
            runBlocking {
                delay(150)
                owner.store.clear()
                runCatching { c.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
                delay(100)
                db.close()
            }
            attFile.delete()
        }
        Unit
    }
}
