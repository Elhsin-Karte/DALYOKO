package com.example.dalyoko.harness.trial

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialAdoptionEntity
import com.example.dalyoko.data.local.TrialAdoptionStatuses
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.WorkspaceFiles
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrialV72DataIntegrityInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class SimulatedProcessKill : RuntimeException("simulated process kill")

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private class Env(
        val db: AppDatabase,
        val scope: CoroutineScope,
        val ws: WorkspaceFiles,
        val workRoot: File,
        val resRoot: File,
    ) {
        lateinit var manager: TrialManager
        fun snapFile(branchId: String, rel: String): File = File(File(resRoot, "branch-files/$branchId"), rel)

        fun cleanup() {
            scope.cancel()
            db.close()
            ws.root.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }

    private suspend fun newEnv(tag: String): Env {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = WorkspaceFiles(File(context.cacheDir, "v72-$tag-ws-${UUID.randomUUID()}"))
        val workRoot = File(context.cacheDir, "v72-$tag-work-${UUID.randomUUID()}")
        val resRoot = File(context.cacheDir, "v72-$tag-res-${UUID.randomUUID()}")
        val cid = "v72-$tag-conv"
        val mid = "m-$tag"
        db.conversationDao().insert(ConversationEntity(cid, "V72 测试来源", mid, "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity(mid, cid, null, MessageRoles.USER, "共同资料", createdAt = 1L))
        return Env(db, scope, ws, workRoot, resRoot)
    }

    private fun Env.withManager(
        beforeWrite: ((String) -> Unit)? = null,
        afterWriteBeforeCommit: ((String) -> Unit)? = null,
        executor: suspend (com.example.dalyoko.data.local.TrialBranchEntity, com.example.dalyoko.harness.TurnPlan, WorkspaceFiles) -> BranchExecResult,
    ): TrialManager {
        val m = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = executor,
            trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { resRoot },
            adoptBeforeWriteHook = beforeWrite,
            adoptAfterWriteBeforeCommitHook = afterWriteBeforeCommit,
        )
        manager = m
        return m
    }

    @Test
    fun bug01_nullSourceContentNeverWritesEmptyToOriginal(): Unit = runBlocking {
        val env = newEnv("b01")
        val original = "非常重要的原文件内容，绝不可被清空！".toByteArray(Charsets.UTF_8)
        try {
            env.ws.restoreBytes("doc.md", original)
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("doc.md", "分支修改".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-b01-conv", "m-b01", "B01", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            // Break source resolution: baseHash matches neither frozen nor live, and durable snapshot file deleted.
            val change = env.db.trialFileChangeDao().getForPath(bA.id, "doc.md")!!
            env.db.trialFileChangeDao().upsert(change.copy(baseHash = "0".repeat(64), changeType = TrialChangeTypes.MODIFIED))
            assertTrue(env.snapFile(bA.id, "doc.md").delete())
            val resolved = manager.resolveBranchFileContent(bA.id, "doc.md")
            assertNull("前置条件：来源内容解析必须为 null", resolved)

            val out = manager.adopt(bA.id, null, "doc.md", segmentIndices = null, confirmConflict = true)
            assertFalse("来源内容解析失败必须拒绝采用（success=false）", out.success)
            assertTrue("原文件必须逐字节保持不变（绝不能 orEmpty 写成 0 字节）", original.contentEquals(env.ws.readBytesIfExists("doc.md")!!))
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun bug10_corruptSegmentsJsonRejectedAndNeverCreatesEmptyFile(): Unit = runBlocking {
        val env = newEnv("b10")
        try {
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("created.md", "有效新建内容".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-b10-conv", "m-b10", "B10", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            val original = "工作区同名原件必须保留".toByteArray(Charsets.UTF_8)
            env.ws.restoreBytes("created.md", original)
            val chg = env.db.trialFileChangeDao().getForPath(bA.id, "created.md")!!
            env.db.trialFileChangeDao().upsert(chg.copy(segmentsJson = "{corrupted-not-json", changeType = TrialChangeTypes.CREATED))

            val out = manager.adopt(bA.id, null, "created.md", segmentIndices = null, confirmConflict = true)
            assertFalse("损坏的 segmentsJson 绝不能被 decode 成 emptyList 当成合法空新建文件写回", out.success)
            assertTrue(original.contentEquals(env.ws.readBytesIfExists("created.md")!!))

            val report = manager.buildCompareReport(group.id)
            assertTrue("损坏差异在验证列表中必须有失败可见项", report.verification.any { !it.passed && it.detail.contains("损坏") })
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun bug08_binaryDocxZipBytesPreservedWholeAdoptUndoAndPartialRefused(): Unit = runBlocking {
        val env = newEnv("bin")
        val origBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0xFF.toByte(), 0xC3.toByte(), 0x28.toByte(), 0x00, 0x81.toByte(), 0x7F)
        val newBytes = byteArrayOf(0x50, 0x4B, 0x05, 0x06, 0xFE.toByte(), 0xC0.toByte(), 0xA0.toByte(), 0x00, 0x01, 0x02, 0x00, 0xFF.toByte())
        try {
            env.ws.restoreBytes("doc.docx", origBytes)
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("doc.docx", newBytes)
                BranchExecResult(TrialStatuses.COMPLETED, summary = "修改了 docx")
            }
            val (group, branches) = manager.createTrialGroup("v72-bin-conv", "m-bin", "二进制测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            val branchResolved = manager.resolveBranchFileContent(bA.id, "doc.docx")
            assertNotNull(branchResolved)
            assertTrue("分支二进制内容必须逐字节等于原始新二进制（不得经过 UTF-8 有损替换）", newBytes.contentEquals(branchResolved!!))

            val part = manager.adopt(bA.id, null, "doc.docx", segmentIndices = listOf(0), confirmConflict = true)
            assertFalse("二进制文件必须禁止按段文本合入", part.success)
            assertTrue(origBytes.contentEquals(env.ws.readBytesIfExists("doc.docx")!!))

            val whole = manager.adopt(bA.id, null, "doc.docx", segmentIndices = null)
            assertTrue("二进制整文件采用应成功：${whole.message}", whole.success)
            assertTrue(newBytes.contentEquals(env.ws.readBytesIfExists("doc.docx")!!))

            val undo = manager.undoAdoption(whole.adoptionId!!)
            assertTrue("二进制撤销应成功：${undo.message}", undo.success)
            assertTrue("撤销后必须逐字节恢复原始二进制", origBytes.contentEquals(env.ws.readBytesIfExists("doc.docx")!!))
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun bug07_adoptRefusesRunningTargetAndSerializesWithExecuteOnSameBranch(): Unit = runBlocking {
        val env = newEnv("con")
        val bEntered = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        try {
            env.ws.restoreBytes("doc.md", "基准".toByteArray())
            val manager = env.withManager { branch, _, trialWs ->
                if (branch.side == "B") {
                    bEntered.complete(Unit)
                    releaseB.await()
                    trialWs.restoreBytes("doc.md", "B本轮新内容".toByteArray())
                } else {
                    trialWs.restoreBytes("doc.md", "A的内容".toByteArray())
                }
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-con-conv", "m-con", "并发测试", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)

            // 1) DB status RUNNING on target branch must be refused
            env.db.trialBranchDao().upsert(bB.copy(status = TrialStatuses.RUNNING))
            val direct = manager.adopt(bA.id, bB.id, "doc.md", segmentIndices = null)
            assertFalse("目标分支 status=RUNNING 时必须拒绝合入", direct.success)

            // 2) Live executeBranch on B holding branch lock: concurrent adopt into B must not run concurrently
            env.db.trialBranchDao().upsert(bB.copy(status = TrialStatuses.CREATED))
            val bJob = scopeLaunchAsync(env.scope) { manager.executeBranch(group.id, bB.id) }
            withTimeout(5_000) { bEntered.await() }
            assertEquals(TrialStatuses.RUNNING, env.db.trialBranchDao().get(bB.id)!!.status)
            val adoptJob = env.scope.async { manager.adopt(bA.id, bB.id, "doc.md", segmentIndices = null, confirmConflict = true) }
            delay(500)
            assertFalse("B 的执行器仍在运行持有分支锁时，adopt 不得在锁外并发完成写入（实际已并发完成）", adoptJob.isCompleted)
            releaseB.complete(Unit)
            bJob.await()
            val adoptOut = adoptJob.await()
            assertTrue("B 执行结束释放锁后合入应完成且不被后续清理覆盖：${adoptOut.message}", adoptOut.success)
            val targetContent = manager.resolveBranchFileContent(bB.id, "doc.md")?.toString(Charsets.UTF_8)
            assertEquals("A的内容", targetContent)
        } finally {
            releaseB.complete(Unit)
            env.cleanup()
        }
    }

    private fun <T> scopeLaunchAsync(scope: CoroutineScope, block: suspend () -> T) = scope.async(Dispatchers.IO) { block() }

    @Test
    fun bug09_adoptionRecordPersistedBeforeFileWriteAndStartupRecoversPreparedCrash(): Unit = runBlocking {
        // Part A: PREPARED row + undo bytes must already be in DB before touching target file.
        val env = newEnv("atom")
        val original = "原文件完整内容不可丢".toByteArray(Charsets.UTF_8)
        var recordPresentBeforeWrite = false
        try {
            env.ws.restoreBytes("doc.md", original)
            val manager = env.withManager(
                beforeWrite = { id ->
                    val row = runBlocking { env.db.trialAdoptionDao().get(id) }
                    recordPresentBeforeWrite = row != null &&
                        row.status == TrialAdoptionStatuses.PREPARED &&
                        row.preBytes != null &&
                        row.preBytes!!.contentEquals(original)
                },
                afterWriteBeforeCommit = { throw SimulatedProcessKill() },
            ) { _, _, trialWs ->
                trialWs.restoreBytes("doc.md", "分支新内容V2".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-atom-conv", "m-atom", "原子性", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            // Simulate real kill AFTER file write by writing file directly and leaving a PREPARED row with postHash
            val afterBytes = "分支新内容V2".toByteArray(Charsets.UTF_8)
            env.ws.restoreBytes("doc.md", afterBytes)
            val preEnvManager = manager
            val runRow = runBlocking { env.db.trialAdoptionDao() }
            val now = System.currentTimeMillis()
            val simId = UUID.randomUUID().toString()
            runRow.upsert(
                TrialAdoptionEntity(
                    id = simId, groupId = group.id, sourceBranchId = bA.id, targetBranchId = null,
                    targetLabel = "真实工作区", relativePath = "doc.md", baseHashAtAdopt = sha(original),
                    preHash = sha(original), postHash = sha(afterBytes), preHunksJson = "[]", preBytes = original,
                    appliedIndicesJson = "ALL", status = TrialAdoptionStatuses.PREPARED, createdAt = now,
                ),
            )
            // Also crash before write case: PREPARED row but file still at original bytes
            val simId2 = UUID.randomUUID().toString()
            runRow.upsert(
                TrialAdoptionEntity(
                    id = simId2, groupId = group.id, sourceBranchId = bA.id, targetBranchId = null,
                    targetLabel = "真实工作区", relativePath = "doc.md", baseHashAtAdopt = sha(original),
                    preHash = sha(original), postHash = sha(afterBytes), preHunksJson = "[]", preBytes = original,
                    appliedIndicesJson = "ALL", status = TrialAdoptionStatuses.PREPARED, createdAt = now,
                ),
            )

            preEnvManager.recoverOnStartup()

            // For simId: file is already at postHash -> adoption must be committed ACTIVE with valid undo record
            val rec1 = runRow.get(simId)
            assertEquals("文件已写到写后哈希的 PREPARED 记录，重启后应收尾为 ACTIVE 以保留撤销入口", TrialAdoptionStatuses.ACTIVE, rec1?.status)
            val undo = preEnvManager.undoAdoption(simId)
            assertTrue("重启恢复为 ACTIVE 的记录必须可撤销恢复原文件：${undo.message}", undo.success)
            assertTrue(original.contentEquals(env.ws.readBytesIfExists("doc.md")!!))

            // For simId2: row with preHash already restored or untouched -> must never stay dangling PREPARED
            val rec2 = runRow.get(simId2)
            assertTrue("PREPARED 记录不得悬置未收尾", rec2?.status != TrialAdoptionStatuses.PREPARED)
        } finally {
            env.cleanup()
        }

        // Part B: verify hook sees PREPARED row before write in normal adopt flow
        val env2 = newEnv("atom-b")
        try {
            env2.ws.restoreBytes("doc.md", original)
            var recordSeenBeforeWrite = false
            val manager2 = env2.withManager(
                beforeWrite = { id ->
                    val row = runBlocking { env2.db.trialAdoptionDao().get(id) }
                    recordSeenBeforeWrite = row != null && row.status == TrialAdoptionStatuses.PREPARED && row.preBytes != null
                },
            ) { _, _, trialWs ->
                trialWs.restoreBytes("doc.md", "另一个分支内容".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group2, branches2) = manager2.createTrialGroup("v72-atom-b-conv", "m-atom-b", "原子性B", 5_000_000L, "A", "B")
            val bA2 = branches2.first { it.side == "A" }
            manager2.executeBranch(group2.id, bA2.id)
            val out2 = manager2.adopt(bA2.id, null, "doc.md", segmentIndices = null)
            assertTrue("正常采用应成功：${out2.message}", out2.success)
            assertTrue("写文件前撤销记录（PREPARED）必须已先落库，杜绝写后无撤销记录窗口", recordSeenBeforeWrite)
        } finally {
            env2.cleanup()
        }
    }

    @Test
    fun branchTargetAdoptAndUndoRestoresExactBytesEvenWithDuplicates() = runBlocking {
        val env = newEnv("branchundo")
        try {
            env.ws.restoreBytes("doc.md", "A\nx\nB\nx".toByteArray())
            val manager = env.withManager { branch, _, trialWs ->
                if (branch.side == "B") trialWs.restoreBytes("doc.md", "A\nx\nB\ny".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-branchundo-conv", "m-branchundo", "分支撤销", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)

            val beforeAdoptBytes = manager.resolveBranchFileContent(bA.id, "doc.md")!!
            assertEquals("A\nx\nB\nx", String(beforeAdoptBytes, Charsets.UTF_8))

            // Adopt into branch A from B (whole), then undo
            val out = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = null)
            assertTrue("合入目标分支 A 应成功：${out.message}", out.success)
            assertEquals("A\nx\nB\ny", manager.resolveBranchFileContent(bA.id, "doc.md")?.toString(Charsets.UTF_8))

            val undo = manager.undoAdoption(out.adoptionId!!)
            assertTrue("撤销目标分支 A 应成功：${undo.message}", undo.success)
            val afterUndo = manager.resolveBranchFileContent(bA.id, "doc.md")
            assertTrue("分支目标撤销后必须逐字节等于采用前的分支内容", beforeAdoptBytes.contentEquals(afterUndo))
            assertEquals("分支撤销后原件也不受影响", "A\nx\nB\nx", env.ws.readText("doc.md").text)
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun adoptionFlowStatusUpdatesAreNotSuppressedByEntityEquals(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seenStatuses = java.util.Collections.synchronizedList(mutableListOf<String>())
        val job = collectScope.launch {
            db.trialAdoptionDao().observeByGroup("eq-flow-group")
                .distinctUntilChanged()
                .collect { list -> seenStatuses.add(list.firstOrNull()?.status ?: "EMPTY") }
        }
        try {
            val row = TrialAdoptionEntity(
                id = "eq-ad-1", groupId = "eq-flow-group", sourceBranchId = "s1", targetBranchId = null,
                targetLabel = "真实工作区", relativePath = "a.txt", preHash = "h1", postHash = "h2",
                status = TrialAdoptionStatuses.PREPARED, createdAt = 1L,
            )
            db.trialAdoptionDao().upsert(row)
            var w = 0
            while (seenStatuses.lastOrNull() != TrialAdoptionStatuses.PREPARED && w < 3000) { delay(30); w += 30 }
            db.trialAdoptionDao().upsert(row.copy(status = TrialAdoptionStatuses.ACTIVE, postHash = "h3"))
            delay(400)
            db.trialAdoptionDao().upsert(row.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = 2L))
            var w2 = 0
            while (seenStatuses.lastOrNull() != TrialAdoptionStatuses.UNDONE && w2 < 3000) { delay(30); w2 += 30 }
            assertTrue("distinctUntilChanged 不应吞掉 ACTIVE/UNDONE 状态更新，实际序列：$seenStatuses",
                seenStatuses.contains(TrialAdoptionStatuses.ACTIVE) && seenStatuses.lastOrNull() == TrialAdoptionStatuses.UNDONE)
        } finally {
            job.cancel()
            collectScope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun workspaceReadFailureIsNotTreatedAsMissingFileOnAdopt() = runBlocking {
        val env = newEnv("readfail")
        try {
            env.ws.restoreBytes("locked.md", "正常原件".toByteArray())
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("locked.md", "新内容".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup("v72-readfail-conv", "m-readfail", "读取失败", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            // Replace file with a DIRECTORY at same path -> readBytesIfExists throws WorkspaceException (not a regular file)
            env.ws.deleteFile("locked.md")
            env.ws.resolve("locked.md").mkdirs()
            val out = runCatching { manager.adopt(bA.id, null, "locked.md", segmentIndices = null, confirmConflict = true) }
                .getOrElse { com.example.dalyoko.harness.trial.AdoptOutcome(false, message = it.message ?: "异常") }
            assertFalse("目标路径读取异常（是目录而非普通文件）时绝不能当不存在而继续采用", out.success)
            assertTrue("目录/异常路径不得被写成文件", env.ws.resolve("locked.md").isDirectory)
        } finally {
            env.cleanup()
        }
    }
}
