package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.backup.FullMigrationEngine
import com.example.dalyoko.data.local.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87WaveGExistingApiRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(allowMain: Boolean = true): AppDatabase {
        val b = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        return if (allowMain) b.allowMainThreadQueries().build() else b.build()
    }

    private fun countRows(db: AppDatabase, table: String): Long =
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM \"$table\"").use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        }

    @Test
    fun n39CancellationBeforeDbCommitRestoresOldDefaultWorkspaceAndCleansNew(): Unit = runBlocking {
        val root = File(context.cacheDir, "n39-red-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val simFilesDir = File(root, "deviceB/files").apply { mkdirs() }
        val defaultWs = File(simFilesDir, "workspace").apply { mkdirs() }
        File(defaultWs, "old.txt").writeText("OLD_WORKSPACE_DATA")
        val wsSrc = File(root, "devA-ws").apply { mkdirs() }
        File(wsSrc, "new.txt").writeText("NEW_WORKSPACE_DATA")

        val srcDb = newDb()
        var dstDb: AppDatabase? = null
        try {
            srcDb.conversationDao().insert(ConversationEntity("c-n39", "迁移会话", "m1", "deepseek-chat", 1L, 1L))
            srcDb.messageDao().insert(MessageEntity("m1", "c-n39", null, MessageRoles.USER, "hi", createdAt = 1L))
            val settings = SettingsStore(context)
            val zip = File(root, "full.zip")
            assertTrue(FullMigrationEngine.exportFullMigration(zip, srcDb, wsSrc, settings, context).ok)

            val dst = newDb()
            dstDb = dst
            FullMigrationEngine.beforeDbCommitHookForTest = {
                throw CancellationException("injected cancel before db commit (N39)")
            }
            val err = try {
                runCatching {
                    FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(zip, dst, simFilesDir, settings, applyPreferences = false)
                }.exceptionOrNull()
            } finally {
                FullMigrationEngine.beforeDbCommitHookForTest = null
            }
            assertTrue("取消异常必须向上传播不吞掉，实际 err=$err", err is CancellationException)

            val oldF = File(simFilesDir, "workspace/old.txt")
            assertTrue(
                "N39：默认工作区已改名备份后恢复被取消，原 old.txt 必须恢复回默认工作区路径（当前 filesDir 子项=${simFilesDir.listFiles()?.map { it.name }}）",
                oldF.isFile && oldF.readText() == "OLD_WORKSPACE_DATA",
            )
            assertFalse("未提交的新工作区文件 new.txt 不应留在默认工作区", File(simFilesDir, "workspace/new.txt").exists())
            val bkDirs = simFilesDir.listFiles().orEmpty().filter { it.name.startsWith("workspace-pre-migration-backup-") }
            assertTrue("旧工作区备份临时目录不应残留：$bkDirs", bkDirs.isEmpty())
            assertEquals("取消恢复目标库不得残留会话行", 0L, countRows(dst, "conversations"))
            Unit
        } finally {
            FullMigrationEngine.beforeDbCommitHookForTest = null
            runCatching { dstDb?.close() }
            srcDb.close()
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun n52SteerTakenFromInboxDuringModelCancelStillPersistedOnStop(): Unit = runBlocking {
        val db = newDb(allowMain = false)
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-n52-steer"
        val calls = AtomicInteger(0)
        val model1Entered = CompletableDeferred<Unit>()
        val cancelCleanupEntered = CompletableDeferred<Unit>()
        val cancellationBarrier = CompletableDeferred<Unit>()
        val steerInModelRequest = AtomicBoolean(false)

        val fakeProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                val n = calls.incrementAndGet()
                if (request.messages.any { it.content.contains("N52忽略第一个文件") }) steerInModelRequest.set(true)
                if (n == 1) {
                    model1Entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cancelCleanupEntered.complete(Unit)
                            cancellationBarrier.await()
                        }
                    }
                }
                return ModelResponse("第二轮不应自动发出")
            }
        }
        val coord = TaskCoordinator(
            container = c, scope = scope, provider = { _, _ -> fakeProvider },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { emptyList() },
        )
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N52插话窗口会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "先读取资料", createdAt = 1L, status = "COMPLETED"))
            val conv = db.conversationDao().get(cid)!!
            val plan = planTurn(
                cid, conv, listOf(db.messageDao().get("m0")!!), emptyList(), "执行长模型请求", emptyList(),
                "deepseek-chat", "auto", false, permissionMode = AgentPermissionMode.CHAT, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val runId = coord.startWithRunId(plan)
            assertNotNull(runId)
            withTimeout(6_000) { model1Entered.await() }

            // Steer arrives while model call 1 is in-flight -> inbox.receive() removes it from items and select() picks it
            assertTrue(coord.steer(cid, "插话：N52忽略第一个文件请用第二个"))
            withTimeout(6_000) { cancelCleanupEntered.await() }

            // Now steer is OUT of inbox items and inside local chosen list during modelDeferred.cancelAndJoin() window.
            // Cancel entire Agent run right in this window, then release model cancellation barrier.
            coord.stopIfCurrent(cid, runId!!)
            delay(150)
            cancellationBarrier.complete(Unit)
            withTimeoutOrNull(6_000) { while (coord.busy(cid)) delay(30) }
            delay(700)

            val inMessages = withContext(Dispatchers.IO) {
                db.messageDao().getByConversation(cid).any { it.role == MessageRoles.USER && it.content.contains("N52忽略第一个文件") }
            }
            val pausedRowIds = withContext(Dispatchers.IO) {
                db.query("SELECT id FROM send_snapshots WHERE conversationId = ? AND status = ? AND draftText LIKE ?", arrayOf(cid, SendSnapshotStatuses.PAUSED, "%N52忽略第一个文件%")).use { cur ->
                    val out = ArrayList<String>()
                    while (cur.moveToNext()) out.add(cur.getString(0))
                    out
                }
            }
            val inQueueWithRow = pausedRowIds.any { qid -> db.queuedSendDao().getBySnapshot(qid) != null }
            assertTrue(
                "插话被取出但尚未持久化时停止，必须能在消息表或 PAUSED 队列记录中找回（实际 inMessages=$inMessages, pausedIds=$pausedRowIds, inQueueWithRow=$inQueueWithRow）",
                inMessages || inQueueWithRow,
            )
            assertFalse("停止后的插话绝不能被自动发成新模型请求（未确认不扣费）", steerInModelRequest.get())
            Unit
        } finally {
            cancellationBarrier.complete(Unit)
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.coroutineContext[Job]?.cancel() }
            db.close()
        }
        Unit
    }

    @Test
    fun n53UndeliveredSteerFirstInsertMustBePausedAtomically(): Unit = runBlocking {
        val db = newDb(allowMain = false)
        val c = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-n53-paused"
        val toolEntered = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val slowTool = object : Tool {
            override val spec = ToolSpec("slow_n53_tool", "阻塞工具", "{}", ToolRisk.READ_ONLY)
            override suspend fun execute(argumentsJson: String): String {
                toolEntered.complete(Unit)
                releaseTool.await()
                return "done"
            }
        }
        val fakeProvider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                if (calls.incrementAndGet() == 1) return ModelResponse("", listOf(ToolCall("tc-n53", "slow_n53_tool", "{}")))
                return ModelResponse("不应到达第二轮")
            }
        }
        val coord = TaskCoordinator(
            container = c, scope = scope, provider = { _, _ -> fakeProvider },
            loadKey = { "sk-fake" }, loadKeyForProfile = { "sk-fake" }, tools = { listOf(slowTool) },
        )
        try {
            c.recovered.await()
            db.conversationDao().insert(ConversationEntity(cid, "N53插话首写PAUSED会话", "m0", "deepseek-chat", 1L, 1L))
            db.messageDao().insert(MessageEntity("m0", cid, null, MessageRoles.USER, "先读资料", createdAt = 1L, status = "COMPLETED"))
            val conv = db.conversationDao().get(cid)!!
            val plan = planTurn(
                cid, conv, listOf(db.messageDao().get("m0")!!), emptyList(), "执行长工具", emptyList(),
                "deepseek-chat", "auto", true, permissionMode = AgentPermissionMode.PLAN, providerProfileId = DEEPSEEK_PROFILE_ID,
            )
            val runId = coord.startWithRunId(plan)!!
            withTimeout(6_000) { toolEntered.await() }
            assertTrue(coord.steer(cid, "插话：N53未送达插话请保留为暂停"))

            // Database invariant: undelivered steer snapshot may ONLY ever be INSERTed with status='PAUSED' (never QUEUED then UPDATE).
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER require_paused_steer_insert BEFORE INSERT ON send_snapshots " +
                    "WHEN NEW.draftText LIKE '%N53未送达插话%' AND NEW.status != 'PAUSED' " +
                    "BEGIN SELECT RAISE(ABORT, 'undelivered steer must be inserted as PAUSED'); END",
            )
            try {
                coord.stopIfCurrent(cid, runId)
                releaseTool.complete(Unit)
                withTimeoutOrNull(6_000) { while (coord.busy(cid)) delay(30) }
                delay(700)
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS require_paused_steer_insert")
            }

            val foundIds = withContext(Dispatchers.IO) {
                db.query("SELECT id FROM send_snapshots WHERE conversationId = ? AND status = ? AND draftText LIKE ?", arrayOf(cid, SendSnapshotStatuses.PAUSED, "%N53未送达插话%")).use { cur ->
                    val out = ArrayList<String>()
                    while (cur.moveToNext()) out.add(cur.getString(0))
                    out
                }
            }
            assertTrue("首写即 PAUSED 数据库约束下必须原子落 1 条 PAUSED 插话快照（旧代码先插 QUEUED 被触发器拒绝又被 runCatching 静默吞掉导致插话整行丢失）", foundIds.size == 1)
            val qRow = db.queuedSendDao().getBySnapshot(foundIds.first())
            assertNotNull("PAUSED 快照与队列行应在同一事务中一并存在", qRow)
            assertEquals("未确认插话绝不能自动发模型", 1, calls.get())
            Unit
        } finally {
            runCatching { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS require_paused_steer_insert") }
            releaseTool.complete(Unit)
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { c.appScope.coroutineContext[Job]?.cancel() }
            db.close()
        }
        Unit
    }
}
