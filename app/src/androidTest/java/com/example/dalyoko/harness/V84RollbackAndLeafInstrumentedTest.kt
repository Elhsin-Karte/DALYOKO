package com.example.dalyoko.harness

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import java.io.File
import java.util.UUID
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V84RollbackAndLeafInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun seedRun(db: AppDatabase, runId: String): String {
        val cid = "c-$runId"
        db.conversationDao().insert(ConversationEntity(cid, "回滚会话-$runId", null, "deepseek-flash", 1L, 1L))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "u-$runId", RunStatuses.COMPLETED, null, "deepseek-flash", 1L, 2L, true))
        return cid
    }

    private suspend fun writeViaJournal(db: AppDatabase, ws: WorkspaceFiles, runId: String, cid: String, path: String, content: String) {
        val json = org.json.JSONObject().put("path", path).put("content", content).toString()
        SnapshottingTool(
            FileWriteTool { ws }, runId, db.fileSnapshotDao(),
            workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = cid, db = db,
        ).execute(json)
    }

    private suspend fun closeQuietly(scope: CoroutineScope, container: AppContainer?, db: AppDatabase) {
        scope.coroutineContext[Job]?.let { j -> j.cancelAndJoin() }
        container?.appScope?.coroutineContext?.get(Job)?.let { j -> j.cancelAndJoin() }
        runCatching { db.close() }
    }

    @Test
    fun t54_1_agentCreatedFileExpandedTo5MiBNeverMistakenForDeletedRolledBack() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "t54-1-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runA = "r54-1a"
            val cidA = seedRun(db, runA)
            writeViaJournal(db, ws, runA, cidA, "data.csv", "a,b,c\n1,2,3\n")
            assertEquals(false, db.fileSnapshotDao().getForPath(runA, "data.csv")!!.existedBefore)
            val bigFile = File(ws.root, "data.csv")
            bigFile.writeBytes(ByteArray(5 * 1024 * 1024) { 'U'.code.toByte() })

            val resA = FileRollbackManager(db) { ws }.rollback(runA)
            assertEquals("用户自行扩充到 5 MiB 的新建文件必须真实保留且不得被删除", 0, resA.deleted)
            assertEquals("读取失败/超限必须报告冲突而非静默成功", 1, resA.conflicts)
            assertTrue("冲突路径应包含 data.csv：${resA.conflictPaths}", resA.conflictPaths.contains("data.csv"))
            assertNull("读取失败的文件不得写入 rolledBackAt", db.fileSnapshotDao().getForPath(runA, "data.csv")?.rolledBackAt)
            assertTrue("操作记录不得被改成 ROLLED_BACK", db.fileOperationDao().getByRun(runA).none { it.commitState == FileCommitState.ROLLED_BACK })
            assertEquals(5L * 1024 * 1024, bigFile.length())

            val runB = "r54-1b"
            val cidB = seedRun(db, runB)
            ws.writeText("existing.log", "ORIGINAL")
            writeViaJournal(db, ws, runB, cidB, "existing.log", "AGENT_VERSION")
            File(ws.root, "existing.log").writeBytes(ByteArray(5 * 1024 * 1024 + 7) { 'V'.code.toByte() })
            val resB = FileRollbackManager(db) { ws }.rollback(runB)
            assertEquals(0, resB.restored)
            assertTrue(resB.conflicts >= 1 || resB.failed >= 1)
            assertNull(db.fileSnapshotDao().getForPath(runB, "existing.log")?.rolledBackAt)
            assertEquals(5L * 1024 * 1024 + 7, File(ws.root, "existing.log").length())
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun t54_2_directoryPendingReviewNeverSilentlyRolledBackWhileTrueDeletionHeals() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "t54-2-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runDir = "r54-dir"
            val cidDir = seedRun(db, runDir)
            writeViaJournal(db, ws, runDir, cidDir, "turned-dir.txt", "AGENT_TEXT")
            val targetDir = File(ws.root, "turned-dir.txt")
            assertTrue(targetDir.delete())
            assertTrue(targetDir.mkdirs())
            File(targetDir, "user-inside.txt").writeText("USER_FILE_INSIDE_DIR")
            val resDir = FileRollbackManager(db) { ws }.rollback(runDir)
            assertNull("变成目录的路径绝不能标记已回滚", db.fileSnapshotDao().getForPath(runDir, "turned-dir.txt")?.rolledBackAt)
            assertTrue(resDir.conflicts + resDir.failed >= 1)
            assertTrue("目录与用户内部文件必须原样保留", File(targetDir, "user-inside.txt").isFile)
            assertTrue(db.fileOperationDao().getByRun(runDir).none { it.commitState == FileCommitState.ROLLED_BACK })

            val runPend = "r54-pend"
            val cidPend = seedRun(db, runPend)
            writeViaJournal(db, ws, runPend, cidPend, "unresolved.csv", "NEW_DATA")
            assertTrue(File(ws.root, "unresolved.csv").delete())
            db.openHelper.writableDatabase.execSQL(
                "UPDATE file_operations SET commitState = 'PENDING_REVIEW' WHERE runId = ?",
                arrayOf(runPend),
            )
            val resPend = FileRollbackManager(db) { ws }.rollback(runPend)
            assertNull("PENDING_REVIEW 操作即使文件当前不存在也绝不能静默标记已回滚", db.fileSnapshotDao().getForPath(runPend, "unresolved.csv")?.rolledBackAt)
            assertEquals(
                "未核对操作的 PENDING_REVIEW 状态必须保留待核对",
                FileCommitState.PENDING_REVIEW,
                db.fileOperationDao().getByRun(runPend).single().commitState,
            )
            assertTrue(resPend.conflicts + resPend.failed >= 1)

            val runDel = "r54-del"
            val cidDel = seedRun(db, runDel)
            writeViaJournal(db, ws, runDel, cidDel, "deleted-later.txt", "TRANSIENT")
            assertTrue(File(ws.root, "deleted-later.txt").delete())
            val resDel = FileRollbackManager(db) { ws }.rollback(runDel)
            assertEquals("已核对提交且文件确实不存在的幂等收敛应允许成功确认（冲突为 0）", 0, resDel.conflicts)
            assertEquals(0, resDel.failed)
            assertNotNull(db.fileSnapshotDao().getForPath(runDel, "deleted-later.txt")?.rolledBackAt)
            assertFalse(File(ws.root, "deleted-later.txt").exists())
        } finally {
            runCatching { db.close() }
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun t57_1_backgroundRunUserSwitchesFromBToCMidExecutionStaysAtC() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-t57-switch"
        val wsDir = File(context.cacheDir, "t57-ws-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            val root = MessageEntity("m-t57-root", cid, null, MessageRoles.USER, "共同起点", createdAt = 1L, status = "COMPLETED")
            val branchA = MessageEntity("m-t57-a", cid, root.id, MessageRoles.USER, "分支A任务", createdAt = 2L, status = "COMPLETED")
            val branchB = MessageEntity("m-t57-b", cid, root.id, MessageRoles.ASSISTANT, "分支B浏览", createdAt = 3L, status = "COMPLETED")
            val branchC = MessageEntity("m-t57-c", cid, root.id, MessageRoles.ASSISTANT, "分支C目标", createdAt = 4L, status = "COMPLETED")
            db.conversationDao().insert(ConversationEntity(cid, "并发浏览叶会话", branchB.id, "deepseek-flash", 1L, 4L))
            db.messageDao().insertAll(listOf(root, branchA, branchB, branchC))

            val modelStarted = CompletableDeferred<Unit>()
            val userSwitched = CompletableDeferred<Unit>()
            val calls = AtomicIntegerField()
            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    val n = calls.next()
                    if (n == 1) {
                        modelStarted.complete(Unit)
                        withTimeout(8_000) { userSwitched.await() }
                    }
                    return ModelResponse("后台补缺输出第 $n 段")
                }
            }
            val tc = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fake },
                loadKey = { "sk-synthetic-offline-fake" },
                loadKeyForProfile = { "sk-synthetic-offline-fake" },
                tools = { emptyList() },
            )
            val promptMsg = MessageEntity(
                "m-t57-prompt", cid, branchA.id, MessageRoles.USER, "后台补缺提问",
                model = "deepseek-flash", createdAt = System.currentTimeMillis(), status = "COMPLETED",
            )
            val rows = db.messageDao().getByConversation(cid)
            val plan = TurnPlan(
                conversationId = cid, expectedLeaf = branchA.id, isNew = false,
                preferredModel = "deepseek-flash", thinking = "off", taskMode = false,
                path = reconstructPath(rows, branchA.id) + listOf(promptMsg),
                files = emptyList(), insertUser = true,
                permissionMode = AgentPermissionMode.AUTO_EDIT,
                providerProfileId = DEEPSEEK_PROFILE_ID,
                expectedDemoMode = false,
                customWorkspaceRoot = wsDir.absolutePath,
                preserveBrowserLeaf = true,
            )
            val runId = tc.startWithRunId(plan)
            assertNotNull("后台补缺任务应启动", runId)
            withTimeout(5_000) { modelStarted.await() }
            assertEquals("启动后模型阻塞期间浏览叶应仍为 B", branchB.id, db.conversationDao().get(cid)!!.currentLeafId)

            db.conversationDao().updateLeaf(cid, branchC.id, System.currentTimeMillis())
            userSwitched.complete(Unit)

            assertTrue("后台任务应在超时前完成", tc.awaitRun(runId!!, 15_000))
            withTimeout(5_000) { while (tc.busy(cid)) delay(30) }
            assertEquals("用户中途主动切到分支 C 后，后台任务结束绝不得把浏览叶拉回 B", branchC.id, db.conversationDao().get(cid)!!.currentLeafId)
            assertTrue(db.messageDao().getByConversation(cid).any { it.runId == runId && it.role == MessageRoles.ASSISTANT })
        } finally {
            closeQuietly(scope, container, db)
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun t57_2_backgroundPreserveLeafNeverMovesCurrentLeafDuringStreaming() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-t57-stream"
        val wsDir = File(context.cacheDir, "t57-ws2-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            val root = MessageEntity("m-s-root", cid, null, MessageRoles.USER, "起点", createdAt = 1L, status = "COMPLETED")
            val leafB = MessageEntity("m-s-b", cid, root.id, MessageRoles.ASSISTANT, "浏览B", createdAt = 2L, status = "COMPLETED")
            val leafA = MessageEntity("m-s-a", cid, root.id, MessageRoles.USER, "原任务A", createdAt = 3L, status = "COMPLETED")
            db.conversationDao().insert(ConversationEntity(cid, "流式浏览叶保持", leafB.id, "deepseek-flash", 1L, 3L))
            db.messageDao().insertAll(listOf(root, leafB, leafA))

            val observedLeaves = java.util.Collections.synchronizedList(mutableListOf<String?>())
            val streamStarted = CompletableDeferred<Unit>()
            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    onDelta(ModelStreamDelta(content = "流式第一段"))
                    streamStarted.complete(Unit)
                    repeat(4) {
                        delay(120)
                        observedLeaves += db.conversationDao().get(cid)?.currentLeafId
                    }
                    onDelta(ModelStreamDelta(content = "流式第二段"))
                    return ModelResponse("流式最终回答")
                }
            }
            val tc = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fake },
                loadKey = { "sk-synthetic-offline-fake" },
                loadKeyForProfile = { "sk-synthetic-offline-fake" },
                tools = { emptyList() },
            )
            val promptMsg = MessageEntity("m-s-p", cid, leafA.id, MessageRoles.USER, "补缺流式提示", createdAt = 4L, status = "COMPLETED")
            val plan = TurnPlan(
                conversationId = cid, expectedLeaf = leafA.id, isNew = false,
                preferredModel = "deepseek-flash", thinking = "off", taskMode = false,
                path = reconstructPath(db.messageDao().getByConversation(cid), leafA.id) + promptMsg,
                files = emptyList(), insertUser = true,
                permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = DEEPSEEK_PROFILE_ID,
                expectedDemoMode = false, customWorkspaceRoot = wsDir.absolutePath, preserveBrowserLeaf = true,
            )
            val runId = tc.startWithRunId(plan)
            assertNotNull(runId)
            withTimeout(5_000) { streamStarted.await() }
            repeat(6) {
                observedLeaves += db.conversationDao().get(cid)?.currentLeafId
                delay(60)
            }
            assertTrue(tc.awaitRun(runId!!, 15_000))
            withTimeout(5_000) { while (tc.busy(cid)) delay(30) }
            assertTrue("执行全程浏览叶都应保持为 B，实际采样=$observedLeaves", observedLeaves.all { it == leafB.id })
            assertEquals(leafB.id, db.conversationDao().get(cid)!!.currentLeafId)
        } finally {
            closeQuietly(scope, container, db)
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun t57_3_guardForegroundNormalRunStillAdvancesLeafNormally() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cid = "c-t57-fg"
        try {
            container.recovered.await()
            container.settingsStore.setDemoMode(false)
            withTimeout(5_000) { while (container.isDemoModeActive()) delay(20) }
            val root = MessageEntity("m-fg-root", cid, null, MessageRoles.USER, "前台问题", createdAt = 1L, status = "COMPLETED")
            db.conversationDao().insert(ConversationEntity(cid, "前台会话", root.id, "deepseek-flash", 1L, 1L))
            db.messageDao().insert(root)
            val fake = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse =
                    ModelResponse("前台正常回复")
            }
            val tc = TaskCoordinator(
                container = container, scope = scope,
                provider = { _, _ -> fake },
                loadKey = { "sk-synthetic-offline-fake" },
                loadKeyForProfile = { "sk-synthetic-offline-fake" },
                tools = { emptyList() },
            )
            val plan = planTurn(cid, db.conversationDao().get(cid), db.messageDao().getByConversation(cid), emptyList(), "继续", emptyList(), "deepseek-flash", "off", false, permissionMode = AgentPermissionMode.AUTO_EDIT)
                .copy(expectedDemoMode = false)
            val runId = tc.startWithRunId(plan)
            assertNotNull(runId)
            assertTrue(tc.awaitRun(runId!!, 15_000))
            withTimeout(5_000) { while (tc.busy(cid)) delay(30) }
            val newLeaf = db.conversationDao().get(cid)!!.currentLeafId
            assertNotEquals(root.id, newLeaf)
            assertEquals(MessageRoles.ASSISTANT, db.messageDao().get(newLeaf!!)?.role)
        } finally {
            closeQuietly(scope, container, db)
        }
    }

    private class AtomicIntegerField {
        private val c = java.util.concurrent.atomic.AtomicInteger(0)
        fun next(): Int = c.incrementAndGet()
    }
}
