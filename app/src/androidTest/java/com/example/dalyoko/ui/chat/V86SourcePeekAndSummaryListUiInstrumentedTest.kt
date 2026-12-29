package com.example.dalyoko.ui.chat

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V86SourcePeekAndSummaryListUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun buildLinearMessages(cid: String, pairs: Int): List<MessageEntity> {
        val out = ArrayList<MessageEntity>()
        var prev: String? = null
        for (i in 1..pairs) {
            val u = MessageEntity("u$i", cid, prev, MessageRoles.USER, "第${i}轮用户提问原文", createdAt = i * 10L)
            val a = MessageEntity("a$i", cid, u.id, MessageRoles.ASSISTANT, "第${i}轮助手回答原文", createdAt = i * 10L + 1)
            out += u; out += a; prev = a.id
        }
        return out
    }

    @Test
    fun d08_summarySourceListShowsAllEntriesPeekKeepsLeafAndContinueSwitchesLeaf(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cid = "ui-d08-c"
        val container = AppContainer(context, db)
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        val phase = mutableStateOf(true)
        try {
            container.settingsStore.setDemoMode(true)
            val msgs = buildLinearMessages(cid, 4)
            db.conversationDao().insert(ConversationEntity(cid, "D08来源列表", "a4", "offline", 1L, 1L))
            db.messageDao().insertAll(msgs)
            val item = JSONObject()
                .put("label", "来源条目甲")
                .put("text", "对应摘要句XYZ内容")
                .put("sourceMessageIds", JSONArray(listOf("a2", "u1", "deleted-msg-001")))
                .put("sourceBranchLeafId", "a4")
            val meta = ContextCheckpointMetaEntity(
                id = "ckm-d08", conversationId = cid, sourceLeafId = "a4", rootMessageId = "u1",
                summaryItemsJson = JSONArray().put(item).toString(), selectedToolGroupsJson = "[\"planning\"]",
                selectedAttachmentIdsJson = "[]", recentTurns = 3, v4InputTokens = 10, v6InputTokens = 5, createdAt = 99L,
            )
            db.contextCheckpointMetaDao().upsert(meta)
            val model = ChatViewModel(container, cid, fresh = false)
            vm = model

            composeRule.setContent {
                if (phase.value) ContextEditorSheet(vm = model, onClose = {})
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("跳原文(3)", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("跳原文(3)")[0].performScrollTo().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("摘要来源列表（3 条）", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(composeRule.onAllNodesWithText("对应摘要句XYZ内容", substring = false).fetchSemanticsNodes().isNotEmpty())
            assertTrue(composeRule.onAllNodesWithText("已删除（原文已不存在，不可跳转）", substring = false).fetchSemanticsNodes().isNotEmpty())

            composeRule.onAllNodesWithText("查看原文", substring = false)[0].performScrollTo().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("查看原文（只读，不改变续聊位置）", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals("弹窗查看原文后 currentLeafId 不得改变", "a4", withContext(Dispatchers.IO) { db.conversationDao().get(cid)!!.currentLeafId })
            composeRule.onNodeWithText("关闭（不改位置）").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("查看原文（只读，不改变续聊位置）", substring = false).fetchSemanticsNodes().isEmpty()
            }
            assertEquals("a4", withContext(Dispatchers.IO) { db.conversationDao().get(cid)!!.currentLeafId })

            composeRule.onAllNodesWithText("跳原文(3)")[0].performScrollTo().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("从这里继续", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("从这里继续", substring = false)[0].performScrollTo().performClick()
            withTimeout(5_000) {
                while (withContext(Dispatchers.IO) { db.conversationDao().get(cid)?.currentLeafId } != "a2") delay(60)
            }
            assertEquals("a2", withContext(Dispatchers.IO) { db.conversationDao().get(cid)!!.currentLeafId })
        } finally {
            phase.value = false
            runCatching { composeRule.waitForIdle() }
            delay(150)
            vm?.let { model -> runCatching { model.viewModelScope.cancel() } }
            runCatching { container.settingsStore.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
    }

    @Test
    fun d01_editorShowsAttachmentsBeyondEightAndExpandAllWithSourceTrace(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cid = "ui-d01-c"
        val container = AppContainer(context, db)
        val prevDemo = container.settingsStore.demoModeEnabled.first()
        var vm: ChatViewModel? = null
        val phase = mutableStateOf(true)
        try {
            container.settingsStore.setDemoMode(true)
            val msgs = buildLinearMessages(cid, 25)
            db.conversationDao().insert(ConversationEntity(cid, "D01附件列表", "a25", "offline", 1L, 1L))
            db.messageDao().insertAll(msgs)
            val atts = (1..25).map { i ->
                AttachmentEntity(
                    id = "att-ui-$i", conversationId = cid, messageId = "u$i", fileId = "fid-$i",
                    fileName = "附件文件_${i.toString().padStart(2, '0')}.pdf", mimeType = "application/pdf",
                    sizeBytes = 2048L + i, localPath = null, createdAt = 100L + i,
                )
            }
            db.attachmentDao().insertAll(atts)
            val model = ChatViewModel(container, cid, fresh = false)
            vm = model

            composeRule.setContent {
                if (phase.value) ContextEditorSheet(vm = model, onClose = {})
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("展开全部 25 个附件", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("附件文件_09.pdf", substring = false)[0].performScrollTo().assertIsDisplayed()
            assertTrue("第 12 个附件（原 .take(8) 之外）必须直接渲染在列表中", composeRule.onAllNodesWithText("附件文件_12.pdf", substring = false).fetchSemanticsNodes().isNotEmpty())
            assertTrue(composeRule.onAllNodesWithText("来源消息", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(composeRule.onAllNodesWithText("附件文件_25.pdf", substring = false).fetchSemanticsNodes().isEmpty())

            composeRule.onAllNodesWithText("展开全部 25 个附件")[0].performScrollTo().performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("附件文件_25.pdf", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithText("附件文件_25.pdf")[0].performScrollTo().assertIsDisplayed()
        } finally {
            phase.value = false
            runCatching { composeRule.waitForIdle() }
            delay(150)
            vm?.let { model -> runCatching { model.viewModelScope.cancel() } }
            runCatching { container.settingsStore.setDemoMode(prevDemo) }
            delay(150)
            db.close()
        }
    }
}
