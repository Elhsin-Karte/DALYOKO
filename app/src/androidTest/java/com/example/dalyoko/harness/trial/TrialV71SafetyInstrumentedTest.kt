package com.example.dalyoko.harness.trial

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.local.TrialBaselineEntity
import com.example.dalyoko.harness.computeEditPreview
import com.example.dalyoko.ui.files.resolveDurableRunOutput
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.FileEditTool
import com.example.dalyoko.harness.FileListTool
import com.example.dalyoko.harness.FileReadTool
import com.example.dalyoko.harness.FileWriteTool
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.ModelRequest
import com.example.dalyoko.harness.ModelResponse
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.ToolCall
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.harness.WorkspaceFiles
import com.example.dalyoko.harness.planTurn
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrialV71SafetyInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun insertSourceConversation(db: AppDatabase, convId: String, msgId: String) {
        db.conversationDao().insert(ConversationEntity(convId, "试做基准来源", "m1", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同基准消息", createdAt = 1L))
    }

    private fun newTestManager(
        db: AppDatabase,
        scope: CoroutineScope,
        ws: WorkspaceFiles,
        workRoot: File,
        resRoot: File,
        executor: suspend (com.example.dalyoko.data.local.TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult,
    ) = TrialManager(
        db = db,
        scope = scope,
        baseWorkspaceProvider = { ws },
        runBranchExecutor = executor,
        trialWorkRootProvider = { workRoot },
        trialResultRootProvider = { resRoot },
    )

    @Test
    fun p01_file201BeyondCopyLimitIsNeverDeletedAndAdoptCannotDeleteIt(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-p01-201-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val convId = "v71-201-conv"
        val rel201 = "lvl1/d4/f_20.txt"
        val allRels = ArrayList<String>()
        val preHashes = LinkedHashMap<String, String>()
        try {
            insertSourceConversation(db, convId, "m201")
            // 225 files across 5 subdirectories (45 per dir < 200 ws.list cap): all genuinely enumerable.
            // Sorted relative paths order: d0(0..44), d1(45..89), d2(90..134), d3(135..179), d4(180..224) => index 200 is d4/f_20.txt (the 201st).
            for (d in 0 until 5) {
                for (k in 0 until 45) {
                    val idx = d * 45 + k
                    val rel = "lvl1/d$d/f_${k.toString().padStart(2, '0')}.txt"
                    allRels += rel
                    ws.restoreBytes(rel, "原始内容-第${idx + 1}个文件-编号$idx".toByteArray(Charsets.UTF_8))
                    preHashes[rel] = sha256Of(ws.readBytesIfExists(rel)!!)
                }
            }
            assertTrue(allRels.sorted().indexOf(rel201) == 200)
        val manager = newTestManager(
                db, scope, ws,
                File(context.cacheDir, "v71-work-${UUID.randomUUID()}"),
                File(context.cacheDir, "v71-res-${UUID.randomUUID()}"),
            ) { branch, _, trialWs ->
                if (branch.side == "A") {
                    trialWs.restoreBytes("lvl1/d0/f_00.txt", "A方案修改第1个文件".toByteArray(Charsets.UTF_8))
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "run-a-201", summary = "A已改第1个文件")
                } else {
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "run-b-201", summary = "B未改文件")
                }
            }
            val (group, branches) = manager.createTrialGroup(convId, "m201", "201文件测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            val target201 = rel201
            val bRow201 = db.trialBaselineFileDao().getForPath(group.id, target201)
            assertNotNull("第201个文件必须在可枚举基准清单中", bRow201)
            assertFalse("第201个文件不得进入复制范围", bRow201!!.included)
            assertEquals("前200个文件应进入冻结复制基准", 200, db.trialBaselineDao().get(group.id)!!.fileCount)
            val chg201 = db.trialFileChangeDao().getForPath(bA.id, target201)
            assertTrue("第201个未复制文件绝不能被判成 DELETED，实际为 ${chg201?.changeType}", chg201?.changeType != TrialChangeTypes.DELETED)
            assertNull("未参与比较的第201个文件不应产生增量记录", chg201)

            // Direct adopt() on any legacy/forced DELETED row must never delete real file
            val forcedDeleteRow = com.example.dalyoko.data.local.TrialFileChangeEntity(
                id = "forced-del-201", branchId = bA.id, relativePath = target201,
                changeType = TrialChangeTypes.DELETED, baseHash = preHashes[target201], segmentsJson = "[]", updatedAt = 1L,
            )
            db.trialFileChangeDao().upsert(forcedDeleteRow)
            val adoptWs = manager.adopt(bA.id, null, target201, segmentIndices = null, confirmConflict = true)
            assertFalse("旧 DELETED 记录直接调 adopt() 也不能删除真实文件：${adoptResMsg(adoptWs)}", adoptWs.success)

            for ((rel, hash) in preHashes) {
                val nowBytes = ws.readBytesIfExists(rel)
                assertNotNull("原件不得被删除：$rel", nowBytes)
                assertEquals("原件字节不得变化：$rel", hash, sha256Of(nowBytes!!))
            }
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    private fun adoptResMsg(o: AdoptOutcome) = o.message

    private fun sha256Of(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun p01_unreadableAndMissingSandboxFileNeverMarkedDeleted() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-p01-unread-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val convId = "v71-unread-conv"
        val unreadable = File(ws.root, "unreadable.txt")
        try {
            insertSourceConversation(db, convId, "mu1")
            ws.restoreBytes("unreadable.txt", "不可读原件内容".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("vanished-in-sandbox.txt", "沙盒里异常消失但原件要在".toByteArray(Charsets.UTF_8))
            val preUn = sha256Of(ws.readBytesIfExists("unreadable.txt")!!)
            val preVan = sha256Of(ws.readBytesIfExists("vanished-in-sandbox.txt")!!)
            assertTrue("chmod 000 前置", unreadable.setReadable(false, false))

            val manager = newTestManager(
                db, scope, ws,
                File(context.cacheDir, "v71-wu-${UUID.randomUUID()}"),
                File(context.cacheDir, "v71-ru-${UUID.randomUUID()}"),
            ) { branch, _, trialWs ->
                // Simulate abnormal disappearance inside sandbox (must NOT be converted to DELETED)
                trialWs.deleteFile("vanished-in-sandbox.txt")
                BranchExecResult(TrialStatuses.COMPLETED, runId = "r-${branch.side}", summary = "done-${branch.side}")
            }
            val (group, branches) = manager.createTrialGroup(convId, "mu1", "不可读与沙盒缺失", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            for (rel in listOf("unreadable.txt", "vanished-in-sandbox.txt")) {
                val c = db.trialFileChangeDao().getForPath(bA.id, rel)
                assertTrue("缺少/不可读文件不得判 DELETED：$rel 实际=${c?.changeType}", c?.changeType != TrialChangeTypes.DELETED)
            }
            db.trialFileChangeDao().upsert(
                com.example.dalyoko.data.local.TrialFileChangeEntity(
                    id = "legacy-del-van", branchId = bA.id, relativePath = "vanished-in-sandbox.txt",
                    changeType = TrialChangeTypes.DELETED, baseHash = preVan, segmentsJson = "[]", updatedAt = 1L,
                ),
            )
            val res = manager.adopt(bA.id, null, "vanished-in-sandbox.txt", segmentIndices = null, confirmConflict = true)
            assertFalse("adopt 不得删除真实文件", res.success)
            assertTrue("恢复读取权限以核对原件未变", unreadable.setReadable(true, true))
            assertEquals(preUn, sha256Of(ws.readBytesIfExists("unreadable.txt")!!))
            assertEquals(preVan, sha256Of(ws.readBytesIfExists("vanished-in-sandbox.txt")!!))
        } finally {
            unreadable.setReadable(true, true)
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun p01_cumulativeLimitSkippedAndDeltaPersistFailureIsVisibleNotCompleted(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-p01-cum-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val convId = "v71-cum-conv"
        val workRoot = File(context.cacheDir, "v71-cw-${UUID.randomUUID()}")
        val resRoot = File(context.cacheDir, "v71-cr-${UUID.randomUUID()}")
        try {
            insertSourceConversation(db, convId, "mc1")
            // 9 files of (4 MiB - 128) bytes => total ~36 MiB > 32 MiB cap, each under 4 MiB
            val chunk = ByteArray(4 * 1024 * 1024 - 128) { (it % 251).toByte() }
            for (i in 0 until 9) {
                ws.restoreBytes("bulk/b$i.bin", chunk)
            }
            val manager = newTestManager(db, scope, ws, workRoot, resRoot) { branch, _, trialWs ->
                trialWs.restoreBytes("changed.txt", "分支新增文本".toByteArray(Charsets.UTF_8))
                BranchExecResult(TrialStatuses.COMPLETED, runId = "rc-${branch.side}", summary = "完成")
            }
            val (group, branches) = manager.createTrialGroup(convId, "mc1", "累计超限测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)
            val chgB8 = db.trialFileChangeDao().getForPath(bA.id, "bulk/b8.bin")
            assertTrue("累计超限未复制文件 b8.bin 不得判 DELETED，实际=${chgB8?.changeType}", chgB8?.changeType != TrialChangeTypes.DELETED)
            assertEquals(9, ws.list("bulk").entries.size)

            // Simulate real SQLite failure on trial_file_changes insert via trigger
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_tc BEFORE INSERT ON trial_file_changes BEGIN SELECT RAISE(ABORT, 'simulated_delta_persist_failure'); END",
            )
            try {
                val bB = branches.first { it.side == "B" }
                val afterFail = manager.executeBranch(group.id, bB.id)
                assertTrue("增量落库失败时状态不得显示 COMPLETED，实际=${afterFail.status}", afterFail.status != TrialStatuses.COMPLETED)
                assertFalse("增量落库失败原因必须可见", afterFail.error.isNullOrBlank())
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_tc")
            }
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }

    private class WriteThenFinishProvider(
        private val relPath: String,
        private val content: String,
    ) : ModelProvider {
        val calls = AtomicInteger(0)
        override suspend fun complete(request: ModelRequest, onDelta: suspend (com.example.dalyoko.harness.ModelStreamDelta) -> Unit): ModelResponse {
            return if (calls.incrementAndGet() == 1) {
                ModelResponse(
                    "",
                    toolCalls = listOf(ToolCall("tw_${content.hashCode()}", "files_write", "{\"path\":${kotlinx.serialization.json.JsonPrimitive(relPath)},\"content\":${kotlinx.serialization.json.JsonPrimitive(content)}}")),
                )
            } else {
                ModelResponse("已写入")
            }
        }
    }

    private fun jsonStr(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()

    @Test
    fun p02_invalidOrSymlinkSandboxNeverFallsBackToDefaultWorkspace(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val appContainer = AppContainer(context, db)
        appContainer.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val defaultWs = WorkspaceFiles.appWorkspace()
        val guardRel = "v71_guard_same_${UUID.randomUUID().toString().take(6)}.txt"
        val guardFile = File(defaultWs.root, guardRel)
        guardFile.parentFile?.mkdirs()
        guardFile.writeText("ORIGINAL_DEFAULT_CONTENT", Charsets.UTF_8)
        val invalidAsFile = File(context.cacheDir, "v71_not_a_dir_${UUID.randomUUID()}")
        invalidAsFile.writeText("i am a regular file, not a directory", Charsets.UTF_8)
        val realTarget = File(context.cacheDir, "v71_real_target_${UUID.randomUUID()}").apply { mkdirs() }
        val symlinkPath = File(context.cacheDir, "v71_symlink_${UUID.randomUUID()}")
        try {
            val provider = WriteThenFinishProvider(guardRel, "SHOULD_ONLY_BE_IN_SANDBOX")
            val tools = listOf(FileWriteTool(), FileReadTool(), FileListTool(), FileEditTool())
            val coordinator = TaskCoordinator(appContainer, scope, { _, _ -> provider }, { "fake" }, { tools })

            suspend fun runCustom(rootPath: String, tag: String): String {
                val cid = "v71-p02-${tag}-${UUID.randomUUID().toString().take(6)}"
                val p = planTurn(cid, null, emptyList(), emptyList(), "写同名文件", emptyList(), "mock", "off", true, permissionMode = AgentPermissionMode.AUTO_EDIT)
                    .copy(customWorkspaceRoot = rootPath)
                assertTrue(coordinator.start(p))
                withTimeout(15_000) { while (coordinator.busy(cid)) delay(50) }
                return db.agentRunDao().observeAll().first().firstOrNull { it.conversationId == cid }?.status ?: "UNKNOWN"
            }

            val st1 = runCustom(invalidAsFile.absolutePath, "invalid")
            assertEquals("默认工作区同名原件绝不能被回退写入", "ORIGINAL_DEFAULT_CONTENT", guardFile.readText(Charsets.UTF_8))
            assertEquals("沙盒不可用必须 FAILED 停止，实际=$st1", "FAILED", st1)

            Files.createSymbolicLink(symlinkPath.toPath(), realTarget.toPath())
            val st2 = runCustom(symlinkPath.absolutePath, "symlink")
            assertEquals("符号链接沙盒不得回退写默认区", "ORIGINAL_DEFAULT_CONTENT", guardFile.readText(Charsets.UTF_8))
            assertEquals("符号链接沙盒必须拒绝停止", "FAILED", st2)
        } finally {
            guardFile.writeText("ORIGINAL_DEFAULT_CONTENT", Charsets.UTF_8)
            invalidAsFile.delete()
            symlinkPath.delete()
            realTarget.deleteRecursively()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun p02_outputIndexUsesSandboxBytesNotDefaultWorkspaceSameNameFile(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val appContainer = AppContainer(context, db)
        appContainer.recovered.await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val defaultWs = WorkspaceFiles.appWorkspace()
        val rel = "v71_idx_same_${UUID.randomUUID().toString().take(6)}.txt"
        val defaultFile = File(defaultWs.root, rel)
        defaultFile.parentFile?.mkdirs()
        defaultFile.writeText("D", Charsets.UTF_8)
        val sandboxDir = File(context.cacheDir, "v71_idx_sandbox_${UUID.randomUUID()}").apply { mkdirs() }
        val sandboxContent = "SANDBOX_CONTENT_LONG_1234567890"
        try {
            val provider = WriteThenFinishProvider(rel, sandboxContent)
            // Force binding via customWorkspaceRoot in plan
            val coordinator2 = TaskCoordinator(
                appContainer, scope, { _, _ -> provider }, { "fake" },
                { listOf(FileWriteTool(), FileReadTool(), FileListTool(), FileEditTool()) },
            )
            val cid = "v71-p02-idx-${UUID.randomUUID().toString().take(6)}"
            val plan = planTurn(cid, null, emptyList(), emptyList(), "索引测试", emptyList(), "mock", "off", true, permissionMode = AgentPermissionMode.AUTO_EDIT)
                .copy(customWorkspaceRoot = sandboxDir.absolutePath)
            assertTrue(coordinator2.start(plan))
            withTimeout(15_000) { while (coordinator2.busy(cid)) delay(50) }
            val runRow = db.agentRunDao().observeAll().first().first { it.conversationId == cid }
            assertEquals("COMPLETED", runRow.status)
            assertEquals("沙盒内文件内容应为沙盒版本", sandboxContent, File(sandboxDir, rel).readText(Charsets.UTF_8))
            assertEquals("默认工作区同名文件不得被改", "D", defaultFile.readText(Charsets.UTF_8))

            val outs = db.outputFileDao().observeByRun(runRow.id).first().filter { it.relativePath == rel }
            assertTrue("应记录产物索引", outs.isNotEmpty())
            assertEquals("产物索引大小必须来自沙盒文件而非默认区同名文件", sandboxContent.toByteArray().size.toLong(), outs.last().sizeBytes)
            coordinator2.stop(cid)
        } finally {
            defaultFile.delete()
            sandboxDir.deleteRecursively()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun p1_rerunTwiceDoesNotBreakCommitAndFailedRunDoesNotReuseOldAnswer() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val appContainer = AppContainer(context, db)
        appContainer.recovered.await()
        appContainer.settingsStore.setDemoMode(false)
        withTimeout(5_000) { while (appContainer.isDemoModeActive()) delay(30) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v71-p1-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        ws.restoreBytes("doc.md", "基准正文\n第二行".toByteArray(Charsets.UTF_8))
        val convId = "v71-p1-conv"
        val replyText = AtomicReference("第1轮回答内容")
        val failNext = AtomicReference(false)
        val modelCalls = AtomicInteger(0)
        val provider = object : ModelProvider {
            override suspend fun complete(request: ModelRequest, onDelta: suspend (com.example.dalyoko.harness.ModelStreamDelta) -> Unit): ModelResponse {
                modelCalls.incrementAndGet()
                if (failNext.get()) throw IllegalStateException("模拟本轮模型服务失败无输出")
                return ModelResponse(replyText.get())
            }
        }
        val coordinator = TaskCoordinator(appContainer, scope, { _, _ -> provider }, { "fake" }, { emptyList() })
        val realExecutor: suspend (com.example.dalyoko.data.local.TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult = { _, plan, _ ->
            if (!coordinator.start(plan)) {
                BranchExecResult(TrialStatuses.FAILED, error = "start 被拒绝")
            } else {
                val cid = plan.conversationId
                val thisRunId = coordinator.tasks.value[cid]?.runId
                withTimeout(15_000) { while (coordinator.busy(cid)) delay(40) }
                val runRow = thisRunId?.let { rid -> db.agentRunDao().observeAll().first().firstOrNull { it.id == rid } }
                val outcome = when (runRow?.status) {
                    "COMPLETED" -> TrialStatuses.COMPLETED
                    "CANCELLED" -> TrialStatuses.STOPPED
                    else -> TrialStatuses.FAILED
                }
                val msg = runRow?.let { r ->
                    db.messageDao().getByConversation(cid).lastOrNull { it.runId == r.id && it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" }
                }
                BranchExecResult(outcome, runId = runRow?.id, summary = msg?.content.orEmpty(), error = runRow?.error)
            }
        }
        try {
            val manager = newTestManager(
                db, scope, ws, File(context.cacheDir, "v71-p1-wk"), File(context.cacheDir, "v71-p1-rs"), realExecutor,
            )
            insertSourceConversation(db, convId, "mp1")
            val (group, branches) = manager.createTrialGroup(convId, "mp1", "重跑测试", 5_000_000L, "A指令", "B指令")
            val bA = branches.first { it.side == "A" }
            val r1 = manager.executeBranch(group.id, bA.id)
            assertEquals("第1次运行必须 COMPLETED", TrialStatuses.COMPLETED, r1.status)
            assertEquals("第1轮回答内容", r1.resultSummary)

            replyText.set("第2轮全新回答")
            val r2 = manager.executeBranch(group.id, bA.id)
            assertEquals("连续重跑 A 第2次必须 COMPLETED（修复 isNew 固定 true 的提交冲突）：${r2.error}", TrialStatuses.COMPLETED, r2.status)
            assertEquals("第2轮全新回答", r2.resultSummary)

            // Failed rerun must not reuse previous answer
            failNext.set(true)
            val r3 = manager.executeBranch(group.id, bA.id)
            assertEquals(TrialStatuses.FAILED, r3.status)
            assertTrue("失败时不得拿上一轮回答冒充本轮结果，实际='${r3.resultSummary}'", r3.resultSummary.isBlank() || r3.resultSummary != "第2轮全新回答")
            assertFalse("失败时 resultMessageId 不得指向上一轮消息", r3.resultMessageId != null && r3.resultMessageId == r2.resultMessageId)

            // Also test legacy fallback with direct injected executor returning empty summary on failure while DB has old assistant row
            val convA = bA.trialConversationId
            // Cross-group adopt must be rejected
            val otherGroup = manager.createTrialGroup(convId, "mp1", "第二组", 5_000_000L, "C1", "C2")
            val cB = otherGroup.second.first { it.side == "B" }
            db.trialFileChangeDao().upsert(
                com.example.dalyoko.data.local.TrialFileChangeEntity(
                    id = "xg1", branchId = bA.id, relativePath = "doc.md", changeType = TrialChangeTypes.MODIFIED,
                    baseHash = null, segmentsJson = "[]", updatedAt = 1L,
                ),
            )
            db.trialFileChangeDao().upsert(
                com.example.dalyoko.data.local.TrialFileChangeEntity(
                    id = "xg2", branchId = cB.id, relativePath = "doc.md", changeType = TrialChangeTypes.MODIFIED,
                    baseHash = null, segmentsJson = "[]", updatedAt = 1L,
                ),
            )
            val crossAdopt = manager.adopt(bA.id, cB.id, "doc.md", segmentIndices = null)
            assertFalse("跨组采用必须被拒绝：${crossAdopt.message}", crossAdopt.success)
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun p1_staleAssistantRowNotInjectedIntoFailedBranchResult() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v71-p1-stale-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        val convId = "v71-p1-stale-conv"
        try {
            insertSourceConversation(db, convId, "ms1")
            val count = AtomicInteger(0)
            val manager = newTestManager(
                db, scope, ws, File(context.cacheDir, "v71-stale-wk"), File(context.cacheDir, "v71-stale-rs"),
            ) { branch, _, trialWs ->
                if (count.incrementAndGet() == 1) {
                    val tConv = branch.trialConversationId
                    db.conversationDao().insert(ConversationEntity(tConv, "试做A", "m1", "deepseek-flash", 1L, 1L))
                    db.messageDao().insert(MessageEntity("old-a-1", tConv, null, MessageRoles.ASSISTANT, "上一轮的旧回答绝不能复用", runId = "old-run-1", model = "m", createdAt = 2L, status = "COMPLETED"))
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "old-run-1", summary = "第1轮摘要")
                } else {
                    // Failure with null/unknown runId: old code's findLastAssistantResult falls back to any assistant row
                    BranchExecResult(TrialStatuses.FAILED, runId = null, summary = "", error = "本轮执行失败无新输出")
                }
            }
            val (group, branches) = manager.createTrialGroup(convId, "ms1", "旧回答冒充测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)
            val r2 = manager.executeBranch(group.id, bA.id)
            assertEquals(TrialStatuses.FAILED, r2.status)
            assertFalse("失败时不得用上一轮 assistant 消息冒充本轮摘要：${r2.resultSummary}", r2.resultSummary.contains("上一轮的旧回答绝不能复用"))
            assertNull("失败且无本轮新消息时不得保留旧 resultMessageId", r2.resultMessageId)
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun p1_cancelLeavesNoRunningStateOrSandboxResidue() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v71-cancel-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        val workRoot = File(context.cacheDir, "v71-cancel-work-${UUID.randomUUID()}").apply { mkdirs() }
        val convId = "v71-cancel-conv"
        try {
            insertSourceConversation(db, convId, "mcancel")
            val manager = newTestManager(
                db, scope, ws, workRoot, File(context.cacheDir, "v71-cancel-res"),
            ) { _, _, _ ->
                delay(60_000)
                BranchExecResult(TrialStatuses.COMPLETED)
            }
            val (group, branches) = manager.createTrialGroup(convId, "mcancel", "取消测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val job = scope.launch { manager.executeBranch(group.id, bA.id) }
            withTimeout(5_000) { while (db.trialBranchDao().get(bA.id)?.status != TrialStatuses.RUNNING) delay(30) }
            delay(200)
            job.cancelAndJoin()
            // Give any NonCancellable cleanup a moment to finish transaction commit
            withTimeout(5_000) {
                while (db.trialBranchDao().get(bA.id)?.status == TrialStatuses.RUNNING) delay(50)
            }
            assertTrue("取消后分支状态不得永久 RUNNING", db.trialBranchDao().get(bA.id)?.status != TrialStatuses.RUNNING)
            val leftovers = workRoot.listFiles()?.filter { it.isDirectory && it.listFiles()?.isNotEmpty() == true } ?: emptyList()
            assertEquals("取消后不得残留未解释沙盒文件目录：${leftovers.map { it.name }}", 0, leftovers.size)
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
            workRoot.deleteRecursively()
        }
    }

    @Test
    fun p1_budgetStoppedAndSkippedNeverGreenPass() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wsDir = File(context.cacheDir, "v71-bud-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(wsDir)
        val convId = "v71-bud-conv"
        try {
            insertSourceConversation(db, convId, "mb1")
            val manager = newTestManager(
                db, scope, ws, File(context.cacheDir, "v71-bud-wk"), File(context.cacheDir, "v71-bud-rs"),
            ) { branch, _, trialWs ->
                if (branch.side == "A") {
                    trialWs.restoreBytes("a.txt", "A方案结果".toByteArray())
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "ra", summary = "A成功")
                } else {
                    throw BudgetExceededException("BUDGET_EXHAUSTED", "共享预算耗尽", "trial:test", 0L, 0L)
                }
            }
            val (group, branches) = manager.createTrialGroup(convId, "mb1", "预算停止验证测试", 5_000_000L, "A", "B")
            for (b in branches) manager.executeBranch(group.id, b.id)
            val report = manager.buildCompareReport(group.id)
            val bItems = report.verification.filter { it.branchSide == "B" }
            assertTrue("B 分支验证项必须存在", bItems.isNotEmpty())
            assertFalse("BUDGET_STOPPED 不得显示通过（passed=true）：$bItems", bItems.any { it.passed })
        } finally {
            scope.cancel()
            db.close()
            wsDir.deleteRecursively()
        }
    }

    @Test
    fun p01_skippedReasonsForOversizeAnd201ListedWithCounts(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-skip-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val convId = "v71-skip-conv"
        try {
            insertSourceConversation(db, convId, "msk1")
            val rel201 = "lvl1/d4/f_20.txt"
            for (d in 0 until 5) {
                for (k in 0 until 45) {
                    ws.restoreBytes("lvl1/d$d/f_${k.toString().padStart(2, '0')}.txt", "内容 $d-$k".toByteArray(Charsets.UTF_8))
                }
            }
            ws.restoreBytes("a-ocean/too_big.bin", ByteArray(4 * 1024 * 1024 + 512) { 7 })
            val manager = newTestManager(
                db, scope, ws, File(context.cacheDir, "v71-skip-wk"), File(context.cacheDir, "v71-skip-rs"),
            ) { branch, _, _ -> BranchExecResult(TrialStatuses.COMPLETED, runId = "rs-${branch.side}", summary = "ok") }
            val (group, branches) = manager.createTrialGroup(convId, "msk1", "跳过原因测试", 5_000_000L, "A", "B")
            val baseline = db.trialBaselineDao().get(group.id)!!
            assertEquals(200, baseline.fileCount)
            assertEquals("1 个大小超限 + 25 个超文件数上限跳过 = 26，实际=${baseline.skippedCount}", 26, baseline.skippedCount)
            val bFiles = db.trialBaselineFileDao().getByGroup(group.id)
            val f200 = bFiles.first { it.relativePath == rel201 }
            assertFalse(f200.included)
            assertTrue("第201个文件跳过原因应提及上限：${f200.skipReason}", f200.skipReason.orEmpty().contains("200"))
            val bigRow = bFiles.first { it.relativePath == "a-ocean/too_big.bin" }
            assertFalse(bigRow.included)
            assertTrue("单文件超限原因：${bigRow.skipReason}", bigRow.skipReason.orEmpty().contains("大小"))

            val report = manager.buildCompareReport(group.id)
            assertTrue("界面报告必须包含跳过文件列表与原因", report.skippedFiles.size >= baseline.skippedCount)
            assertTrue(report.skippedFiles.all { it.reason.isNotBlank() })
            assertTrue("跳过验证在 verification 中单独以 WARN 显示且不标通过", report.verification.any { it.level == TrialVerificationItem.LEVEL_WARN && it.label.contains("跳过") })
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun p01_copyInterruptionRecordsSkipAndNeverMarksDeleted() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-int-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val convId = "v71-int-conv"
        try {
            insertSourceConversation(db, convId, "mint")
            for (i in 0 until 10) ws.restoreBytes("p/f$i.txt", "第 $i 个基准文件原文".toByteArray(Charsets.UTF_8))
            val preHashes = (0 until 10).associate { i -> "p/f$i.txt" to sha256Of(ws.readBytesIfExists("p/f$i.txt")!!) }
            val manager = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { branch, _, _ -> BranchExecResult(TrialStatuses.COMPLETED, runId = "ri-${branch.side}", summary = "ok") },
                trialWorkRootProvider = { File(context.cacheDir, "v71-int-wk") },
                trialResultRootProvider = { File(context.cacheDir, "v71-int-rs-${UUID.randomUUID()}") },
                baselineWriteHook = { rel ->
                    if (rel == "p/f3.txt") throw java.io.IOException("模拟复制中断磁盘掉线")
                },
            )
            val (group, branches) = manager.createTrialGroup(convId, "mint", "复制中断测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)
            val f3Row = db.trialBaselineFileDao().getForPath(group.id, "p/f3.txt")!!
            assertFalse(f3Row.included)
            assertTrue("复制中断原因明确：${f3Row.skipReason}", f3Row.skipReason.orEmpty().contains("复制"))
            assertNull(db.trialFileChangeDao().getForPath(bA.id, "p/f3.txt"))
            for ((rel, h) in preHashes) {
                assertEquals("复制中断后原件字节不变：$rel", h, sha256Of(ws.readBytesIfExists(rel)!!))
            }
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun p02_demoTrialUsesDemoBaselineAndApprovalPreviewUsesSandboxAndMissingOutputsNeverFallback() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val formalDir = File(context.cacheDir, "v71-formal-ws-${UUID.randomUUID()}")
        val demoDir = File(context.cacheDir, "v71-demo-ws-${UUID.randomUUID()}")
        val formalWs = WorkspaceFiles(formalDir)
        val demoWs = WorkspaceFiles(demoDir)
        val demoFlag = java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            insertSourceConversation(db, "v71-demo-conv", "md1")
            formalWs.restoreBytes("shared-note.txt", "正式区同名文件内容".toByteArray(Charsets.UTF_8))
            demoWs.restoreBytes("shared-note.txt", "演示区同名基准内容".toByteArray(Charsets.UTF_8))
            val preFormal = formalWs.readBytesIfExists("shared-note.txt")!!

            val manager = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { formalWs },
                runBranchExecutor = { branch, _, trialWs ->
                    val initial = trialWs.readText("shared-note.txt").text
                    check(initial.contains("演示区同名基准")) { "沙盒基准不是演示区内容：$initial" }
                    trialWs.restoreBytes("shared-note.txt", (initial + "\n分支追加行").toByteArray(Charsets.UTF_8))
                    BranchExecResult(TrialStatuses.COMPLETED, runId = "rd-${branch.side}", summary = "完成")
                },
                trialWorkRootProvider = { File(context.cacheDir, "v71-demo-wk") },
                trialResultRootProvider = { File(context.cacheDir, "v71-demo-rs") },
                demoWorkspaceProvider = { demoWs },
                demoModeProvider = { demoFlag.get() },
            )
            val (group, branches) = manager.createTrialGroup("v71-demo-conv", "md1", "演示试做基准", 5_000_000L, "A", "B")
            assertEquals("demo", db.trialBaselineDao().get(group.id)!!.sourceWorkspaceKey)
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)
            assertTrue("正式区文件不得被试做改动", preFormal.contentEquals(formalWs.readBytesIfExists("shared-note.txt")!!))

            // Switch external mode flag to false AFTER creation: frozen group source identity remains demo
            demoFlag.set(false)
            val adopted = manager.adopt(bA.id, null, "shared-note.txt", segmentIndices = null, confirmConflict = false)
            assertTrue("应写回基准所属的 demo 工作区：${adopted.message}", adopted.success)
            assertTrue(demoWs.readText("shared-note.txt").text.contains("分支追加行"))
            assertTrue("正式区文件在 demo 试做采用时仍保持不动", preFormal.contentEquals(formalWs.readBytesIfExists("shared-note.txt")!!))
            manager.undoAdoption(adopted.adoptionId!!)
            assertFalse(demoWs.readText("shared-note.txt").text.contains("分支追加行"))

            // Approval preview uses customWorkspaceRoot sandbox, not default workspace
            val sandboxDir = File(context.cacheDir, "v71-prev-sb-${UUID.randomUUID()}").apply { mkdirs() }
            val previewRel = "preview-same.txt"
            File(sandboxDir, previewRel).writeText("沙盒里的原文ABC\n第二行", Charsets.UTF_8)
            val approval = com.example.dalyoko.harness.TaskApproval(
                id = "ap1", conversationId = "c", runId = "r", messageId = "m",
                call = ToolCall("t1", "files_edit", """{"path":"$previewRel","oldText":"沙盒里的原文ABC","newText":"沙盒改后XYZ"}"""),
                spec = com.example.dalyoko.harness.ToolSpec("files_edit", "edit", "{}", com.example.dalyoko.harness.ToolRisk.WRITE),
                site = null, overwrites = false, customWorkspaceRoot = sandboxDir.absolutePath,
            )
            assertEquals(sandboxDir.absolutePath, approval.customWorkspaceRoot)
            val preview = computeEditPreview("files_edit", approval.call.argumentsJson) {
                val cr = approval.customWorkspaceRoot
                if (cr != null) WorkspaceFiles(File(cr)) else WorkspaceFiles.appWorkspace()
            }
            assertEquals(null, preview.error)
            assertTrue("预览内容必须来自沙盒而非默认区：${preview.lines}", preview.lines.any { it.text.contains("沙盒里的原文ABC") })

            // Missing durable run output never resolves to appWorkspace same-name file
            val defaultWs = WorkspaceFiles.appWorkspace()
            val nameClash = "clash_${UUID.randomUUID().toString().take(6)}.txt"
            val appClashFile = File(defaultWs.root, nameClash)
            appClashFile.writeText("APP_SAME_NAME_ORIGINAL", Charsets.UTF_8)
            try {
                val resolved = resolveDurableRunOutput(context, "run-outputs/nonexistent-run-id", nameClash)
                assertNotNull(resolved)
                assertFalse("持久副本丢失时解析结果绝不能指向 appWorkspace 同名文件", resolved!!.path.startsWith(defaultWs.root.canonicalPath))
                assertFalse("持久副本不存在时不得存在文件", resolved.exists())
            } finally {
                appClashFile.delete()
            }
            sandboxDir.deleteRecursively()

            // Lost frozen baseline cache stops execution and blocks adopt (zero fallback to live workspace)
            val bRow = db.trialBaselineDao().get(group.id)!!
            File(bRow.rootPath).deleteRecursively()
            val failedRun = manager.executeBranch(group.id, bA.id)
            assertEquals(TrialStatuses.FAILED, failedRun.status)
            assertTrue(failedRun.error.orEmpty().contains("缓存") || failedRun.error.orEmpty().contains("基准"))
            val adoptAfterLoss = manager.adopt(bA.id, bA.id, "shared-note.txt", segmentIndices = null)
            assertFalse(adoptAfterLoss.success)
        } finally {
            scope.cancel()
            db.close()
            formalDir.deleteRecursively()
            demoDir.deleteRecursively()
        }
    }

    @Test
    fun p1_externalWorkspaceChangeDuringRunNotCountedAsBranchEditAndConflictKeepsOriginal() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-ext-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        ws.restoreBytes("doc.md", "冻结基准原文\n保持不变\n".toByteArray(Charsets.UTF_8))
        val convId = "v71-ext-conv"
        try {
            insertSourceConversation(db, convId, "me1")
            val manager = newTestManager(
                db, scope, ws, File(context.cacheDir, "v71-ext-wk"), File(context.cacheDir, "v71-ext-rs"),
            ) { branch, _, trialWs ->
                if (branch.side == "A") {
                    // External party modifies live baseline while branch runs
                    ws.restoreBytes("doc.md", "外部并发修改的基准内容\n".toByteArray(Charsets.UTF_8))
                    trialWs.restoreBytes("a-only.txt", "A自己的产物".toByteArray(Charsets.UTF_8))
                } else {
                    trialWs.restoreBytes("doc.md", "B对文档的修改".toByteArray(Charsets.UTF_8))
                }
                BranchExecResult(TrialStatuses.COMPLETED, runId = "re-${branch.side}", summary = branch.side + "完成")
            }
            val (group, branches) = manager.createTrialGroup(convId, "me1", "外部改动测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }; val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            assertNull("运行中外部修改基准不能记作分支编辑", db.trialFileChangeDao().getForPath(bA.id, "doc.md"))
            manager.executeBranch(group.id, bB.id)
            // B modified doc.md relative to frozen baseline (B's own content)
            assertEquals("B对文档的修改", manager.resolveBranchFileContent(bB.id, "doc.md")!!.toString(Charsets.UTF_8))

            // Adopting B's doc.md to workspace must block silently overwriting external modification
            val adoptTry = manager.adopt(bB.id, null, "doc.md", segmentIndices = null, confirmConflict = false)
            assertFalse(adoptTry.success)
            assertTrue(adoptTry.conflict)
            assertEquals("外部并发修改的基准内容\n", ws.readText("doc.md").text)
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun p1_attemptIdsIsolatedAndStartupRecoveryNeverRerunsOrCharges() : Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = File(context.cacheDir, "v71-rec-ws-${UUID.randomUUID()}")
        val ws = WorkspaceFiles(baseDir)
        val workRoot = File(context.cacheDir, "v71-rec-work-${UUID.randomUUID()}").apply { mkdirs() }
        val convId = "v71-rec-conv"
        val executorCalls = AtomicInteger(0)
        try {
            insertSourceConversation(db, convId, "mr1")
            val manager = newTestManager(db, scope, ws, workRoot, File(context.cacheDir, "v71-rec-rs-${UUID.randomUUID()}")) { branch, _, trialWs ->
                val n = executorCalls.incrementAndGet()
                trialWs.restoreBytes("t.txt", "第 $n 次执行内容".toByteArray(Charsets.UTF_8))
                BranchExecResult(TrialStatuses.COMPLETED, runId = "run-attempt-$n", summary = "第 $n 次结果")
            }
            val (group, branches) = manager.createTrialGroup(convId, "mr1", "尝试与恢复", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }; val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)
            val callsBeforeRestart = executorCalls.get()
            assertEquals(2, callsBeforeRestart)

            // Simulate process killed while 2 attempts (and branches) are still RUNNING
            val fakeAttA = com.example.dalyoko.data.local.TrialAttemptEntity(
                id = "stuck-attempt-a", branchId = bA.id, groupId = group.id, status = TrialStatuses.RUNNING, createdAt = System.currentTimeMillis(),
            )
            val fakeAttB = com.example.dalyoko.data.local.TrialAttemptEntity(
                id = "stuck-attempt-b", branchId = bB.id, groupId = group.id, runId = "dead-run-id", status = TrialStatuses.RUNNING, createdAt = System.currentTimeMillis(),
            )
            db.trialAttemptDao().upsert(fakeAttA)
            db.trialAttemptDao().upsert(fakeAttB)
            db.trialBranchDao().upsert(bA.copy(status = TrialStatuses.RUNNING))
            db.trialBranchDao().upsert(bB.copy(status = TrialStatuses.RUNNING))
            // Orphan sandbox directory left on disk
            val orphan = File(workRoot, "${group.id}/attempt-orphan123").apply { mkdirs(); File(this, "left.txt").writeText("orphan") }

            val recoveredCount = manager.recoverOnStartup()
            assertTrue(recoveredCount >= 2)
            assertEquals(TrialStatuses.RESULT_REVIEW, db.trialBranchDao().get(bA.id)!!.status)
            assertEquals(TrialStatuses.RESULT_REVIEW, db.trialBranchDao().get(bB.id)!!.status)
            assertEquals(TrialStatuses.RESULT_REVIEW, db.trialAttemptDao().get("stuck-attempt-a")!!.status)
            assertFalse("孤儿沙盒目录必须被清理", orphan.exists())
            assertEquals("重启恢复绝不自动重发模型请求", callsBeforeRestart, executorCalls.get())

            // Historical successful attempts are still queryable (previous results preserved, not mislabelled as current)
            val report = manager.buildCompareReport(group.id)
            assertEquals("第 1 次结果", report.lastSuccessA?.resultSummary)
            assertEquals("第 2 次结果", report.lastSuccessB?.resultSummary)
        } finally {
            scope.cancel()
            db.close()
            baseDir.deleteRecursively()
            workRoot.deleteRecursively()
        }
    }
}
