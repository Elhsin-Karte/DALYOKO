package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CheckpointScopeTest {
    private fun verify(test: suspend (AppContainer, CoroutineScope) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val c = AppContainer(context, db)
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity("c", "test", "ack", "offline", 1, 1))
            db.messageDao().insertAll(listOf(
                MessageEntity("cp", "c", null, MessageRoles.USER, "summary", createdAt = 1),
                MessageEntity("ack", "c", "cp", MessageRoles.ASSISTANT, "ok", createdAt = 2),
                MessageEntity("newer", "c", null, MessageRoles.USER, "other", createdAt = 3),
            ))
            db.contextCheckpointMetaDao().upsert(ContextCheckpointMetaEntity("newer", "c", null, "newer", "[]", "[\"network\"]", "[]", 1, 2, 3, 30))
            withTimeout(15000) { test(c, scope) }
        } finally { scope.coroutineContext.job.cancelAndJoin(); db.close() }
    }

    private suspend fun request(c: AppContainer, scope: CoroutineScope, groups: String?, limited: Set<String>? = null, workspace: File? = null): ModelRequest {
        if (groups != null) c.database.contextCheckpointMetaDao().upsert(
            ContextCheckpointMetaEntity("cp", "c", null, "cp", "[]", groups, "[]", 1, 2, 3, 1),
        )
        val seen = CompletableDeferred<ModelRequest>()
        val fake = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                seen.complete(request)
                return ModelResponse("done")
            }
        }
        val coordinator = TaskCoordinator(c, scope, { _, _ -> fake }, { "synthetic" })
        val p = planTurn("c", c.repository.getConversation("c"), c.repository.getAllMessages("c"), emptyList(), "new", emptyList(), "offline", "off", true)
            .copy(historyLimit = 1, toolWhitelist = limited, customWorkspaceRoot = workspace?.absolutePath)
        val id = requireNotNull(coordinator.startWithRunId(p))
        assertTrue(coordinator.awaitRun(id, 8000))
        assertEquals(coordinator.tasks.value["c"]?.error, RunStatuses.COMPLETED, coordinator.tasks.value["c"]?.outcome)
        return seen.await()
    }

    @Test fun olderCheckpointRestrictsToolsEvenWithOnlyLatestTurnSent() = verify { c, scope ->
        assertEquals(setOf("todo_write"), request(c, scope, "[\"planning\"]").tools.map { it.name }.toSet())
    }
    @Test fun intersectWithCallerNotUnion() = verify { c, scope ->
        assertTrue(request(c, scope, "[\"planning\"]", setOf("files_read")).tools.isEmpty())
    }
    @Test fun emptyOrMalformedSelectionDoesNotExposeTools() = verify { c, scope ->
        for (raw in listOf("[]", "not-json", "[\"unknown\"]")) {
            assertTrue(raw, request(c, scope, raw).tools.isEmpty())
        }
    }
    @Test fun customWorkspaceProvidesItsOwnInstructions() = verify { c, scope ->
        val dir = File(c.context.cacheDir, newId()).apply { mkdirs() }
        val file = File(dir, "AGENTS.md").apply { writeText("ONLY_THIS_SANDBOX_321") }
        try {
            val request = request(c, scope, null, setOf("files_read"), dir)
            assertTrue(request.messages.first().content.contains("ONLY_THIS_SANDBOX_321"))
        } finally { file.delete(); dir.delete() }
    }
}
