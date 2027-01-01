package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.encodeToolCalls
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private class R9MetaSimulatedCrashError : Error("simulated process death between tool message and meta")

@RunWith(AndroidJUnit4::class)
class R7WaveRMetaAtomicRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private class Guard(
        private val s: SettingsStore,
        private val demo: Boolean,
        private val perm: AgentPermissionMode,
        private val provider: String,
        private val model: String,
    ) {
        suspend fun restore() {
            runCatching { s.setDemoMode(demo) }
            runCatching { s.setPermissionMode(perm) }
            runCatching { s.selectActiveProvider(provider, model) }
        }
    }

    private suspend fun guard(c: AppContainer): Guard = Guard(
        c.settingsStore, c.settingsStore.demoModeEnabled.first(), c.settingsStore.permissionMode.first(),
        c.settingsStore.activeProviderId.first(), c.settingsStore.defaultModel.first(),
    )

    private suspend fun cleanup(c: AppContainer, scope: CoroutineScope, g: Guard, db: AppDatabase) {
        afterToolMessageBeforeMetaHookForTest = null
        runCatching { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { withTimeoutOrNull(5_000) { c.appScope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { g.restore() }
        runCatching { db.close() }
    }

    @Test
    fun t73a_toolMessageAndMetaRollBackTogetherOnSimulatedDeath(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val uncaught = AtomicReference<Throwable?>(null)
        val handler = CoroutineExceptionHandler { _, t -> uncaught.set(t) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
        val cid = "c-r9r-t73a"
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val fakeListTool = object : Tool {
                override val spec = ToolSpec("files_list", "fake list", "{\"type\":\"object\"}", ToolRisk.READ_ONLY)
                override suspend fun execute(argumentsJson: String): String = "ERROR: 正常业务说明文本"
            }
            var turn = 0
            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    turn++
                    return if (turn == 1) ModelResponse("", listOf(ToolCall("tc-n97-a", "files_list", "{}")))
                    else ModelResponse("已完成")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { listOf(fakeListTool) },
            )
            afterToolMessageBeforeMetaHookForTest = {
                afterToolMessageBeforeMetaHookForTest = null
                throw R9MetaSimulatedCrashError()
            }
            val plan = planTurn(cid, null, emptyList(), emptyList(), "执行工具测试", emptyList(), "deepseek-flash", "off", true, permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = "deepseek")
            coord.start(plan)
            withTimeoutOrNull(8_000) { while (coord.busy(cid)) delay(30) }
            delay(600)

            val toolRows = db.messageDao().getByConversation(cid).count { it.role == MessageRoles.TOOL }
            val metaRows = db.query("SELECT COUNT(*) FROM run_steps WHERE kind = 'TOOL_RESULT_META'", emptyArray<Any?>()).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
            assertTrue("工具消息与 TOOL_RESULT_META 必须同事务原子写入，进程死亡中断不得留下无元数据的半条工具消息（toolRows=$toolRows, metaRows=$metaRows, uncaught=${uncaught.get()}）", toolRows == 0 && metaRows == 0)
        } finally {
            afterToolMessageBeforeMetaHookForTest = null
            cleanup(c, scope, g, db)
        }
    }

    @Test
    fun t73b_toolMetaReadMustValidateVersionRunIdAndToolCallId(): Unit = runBlocking {
        val db = newDb()
        val c = AppContainer(context, db)
        val g = guard(c)
        c.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cid = "c-r9r-t73b"
        val runId = "run-t73b"
        val captured = java.util.concurrent.CopyOnWriteArrayList<Map<String, Boolean?>>()
        try {
            c.settingsStore.setDemoMode(true)
            c.settingsStore.setPermissionMode(AgentPermissionMode.AUTO_EDIT)
            withTimeoutOrNull(5_000) { while (!c.isDemoModeActive()) delay(20) }
            val now = 10_000L
            val mU1 = MessageEntity("m_u1", cid, null, MessageRoles.USER, "开始", createdAt = 1_000L)
            val calls = listOf(ToolCall("tcValid", "t1", "{}"), ToolCall("tcSpoof", "t2", "{}"), ToolCall("tcVer", "t3", "{}"))
            val mA1 = MessageEntity("m_a1", cid, mU1.id, MessageRoles.ASSISTANT, "", toolCallsJson = encodeToolCalls(calls), runId = runId, createdAt = 3_000L)
            val mValid = MessageEntity("m_tv", cid, mA1.id, MessageRoles.TOOL, "正常正文V", toolCallId = "tcValid", runId = runId, createdAt = 4_000L)
            val mSpoof = MessageEntity("m_ts", cid, mValid.id, MessageRoles.TOOL, "正常正文S", toolCallId = "tcSpoof", runId = runId, createdAt = 5_000L)
            val mVer = MessageEntity("m_tver", cid, mSpoof.id, MessageRoles.TOOL, "正常正文VER", toolCallId = "tcVer", runId = runId, createdAt = 6_000L)
            db.conversationDao().insert(ConversationEntity(cid, "工具元数据核对", mVer.id, "deepseek-flash", 1L, now))
            db.agentRunDao().insert(AgentRunEntity(runId, cid, mU1.id, RunStatuses.COMPLETED, modelId = "deepseek-flash", startedAt = 2_000L, finishedAt = 9_000L))
            db.messageDao().insertAll(listOf(mU1, mA1, mValid, mSpoof, mVer))

            db.agentRunDao().addStep(RunStepEntity(UUID.randomUUID().toString(), runId, "TOOL_RESULT_META", "meta", "{\"v\":1,\"messageId\":\"${mValid.id}\",\"runId\":\"$runId\",\"toolCallId\":\"tcValid\",\"isError\":true}", 11_000L))
            db.agentRunDao().addStep(RunStepEntity(UUID.randomUUID().toString(), runId, "TOOL_RESULT_META", "meta", "{\"v\":1,\"messageId\":\"${mSpoof.id}\",\"runId\":\"wrong-run-id\",\"toolCallId\":\"wrong-tc-id\",\"isError\":true}", 11_100L))
            db.agentRunDao().addStep(RunStepEntity(UUID.randomUUID().toString(), runId, "TOOL_RESULT_META", "meta", "{\"v\":99,\"messageId\":\"${mVer.id}\",\"runId\":\"$runId\",\"toolCallId\":\"tcVer\",\"isError\":true}", 11_200L))

            val model = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    captured.add(request.messages.filter { it.role == AgentRole.TOOL }.associate { it.toolCallId.orEmpty() to it.toolIsError })
                    return ModelResponse(content = "done")
                }
            }
            val coord = TaskCoordinator(
                container = c, scope = scope, provider = { _, _ -> model },
                loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
            )
            val plan = planTurn(cid, db.conversationDao().get(cid), db.messageDao().getByConversation(cid), emptyList(), "继续处理", emptyList(), "deepseek-flash", "off", true, permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = "deepseek")
            coord.start(plan)
            withTimeoutOrNull(10_000) { while (captured.isEmpty() || coord.busy(cid)) delay(30) }
            delay(300)
            val flags = captured.firstOrNull().orEmpty()
            assertTrue("合法匹配的元数据应被采用为 isError=true（flags=$flags）", flags["tcValid"] == true)
            assertTrue("runId/toolCallId 不匹配的元数据不得生效（应回退正文判断 false，实际=${flags["tcSpoof"]}）", flags["tcSpoof"] == false)
            assertTrue("v 版本号非 1 的元数据不得生效（应回退 false，实际=${flags["tcVer"]}）", flags["tcVer"] == false)
        } finally {
            cleanup(c, scope, g, db)
        }
    }
}
