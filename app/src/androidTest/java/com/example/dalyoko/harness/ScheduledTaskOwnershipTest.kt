package com.example.dalyoko.harness

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduledTaskOwnershipTest {
    private fun verify(test: suspend (AppDatabase, CoroutineScope) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            db.conversationDao().insert(ConversationEntity("chat", "test", null, "mock", 0, 0))
            withTimeout(10000) { test(db, scope) }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    @Test fun stoppingQueuedItemCannotStopAnotherTurnInSameChat() = verify { db, scope ->
        val started = CompletableDeferred<Unit>()
        val stops = mutableListOf<String>()
        val scheduler = PersistentTaskScheduler(db, scope, executor = {
            started.complete(Unit)
            awaitCancellation()
        }, stopper = { stops += it })
        val running = scheduler.enqueue("chat", "first", "first")
        val waiting = scheduler.enqueue("chat", "second", "second")
        assertTrue(scheduler.confirmAndRun(running.id))
        started.await()
        scheduler.stopTask(waiting.id)
        assertEquals(ScheduleStates.INTERRUPTED, scheduler.get(waiting.id)?.state)
        assertTrue(scheduler.isActive(running.id))
        assertTrue("pending item cancelled another run: $stops", stops.isEmpty())
        scheduler.stopTask(running.id)
        scheduler.stopTask(running.id)
        assertEquals(listOf("chat"), stops)
    }

    @Test fun staleStopCannotReopenCompletedTask() = verify { db, scope ->
        val scheduler = PersistentTaskScheduler(db, scope, executor = { error("must not replay") })
        val t = scheduler.enqueue("chat", "done", "done", initialState = ScheduleStates.COMPLETED)
        scheduler.stopTask(t.id)
        assertEquals(ScheduleStates.COMPLETED, scheduler.get(t.id)?.state)
        assertFalse(scheduler.confirmAndRun(t.id))
    }

    @Test fun recoveryNeedsFinalAssistantOutputFromTheSameRun() = verify { db, scope ->
        val scheduler = PersistentTaskScheduler(db, scope, executor = { error("never auto-retry") })
        val t = scheduler.enqueue("chat", "draft", "draft", initialState = ScheduleStates.RUNNING)
        db.scheduledTaskDao().upsert(t.copy(lastRunId = "run", lastResultNodeId = "old-answer"))
        db.agentRunDao().insert(AgentRunEntity("run", "chat", "user", RunStatuses.COMPLETED, null, "mock", 0, 2))
        val old = MessageEntity("old-answer", "chat", "user", MessageRoles.ASSISTANT, "unrelated", runId = "earlier", createdAt = 1)
        db.messageDao().insert(old)
        db.messageDao().insert(old.copy(id = "intermediate", runId = "run", toolCallsJson = encodeToolCalls(listOf(ToolCall("t", "files_read", "{}")))))
        val recovered = scheduler.recoverOnStartup().single()
        assertEquals(ScheduleStates.RESULT_REVIEW, recovered.state)
        assertNull(recovered.lastResultNodeId)
        assertEquals("run", recovered.lastRunId)
    }
}
