package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.export.ConversationExporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.compareBranches
import com.example.dalyoko.data.local.listLeafSummaries
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DemoExperienceInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun demoProviderAndShowcaseToolRunEndToEndThroughCoordinator() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val container = AppContainer(context, db)
            container.recovered.await()
            val coordinator = TaskCoordinator(
                container = container,
                scope = scope,
                provider = { _, _ -> DemoChatModelProvider(chunkDelayMillis = 0L) },
                loadKey = { "offline-demo" },
                tools = { listOf(DemoShowcaseTool) },
            )
            val id = newId()
            val plan = planTurn(id, null, emptyList(), emptyList(), "演示多氮构型与工具", emptyList(), "mock", "auto", true)
            withTimeout(20_000) {
                assertTrue(coordinator.start(plan))
                val finalState = coordinator.tasks.first { it[id]?.running == false }.getValue(id)
                while (coordinator.busy(id)) yield()
                assertEquals("COMPLETED", finalState.outcome)
            }
            val rows = db.messageDao().getByConversation(id)
            assertTrue(rows.any { it.role == MessageRoles.ASSISTANT && !it.toolCallsJson.isNullOrBlank() })
            assertTrue(rows.any { it.role == MessageRoles.TOOL && it.content.contains("演示工作区扫描") })
            val finalAnswer = rows.lastOrNull { it.role == MessageRoles.ASSISTANT && it.toolCallsJson.isNullOrBlank() }
            assertTrue(finalAnswer != null)
            assertTrue(finalAnswer!!.content.contains("$$") || finalAnswer.content.contains("| :---"))
            assertTrue(!finalAnswer.reasoningContent.isNullOrBlank())
            assertTrue(rows.none { it.status == "STREAMING" })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun demoArchiveSeedsMultiBranchTreesAndClearsCleanly() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val settings = com.example.dalyoko.data.SettingsStore(context)
            val seeder = com.example.dalyoko.data.DemoArchiveSeeder(db, settings)
            seeder.clear()
            val ids = seeder.seed()
            assertEquals(3, ids.size)
            assertEquals(3, db.conversationDao().getAll().size)
            val all = ids.flatMap { db.messageDao().getByConversation(it) }
            val rich = all.filter { it.conversationId == ids.first() }
            val leaves = listLeafSummaries(rich, db.conversationDao().get(ids.first())?.currentLeafId)
            assertTrue("expected multiple leaves, got ${leaves.size}", leaves.size >= 3)
            val cmp = compareBranches(rich, leaves[0].leafId, leaves[1].leafId)
            assertTrue(cmp.diffLines.isNotEmpty())
            val exported = ConversationExporter.exportAllBranches(db.conversationDao().get(ids.first()), rich)
            assertTrue(exported.contains("<summary>思考过程</summary>"))
            assertTrue(db.agentRunDao().observeAll().first().size >= 3)

            val removed = seeder.clear()
            assertEquals(3, removed)
            assertEquals(0, db.conversationDao().getAll().size)
            assertEquals(0, db.agentRunDao().observeAll().first().size)
            assertTrue(ids.flatMap { db.messageDao().getByConversation(it) }.isEmpty())
        } finally {
            db.close()
        }
    }
}
