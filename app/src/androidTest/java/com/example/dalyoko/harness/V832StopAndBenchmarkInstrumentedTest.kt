package com.example.dalyoko.harness

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.backup.DalyokoBackupEngine
import com.example.dalyoko.data.backup.RestoreMode
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V832StopAndBenchmarkInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun cancelledRunWritesUserReadableStopSummaryStepWithPartialTextAndBillingNote() = runBlocking {
        val db = AppDatabase.build(context, "stop-sum-${UUID.randomUUID()}.db")
        val dbFileName = java.io.File(db.openHelper.writableDatabase.path).name
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-stop-summary"
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }

            val deltaStarted = CompletableDeferred<Unit>()
            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    onDelta(ModelStreamDelta(content = "这是已生成但未完成的一段本地流式文本"))
                    deltaStarted.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    return ModelResponse("never reached")
                }
            }
            val tc = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fake },
                loadKey = { "sk-synthetic-offline-fake" },
                loadKeyForProfile = { "sk-synthetic-offline-fake" },
                tools = { emptyList() },
            )
            val conv = ConversationEntity(cid, "停止摘要会话", "u-s", "deepseek-flash", 1L, 1L)
            db.conversationDao().insert(conv)
            db.messageDao().insert(MessageEntity("u-s", cid, null, MessageRoles.USER, "请写长文", createdAt = 1L, status = "COMPLETED"))
            val plan = planTurn(cid, conv, listOf(db.messageDao().get("u-s")!!), emptyList(), "请继续写第二段", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.AUTO_EDIT)
                .copy(expectedDemoMode = false)
            val runId = tc.startWithRunId(plan)!!
            withTimeout(8_000) { deltaStarted.await() }
            withTimeout(8_000) { while (!tc.tasks.value[cid]?.streamingContent.orEmpty().contains("已生成") && db.messageDao().getByConversation(cid).none { it.status == "STREAMING" }) delay(30) }
            tc.stop(cid)
            assertTrue(tc.awaitRun(runId, 15_000))
            withTimeout(8_000) { while (tc.busy(cid)) delay(30) }

            assertEquals(RunStatuses.CANCELLED, db.agentRunDao().get(runId)?.status)
            val steps = db.agentRunDao().getSteps(runId)
            val stopStep = steps.firstOrNull { it.kind == "STOP_SUMMARY" }
            assertNotNull("CANCELLED 运行必须写入 kind=STOP_SUMMARY 的用户可读停止说明步骤，实际 kinds=${steps.map { it.kind }}", stopStep)
            assertTrue(stopStep!!.detail.contains("任务已停止"))
            assertTrue("停止说明应包含已生成字数与计费/未发送提示：${stopStep.detail}", stopStep.detail.contains("已生成") && (stopStep.detail.contains("计费") || stopStep.detail.contains("发送")))
        } finally {
            scope.coroutineContext[Job]?.let { it.cancelAndJoin() }
            container.appScope.coroutineContext[Job]?.let { it.cancelAndJoin() }
            runCatching { db.close() }
            context.deleteDatabase(dbFileName.ifBlank { "stop-sum" })
        }
    }

    @Test
    fun benchmarkBackupRestoreStateRoundTripsThroughRealDalyokoEngine() = runBlocking {
        val cid = "lc-bench-device"
        val dataset = buildLongContextBenchmarkDataset(conversationId = cid, targetChars = 90_000, seed = 77L)
        val dbName1 = "bench-src-${UUID.randomUUID()}.db"
        val dbName2 = "bench-dst-${UUID.randomUUID()}.db"
        val srcDb = AppDatabase.build(context, dbName1)
        val dstDb = AppDatabase.build(context, dbName2)
        val outDir = File(context.cacheDir, "bench-bak-${UUID.randomUUID()}").apply { mkdirs() }
        val backupCalls = AtomicInteger(0)
        try {
            srcDb.conversationDao().insert(ConversationEntity(cid, "基准演练会话", dataset.mainBranchMessages.last().id, "deepseek-flash", 1L, 2L))
            dataset.mainBranchMessages.chunked(100).forEach { srcDb.messageDao().insertAll(it) }

            val backupRoundTrip: suspend (List<MessageEntity>) -> List<MessageEntity> = { original ->
                backupCalls.incrementAndGet()
                val engine = DalyokoBackupEngine(srcDb, context)
                val f = File(outDir, "bench.dalyoko")
                val exp = engine.exportBackup(f)
                assertTrue("基准语料导出应成功：${exp.error}", exp.ok)
                val res = engine.restoreBackupIntoTarget(f, dstDb, RestoreMode.MERGE_ORIGINAL_IDS)
                assertTrue("基准语料恢复应成功：${res.reason}", res.ok)
                val leafId = original.last().id
                reconstructPath(dstDb.messageDao().getByConversation(cid), leafId)
            }

            val restoredContext = prepareBenchmarkContext(dataset, BenchmarkRunState.BACKUP_RESTORE, { s, _ -> s.take(3_000) }, backupRoundTrip)
            assertEquals("BACKUP_RESTORE 状态必须实际执行 1 次跨库备份恢复往返", 1, backupCalls.get())
            assertEquals(dataset.mainBranchMessages.size, restoredContext.size)
            assertEquals(dataset.mainBranchMessages.map { it.content }, restoredContext.map { it.content })

            val sampleQuestions = dataset.questions.take(24)
            val report = runBenchmarkEvaluation(
                questions = sampleQuestions,
                contextForQuestion = { restoredContext },
                answerer = { q, _ -> if (q.category == BenchmarkCategory.ABSENT_FACT) "不知道" else q.acceptedAnswers.joinToString(" ") },
                modelLabel = "device-oracle-after-backup",
                stateLabel = BenchmarkRunState.BACKUP_RESTORE.label,
                tagToMessageId = dataset.tagToMessageId,
                pinnedFacts = dataset.pinnedFacts,
            )
            assertEquals(24, report.totalQuestions)
            assertEquals(1.0, report.overallAccuracy, 1e-9)
        } finally {
            runCatching { srcDb.close() }
            runCatching { dstDb.close() }
            context.deleteDatabase(dbName1)
            context.deleteDatabase(dbName2)
            outDir.deleteRecursively()
        }
    }
}
