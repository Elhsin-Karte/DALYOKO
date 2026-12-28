package com.example.dalyoko.harness

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.FileOperationDao
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.ui.chat.ChatViewModel
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V83RollbackContextAuditInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newId() = UUID.randomUUID().toString().replace("-", "").take(12)
    private fun sha(b: ByteArray) = sha256HexBytes(b)
    private fun str(b: ByteArray) = String(b, Charsets.UTF_8)

    private suspend fun seedRun(db: AppDatabase, runId: String, cid: String = "c-$runId", status: String = RunStatuses.COMPLETED) {
        db.conversationDao().insert(ConversationEntity(cid, "会话-$runId", null, "deepseek-flash", 1L, 1L))
        db.agentRunDao().insert(AgentRunEntity(runId, cid, "m-$runId", status, null, "deepseek-flash", 1L, 2L, true))
    }

    private fun journalWriter(db: AppDatabase, ws: WorkspaceFiles, runId: String, cid: String) = SnapshottingTool(
        FileWriteTool { ws }, runId, db.fileSnapshotDao(),
        workspaceProvider = { ws }, operations = db.fileOperationDao(), conversationId = cid, db = db,
    )

    private suspend fun writeViaJournal(db: AppDatabase, ws: WorkspaceFiles, runId: String, cid: String, path: String, content: String) {
        val json = org.json.JSONObject().put("path", path).put("content", content).toString()
        journalWriter(db, ws, runId, cid).execute(json)
    }

    private fun workspaceUnavailable(ws: WorkspaceFiles, targetDir: File, relPath: String) {
        assertFalse("不得重建已删除的原始工作区目录：${ws.root}", ws.root.exists())
        assertFalse("不得猜测写入默认工作区", File(targetDir, relPath).exists())
    }

    @Test
    fun bug34MissingOperationRecordSnapshotNeverOverwritesOrDeletesUserFilesAndAtomicWriteRollsBackSnapshot() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b34-${UUID.randomUUID()}").apply { mkdirs() }
        val wsA = WorkspaceFiles(File(rootDir, "wsA"))
        val wsDefault = WorkspaceFiles(File(rootDir, "defaultWs"))
        try {
            // Part 1: run has valid ops for one path and orphan snapshots without ops for two other paths.
            val runId = "r34-a"
            seedRun(db, runId)
            writeViaJournal(db, wsA, runId, "c-$runId", "anchor.txt", "anchor-agent")
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("s34-brand", runId, "brand.txt", false, null, 10L))
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("s34-notes", runId, "notes.txt", true, "OLD_NOTES".toByteArray(), 11L))
            wsA.writeText("brand.txt", "USER_BRAND_IMPORTANT")
            wsA.writeText("notes.txt", "USER_NOTES_IMPORTANT")

            val res = FileRollbackManager(db) { wsDefault }.rollback(runId)
            assertEquals("缺少操作记录的『本轮新建』快照绝不能删除用户后建的文件", "USER_BRAND_IMPORTANT", wsA.readText("brand.txt").text)
            assertEquals("缺少操作记录的快照绝不能覆盖用户后来编辑的文件", "USER_NOTES_IMPORTANT", wsA.readText("notes.txt").text)
            assertNull(db.fileSnapshotDao().getForPath(runId, "brand.txt")?.rolledBackAt)
            assertNull(db.fileSnapshotDao().getForPath(runId, "notes.txt")?.rolledBackAt)
            assertTrue("未回滚的孤儿快照必须计入冲突或失败供用户知晓", res.conflicts + res.failed >= 2)

            // Part 2: entire run has only orphan snapshots (crash before very first PREPARED op), workspace resolution must not touch defaults.
            val runOnlyOrphan = "r34-orphan-only"
            seedRun(db, runOnlyOrphan)
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("s34-solo", runOnlyOrphan, "solo.txt", false, null, 12L))
            wsA.writeText("solo.txt", "WS_A_USER_SOLO")
            wsDefault.writeText("solo.txt", "DEFAULT_USER_SOLO")
            runCatching { FileRollbackManager(db) { wsDefault }.rollback(runOnlyOrphan) }
            assertEquals("WS_A_USER_SOLO", wsA.readText("solo.txt").text)
            assertEquals("DEFAULT_USER_SOLO", wsDefault.readText("solo.txt").text)

            // Part 3: reviewer fault table — snapshot saved then operation record creation fails -> transaction must roll back BOTH.
            val runAtomic = "r34-atomic"
            seedRun(db, runAtomic)
            wsA.writeText("atomic.txt", "before-atomic")
            val realOps = db.fileOperationDao()
            @Suppress("UNCHECKED_CAST")
            val failingOps = Proxy.newProxyInstance(
                FileOperationDao::class.java.classLoader, arrayOf(FileOperationDao::class.java),
            ) { _, method, args ->
                if (method.name == "insertIgnore") throw java.io.IOException("注入：PREPARED 操作记录写入失败")
                method.invoke(realOps, *(args ?: emptyArray()))
            } as FileOperationDao
            val atomicTool = SnapshottingTool(
                FileWriteTool { wsA }, runAtomic, db.fileSnapshotDao(),
                workspaceProvider = { wsA }, operations = failingOps, conversationId = "c-$runAtomic", db = db,
            )
            val atomicRes = runCatching { atomicTool.execute(org.json.JSONObject().put("path", "atomic.txt").put("content", "should-not-land").toString()) }
            assertTrue("操作记录写入失败时写入必须被拒绝", atomicRes.isFailure)
            assertEquals("操作记录失败时原文件必须保持原样", "before-atomic", wsA.readText("atomic.txt").text)
            assertEquals("同一事务内快照保存必须随操作记录失败一起回滚，绝不留下孤儿快照", 0, db.fileSnapshotDao().getByRun(runAtomic).size)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug35MissingOriginalWorkspaceNeverFallsBackOrRecreatesDirOrTouchesDefaultWorkspace() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b35-${UUID.randomUUID()}").apply { mkdirs() }
        val wsSandbox = WorkspaceFiles(File(rootDir, "sandboxA"))
        val wsDefault = WorkspaceFiles(File(rootDir, "realDefault"))
        try {
            val runId = "r35-a"
            seedRun(db, runId)
            wsSandbox.writeText("notes.md", "SANDBOX_PRE_ORIGINAL")
            writeViaJournal(db, wsSandbox, runId, "c-$runId", "notes.md", "AGENT_SANDBOX_OUTPUT")
            wsDefault.writeText("notes.md", "REAL_OFFICIAL_REPORT")

            assertTrue(wsSandbox.root.deleteRecursively())
            assertFalse(wsSandbox.root.exists())

            val manager = FileRollbackManager(db) { wsDefault }
            val r = runCatching { manager.rollback(runId) }
            assertTrue("原始工作区已不存在时自动回滚必须明确拒绝而非回退默认工作区", r.isFailure)
            assertTrue(r.exceptionOrNull()?.message.orEmpty().contains("工作区"))
            assertEquals("REAL_OFFICIAL_REPORT", wsDefault.readText("notes.md").text)
            workspaceUnavailable(wsSandbox, wsDefault.root, "notes.rollback-copy.md")

            // Recovery also must NOT mkdirs() resurrect deleted workspace or resolve against default workspace.
            val recRun = "r35-recovery"
            seedRun(db, recRun)
            db.fileOperationDao().insertIgnore(
                FileOperationEntity(
                    id = "op35-rec", runId = recRun, conversationId = "c-$recRun", workspaceKey = wsSandbox.root.canonicalPath,
                    relativePath = "notes.md", toolName = "files_write", existedBefore = true,
                    preHash = sha("SANDBOX_PRE_ORIGINAL".toByteArray()), expectedPostHash = sha("POST".toByteArray()),
                    actualPostHash = null, commitState = FileCommitState.PREPARED, createdAt = 2L, updatedAt = 2L,
                ),
            )
            FileOperationRecovery(db).recover()
            assertFalse("启动对账不得通过 WorkspaceFiles 构造函数 mkdirs() 复活已删除沙盒目录", wsSandbox.root.exists())
            assertEquals(FileCommitState.PENDING_REVIEW, db.fileOperationDao().get("op35-rec")?.commitState)
            assertEquals("REAL_OFFICIAL_REPORT", wsDefault.readText("notes.md").text)

            // Explicit user-chosen target directory can still receive snapshot copy without touching default workspace or recreating old sandbox.
            val explicitDir = File(rootDir, "user-chosen-export-dir").apply { mkdirs() }
            val copyAbs = FileRollbackManager(db) { wsDefault }.restoreAsCopyToDirectory(runId, "notes.md", explicitDir)
            val copyFile = File(copyAbs)
            assertTrue("应允许把快照恢复到用户明确指定的目录：$copyAbs", copyFile.isFile)
            assertEquals(explicitDir.canonicalFile, copyFile.parentFile?.canonicalFile)
            assertEquals("SANDBOX_PRE_ORIGINAL", str(copyFile.readBytes()))
            assertEquals("REAL_OFFICIAL_REPORT", wsDefault.readText("notes.md").text)
            assertFalse(wsSandbox.root.exists())
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug36PartialRollbackInterruptedBeforeDbCommitConvergesCleanlyOnRetry() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b36-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r36-five"
            seedRun(db, runId)
            for (i in 0 until 5) {
                ws.writeText("f$i.txt", "ORIG_CONTENT_$i")
                writeViaJournal(db, ws, runId, "c-$runId", "f$i.txt", "AGENT_POST_$i")
            }
            // Simulate reviewer state machine table: A B C already restored on disk, crash before DB marks them rolled back.
            for (i in 0 until 3) ws.restoreBytes("f$i.txt", "ORIG_CONTENT_$i".toByteArray())

            val retry = FileRollbackManager(db) { ws }.rollback(runId)
            assertEquals("已恢复到目标哈希的前 3 个文件在重试时不得误判为用户修改冲突", 0, retry.conflicts)
            assertEquals(0, retry.failed)
            for (i in 0 until 5) {
                assertEquals("ORIG_CONTENT_$i", ws.readText("f$i.txt").text)
                assertNotNull("所有 5 个文件在 DB 中必须一致地标记已回滚", db.fileSnapshotDao().getForPath(runId, "f$i.txt")?.rolledBackAt)
            }
            assertTrue(db.fileOperationDao().getByRun(runId).all { it.commitState == FileCommitState.ROLLED_BACK })

            // Second retry completely no-op.
            val second = FileRollbackManager(db) { ws }.rollback(runId)
            assertEquals(0, second.restored + second.deleted + second.failed + second.conflicts)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug37CorruptedSnapshotBytesRejectedByOriginalHashAndLegacyPreHashCrossCheck() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b37-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r37-a"
            seedRun(db, runId)
            ws.writeText("c.txt", "TRUE_ORIGINAL_X")
            writeViaJournal(db, ws, runId, "c-$runId", "c.txt", "AGENT_POST_CONTENT")

            val origBytes = "TRUE_ORIGINAL_X".toByteArray(Charsets.UTF_8)
            val origHash = sha(origBytes)
            // Corrupt DB snapshot blob while setting originalSha256 to what was recorded at creation.
            db.openHelper.writableDatabase.execSQL(
                "UPDATE file_snapshots SET content = ?, originalSha256 = ?, originalSizeBytes = ? WHERE runId = ?",
                arrayOf("CORRUPTED_X_PRIME_BYTES".toByteArray(Charsets.UTF_8), origHash, origBytes.size.toLong(), runId),
            )
            val mgr = FileRollbackManager(db) { ws }
            val res = mgr.rollback(runId)
            assertEquals(0, res.restored)
            assertEquals("快照已损坏时绝不能用损坏字节覆盖当前文件（即使写入后自校验哈希一致）", "AGENT_POST_CONTENT", ws.readText("c.txt").text)
            assertNull(db.fileSnapshotDao().getForPath(runId, "c.txt")?.rolledBackAt)
            assertTrue(res.errors.joinToString("\n").let { it.contains("快照") || it.contains("校验") || it.contains("损坏") })

            // Legacy fallback: originalSha256 column null, cross-check first operation preHash.
            db.openHelper.writableDatabase.execSQL("UPDATE file_snapshots SET originalSha256 = NULL, originalSizeBytes = NULL WHERE runId = ?", arrayOf(runId))
            val legacyRes = mgr.rollback(runId)
            assertEquals(0, legacyRes.restored)
            assertEquals("AGENT_POST_CONTENT", ws.readText("c.txt").text)

            // restoreAsCopy must also refuse exporting corrupted snapshot bytes as original.
            val copyRes = runCatching { mgr.restoreAsCopy(runId, "c.txt") }
            assertTrue("快照损坏时恢复副本同样必须拒绝", copyRes.isFailure)
            assertFalse(File(ws.root, "c.rollback-copy.txt").exists())

            // Intact bytes restore cleanly.
            db.openHelper.writableDatabase.execSQL(
                "UPDATE file_snapshots SET content = ?, originalSha256 = ?, originalSizeBytes = ? WHERE runId = ?",
                arrayOf("TRUE_ORIGINAL_X".toByteArray(Charsets.UTF_8), origHash, origBytes.size.toLong(), runId),
            )
            val okRes = mgr.rollback(runId)
            assertEquals(1, okRes.restored)
            assertEquals("TRUE_ORIGINAL_X", ws.readText("c.txt").text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug38RollbackPersistsEachFileStateInsideLockBeforeMovingToNext() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b38-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r38-a"
            seedRun(db, runId)
            ws.writeText("a.txt", "A0"); ws.writeText("b.txt", "B0")
            writeViaJournal(db, ws, runId, "c-$runId", "a.txt", "A1")
            writeViaJournal(db, ws, runId, "c-$runId", "b.txt", "B1")

            var hookCalledForA = false
            var persistedInsideHook = false
            val mgr = FileRollbackManager(db, { ws }, onAfterFilePersistedHook = { rel ->
                if (rel == "a.txt") {
                    hookCalledForA = true
                    persistedInsideHook = db.fileSnapshotDao().getForPath(runId, "a.txt")?.rolledBackAt != null
                    ws.writeText("a.txt", "LATER_WRITE_AFTER_A_ROLLBACK")
                }
            })
            val res = mgr.rollback(runId)
            assertTrue("每个文件恢复完成后应立即触发持久化完成点（不能等所有文件恢复完才统一落库）", hookCalledForA)
            assertTrue("处理 a.txt 完成点时必须已经在数据库持久化 rolledBackAt", persistedInsideHook)
            assertEquals("B0", ws.readText("b.txt").text)
            assertEquals("回滚落库后再次发生的并发修改不应被标记抹掉", "LATER_WRITE_AFTER_A_ROLLBACK", ws.readText("a.txt").text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug39RollbackDiffComparesFullFileBytesAndHashesNot64KiBPrefixedStrings() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b39-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r39-a"
            seedRun(db, runId)
            val lines = (0 until 7_500).joinToString("\n") { "line-$it-padding-abcdefghij" } + "\n"
            assertTrue(lines.toByteArray().size > 128 * 1024 && lines.toByteArray().size < 250 * 1024)
            ws.restoreBytes("big.txt", lines.toByteArray(Charsets.UTF_8))
            writeViaJournal(db, ws, runId, "c-$runId", "big.txt", lines)

            val mgr = FileRollbackManager(db) { ws }
            val sameDiff = mgr.rollbackDiff(runId, "big.txt")
            assertTrue("当前文件与快照完整哈希相同时不得把 64 KiB 之后的内容显示为虚假新增行",
                sameDiff.none { it.kind == DiffKind.RIGHT_ONLY || it.kind == DiffKind.LEFT_ONLY })

            // Change beyond 64 KiB boundary: line 6,000 (~170 KiB byte offset).
            val linesChanged = lines.replace("line-6000-padding-abcdefghij", "line-6000-EDITED_AFTER_64K_MARKER")
            ws.restoreBytes("big.txt", linesChanged.toByteArray(Charsets.UTF_8))
            val diff = mgr.rollbackDiff(runId, "big.txt")
            assertTrue("64 KiB 之后第 6,000 行的修改必须真实出现在差异里", diff.any { it.kind == DiffKind.LEFT_ONLY && it.text.contains("EDITED_AFTER_64K_MARKER") })
            assertTrue("快照原行也必须在差异左侧/右侧对应位置", diff.any { it.kind == DiffKind.RIGHT_ONLY && it.text.contains("line-6000-padding-abcdefghij") })
            assertTrue("正常小改动不应产生全文件数千行虚假差异", diff.count { it.kind != DiffKind.SAME } < 20)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug40AgentCreatedFileRestoreCopyRefusedAndSeparateCurrentVersionCopyProvided() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "b40-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r40-a"
            seedRun(db, runId)
            writeViaJournal(db, ws, runId, "c-$runId", "agent-new.txt", "AGENT_CREATED_BODY")

            val r = runCatching { FileRollbackManager(db) { ws }.restoreAsCopy(runId, "agent-new.txt") }
            assertTrue("原本不存在的文件没有历史版本，恢复原始副本必须被拒绝", r.isFailure)
            assertTrue(r.exceptionOrNull()?.message.orEmpty().let { it.contains("新建") || it.contains("没有") })
            assertFalse("不得悄悄生成 0 字节空副本", File(ws.root, "agent-new.rollback-copy.txt").exists())

            // Separate explicit operation: back up CURRENT version as copy.
            val curCopy = FileRollbackManager(db) { ws }.saveCurrentVersionAsCopy(runId, "agent-new.txt")
            assertTrue(curCopy.isNotBlank() && curCopy.contains("current-copy"))
            val f = File(ws.root, curCopy)
            assertTrue(f.isFile)
            assertEquals("AGENT_CREATED_BODY", ws.readText(curCopy).text)
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun bug42DemoSummaryCacheNeverHitsRealSummaryLookupRegressionGuard() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val segKey = "seg-demo-real-guard"
            val demoKey = segmentSummaryCacheKey(segKey, true, "deepseek", "m1")
            val realKey = segmentSummaryCacheKey(segKey, false, "deepseek", "m1")
            db.segmentSummaryDao().upsert(
                com.example.dalyoko.data.local.SegmentSummaryEntity(demoKey, "[]", "[]", "t", "DEMO_LOCAL_EXTRACT", "", 1L, 1L),
            )
            assertNull(db.segmentSummaryDao().getByKey(realKey))
            assertNotNull(db.segmentSummaryDao().getByKey(demoKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun bug46ContextPreviewUsesSameExplicitRefsAsActualExecution() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        container.recovered.await()
        val cid = "c-b46"
        var vm: ChatViewModel? = null
        try {
            db.conversationDao().insert(ConversationEntity(cid, "主会话", "u4", "deepseek-flash", 1L, 2L))
            db.messageDao().insert(MessageEntity("u1", cid, null, MessageRoles.USER, "主分支一", createdAt = 1L))
            db.messageDao().insert(MessageEntity("u2", cid, "u1", MessageRoles.USER, "主分支二", createdAt = 2L))
            db.messageDao().insert(MessageEntity("u3", cid, "u2", MessageRoles.USER, "主分支三", createdAt = 3L))
            db.messageDao().insert(MessageEntity("u4", cid, "u3", MessageRoles.USER, "主分支四", createdAt = 4L))
            val foreignBody = "EXPLICIT_REF_SENTINEL_CONTENT_" + "外部显式引用段落详情。".repeat(200)
            db.messageDao().insert(MessageEntity("foreign-m", cid, "u1", MessageRoles.USER, foreignBody, createdAt = 5L))
            db.contextReferenceDao().upsert(
                ContextReferenceEntity("ref-b46", cid, ContextReferenceKinds.MESSAGE, "foreign-m", cid, "手动引用长段", 6L),
            )

            val viewModel = ChatViewModel(container, cid, fresh = false)
            vm = viewModel
            val (bundle, _) = viewModel.computePreviewBundle()
            assertTrue("预览检查点必须包含用户显式引用的消息原文（与实际生成共用同一输入）", bundle.rootUserText.contains("EXPLICIT_REF_SENTINEL_CONTENT_"))
            val preview = viewModel.computeContextPreview()
            assertEquals(1, preview.explicitRefCount)
        } finally {
            vm?.viewModelScope?.coroutineContext?.get(kotlinx.coroutines.Job)?.let { j -> j.cancel(); j.join() }
            container.appScope.cancel()
            db.close()
        }
    }

    @Test
    fun bug50AuditDetectsCrossConversationParentLink() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.conversationDao().insert(ConversationEntity("cc1", "C1", null, "m", 1L, 1L))
            db.conversationDao().insert(ConversationEntity("cc2", "C2", null, "m", 1L, 1L))
            db.messageDao().insert(MessageEntity("m1", "cc1", null, MessageRoles.USER, "C1根", createdAt = 1L))
            db.messageDao().insert(MessageEntity("m2", "cc1", "m1", MessageRoles.USER, "C1子", createdAt = 2L))
            db.messageDao().insert(MessageEntity("m3-cross", "cc2", "m2", MessageRoles.USER, "C2消息却指向C1父节点", createdAt = 3L))

            val report = DataIntegrityAudit(db).runAudit()
            val item = report.results.first { it.key == "messages" }
            assertEquals("父节点存在但属于另一会话必须判为异常", AuditSeverities.ISSUE, item.severity)
            assertTrue(item.count >= 1)
            assertTrue("报告说明应明确点出跨会话父节点问题：${item.summary}", (item.summary + item.detail).contains("跨会话"))
        } finally {
            db.close()
        }
    }

    @Test
    fun bug51AuditDetectsMessageCyclesIterativelyInLinearTime() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.conversationDao().insert(ConversationEntity("cyc", "环会话", null, "m", 1L, 1L))
            db.messageDao().insert(MessageEntity("ca", "cyc", null, MessageRoles.USER, "A", createdAt = 1L))
            db.messageDao().insert(MessageEntity("cb", "cyc", "ca", MessageRoles.USER, "B", createdAt = 2L))
            db.messageDao().insert(MessageEntity("cc", "cyc", "cb", MessageRoles.USER, "C", createdAt = 3L))
            db.openHelper.writableDatabase.execSQL("UPDATE messages SET parentId = 'cc' WHERE id = 'ca'")
            db.messageDao().insert(MessageEntity("self1", "cyc", "self1", MessageRoles.USER, "自环", createdAt = 4L))

            val t0 = System.currentTimeMillis()
            val report = DataIntegrityAudit(db).runAudit()
            val elapsed = System.currentTimeMillis() - t0
            val cyc = report.results.firstOrNull { it.key == "message_cycles" }
            assertNotNull("自检必须包含 message_cycles 环检测维度", cyc)
            assertEquals(AuditSeverities.ISSUE, cyc!!.severity)
            assertTrue("A-B-C 环 3 节点 + 自环 1 节点都应被识别为环成员，实际 count=${cyc.count}", cyc.count >= 4)
            assertTrue(elapsed < 15_000L)

            // Verify path reconstruction itself is cycle-safe (never infinite loops).
            val all = db.messageDao().getByConversation("cyc")
            assertTrue(reconstructPath(all, "cc").size <= all.size)

            // Large chain (5,000 nodes) ending in a 2,500-node cycle: O(n) algorithm finishes fast, O(n^2) repeated walks blow up.
            db.conversationDao().insert(ConversationEntity("big-cyc", "大链", null, "m", 1L, 1L))
            val batch = ArrayList<MessageEntity>(5_000)
            for (i in 0 until 5_000) {
                batch += MessageEntity("bn$i", "big-cyc", if (i == 0) null else "bn${i - 1}", MessageRoles.USER, "n$i", createdAt = 10L + i)
            }
            db.messageDao().insertAll(batch)
            db.openHelper.writableDatabase.execSQL("UPDATE messages SET parentId = 'bn4999' WHERE id = 'bn2500'")
            val t1 = System.currentTimeMillis()
            val bigReport = DataIntegrityAudit(db).runAudit()
            val bigMs = System.currentTimeMillis() - t1
            val bigCyc = bigReport.results.first { it.key == "message_cycles" }
            assertEquals(2_500 + 4, bigCyc.count)
            assertTrue("5,000 节点链 O(n) 环检测应在合理时间内完成（实际 ${bigMs}ms）", bigMs < 20_000L)
        } finally {
            db.close()
        }
    }

    @Test
    fun bug52AuditSnapshotHashIntegrityDetectsNonNullCorruptedBytesAndSupportsQuickMode() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.conversationDao().insert(ConversationEntity("csnap", "S", null, "m", 1L, 1L))
            db.agentRunDao().insert(AgentRunEntity("rsnap", "csnap", "msnap", RunStatuses.COMPLETED, null, "m", 1L, 2L, true))
            val orig = "ORIGINAL_SNAPSHOT_BYTES_300K".toByteArray(Charsets.UTF_8)
            val origHash = sha(orig)
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity("fs-good", "rsnap", "good.txt", true, orig, 1L, null, origHash, orig.size.toLong()),
            )
            // Corrupt bytes in DB to non-null wrong bytes while keeping recorded originalSha256.
            db.fileSnapshotDao().insertIgnore(
                FileSnapshotEntity("fs-corrupt", "rsnap", "bad.txt", true, "BAD_BYTES".toByteArray(), 2L, null, sha("BAD_EXPECTED_BYTES_LONGER".toByteArray()), 22L),
            )
            // Make both rows point to non-null contents where bad.txt mismatches recorded hash/size, and also cross-check first op preHash.
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO file_operations (id, runId, conversationId, workspaceKey, relativePath, toolName, existedBefore, preHash, expectedPostHash, actualPostHash, commitState, createdAt, updatedAt, snapshotId) VALUES (?, ?, ?, ?, ?, 'files_write', 1, ?, ?, ?, 'COMMITTED', 1, 1, ?)",
                arrayOf("fop52", "rsnap", "csnap", context.filesDir.absolutePath, "bad.txt", sha("BAD_EXPECTED_BYTES_LONGER".toByteArray()), sha("post".toByteArray()), sha("post".toByteArray()), "fs-corrupt"),
            )
            val deep = DataIntegrityAudit(db).runAudit(deepSnapshotHashCheck = true)
            val item = deep.results.first { it.key == "file_snapshots" }
            assertEquals("非空但字节长度/哈希与创建记录不符的快照必须检出，不能只看 content IS NULL", AuditSeverities.ISSUE, item.severity)
            assertTrue(item.count >= 1)
            assertTrue((item.summary + item.detail).contains("哈希") || (item.summary + item.detail).contains("损坏") || (item.summary + item.detail).contains("不一致"))

            // Quick structural-only mode skips byte-by-byte hash scan.
            val quick = DataIntegrityAudit(db).runAudit(deepSnapshotHashCheck = false)
            val quickSnap = quick.results.first { it.key == "file_snapshots" }
            assertEquals(AuditSeverities.PASS, quickSnap.severity)
        } finally {
            db.close()
        }
    }

    @Test
    fun bug53AuditRunsStructuralChecksInConsistentReadTransactionAndReportsMetadata() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.conversationDao().insert(ConversationEntity("cs53", "S53", null, "m", 1L, 1L))
            db.messageDao().insert(MessageEntity("ms53", "cs53", null, MessageRoles.USER, "内容", createdAt = 1L))
            db.agentRunDao().insert(AgentRunEntity("rs53", "cs53", "ms53", RunStatuses.RUNNING, null, "m", 1L, null, true))

            val report = DataIntegrityAudit(db).runAudit()
            assertTrue("数据库结构检查必须在同一个一致性读取事务中完成", report.consistentReadTransaction)
            assertTrue(report.startedAt > 0L && report.finishedAt >= report.startedAt)
            assertEquals(1, report.activeTasksDuringAudit)
            assertTrue(report.checkedRecordCount >= 1)

            // Concurrent writer during audit must not crash audit (transactional serialization).
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val writer = scope.launch {
                    repeat(10) { i ->
                        db.messageDao().insert(MessageEntity("w$i", "cs53", "ms53", MessageRoles.USER, "并发写入 $i", createdAt = 100L + i))
                    }
                }
                val r2 = DataIntegrityAudit(db).runAudit()
                writer.join()
                assertTrue(r2.consistentReadTransaction)
            } finally {
                scope.cancel()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun faultInjectionReviewerTablePreparedBeforeWriteAndPreCommitWriteStates() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val rootDir = File(context.cacheDir, "fault-tbl-${UUID.randomUUID()}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(rootDir, "ws"))
        try {
            val runId = "r-ft"
            seedRun(db, runId)
            // Fault point: PREPARED written to DB, file write NEVER happened (file still has pre-content).
            val pre = "pre-write-content".toByteArray(Charsets.UTF_8)
            val post = "planned-post-content".toByteArray(Charsets.UTF_8)
            ws.restoreBytes("unchanged.txt", pre)
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("s-ft1", runId, "unchanged.txt", true, pre, 1L, null, sha(pre), pre.size.toLong()))
            db.fileOperationDao().insertIgnore(
                FileOperationEntity("op-ft1", runId, "c-$runId", ws.root.canonicalPath, "unchanged.txt", "files_write", true,
                    sha(pre), sha(post), null, FileCommitState.PREPARED, 1L, 1L, "s-ft1"),
            )
            // Also a new-file PREPARED op where file was NEVER created on disk.
            db.fileSnapshotDao().insertIgnore(FileSnapshotEntity("s-ft2", runId, "never-created.txt", false, null, 2L, null, null, null))
            db.fileOperationDao().insertIgnore(
                FileOperationEntity("op-ft2", runId, "c-$runId", ws.root.canonicalPath, "never-created.txt", "files_write", false,
                    null, sha(post), null, FileCommitState.PREPARED, 2L, 2L, "s-ft2"),
            )

            FileOperationRecovery(db).recover()
            assertEquals("恢复对账绝不能替 Agent 写入从未发生的写入", "pre-write-content", ws.readText("unchanged.txt").text)
            assertFalse(ws.root.resolve("never-created.txt").exists())
            assertEquals(FileCommitState.FAILED, db.fileOperationDao().get("op-ft1")?.commitState)

            // Subsequent user rollback must also never corrupt existing file bytes.
            runCatching { FileRollbackManager(db) { ws }.rollback(runId) }
            assertEquals("pre-write-content", ws.readText("unchanged.txt").text)
            assertFalse(ws.root.resolve("never-created.txt").exists())
        } finally {
            db.close()
            rootDir.deleteRecursively()
        }
    }
}
