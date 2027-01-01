package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.ui.chat.ChatViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class C8EmptyToolSelectionRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seedBranch(db: AppDatabase, cid: String, toolGroupsJson: String) {
        db.conversationDao().insert(ConversationEntity(cid, "C8工具组契约", "c8a5", "offline", 1L, 1L))
        val rows = ArrayList<MessageEntity>()
        var prev: String? = null
        for (i in 1..5) {
            val u = MessageEntity("c8u$i", cid, prev, MessageRoles.USER, "第 $i 轮提问 约束与背景 $i", createdAt = i * 2L)
            val a = MessageEntity("c8a$i", cid, u.id, MessageRoles.ASSISTANT, "第 $i 轮回答正文内容 $i", createdAt = i * 2L + 1)
            rows += u
            rows += a
            prev = a.id
        }
        db.messageDao().insertAll(rows)
        db.contextCheckpointMetaDao().upsert(
            ContextCheckpointMetaEntity(
                id = "c8meta_prior", conversationId = cid, sourceLeafId = "c8a4", rootMessageId = "c8u1",
                summaryItemsJson = "[]", selectedToolGroupsJson = toolGroupsJson,
                selectedAttachmentIdsJson = "[]", recentTurns = 3,
                v4InputTokens = 100, v6InputTokens = 50, createdAt = 10L,
            ),
        )
    }

    @Test
    fun c8EmptyCheckpointSelectionLoadsZeroToolsAndRoundTripsUnchanged(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        var vm: ChatViewModel? = null
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            seedBranch(db, "c8_empty_tools_cid", "[]")
            val model = ChatViewModel(c, "c8_empty_tools_cid", fresh = false)
            vm = model
            model.loadContextEditorDefaults()
            val groups = model.contextEditorDraft.value.selectedToolGroups
            assertTrue("checkpoint selectedToolGroupsJson=[] means zero tools at execution; editor must load 0 checked groups, got $groups", groups.isEmpty())

            model.runEditableCompact()
            withTimeout(30_000) {
                while (model.compacting.value || db.contextCheckpointMetaDao().getLatestForConversation("c8_empty_tools_cid")!!.id == "c8meta_prior") delay(80)
            }
            assertTrue("editable compact must succeed in offline demo mode, localError=${model.localError.value}", model.localError.value == null)
            val newMeta = db.contextCheckpointMetaDao().getLatestForConversation("c8_empty_tools_cid")
            assertNotNull("new checkpoint meta must be persisted", newMeta)
            assertTrue("prior meta must be superseded by a new checkpoint row", newMeta!!.id != "c8meta_prior")
            val arr = JSONArray(newMeta.selectedToolGroupsJson)
            assertEquals("re-compacting without touching editor checkboxes must preserve 0 selected tool groups", 0, arr.length())
        } finally {
            vm?.viewModelScope?.cancel()
            c.settingsStore.setDemoMode(prevDemo)
            db.close()
        }
    }

    @Test
    fun c8UnrestrictedSentinelLoadsAllGroupsUnchanged(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        var vm: ChatViewModel? = null
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            seedBranch(db, "c8_sentinel_tools_cid", ContextToolGroups.UNRESTRICTED_SENTINEL_JSON)
            val model = ChatViewModel(c, "c8_sentinel_tools_cid", fresh = false)
            vm = model
            model.loadContextEditorDefaults()
            assertEquals(ContextToolGroups.ALL.map { it.key }.toSet(), model.contextEditorDraft.value.selectedToolGroups)
        } finally {
            vm?.viewModelScope?.cancel()
            c.settingsStore.setDemoMode(prevDemo)
            db.close()
        }
    }

    @Test
    fun c8RestrictedNonEmptyGroupsLoadExactSetUnchanged(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val c = AppContainer(context, db)
        var vm: ChatViewModel? = null
        c.recovered.await()
        val prevDemo = c.settingsStore.demoModeEnabled.first()
        try {
            c.settingsStore.setDemoMode(true)
            withTimeout(5_000) { while (!c.isDemoModeActive()) delay(25) }
            seedBranch(db, "c8_restricted_tools_cid", "[\"network\"]")
            val model = ChatViewModel(c, "c8_restricted_tools_cid", fresh = false)
            vm = model
            model.loadContextEditorDefaults()
            assertEquals(setOf("network"), model.contextEditorDraft.value.selectedToolGroups)
        } finally {
            vm?.viewModelScope?.cancel()
            c.settingsStore.setDemoMode(prevDemo)
            db.close()
        }
    }
}
