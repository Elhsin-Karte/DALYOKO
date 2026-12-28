package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V83CompactEndToEndInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun editableCompactRetainsRecentAssistantAnswersAndRejectsOverLimitExplicitWithoutSummaryGeneration() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        container.recovered.await()
        container.settingsStore.setDemoMode(true)
        val cid = "e2e-ctx-c"
        var vm: ChatViewModel? = null
        try {
            db.conversationDao().insert(ConversationEntity(cid, "OC 长对话合成测试", null, "deepseek-flash", 1L, 1L))
            var parent: String? = null
            val msgs = ArrayList<MessageEntity>()
            for (i in 0 until 22) {
                val u = MessageEntity("eu$i", cid, parent, MessageRoles.USER, "第 $i 轮 OC 提问：角色决定 $i", createdAt = 10L + i * 10)
                msgs += u; parent = u.id
                val a = MessageEntity("ea$i", cid, parent, MessageRoles.ASSISTANT, "ASSISTANT_OC_PLOT_REPLY_$i 角色答应了完整剧情条件与后续伏笔 $i", createdAt = 11L + i * 10)
                msgs += a; parent = a.id
            }
            db.messageDao().insertAll(msgs)
            db.conversationDao().updateLeaf(cid, "ea21", 100L)

            val viewModel = ChatViewModel(container, cid, fresh = false)
            vm = viewModel

            // 1. Toggle UI guard on original 22-turn branch: 16 explicit allowed, 17th refused without silent truncation.
            repeat(16) { viewModel.toggleEditorSegment("manual-key-$it") }
            viewModel.toggleEditorSegment("manual-key-overflow")
            assertEquals(16, viewModel.contextEditorDraft.value.explicitSegmentKeys.size)
            assertTrue(viewModel.localError.value.orEmpty().contains("16"))

            // 2. Backend guard bypass on original branch: set 17 REAL segment keys directly -> refused before any summary generation/checkpoint write.
            val allRowsBefore = db.messageDao().getByConversation(cid)
            val segsBefore = buildSegments(reconstructPath(allRowsBefore, "ea21"))
            assertTrue(segsBefore.size >= 17)
            val realKeys17 = segsBefore.take(17).map { it.segmentKey }.toSet()
            viewModel.contextEditorDraft.value = viewModel.contextEditorDraft.value.copy(explicitSegmentKeys = realKeys17)
            var overDoneMsg = ""
            viewModel.runEditableCompact { overDoneMsg = it }
            withTimeout(10_000) { while (overDoneMsg.isEmpty()) delay(60) }
            assertTrue("超限显式勾选应在执行入口直接拒绝：$overDoneMsg", overDoneMsg.contains("16") || overDoneMsg.contains("上限"))
            assertEquals("被拒绝的压缩不得写入任何检查点", null, db.contextCheckpointMetaDao().getLatestForConversation(cid))

            // 3. Normal editable compact: <recent-context> retains full recent turns (assistant replies), older turns summarized.
            viewModel.contextEditorDraft.value = viewModel.contextEditorDraft.value.copy(explicitSegmentKeys = emptySet())
            viewModel.localError.value = null
            viewModel.runEditableCompact()
            withTimeout(20_000) { while (viewModel.compacting.value) delay(60) }
            val meta = db.contextCheckpointMetaDao().getLatestForConversation(cid)
            assertNotNull("正常压缩应生成检查点，错误=${viewModel.localError.value}", meta)
            withTimeout(5_000) { viewModel.lastCheckpointSummaryItems.first { it.isNotEmpty() } }
            val rootRow = db.messageDao().get(meta!!.rootMessageId)!!
            val recentBlock = rootRow.content.substringAfter("<recent-context>").substringBefore("</recent-context>")
            assertTrue("最近 3 轮（第 19/20/21 轮）助手剧情原文必须进入检查点 <recent-context>（Bug 41）", recentBlock.contains("ASSISTANT_OC_PLOT_REPLY_19"))
            assertTrue(recentBlock.contains("ASSISTANT_OC_PLOT_REPLY_20"))
            assertTrue(recentBlock.contains("ASSISTANT_OC_PLOT_REPLY_21"))
            assertFalse("早期第 1 轮不应作为最近轮原文混入 <recent-context>（应由摘要覆盖）", recentBlock.contains("ASSISTANT_OC_PLOT_REPLY_1 "))
            assertTrue("检查点中应明确包含 recent-context 块", rootRow.content.contains("<recent-context>"))
        } finally {
            vm?.viewModelScope?.coroutineContext?.get(kotlinx.coroutines.Job)?.let { j -> j.cancel(); j.join() }
            container.appScope.coroutineContext.get(kotlinx.coroutines.Job)?.cancel()
            container.settingsStore.setDemoMode(false)
            db.close()
        }
    }
}
